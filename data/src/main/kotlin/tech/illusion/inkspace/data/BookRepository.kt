package tech.illusion.inkspace.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * 书库页要显示的一项。**成功的书与失败的导入在同一个列表里** —— spec §7.5 要求
 * "失败显示错误态并可重试"，而错误态就是列表里的一张卡，不是另开一个页面。
 */
sealed interface LibraryItem {
    /** @param percent `null` = 从未记录过进度（不画进度环），`0f` = 记录过、停在开头。 */
    data class Book(val book: BookEntity, val percent: Float?) : LibraryItem

    data class Failure(val failure: ImportFailureEntity) : LibraryItem
}

/**
 * 把 DAO 的原始行拼成书库页要的视图。
 *
 * **不认识 Compose**（`:data` 禁止任何 Compose 依赖，`persistence-and-build.md` §5.4 有
 * 四条 classpath 的 0 命中实测），所以用假 DAO 就能在纯 JVM 下测排序键选择、搜索过滤与
 * 失败项合并。
 *
 * ### ⚠️ 纯 JVM 层**不许声称**覆盖的东西
 *
 * `FakeBookDao` 是 REPLACE 的**近似，不等价**：§1.8 已实测 `FakeProgressDao.byBook` 用
 * `writes.lastOrNull { … }` 不会抛约束错误，变异 I2 证实两者不等价。同理，假 DAO 里手写的
 * 排序与 `LIKE` 匹配也只是**对 SQL 的模仿**。所以：
 * - 冲突策略（REPLACE）
 * - SQL 的 `ORDER BY` 实际顺序、`NULL` 的位置
 * - `LIKE` 的 ASCII-only 大小写行为
 * - `SUM` 对空表返回 `NULL`
 *
 * 这四类只能在 instrumented 层做断言。本类的单测只管**它自己的**逻辑：选哪个查询、
 * 应用侧书名比较器、失败项与书籍怎么合并。
 *
 * @param titleOrder 书名比较器。**必须由应用侧注入** —— SQL 的 `COLLATE NOCASE` 只对 ASCII
 *   生效、`COLLATE LOCALIZED` 是 Android 特有且随 locale 变，两者都违反双平台规则
 *   （见 [BookDao.libraryUnordered]）。生产取值是 `:app` 的 `LibraryTitleOrder`。
 *
 *   ### ⚠️ 这个参数**没有默认值**，那是故意的（Task 12 把默认值删了）
 *
 *   它原先是 `Comparator { a, b -> a.compareTo(b) }`，而**同一段 KDoc 里就写着**
 *   "必须由应用侧注入"、"默认值……**不是**产品要的顺序"。两句话互相否定：有默认值意味着
 *   接线时漏掉这个参数**不会编译失败**，症状是"中文书名排序看起来乱但不报错"——没有任何
 *   断言会红，因为纯 JVM 的 [BookRepositoryTest] 一直是显式注入的（它注入倒序，正是为了
 *   证明"用了注入的那个"），于是默认值那条路径**从未被任何用例走过**。
 *
 *   删掉默认值之后，漏注入是**编译错误**。这是把一条"靠人记住"的约定换成一条构造上的约束。
 *
 * @param progress 进度仓库。**没有默认值**，同 [titleOrder] 的理由：删除必须同时清掉
 *   `progress` 行**和**那一格待写值（[ProgressRepository.forget] 的 KDoc 逐条论证了为什么），
 *   而"漏了这一步"的症状是**删掉再重新导入同一个文件时进度复活** —— 一个没有任何异常、
 *   任何红字的静默失败。给它默认值就等于把这条约束交给"接线的人记得住"。
 * @param deleteFile 删一个文件。**只为测 `delete()` 抛异常那一支而存在**，默认值就是生产取值
 *   （不像 `BookImporter.storageGranted` 那个默认值 —— 那一个在生产上是**错的**）。
 *   计划 D4 要求"三本里第二本的文件删除抛异常 ⇒ 第一、三本仍被完整删除"，而 `File.delete()`
 *   在常规失败上**返回 `false` 而不抛**，所以那一支没有这个缝就构造不出来。
 */
