package tech.illusion.inkspace.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.illusion.inkspace.book.Anchor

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
