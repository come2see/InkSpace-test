package tech.illusion.inkspace.import

import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.source.SourcePath
import java.io.File

/**
 * 一个文件走完一次 [BookImporter.importOne] 的结果。**三态，不是"成功/异常"两态。**
 *
 * ### 为什么"跳过"必须是一个独立的态，而不是"成功"的一种
 *
 * spec §6 要求导入结束后列出失败项，而"这本已经在库里了"**不是失败**——把它塞进
 * [Failed] 会让书库页多出一张需要用户动手的错误卡（`ImportFailureEntity` 的每一行都是
 * spec §7.5 那种"显示错误态并可重试"的卡），而用户什么也不需要做。反过来把它塞进
 * [Imported] 则会让"这次导进来几本"这个数字虚高，且调用方会去插一行重复的 `BookEntity`。
 *
 * ### 为什么三个态都**不含** `BookEntity`
 *
 * `:app` 的导入器不写库。入库是 Task 5 / Task 13 的接线，理由是"哪个 `BookRepository`、
 * 哪个事务边界"是队列的问题而不是单文件的问题；而单文件导入器要能在纯 JVM 下不带 Room
 * 地测完（`:app` 的 `testImplementation` 有 room-runtime，但那是给假 DAO 用的，
 * 不代表导入器该认识 Room）。所以这里给的是**构造 `BookEntity` 需要的全部字段**，
 * 由调用方拼装。
 *
 * ### ⚠️ [Imported] 里**没有** charset 字段，这是承重的
 *
 * `parseMeta` 那一份 charset 只看了源文件头部 4096 字节（`book-core-contracts.md` §2.1、
 * `BookMeta.charset` 的 KDoc）。把它传下去、被 `BookEntity` 存住、下次开书时拿去解全书，
 * 症状是**整本乱码而且不报错**。所以本类**刻意只透传 title / author / format**，
 * 把 `BookMeta` 整个对象挡在导入器里面。
 * 哨兵：`theCharsetFromParseMetaIsNotPersisted`（用反射断言字段名里没有 charset，
 * 并同时断言那份 charset 确实被探测出来了——否则那条断言对一个空类也会绿）。
 */
sealed interface ImportOutcome {

    /** 源里的那一项，供调用方回填 `addedAtSourcePath` 与失败项重试。 */
    val sourcePath: SourcePath

    /** 源文件名（不含路径）。失败卡与去重日志都按它显示。 */
    val fileName: String

    /**
     * 导进来了。副本已经在私有目录里，名字是 `<bookId>.<ext>`。
     *
     * @param bookId 副本内容的 SHA-256（小写十六进制），即 `BookEntity.id`。
     *   **是副本的哈希，不是源文件的**——见 [BookImporter] KDoc 的 TOCTOU 段。
     * @param title `parseMeta` 给的书名。TXT 上等于**源文件**的 `nameWithoutExtension`，
     *   所以 ③ 必须跑在源文件上（跑在副本上会把书名变成一串哈希）。
     * @param destFile 私有目录里的副本。`BookEntity.filePath` 存它的绝对路径。
     * @param sizeBytes `FileSource.copyTo` 返回的**实际写入字节数**，不是
     *   `SourceEntry.sizeBytes`（后者是列目录那一刻的 `File.length()`，与真正写下去的
     *   字节数之间有一个 TOCTOU 窗口，而"总占用"要的是磁盘上真实存在的那个数）。
     */
    data class Imported(
        override val sourcePath: SourcePath,
        override val fileName: String,
        val bookId: String,
        val title: String,
        val author: String?,
        val format: BookFormat,
        val destFile: File,
        val sizeBytes: Long,
        val importedAt: Long,
    ) : ImportOutcome

