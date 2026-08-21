package tech.illusion.inkspace.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [BookRepository] 自己的逻辑：选哪个查询、应用侧书名比较器、失败项怎么与书籍合并。
 *
 * ⚠️ **本文件不覆盖**冲突策略、SQL 的实际 `ORDER BY` 顺序、`LIKE` 的大小写边界、
 * `SUM` 的空表行为 —— 那四类只在真实 SQLite 上暴露，见 [FakeBookDao] 的 KDoc 与
 * `androidTest` 下的 `LibraryQueriesRoundTripTest`。**不要**因为这里全绿就以为那些也被测了。
 */
class BookRepositoryTest {

    private val books = FakeBookDao()
    private val failures = FakeImportFailureDao()

    /** 书名比较器**倒序**，刻意与任何 SQL 顺序都不一样，这样"用了注入的比较器"才可证。 */
    private val repo = BookRepository(
        bookDao = books,
        failureDao = failures,
        titleOrder = Comparator { a, b -> b.compareTo(a) },
        // 本文件一条用例都不删书 —— 删除的判定在 [BookDeletionTest] 里。这里给一个真的
        // ProgressRepository（不是假的），因为 `forget` 的原子性正是它自己的性质。
        progress = ProgressRepository(FakeProgressDao()),
    )

    @Test
    fun theDefaultSortIsRecentlyReadWithNeverReadBooksLast() = runTest {
        seedThreeBooks()
        assertEquals(
            listOf("read-recently", "read-long-ago", "never-read"),
            repo.library().bookIds(),
        )
    }

    @Test
    fun theImportedAtSortIgnoresLastReadAtEntirely() = runTest {
        seedThreeBooks()
        // never-read 的 importedAt 最大（300），所以它在这一档必须排**第一**——
        // 与上一条用例的期望顺序不同，否则这两条用例互相无法鉴别。
        assertEquals(
            listOf("never-read", "read-long-ago", "read-recently"),
            repo.library(LibrarySort.IMPORTED_AT).bookIds(),
        )
    }

    /**
     * ★ 书名档必须走**注入的比较器**，不是 DAO 的顺序。
     *
     * 注入的比较器是倒序，而 [FakeBookDao.libraryUnordered] 原样返回插入顺序
     * （`read-recently` → `never-read` → `read-long-ago`）。两者只要有一个被搞混，
     * 这个**绝对**期望列表就对不上。
     */
    @Test
    fun theTitleSortUsesTheInjectedComparatorNotTheDaoOrder() = runTest {
        seedThreeBooks()
        assertEquals(
            listOf("read-recently", "read-long-ago", "never-read"),
            repo.library(LibrarySort.TITLE).first().map { (it as LibraryItem.Book).book.title },
        )
    }

    @Test
    fun aNonEmptyQueryRoutesToTheSearchQuery() = runTest {
        seedThreeBooks()
        assertEquals(listOf("read-recently"), repo.library(query = "recently").bookIds())
    }

    /** 错误卡排在书籍**前面** —— 错误要用户动手，排在下面等于藏起来。 */
    @Test
    fun failuresComeBeforeBooksInTheMergedList() = runTest {
        seedThreeBooks()
        failures.upsert(failure("/sdcard/a.epub", "a.epub", 10L))

        val items = repo.library().first()
        // 先断**种类序列**再断内容：颠倒顺序时红在这条可读的断言上，而不是后面某个
        // `as` 抛出的 ClassCastException —— 异常虽然也红，但读不出"错在哪一格"。
        assertEquals(
            listOf("Failure", "Book", "Book", "Book"),
            items.map { if (it is LibraryItem.Failure) "Failure" else "Book" },
        )
        assertEquals("/sdcard/a.epub", (items[0] as LibraryItem.Failure).failure.sourcePath)
        assertEquals(
            listOf("read-recently", "read-long-ago", "never-read"),
            items.drop(1).map { (it as LibraryItem.Book).book.id },
        )
    }

    @Test
    fun searchingAlsoFiltersTheFailureCardsByFileName() = runTest {
        failures.upsert(failure("/sdcard/broken.epub", "broken.epub", 10L))
        failures.upsert(failure("/sdcard/other.pdf", "other.pdf", 20L))

        val items = repo.library(query = "broken").first()
        assertEquals(1, items.size)
        assertEquals("broken.epub", (items[0] as LibraryItem.Failure).failure.fileName)
    }

    /**
     * `null` 与 `0f` **不是同一件事**：`null` = 从未记录过进度（不画进度环），
     * `0f` = 记录过、停在开头。SQL 侧若写成 `IFNULL(percent, 0)`，上层就再也分不开了。
     */
    @Test
    fun aBookWithNoProgressRowHasNullPercentNotZero() = runTest {
        books.upsert(book("solo", importedAt = 1L, lastReadAt = null))
        assertNull(repo.library().first().single().let { (it as LibraryItem.Book).percent })

        books.setPercent("solo", 0f)
        assertEquals(0f, repo.library().first().single().let { (it as LibraryItem.Book).percent })
    }

