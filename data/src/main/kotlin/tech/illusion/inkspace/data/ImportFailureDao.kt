package tech.illusion.inkspace.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ImportFailureDao {

    /**
     * REPLACE 而不是 ABORT：同一个 [ImportFailureEntity.sourcePath] 重试后再失败是**常态**
     * （用户点"重试"、文件仍然坏）。ABORT 会在第二次失败时抛 `SQLiteConstraintException`，
     * 把"导入失败"升级成"App 崩溃"。
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(failure: ImportFailureEntity)

    /**
     * 书库页的错误卡片。**必须是 `Flow`**，理由与 [BookDao.libraryByRecentlyRead] 同源：
     * 重试成功后这一行会被 [deleteBySourcePath] 删掉，页面要立刻少一张错误卡，
     * 而不是等下一次进入书库。
     */
    @Query("SELECT * FROM import_failures ORDER BY failedAt DESC")
    fun allAsFlow(): Flow<List<ImportFailureEntity>>

    /** 一次性读，给测试与非 UI 调用方（统计、重试队列）用。 */
    @Query("SELECT * FROM import_failures ORDER BY failedAt DESC")
    suspend fun all(): List<ImportFailureEntity>

    /** 重试成功后清掉这一行。 */
    @Query("DELETE FROM import_failures WHERE sourcePath = :sourcePath")
    suspend fun deleteBySourcePath(sourcePath: String)
}
