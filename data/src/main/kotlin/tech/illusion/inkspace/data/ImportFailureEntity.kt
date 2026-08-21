package tech.illusion.inkspace.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 一次导入失败。
 *
 * ### 为什么失败项要**持久化**，而不是只活在内存的 `ImportReport` 里
 *
 * 验收标准里有"**错误可见**"这一条，spec §7.5 明写"失败显示错误态并可重试"。
 * 只活在一次导入返回值里的失败列表，用户离开书库页再回来就没了；而重试需要
 * [sourcePath]。⇒ **"错误可见"这条验收标准推出了一张表**，不是过度设计。
 *
 * ### 为什么不能挤进 `books`
 *
 * 失败项**没有 bookId**。`bookId = contentHash` 且 `bookIdOf` 必须跑在 `parse` 之后，
 * 而失败恰恰意味着 `parse` 没跑完 —— 哈希从未算出来。往以 `id` 为主键的表里塞
 * 一个没有 id 的行是做不到的。
 *
 * ### 主键选 [sourcePath]（而不是自增 id）的代价，如实写出来
 *
 * - 同一个源路径下文件被换掉、再次失败 ⇒ **覆盖旧行**。可接受：重试要的就是最新那次。
 *   由 `importFailuresAreKeyedBySourcePathAndReplaceOnRetry` 钉住"恰 1 行且 failedAt
 *   是后一次"。
 * - 用户从**两个不同目录**导入了同名文件 ⇒ 两行互不干扰 ✓（这正是不用 [fileName]
 *   当主键的原因）。
 *
 * @param reason 面向用户的中文一句话，直接上屏。
 * @param reasonClass 拒绝原因的类简名，给统计与重试策略用（**不上屏**）。
 */
@Entity(tableName = "import_failures")
data class ImportFailureEntity(
    @PrimaryKey val sourcePath: String,
    val fileName: String,
    val reason: String,
    val reasonClass: String,
    val failedAt: Long,
)
