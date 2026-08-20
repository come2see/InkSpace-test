package tech.illusion.inkspace.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 进度以 Anchor 的两个分量持久化。**不存页码**——页码依赖字号与视口，换了就失效。
 *
 * 也**不存 `BookIndex.globalOffset`**。理由与页码不同，是更硬的一条：`globalOffset` 是
 * **多对一**的，每个块边界上"前块末尾"和"后块开头"映射到同一个值，而
 * `Anchor.compareTo` 认为前者严格小于后者。存单一整数会把这个区分抹掉，读回来落在哪一侧
 * 不可判定。`blockIndex` + `charOffset` 两个分量是 [tech.illusion.inkspace.book.Anchor]
 * 的无损表示。
 */
@Entity(tableName = "progress")
data class ProgressEntity(
    @PrimaryKey val bookId: String,
    val blockIndex: Int,
    val charOffset: Int,
    val percent: Float,
    val updatedAt: Long,
)
