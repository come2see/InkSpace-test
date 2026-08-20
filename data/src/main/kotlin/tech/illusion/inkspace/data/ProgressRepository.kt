package tech.illusion.inkspace.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tech.illusion.inkspace.book.Anchor
import java.util.concurrent.atomic.AtomicReference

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
 *
 * 2. **下面两种情况都不得调用 [record]，各自独立成立，命中任一条就必须跳过本次 record。**
 *    两者的用户症状与第 1 条相同：重开 App 回到全书开头。
 *
 *    - **(2a) 页面列表退化时**，即 `pages.size == 1 && pages[0].lines.isEmpty()`。这种单空页
 *      "不代表任何位置"，它的 `startAnchor` 退化成 `Anchor.START`；Compose 首帧 0×0 视口
 *      走的就是这条路径。`coerceAtLeast(0)` 这类兜底对它**完全无效**（它给出貌似合法的 0，
 *      不是 -1）。详见 `Paginator.paginate` 的"单空页不是一个位置"一节。
 *    - **(2b) 位置还没从数据库还原完毕时**，即 `restore()` 尚未完成。这一条**不被 (2a) 覆盖**：
 *      调用方的当前锚点字段初值就是 `Anchor.START`，若一次带着**合法**视口的重排
 *      （`onLayoutChanged` → `repaginate` → `publish`）先于 `restore()` 到达，页面列表**不退化**、
 *      (2a) 的守卫放行，record 下去的却是那个尚未被还原覆盖的 `Anchor.START`。两个触发源
 *      （`LaunchedEffect { restore() }` 与布局回调）互不排序，所以这不是理论情形。
 *
 *    **本仓库两条都不做检查**——它拿到的只是一个 [Anchor]，既分不出这个 `Anchor(0, 0)`
 *    是真的书首还是退化页，也不知道调用方还原到哪一步了。判断必须在还能看见页面列表与
 *    还原状态的地方做。
 *
 * 3. **换书之前先 [flush]。** 待写值只有一格、不按 bookId 分桶，所以 `record(A, …)` 后
 *    紧接 `record(B, …)` 会让 A 的位置永久丢失。由
 *    `pending holds only one book so switching books without flushing drops the first` 钉住。
 *
 *    **这不只是"换书"这一个动作的事，M1 自己的验收路径就会踩到它。** 计划里 [flush] 只挂在
 *    定时器与 `Activity` 的 `ON_PAUSE` 上，而阅读器与书架是**同一个 Activity 里的 Compose
 *    分支切换**：离开阅读器只会让阅读器 composable 退出组合、连带取消定时 flush 的
 *    `LaunchedEffect` 并 dispose 生命周期观察者，**`ON_PAUSE` 不会触发**（Activity 一直是
 *    resumed）。于是离开阅读器时**一次 flush 都不会发生**，随后打开另一本书的 `record`
 *    直接把上一本的待写值冲掉。症状正是 M1 的验收标准"退出重进位置不丢"反过来：
 *    位置陈旧达一个定时周期。**调用方必须在离开阅读器时显式 [flush]**，不能指望 `ON_PAUSE`。
 *
 * 4. [flush] 是 suspend 的，且**不吞异常**：数据库出错会原样抛给调用方。但**待写值会保留**，
 *    所以下一次 [flush] 仍能把同一个位置落盘——数据库临时故障不会丢阅读位置。由
 *    `a failed flush keeps pending so the next flush still persists it` 钉住。
 *
 * 5. **[load] 只读数据库，不看待写值。** `record` 之后不 [flush] 就 [load]，拿到的是**旧值**。
 *    当前调用序列（启动时 load 一次 → 之后只 record/flush）不会踩到；但书架若要显示"上次读到
 *    哪"，必须先 [flush]，否则读到的是上一个 flush 周期的位置。
 *
 * 6. **[percent] 在 M1 是只写的。** [record] 收下它并存进 `progress.percent`，但本仓库没有
 *    任何读出它的接口（[load] 只还 [Anchor]）。要显示百分比就自己用
 *    `BookIndex.globalOffset` 换算——那是 `globalOffset` **唯一允许**的用途；要读存量值则直接
 *    用 [ProgressDao.byBook]。
 */
class ProgressRepository(private val dao: ProgressDao) {

    private data class Pending(val bookId: String, val anchor: Anchor, val percent: Float)

    private val mutex = Mutex()

    /**
     * 待写值。用 [AtomicReference] 而不是 `@Volatile var`，是为了让 [flush] 收尾的
     * "比较—清空"成为**一条原子指令**（见 [flush] 里的说明），而不是可被 [record] 插进去的两步。
     *
     * 顺带的语义变化：`compareAndSet` 按**引用**相等比较，而原先的 `pending == snapshot` 是
     * [Pending] 作为 data class 的**结构**相等。于是 flush 在途时收到一次**逐字段相同**的
     * [record]，现在**不再**被当作"已写过"而丢弃——待写值保留，下一次 flush 会再写一遍
     * （位置相同，只是刷新 `updatedAt`）。方向是更保守的：宁可多写一次，不冒丢 record 的风险。
     */
    private val pending = AtomicReference<Pending?>(null)

