package tech.illusion.inkspace.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ProgressDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(progress: ProgressEntity)

    @Query("SELECT * FROM progress WHERE bookId = :bookId")
    suspend fun byBook(bookId: String): ProgressEntity?

    /**
     * 删掉一本书的进度行。返回删掉的行数（0 = 这本书从未记录过进度）。
     *
     * ### ⚠️ 这条**必须存在**，外键级联救不了它 —— 实测，与派发的猜测相反
     *
     * 派发说"Task 7 的 instrumented 里提到过外键级联，实测确认"。**实测的结论是没有级联**：
     * 导出的 schema（`data/schemas/…/2.json`）里三张表的 `foreignKeys` **全是空数组**：
     *
     * ```text
     * books           foreignKeys= []
     * progress        foreignKeys= []
     * import_failures foreignKeys= []
     * ```
     *
     * [ProgressEntity] 上只有 `@Entity(tableName = "progress")` 与 `@PrimaryKey`，
     * 没有 `@ForeignKey`；整个仓库里 `ForeignKey` 这个符号一次都没出现。M2 计划提到的
     * CASCADE 是 Task 8（`book_groups` 交叉表）的事，而 Task 8 **未落地**。
     *
     * ⇒ 删 `books` 行**不会**带走 `progress` 行。不显式删，症状是：删掉一本书、重新导入
     * 同一个文件（`bookId` 是内容哈希，所以**是同一个 id**），进度会"复活"到上次读到的位置。
     * 由 `reimportingADeletedBookStartsFromTheBeginning` 钉住。
     */
    @Query("DELETE FROM progress WHERE bookId = :bookId")
    suspend fun deleteByBook(bookId: String): Int
}
