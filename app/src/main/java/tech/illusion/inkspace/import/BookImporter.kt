package tech.illusion.inkspace.import

import kotlinx.coroutines.CancellationException
import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.BookParser
import tech.illusion.inkspace.contentHash
import tech.illusion.inkspace.source.FileSource
import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.source.SourcePath
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * 把**一个**源文件变成书库里的一本书。批量、队列、重试、通知都不在这里
 * （那是 Task 5 的 `ImportQueue` 与 Task 10 的 `ImportWorker`）。
 *
 * ## ★ 五步的顺序，以及它**为什么不是 spec §6 那个顺序**
 *
 * spec §6 的流水线原文是「勾选文件 → 导入队列 → **复制/下载到私有目录** → **sniff 识别真实
 * 格式** → parseMeta 提取元数据与封面 → 入库 → 书库卡片出现」，也就是**先复制、后判断**。
 * 本实现有意改成：
 *
 * ```text
 * ① 预判去重（名 + 大小 + 改时间，只看源，零 I/O）        → Skipped
 * ② 可读性探测（一次真实读取尝试，见下面 P3 段）           → Failed
 * ③ 遍历候选解析器 sniff（只读源文件头 4096 字节）         → Failed（BookRejection.of）
 * ④ parseMeta（源文件，含 32MiB 守卫）                     → Failed（BookTooLargeException）
 * ⑤ 复制到私有目录 → contentHash(副本) → 确认去重 → 定名   → Imported / Skipped
 * ```
 *
 * 三条理由，每条都指得到一处既有契约：
 *
 * 1. **不要为一个必然被拒的文件先付出复制成本。** spec 那个顺序会让一个 33 MiB 的超限文件
 *    **先落一份完整副本再报错**，而 `BookParser.parseMeta` 的 `@throws` 之所以要求
 *    `parseMeta` 也施加那道 32MiB 守卫，正是为了"导入阶段就该失败"
 *    （`book-core-contracts.md` §5.2 第 3 条）。**照 spec 写等于让那道守卫来不及生效。**
 * 2. **本项目的源可以直接寻址。** `LocalFileSource` 读的是 `java.io.File`，所以 ③④ 能在
 *    **源文件**上跑。spec 那个顺序的隐含前提是"源不可寻址、必须先落地"——那是 SAF
 *    `content://` 或 SMB 的前提，不是本轮的前提。这个前提在本类里的落点是
 *    [localFileOf]，它**只能由 `LocalFileSource` 满足**（见其 `localFile` 的 KDoc），
 *    于是 M6 的 `SmbFileSource` 在类型上就无法悄悄沿用这个顺序。
 *    ⚠️ **M6 加 SMB 时这个顺序必须重新裁决**：SMB 上"只读前 4096 字节"是一次网络往返，
 *    可能反而不如整体下载划算。同一条提醒也写在 `FileSource.copyTo` 的 KDoc 上。
 * 3. **哈希必须在体积守卫之后**（H-4）。`File.contentHash` 的 KDoc 写明它无论文件多大都
 *    读完整个文件、且不该有自己的上限，所以调用方必须先让 `BookTooLargeException` 那道闸
 *    跑完；`AppNavigator.open` 的 `sniff → parse → bookIdOf` 就是为此排的，哨兵是
 *    `anOversizedFileIsRejectedWithoutHashingIt`（1 ms 内报错）。⑤ 排在 ④ 之后，
 *    这条性质被**结构性地继承**，本侧的复现哨兵是
 *    `anOversizedFileIsRejectedWithoutBeingCopiedOrHashed`。
 *    **不要把 ⑤ 挪回 ④ 之前。**
 *
 * ### ⚠️ 一个必须显式接受的代价：TOCTOU（④ 看源、⑤ 哈希副本）
 *
 * ④ 在**源文件**上跑 `parseMeta`，⑤ 在**副本**上算哈希。两者之间源文件可能被换掉。
 * 判据是"**副本的哈希才是书的身份**"（书库里存的是副本，读的也是副本），所以窗口的后果是
 * "导进来的是换后的内容、但已被换前的 meta 描述过"——影响限于书名 / 作者的显示，
 * 正文与进度都对着副本，不会错位。**哨兵状态：无**（在纯 JVM 下要稳定造出这个窗口，
 * 得往 `copyTo` 里注入钩子，那个夹具比它守的东西复杂）。
 * 同构的已知缺口还有 `LocalFileSource.copyTo` 与 `TxtParser` 的体积守卫，见前者的 KDoc。
 *
 * ### ★ P3：可读性只能由**一次真实读取尝试**判定
 *
 * ② 这一步不是多余的。Task 1 在 PICO OS 6 上实测（`m2-preflight.md` §4）：未授予
 * `MANAGE_EXTERNAL_STORAGE` 时，`/sdcard/Download` 下的文件 `exists()` 与 `canRead()`
 * **都返回 `true`**，而真正去读会抛 `FileNotFoundException: EACCES`。没有 ② 的话，那个
 * `EACCES` 会从 ③ 的 `TxtParser.sniff`（它内部 `inputStream()`）里裸着漏出来，被
 * [importOne] 的兜底 catch 记成一条 `FileNotFoundException`——用户看到的是一句英文路径，
 * 而不是一句面向人的中文。哨兵：`anUnreadableFileIsRejectedWithAClassifiedReasonNotARawIoError`。
 *
 * ### [probeReadable] 与 [BookRejection] 的分工
 *
 * - `FileSource.probeReadable` 回答**"这个路径读得动吗"**，判据必须是真实读取。它的契约
 *   明说它**不区分**"不存在"与"存在但没权限"——"区分是 Task 3 `BookRejection` 的事"。
 * - [BookRejection] 回答**"为什么不收"**，也就是给用户的那句话。
 *
 * 本类因此把**两个**"不收"的入口（② 说读不动、③ 说没有解析器认它）汇到**同一次**
 * `BookRejection.of(sourceFile)` 调用上，且**不对返回的类做任何判断**。
 *
 * ⚠️ 那条**曾经"正在审查中"的判据洞已经结案**（M2 Task 11），结论与预估**有一处不同**，
 * 如实记下来：
 *
 * - **审查确认**（设备实测）：未授权时 `isFile` 返回 `true`、`length()` 返回**真实长度**，
 *   而 `open` 抛 `EACCES`。于是这样的文件确实会穿过 `BookRejection.of` 的前两支、落到 `else`，
 *   被说成"格式不支持（内容不像文字）"——**原因是错的，不只是不够具体**。
 * - **修法**：`BookRejection.of` 补了第三支（一次**真实读取**），新类
 *   `BookFileUnreadableException`。判据仍然长在 `BookRejection` 里，本类没有自己再造一套。
 * - **⚠️ 与预估不同的地方**：本类的生产代码**并非"一行都不用改"**。分支数量确实不敏感
 *   （② 与 ③ 仍然汇到同一次 `BookRejection.of`，本类仍不对返回的类做判断），但新异常的
 *   **文案分两支**（未授权 / 已授权但读不动），而"授权了没有"这个事实本类原先拿不到。
 *   所以多了一个构造参数 [storageGranted]。它**不参与判定**，只决定跟用户说哪句话。
 *
 * ### ⚠️ KNOWN LIMITATION：`BlankBookFileException` 在导入期检测不到
 *
 * **沿用 `BookRejection` 已记的那条，本任务不另立一份、也不修它。** 判据是
 * `parse().blocks.isEmpty()`，而导入**只跑 `parseMeta`**，于是一个只含空白字符的 `.txt`
 * 会被**导入成功**，在书库里变成**一张永远打不开的卡片**——这明知违反
 * `book-core-contracts.md` §5.2 第 3 条那句话的精神（"书库里多一张永远打不开的卡片，
 * 比当场报错更糟"）。完整的三条候选修法与它们各自的代价见 [BookRejection] 的 KDoc 末段；
 * 本轮选"接受"，理由是唯一能挡住它的修法都要求导入期读全文，那是把 `parseMeta`（快路径）
 * 与 `parse`（慢路径）的分工推倒，属架构决定而非补丁。
 * 钉成可执行文档的是
 * `KNOWN LIMITATION - a whitespace only file imports successfully and only fails when opened`
 * ——它同时断言同一个文件走 `AppNavigator.open` 会拿到那句"没有可读的文字"。
 * **谁将来修掉它，那条会红；那时请连注释一起改，不要把断言调宽松。**
 *
 * @param fileSource 源。只用到 [FileSource.probeReadable] 与 [FileSource.copyTo]；
 *   列目录是选择器（Task 11）的事，本类拿到的已经是一个 [SourceEntry]。
 * @param parsers 候选解析器，**按优先级排列**，第一个 `sniff` 说是的胜出。
 *   当前只有 `TxtParser` 一个，所以"遍历"此刻是死代码——正因为是死代码才必须有哨兵
 *   （`parserCandidatesAreTriedInOrderAndTheFirstMatchWins`），否则 M4 加 EPUB/PDF 时
 *   才发现遍历写错了。**那条钉的是死代码的行为，将来它变红请连这段注释一起改。**
 * @param destDirOf 副本落在哪。生产传 `context.filesDir.resolve("books")`。
 *   ⚠️ **不要用 `getExternalFilesDir`**：那是 `/sdcard/Android/data/<pkg>/files/`，
 *   M1 的推书目录——`adb` 与用户都能改，而且 `connectedAndroidTest` 收尾会把它整个删掉
 *   （`device-pipeline.md` §3.4(b)），于是一次 instrumented 跑完书库里的书全没了。
 *   书库的副本必须在 `filesDir`（内部存储），这也是 spec §3.5 与用户确认过的
 *   "原书复制进应用私有目录"。
 * @param localFileOf `SourcePath` → 本地 `File`。**③④ 能跑在源文件上全靠它**，
 *   见上面理由 2。生产传 `localFileSource::localFile`。
 * @param isAlreadyImported 内容哈希去重（⑤）。
 *   ⚠️ 计划里写的是 `existingIds: Set<String>`，这里改成 suspend 谓词，两条理由：
 *   一次快照的 `Set` 在**批量导入过程中**不会增长（同一批里有两份同内容的文件，第二份
 *   查不到第一份，两条 `Imported` 撞同一个主键），而 Room 的查询是 `suspend`。
 *   测试仍然可以传 `{ it in existingIds }`，所以计划那个形状是本参数的一个特例。
 * @param wasAlreadySeen 预判去重（①）。判据是"名 + 大小 + 改时间"，全部取自 [SourceEntry]，
 *   **零 I/O**。⚠️ 它守的是**成本**而不是正确性：删掉这一步，结论仍然是 `Skipped`
 *   （⑤ 会兜住），只是白复制、白哈希一次。所以哨兵
 *   `theCheapPrecheckSkipsWithoutEvenOpeningTheFile` **只能**断"没付出成本"，
 *   不能断"结论不同"。默认 `{ false }`：不知道就不跳过，代价是成本而不是错误。
 * @param hashOf 算 bookId 的 seam。默认是真实的 `File.contentHash()`（流式 SHA-256）。
 *   测试注入一个**记录被哈希文件名**的探针，那是 H-4 顺序断言唯一的可观测量。
 * @param clock 取时间。`importedAt` / `failedAt` 都从这里来，注入才能断绝对值。
 * @param storageGranted `MANAGE_EXTERNAL_STORAGE` 给了吗。**只往下传给 `BookRejection.of`，
 *   本类自己一次都不读它**——它挑的是 `BookFileUnreadableException` 两支文案里的哪一支，
 *   与"收不收"无关。生产接线传 `StorageAccess.real()::granted`（`:source`）。
 *
 *   ⚠️ 默认 `{ true }` 会让"未授权"的文件拿到"已授权但读不动"那句话，也就是**说错**。
 *   默认值只是为了不迫使每个既有测试都改一行；**生产接线必须显式传**。
 *   ⚠️ 本类**不许**因为它是 `false` 就弹 UI 或起 Intent：那是权限门
 *   （`ui/picker/PermissionGate`）的事，本类只返回一个可分辨的 [ImportOutcome.Failed]。
 */
