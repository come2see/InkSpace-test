package tech.illusion.inkspace.ui.reader

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.BookMeta
import tech.illusion.inkspace.book.Chapter
import tech.illusion.inkspace.book.ImageBlock
import tech.illusion.inkspace.book.Paragraph
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.layout.Paginator
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.book.layout.Viewport
import tech.illusion.inkspace.data.ProgressEntity
import tech.illusion.inkspace.data.ProgressRepository

/**
 * [ReaderViewModel] 的状态机回归。
 *
 * 断行器与 DAO 都是替身，所以每一条断言都是算得出来的确定值，而不是"跑出来是什么就断言什么"。
 *
 * ### 标准夹具（除个别用例另行构造）
 *
 * 三个 90 字的段落、每段自成一章；`fontSizePx = 10`、行距倍数 1 ⇒ 行高 10px；
 * 视口 `100 × 30` ⇒ 每行 10 字、每页 3 行。于是每章 9 行 = **3 页**，页首锚点是
 * `(b, 0) / (b, 30) / (b, 60)`，全书 270 字。
 *
 * 每条用例的**变异对照**（把实现改坏、确认恰好这一条变红）记在 task-10-report.md。
 */
class ReaderViewModelTest {

    private val typography = Typography(
        fontSizePx = 10f,
        lineSpacingMultiplier = 1f,
        // 与行高相等，和生产里 withBlankLineParagraphSpacing 的结果同构。
        // Paginator 只把它当预留高度，本文件不渲染，所以取值只影响分页容量。
        paragraphSpacingPx = 10f,
        fontFamilyId = "test",
    )
    private val paginator = Paginator(FakeLineBreaker())
    private val viewport = Viewport(widthPx = 100f, heightPx = 30f)

    private val dao = FakeProgressDao()
    private val repo = ProgressRepository(dao)

    private fun parsed(blocks: List<Block>, chapters: List<Chapter>) = ParsedBook(
        meta = BookMeta(title = "夹具", format = BookFormat.TXT),
        chapters = chapters,
        blocks = blocks,
    )

    /** 标准夹具：三章，每章一个 90 字段落 ⇒ 每章 3 页。 */
    private fun threeChapterBook() = parsed(
        blocks = listOf(
            Paragraph("甲".repeat(90)),
            Paragraph("乙".repeat(90)),
            Paragraph("丙".repeat(90)),
        ),
        chapters = listOf(Chapter("第一章", 0), Chapter("第二章", 1), Chapter("第三章", 2)),
    )

    private fun vm(book: ParsedBook = threeChapterBook()) =
        ReaderViewModel(book, repo, BOOK_ID)

    private fun ReaderViewModel.layout(
        vp: Viewport = viewport,
        ty: Typography = typography,
    ) = onLayoutChanged(paginator, vp, ty)

    // ── 翻页与跨章 ──────────────────────────────────────────────────────────────

    @Test
    fun nextPageAtChapterEndEntersTheNextChapter() = runTest {
        val vm = vm()
        vm.layout()
        vm.restore()

        assertEquals(Anchor(0, 0), vm.state.value.page!!.startAnchor)
        vm.nextPage()
        assertEquals(Anchor(0, 30), vm.state.value.page!!.startAnchor)
        vm.nextPage()
        assertEquals("章末页", Anchor(0, 60), vm.state.value.page!!.startAnchor)
        assertEquals(3, vm.state.value.pageInChapter)

        // 章末再翻 ⇒ 下一章的第一页
        vm.nextPage()
        val state = vm.state.value
        assertEquals("第二章", state.chapterTitle)
        assertEquals(Anchor(1, 0), state.page!!.startAnchor)
        assertEquals(1, state.pageInChapter)
        assertEquals(3, state.pagesInChapter)
    }

