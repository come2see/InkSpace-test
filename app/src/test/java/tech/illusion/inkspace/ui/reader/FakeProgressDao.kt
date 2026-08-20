package tech.illusion.inkspace.ui.reader

import tech.illusion.inkspace.data.ProgressDao
import tech.illusion.inkspace.data.ProgressEntity

/**
 * `:app` 侧的纯内存 [ProgressDao]。
 *
 * [writes] 只记录**真实发生过的** `upsert`，因此"这次操作有没有 record"是可断言的——
 * 那正是 `ProgressRepository` 契约第 2 条（退化页面列表 / 还原未完成时不得 record）
 * 唯一的可观测量。
 *
 * [seeded] 与 [writes] **刻意分开**：把"上次会话留在库里的进度"塞进 [writes] 会把它算成一次
 * 本次会话的写入，`assertTrue(writes.isEmpty())` 这类断言立刻失去鉴别力。
 *
 * [byBook] 用 `writes.lastOrNull { … }` 模拟 `OnConflictStrategy.REPLACE`，回落到 [seeded]。
 * 真实 SQLite 上的 REPLACE 行为由 `:data` 的 `ProgressRoomRoundTripTest` 单独钉住。
 */
class FakeProgressDao : ProgressDao {

    val writes = mutableListOf<ProgressEntity>()

    /** 模拟"库里已经存着上次会话的进度"。不计入 [writes]。 */
    var seeded: ProgressEntity? = null

    override suspend fun upsert(progress: ProgressEntity) {
        writes += progress
    }

    override suspend fun byBook(bookId: String): ProgressEntity? =
        writes.lastOrNull { it.bookId == bookId } ?: seeded?.takeIf { it.bookId == bookId }
}