    /**
     * ★ **书库列表是 `Flow`，不是一次性读。**
     *
     * `AppNavigator.back()` 先清状态、后 flush，所以书库页重组时上一本的 flush 还没落盘。
     * 一次性读拿到的必然是**上一个 flush 周期**（10 秒）的旧百分比 —— 症状是"读了 5 分钟退回
     * 书库，进度环显示 5 分钟前的位置"，看起来像"进度没保存"。
     *
     * 这一条在纯 JVM 层证的是**机制**：进度源变化后同一个 `Flow` 会**再发一次**。
     * 真实的 `record` → 不 flush → flush 时序由 instrumented 的
     * `theProgressPercentReadByTheLibraryIsAFlowSoItUpdatesAfterTheFlushLands` 钉住
     * （那里才有真的 `ProgressRepository` 与真的 `InvalidationTracker`）。
     */
    @OptIn(ExperimentalCoroutinesApi::class) // runCurrent()
    @Test
    fun theLibraryFlowReemitsAfterTheProgressLands() = runTest {
        books.upsert(book("solo", importedAt = 1L, lastReadAt = null))
        books.setPercent("solo", 0.30f)

        // ⚠️ 这里**必须是一个持续的收集器**，不能写成对同一个冷 Flow 调两次 `first()`。
        // 那样写零鉴别力：冷 Flow 每次 `first()` 都重新读一遍源，所以即便实现被改成
        // 一次性 suspend 读，两次 `first()` 也照样给出新旧两个值 —— 用例全绿而 bug 在。
        // （初版就是那么写的，实测确认了这个缺口，故改成下面这样。）
        val seen = mutableListOf<Float?>()
        val job = launch { repo.library().collect { seen += it.percentOfSingle() } }
        runCurrent()
        books.setPercent("solo", 0.42f)
        runCurrent()
        job.cancel()

        // 绝对值，不是"第二个比第一个大"——只钉相对关系的断言零鉴别力。
        assertEquals(listOf(0.30f, 0.42f), seen)
    }

    @Test
    fun totalSizeOnDiskSumsTheRowsTheDaoHolds() = runTest {
        assertEquals(0L, repo.totalSizeOnDisk())
        books.upsert(book("a", importedAt = 1L, lastReadAt = null, sizeBytes = 1_000L))
        books.upsert(book("b", importedAt = 2L, lastReadAt = null, sizeBytes = 234L))
        assertEquals(1_234L, repo.totalSizeOnDisk())
    }

    @Test
    fun clearingAFailureRemovesItsCard() = runTest {
        failures.upsert(failure("/sdcard/a.epub", "a.epub", 10L))
        assertEquals(1, repo.library().first().size)
        repo.clearFailure("/sdcard/a.epub")
        assertEquals(0, repo.library().first().size)
    }

    // ---- 夹具 ----

    /**
     * 取值刻意让**读过的两本拥有较小的 `importedAt`**（100/200 vs 300），这样
     * `IMPORTED_AT` 与 `RECENTLY_READ` 两档的期望顺序**完全相反**；
     * 任一档串到另一档上去都会从**第 0 位**就错。
     */
    private suspend fun seedThreeBooks() {
        books.upsert(book("read-recently", importedAt = 100L, lastReadAt = 5_000L))
        books.upsert(book("never-read", importedAt = 300L, lastReadAt = null))
        books.upsert(book("read-long-ago", importedAt = 200L, lastReadAt = 999L))
    }

    private fun book(
        id: String,
        importedAt: Long,
        lastReadAt: Long?,
        sizeBytes: Long = 0L,
    ) = BookEntity(
        id = id,
        title = id,
        author = null,
        format = "txt",
        filePath = "/sdcard/Books/$id.txt",
        importedAt = importedAt,
        lastReadAt = lastReadAt,
        sizeBytes = sizeBytes,
    )

    private fun failure(sourcePath: String, fileName: String, failedAt: Long) =
        ImportFailureEntity(
            sourcePath = sourcePath,
            fileName = fileName,
            reason = "不是支持的格式",
            reasonClass = "UnsupportedFormat",
            failedAt = failedAt,
        )

    private suspend fun kotlinx.coroutines.flow.Flow<List<LibraryItem>>.bookIds(): List<String> =
        first().map { (it as LibraryItem.Book).book.id }

    private fun List<LibraryItem>.percentOfSingle(): Float? =
        (single() as LibraryItem.Book).percent
}
