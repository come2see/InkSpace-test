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
 */
class BookRepository(
    private val bookDao: BookDao,
    private val failureDao: ImportFailureDao,
    private val titleOrder: Comparator<String>,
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

    /** 重试成功后清掉错误卡。 */
    suspend fun clearFailure(sourcePath: String) = failureDao.deleteBySourcePath(sourcePath)

    private val byTitle: Comparator<LibraryRow> =
        Comparator { a, b -> titleOrder.compare(a.book.title, b.book.title) }
}
