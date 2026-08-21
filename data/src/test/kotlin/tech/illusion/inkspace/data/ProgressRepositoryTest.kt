package tech.illusion.inkspace.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.illusion.inkspace.book.Anchor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class ProgressRepositoryTest {

    private val bookId = "book-a"

    @Test
    fun `flush writes the recorded anchor`() = runTest {
        val dao = FakeProgressDao()
        val repo = ProgressRepository(dao)

        repo.record(bookId, Anchor(7, 13), 0.25f)
        repo.flush()

        assertEquals(1, dao.writes.size)
        val written = dao.writes.single()
        assertEquals(bookId, written.bookId)
        assertEquals(7, written.blockIndex)
        assertEquals(13, written.charOffset)
        assertEquals(0.25f, written.percent, 0f)
    }

    /**
     * 合并语义的正面：翻页每秒可能发生数次，`record` 必须只攒不写，`flush` 只落最后一次。
     * 若 `record` 直接写盘、或 `pending` 换成队列由 `flush` 逐条写，这里就会看到 3 次写入。
     */
    @Test
    fun `consecutive records collapse into a single write of the last one`() = runTest {
        val dao = FakeProgressDao()
        val repo = ProgressRepository(dao)

        repo.record(bookId, Anchor(1, 0), 0.1f)
        repo.record(bookId, Anchor(2, 0), 0.2f)
        repo.record(bookId, Anchor(3, 40), 0.3f)
        assertEquals("record 不得落盘", 0, dao.writes.size)

        repo.flush()

        assertEquals(1, dao.writes.size)
        assertEquals(3, dao.writes.single().blockIndex)
        assertEquals(40, dao.writes.single().charOffset)
        assertEquals(0.3f, dao.writes.single().percent, 0f)
    }

    /**
     * onPause 与定时器都会调 `flush`，两者挨得很近是常态。第二次 `flush` 无新内容时必须是空操作，
     * 否则每个 flush 周期都在重复写同一行。
     */
    @Test
    fun `second flush without a new record does not write again`() = runTest {
        val dao = FakeProgressDao()
        val repo = ProgressRepository(dao)

        repo.record(bookId, Anchor(4, 4), 0.4f)
        repo.flush()
        repo.flush()
        repo.flush()

        assertEquals(1, dao.writes.size)
    }

    @Test
    fun `flush without any record writes nothing and does not throw`() = runTest {
        val dao = FakeProgressDao()
        val repo = ProgressRepository(dao)

        repo.flush()

        assertEquals(0, dao.writes.size)
    }

    /**
     * **本类里最要紧的一条。** `flush` 在 `dao.upsert` 里挂起的窗口内如果又来了 `record`，
     * 那次新值必须留在 `pending` 里等下一次 `flush`，不能被这次 flush 的收尾无条件清空。
     *
     * 无条件 `pending = null` 的实现在这里会只写出 S1：第二次 `flush` 看到 `pending == null`
     * 直接 return，S2 永久丢失。用户症状是"最后翻的那几页没存上"。
     *
     * 时序由 `StandardTestDispatcher`（`runTest` 的默认调度器）+ `advanceUntilIdle` 钉死，
     * 中间两条断言确保 flush **确实**停在了 `upsert` 内部、且还没写入——否则这条用例会退化成
     * 一次普通的顺序 record/flush，白跑。
     */
    @Test
    fun `a record arriving while flush is in flight survives to the next flush`() = runTest {
        val dao = FakeProgressDao()
        val repo = ProgressRepository(dao)

        repo.record(bookId, Anchor(5, 0), 0.5f)

        val gate = CompletableDeferred<Unit>()
        dao.gate = gate
        val flushing = launch { repo.flush() }
        advanceUntilIdle()
        assertTrue("flush 应挂在 dao.upsert 内部", flushing.isActive)
        assertEquals("挂起点必须在写入之前", 0, dao.writes.size)

        // 就是这一下：写盘在途，用户又翻了一页。
        repo.record(bookId, Anchor(6, 12), 0.6f)

        gate.complete(Unit)
        flushing.join()
        assertEquals(listOf(5 to 0), dao.writes.map { it.blockIndex to it.charOffset })

        repo.flush()

        assertEquals(
            "flush 期间到达的 record 必须仍被落盘",
            listOf(5 to 0, 6 to 12),
            dao.writes.map { it.blockIndex to it.charOffset },
        )
        assertEquals(0.6f, dao.writes.last().percent, 0f)
    }

    /**
     * **锁内读快照的回归哨兵。**
     *
     * 构造"两个 flush 排队、期间来了新 record"的时序：第一个 flush 拿着锁挂在 `dao.upsert` 里，
     * 第二个 flush 卡在 `mutex.lock()` 上；就在这时 `record(S2)`。等锁的那个 flush **必须**写
     * S2——它在**拿到锁的那一刻**才读待写值。
     *
     * 把读挪到 `withLock` 之外，第二个 flush 在排队**之前**就把 S1 读进了局部变量，于是写出
     * `[S1, S1]`：一次完全多余的重复写，而它在真实多线程下就是"用旧锚点覆盖新锚点"的那次写。
     *
     * **这条哨兵能抓什么、不能抓什么，说清楚**：它钉住的是"读发生在取锁之后"这个机制本身。
     * 它**不复现**那个不可恢复的数据丢失场景（新值已提交且待写值已清空，旧值再盖回去）——
     * 那需要真正的多线程抢占，写不出稳定用例。窗口宽度的实测标定见 task-9-report.md。
     *
     * 中间三条断言确保时序真的成立（第一个 flush 挂住、第二个还活着、都还没写），
     * 否则这条用例会退化成两次顺序 flush 而恒绿。
     */
    @Test
    fun `a flush waiting for the lock reads pending at acquisition time`() = runTest {
        val dao = FakeProgressDao()
        val repo = ProgressRepository(dao)

        repo.record(bookId, Anchor(5, 0), 0.5f)

        val gate = CompletableDeferred<Unit>()
        dao.gate = gate
        val holdingLock = launch { repo.flush() }
        advanceUntilIdle()
        val waitingForLock = launch { repo.flush() }
        advanceUntilIdle()
        assertTrue("第一个 flush 应挂在 dao.upsert 内部并持有锁", holdingLock.isActive)
        assertTrue("第二个 flush 应卡在 mutex 上", waitingForLock.isActive)
        assertEquals("两者都还没写", 0, dao.writes.size)

        // 就是这一下：一个 flush 在写盘、另一个在排队，用户又翻了一页。
        repo.record(bookId, Anchor(6, 12), 0.6f)

        gate.complete(Unit)
        holdingLock.join()
        waitingForLock.join()

        assertEquals(
            "等锁的那次 flush 必须在拿到锁时才读待写值",
            listOf(5 to 0, 6 to 12),
            dao.writes.map { it.blockIndex to it.charOffset },
        )
    }

    /**
     * 数据库临时故障不得丢阅读位置：[ProgressRepository.flush] 原样抛出 DAO 的异常
     * （不吞），**且保留待写值**，所以下一次 flush 仍能把同一个位置落盘。
     *
     * 若实现在 upsert 之前就清空待写值，或用 try/catch 把异常吃掉，这条都会转红。
     */
    @Test
    fun `a failed flush keeps pending so the next flush still persists it`() = runTest {
        val dao = FakeProgressDao()
        val repo = ProgressRepository(dao)

        repo.record(bookId, Anchor(9, 4), 0.9f)
        dao.failNextUpsert = IllegalStateException("disk on fire")

        val thrown = runCatching { repo.flush() }.exceptionOrNull()
        assertTrue("flush 必须原样抛出 DAO 的异常，实际：$thrown", thrown is IllegalStateException)
        assertEquals("disk on fire", thrown!!.message)
        assertEquals("失败的那次不该留下写入", 0, dao.writes.size)

        // 故障过去了，同一个位置必须还能落盘。
        repo.flush()

        assertEquals(listOf(9 to 4), dao.writes.map { it.blockIndex to it.charOffset })
    }

    /**
     * 线程安全的最小 [ProgressDao]，只留"最后落盘的那一行"和写入次数。
     *
     * [upsert] 里的 `yield()` 是必需的：它在 `flush` 持锁期间制造一个真实挂起点，
     * 让 `record` 有机会插进"比较—清空"之间。没有它，压力用例几乎不会命中那个窗口。
     */
    private class ConcurrentFakeDao : ProgressDao {
        private val row = AtomicReference<ProgressEntity?>(null)
        val writeCount = AtomicInteger(0)

        override suspend fun upsert(progress: ProgressEntity) {
            yield()
            row.set(progress)
            writeCount.incrementAndGet()
        }

        override suspend fun byBook(bookId: String): ProgressEntity? =
            row.get()?.takeIf { it.bookId == bookId }

        /** `yield()` 同 [upsert]：删除路径也要能在持锁期间被并发 flush 撞上。 */
        override suspend fun deleteByBook(bookId: String): Int {
            yield()
            val had = row.get()?.bookId == bookId
            if (had) row.set(null)
            return if (had) 1 else 0
        }

        fun last(): ProgressEntity? = row.get()
    }

    /**
     * **统计性回归网，不是确定性哨兵。** 守的是竞态 B：
     * `flush` 收尾的"比较—清空"若不是原子的，`record` 可以插在两者之间，
     * 刚记录的新锚点会被那次清空抹掉，且**没有人会重试**——阅读位置静默丢失。
     *
     * 竞态 B 只能靠真实多线程抢占触发，所以这里用有界压力代替确定性时序：
     * 每轮一个记录者 + 两个 flush 者跑在 [Dispatchers.Default] 上，
     * 全部 join 之后再补一次收尾 flush，然后断言**最后落盘的必须是最新锚点**。
     *
     * ### 为什么它没有假红模式（两条修复共同的产物，**不是 CAS 单独的**）
     *
     * 1. 记录者按程序顺序写完最后一个锚点才结束，所以 join 之后 `pending` 只可能是
     *    最新锚点、或已被 CAS 成功清空（CAS 成功 ⇒ 刚写进库的就是它比较的那个值 ⇒
     *    库里那一刻是最新）。
     * 2. **且其后没有任何 flush 能写进更旧的值**——这一环靠的是**读在锁内**：读与写同处
     *    一个临界区，写入顺序必然等于读取顺序，所以后写的不可能比先写的旧。
     *
     * 两条合起来，收尾 flush 之后库里必须是最新锚点，**断言失败 ⟺ 真的丢了更新**。
     *
     * 第 2 环若断（把快照读移回锁外），"无假红"这个性质本身就不再成立——这也正好解释了
     * 为什么 M9（读移回锁外）会让本用例转红。所以别把"无假红"记成 CAS 的功劳。
     *
     * ### 已知弱点：可能**假绿**
     *
     * 命中率取决于机器核数、CPU 竞争与调度运气。**核数少、机器忙、或单纯运气不好时，
     * 可能一次都不命中而全绿**（漏抓）。这不是理论顾虑：实测确实出现过漏抓，
     * 频率见下面"实测灵敏度"一节。对回归网而言假绿是良性失败，假红才有害——所以这里接受它。
     * 无假红实测：本机正确实现下连续 20 次运行全绿；复审独立验到 32/32
     * （20 次常态 + 12 次在 12 个 CPU 忙循环下，单轮从 200 ms 拉到约 430 ms）。
     *
     * ### ⚠️ 做变异实验前先读这段：`:data` 的 jar 陈旧陷阱
     *
     * **`:data` 单测的运行时 classpath 取自 `bundleLibRuntimeToJarDebug` 产出的
     * `classes.jar`，不是 `compileDebugKotlin` 的 classes 目录。** 于是只要变异实验没有
     * 重打这个 jar，测试 JVM 加载的就是**改动前**的类——变异明明编译过了，却**稳定全绿**。
     *
     * 本机实测（把 CAS 改回非原子清空，只排除打包任务）：
     *
     * ```
     * $ ./gradlew :data:testDebugUnitTest -x :data:bundleLibRuntimeToJarDebug
     * > Task :data:compileDebugKotlin        ← 变异确实编译了
     * BUILD SUCCESSFUL                       ← 却是假绿
     * jar mtime 前后不变（12:12:21 → 12:12:21）
     *
     * $ ./gradlew :data:testDebugUnitTest    ← 不排除，jar 重打
     * BUILD FAILED                           ← 立刻抓到
     * ```
     *
     * **正确姿势**：跑 `:data:test` / `:data:testDebugUnitTest`（默认就依赖打包任务），
     * 或显式带上 `:data:bundleLibRuntimeToJarDebug`。**不要只跑
     * `:data:compileDebugUnitTestKotlin` 之类的单编译任务就下结论。**
     *
     * 这个陷阱的危害不是"少测一次"，而是它会让人得出"这条用例是装饰品"的**错误结论**，
     * 进而删掉一张真的网。本项目已有一次复审因此拿到 15/15 假绿——很可能也是更早一轮
     * 复审报出"M9 3/3 绿"的成因。
     *
     * ### 它顺带也盖到竞态 A，但**不可靠**，别拿它当 A 的哨兵
     *
     * 实测（把快照读移回锁外、CAS 保留）：本机 **13 次运行 8 次转红**；复审在 12 核机上
     * 测到 **15/15 全红**。量级随机器与调度变化（同 [ProgressRepository] 那张表的免责说明），
     * 别引用这个比例本身。
     *
     * **不该拿它当 A 的哨兵，理由不是"概率低"，而是它对 A 的检测是"终局巧合"而非机制针对**：
     * 读在锁外时 A 恰好留下与 B 相同的终局（旧值落盘 + `pending` 已被 CAS 清空 ⇒ 收尾
     * flush 无可写），本用例只看终局，所以顺带撞上。换一种同样破坏 A 的写法，终局可能不同，
     * 它就不撞了。
     *
     * 竞态 A 的可靠防线仍是 `a flush waiting for the lock reads pending at acquisition time`
     * ——那条针对机制、确定性、每次必红。两者互补：**这条不能替代它**。
     *
     * ### 实测灵敏度：它守的是"修复前的原版写法整体"，**不是"原子性"单项**
     *
     * 量级随机器与调度变化，见 [ProgressRepository] 里那张表的免责说明。
     *
     * - **回退到修复前的原版写法**（结构相等 + 非原子，即
     *   `if (pending.get() == snapshot) pending.set(null)`）：本机累计 **14 次运行 12 次转红
     *   （约 86%），命中 0–5 轮 / 2000**；复审在另一台 12 核机上 10/10 转红、6–10 轮 / 2000。
     *   典型签名 `final=1 expected=4 writes=1`——只写了一次、写的是最旧锚点，正是竞态 B 的
     *   `[旧]` 签名。
     *
     *   **注意那 2 次漏抓和"仅命中 1 轮"的run：这张网真的会假绿，别把它当必红的哨兵。**
     *   本机（12 核，但基线 load average 常在 90–135）上的观测是：机器越忙、命中越少，
     *   一次在模拟器满负荷时跑出 0/2000。合理推断是 CPU 竞争压掉了真并行、
     *   于是两个 flush 协程更多地顺序执行——**但这条因果我只有相关性证据，未做受控实验验证。**
     * - **只回退原子性、保留引用相等**（`if (pending.get() === snapshot) pending.set(null)`）：
     *   复审实测 **8 次里只有 2 次转红**，每次仅丢 1 轮 / 2000；合并前那轮在本机
     *   （12 核、load average ≈ 235）复算得到 **14 次里 1 次转红**，同样只丢 1 轮 / 2000。
     *   两次独立测量都落在"多数运行假绿"这一侧。
     *
     * **所以这张网守的是原版写法整体，对"原子性"单项的检测是不可靠的。** 倍数差来自本用例的
     * fixture：`record(anchors.first())` 在循环外先记过一次、记录者随后又记同一锚点，于是存在
     * 一对**逐字段相同但引用不同**的 [Pending]；结构相等把"比较通过"的机会从"记录者尚未启动"
     * （极窄）扩大到"记录者停在 #1 与 #2 之间"（一个真实的调度停留点）。
     *
     * **将来若要重构 `flush` 的原子性，不要以为这张网在守着它。**
     */
    @Test
    fun `no concurrent record is lost by the compare and clear -- statistical stress net`() {
        val rounds = 2000
        val lost = mutableListOf<String>()

        repeat(rounds) { round ->
            val dao = ConcurrentFakeDao()
            val repo = ProgressRepository(dao)
            // 同一轮内锚点严格递增，charOffset 就能唯一标识"第几个"。
            val anchors = (1..4).map { Anchor(round % 5, it) }
            repo.record(bookId, anchors.first(), 0f)

            runBlocking(Dispatchers.Default) {
                val recorder = launch {
                    anchors.forEach { a -> repo.record(bookId, a, 0f); yield() }
                }
                val flushers = List(2) { launch { repeat(3) { repo.flush(); yield() } } }
                (flushers + recorder).joinAll()
                repo.flush() // 收尾 flush：待写值若还在，必须在这里落盘
            }

            val finalRow = dao.last()
            val expected = anchors.last()
            if (finalRow == null || finalRow.charOffset != expected.charOffset) {
                lost += "round=$round final=${finalRow?.charOffset} " +
                    "expected=${expected.charOffset} writes=${dao.writeCount.get()}"
            }
        }

        assertEquals(
            "并发 record 被非原子的比较—清空抹掉了 ${lost.size}/$rounds 轮：${lost.take(5)}",
            emptyList<String>(),
            lost,
        )
    }

    @Test
    fun `load restores both anchor components`() = runTest {
        val dao = FakeProgressDao()
        dao.writes += ProgressEntity(
            bookId = bookId,
            blockIndex = 7,
            charOffset = 13,
            percent = 0.25f,
            updatedAt = 1L,
        )
        val repo = ProgressRepository(dao)

        assertEquals(Anchor(7, 13), repo.load(bookId))
    }

    @Test
    fun `load returns null for a book with no stored progress`() = runTest {
        val dao = FakeProgressDao()
        dao.writes += ProgressEntity("other-book", 3, 3, 0.3f, 1L)
        val repo = ProgressRepository(dao)

        assertNull(repo.load(bookId))
    }

    /**
     * 已知边界，不是期望行为：`pending` 只有**一格**，不按 bookId 分桶。换书前不 `flush`，
     * 前一本的最后位置就丢了。这条用例把当前契约钉住，提醒调用方（Task 10/11）在切换书籍
     * 之前必须先 `flush`。
     */
    @Test
    fun `pending holds only one book so switching books without flushing drops the first`() =
        runTest {
            val dao = FakeProgressDao()
            val repo = ProgressRepository(dao)

            repo.record("book-a", Anchor(9, 9), 0.9f)
            repo.record("book-b", Anchor(1, 1), 0.1f)
            repo.flush()

            assertEquals(listOf("book-b"), dao.writes.map { it.bookId })
            assertNull("book-a 的进度确实丢了", repo.load("book-a"))
        }

    // ── forget：删除路径要清的那一格 ─────────────────────────────────────────────

    @Test
    fun `forget drops the pending slot so a later flush writes nothing`() = runTest {
        val dao = FakeProgressDao()
        val repo = ProgressRepository(dao)

        repo.record(bookId, Anchor(5, 12), 0.4f)
        repo.forget(setOf(bookId))
        repo.flush()

        assertEquals(emptyList<String>(), dao.writes.map { it.bookId })
    }

    @Test
    fun `forget only drops the pending slot when it belongs to one of the deleted books`() =
        runTest {
            val dao = FakeProgressDao()
            val repo = ProgressRepository(dao)

            repo.record("reading", Anchor(3, 9), 0.6f)
            repo.forget(setOf("deleted"))
            repo.flush()

            // 无条件 pending.set(null) 会让这条红：正在读的那本位置被删除操作抹掉。
            assertEquals(listOf("reading"), dao.writes.map { it.bookId })
            assertEquals(Anchor(3, 9), repo.load("reading"))
        }

    @Test
    fun `forget reports how many progress rows it removed`() = runTest {
        val dao = FakeProgressDao()
        dao.writes += ProgressEntity("has-progress", 1, 1, 0.1f, 1L)
        val repo = ProgressRepository(dao)

        // 两个 id，只有一个有进度行 ⇒ 1，不是 2、也不是 0。
        assertEquals(1, repo.forget(setOf("has-progress", "never-read")))
    }

    /**
     * ★ [ProgressRepository.forget] 与 [ProgressRepository.flush] **互斥**，所以一次并发
     * flush 不可能把已删的进度写回去。
     *
     * ### 这条为什么用有界压力而不是确定性时序
     *
     * 要复现的窗口是"`forget` 已经删了行、flush 又把它 upsert 回来"，而它只在两者**交错**
     * 时出现。虚拟时间里的 `runTest` 排不出真实抢占，所以同上面那条统计网的形状：
     * [Dispatchers.Default] 上真跑 N 轮。判据是**每一轮结束后库里都不许有那本书的行**。
     *
     * ### ⚠️ 灵敏度（如实记，不要引用成"必红"）
     *
     * 把 `forget` 的 `mutex.withLock` 去掉（换成 `run { … }`）之后，本机（12 核）实测
     * **5 次运行里 5 次转红**，失败消息形如
     * `第 4 轮：删完之后 progress 里还有 book-a 的行 expected null, but was:<ProgressEntity(bookId=book-a, …)>`
     * （命中的轮次每次不同：实测 4 / 294 / 19 / 18 / 243，所以别把轮次当稳定量）。
     *
     * `ConcurrentFakeDao` 的 `upsert` / `deleteByBook` 里各有一个 `yield()` 把窗口撑开。
     * ⚠️ **它们是承重的，但不是"缺了就完全测不到"** —— 实测把两个 `yield()` 都去掉、
     * 破坏仍在，5 次运行里 **2 次**转红（3 次假绿）。所以：
     * - 引用本条时写"5/5 与 2/5"，**不要**写成"必红"，也不要写成"没有 yield 就 0 次"
     *   （我先写成了 0 次，实测证伪，如实改）；
     * - 谁将来动这个夹具，请连带复算这两个比例。
     */
    @Test
    fun `a flush racing a delete never resurrects the deleted books progress`() {
        val rounds = 500
        runBlocking(Dispatchers.Default) {
            val dao = ConcurrentFakeDao()
            val repo = ProgressRepository(dao)
            repeat(rounds) { round ->
                repo.record(bookId, Anchor(round, round), 0.5f)
                val flusher = launch { repo.flush() }
                val deleter = launch { repo.forget(setOf(bookId)) }
                joinAll(flusher, deleter)
                // 收尾：待写值若还在（flush 抢在 forget 之前跑完、之后没人再 record），
                // 它已经被 forget 丢掉了，所以这一次 flush 必须什么都不写。
                repo.flush()
                assertNull(
                    "第 $round 轮：删完之后 progress 里还有 $bookId 的行",
                    dao.byBook(bookId),
                )
            }
        }
    }
}