    /**
     * 库里已经有这本了，什么也没做（副本若已落盘则已被删掉）。
     *
     * @param bookId 命中内容哈希时是那个哈希；命中**预判去重**（①，只看名+大小+改时间）
     *   时为 `null`——那一步刻意不付出哈希成本，所以它拿不到 bookId。
     *   ⚠️ **不要拿这个字段去断言"① 生效了"**：① 只省成本、不改结论，见
     *   [BookImporter] KDoc 与 `theCheapPrecheckSkipsWithoutEvenOpeningTheFile`。
     */
    data class Skipped(
        override val sourcePath: SourcePath,
        override val fileName: String,
        val bookId: String?,
    ) : ImportOutcome

    /**
     * 拒收了。**没有 bookId**（哈希从未算出来），所以它进 `import_failures` 而不是 `books`
     * ——见 `ImportFailureEntity` 的 KDoc。
     *
     * @param reason 类型是 `Throwable` 而不是 `IOException`：导入期**可达**的四类
     *   （`BookFileMissingException` / `EmptyBookFileException` /
     *   `UnsupportedBookFormatException` / `BookTooLargeException`）确实都是 `IOException`，
     *   但 [BookImporter.importOne] 的契约是"全程不抛"，而 `FileSource` 的实现可以抛
     *   `IllegalArgumentException`（`LocalFileSource` 对未注册的 `rootId` 就是这样）。
     *   把签名收窄成 `IOException` 会逼导入器把那类异常**吞掉或改写**，两者都更糟。
     *   `message` 直接面向用户，可上屏（`ImportFailureEntity.reason`）；类简名进
     *   `ImportFailureEntity.reasonClass`。
     */
    data class Failed(
        override val sourcePath: SourcePath,
        override val fileName: String,
        val reason: Throwable,
        val failedAt: Long,
    ) : ImportOutcome {

        /**
         * `ImportFailureEntity.reasonClass` 的**口径本体**：`reason` 的**类简名，逐字**。
         *
         * ### 为什么这个口径要在这里定下来，而不是留给入库那一步
         *
         * `reasonClass` 是"给统计与重试策略用（**不上屏**）"的字段，也就是说它是一个
         * **会被代码比较**的值。三处既有夹具（`:data` 的 `BookRepositoryTest`、
         * `LibraryQueriesRoundTripTest`、`MigrationV1ToV2Test`）里写的是 `"UnsupportedFormat"`
         * ——那**不是任何异常类的真名**（真名是 `UnsupportedBookFormatException`）。
         * 夹具只是"某个字符串"，本身没错；但入库那一步一旦按夹具去拼，重试策略就会去比一个
         * 永远匹配不上的值，而且**没有任何东西会让它变红**。所以口径由产出方定，取值只有一处。
         *
         * 导入期**可达**的取值恰是这五个（完整论证见 [BookRejection] 的 KDoc）：
         *
         * - `BookFileMissingException`
         * - `EmptyBookFileException`
         * - `BookFileUnreadableException` ← M2 Task 11 加的第五个。它是"没权限 / 读不动"，
         *   在此之前这类文件会被说成 `UnsupportedBookFormatException`（"内容不像文字"），
         *   而那是**假话**：`isFile` / `length()` 在未授权时会说谎（`m2-preflight.md` §4）。
         * - `UnsupportedBookFormatException`
         * - `BookTooLargeException`
         *
         * ⚠️ **不要把这五个记成"恰好五类"。** `reason` 的类型是 `Throwable`，所以意外
         * （例如 `LocalFileSource` 对未注册 `rootId` 抛的 `IllegalArgumentException`）也会
         * 落到这里，得到 `"IllegalArgumentException"`。那是**期望行为**：统计里出现一个不认识
         * 的类名，比把它塞进某个认识的类名里更有信息。
         * 由 `theReasonClassIsTheVerbatimSimpleNameOfTheReachableRejectionClasses` 钉住这四个
         * 可达值的**绝对**取值。
         */
        val reasonClass: String get() = reason::class.java.simpleName
    }
}
