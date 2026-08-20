package tech.illusion.inkspace

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.BookMeta
import tech.illusion.inkspace.book.BookParser
import tech.illusion.inkspace.book.BookTooLargeException
import tech.illusion.inkspace.book.Chapter
import tech.illusion.inkspace.book.Paragraph
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.TxtParser
import tech.illusion.inkspace.data.ProgressDao
import tech.illusion.inkspace.data.ProgressEntity
import tech.illusion.inkspace.data.ProgressRepository
import tech.illusion.inkspace.ui.reader.ReaderViewModel
import java.io.File
import java.io.IOException

/**
 * [AppNavigator] 的导航时序回归。
 *
 * 时序那几条用替身解析器与替身 DAO，[File] 只当"名字 + 身份"用（[AppNavigator] 的 `bookIdOf`
 * 被替换成 `nameWithoutExtension`，所以不碰磁盘）。所有解析都跑在 `StandardTestDispatcher` 上，
 * 于是整条链路在虚拟时间里单线程推进，时序断言是确定的而不是碰运气。
 *
 * **文件末尾那几条例外**：`sniff` 的判据、`parse` 的大小守卫、以及
 * "`sniff` → `parse` → `bookIdOf`"的顺序，只有对着**真实** `TxtParser` 和**真实文件**才测得到
 * （[TableParser] 的 `sniff` 恒为 `true`，拿它测这些等于测夹具）。那几条用 [tmp] 造临时文件，
 * 仍然是纯 JVM、不需要设备。
 *
 * ### 本文件真正要守的是"离开阅读器时 flush"，**不是** [AppNavigator.open] 的预 flush
 *
 * `ProgressRepository` 的待写值只有一格、不按 bookId 分桶（它的契约第 3 条），而"离开阅读器"
 * 不触发 `Activity.onPause`。所以 M1 验收标准第 6 条（退出重进位置不丢）压在这条**生产路径**上：
 *
 * ```
 * 读 A → 点"‹ 书架"（back() 清状态后 flush A）→ 书架 → 点 B（open(B) 在 gate 外排队）
 * ```
 *
 * 承重的用例是 [leavingTheReaderThenOpeningAnotherBookFlushesFirst]（顺序，走生产路径）与
 * [leavingTheReaderFlushesBeforeTheNextBookCanBeOpened]（并发，钉 `gate`）。
 *
 * [switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed] 守的是
 * `reader != null` 时直接换书——**当前 UI 走不到**（`AppRoot` 只在书架分支里调 `open`），
 * 它是给 M2 的前向护栏。别把验收第 6 条记在它头上。
 *
 * [eventLog] 让"flush 有没有发生、发生在构造下一本的 ViewModel 之前还是之后"成为可断言的事实。
 *
 * 每条用例的变异对照记在 task-11-report.md。
 */
class AppNavigatorTest {

    /**
     * 时序探针：flush（`upsert` 落到假 DAO）与"下一本书的 ViewModel 被构造"按发生顺序写进这里。
     *
     * 只有**顺序**能区分"await 了 flush"与"忘了 await / 顺序写反了"，单看"有没有 flush 过"
     * 两种实现都会绿。
     */
    private val eventLog = mutableListOf<String>()

    private val dao = LoggingProgressDao(eventLog)
    private val repo = ProgressRepository(dao)

    private fun book(title: String) = ParsedBook(
        meta = BookMeta(title = title, format = BookFormat.TXT),
        chapters = listOf(Chapter(title = "第一章", startBlock = 0)),
        blocks = listOf(Paragraph("正文" + title)),
    )

    /** 只按文件名分派：`parse` 抛什么、还是给一本好书，全在这张表里。 */
    private class TableParser(private val table: Map<String, () -> ParsedBook>) : BookParser {
        override fun sniff(file: File) = true

        override fun parseMeta(file: File) =
            BookMeta(title = file.nameWithoutExtension, format = BookFormat.TXT)

        override fun parse(file: File): ParsedBook =
            (table[file.name] ?: error("测试夹具没给 ${file.name} 配解析结果")).invoke()
    }

