package tech.illusion.inkspace.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/**
 * 纯内存 [BookDao]。
 *
 * ### ⚠️ 它**不等价于** Room，这一段是防止误用的
 *
 * §1.8 已实测过同形状的事：`FakeProgressDao.byBook` 用 `writes.lastOrNull { … }` 不会抛
 * 约束错误，变异 I2 证实假 DAO 与真实 REPLACE 不等价。本类同理 ——
 * 下面这些**全是对 SQL 的模仿，不是 SQL**：
 *
 * - [upsert] 直接按 id 覆盖，**不会**抛 `SQLiteConstraintException`；
 * - 排序是手写的 Kotlin 比较器，`NULL` 的位置由这里决定，不是 SQLite 决定的；
 * - [searchLibrary] 用 `contains(ignoreCase = true)`，这是**全 Unicode** 的大小写折叠，
 *   比 SQLite `LIKE` 的 ASCII-only 行为**更宽**。真实 SQLite 上 `"cafe"` 搜不到 `"café"`，
 *   这里也搜不到（重音不是大小写），但两者"为什么搜不到"的机制不同；
 * - [totalSizeOnDisk] 直接 `sumOf`，空表天然是 0，**碰不到** `SUM` 返回 `NULL` 那个坑。
 *
 * ⇒ 冲突策略、`ORDER BY` 的实际顺序、`LIKE` 的大小写边界、`SUM` 的空表行为
 * **只能在 instrumented 层断言**。本类只用来测 [BookRepository] 自己的逻辑
 * （选哪个查询、应用侧书名比较器、失败项合并）。
 *
 * 用 [MutableStateFlow] 承载表内容，是为了让 [BookRepository.library] 的 `Flow` 在
 * "进度落盘"之后**真的再发一次** —— 那正是 `theLibraryFlowReemitsAfterTheProgressLands`
 * 需要的时序。真实 Room 由 `InvalidationTracker` 提供同样的行为
 * （实测：生成的 `BookDao_Impl` 里 `CoroutinesRoom.createFlow(__db, false,
 * new String[] {"books", "progress"}, …)` —— 观察表**含 `progress`**）。
 */
class FakeBookDao : BookDao {

    private val books = MutableStateFlow<List<BookEntity>>(emptyList())

    /** bookId → percent。模拟 `progress` 表里那一列；缺席 = 从未记录过进度。 */
    private val percents = MutableStateFlow<Map<String, Float>>(emptyMap())

    override suspend fun upsert(book: BookEntity) {
        books.value = books.value.filterNot { it.id == book.id } + book
    }

    /** 模拟 `ProgressRepository.flush()` 落盘：改 `progress` 那张表 ⇒ 书库的 Flow 必须再发一次。 */
    fun setPercent(bookId: String, percent: Float) {
        percents.value = percents.value + (bookId to percent)
    }

    override suspend fun all(): List<BookEntity> = books.value.sortedWith(recentlyReadOrder)

    override suspend fun byId(id: String): BookEntity? = books.value.firstOrNull { it.id == id }

    override fun libraryByRecentlyRead(): Flow<List<LibraryRow>> =
        rows { it.sortedWith(recentlyReadOrder) }

    override fun libraryByImportedAt(): Flow<List<LibraryRow>> =
        rows { it.sortedByDescending(BookEntity::importedAt) }

    /** 真实 DAO 这一条**没有 `ORDER BY`**，所以这里也不排——插入顺序原样返回。 */
    override fun libraryUnordered(): Flow<List<LibraryRow>> = rows { it }

    override fun searchLibrary(query: String): Flow<List<LibraryRow>> = rows { list ->
        list.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.author?.contains(query, ignoreCase = true) == true
        }.sortedWith(recentlyReadOrder)
    }

    override suspend fun totalSizeOnDisk(): Long = books.value.sumOf { it.sizeBytes }

    override suspend fun deleteById(id: String): Int {
        val before = books.value.size
        books.value = books.value.filterNot { it.id == id }
        return before - books.value.size
    }

    private fun rows(shape: (List<BookEntity>) -> List<BookEntity>): Flow<List<LibraryRow>> =
        books.map { shape(it) }.combineWithPercents()

    private fun Flow<List<BookEntity>>.combineWithPercents(): Flow<List<LibraryRow>> =
        kotlinx.coroutines.flow.combine(this, percents) { list, p ->
            list.map { LibraryRow(it, p[it.id]) }
        }

    /** `ORDER BY lastReadAt DESC, importedAt DESC` 的手写模仿：`null` 排最后。 */
    private val recentlyReadOrder = compareByDescending<BookEntity> { it.lastReadAt ?: Long.MIN_VALUE }
        .thenByDescending { it.importedAt }
}

/** 纯内存 [ImportFailureDao]。主键行为（REPLACE）同样只是模仿，见 [FakeBookDao]。 */
class FakeImportFailureDao : ImportFailureDao {

    private val rows = MutableStateFlow<List<ImportFailureEntity>>(emptyList())

    override suspend fun upsert(failure: ImportFailureEntity) {
        rows.value = rows.value.filterNot { it.sourcePath == failure.sourcePath } + failure
    }

    override fun allAsFlow(): Flow<List<ImportFailureEntity>> =
        rows.map { it.sortedByDescending(ImportFailureEntity::failedAt) }

    override suspend fun all(): List<ImportFailureEntity> =
        rows.value.sortedByDescending(ImportFailureEntity::failedAt)

    override suspend fun deleteBySourcePath(sourcePath: String) {
        rows.value = rows.value.filterNot { it.sourcePath == sourcePath }
    }
}
