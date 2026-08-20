package tech.illusion.inkspace.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tech.illusion.inkspace.book.Anchor

/**
 * 进度读写。
 *
 * 翻页可能每秒发生数次，每次都写盘既浪费又拖慢翻页。因此 [record] 只更新内存待写值，
 * 由调用方在定时器与 onPause 时调用 [flush] 落盘——摘下头显直接断电也最多丢一个 flush 周期。
 *
 * ### 调用契约（调用方必读）
 *
 * 1. **传进来的必须是当前页的 `Page.startAnchor`，不能是 `endAnchor`。** `endAnchor` 是
 *    **不含**语义：跨块时它等于 `Anchor(b, len_b)`，严格小于下一页的 `Anchor(b + 1, 0)`，
 *    再用 `pages.indexOfLast { it.startAnchor <= anchor }` 定位就会落到**上一页**，
 *    症状是"重开 App 退了一页"。详见 `Page` 的 KDoc 第 1 条。
 * 2. **`pages.size == 1 && pages[0].lines.isEmpty()` 时不得调用 [record]。** 这种单空页
 *    "不代表任何位置"，它的 `startAnchor` 退化成 `Anchor.START`；Compose 首帧 0×0 视口
 *    走的就是这条路径。存进来就是把阅读位置静默重置到全书开头，而且 `coerceAtLeast(0)`
 *    这类兜底对它完全无效（它返回貌似合法的 0，不是 -1）。详见 `Paginator.paginate` 的
 *    "单空页不是一个位置"一节。本仓库**不做这项检查**——它拿到的只是一个 [Anchor]，
 *    分不出这个 `Anchor(0, 0)` 是真的书首还是退化页；判断必须在还能看见页面列表的地方做。
 * 3. **换书之前先 [flush]。** 待写值只有一格、不按 bookId 分桶，所以 `record(A, …)` 后
 *    紧接 `record(B, …)` 会让 A 的位置永久丢失。由
 *    `pending holds only one book so switching books without flushing drops the first` 钉住。
 * 4. [flush] 是 suspend 的，且不吞异常：数据库出错会原样抛给调用方。
 */
class ProgressRepository(private val dao: ProgressDao) {

    private data class Pending(val bookId: String, val anchor: Anchor, val percent: Float)

    private val mutex = Mutex()
    @Volatile private var pending: Pending? = null

    suspend fun load(bookId: String): Anchor? =
        dao.byBook(bookId)?.let { Anchor(it.blockIndex, it.charOffset) }

    fun record(bookId: String, anchor: Anchor, percent: Float) {
        pending = Pending(bookId, anchor, percent)
    }

    suspend fun flush() {
        val snapshot = pending ?: return
        mutex.withLock {
            dao.upsert(
                ProgressEntity(
                    bookId = snapshot.bookId,
                    blockIndex = snapshot.anchor.blockIndex,
                    charOffset = snapshot.anchor.charOffset,
                    percent = snapshot.percent,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            // 条件判断是**承重**的，不是防御性冗余：`dao.upsert` 是 suspend 的，本协程在它内部
            // 挂起的窗口里 `record` 可以并发进来把 `pending` 换成新值（`record` 不取 mutex）。
            // 无条件 `pending = null` 会把那次新值一起丢掉，下一次 flush 看到 null 直接 return，
            // 用户最后翻的几页永久不落盘。由
            // `a record arriving while flush is in flight survives to the next flush` 钉住，
            // 并已实测：改成无条件清空，恰好只有那一条转红。
            if (pending == snapshot) pending = null
        }
    }
}