    /**
     * 记录每一次 `upsert` 的假 DAO。
     *
     * ### [upsertDelayMillis] 只对**串行化**那一条承重（实测，别推广）
     *
     * 它是 `flush` 路径上**唯一**的挂起点：`ProgressRepository.flush` 的 `Mutex` 在无竞争时走
     * `tryLock` 快路径不挂起，所以 `upsertDelayMillis = 0` 时整个 `flush` 是同步跑完的。
     *
     * 实测（把两处 `= 50` 改成 `= 0` 后重跑变异矩阵）：
     *
     * - `leavingTheReaderFlushesBeforeTheNextBookCanBeOpened`：**依赖它**。去掉 delay 之后，
     *   即使把 [AppNavigator] 的那把 `Mutex` 整个删掉，这条也**全绿**——因为 `back()` 不再挂起，
     *   并发的 `open(B)` 根本没有机会插进去。
     * - `switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed`：**不依赖它**。
     *   delay=0 时删掉换书前的 flush 仍然稳定变红（事件序列少了一项，不是顺序问题）。
     *
     * 所以这个字段的作用是"把并发窗口撑开到虚拟时间里可观测"，不是"让顺序断言普遍有鉴别力"。
     */
    private class LoggingProgressDao(private val log: MutableList<String>) : ProgressDao {
        val stored = mutableMapOf<String, ProgressEntity>()
        var upsertDelayMillis: Long = 0

        override suspend fun upsert(progress: ProgressEntity) {
            if (upsertDelayMillis > 0) delay(upsertDelayMillis)
            stored[progress.bookId] = progress
            log += "flushed:${progress.bookId}"
        }

        override suspend fun byBook(bookId: String): ProgressEntity? = stored[bookId]
    }

    private fun navigator(
        table: Map<String, () -> ParsedBook>,
        dispatcher: TestDispatcher,
    ) = AppNavigator(
        parser = TableParser(table),
        progressRepo = repo,
        parseDispatcher = dispatcher,
        bookIdOf = { it.nameWithoutExtension },
        readerFactory = { parsed, id ->
            eventLog += "created:$id"
            ReaderViewModel(parsed, repo, id)
        },
    )

    /**
     * 只有 sniff / 大小守卫那三条用真实 [tech.illusion.inkspace.book.TxtParser] 的用例需要真文件。
     * 其余用例的 [File] 仍然只当"名字 + 身份"用，不碰磁盘。
     */
    @get:Rule
    val tmp = TemporaryFolder()

    /** 每次 `bookIdOf` 调用都记一笔——用来断言"超限文件没有被白哈希一遍"。 */
    private val hashedFiles = mutableListOf<String>()

    /**
     * 用**真实**解析器的 navigator。sniff 的判据、`parse` 的大小守卫、以及 `open` 里
     * `sniff → parse → bookIdOf` 的顺序都只有对着真实实现才测得到——[TableParser] 的
     * `sniff` 恒为 `true`，用它测这些等于测夹具。
     */
    private fun realParserNavigator(
        parser: BookParser,
        dispatcher: TestDispatcher,
    ) = AppNavigator(
        parser = parser,
        progressRepo = repo,
        parseDispatcher = dispatcher,
        bookIdOf = {
            hashedFiles += it.name
            it.nameWithoutExtension
        },
        readerFactory = { parsed, id ->
            eventLog += "created:$id"
            ReaderViewModel(parsed, repo, id)
        },
    )

    private val fileA = File("A.txt")
    private val fileB = File("B.txt")

    private fun goodTable() = mapOf<String, () -> ParsedBook>(
        "A.txt" to { book("A") },
        "B.txt" to { book("B") },
    )

    @Test
    fun openingABookEntersTheReaderAndGoingBackReturnsToTheShelf() = runTest {
        val nav = navigator(goodTable(), StandardTestDispatcher(testScheduler))

        assertNull("初始状态应当在书架上", nav.state.value.reader)

        nav.open(fileA)
        val reader = nav.state.value.reader
        assertNotNull("打开一本好书之后应当在阅读页", reader)
        assertEquals("bookId 必须来自注入的 bookIdOf（文件名），不是别的什么", "A", reader!!.bookId)
        assertEquals(
            "块流必须原样来自解析结果，而不是被谁替换/清空过（夹具每本一段）",
            1,
            reader.book.blocks.size,
        )
        assertNull("成功打开时不应留下错误提示", nav.state.value.error)
        assertNull(
            "成功打开之后 opening 必须清掉，否则书架上会一直挂着「正在打开」",
            nav.state.value.opening,
        )

        nav.back()
        assertNull("返回之后应当回到书架", nav.state.value.reader)

        // 已经在书架上再返回一次：无操作，不得抛（back() 的 `?: return@withLock` 那一支）。
        nav.back()
        assertNull("在书架上再 back() 一次必须是无操作，不得把状态搅乱", nav.state.value.reader)
    }