    @Test
    fun prevPageAtChapterStartReturnsToTheLastPageOfThePreviousChapter() = runTest {
        val vm = vm()
        dao.seeded = entity(Anchor(1, 0))
        vm.layout()
        vm.restore()
        assertEquals(Anchor(1, 0), vm.state.value.page!!.startAnchor)
        assertEquals(1, vm.state.value.pageInChapter)

        vm.prevPage()
        val state = vm.state.value
        assertEquals("第一章", state.chapterTitle)
        // 最后一页，不是第一页——这是本条的全部意义。
        assertEquals(Anchor(0, 60), state.page!!.startAnchor)
        assertEquals(3, state.pageInChapter)
        assertEquals(3, state.pagesInChapter)
    }

    @Test
    fun theLastPageOfTheLastChapterDoesNotAdvance() = runTest {
        val vm = vm()
        dao.seeded = entity(Anchor(2, 60))
        vm.layout()
        vm.restore()
        assertEquals(Anchor(2, 60), vm.state.value.page!!.startAnchor)

        vm.nextPage()
        assertEquals("全书末页翻页应无动作", Anchor(2, 60), vm.state.value.page!!.startAnchor)
        assertEquals("第三章", vm.state.value.chapterTitle)
    }

    // ── 重排后保位 ──────────────────────────────────────────────────────────────

    @Test
    fun relayoutKeepsThePositionAcrossAViewportChange() = runTest {
        val vm = vm()
        dao.seeded = entity(Anchor(1, 30))
        vm.layout()
        vm.restore()
        assertEquals(Anchor(1, 30), vm.state.value.page!!.startAnchor)

        // 视口变矮：每页 3 行 → 2 行，第二章 9 行 ⇒ 5 页，页首锚点 (1,0)(1,20)(1,40)(1,60)(1,80)
        vm.layout(Viewport(widthPx = 100f, heightPx = 20f))

        val state = vm.state.value
        assertEquals("第二章", state.chapterTitle)
        assertEquals(5, state.pagesInChapter)
        val page = state.page!!
        // 原来的位置 (1,30) 必须仍落在当前页内（startAnchor 含、endAnchor 不含）。
        assertTrue("页首不得晚于原位置：${page.startAnchor}", page.startAnchor <= Anchor(1, 30))
        assertTrue("页尾必须晚于原位置：${page.endAnchor}", Anchor(1, 30) < page.endAnchor)
        assertEquals(Anchor(1, 20), page.startAnchor)
    }

    // ── indexOfLast 返回 -1 的两个触发点 ────────────────────────────────────────

    @Test
    fun anAnchorEarlierThanTheFirstPageOfItsChapterResolvesToPageZero() = runTest {
        // 触发点 1：首章之前有前置内容。BookIndex.chapterIndexOf 对落在前置内容里的锚点
        // 返回 0，而第 0 章的第一页从 chapters[0].startBlock = 1 开始，于是页首晚于锚点。
        val book = parsed(
            blocks = listOf(Paragraph("版权页"), Paragraph("甲".repeat(90))),
            chapters = listOf(Chapter("第一章", 1)),
        )
        val vm = vm(book)
        dao.seeded = entity(Anchor(0, 2)) // 前置内容里的位置
        vm.layout()
        vm.restore()

        val state = vm.state.value
        assertNotNull("不得因 indexOfLast == -1 而崩或空", state.page)
        assertEquals(Anchor(1, 0), state.page!!.startAnchor)
        assertEquals(1, state.pageInChapter)
        assertEquals("第一章", state.chapterTitle)
    }

    @Test
    fun anAnchorOnAZeroLengthChapterHeadResolvesToPageZero() = runTest {
        // 触发点 2：章首是零长度块（章首插图）。它产不出任何 LineBox，第一页的 startAnchor
        // 跳到了下一个块，而 Anchor(章首块, 0) 仍属于本章。
        val book = parsed(
            blocks = listOf(
                Paragraph("甲".repeat(30)),
                ImageBlock("chapter-two-cover"),
                Paragraph("乙".repeat(90)),
            ),
            chapters = listOf(Chapter("第一章", 0), Chapter("第二章", 1)),
        )
        val vm = vm(book)
        dao.seeded = entity(Anchor(1, 0)) // 正落在那张插图上
        vm.layout()
        vm.restore()

        val state = vm.state.value
        assertNotNull("不得因 indexOfLast == -1 而崩或空", state.page)
        assertEquals(Anchor(2, 0), state.page!!.startAnchor)
        assertEquals(1, state.pageInChapter)
        assertEquals("第二章", state.chapterTitle)
    }

