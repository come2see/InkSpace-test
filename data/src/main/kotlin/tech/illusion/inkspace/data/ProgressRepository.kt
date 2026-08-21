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
     * 写入上限不变：仍是每个 flush 周期至多 1 行，最坏两个周期写 2 行。
     *
     * ### 不变量：[record] **必须每次新分配一个 [Pending]**（否则 ABA 回来）
     *
     * `compareAndSet` 的正确性依赖"同一个 [Pending] 引用只会被 set 进去一次"。当前
     * [record] 每次都 `Pending(...)` 新建对象，所以引用天然唯一，不存在 ABA。
     *
     * 破坏这条不变量会引出**两类后果，严重程度不同，别混为一谈**：
     *
     * - **对象池 / 复用同一个可变实例 —— 会丢阅读位置，这是真正危险的那一支。**
     *   池化实例被改写字段后又交回来，`pending === snapshot` 仍然成立，于是 CAS
     *   **误判成功**，清空的是一个**已经装着新位置**的待写值。没人会重试，位置静默丢失。
     * - **`intern` / 不可变实例缓存 —— 不丢位置，但会静默退回旧语义。**
     *   不可变 [Pending] 被 intern 意味着"回到 A"的那个状态与 A **逐字段相同**，
     *   所以 CAS 误判成功清掉的待写值，其位置与刚写进库的完全一致；真正丢的只是一次
     *   `updatedAt` 刷新。效果等于**退回上面那段刚说明被 CAS 有意放弃的结构相等语义**——
     *   是回归，不是数据损坏。
     *
     * 两支的处置相同且都充分：改用带版本号的快照（例如 [Pending] 里加单调递增 seq）
     * 或换成加锁路径。**不要只是把对象复用加上去。**
     */
    private val pending = AtomicReference<Pending?>(null)

    suspend fun load(bookId: String): Anchor? =
        dao.byBook(bookId)?.let { Anchor(it.blockIndex, it.charOffset) }

    /**
     * ★ 忘掉这些书的进度：**先丢那一格待写值，再删进度行，两件事在同一把锁内。**
     *
     * ## 它防的具体 bug：把进度写回一本已经不存在的书
     *
     * 契约第 3 条说待写值"只有一格、不按 bookId 分桶"。删除路径因此有一个别处没有的问题：
     * 若那一格里装的正是**正被删除的那本书**，删完之后下一次 [flush] 会把它 upsert 回去 ——
     * `progress` 表里于是留下一行 `bookId` 在 `books` 里已经没有对应行的孤儿。
     * 没有外键（[ProgressDao.deleteByBook] 的 KDoc 记了实测），所以数据库不会拒绝它。
     * 症状：删掉一本书、重新导入同一个文件（`bookId` 是内容哈希 ⇒ **同一个 id**），
     * 进度"复活"到删除之前读到的位置。
     *
     * ### 前提核实：当前 UI 下这一格**通常**是空的，但"通常"不够
     *
     * 派发让我验证"删除只发生在书库页、此时没有书被打开"。**前半句成立，后半句不足以推出
     * 待写值为空**，逐条读代码：
     *
     * 1. `AppRoot` 只在 `state.reader == null` 的分支里组合 `LibraryScreen`，删除入口在书库页
     *    的卡片上 ⇒ 删除时确实没有书被打开。**这一条核实通过。**
     * 2. 离开阅读器走 `AppNavigator.back()`，它在 `gate` 内 `flush` 一次；`flush` 成功时
     *    `compareAndSet` 会把那一格清空 ⇒ 走到书库页时待写值是 `null`。
     * 3. **但 `back()` 用的是 `flushBestEffort`，它把数据库异常吞掉了**，而 [flush] 按契约
     *    第 4 条**在失败时保留待写值**。所以"一次瞬时数据库故障 + 紧接着删掉刚读的那本书"
     *    这条路上，待写值里装的就是那本书。此后 `AppRoot` 的定时 flush 已随阅读器分支退出
     *    被取消，下一次 flush 发生在**下一本书**打开之后 —— 那时它写下的是**上一本（已删）**
     *    的位置。
     * 4. 而 `AppNavigator.open` 的第 ① 步 `_state.value.reader?.let { flushBestEffort }` 在
     *    这条路上是**空转**（`reader` 已经是 null），挡不住它。
     *
     * ⇒ 这不是"理论可达"，是一条有明确触发序列的路径。所以**处理它，不记成已知限制**。
     *
     * ## 为什么进度删除归本类，而不是让调用方自己调 [ProgressDao.deleteByBook]
     *
     * 因为"删行"和"丢待写值"必须**原子**地一起发生。若拆成两步（调用方先删行、再叫本类丢
     * 待写值），中间那个挂起窗口里一次并发 [flush] 就能把行写回来 —— 那一格随后被丢弃，
     * 于是**孤儿行留下、而且没人再会去清它**。本方法整个跑在 [flush] 用的同一把 [mutex] 里，
     * 而 [flush] 的"读快照 → upsert → CAS 清空"全程持锁，所以两者严格互斥：
     * 本方法要么在那次 flush 完全结束之后跑（它已经清了那一格），要么在它之前跑
     * （那次 flush 拿到的快照 `bookId` 已被丢掉 ⇒ `pending.get()` 返回 null ⇒ 直接 return）。
     *
     * 哨兵：`aFlushRacingADeleteNeverResurrectsTheDeletedBooksProgress`（并发）与
     * `deletingABookDropsItsPendingProgressSoTheNextFlushWritesNothing`（顺序）。
     *
     * ## ⚠️ 只丢**属于这些 id** 的待写值
     *
     * 无条件 `pending.set(null)` 会在"用户正在读 A、后台删了 B"时丢掉 A 的位置。
     * 当前 UI 走不到（前提 1），但那是接线的性质，不是本类的；本类拿到的是一个 id 集合，
     * 判据就该是集合成员关系。由 `deletingOneBookDoesNotDropAnotherBooksPendingProgress` 钉住。
     *
     * @return 每个 id 删掉的进度行数之和（0 = 这些书都没记录过进度）。
     */
    suspend fun forget(bookIds: Set<String>): Int = mutex.withLock {
        // 顺序是承重的：先丢待写值，再删行。反过来（先删行、后丢待写值）在**本方法内部**
        // 是安全的（整段持锁，没有别人能插进来），但它会让下面这行 `deleteByBook` 的挂起点
        // 变成一个语义上的空窗 —— 谁将来把 `withLock` 拆掉，先删行那一版会静默地留下孤儿行，
        // 而先丢待写值那一版最坏只是多丢一次 `updatedAt`。取更保守的那一版。
        val snapshot = pending.get()
        if (snapshot != null && snapshot.bookId in bookIds) {
            pending.compareAndSet(snapshot, null)
        }
        bookIds.sumOf { dao.deleteByBook(it) }
    }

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
            //    钉住。实测（本轮复算）：改成 `pending.set(null)` 的红集是**三条**——
            //    `a record arriving while flush is in flight survives to the next flush`
            //    （`expected:<[(5, 0), (6, 12)]> but was:<[(5, 0)]>`）、
            //    `a flush waiting for the lock reads pending at acquisition time`（同样的期望值）、
            //    以及 `no concurrent record is lost by the compare and clear -- statistical
            //    stress net`（920/2000 轮）。
            //
            //    ⚠️ **这里早先写的是"恰好只有那一条转红"，那句话已被证伪。** 它写于 548c2b4，
            //    而后两条用例是 7d36143 / cc9ecc8 才加的，这个排他量词从未重算。结论（本条件
            //    承重）不受影响、证据反而更强；假的只有"恰好只有一条"。**引用变异结果时写红集、
            //    不要写排他量词**——别人加一条测试就会让它静默变成假话，而没有任何机制会让它变红。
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
            // 即两条修复各挡一个竞态，缺一不可；只有"锁内读 + CAS"是 0。
            //
            // **这张表只主张"哪一格是 0"，不要引用它的绝对量级。** 陈旧率取决于机器核数、
            // 调度与探针本身（探针的假 DAO 里有 `yield()`，真实 Room I/O 不同构）。复审用
            // 独立同构探针复现时，各格量级与这里差 1.5~4 倍，R5/R6 两行的相对大小甚至反了；
            // 唯一稳定复现的结论是"锁内读 + CAS = 0，缺任一条不为 0"。
            //
            // 回归网：竞态 2 由 `no concurrent record is lost by the compare and clear
            // -- statistical stress net` 做**统计性**回归（有界压力，2000 轮）。
            //
            // ⚠️ **别把它的绿当成"原子性还在"的证明——它对这一项的余量薄到近乎没有。** 只回退
            // 原子性、保留引用相等（`if (pending.get() === snapshot) pending.set(null)`）时，
            // 本机（12 核，测时 load average ≈ 235）本轮实测 **14 次运行里只有 1 次转红，
            // 且那次只命中 1 轮 / 2000**；复审在另一台机器上是 8 次里 2 次红、每次 1 轮 / 2000。
            // 也就是说这个变异在本机**多数运行是假绿的**（这比"单核 runner 上可能假绿"严重得多；
            // 那条用例 KDoc 记着"机器越忙、命中越少"的相关性，本次的高负载与它一致，但同样
            // 只是相关性）。
            // 它真正守得住的是修复前的**原版写法整体**（结构相等 + 非原子，命中率约 86%）；
            // 完整的灵敏度分析与免责说明见那条用例自己的 KDoc。
            //
            // （早先这里写的"实测把 CAS 改回非原子清空则 8/8 次运行转红"已不复现，别照它推理：
            // 那个比例既对不上原版写法的实测区间，也远高于只回退原子性时的实际命中率。）
            //
            // 竞态 1 的确定性哨兵是 `a flush waiting for the lock reads pending at
            // acquisition time`。详见 task-9-report.md。
            pending.compareAndSet(snapshot, null)
        }
    }
}