    /**
     * **前向护栏，不是验收第 6 条的哨兵**：`reader != null` 时直接换书（不经过书架）。
     *
     * ### ⚠️ 当前 UI 走不到这条路径
     *
     * `AppRoot` 只在 `state.reader == null` 的分支里组合 `DevShelfScreen`，而 `open` 的唯一
     * 发起点就在那里。所以生产里唯一能让 `open` 看见非空 `reader` 的时机，是"点了 A、解析还没
     * 完成时又点了 B"——而那时 A 的 [ReaderViewModel] **从未被 `ReaderScreen` 组合过**、
     * `restore()` 没跑过，那一格待写值必然是空的，**那次 flush 是空转**。
     *
     * ### 那它为什么必须留着
     *
     * M2 的书库页一旦提供"阅读器内直接跳到另一本"（侧栏、目录、搜索结果），这条就**立刻变成
     * 主路径**，而它的失败是静默的（上一本的位置无声丢失）。**这不是 YAGNI，删掉它等于把一个
     * 已知会到来的缺陷预埋进去。**
     *
     * 验收第 6 条的哨兵是 [leavingTheReaderThenOpeningAnotherBookFlushesFirst]
     * 与 [leavingTheReaderFlushesBeforeTheNextBookCanBeOpened]。
     *
     * ### 夹具说明
     *
     * `repo.record(...)` 直接摆出"A 读到了 (7, 3)"——那正是 `ReaderViewModel.publish()` 落到
     * Repository 上的那**同一个**调用（它不做别的事），所以不必为这条时序断言搭整套分页夹具。
     * 断言的是**顺序**而不是"有没有写过"：写过但写在构造之后，B 的第一次 record 已经把那一格
     * 冲掉了。
     */
    @Test
    fun switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed() = runTest {
        val nav = navigator(goodTable(), StandardTestDispatcher(testScheduler))
        nav.open(fileA)

        repo.record("A", Anchor(blockIndex = 7, charOffset = 3), 0.42f)
        dao.upsertDelayMillis = 50
        eventLog.clear()

        nav.open(fileB)

        assertEquals(
            "换书必须先把 A 落盘再构造 B 的 ViewModel",
            listOf("flushed:A", "created:B"),
            eventLog,
        )
        val storedA = dao.stored["A"]
        assertNotNull("A 的进度必须真的进了库", storedA)
        assertEquals(7, storedA!!.blockIndex)
        assertEquals(3, storedA.charOffset)
    }

    /**
     * **M1 验收第 6 条的生产路径哨兵之一（并发那一半）**：`gate` 的串行化。
     *
     * [AppNavigator.back] 先清状态、后 flush，所以"返回"与"随后打开另一本"必须串行——否则
     * 新书的 ViewModel 可能在旧书的 flush 取到快照之前就把那一格待写值 record 掉。
     * `AppRoot` 里这两次导航是同一个作用域上两次独立的 `launch`，会在挂起点交错，不是纯理论。
     *
     * 这里让两次导航**并发**发起：`back()` 先拿到闸门并在假 DAO 的 `delay` 上挂起，
     * `open(B)` 必须一直等在闸门外。去掉那把 [kotlinx.coroutines.sync.Mutex] 则事件顺序翻转。
     *
     * ### ⚠️ 这条的鉴别力**依赖夹具的 `upsertDelayMillis`**
     *
     * 实测：把它改成 0 之后，即使把 `gate` 整个删掉这条也**全绿**（`flush` 全程不挂起，
     * 并发的 `open` 没机会插进去）。见 [LoggingProgressDao] 的 KDoc。承重的另一半是
     * [leavingTheReaderThenOpeningAnotherBookFlushesFirst]——它走顺序路径，**不依赖那段 delay**。
     */
    @OptIn(ExperimentalCoroutinesApi::class) // advanceUntilIdle
    @Test
    fun leavingTheReaderFlushesBeforeTheNextBookCanBeOpened() = runTest {
        val nav = navigator(goodTable(), StandardTestDispatcher(testScheduler))
        nav.open(fileA)

        repo.record("A", Anchor(blockIndex = 9, charOffset = 9), 0.9f)
        dao.upsertDelayMillis = 50
        eventLog.clear()

        launch { nav.back() }
        launch { nav.open(fileB) }
        advanceUntilIdle()

        assertEquals(
            "返回书架时那次 flush 必须挡住下一本书的 ViewModel",
            listOf("flushed:A", "created:B"),
            eventLog,
        )
        assertEquals("B", nav.state.value.reader?.bookId)
    }