    // ── 两条 record 守卫（互相独立） ─────────────────────────────────────────────

    @Test
    fun aLegalLayoutArrivingBeforeRestoreDoesNotRecord() = runTest {
        val vm = vm()
        dao.seeded = entity(Anchor(1, 30))

        // 只有布局回调先到，restore() 还没跑。
        vm.layout()

        // 视口合法、页面列表**不退化**——所以拦住这次 record 的只可能是 restored 那条守卫，
        // 不是单空页那条。这两句是本条用例与 aDegenerateViewport… 相互独立的凭据。
        assertNotNull("视口合法，页面必须排得出来", vm.state.value.page)
        assertEquals(3, vm.state.value.pagesInChapter)

        repo.flush()
        assertTrue("还原之前不得 record，否则会把未还原的 Anchor.START 存成阅读位置", dao.writes.isEmpty())

        // 还原之后才允许写，且写的是还原后的位置。
        vm.restore()
        repo.flush()
        assertEquals(1, dao.writes.size)
        assertEquals(Anchor(1, 30), dao.writes.single().let { Anchor(it.blockIndex, it.charOffset) })
    }

    @Test
    fun aDegenerateViewportDoesNotRecordAndDoesNotLoseThePosition() = runTest {
        // 成因 2（视口瞬态）：内容没问题，Compose 首帧 0×0 之类。重排即可恢复。
        val vm = vm()
        dao.seeded = entity(Anchor(1, 30))
        vm.layout()
        vm.restore()
        repo.flush()
        assertEquals(1, dao.writes.size)
        val percentBefore = vm.state.value.percent

        vm.layout(Viewport(widthPx = 0f, heightPx = 0f))

        val degenerate = vm.state.value
        assertNull("单空页不代表任何位置，不得当作 page 0 展示", degenerate.page)
        assertEquals(0, degenerate.pageInChapter)
        assertEquals("百分比不该因为一次首帧 0×0 跳回 0%", percentBefore, degenerate.percent, 1e-6f)

        repo.flush()
        assertEquals("退化时不得 record", 1, dao.writes.size)

        // 翻页在退化状态下必须是无动作，而不是拿 index ± 1 去翻一个不存在的页。
        vm.nextPage()
        vm.prevPage()
        repo.flush()
        assertEquals(1, dao.writes.size)

        // 真实视口到达后，位置必须还在原处。
        vm.layout()
        assertEquals(Anchor(1, 30), vm.state.value.page!!.startAnchor)
        assertEquals("第二章", vm.state.value.chapterTitle)
    }

