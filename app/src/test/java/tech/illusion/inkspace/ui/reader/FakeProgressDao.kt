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

    /**
     * 置为非 null 后，**下一次** [byBook] 会抛出它（模拟读盘故障）。只生效一次。
     *
     * 用来测 `ReaderViewModel.restore()` 的失败路径：读不出存档时必须按"新书"处理并照常
     * 置位 `restored`，否则一次瞬时故障会让整程都不落盘。
     */
    var failNextRead: Throwable? = null

    override suspend fun upsert(progress: ProgressEntity) {
        writes += progress
    }

    override suspend fun byBook(bookId: String): ProgressEntity? {
        failNextRead?.let { boom ->
            failNextRead = null
            throw boom
        }
        return writes.lastOrNull { it.bookId == bookId } ?: seeded?.takeIf { it.bookId == bookId }
    }

    /**
     * [seeded] 也要清掉：它模拟"库里已有的存档行"，删除之后那一行不该还能被 [byBook] 读出来。
     * 只清 [writes] 会让删除后的 `byBook` 返回 [seeded] —— 一个"删了还在"的假绿。
     */
    override suspend fun deleteByBook(bookId: String): Int {
        val had = writes.any { it.bookId == bookId } || seeded?.bookId == bookId
        writes.removeAll { it.bookId == bookId }
        if (seeded?.bookId == bookId) seeded = null
        return if (had) 1 else 0
    }
}
