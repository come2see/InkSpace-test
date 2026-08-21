package tech.illusion.inkspace.data

import kotlinx.coroutines.CompletableDeferred

/**
 * 纯内存 [ProgressDao]，把每次 [upsert] 都记进 [writes]。
 *
 * "写了几次、按什么顺序写的"是 [ProgressRepository] 合并语义的唯一可观测量，而真实 Room
 * 只暴露"最终状态"（REPLACE 之后前一次写入无痕），所以合并语义必须用假 DAO 测。
 *
 * [gate] 用于把一次 `upsert` 挂在写入之前：`ProgressRepository.flush` 在 `dao.upsert` 内部
 * 挂起时，`record` 可以并发进来改 `pending`——那正是"flush 期间的新 record 会不会被吞掉"
 * 这条用例需要的时序，不挂起就构造不出来。
 *
 * [byBook] 用 `writes.lastOrNull { … }` 模拟 `OnConflictStrategy.REPLACE`：同 bookId 的后
 * 一次写入覆盖前一次。这只是为纯 JVM 测试提供的近似；真实 SQLite 上的 REPLACE 行为由
 * `androidTest` 里的 `ProgressRoomRoundTripTest` 单独钉住。
 */
class FakeProgressDao : ProgressDao {

    val writes = mutableListOf<ProgressEntity>()

    /** 置为非 null 后，**下一次** [upsert] 会在写入之前挂起，直到它被 complete。只生效一次。 */
    var gate: CompletableDeferred<Unit>? = null

    /**
     * 置为非 null 后，**下一次** [upsert] 会在写入之前抛出它（模拟数据库临时故障）。只生效一次。
     * 抛在写入之前，所以失败的那次不会留下 [writes] 记录。
     */
    var failNextUpsert: Throwable? = null

    override suspend fun upsert(progress: ProgressEntity) {
        val g = gate
        if (g != null) {
            gate = null // 只挂一次，避免之后的 flush 也被卡住
            g.await()
        }
        failNextUpsert?.let { boom ->
            failNextUpsert = null // 只失败一次，下一次 flush 应当成功
            throw boom
        }
        writes += progress
    }

    override suspend fun byBook(bookId: String): ProgressEntity? =
        writes.lastOrNull { it.bookId == bookId }

    /**
     * 删掉这本书的进度。
     *
     * 因为 [byBook] 是"最后一次匹配的写入"，删除就得把该 bookId 的**全部**写入记录移掉 ——
     * 只移最后一条会让 [byBook] 退回到上一条，那不是 SQL 的行为。
     *
     * 返回 1/0 而不是移掉的记录条数：真实 SQL 的 `DELETE … WHERE bookId = :bookId` 最多删掉
     * **一行**（`bookId` 是主键），而 [writes] 里同一个 bookId 可能有好几条历史记录。
     * 返回记录条数会让 `forget` 的返回值在假 DAO 上比真 DAO 大，那是假 DAO 说谎。
     */
    override suspend fun deleteByBook(bookId: String): Int {
        val had = writes.any { it.bookId == bookId }
        writes.removeAll { it.bookId == bookId }
        return if (had) 1 else 0
    }
}