    /**
     * **一本 0 块的书：不崩，但也什么都显示不出来。**
     *
     * 这是 [tech.illusion.inkspace.AppNavigator.open] 那道 `book.blocks.isEmpty()` 闸门**背后**的
     * 行为，钉在这里当可执行文档：闸门挡住的是"用户看到一张无解释的白页"，而这条描述的是"如果挡不住，
     * 状态机本身是什么表现"。两者不重复——闸门在 `:app` 的导航层，本条在状态机层。
     *
     * M1 里这条状态**当前不可达**（生产里 [ReaderViewModel] 只由 `AppNavigator.open` 构造，
     * 而那里已经拒收 0 块的书）。留着它有两个理由：
     *
     * 1. `relayout` / `publish` / `nextPage` 的退化分支（`currentPageIndex() == null` 时
     *    直接返回）是**真实存在的生产代码**，之前没有任何用例覆盖 `blocks` 为空这一种进入方式；
     * 2. M2 的 EPUB 解析器完全可能产出 0 块的章甚至 0 块的书，那时这条会从"文档"变回"回归"。
     *
     * 断言的重点是**不崩 + 不假装有位置**：`page` 为 null（而不是一个空的 page 0）、
     * 不 record（否则会把一个无意义的锚点写成阅读位置）。
     */
    @Test
    fun aBookWithNoBlocksProducesNoPageAndRecordsNothing() = runTest {
        val vm = vm(parsed(blocks = emptyList(), chapters = emptyList()))
        vm.layout()
        vm.restore()

        val state = vm.state.value
        assertNull("0 块的书排不出任何页，不得当作 page 0 展示", state.page)
        assertEquals("", state.chapterTitle)
        assertEquals(0, state.pageInChapter)
        assertEquals(0, state.pagesInChapter)
        assertEquals(0f, state.percent, 1e-6f)

        // 翻页必须是无动作而不是崩溃或越界。
        vm.nextPage()
        vm.prevPage()
        assertNull(vm.state.value.page)

        repo.flush()
        assertTrue("退化状态下不得把一个无意义的锚点写成阅读位置", dao.writes.isEmpty())
    }

    /**
     * **两个方向都跳不动时，仍然要提交本次的章号与页列表。**
     *
     * `relayout` 早先在这条路径上直接 `return`，于是 `chapterIndex` / `pages` 停在上一次的值
     * 上，而 `anchor` 已经指向 `chapterIndexOf` 刚解析出来的**另一章**——一份错配状态，
     * 下一次 `nextPage()` 会去索引那个陈旧列表。
     *
     * 夹具：整本书没有一个可排文本的块（两章各一张 ImageBlock），锚点落在**第二章**。
     * 于是 `moveToChapter(2)` 越界失败、`moveToChapter(0, atEnd = true)` 一路扫到边界也失败。
     * 断言的重点是 `chapterTitle` —— 它是 `chapterIndex` 唯一的对外可观测量：修好之后是
     * "第二章"（本次的 `idx`），修好之前是初始 `ReaderState()` 的空串（`publish` 从未发生）。
     *
     * M1 里这条路径**不可达**（`TxtParser` 会滤掉空段落，非空的书没有空章），所以这条既是
     * 回归也是 M2 的前置文档。同时钉住"提交不等于 record"：退化列表下不得写进度。
     */
    @Test
    fun aBookWhereNoChapterCanBeLaidOutStillCommitsTheChapterItResolvedTo() = runTest {
        val book = parsed(
            blocks = listOf(ImageBlock("cover"), ImageBlock("plate")),
            chapters = listOf(Chapter("第一章", 0), Chapter("第二章", 1)),
        )
        val vm = vm(book)
        dao.seeded = entity(Anchor(1, 0)) // 第二章
        vm.layout()
        vm.restore()

        val state = vm.state.value
        assertNull("排不出任何一行，page 必须为 null", state.page)
        assertEquals("章号必须跟上本次解析到的那一章", "第二章", state.chapterTitle)
        assertEquals(0, state.pageInChapter)

        // 提交 ≠ record：退化列表不代表任何位置。
        repo.flush()
        assertTrue("退化状态下不得写进度", dao.writes.isEmpty())

        // 翻页仍然是无动作，而不是去索引一个陈旧的页列表。
        vm.nextPage()
        vm.prevPage()
        assertNull(vm.state.value.page)
    }

