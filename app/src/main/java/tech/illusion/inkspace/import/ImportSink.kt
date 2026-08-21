package tech.illusion.inkspace.import

import tech.illusion.inkspace.data.BookDao
import tech.illusion.inkspace.data.BookEntity
import tech.illusion.inkspace.data.ImportFailureDao
import tech.illusion.inkspace.data.ImportFailureEntity
import tech.illusion.inkspace.source.SourcePath
import java.util.Locale

/**
 * 把一次 [ImportOutcome] 落进 Room。**这是 `BookImporter` 与书库表之间唯一的那一步**
 * （Task 13 的接线）。
 *
 * ## 为什么它是一个独立的类而不是接线里的三行 `when`
 *
 * 三件事在这里被决定，每一件都有一个"看起来对但静默错"的写法：
 *
 * 1. **[ImportFailureEntity.reasonClass] 的取值**。它是"给统计与重试策略用（**不上屏**）"的
 *    字段，也就是**会被代码比较**的值。三处既有夹具（`:data` 的 `BookRepositoryTest`、
 *    `LibraryQueriesRoundTripTest`、`MigrationV1ToV2Test`）里写的是 `"UnsupportedFormat"`
 *    ——**那不是任何异常类的真名**（真名是 `UnsupportedBookFormatException`）。照夹具拼，
 *    重试策略就会去比一个永远匹配不上的值，而且**没有任何东西会让它变红**。
 *    ⇒ 取值只有一处：[ImportOutcome.Failed.reasonClass]（口径本体在那里）。
 *    哨兵：`theRecordedReasonClassIsTheVerbatimExceptionSimpleNameNotTheFixtureString`。
 * 2. **[ImportOutcome.Skipped] 一个字都不写**。写进 `books` 会撞主键（重复的书本来就在库里），
 *    写进 `import_failures` 会让"这本已经有了"变成一张需要用户动手的错误卡——而用户什么也
 *    不需要做（见 [ImportOutcome] 的 KDoc 头一段）。哨兵：`aSkippedFileWritesNothingAtAll`。
 * 3. **导入成功要清掉同一源路径的旧失败行**。否则用户把一个坏文件修好、重新导入成功之后，
 *    书库页上那张错误卡**还在**——一本书 + 一条"它导入失败了"，自相矛盾。
 *    `ImportFailureDao.deleteBySourcePath` 的 KDoc 说的"重试成功后清掉这一行"就是这里。
 *    哨兵：`reimportingSuccessfullyClearsTheStaleFailureCard`。
 *
 * ## 它**不做**事务
 *
 * `books` 的一行与 `import_failures` 的一次删除不在同一个事务里。代价：进程恰好死在两者之间
 * 时，书在库里而错误卡也还在（症状同上，但需要用户再导一次才修得掉）。
 * 不加事务的理由是 `@Transaction` 要长在 `:data` 的一个 DAO 方法上，而那会把
 * "导入结果长什么样"（`:app` 的概念）泄进 `:data`。**MVP 接受这个窗口。**
 *
 * @param bookDao 只用到 `upsert`。去重查询（`byId`）是 `BookImporter.isAlreadyImported` 的事，
 *   不在这里——本类拿到的已经是一个判完的结论。
 */