    suspend fun load(bookId: String): Anchor? =
        dao.byBook(bookId)?.let { Anchor(it.blockIndex, it.charOffset) }

    fun record(bookId: String, anchor: Anchor, percent: Float) {
        pending.set(Pending(bookId, anchor, percent))
    }

    suspend fun flush() {
        mutex.withLock {
            // **读取必须在锁内。** 放到 `withLock` 之前会开一个提交乱序窗口：协程 A 读到旧快照后、
            // 在拿到锁之前被抢占，期间协程 B 读到新快照、拿锁、写入、并因 `pending == 快照` 把
            // `pending` 清空；A 再拿到锁就把**旧**锚点覆盖回去，而此时 `pending` 已是 null，
            // 谁都补不回来——阅读位置不可恢复地退回旧值。
            //
            // 字段的可见性（无论 `@Volatile` 还是 [AtomicReference]）管不了"读快照—取锁"
            // 这一整段的原子性。读移入锁内后，取到锁的那一刻才读，于是**最后写入的一定是
            // 最新的待写值**。实测数据见下面清空处的表格（"锁外"那三行）。
            //
            // 按 M1 计划接线时这个窗口打不开：`record` 在 `publish()` 里、`flush` 在
            // `LaunchedEffect` 与生命周期观察者里，**都在 Main 单线程上**，两者之间没有挂起点。
            // 一旦有人把 flush 挪到 `Dispatchers.IO`——对数据库写入是极自然的动作——窗口就开了。
            //
            // 常规回归哨兵是 `a flush waiting for the lock reads pending at acquisition time`：
            // 它钉住"锁内读"这个机制本身（等锁的那次 flush 必须写最新值），但它**不复现**上面那个
            // 不可恢复场景——那需要真正的多线程抢占，测不稳。详见 task-9-report.md。
            val snapshot = pending.get() ?: return
            dao.upsert(
                ProgressEntity(
                    bookId = snapshot.bookId,
                    blockIndex = snapshot.anchor.blockIndex,
                    charOffset = snapshot.anchor.charOffset,
                    percent = snapshot.percent,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            // **条件是承重的，且这个"比较—清空"必须原子。** 两件事，别当成一件：
            //
            // 1. **条件本身**不是防御性冗余：`dao.upsert` 是 suspend 的，本协程在它内部挂起的
            //    窗口里 `record` 可以进来把待写值换成新值（`record` 不取 mutex）。无条件清空会
            //    把那次新值一起丢掉，下一次 flush 看到 null 直接 return，用户最后翻的几页永久
            //    不落盘。由 `a record arriving while flush is in flight survives to the next flush`
            //    钉住，并已实测：改成 `pending.set(null)`，恰好只有那一条转红。
            //
            // 2. **`if (pending == snapshot) pending = null` 这个写法本身有第二个竞态**，与上面
            //    "读快照要在锁内"那条**互相独立**：它是一次读—改—写，`record` 可以正好插在
            //    "比较通过"与"执行清空"之间，于是刚记录的新值被这次清空**抹掉**——待写值变 null，
            //    没人会重试，那个位置永久丢失。`compareAndSet` 把两步合成一条原子指令，
            //    `record` 要么在它之前（比较失败，保留新值）要么在它之后（新值仍在），没有中间态。
            //
            // 两个竞态的实测隔离（20000 次并发双 flush，判据"补一次收尾 flush 后最终值仍是旧值"；
            // 写入序列 `[新, 旧]` 是竞态 1，`[旧]` 单写是竞态 2）：
            //
            //   读位置    清空方式   加宽   陈旧率      签名
            //   锁内      非原子     —      88/20000    [旧]        ← 只剩竞态 2
            //   锁外      非原子     —      42/20000    两者都有
            //   锁外      非原子     yield  386/20000   [新,旧]     ← 竞态 1 加宽
            //   锁内      CAS        —      0/20000     —           ← 本实现
            //   锁外      CAS        yield  353/20000   [新,旧]     ← CAS 挡不住竞态 1
            //   锁内      非原子     yield  1565/20000  [旧]        ← CAS 是竞态 2 的唯一解
            //
            // 即两条修复各挡一个竞态，缺一不可；只有"锁内读 + CAS"是 0。**竞态 2 没有常规
            // 回归哨兵**：它同样需要真正的多线程抢占，而 CAS 之后已无"两步"可退化，
            // 原子性由 JDK 原语保证而非由测试保证。详见 task-9-report.md。
            pending.compareAndSet(snapshot, null)
        }
    }
}
