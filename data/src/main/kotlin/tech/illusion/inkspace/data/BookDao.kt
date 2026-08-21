package tech.illusion.inkspace.data

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * 书库页要的一行：书 + 它的进度百分比。
 *
 * [percent] 可空，而**不是** `IFNULL(..., 0)`。两者不是同一件事：`null` 是"从未记录过进度"
 * （占位封面上不该画进度环），`0f` 是"记录过，停在开头"。SQL 层把它们压成同一个值，
 * 上层就再也分不开了。
 */
data class LibraryRow(
    @Embedded val book: BookEntity,
    val percent: Float?,
)

/** 书库排序键。**书名那一档在 SQL 层不排序**，理由见 [libraryUnordered]。 */
enum class LibrarySort { RECENTLY_READ, IMPORTED_AT, TITLE }

@Dao
interface BookDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(book: BookEntity)

    @Query("SELECT * FROM books ORDER BY lastReadAt DESC, importedAt DESC")
    suspend fun all(): List<BookEntity>

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun byId(id: String): BookEntity?

    /**
     * ### ★ 为什么书库的进度必须走 `Flow`，不能一次性 `suspend` 读
     *
     * `AppNavigator.back()` 的实现顺序是**先清状态、后 flush**（它的 KDoc 逐字写着"清状态是
     * 同步的，用户点'书架'立刻就走；flush 在 `gate` 内继续"）。于是**书库页在 `back()` 清状态
     * 的那一刻就已经重组了，而刚才那本书的 flush 还没落盘**。
     *
     * 如果进度环是"进入书库时一次性读 `progress.percent`"，用户看到的是**上一个 flush 周期**
     * 的旧百分比 —— 而 flush 周期是 10 秒。症状：读了 5 分钟、退回书库，进度环显示 5 分钟前
     * 的位置，**看起来像"进度没保存"**，与 M1 的验收标准正相反。
     *
     * 这正是 `persistence-and-build.md` §8 第 7 条预警的那件事：「`percent` 字段目前无任何
     * 读取路径……如果 M2 加了百分比显示而有人直接读 `progress.percent`，要先确认那一行是不是
     * 当前 flush 周期的」。
     *
     * ⇒ **裁决：返回 `Flow`。** 查询 JOIN 了 `progress`，所以 Room 的
     * `InvalidationTracker` 同时观察 `books` **和** `progress` 两张表，flush 落盘那一刻
     * Flow 会自己再发一次。由 `theProgressPercentReadByTheLibraryIsAFlowSoItUpdates…` 钉住。
     *
     * **不要**改 `back()` 的顺序去凑这个 —— 那个顺序有自己的哨兵
     * （`leavingTheReaderThenOpeningAnotherBookFlushesFirst`）。
     *
     * 排序契约与 [all] 同（`persistence-and-build.md` §1.7）：读过的排在没读过的前面
     * （SQLite `DESC` 把 `NULL` 放最后）、读过的按 `lastReadAt` 倒序、没读过的按
     * `importedAt` 倒序。
     */
    @Query(
        "SELECT books.*, progress.percent AS percent FROM books " +
            "LEFT JOIN progress ON progress.bookId = books.id " +
            "ORDER BY books.lastReadAt DESC, books.importedAt DESC",
    )
    fun libraryByRecentlyRead(): Flow<List<LibraryRow>>

    @Query(
        "SELECT books.*, progress.percent AS percent FROM books " +
            "LEFT JOIN progress ON progress.bookId = books.id " +
            "ORDER BY books.importedAt DESC",
    )
    fun libraryByImportedAt(): Flow<List<LibraryRow>>

    /**
     * ### 书名排序**故意不在 SQL 里做**
     *
     * 这不是遗漏，是裁决。SQLite 的两个候选都违反 Task 6 的双平台规则：
     *
     * - `COLLATE NOCASE` 只对 **ASCII** 生效 —— 中文书名之间等于没排，拉丁重音字母不归一。
     * - `COLLATE LOCALIZED` 是 **Android 特有**（不在标准 SQLite 里），且随 locale 变。
     *   纯 JVM 单测里根本不存在这个 collation，同一份数据在两个平台上给出两种顺序。
     *
     * ⇒ 书名排序由应用侧的比较器（Task 6 的 `FileNameOrder`）做，DAO 只负责把行取回来。
     * 本查询**没有 `ORDER BY`**，返回的是 SQLite 自己的顺序（实测为 rowid 顺序）。
     * 由 `booksSortedByTitleUsesTheAppSideComparatorNotSqlCollate` 钉住"DAO 不排书名"。
     */
    @Query(
        "SELECT books.*, progress.percent AS percent FROM books " +
            "LEFT JOIN progress ON progress.bookId = books.id",
    )
    fun libraryUnordered(): Flow<List<LibraryRow>>

    /**
     * 书库搜书：命中书名**或**作者。
     *
     * ### ⚠️ 已知边界（KNOWN LIMITATION，被一条用例钉住现状）
     *
     * `LIKE` 在 SQLite 里默认只对 **ASCII** 大小写不敏感。所以：
     * - 中文没有大小写问题，正常；
     * - `"CAFE"` 能命中 `"cafe"`；
     * - 但 `"cafe"` **命中不到** `"café"` —— 重音字母不归一。
     *
     * 由 `searchDoesNotNormalizeLatinAccents_KNOWN_LIMITATION` 钉住这个现状。
     * **不要**在这里加一个自制的归一化函数：spec §5 末要求的"全半角 / 大小写 / 繁简归一"是
     * **书内搜索**的事（M5），届时会有一份统一实现；现在加一份等于将来有两份。
     * 书库搜书不做归一化。
     */
    @Query(
        "SELECT books.*, progress.percent AS percent FROM books " +
            "LEFT JOIN progress ON progress.bookId = books.id " +
            "WHERE books.title LIKE '%' || :query || '%' " +
            "OR books.author LIKE '%' || :query || '%' " +
            "ORDER BY books.lastReadAt DESC, books.importedAt DESC",
    )
    fun searchLibrary(query: String): Flow<List<LibraryRow>>

    /**
     * 设置页的"总占用"。
     *
     * ### ⚠️ `IFNULL(..., 0)` 在**这个返回类型下并不承重** —— 实测，与计划的预判相反
     *
     * 计划写「忘了 `IFNULL(...,0)` ⇒ 空表那条红（`NullPointerException` 或
     * `expected:<0> but was:<null>`）……这是 SQL 层最容易漏的一格」。**实测证伪**：
     * 把 SQL 改成 `SELECT SUM(sizeBytes) FROM books` 之后 instrumented 15 条**全绿**
     * （`OK (15 tests)`），变异**检测不到**。
     *
     * 机制（读生成码确认，不是推测）：返回类型是**非空** `Long`，于是 `BookDao_Impl` 生成的是
     * `_tmp = _cursor.getLong(0); _result = _tmp;` —— **没有任何 null 检查**，而 Android 的
     * `Cursor.getLong()` 对 NULL 列返回 `0`。所以 `SUM` 的 NULL 在到达 Kotlin 之前就已经变成
     * 0 了。真正兜住空表的是 `getLong` 的这个行为，不是 `IFNULL`。
     *
     * **`IFNULL` 保留**，但它的身份要说清楚：它是**意图声明 + 对将来把返回类型改成 `Long?`
     * 的防线**，不是当前的承重件。`totalSizeOnDiskSumsEveryBook` 里空表那条断言同理 ——
     * 它是**对返回类型变更的回归网**，不是对 SQL 的。真正有鉴别力的是三本书那条**绝对**和值
     * （把 `SUM` 换成 `MAX` 就红）。
     */
    @Query("SELECT IFNULL(SUM(sizeBytes), 0) FROM books")
    suspend fun totalSizeOnDisk(): Long

    /**
     * 删掉**一本**书的行。返回删掉的行数（0 = 这个 id 不在库里）。
     *
     * ### ⚠️ 为什么是**单本**而不是 `WHERE id IN (:ids)`
     *
     * 计划 D3 把「`IN` 写成无条件删」列为"本轮最危险的一个写错方式（一次点击清空书库）"。
     * 单本签名让那个写错方式**在这一层就不可表达**：这条语句里没有集合，也就没有"集合退化成
     * 全表"的可能。批删由 [BookRepository.delete] 逐本调用，而它必须逐本调用还有第二个理由
     * ——计划 D4 要求"三本里第二本的文件删除失败 ⇒ 第一、三本仍被完整删除"，一条 `IN`
     * 语句做不到跳过中间那一本。
     *
     * 仍然由 `deletingOneOfTwoBooksLeavesTheOtherIntact` 钉住"另一本还在"：把 `WHERE` 去掉
     * （`DELETE FROM books`）会让它变红。
     */
    @Query("DELETE FROM books WHERE id = :id")
    suspend fun deleteById(id: String): Int
}