class ImportSink(
    private val bookDao: BookDao,
    private val failureDao: ImportFailureDao,
) {

    /**
     * 落库，并把 [outcome] 原样返回（调用方要用它决定给用户看什么）。
     *
     * 返回值刻意是 [ImportOutcome] 而不是 `Unit`：接线处是
     * `sink.record(importer.importOne(entry))`，若本方法返回 `Unit`，那一行就必须拆成两行、
     * 而中间那个变量随时可能被漏用。
     */
    suspend fun record(outcome: ImportOutcome): ImportOutcome {
        val key = outcome.sourcePath.storageKey()
        when (outcome) {
            is ImportOutcome.Imported -> {
                bookDao.upsert(
                    BookEntity(
                        id = outcome.bookId,
                        title = outcome.title,
                        author = outcome.author,
                        // format 存**小写规范名**（"txt"），与既有夹具一致。
                        // BookFormat.name 是 "TXT"，直接存进去会让将来任何按 format 过滤的
                        // 查询在大小写上分叉；Locale.ROOT 的理由同 PickerState.extensionOf。
                        format = outcome.format.name.lowercase(Locale.ROOT),
                        // 副本的绝对路径。**不是源路径** —— 书库读的是副本
                        // （源文件随时可能被用户删掉），见 BookImporter 的 destDirOf。
                        filePath = outcome.destFile.absolutePath,
                        importedAt = outcome.importedAt,
                        // 刚导进来的书**没有**阅读记录。写 importedAt 会让它在"最近阅读"
                        // 那一档冒充读过的书排到最前（`libraryByRecentlyRead` 按
                        // `lastReadAt DESC` 再 `importedAt DESC`，null 已经在正确的位置）。
                        lastReadAt = null,
                        sizeBytes = outcome.sizeBytes,
                        // TXT 无封面。见 BookEntity 的 KDoc。
                        coverPath = null,
                        addedAtSourcePath = key,
                    ),
                )
                // 见类 KDoc 第 3 条。
                failureDao.deleteBySourcePath(key)
            }

            is ImportOutcome.Failed -> failureDao.upsert(
                ImportFailureEntity(
                    sourcePath = key,
                    fileName = outcome.fileName,
                    // reason 是**上屏**的那句中文。message 为空时退到类名——那不好看，
                    // 但比一张没有文字的错误卡好。导入期可达的五类都自带中文 message
                    // （见 ImportOutcome.Failed.reasonClass 的 KDoc）。
                    reason = outcome.reason.message ?: outcome.reasonClass,
                    // ★ 口径本体在 ImportOutcome.Failed.reasonClass。见类 KDoc 第 1 条。
                    reasonClass = outcome.reasonClass,
                    failedAt = outcome.failedAt,
                ),
            )

            // 见类 KDoc 第 2 条。`is` 而不是 `else`：将来加第四个态时这里会编译失败，
            // 而不是静默地把它当成"什么都不写"。
            is ImportOutcome.Skipped -> Unit
        }
        return outcome
    }
}

/**
 * [SourcePath] 落库时的字符串形态。`ImportFailureEntity.sourcePath` 是**主键**，
 * 而 `BookEntity.addedAtSourcePath` 是展示名的兜底来源，所以这个编码有两条要求：
 *
 * 1. **文件名必须是最后一段、以 `/` 分隔**。`displayTitle` 的兜底是
 *    `substringAfterLast('/')` 再 `substringBeforeLast('.')`，编码换成别的分隔符就会让
 *    书名兜底退化成整条路径。哨兵：
 *    `theSourcePathKeyKeepsTheFileNameLastSoDisplayTitleCanFallBackToIt`。
 * 2. **不同 root 下的同名路径不能撞**。所以 `rootId` 带上，并用 `://` 与 segments 隔开
 *    （[SourcePath] 的 `init` 已经保证 segments 里没有 `/`、`\` 与 NUL）。
 *
 * ⚠️ **已知边界**：两个 `rootId` 可以指向**重叠的**真实目录（生产接线里 `all` 就是
 * `/sdcard`，而 `downloads` 是 `/sdcard/Download`）。于是同一个物理文件从"下载"与
 * "整机浏览"两条路进来会得到**两个**不同的 key ⇒ 失败项可能出现两行。
 * 这只影响错误卡的条数，**不影响书**（书的主键是内容哈希，去重按哈希）。MVP 接受。
 *
 * ⚠️ 本函数**只编码、不解码**。重试要把 key 变回 [SourcePath]，那属后续任务；
 * 谁写解码请连这段注释一起改（`rootId` 里若出现 `://` 编码就不可逆了，当前三个 rootId
 * 都是本仓库自己的常量 `downloads` / `documents` / `all`）。
 */
internal fun SourcePath.storageKey(): String =
    rootId + "://" + segments.joinToString("/")