    @Test
    fun aChapterThatCannotProduceAnyLineIsSkippedInBothDirections() = runTest {
        // 成因 1（内容退化）：第二章整章只有一张 ImageBlock。重排多少次结果都一样，
        // 必须按"空章"处理继续跳章，否则调用方在这里空转。
        val book = parsed(
            blocks = listOf(
                Paragraph("甲".repeat(90)),
                ImageBlock("only-an-image"),
                Paragraph("丙".repeat(90)),
            ),
            chapters = listOf(Chapter("第一章", 0), Chapter("第二章", 1), Chapter("第三章", 2)),
        )
        val vm = vm(book)
        dao.seeded = entity(Anchor(0, 60)) // 第一章末页
        vm.layout()
        vm.restore()
        assertEquals("第一章", vm.state.value.chapterTitle)

        // 往后：跳过空的第二章，落在第三章第一页。
        vm.nextPage()
        assertEquals("第三章", vm.state.value.chapterTitle)
        assertEquals(Anchor(2, 0), vm.state.value.page!!.startAnchor)
        assertEquals(1, vm.state.value.pageInChapter)

        // 往前：同样跳过第二章，落在第一章的**最后一页**。
        vm.prevPage()
        assertEquals("第一章", vm.state.value.chapterTitle)
        assertEquals(Anchor(0, 60), vm.state.value.page!!.startAnchor)
        assertEquals(3, vm.state.value.pageInChapter)
    }

    // ── 还原与往返 ──────────────────────────────────────────────────────────────

    @Test
    fun restoreLandsOnThePageContainingThePersistedAnchor() = runTest {
        val vm = vm()
        // 页内偏移，不是页首：还原必须解析到**包含**它的那一页。
        dao.seeded = entity(Anchor(1, 45))
        vm.layout()
        vm.restore()

        val state = vm.state.value
        assertEquals("第二章", state.chapterTitle)
        assertEquals(Anchor(1, 30), state.page!!.startAnchor)
        assertEquals(2, state.pageInChapter)
        assertTrue(state.page!!.startAnchor <= Anchor(1, 45))
        assertTrue(Anchor(1, 45) < state.page!!.endAnchor)

        // 归一化：record 拿到的必须是**页面的** startAnchor，不是那个页内偏移。
        // 不归一化则持久化的不是 `Page.startAnchor`（ProgressRepository 契约第 1 条）。
        repo.flush()
        assertEquals(
            Anchor(1, 30),
            dao.writes.single().let { Anchor(it.blockIndex, it.charOffset) },
        )
    }

    @Test
    fun restoreArrivingBeforeTheFirstLayoutStillLandsOnThePersistedPage() = runTest {
        // 次序与本文件其余用例**相反**：restore 先到、视口后到。生产里两个触发源
        // （LaunchedEffect { restore() } 与布局回调）互不排序，所以这一侧交错必须也测。
        // 它走的是 relayout 在 `paginator == null` 时早退的那条路——其余用例一条都走不到。
        val vm = vm()
        dao.seeded = entity(Anchor(1, 45))

        vm.restore()

        assertNull("还没有视口，不该有页面", vm.state.value.page)
        repo.flush()
        assertTrue("还没 publish 过，不该有任何写入", dao.writes.isEmpty())

        // 首次布局到达后才 publish，位置必须是还原来的那个。
        vm.layout()
        assertEquals(Anchor(1, 30), vm.state.value.page!!.startAnchor)
        assertEquals("第二章", vm.state.value.chapterTitle)
        repo.flush()
        assertEquals(
            Anchor(1, 30),
            dao.writes.single().let { Anchor(it.blockIndex, it.charOffset) },
        )
    }

    @Test
    fun aFailedLoadIsTreatedAsNoSavedProgressAndStillAllowsRecording() = runTest {
        // 读盘失败**不得**让 restore() 抛（它挂在 LaunchedEffect 上，抛出去就崩在阅读页），
        // 也不得让 restored 停在 false——那会让此后一次 record 都不发生，
        // 把一次瞬时读失败放大成"整程不落盘"。
        val vm = vm()
        dao.seeded = entity(Anchor(1, 30))
        dao.failNextRead = IllegalStateException("database temporarily unavailable")
        vm.layout()

        vm.restore()

        // 读不出存档 ⇒ 按新书处理，从全书开头开始。
        assertEquals(Anchor(0, 0), vm.state.value.page!!.startAnchor)
        // 关键：此后的 record 必须照常工作。
        vm.nextPage()
        repo.flush()
        assertEquals(
            Anchor(0, 30),
            dao.writes.single().let { Anchor(it.blockIndex, it.charOffset) },
        )
    }