    /**
     * **M1 验收第 6 条的生产路径哨兵（顺序那一半，也是最贴近真实操作的一条）**：
     *
     * ```
     * 读 A → 点"‹ 书架" → 书架 → 点 B
     * ```
     *
     * 与 [switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed] 结构相同，
     * 区别是中间**经过书架**——这正是 `AppRoot` 当前唯一允许的换书方式。
     *
     * 它**不依赖** [LoggingProgressDao.upsertDelayMillis]（这里刻意保持默认的 0）：两次导航是
     * 顺序 `await` 的，`back()` 里那次 flush 要么发生在 `open(B)` 之前，要么根本没发生。
     * 这就是它比并发那条更结实的地方。
     */
    @Test
    fun leavingTheReaderThenOpeningAnotherBookFlushesFirst() = runTest {
        val nav = navigator(goodTable(), StandardTestDispatcher(testScheduler))
        nav.open(fileA)

        repo.record("A", Anchor(blockIndex = 5, charOffset = 30), 0.25f)
        eventLog.clear()

        nav.back()
        nav.open(fileB)

        assertEquals(
            "经书架换书时，A 必须在 B 的 ViewModel 之前落盘",
            listOf("flushed:A", "created:B"),
            eventLog,
        )
        val storedA = dao.stored["A"]
        assertNotNull("A 的进度必须真的进了库", storedA)
        assertEquals("落盘的 blockIndex 必须是 record 进去的那个", 5, storedA!!.blockIndex)
        assertEquals("落盘的 charOffset 必须是 record 进去的那个", 30, storedA.charOffset)
    }

    @Test
    fun aParseFailureShowsAnErrorInsteadOfCrashingAndAnotherBookStillOpens() = runTest {
        val nav = navigator(
            mapOf<String, () -> ParsedBook>(
                "A.txt" to { throw IOException("磁盘炸了") },
                "B.txt" to { book("B") },
            ),
            StandardTestDispatcher(testScheduler),
        )

        // 不抛就是"没崩"——runTest 会把逃出去的异常当失败。
        nav.open(fileA)

        assertNull("解析失败时不得进入阅读页", nav.state.value.reader)
        assertNull("失败后 opening 必须清掉", nav.state.value.opening)
        assertEquals("无法打开《A》：磁盘炸了", nav.state.value.error)

        // 坏书只毒害它自己：紧接着打开好书必须照常成功，且错误提示消失。
        nav.open(fileB)
        assertEquals("B", nav.state.value.reader?.bookId)
        assertNull("成功打开之后必须清掉上一次的错误提示", nav.state.value.error)
    }

    /**
     * `TxtParser` 的 32MiB 守卫抛的 [BookTooLargeException] 自带面向用户的中文消息
     * （它的 KDoc 明说可直接展示）。这条钉住那句话真的到了 [AppState.error] 里，
     * 而不是被换成类名之类的占位。
     */
    @Test
    fun theBookTooLargeMessageReachesTheUser() = runTest {
        val boom = BookTooLargeException(
            fileName = "巨著.txt",
            actualBytes = 40L * 1024 * 1024,
            limitBytes = 32L * 1024 * 1024,
        )
        val nav = navigator(
            mapOf<String, () -> ParsedBook>("巨著.txt" to { throw boom }),
            StandardTestDispatcher(testScheduler),
        )

        nav.open(File("巨著.txt"))

        val shown = nav.state.value.error
        assertNotNull(shown)
        assertTrue(
            "错误提示里必须带上异常自己的中文消息，实际是：$shown",
            shown!!.contains("40.0 MB") && shown.contains("超过 InkSpace 单本 32.0 MB 的上限"),
        )
        assertNull(nav.state.value.reader)
    }