class BookImporter(
    private val fileSource: FileSource,
    private val parsers: List<BookParser>,
    private val destDirOf: () -> File,
    private val localFileOf: (SourcePath) -> File,
    private val storageGranted: () -> Boolean = { true },
    private val isAlreadyImported: suspend (bookId: String) -> Boolean = { false },
    private val wasAlreadySeen: suspend (entry: SourceEntry) -> Boolean = { false },
    private val hashOf: (File) -> String = { it.contentHash() },
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * 导一个文件。**全程不抛**，一律返回 [ImportOutcome]。
     *
     * ⚠️ 唯一的例外是 [CancellationException]，它必须原样重抛。理由与
     * `AppNavigator.flushBestEffort` 那处相同：把取消当成一次普通失败吞掉，会让协程在
     * **已取消**的状态下继续干活（继续复制下一个 33 MiB 的文件），而调用方以为自己停下了。
     * 哨兵：`cancellationIsNotSwallowedAsAFailure`。
     *
     * 兜底 catch 的是 `Exception` 而不是 `Throwable`：`Error`（`OutOfMemoryError` 之类）
     * 记成一条"导入失败"卡片毫无意义，让它往上炸。
     */
    suspend fun importOne(entry: SourceEntry): ImportOutcome =
        try {
            runPipeline(entry)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            ImportOutcome.Failed(
                sourcePath = entry.path,
                fileName = entry.name,
                reason = failure,
                failedAt = clock(),
            )
        }

    /** 五步本体。抛出的一切由 [importOne] 转成 [ImportOutcome.Failed]。 */
    private suspend fun runPipeline(entry: SourceEntry): ImportOutcome {
        // ① 预判去重：零 I/O，守成本不守正确性（见 wasAlreadySeen 的文档）。
        if (wasAlreadySeen(entry)) {
            return ImportOutcome.Skipped(entry.path, entry.name, bookId = null)
        }

        val sourceFile = localFileOf(entry.path)

        // ② 可读性：一次真实读取尝试。不得换成 exists() / canRead()，见类 KDoc 的 P3 段。
        // ③ sniff：遍历候选解析器，全说不是才拒。
        // 两个入口汇到同一次 BookRejection.of，且不对返回的类做判断——分支数量敏感性为零。
        if (!fileSource.probeReadable(entry.path)) throw BookRejection.of(sourceFile, storageGranted)
        val parser = parsers.firstOrNull { it.sniff(sourceFile) }
            ?: throw BookRejection.of(sourceFile, storageGranted)

        // ④ parseMeta 在**源文件**上跑，两件事都指着它：32MiB 守卫要在复制之前生效，
        //    而 title 是源文件的 nameWithoutExtension（跑在副本上会得到一串哈希）。
        val meta = parser.parseMeta(sourceFile)

        // ⑤ 复制 → 哈希 → 去重 → 定名。
        val destDir = destDirOf()
        val staged = File(destDir, STAGING_PREFIX + UUID.randomUUID() + STAGING_SUFFIX)
        var staying = false
        try {
            // 目标名字不能用源文件名（不同目录的同名文件会互相覆盖），也还不能用 bookId
            // ——它到下一行才存在。所以先复制到一个临时名，算完哈希再 renameTo。
            val written = fileSource.copyTo(entry.path, staged)
            val bookId = hashOf(staged)
            if (isAlreadyImported(bookId)) {
                // 副本必须删掉。留着它就是一次静默泄漏：文件谁也不认识（不在 books 表里），
                // 只有内部存储的占用在慢慢涨。哨兵 aDuplicateIsSkippedAndItsCopyIsDeleted
                // 断的是"目标目录里一个文件都不剩"，而不是 !staged.exists()。
                return ImportOutcome.Skipped(entry.path, entry.name, bookId)
            }
            val dest = File(destDir, bookId + "." + extensionOf(entry.name, meta.format))
            if (!staged.renameTo(dest)) {
                // 同目录内 rename 正常不会失败；失败时不要退化成"再复制一遍"，那会丢掉
                // "目标目录里只有定了名的副本"这条性质。
                throw IOException("renameTo 失败：$staged -> $dest")
            }
            staying = true
            return ImportOutcome.Imported(
                sourcePath = entry.path,
                fileName = entry.name,
                bookId = bookId,
                title = meta.title,
                author = meta.author,
                format = meta.format,
                destFile = dest,
                // 用 copyTo 返回的字节数，不是 entry.sizeBytes，见 Imported.sizeBytes 的文档。
                sizeBytes = written,
                importedAt = clock(),
            )
        } finally {
            // 走到这里 staged 只有两种命运：已改名（staying），或者必须消失。
            // Skipped 那条 return 也会经过这里，所以重复的副本在同一处被清掉。
            if (!staying) runCatching { staged.delete() }
        }
    }

    /**
     * 副本的扩展名。优先照源文件名，因为用户在文件管理器里看到的是那个后缀；源文件没有
     * 后缀时才回落到格式的规范后缀。**统一小写**，否则同内容的 `A.TXT` 与 `a.txt`
     * 会在目标目录里变成两个文件、而 bookId 相同（去重靠 [isAlreadyImported] 兜住，
     * 但目录里躺两份就是白占地方）。
     */
    private fun extensionOf(fileName: String, format: BookFormat): String {
        val fromName = fileName.substringAfterLast('.', "")
        if (fromName.isNotEmpty()) return fromName.lowercase(Locale.ROOT)
        return when (format) {
            BookFormat.TXT -> "txt"
            BookFormat.MARKDOWN -> "md"
            BookFormat.EPUB -> "epub"
            BookFormat.PDF -> "pdf"
        }
    }

    private companion object {
        /**
         * 临时名的前缀与后缀。刻意与 `LocalFileSource.copyTo` 自己那层
         * `.inkspace-part` **不同**：那一层管"写一半的文件不要顶掉目标"，这一层管
         * "还不知道叫什么的副本"。两层同名会让清理逻辑互相踩。
         */
        const val STAGING_PREFIX = "importing-"
        const val STAGING_SUFFIX = ".staged"
    }
}
