package tech.illusion.inkspace.import

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tech.illusion.inkspace.AppNavigator
import tech.illusion.inkspace.BlankBookFileException
import tech.illusion.inkspace.BookFileMissingException
import tech.illusion.inkspace.EmptyBookFileException
import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.BookMeta
import tech.illusion.inkspace.book.BookTooLargeException
import tech.illusion.inkspace.book.TxtParser
import tech.illusion.inkspace.book.UnsupportedBookFormatException
import tech.illusion.inkspace.contentHash
import tech.illusion.inkspace.data.ProgressRepository
import tech.illusion.inkspace.source.LocalFileSource
import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.source.SourcePath
import tech.illusion.inkspace.ui.reader.FakeProgressDao
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest

/**
 * [BookImporter] 的单文件导入回归。**全部纯 JVM**：`TemporaryFolder` 造源目录与目标目录，
 * `FileSource` 用**真实的** [LocalFileSource]，只有解析器与 `hashOf` 是注入的替身。
 *
 * ### 为什么 `copyTo` 不许造假
 *
 * 本文件最承重的两条断言是「目标目录里一个文件都没有」（④ 排在 ③ 之后）与
 * 「目标目录里只剩 `<bookId>.<ext>` 一个」（⑤ 的清理）。这两件事**都是 `copyTo` 的产物**，
 * 把它换成替身等于把被测的东西换成夹具。
 *
 * ### 断言的口径
 *
 * - 拒收类一律断**类本身**（`assertEquals(X::class.java, reason::class.java)`），不断
 *   `instanceof`——四个类里有三个是 `IOException` 的兄弟，`instanceof IOException` 全绿。
 * - `bookId` 断**外部独立算出的**绝对 SHA-256，不是"跑一遍抄回来"
 *   （`verification-methodology.md` §2 第 7 条）。
 */
class BookImporterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val callLog = mutableListOf<String>()

    private lateinit var srcDir: File
    private lateinit var destDir: File

    /** 列目录的顺序对本文件无关紧要，但 [LocalFileSource] 要求显式注入，不给默认值。 */
    private val byName = Comparator<SourceEntry> { a, b -> a.name.compareTo(b.name) }

    private fun srcRoot(): File {
        if (!::srcDir.isInitialized) srcDir = tmp.newFolder("src")
        return srcDir
    }

    private fun destRoot(): File {
        if (!::destDir.isInitialized) destDir = tmp.newFolder("books")
        return destDir
    }

    private fun sourceFile(name: String, bytes: ByteArray): File =
        File(srcRoot(), name).apply { writeBytes(bytes) }

    private fun sourceFile(name: String, text: String): File =
        sourceFile(name, text.toByteArray())

    private fun localSource(opener: ((File) -> InputStream)? = null): LocalFileSource =
        if (opener == null) {
            LocalFileSource(roots = mapOf(ROOT to srcRoot()), order = byName)
        } else {
            LocalFileSource(roots = mapOf(ROOT to srcRoot()), order = byName, openStream = opener)
        }

    /**
     * 照 [LocalFileSource.list] 真实产出的那一项。**先列、后用**，因为 `SourceEntry` 的
     * `sizeBytes` / `lastModified` 是列目录那一刻的快照，手搓一个会把 ① 的判据变成同义反复。
     */
    private suspend fun entryOf(name: String, from: LocalFileSource): SourceEntry =
        from.list(SourcePath(ROOT)).single { it.name == name }

    private fun importer(
        from: LocalFileSource,
        via: tech.illusion.inkspace.source.FileSource = from,
        parsers: List<tech.illusion.inkspace.book.BookParser> = listOf(TxtParser()),
        hash: HashProbe = HashProbe { it.contentHash() },
        alreadyImported: Set<String> = emptySet(),
        seenBefore: (SourceEntry) -> Boolean = { false },
        now: Long = FIXED_NOW,
    ) = BookImporter(
        fileSource = via,
        parsers = parsers,
        destDirOf = { destRoot() },
        localFileOf = from::localFile,
        // 计划写的是 `existingIds: Set<String>`；生产签名是 suspend 谓词，而那个 Set 是它的
        // 一个特例 —— 这里就用那个特例，好让本文件的口径与计划逐字对得上。
        isAlreadyImported = { it in alreadyImported },
        wasAlreadySeen = { seenBefore(it) },
        hashOf = hash,
        clock = { now },
    )

    /** 同上，但入口是文件（读全文再算）。 */
    private fun hashOfFileContent(file: File): String = sha256Of(file.readBytes())

    /** 独立实现的 SHA-256，不复用 `File.contentHash()`——否则断言变成"自己和自己相等"。 */
    private fun sha256Of(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun destFiles(): List<String> = (destRoot().list() ?: emptyArray()).sorted()

    // ── I1：好文件走完五步 ───────────────────────────────────────────────────

    /**
     * ### 变异对照（两格，实测）
     *
     * - **M1a：`hashOf(staged)` → `hashOf(sourceFile)`**（算源文件而不是副本）⇒ **红 1 条**，
     *   且**只**红在 `hashedFiles` 那条名字断言上：
     *   `算哈希的对象名应是临时名，实际：[好书.txt]`。
     *   ⚠️ **`bookId` 的绝对值断言对这一格零鉴别力** —— 源与副本内容逐字节相同，哈希值当然
     *   一模一样。这是"只钉绝对值也不一定够"的一个具体例子：绝对值钉住"算错了内容"，
     *   钉不住"算错了对象"。两条都得有。
     * - **M1b：`hashOf(staged)` → `hashOf(staged).reversed()`**（值错）⇒ **红 3 条**，
     *   本条红在绝对值上：`bookId 必须是内容的 SHA-256（外部独立算出的绝对值）
     *   expected:<46a91b56…> but was:<9691edb6…>`。
     */
    @Test
    fun aGoodFileIsCopiedHashedAndReturnedAsImported() = runTest {
        val content = "第一章 起\n\n正文一段。\n"
        val src = sourceFile("好书.txt", content)
        val source = localSource()
        val hash = HashProbe { it.contentHash() }

        val outcome = importer(source, hash = hash).importOne(entryOf("好书.txt", source))

        assertTrue("好文件必须是 Imported，实际：$outcome", outcome is ImportOutcome.Imported)
        val imported = outcome as ImportOutcome.Imported
        assertEquals(
            "bookId 必须是内容的 SHA-256（外部独立算出的绝对值）",
            sha256Of(content.toByteArray()),
            imported.bookId,
        )
        assertEquals("title 来自 parseMeta，也就是**源**文件的名字", "好书", imported.title)
        assertEquals(BookFormat.TXT, imported.format)
        assertEquals("sizeBytes 是 copyTo 报的写入字节数", src.length(), imported.sizeBytes)
        assertEquals("importedAt 取注入的时钟", FIXED_NOW, imported.importedAt)
        assertEquals(SourcePath(ROOT, listOf("好书.txt")), imported.sourcePath)

        assertTrue("副本必须真的在盘上：${imported.destFile}", imported.destFile.isFile)
        assertEquals("副本长度必须等于源", src.length(), imported.destFile.length())
        assertEquals(
            "副本内容必须逐字节等于源",
            sha256Of(content.toByteArray()),
            sha256Of(imported.destFile.readBytes()),
        )
        assertEquals(
            "目标目录里只该有那一个定了名的副本，临时名不许残留",
            listOf(imported.destFile.name),
            destFiles(),
        )
        assertEquals(
            "被哈希的必须是**副本**（那一刻它还叫临时名），不是源文件",
            1,
            hash.hashedFiles.size,
        )
        assertTrue(
            "算哈希的对象名应是临时名，实际：${hash.hashedFiles}",
            hash.hashedFiles.single().startsWith("importing-"),
        )
    }

    /**
     * 副本按内容哈希定名，**不按源文件名**。
     *
     * 源文件名会撞：两个不同目录下的 `未命名.txt` 会互相覆盖，第二本导进来就把第一本的正文
     * 换掉了（而 `bookId` 不同 ⇒ 书库里两张卡片指向同一份内容）。
     *
     * 变异对照（Task 4 实测）：把 `dest` 改成 `File(destDir, entry.name)` ⇒ 当时**红 2 条**，
     * 本条的消息是
     * `副本名 = <内容哈希>.<源扩展名> expected:<b8b8de5e….txt> but was:<随便什么名字.txt>`。
     *
     * ⚠️ **"红 2 条"这个数字已被 Task 12 改掉，现在是红 1 条（只有本条）。** 第二条红原先是
     * I7 里那句"书名位置漏的是 bookId"——它反过来说明这个取名方式的**代价**：按哈希取名躲开了
     * 撞名，却让 `openFailureMessage` 的《书名》位置漏出一串十六进制。
     *
     * Task 12 修掉了那个代价：展示名改由**调用方**传（`AppNavigator.open` 的 `displayTitle`，
     * 书库页传 `BookEntity.title`），于是《书名》位置**不再与副本文件名有任何关系** ⇒
     * 这个变异对 I7 那条已经零鉴别力。**代价与取名方式解耦了，所以"同一个决定的两面"
     * 这句话也不再成立。** 见 I7 里那段注释与 `openFailureMessage` 的 KDoc。
     */
    @Test
    fun theCopyIsNamedByItsContentHash() = runTest {
        val content = "内容决定名字。\n"
        sourceFile("随便什么名字.txt", content)
        val source = localSource()

        val imported = importer(source).importOne(entryOf("随便什么名字.txt", source))
            as ImportOutcome.Imported

        assertEquals(
            "副本名 = <内容哈希>.<源扩展名>",
            sha256Of(content.toByteArray()) + ".txt",
            imported.destFile.name,
        )
        assertEquals(listOf(imported.destFile.name), destFiles())
    }

    // ── I2：★ 超限文件不白复制、不白哈希（H-4 在导入侧的复现）────────────────

    /**
     * ★ **本文件最承重的一条。** 钉的是「④ `parseMeta`（含 32MiB 守卫）排在 ⑤ 复制 + 哈希
     * 之前」，也就是 H-4（`File.contentHash` 必须在体积守卫之后）在导入侧的复现。
     *
     * 上限注入成一个小数（[TINY_LIMIT]），不真造 33 MiB 文件——那既慢又不测别的东西；
     * 默认 32MiB 由 `book-core` 的 `default file size limit is 32 MiB` 自己钉住。
     *
     * ### 变异对照（两格，各自的失败消息都记在下面）
     *
     * (a) 把 ④ `parseMeta` 挪到 ⑤ 的 `copyTo` **之后**（即 spec §6 那个顺序）⇒ 红在
     *     `spy.copied` 上。实测失败消息：
     *     `★ 承重：copyTo 一次都不许被调用。… expected:<[]> but was:<[oversize.txt]>`
     * (b) 把哈希挪到 ④ 之前 ⇒ 红在 `hashedFiles` 上。实测失败消息：
     *     `超限文件不得被哈希一次 —— 这是 H-4 在导入侧的复现 expected:<[]> but was:<[oversize.txt]>`
     *
     * ### ⚠️ 两个零鉴别力的写法，都实测过，别退回去
     *
     * 1. **只断"结果是 `Failed(BookTooLargeException)`"** —— 两种顺序都会拒收，区别只在
     *    有没有白付出成本。
     * 2. **只断"目标目录为空"** —— 这条**看起来**在守 (a)，实测**不是**：变异 (a) 下副本确实被
     *    写出来了，但 `parseMeta` 抛异常后 `finally` 里的 `staged.delete()` 又把它删了，
     *    于是末态观测不到中间发生过一次完整的 33 MiB 复制。**顺序要用"这一步跑没跑"来断**
     *    （`spy.copied` / `hashedFiles`），不能用"跑完之后盘上剩什么"。
     */
    @Test
    fun anOversizedFileIsRejectedWithoutBeingCopiedOrHashed() = runTest {
        val src = sourceFile("oversize.txt", "x".repeat((TINY_LIMIT + 1).toInt()))
        val source = localSource()
        val hash = HashProbe { it.contentHash() }
        val parser = TxtParser(maxFileSizeBytes = TINY_LIMIT)

        assertTrue("夹具前提：sniff 仍然认它是文本（上限不归 sniff 管）", parser.sniff(src))

        val spy = RecordingFileSource(source)
        val outcome = importer(source, via = spy, parsers = listOf(parser), hash = hash)
            .importOne(entryOf("oversize.txt", source))

        val failed = outcome as ImportOutcome.Failed
        assertEquals(
            BookTooLargeException::class.java,
            failed.reason::class.java,
        )
        assertEquals("failedAt 取注入的时钟", FIXED_NOW, failed.failedAt)
        assertEquals(
            "超限文件不得被哈希一次 —— 这是 H-4 在导入侧的复现",
            emptyList<String>(),
            hash.hashedFiles,
        )
        assertEquals(
            "★ 承重：copyTo 一次都不许被调用。这是\"没白复制\"唯一有鉴别力的观测量 —— " +
                "末态的\"目标目录为空\"抓不到它，因为 finally 的清理会把证据删掉（实测）",
            emptyList<String>(),
            spy.copied,
        )
        assertEquals(
            "末态也必须干净（这一条对顺序零鉴别力，但它守的是另一件事：不留残骸）",
            emptyList<String>(),
            destFiles(),
        )
    }

    // ── I3 / I4 / I5：三个经 BookRejection 的分类 ────────────────────────────

    /**
     * 变异对照（实测）：把 ③ 整句换成 `parsers.first()`（完全不问 `sniff`）⇒ **红 6 条**，
     * 本条的失败形态正是计划预期的那个：
     * `ClassCastException: ImportOutcome$Imported cannot be cast to ImportOutcome$Failed`
     * —— 即"一本乱码书"一路 `Imported` 进了书库。
     */
    @Test
    fun aBinaryRenamedToTxtIsRejectedAsUnsupportedFormatWithoutBeingCopied() = runTest {
        sourceFile("broken.bin.txt", ByteArray(4096))
        val source = localSource()

        val failed = importer(source).importOne(entryOf("broken.bin.txt", source))
            as ImportOutcome.Failed

        assertEquals(
            UnsupportedBookFormatException::class.java,
            failed.reason::class.java,
        )
        assertEquals(
            "文案是既有那句，逐字",
            "它看起来不是纯文本文件（内容不像文字）。InkSpace 现在只能打开 TXT，" +
                "请确认这个文件没有被改成 .txt，或先转换成纯文本再试。",
            failed.reason.message,
        )
        assertEquals("被拒的文件不得留下副本", emptyList<String>(), destFiles())
    }

    /**
     * 变异对照（实测）：把 ③ 的 `?: throw BookRejection.of(sourceFile)` 换成
     * `?: throw UnsupportedBookFormatException(entry.name)`（即绕过 [BookRejection]）
     * ⇒ **红 3 条**，本条的消息是
     * `expected:<class …EmptyBookFileException> but was:<class …UnsupportedBookFormatException>`。
     *
     * ⚠️ 实测里 [aVanishedFileIsRejectedAsBookFileMissing] **没有**跟着红 —— 派发预估它会。
     * 原因是"文件不在了"这一支根本走不到 ③：它在 ② `probeReadable` 就被拦下，而那里调的是
     * **同一个** [BookRejection.of]。也就是说绕过 ③ 的分类器只塌了**一支**。
     */
    @Test
    fun aZeroByteFileIsRejectedAsEmptyBookFile() = runTest {
        sourceFile("empty.txt", ByteArray(0))
        val source = localSource()

        val failed = importer(source).importOne(entryOf("empty.txt", source))
            as ImportOutcome.Failed

        assertEquals(EmptyBookFileException::class.java, failed.reason::class.java)
        assertEquals(
            "这个文件是空的（0 字节），没有内容可读。",
            failed.reason.message,
        )
        assertEquals(emptyList<String>(), destFiles())
    }

    /**
     * 列完目录之后文件被删掉——用户在选择器里勾了它、还没点"导入"就在别处删了。
     *
     * 这条同时是 ② 那一步的正向证据：`probeReadable` 对不存在的文件返回 `false`，于是
     * [BookRejection] 被问到，答"它可能已被移走或删除"。
     */
    @Test
    fun aVanishedFileIsRejectedAsBookFileMissing() = runTest {
        val src = sourceFile("missing.txt", "还在的时候有内容\n")
        val source = localSource()
        val entry = entryOf("missing.txt", source)
        assertTrue("夹具前提：列目录那一刻它还在", src.delete())

        val failed = importer(source).importOne(entry) as ImportOutcome.Failed

        assertEquals(BookFileMissingException::class.java, failed.reason::class.java)
        assertEquals(
            "打不开这个文件——它可能已被移走或删除，也可能根本不是一个普通文件。请回到书架刷新一次再试。",
            failed.reason.message,
        )
        assertEquals(emptyList<String>(), destFiles())
    }

    // ── I6：★ 四类拒收，一张绝对映射表 ──────────────────────────────────────

    /**
     * ★ 导入期**可达**的拒收类恰是四类，而且是**四个不同的类**。断言写成一份**绝对**的
     * `文件名 → 类简名` 映射，不是"两两不相等"——后者对"塌成一类"红 1 条，前者红 3 条，
     * **多红是信息**（它指出塌了几支）。
     *
     * ⚠️ 这张表**不是**「恰好四类」的宣告。`BookRejection` 的 KDoc 明写分类是可扩展的；
     * 特别地，"不可读（无权限）"这一支**正在审查**（见
     * [anUnreadableFileIsRejectedWithAClassifiedReasonNotARawIoError] 的 KDoc）。
     * 审查结论若给 `BookRejection.of` 加一个分支，本条只需要**加一行**、
     * `BookImporter` 的生产代码一行都不用改。
     *
     * ### 变异对照（实测）
     *
     * 把 `BookRejection.of` 的三个分支塌成 `UnsupportedBookFormatException(file.name)` 一条
     * ⇒ 全 `:app` **红 11 条**，其中 `BookImporterTest` 里 **4 条**。本条的失败消息把"塌了几支"
     * 直接印出来（这正是用绝对映射而不是"两两不相等"的收益）：
     *
     * ```text
     * expected:<{broken.bin.txt=UnsupportedBookFormatException, empty.txt=EmptyBookFileException,
     *            missing.txt=BookFileMissingException,          oversize.txt=BookTooLargeException}>
     * but was: <{broken.bin.txt=UnsupportedBookFormatException, empty.txt=UnsupportedBookFormatException,
     *            missing.txt=UnsupportedBookFormatException,    oversize.txt=BookTooLargeException}>
     * ```
     *
     * ⚠️ 计划写的是"塌成一类 ⇒ 红 3 条"。实测：**本条只红 1 次**，但那一次的消息里有
     * **2 个**错格（`empty.txt` 与 `missing.txt`）——`broken.bin.txt` 本来就是那一类、
     * `oversize.txt` 不经 `BookRejection`。"红几条"和"错几格"是两个数，计划把它们说成了一个。
     */
    @Test
    fun theFourImportTimeRejectionClassesAreExactlyTheseFour() = runTest {
        val vanished = sourceFile("missing.txt", "在的时候有内容\n")
        sourceFile("empty.txt", ByteArray(0))
        sourceFile("broken.bin.txt", ByteArray(4096))
        sourceFile("oversize.txt", "x".repeat((TINY_LIMIT + 1).toInt()))
        val source = localSource()
        // 先把四个 entry 都列出来，再删掉那个"消失的"——顺序反了 missing.txt 就列不到。
        val entries = source.list(SourcePath(ROOT)).associateBy { it.name }
        assertTrue(vanished.delete())

        val subject = importer(source, parsers = listOf(TxtParser(maxFileSizeBytes = TINY_LIMIT)))
        val actual = entries.keys.sorted().associateWith { name ->
            val outcome = subject.importOne(entries.getValue(name))
            (outcome as ImportOutcome.Failed).reason::class.java.simpleName
        }

        assertEquals(
            "四个夹具必须落到四个不同的类；塌成一类时这里红的条数就是塌了几支",
            mapOf(
                "broken.bin.txt" to "UnsupportedBookFormatException",
                "empty.txt" to "EmptyBookFileException",
                "missing.txt" to "BookFileMissingException",
                "oversize.txt" to "BookTooLargeException",
            ),
            actual,
        )
        assertEquals("四条全是拒收，一个副本都不该留下", emptyList<String>(), destFiles())
    }

    // ── ★ P3：不可读的文件（权限）也走同一个分类器 ───────────────────────────

    /**
     * ★ 这一条钉的是 ② 那一步**为什么不能省**。
     *
     * PICO OS 6 实测（`m2-preflight.md` §4）：未授予 `MANAGE_EXTERNAL_STORAGE` 时
     * `exists()` 与 `canRead()` 对 `/sdcard/Download` 下的文件**都返回 `true`**，而真正去读
     * 抛 `FileNotFoundException: EACCES`。纯 JVM 造不出那个系统状态，所以注入一个会抛
     * `FileNotFoundException` 的 opener——这与 `LocalFileSourceTest` 里那条 P3 哨兵同一形状。
     *
     * 断言分两半：
     *
     * 1. **承重的那半**：`reason` 不是裸的 `FileNotFoundException`，而是一个**分类过的**、
     *    带中文文案的异常。没有 ② 的话，那个 `EACCES` 会从 ③ 的 `TxtParser.sniff` 里裸着
     *    漏出来，用户看到一句英文路径。
     *    变异对照（实测）：删掉 ② 那一行 ⇒ 红，失败消息
     *    `不得把裸的 IO 错误当成拒收理由上屏，实际：java.io.FileNotFoundException`。
     * 2. **会变的那半（绝对期望值，如实写今天的答案）**：今天拿到的是
     *    `UnsupportedBookFormatException`，也就是对用户说"内容不像文字"——**那是错的**，
     *    真正的原因是没权限。原因写在 `BookRejection` 的 `!isFile` / `length() == 0L`
     *    都是 stat 系 API，而上面那张表已经证明 stat 系 API 在未授权时会说谎。
     *    这一支**正在审查**：若结论是给 `BookRejection.of` 补一个"不可读"分支，
     *    改的只有下面这个期望值和 [theFourImportTimeRejectionClassesAreExactlyTheseFour]
     *    里的一行，**`BookImporter` 的生产代码一行都不用改**——它把两个拒收入口汇到同一次
     *    `BookRejection.of` 调用，且不对返回的类做任何判断。
     */
    @Test
    fun anUnreadableFileIsRejectedWithAClassifiedReasonNotARawIoError() = runTest {
        val src = sourceFile("没权限.txt", "内容其实是好的，只是读不到。\n")
        val source = localSource { file -> throw FileNotFoundException("$file: open failed: EACCES") }
        // 注意：entryOf 走 list()，它用 listFiles() 而不是 openStream，所以照常列得到。
        val entry = entryOf("没权限.txt", source)
        assertTrue("夹具前提：文件真的在盘上、非空", src.length() > 0L)

        val failed = importer(source).importOne(entry) as ImportOutcome.Failed

        assertFalse(
            "不得把裸的 IO 错误当成拒收理由上屏，实际：${failed.reason}",
            failed.reason is FileNotFoundException,
        )
        assertNotNull("分类过的异常一定带面向用户的中文文案", failed.reason.message)
        assertEquals(
            "★ 今天的答案是错的原因（说\"内容不像文字\"，真实原因是没权限）。" +
                "审查若给 BookRejection 加分支，改这一行即可，生产代码不动",
            UnsupportedBookFormatException::class.java,
            failed.reason::class.java,
        )
        assertEquals("读不动的文件不得留下副本", emptyList<String>(), destFiles())
    }

    /**
     * ★ 同一条性质的**第二条 JVM 哨兵**，机制换成**真实的**不可读文件（`setReadable(false)`）
     * 而不是注入的 opener。两条都留着，理由不同：
     *
     * - 上一条（注入 opener）只造出"读会抛 `EACCES`"这一半，`File` 的 stat 系答案仍是正常的；
     * - 本条造出**完整的**系统状态，于是它还能把 stat 系 API 的实际答案**当场量出来**，
     *   而那正是下面那条待验事实的所在。
     *
     * ### ★ 本条顺带记录一次 JVM 实测，它与 `FileSource` KDoc 里那张设备表**对不上**
     *
     * `FileSource` 的 P3 段写着"未授权时 `exists()` 与 `canRead()` **都返回 `true`**"。
     * 本条在 JVM（macOS，`setReadable(false, false)`）上量到的是：
     *
     * ```text
     * exists() = true   isFile() = true   length() = 真实字节数   canRead() = false
     * 读 → FileNotFoundException: … (Permission denied)
     * ```
     *
     * 也就是说**在这个平台上 `canRead()` 对文件没有说谎**。⚠️ 这**不构成**对那张设备表的
     * 反驳——两者是**不同机制**：那张表量的是 Android 未授予 `MANAGE_EXTERNAL_STORAGE` 时
     * FUSE 层对 `/sdcard` 的表现，本条量的是 POSIX 权限位。**结论对不上这件事本身要写下来。**
     *
     * ⇒ **待验（Task 14，设备侧，双向 instrumented）**：在真机上对**文件**与**目录**各量一次
     * `isFile()` / `length()` / `canRead()` / 真实读取，**授权前后各一遍**。四格数据出来之前，
     * `BookRejection` 的 `!isFile` / `length() == 0L` 这两支在"没权限"输入上给的答案
     * 是否为真**无法确定**。已记进计划 Task 14 的验收表。
     *
     * ### 本条断的仍然是那条**不依赖**上述事实的性质
     *
     * 不论 stat 系 API 说什么，`probeReadable` 都必须**前置于** `BookRejection.of`：
     * 没有 ② 那一行，这个文件会一路走到 ③ 的 `TxtParser.sniff`，而 `sniff` 在这里
     * **抛**而不是返回 `false`（它内部 `inputStream()`），于是拒收理由变成一条裸的
     * `FileNotFoundException`，用户看到一句英文路径。
     */
    @Test
    fun aTrulyUnreadableFileIsAlsoRejectedBeforeSniffEverGetsToThrow() = runTest {
        val src = sourceFile("真的没权限.txt", "内容其实是好的，只是读不到。\n")
        assertTrue("夹具前提：这个平台必须真的支持撤销读权限，否则本条零鉴别力", src.setReadable(false, false))
        try {
            // ── JVM 实测四格，直接写进断言，好让平台哪天变了这里会红而不是静默失真。
            assertTrue("stat 系：exists() 仍为 true", src.exists())
            assertTrue("stat 系：isFile() 仍为 true —— BookRejection 的第一支因此过不去", src.isFile)
            assertTrue("stat 系：length() 仍是真实字节数", src.length() > 0L)
            assertFalse(
                "★ JVM 上 canRead() 对**文件**返回 false（与 FileSource KDoc 那张设备表不同，" +
                    "机制不同，见本条 KDoc）",
                src.canRead(),
            )

            val source = localSource()
            val entry = entryOf("真的没权限.txt", source)
            assertTrue("夹具前提：sniff 在这个文件上**抛**而不是返回 false", runCatching { TxtParser().sniff(src) }.isFailure)

            val failed = importer(source).importOne(entry) as ImportOutcome.Failed

            assertFalse(
                "不得把裸的 IO 错误当成拒收理由上屏，实际：${failed.reason}",
                failed.reason is FileNotFoundException,
            )
            assertNotNull("分类过的异常一定带面向用户的中文文案", failed.reason.message)
            assertEquals("读不动的文件不得留下副本", emptyList<String>(), destFiles())
        } finally {
            src.setReadable(true, true)
        }
    }

    // ── reasonClass 的口径 ──────────────────────────────────────────────────

    /**
     * `ImportFailureEntity.reasonClass` 的取值口径：`reason` 的**类简名，逐字**。
     *
     * ⚠️ 三处既有夹具（`:data` 的 `BookRepositoryTest` / `LibraryQueriesRoundTripTest` /
     * `MigrationV1ToV2Test`）里写的是 `"UnsupportedFormat"`，那**不是任何异常类的真名**。
     * 夹具本身没错（那一列只是"某个字符串"），但入库那一步若按夹具去拼，重试策略会去比一个
     * 永远匹配不上的值，而且没有任何东西会让它变红。所以口径由产出方定，取值只有一处。
     *
     * 断的是一份**绝对**映射，不是"四个互不相同"。变异对照见
     * [theFourImportTimeRejectionClassesAreExactlyTheseFour]（同一批夹具）。
     */
    @Test
    fun theReasonClassIsTheVerbatimSimpleNameOfTheReachableRejectionClasses() = runTest {
        val vanished = sourceFile("missing.txt", "在的时候有内容\n")
        sourceFile("empty.txt", ByteArray(0))
        sourceFile("broken.bin.txt", ByteArray(4096))
        sourceFile("oversize.txt", "x".repeat((TINY_LIMIT + 1).toInt()))
        val source = localSource()
        val entries = source.list(SourcePath(ROOT)).associateBy { it.name }
        assertTrue(vanished.delete())

        val subject = importer(source, parsers = listOf(TxtParser(maxFileSizeBytes = TINY_LIMIT)))
        val actual = entries.keys.sorted().associateWith { name ->
            (subject.importOne(entries.getValue(name)) as ImportOutcome.Failed).reasonClass
        }

        assertEquals(
            "reasonClass 必须是异常类的真名，逐字。\"UnsupportedFormat\" 之类的简写不是任何类的名字",
            mapOf(
                "broken.bin.txt" to "UnsupportedBookFormatException",
                "empty.txt" to "EmptyBookFileException",
                "missing.txt" to "BookFileMissingException",
                "oversize.txt" to "BookTooLargeException",
            ),
            actual,
        )
    }

    // ── I7：★ KNOWN LIMITATION ──────────────────────────────────────────────

    /**
     * ★ **已知边界，不是期望行为，也不要顺手去修。** 完整论证见 [BookRejection] 的 KDoc
     * 那节 `KNOWN LIMITATION：BlankBookFileException 在导入期检测不到`，以及
     * [BookImporter] 的同名段。
     *
     * 与 `BookRejectionTest` 里那条同名边界的分工：**那一条逐环拆开验证判据**
     * （不是 0 字节 / sniff 放行 / parseMeta 不抛 / parse 解出 0 块），
     * **本条走两条真实的生产路径**——`BookImporter.importOne` 真的返回 `Imported`、
     * 副本真的落在私有目录里，而同一个副本喂给 `AppNavigator.open` 真的拿到
     * [BlankBookFileException] 的那句话。也就是把"一张永远打不开的卡片"整件事跑一遍。
     *
     * 变异对照（预期，不实做）：谁在导入期加上 `parse` 让它变成 `Failed`，本条第一个断言
     * 立刻红。**那时请连这段注释与 `BookRejection` 里那段一起改，不要把断言调宽松。**
     */
    @Test
    fun `KNOWN LIMITATION - a whitespace only file imports successfully and only fails when opened`() =
        runTest {
            val blank = sourceFile("只有空行.txt", "\n\n   \t\n\n")
            val source = localSource()
            assertTrue("夹具前提：不是 0 字节，走不到 EmptyBookFileException 那道闸", blank.length() > 0L)
            assertTrue("夹具前提：sniff 放行 —— 这个洞的存在正是本条的理由", TxtParser().sniff(blank))

            val imported = importer(source).importOne(entryOf("只有空行.txt", source))
                as ImportOutcome.Imported

            assertEquals("导入成功，书库多一张卡片", "只有空行", imported.title)
            assertTrue("副本真的落盘了", imported.destFile.isFile)

            // 同一个副本走打开路径：必然被 parse 之后那道闸拒收。
            val nav = AppNavigator(
                parser = TxtParser(),
                progressRepo = ProgressRepository(FakeProgressDao()),
                parseDispatcher = StandardTestDispatcher(testScheduler),
                bookIdOf = { imported.bookId },
            )
            // ★ **Task 12 修掉的那条缺口就在这两行之间。**
            //
            // 原先这里是 `nav.open(imported.destFile)`，于是 openFailureMessage 从 File 取
            // nameWithoutExtension ⇒ 副本按内容哈希定名 ⇒ 用户看到"无法打开《<64 位十六进制>》"。
            // 当时那条断言钉的是**缺口现状**（`shown.startsWith("无法打开《${imported.bookId}》：")`），
            // 并注明"修法在展示层（Task 12/13 手上有 BookEntity.title）"。
            //
            // 修法就是 open 的第二个参数：展示名由**调用方**给，书库页给的是 BookEntity.title
            // （= parseMeta 在**源文件**上取的名字，也就是这里的 imported.title）。
            // 本行逐字复现书库页的调用方式。
            nav.open(imported.destFile, displayTitle = imported.title)

            assertNull("那张卡片永远打不开", nav.state.value.reader)
            val shown = nav.state.value.error
            assertNotNull(shown)
            assertTrue(
                "失败原因必须是 BlankBookFileException 那句话，实际：$shown",
                shown!!.endsWith("这个文件里没有可读的文字，它可能只包含空格和换行。"),
            )
            // ★ 缺口已修：《》里是用户认得的书名，不是一串十六进制。
            assertTrue(
                "书名位置必须是 title 而不是 bookId。实际：$shown",
                shown.startsWith("无法打开《只有空行》："),
            )
            // 反向对照，**这一半是承重的**：没有它，把 openFailureMessage 改成恒返回
            // "无法打开《只有空行》：…" 之类的写法也能让上面那条绿。断的是"哈希一个字符都没漏出去"。
            assertFalse(
                "bookId 不许出现在任何面向用户的文案里。实际：$shown",
                shown.contains(imported.bookId),
            )
            assertEquals(
                "打开失败不该改动书库里的副本",
                listOf(imported.destFile.name),
                destFiles(),
            )
        }

    /**
     * 导入路径**一次都不跑** `parse`（慢路径）。这是上面那条 KNOWN LIMITATION 的**成因**，
     * 也是它不修的理由：一次导入 10 本，跑 `parse` 就是 10 次全文解析。
     *
     * [RecordingParser.parse] 自己会炸，所以这条断的是"连炸的机会都没有"。
     */
    @Test
    fun theImportPathNeverRunsTheSlowParse() = runTest {
        sourceFile("一本书.txt", "正文\n")
        val source = localSource()
        val parser = RecordingParser("p", callLog, sniffResult = true)

        importer(source, parsers = listOf(parser)).importOne(entryOf("一本书.txt", source))

        assertEquals(listOf("p.sniff", "p.parseMeta"), callLog)
    }

    // ── I8 / I9：两种去重 ────────────────────────────────────────────────────

    /**
     * 变异对照（实测）：在 `Skipped` 那条 `return` 前加一句 `staying = true`（等价于漏掉这一支
     * 的清理）⇒ **红 1 条**，失败消息
     * `重复的副本必须删掉 —— 留着就是静默泄漏（文件谁也不认识，只有占用在涨）
     *  expected:<[]> but was:<[importing-1becd72d-….staged]>`。
     *
     * ⚠️ 断的是"目标目录里一个文件都不剩"而不是 `!staged.exists()`：临时名是随机的，
     * 后者写起来就得先把名字抄出来，而抄名字的那行本身就假设了实现细节。
     */
    @Test
    fun aDuplicateIsSkippedAndItsCopyIsDeleted() = runTest {
        val content = "已经在库里了。\n"
        sourceFile("重复.txt", content)
        val source = localSource()
        val known = sha256Of(content.toByteArray())

        val outcome = importer(source, alreadyImported = setOf(known))
            .importOne(entryOf("重复.txt", source))

        val skipped = outcome as ImportOutcome.Skipped
        assertEquals("跳过时也要把算出来的 bookId 带回去", known, skipped.bookId)
        assertEquals("重复.txt", skipped.fileName)
        assertEquals(
            "重复的副本必须删掉 —— 留着就是静默泄漏（文件谁也不认识，只有占用在涨）",
            emptyList<String>(),
            destFiles(),
        )
    }

    /**
     * ① 预判去重：名 + 大小 + 改时间命中 ⇒ 连文件都不打开。
     *
     * ⚠️ **这一条只能断"没付出成本"，不能断"结论不同"。** 删掉 ① 之后结论仍是 `Skipped`
     * （⑤ 会兜住），所以"结果是 Skipped"这半对 ① 零鉴别力；承重的是 `hashedFiles` 为空 +
     * 目标目录为空。同理**不要**去断 `skipped.bookId == null`——那会把这条变成"① 生效了吗"，
     * 而 ① 守的是成本而不是正确性（`BookImporter.wasAlreadySeen` 的文档写着这条）。
     *
     * 变异对照（实测）：把 ① 短路掉（`if (false && wasAlreadySeen(entry))`）⇒ **红 1 条，
     * 而且只红在成本上**：`① 命中就不该有哈希成本 expected:<[]> but was:<[importing-….staged]>`。
     * 上面那句 `outcome is Skipped` **保持绿**——⑤ 兜住了结论。这就是"① 只省成本、不改结论"
     * 这句话的可执行形式。
     */
    @Test
    fun theCheapPrecheckSkipsWithoutEvenOpeningTheFile() = runTest {
        val src = sourceFile("库里有了.txt", "内容与库里那本一致\n")
        val source = localSource()
        val entry = entryOf("库里有了.txt", source)
        val hash = HashProbe { it.contentHash() }
        val seen = { e: SourceEntry ->
            e.name == src.name && e.sizeBytes == src.length() && e.lastModified == src.lastModified()
        }

        // ⑤ 的去重集也**同时**装上同一个哈希 —— 这是本条"只守成本"那句话成立的前提：
        // 删掉 ① 之后 ⑤ 会兜住，结论仍是 Skipped，只有成本变了。两处只装一处的话，
        // 删掉 ① 会让结论从 Skipped 变成 Imported，本条就变成"① 生效了吗"，与它的定位矛盾。
        val alsoInLibrary = setOf(hashOfFileContent(src))
        val outcome = importer(source, hash = hash, alreadyImported = alsoInLibrary, seenBefore = seen)
            .importOne(entry)

        assertTrue("结论是跳过（但这半对 ① 零鉴别力）", outcome is ImportOutcome.Skipped)
        assertEquals("① 命中就不该有哈希成本", emptyList<String>(), hash.hashedFiles)
        assertEquals("① 命中就不该有复制成本", emptyList<String>(), destFiles())
    }

    // ── I10：遍历候选解析器（M4 的铺路，此刻是死代码）─────────────────────────

    /**
     * ★ **这条钉的是当前还是死代码的行为**：候选列表里现在只有 `TxtParser` 一个，所以
     * "遍历"这段逻辑一次也不会走到第二个候选。正因为如此才必须有哨兵——否则 M4 加
     * EPUB / PDF 解析器时才发现遍历写错了（比如只问第一个、或只问最后一个）。
     *
     * 断言是**被调用的序列**而不是"用了第二个的 meta"：后者对"直接问最后一个"这种写法
     * 也是绿的。
     *
     * 变异对照（实测）：把 ③ 改成只问第一个（`parsers.take(1).firstOrNull { … }`）⇒ **红 1 条**，
     * 失败形态是 `ClassCastException: ImportOutcome$Failed cannot be cast to
     * ImportOutcome$Imported` —— 也就是"第二个解析器认得的书被拒收了"。
     *
     * **将来它变红时请连这段注释一起改，不要把断言调宽松。**
     */
    @Test
    fun parserCandidatesAreTriedInOrderAndTheFirstMatchWins() = runTest {
        sourceFile("第二个才认.txt", "正文\n")
        val source = localSource()
        val p1 = RecordingParser("p1", callLog, sniffResult = false)
        val p2 = RecordingParser(
            "p2", callLog, sniffResult = true,
            metaOf = { BookMeta(title = "p2 给的书名", author = "p2", format = BookFormat.MARKDOWN) },
        )

        val imported = importer(source, parsers = listOf(p1, p2))
            .importOne(entryOf("第二个才认.txt", source)) as ImportOutcome.Imported

        assertEquals(listOf("p1.sniff", "p2.sniff", "p2.parseMeta"), callLog)
        assertEquals("胜出者的 parseMeta 才是那份 meta", "p2 给的书名", imported.title)
        assertEquals("p2", imported.author)
        assertEquals(BookFormat.MARKDOWN, imported.format)
    }

    // ── I11：charset 不许持久化 ──────────────────────────────────────────────

    /**
     * `parseMeta` 那份 charset 只看了头部 4096 字节（`BookMeta.charset` 的 KDoc），
     * 存下来将来拿它解全书 = **整本乱码且不报错**。所以 [ImportOutcome.Imported] 里
     * 不许有这个字段。
     *
     * 两半都要：
     *
     * 1. 反射断言字段名里没有 charset；
     * 2. **同时**断言那份 charset 确实被探测出来了。少了第 2 半，第 1 半对一个字段全空的类
     *    也会绿——那就是"只钉相对关系"的那种零鉴别力断言。
     *
     * 变异对照（实测）：给 `Imported` 加一个 `charset: String?` 并在导入器里塞 `meta.charset`
     * ⇒ **红 1 条**：`Imported 不得携带 parseMeta 那份 charset（探测结果是 UTF-8，
     * 只看了头部 4096 字节，存下来解全书 = 整本乱码且不报错） expected:<[]> but was:<[charset]>`。
     */
    @Test
    fun theCharsetFromParseMetaIsNotPersisted() = runTest {
        val src = sourceFile("有编码.txt", "纯中文正文，探测器一定给得出编码。\n")
        val source = localSource()

        val detected = TxtParser().parseMeta(src).charset
        assertNotNull("前提：parseMeta 真的探出了编码，否则下面那半断言零鉴别力", detected)

        importer(source).importOne(entryOf("有编码.txt", source)) as ImportOutcome.Imported

        val offenders = ImportOutcome.Imported::class.java.declaredFields
            .map { it.name }
            .filter { it.contains("charset", ignoreCase = true) }
        assertEquals(
            "Imported 不得携带 parseMeta 那份 charset（探测结果是 $detected，" +
                "只看了头部 4096 字节，存下来解全书 = 整本乱码且不报错）",
            emptyList<String>(),
            offenders,
        )
    }

    // ── 取消不是失败 ─────────────────────────────────────────────────────────

    /**
     * [CancellationException] 必须原样重抛，**不得**记成一条 `Failed`。
     *
     * 理由与 `AppNavigator.flushBestEffort` 那处相同：把取消当普通失败吞掉，协程会在**已取消**
     * 的状态下继续干活（继续复制下一个 33 MiB 的文件），而调用方以为自己已经停下了。
     *
     * 变异对照（实测）：把 `importOne` 里 `catch (cancellation: CancellationException)` 那支
     * 删掉 ⇒ **红 1 条**：`取消必须原样重抛，不许变成 Failed
     * expected:<java.util.concurrent.CancellationException: 测试里主动取消> but was:<null>`
     * ——`but was:<null>` 就是"没抛，被吞成 `Failed` 了"。
     */
    @Test
    fun cancellationIsNotSwallowedAsAFailure() = runTest {
        sourceFile("会被取消.txt", "正文\n")
        val source = localSource()
        val boom = CancellationException("测试里主动取消")
        val cancelling = object : tech.illusion.inkspace.book.BookParser {
            override fun sniff(file: File) = true
            override fun parseMeta(file: File): BookMeta = throw boom
            override fun parse(file: File) = error("用不到")
        }

        val thrown = runCatching {
            importer(source, parsers = listOf(cancelling)).importOne(entryOf("会被取消.txt", source))
        }.exceptionOrNull()

        assertEquals("取消必须原样重抛，不许变成 Failed", boom, thrown)
        assertEquals("取消也不该留下副本", emptyList<String>(), destFiles())
    }

    /**
     * 非 `IOException` 的意外（`LocalFileSource` 对未注册 `rootId` 抛
     * `IllegalArgumentException`）也要被收成一条 `Failed`，而不是把整批炸掉。
     *
     * 这条同时说明 [ImportOutcome.Failed.reason] 为什么不收窄成 `IOException`。
     */
    @Test
    fun anUnexpectedNonIoFailureBecomesAFailedOutcomeInsteadOfPropagating() = runTest {
        sourceFile("好书.txt", "正文\n")
        val source = localSource()
        val strayRoot = SourcePath("没注册过的 root", listOf("好书.txt"))
        val entry = entryOf("好书.txt", source).copy(path = strayRoot)

        val failed = importer(source).importOne(entry) as ImportOutcome.Failed

        assertEquals(
            IllegalArgumentException::class.java,
            failed.reason::class.java,
        )
        assertEquals(emptyList<String>(), destFiles())
    }

    private companion object {
        const val ROOT = "下载"

        /** 注入的体积上限。够小，造夹具是一瞬间的事；默认 32MiB 由 `book-core` 自己钉。 */
        const val TINY_LIMIT = 64L

        /** 注入的时钟。断的是绝对值，不是"两边相等"。 */
        const val FIXED_NOW = 1_700_000_000_000L
    }
}
