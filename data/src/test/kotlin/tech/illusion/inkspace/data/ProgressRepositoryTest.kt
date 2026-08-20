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
     * ### 为什么它没有假红模式
     *
     * 记录者按程序顺序写完最后一个锚点才结束，所以 join 之后 `pending` 只可能是
     * 最新锚点、或已被 CAS 成功清空（CAS 成功 ⇒ 刚写进库的就是它比较的那个值 ⇒ 库里
     * 已是最新）。两种情况下收尾 flush 之后库里都必须是最新锚点。断言失败 ⟺ 真的丢了更新。
     *
     * ### 已知弱点：可能**假绿**
     *
     * 命中率取决于机器核数与调度。**单核 runner 上可能一次都不命中而全绿**（漏抓）。
     * 对回归网而言假绿是良性失败，假红才有害——所以这里接受它。
     * 无假红实测：正确实现下连续 20 次运行全绿。
     *
     * ### 它顺带也盖到竞态 A，但**不可靠**，别拿它当 A 的哨兵
     *
     * 实测（把快照读移回锁外、CAS 保留）：**13 次运行里 8 次转红**，约 50–60%。
     * 成因是读在锁外时 A 也会留下同样的终局（旧值落盘 + `pending` 已被 CAS 清空 ⇒
     * 收尾 flush 无可写）。所以本用例是**两个竞态共用的统计网**，对 B 强（下面的数据）、
     * 对 A 只有一半概率。
     *
     * 竞态 A 的可靠防线仍是 `a flush waiting for the lock reads pending at acquisition time`
     * ——那条是确定性的、每次必红。两者互补：**这条不能替代它**。
     *
     * ### 实测灵敏度（本机，量级随机器与调度变化，见 ProgressRepository 里那张表的说明）
     *
     * - 把 CAS 改回非原子的 `if (pending.get() == snapshot) pending.set(null)`：
     *   **8 次运行 8 次转红**，每次丢 2–5 轮 / 2000。典型签名 `final=1 expected=4 writes=1`
     *   ——只写了一次、且写的是最旧的锚点，正是竞态 B 的 `[旧]` 签名。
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
}
