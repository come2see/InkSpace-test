package tech.illusion.inkspace.import

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import tech.illusion.inkspace.data.BookDao
import tech.illusion.inkspace.data.BookEntity
import tech.illusion.inkspace.data.ImportFailureDao
import tech.illusion.inkspace.data.ImportFailureEntity
import tech.illusion.inkspace.data.LibraryRow

/**
 * [ImportSink] 的两个假 DAO。
 *
 * ### ⚠️ 它们是 REPLACE 的**近似，不等价**（沿用 `:data` 已记的那条，别在这里重新声称）
 *
 * `BookRepositoryTest` 的 KDoc 与 `verification-methodology.md` §1.8 都写过：手写的 map
 * 不会像 SQLite 那样抛约束错误，`FakeProgressDao.byBook` 用 `writes.lastOrNull` 的那次变异
 * （I2）已证实两者不等价。所以本文件的用例只管 [ImportSink] **自己的**逻辑
 * ——写不写、写哪张表、字段取什么值。冲突策略、`ORDER BY` 的真实顺序、`LIKE` 的大小写行为
 * 一律由 `:data` 的 instrumented 层负责。
 */
class FakeBookDao : BookDao {
    val upserts = mutableListOf<BookEntity>()
    private val rows = mutableMapOf<String, BookEntity>()

    override suspend fun upsert(book: BookEntity) {
        upserts += book
        rows[book.id] = book
    }

    override suspend fun all(): List<BookEntity> = rows.values.toList()

    override suspend fun byId(id: String): BookEntity? = rows[id]

    override fun libraryByRecentlyRead(): Flow<List<LibraryRow>> = library()
    override fun libraryByImportedAt(): Flow<List<LibraryRow>> = library()
    override fun libraryUnordered(): Flow<List<LibraryRow>> = library()
    override fun searchLibrary(query: String): Flow<List<LibraryRow>> = library()

    override suspend fun totalSizeOnDisk(): Long = rows.values.sumOf { it.sizeBytes }

    /** 本文件的用例一条都不删书（删除的判定在 `:data` 的 `BookDeletionTest` 里）。 */
    override suspend fun deleteById(id: String): Int = if (rows.remove(id) != null) 1 else 0

    // 本文件的用例一条都不读书库列表（那是 :data 的事），所以这里给一个常量空流而不是
    // 模仿 JOIN —— 模仿它就等于在 :app 里写第二份 SQL 语义，而那份仿品没有任何断言看管。
    private fun library(): Flow<List<LibraryRow>> =
        MutableStateFlow(emptyList<LibraryRow>()).asStateFlow()
}

class FakeImportFailureDao : ImportFailureDao {
    /** 主键语义：按 `sourcePath` 覆盖。 */
    private val rows = linkedMapOf<String, ImportFailureEntity>()

    /** 删除**调用**的记录。断"删过没有"不能只看盘上剩什么：本来就没有那一行时两者不可分。 */
    val deletes = mutableListOf<String>()

    override suspend fun upsert(failure: ImportFailureEntity) {
        rows[failure.sourcePath] = failure
    }

    override fun allAsFlow(): Flow<List<ImportFailureEntity>> =
        MutableStateFlow(rows.values.toList()).asStateFlow()

    override suspend fun all(): List<ImportFailureEntity> = rows.values.toList()

    override suspend fun deleteBySourcePath(sourcePath: String) {
        deletes += sourcePath
        rows.remove(sourcePath)
    }
}