    @Test
    fun changingTypographyRepaginatesAndKeepsThePosition() = runTest {
        val vm = vm()
        dao.seeded = entity(Anchor(1, 30))
        vm.layout()
        vm.restore()
        assertEquals(3, vm.state.value.pagesInChapter)
        assertEquals(Anchor(1, 30), vm.state.value.page!!.startAnchor)

        // 只改排版、视口不变。字号 10 → 20 ⇒ 每行 10 字 → 5 字、每页 3 行 → 1 行，
        // 第二章 90 字 ⇒ 18 行 ⇒ 18 页；(1,30) 落在第 7 页（1 基）的页首。
        // 段间距同步跟到 20：生产里它由 withBlankLineParagraphSpacing 保证等于一个行高。
        val bigger = typography.copy(fontSizePx = 20f, paragraphSpacingPx = 20f)
        vm.layout(ty = bigger)

        val state = vm.state.value
        assertEquals("改排版必须重新分页", 18, state.pagesInChapter)
        assertEquals("第二章", state.chapterTitle)
        assertEquals("位置不能因为改排版而丢", Anchor(1, 30), state.page!!.startAnchor)
        assertEquals(7, state.pageInChapter)
    }

    @Test
    fun aChapterTableThatOverrunsTheBlockListDoesNotCrash() = runTest {
        // 章表末端超过 blocks.lastIndex（章表与块流不同步）。第 0 块是零长度块，所以
        // paginate 返回单空页、判成因的那一步真的会被走到——hasRenderableText 若不先 clamp，
        // 就会 parsed.blocks[1] 越界。
        val book = parsed(
            blocks = listOf(ImageBlock("only-an-image")),
            chapters = listOf(Chapter("第一章", 0), Chapter("第二章", 50)),
        )
        val vm = vm(book)
        vm.layout()
        vm.restore()

        // 全书排不出任何一行，所以没有可显示的页；**本条守的是"不崩"**。
        assertNull(vm.state.value.page)
        repo.flush()
        // ⚠️ 这一句成立的机制**不是**守卫 (2a)：`relayout` 走成因 1 分支后两个方向的
        // `moveToChapter` 都返回 false，于是 `publish()` **一次都没被调用过**，
        // record 自然没发生。断言无害（它确实该是空的），但别把它读成 (2a) 的哨兵——
        // (2a) 的哨兵是 aDegenerateViewportDoesNotRecordAndDoesNotLoseThePosition。
        assertTrue(dao.writes.isEmpty())
    }

    @Test
    fun theRecordedAnchorRoundTripsToTheSamePage() = runTest {
        // 存的必须是页面的 startAnchor。存 endAnchor 会解析到相邻的另一页
        // （块内页边界上 endAnchor 恰等于下一页的 startAnchor）。
        val first = vm()
        first.layout()
        first.restore()
        first.nextPage()
        first.nextPage()
        first.nextPage() // ⇒ 第二章第一页
        first.nextPage() // ⇒ 第二章第二页，页首 (1,30)、页尾 (1,60)
        val expected = first.state.value.page!!
        assertEquals(Anchor(1, 30), expected.startAnchor)
        first.flush()

        val second = vm()
        second.layout()
        second.restore()
        assertEquals(expected.startAnchor, second.state.value.page!!.startAnchor)
        assertEquals("第二章", second.state.value.chapterTitle)
        assertEquals(2, second.state.value.pageInChapter)
    }

    private fun entity(anchor: Anchor) = ProgressEntity(
        bookId = BOOK_ID,
        blockIndex = anchor.blockIndex,
        charOffset = anchor.charOffset,
        percent = 0f,
        updatedAt = 0L,
    )

    private companion object {
        const val BOOK_ID = "fixture-book"
    }
}