class BookRepository(
    private val bookDao: BookDao,
    private val failureDao: ImportFailureDao,
    private val titleOrder: Comparator<String>,
    private val progress: ProgressRepository,
    private val deleteFile: (java.io.File) -> Boolean = { it.delete() },
) {

    /**
     * 书库列表。
     *
     * **返回 `Flow` 而不是 `suspend` 一次性读**，理由见 [BookDao.libraryByRecentlyRead] 的
     * KDoc：`AppNavigator.back()` 先清状态、后 flush，一次性读拿到的必然是上一个 flush
     * 周期（10 秒）的旧百分比。
     *
     * 失败项排在书籍**前面**：错误需要用户动手，排在下面等于藏起来。
     *
     * @param query 非空时按书名 / 作者过滤书籍，并按文件名过滤失败项。过滤在**哪一侧**做是
     *   有讲究的：书籍走 SQL 的 `LIKE`（数据量可能上千），失败项走内存过滤（顶多几十条，
     *   而且它没有 author 这一维，再加一条查询不值得）。
     */
    fun library(
        sort: LibrarySort = LibrarySort.RECENTLY_READ,
        query: String = "",
    ): Flow<List<LibraryItem>> {
        val rows = when {
            query.isNotEmpty() -> bookDao.searchLibrary(query)
            sort == LibrarySort.IMPORTED_AT -> bookDao.libraryByImportedAt()
            // 书名档取**未排序**的查询，顺序由 titleOrder 在下面定 —— 不是忘了 ORDER BY。
            sort == LibrarySort.TITLE -> bookDao.libraryUnordered()
            else -> bookDao.libraryByRecentlyRead()
        }
        return combine(rows, failureDao.allAsFlow()) { bookRows, failures ->
            val books = bookRows
                .let { if (sort == LibrarySort.TITLE) it.sortedWith(byTitle) else it }
                .map { LibraryItem.Book(it.book, it.percent) }
            val visibleFailures = failures
                .filter { query.isEmpty() || it.fileName.contains(query, ignoreCase = true) }
                .map { LibraryItem.Failure(it) }
            visibleFailures + books
        }
    }

    /** 设置页的"总占用"。空库返回 0（不是 `null`）—— `IFNULL` 在 SQL 侧兜住。 */
    suspend fun totalSizeOnDisk(): Long = bookDao.totalSizeOnDisk()

    suspend fun recordFailure(failure: ImportFailureEntity) = failureDao.upsert(failure)

    /**
     * 清掉一张错误卡。
     *
     * 两个调用方，语义相同、来意不同：重试成功之后（后续任务），以及**用户从卡片的 `…` 菜单里
     * 直接移除它**（本轮）。后者是在补一个缺陷 —— Task 12 之前错误卡一旦出现就一直挂着，
     * 用户没有任何办法清掉它。
     *
     * ⚠️ 这**不删任何文件**：失败项从来没有副本（导入在复制之前就失败了，见 `BookImporter`），
     * 它的 `sourcePath` 指向**用户自己的原文件**。误把这一支接到删文件的路径上等于替用户
     * 删掉他的书。由 `removingAFailureCardTouchesNoFile` 钉住。
     */
    suspend fun clearFailure(sourcePath: String) = failureDao.deleteBySourcePath(sourcePath)

    /**
     * ★ 删掉这些书：**磁盘副本 + 进度行（含那一格待写值）+ 失败行 + `books` 行**，四件事。
     *
     * 用户原话是「原书复制进应用私有目录 我觉得没问题，**能支持删除就可以**」 ——
     * 所以这不是可选项。spec §3.5 同：「删除书籍 = 删副本 + 删该书划线/书签/进度」。
     *
     * ## 五步的顺序是承重的
     *
     * ```text
     * ① 读出这一本的 sizeBytes / filePath / addedAtSourcePath   （行还在，所以读得到）
     * ② 删磁盘副本
     * ③ 删进度（行 + 待写值，见 ProgressRepository.forget）
     * ④ 删同一个 sourcePath 的失败行（如果有）
     * ⑤ 最后才删 books 行
     * ```
     *
     * - **① 必须在 ⑤ 之前**：`freedBytes` 要的是那一行的 `sizeBytes`，行删掉就读不到了。
     *   反过来写的症状是差值恒为 0（计划 D5）。
     * - **⑤ 放最后**：这样"文件删不掉"时**行还在**，用户可以再试一次。若先删行、再删文件失败，
     *   那个副本就成了没有任何入口的垃圾 —— 永远占着空间，而书库上已经看不到它。
     *
     * ## 两种"文件不在了"要分开，它们的处置相反
     *
     * | 情形 | 判据 | 处置 | 记在 |
     * | --- | --- | --- | --- |
     * | 副本**已经不在** | `exists() == false` | **照删行**（不然这一行永远删不掉） | [DeleteReport.missingFiles] |
     * | 副本**删不掉** | [deleteFile] 返回 `false` 或抛 | **不删行**，留着重试 | [DeleteReport.unremovableFiles] |
     *
     * 计划把这两支的分界写得很清楚，并要求"另一支如实标注哨兵状态"。本轮**两支都有哨兵**：
     * `aBookWhoseCopyIsAlreadyGoneStillLosesItsRow` 与
     * `aCopyThatCannotBeDeletedKeepsItsRowSoTheUserCanRetry`。
     *
     * ## 一坏不中断（计划 D4，与导入队列同形状）
     *
     * 每本书各自 `try`。批里第二本炸了，第一、三本仍被完整删除。**不要**用一个包住整批的
     * `try` —— 那会让"一个文件删不掉"升级成"整批删除都没发生"，而用户看到的是
     * "我点了删除，什么也没发生"。由 `oneUnremovableCopyDoesNotStopTheRestOfTheBatch` 钉住。
     *
     * ## 副本共享的问题**结构上不存在**（但这是巧合，依赖命名规则）
     *
     * 副本按 `<bookId>.<ext>` 命名，而 `bookId` 是内容哈希 ⇒ 同内容的两条 `books` 行不可能
     * 存在（主键就是哈希）⇒ 两本书不可能指向同一个副本。**这条结论依赖 `BookImporter` 的命名
     * 规则**：谁把副本改成按源文件名命名（"3 本同名不同内容的书"就会撞），这里必须先查
     * "还有没有别的行指向这个 `filePath`"再删文件。
     *
     * ## 墓碑：M3 加 `highlights` / `bookmarks` 表时，这里要补两条删除
     *
     * 并给 `deletingABookRemovesTheRowTheProgressAndTheCopy` 加两格断言。spec §3.5 已经写着
     * "删该书划线/书签/进度"，本轮只有进度那一项能删 —— 另两张表**还不存在**（M1 的"不要预建"
     * 口径）。这一行是 `verification-methodology.md` §4 规则 4 要求的墓碑。
     *
     * @param bookIds 要删的书。空集合 ⇒ 返回全零报告，不碰数据库。
     */
    suspend fun delete(bookIds: Set<String>): DeleteReport {
        if (bookIds.isEmpty()) return DeleteReport()
        var report = DeleteReport()
        for (id in bookIds) {
            // ① 行还在，所以读得到 sizeBytes 与 filePath。
            val book = bookDao.byId(id) ?: continue
            val file = java.io.File(book.filePath)

            // ② 删副本。两支的分界见 KDoc 的表。
            val existed = file.exists()
            if (existed) {
                val removed = runCatching { deleteFile(file) }.getOrDefault(false)
                if (!removed) {
                    // **不删行**：留着让用户重试。continue 而不是 return —— 一坏不中断。
                    report = report.copy(unremovableFiles = report.unremovableFiles + file.name)
                    continue
                }
            } else {
                report = report.copy(missingFiles = report.missingFiles + file.name)
            }

            // ③ 进度：行 + 那一格待写值，原子地一起。见 ProgressRepository.forget。
            progress.forget(setOf(id))
            // ④ 同一个源路径的失败行。导入成功过的书通常没有，但"先失败、改好文件后再导入成功"
            //    这条路上有：那张卡不清掉就会在书库上和新卡片并排挂着。
            book.addedAtSourcePath?.let { failureDao.deleteBySourcePath(it) }
            // ⑤ 最后删行。
            val rows = bookDao.deleteById(id)
            report = report.copy(
                deletedRows = report.deletedRows + rows,
                deletedFiles = report.deletedFiles + if (existed) 1 else 0,
                freedBytes = report.freedBytes + if (rows > 0) book.sizeBytes else 0L,
            )
        }
        return report
    }

    private val byTitle: Comparator<LibraryRow> =
        Comparator { a, b -> titleOrder.compare(a.book.title, b.book.title) }
}