    // ── sniff 接进 open 路径 ────────────────────────────────────────────────────

    /**
     * **跨模块契约哨兵：`sniff` 必须真的挡在 `parse` 前面。**
     *
     * 三份并行审计查明的因果链（每环都查证过）：`DevShelfScreen` 按**扩展名**筛 `.txt`、
     * 从不调 `sniff`；[AppNavigator.open] 只在 `parse` **抛异常**时才设 [AppState.error]；
     * 而 `TxtParser.parse` 在这里**抛不出来**——探测器返回 null → 回落 UTF-8 →
     * `String(bytes, UTF_8)` 把不可解码字节换成 U+FFFD → 而 **U+0000 在 Java 里不算空白字符**，
     * 活过了 `splitParagraphs` 的 `trim` 与 `filter`。于是一个 NUL 密集的二进制改名成 `.txt`
     * 会被**当成一本乱码书正常打开**（上游那个样本实测 608 块、4 个"第 N 节"、NUL 比例 0.626；
     * 那两个数是**那一个样本**的性质，本条不复算它们）。
     *
     * `sniff` 本身一直是对的：本夹具的 NUL 比例是 **5/8 = 0.625**（`i % 8 < 5` 那五个字节为 0），
     * 远超 0.3 阈值 ⇒ 判二进制。缺的只是"有人去问它"。
     *
     * 断言的是**完整的错误文案**，不是"error 非空"：非空对"报错了但报的是别的原因"零鉴别力，
     * 而这条要守的恰恰是**分类**正确（spec 第 5 章）。
     *
     * 变异对照：删掉 `open` 里那句 `if (!parser.sniff(file)) throw …`，本条立刻变红——
     * 失败消息是 `reader` 非空 / `error` 为 null，也就是"它被当成书打开了"。
     */
    @Test
    fun aBinaryFileRenamedToTxtIsRejectedAsNotAText() = runTest {
        val disguised = tmp.newFile("看起来像书.txt")
        // 4096 字节里 5/8 是 NUL；开头两字节不是 UTF-16 BOM，所以走字节口径。
        disguised.writeBytes(ByteArray(4096) { i -> if (i % 8 < 5) 0 else (i % 250 + 1).toByte() })

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))
        nav.open(disguised)

        assertNull("非文本文件不得进入阅读页", nav.state.value.reader)
        assertNull("失败后 opening 必须清掉", nav.state.value.opening)
        assertEquals(
            "错因必须分类成\"这不是文本文件\"，而且是用户看得懂的一句话",
            "无法打开《看起来像书》：它看起来不是纯文本文件（内容不像文字）。" +
                "InkSpace 现在只能打开 TXT，请确认这个文件没有被改成 .txt，或先转换成纯文本再试。",
            nav.state.value.error,
        )
        assertTrue(
            "被 sniff 拒掉的文件不该走到构造 ViewModel 那一步，实际事件：$eventLog",
            eventLog.isEmpty(),
        )
    }

    /**
     * **已知边界，不是期望行为，也不要顺手去修。**
     *
     * `sniff` 的 NUL 密度判据只挡得住 NUL 密集的二进制，挡不住 ASCII 密集的容器格式：
     * 本夹具（JFIF 文件头的前 64 字节）NUL 比例 **9/64 ≈ 0.141**，PDF 头是 0.000，
     * 真实完整 JPEG 更低（上游实测 0.0249）——都低于 0.3，于是改名成 `.txt` 仍会被当书打开。
     *
     * 升级判据（例如加"不可解码字节比例"）是本项目**已两次裁掉**的投机复杂度：收益是挡住这种
     * 边角输入，代价是拿"GBK/Big5 短片段被判成不可解码"这类**假阴性**去换，而假阴性的后果是
     * 正常的书打不开，方向更糟。所以这条把现状钉成可执行文档——**谁将来升级判据，这里会变红，
     * 那时请连同这段注释一起改，而不是把断言调宽松。**
     *
     * 与 `book-core` 那条 `KNOWN LIMITATION - sniff mistakes ASCII-dense binaries…` 的分工：
     * 那条测判据本体（`looksLikeText`），本条测**完整的 `open` 路径**——也就是"上一条用例新加的
     * 那道 sniff 闸门没有顺带改变这类输入的结局"。
     */
    @Test
    fun `KNOWN LIMITATION - an ASCII dense binary renamed to txt still opens as a book`() = runTest {
        val jpeg = tmp.newFile("其实是张图.txt")
        jpeg.writeBytes(
            byteArrayOf(
                0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
                0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x48,
                0x00, 0x48, 0x00, 0x00, 0xFF.toByte(), 0xDB.toByte(), 0x00, 0x43,
                0x00, 0x08, 0x06, 0x06, 0x07, 0x06, 0x05, 0x08,
                0x07, 0x07, 0x07, 0x09, 0x09, 0x08, 0x0A, 0x0C,
                0x14, 0x0D, 0x0C, 0x0B, 0x0B, 0x0C, 0x19, 0x12,
                0x13, 0x0F, 0x14, 0x1D, 0x1A, 0x1F, 0x1E, 0x1D,
                0x1A, 0x1C, 0x1C, 0x20, 0x24, 0x2E, 0x27, 0x20,
            ),
        )

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))
        nav.open(jpeg)

        val reader = nav.state.value.reader
        assertNotNull("已知边界：ASCII 密集的容器格式当前仍会被当成书打开", reader)
        assertNull("而且不会报任何错——这正是这条边界的危害所在", nav.state.value.error)
        assertTrue("解析出来的是乱码块流，但确实非空", reader!!.book.blocks.isNotEmpty())
    }

    // ── 身份哈希与大小守卫的顺序 ────────────────────────────────────────────────

    /**
     * **顺序哨兵：`bookIdOf` 必须排在 `parse` 的大小守卫之后。**
     *
     * `contentHash` 对**整个文件**做 SHA-256（流式，所以不会 OOM，但耗时 O(文件大小)），
     * 而 `TxtParser.parse` 开头那道 32MiB 守卫是唯一会拒收大文件的地方。反过来排的话
     * （`bookIdOf(file) to parser.parse(file)` 就是反的，那是本轮之前的写法），一个 33MiB 的
     * 超限文件要白算一遍全量哈希才报"文件太大"，用户吃到一段毫无用处的延迟。
     *
     * 这是**性能而非正确性**问题，所以断言的是"哈希一次都没发生"这个可观测事实，
     * 而不是耗时。用注入的 `bookIdOf` 计数，不需要造 33MiB 文件。
     *
     * 变异对照：把 `open` 里那两句换回 `bookIdOf(file) to parser.parse(file)`，
     * 本条变红（`hashedFiles` 变成 `[巨著.txt]`）。
     */
    @Test
    fun anOversizedFileIsRejectedWithoutHashingIt() = runTest {
        val file = tmp.newFile("巨著.txt")
        file.writeBytes("第一段\n\n第二段\n".toByteArray())
        // 比文件小一个字节的上限：sniff 仍会说它是文本（sniff 不看大小上限，由 book-core 的
        // `sniff still recognizes an oversized file as text` 钉住），parse 则拒收。
        val tight = TxtParser(maxFileSizeBytes = file.length() - 1)

        val nav = realParserNavigator(tight, StandardTestDispatcher(testScheduler))
        nav.open(file)

        assertEquals(
            "超限文件不得被哈希——大小守卫必须先跑",
            emptyList<String>(),
            hashedFiles,
        )
        assertNull(nav.state.value.reader)
        val shown = nav.state.value.error
        assertNotNull(shown)
        assertTrue("错因必须是\"太大\"而不是别的分类，实际是：$shown", shown!!.contains("超过"))
    }

    /**
     * 反向对照：**没超限**的书必须照常被哈希一次并进阅读页。
     *
     * 少了这条，上一条会被一个"干脆不叫 `bookIdOf` 了"的改动骗过去
     * （`hashedFiles` 恒空 ⇒ 恒绿），而那会让所有书共用同一个 bookId。
     */
    @Test
    fun aBookWithinTheLimitIsHashedExactlyOnce() = runTest {
        val file = tmp.newFile("小书.txt")
        file.writeBytes("第一段\n\n第二段\n".toByteArray())

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))
        nav.open(file)

        assertEquals(listOf("小书.txt"), hashedFiles)
        assertEquals("小书", nav.state.value.reader?.bookId)
        assertEquals(2, nav.state.value.reader?.book?.blocks?.size)
    }
}
