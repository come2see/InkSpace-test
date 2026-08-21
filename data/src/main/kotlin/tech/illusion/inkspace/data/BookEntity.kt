package tech.illusion.inkspace.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 一本已导入的书。
 *
 * ### v2 新增的三列，以及**刻意不加**的两列
 *
 * - [sizeBytes]：设置页的"总占用"与书库卡片都要显示。**存下来而不是每次 `File.length()`**，
 *   因为副本可能已被删（用户手动清了 `files/`），那时应该显示"最后已知大小"而不是 0。
 * - [coverPath]：封面墙。TXT 无封面 ⇒ 恒为 `null`，走占位封面。**不存位图 blob** ——
 *   Room 里放大对象会把每一次书库查询都拖上磁盘。
 * - [addedAtSourcePath]：失败项重试与"这本书从哪来"的展示。
 *
 * **不加 `charset`。** `parseMeta` 那一份 charset 只看了头部 4096 字节
 * （`book-core-contracts.md` §2.1），存下来将来拿它解全书 = **整本乱码且不报错**。
 * 真要缓存必须缓存 `parse` 那一份，且与"用户手动切换编码"共用同一字段 ⇒ 属 M5。
 * ⚠️ 早先"当前 `BookEntity` 没有 charset 列所以这条结构上不可达"的说法只是**巧合，不是防线**：
 * 现在这份 KDoc 才是防线。
 *
 * **不加 `importError`。** 失败项**没有 bookId**（哈希从未算出来，`bookIdOf` 在 `parse`
 * 之后才跑），放不进以 [id] 为主键的 `books`。它们去 [ImportFailureEntity]。
 *
 * ### 三个新列都有默认值，这是承重的
 *
 * 默认值让 v1 时代写的构造点（含 instrumented 夹具）**逐字不变**地继续编译，于是
 * `allBooksOrderReadFirstThenNewestImportWithNullsLast` 这条 M1 排序用例是**迁移过来的**
 * 而不是重写的 —— 它的鉴别余量（"读过的两本反而拥有最大 `importedAt`"）原样保留。
 * 迁移 SQL 里的 `DEFAULT 0` / 可空 也必须与这里的默认值对齐。
 */
@Entity(tableName = "books")
data class BookEntity(
    @PrimaryKey val id: String,          // 文件内容哈希
    val title: String,
    val author: String?,
    val format: String,
    val filePath: String,
    val importedAt: Long,
    val lastReadAt: Long?,
    val sizeBytes: Long = 0L,
    val coverPath: String? = null,
    val addedAtSourcePath: String? = null,
)