/**
 * 一次 [BookRepository.delete] 的结果。
 *
 * ## ⚠️ [freedBytes] 是**账面**上少掉的字节，不一定是磁盘上真的回收了那么多
 *
 * 它取的是每条被删掉的 `books` 行的 [BookEntity.sizeBytes]，所以它满足这条不变量：
 *
 * ```text
 * totalSizeOnDisk(删之前) - totalSizeOnDisk(删之后) == freedBytes
 * ```
 *
 * 由 `freedBytesEqualsTheDropInTotalSizeOnDisk` 钉住 —— 这正是设置页要显示的那个数，
 * 也是计划 D5 要的那条。
 *
 * **但它在 [missingFiles] 那一支上会高于实际回收量**：副本早就不在了，磁盘上没有东西可释放，
 * 而账面上那一行确实少了 `sizeBytes`。换成 `file.length()` 会让上面那条不变量失效
 * （`totalSizeOnDisk` 读的是列，不是磁盘），所以取账面值、把这条差异写在这里。
 * 由 `freedBytesCountsTheLedgerNotTheDiskWhenTheCopyWasAlreadyGone` 钉住。
 *
 * @param deletedRows 真正从 `books` 里消失的行数。
 * @param deletedFiles 真正从磁盘上删掉的副本数。**不等于** [deletedRows]：副本已经不在的那些
 *   行照样被删（见 [missingFiles]），它们不计入这里。
 * @param missingFiles 副本**已经不在**的文件名。行**已删**。
 * @param unremovableFiles 副本**删不掉**的文件名（权限、被占用）。行**没删**，用户可以重试。
 * @param freedBytes 见上面那段。
 */
data class DeleteReport(
    val deletedRows: Int = 0,
    val deletedFiles: Int = 0,
    val missingFiles: List<String> = emptyList(),
    val unremovableFiles: List<String> = emptyList(),
    val freedBytes: Long = 0L,
)
