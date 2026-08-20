package tech.illusion.inkspace.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "books")
data class BookEntity(
    @PrimaryKey val id: String,          // 文件内容哈希
    val title: String,
    val author: String?,
    val format: String,
    val filePath: String,
    val importedAt: Long,
    val lastReadAt: Long?,
)
