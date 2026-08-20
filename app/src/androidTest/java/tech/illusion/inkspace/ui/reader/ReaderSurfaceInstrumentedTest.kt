package tech.illusion.inkspace.ui.reader

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.Paragraph
import tech.illusion.inkspace.book.android.ComposeLineBreaker
import tech.illusion.inkspace.book.layout.Page
import tech.illusion.inkspace.book.layout.Paginator
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.book.layout.Viewport

/**
 * `PageSurface` 的 Compose 运行时契约。
 *
 * ### 为什么这一层必须上设备
 *
 * 三件事只有 Compose 运行时知道：`BasicText` **实收**的宽度约束是多少、它排了几行、多高。
 * 本任务的复审用一次设备实测证明我在报告里写的"白屏死锁"因果是**假的**——那正是"UI 这一半
 * 靠推理会出错"的现成例子。所以这四条断言全部对着真实 `TextLayoutResult` 做。
 *
 * `ReaderViewModelTest`（纯 JVM）覆盖状态机，本文件只覆盖它管不到的那一半：
 * 测量→分页→渲染这条链路上的**像素与约束**。
 *
 * ### 依赖上的一个发现
 *
 * `:app` 的 `configurations.all` 里 exclude 掉了 `androidx.compose.ui:ui` / `ui-text` /
 * `foundation` 等模块，我原以为这会让 `ui-test-junit4` 无法工作。**实际不会**：那些同名包由
 * PICO 分叉版（`com.pico.spatial.ui:ui-android` 等）提供，`createComposeRule()` 正常可用。
 */
@RunWith(AndroidJUnit4::class)
class ReaderSurfaceInstrumentedTest {

    @get:Rule
    val rule = createComposeRule()

    /**
     * 夹具刻意用**长短交替的多个块**，好让页面里出现 2 个以上"块段"。
     *
     * 这一点是承重的：`renderPage` 把每个块边界画成一个空行，所以渲染行数是
     * `page.lines.size + (块段数 - 1)`。若页面只装得下一个块段，那个 `- 1` 项恒为 0，
     * 公式退化成 `lines.size`，**这条断言就白测了**。因此
     * [renderedLineCountEqualsPaginatedLinesPlusBlankSeparators] 里有一句 fixture 守卫，
     * 段数不足 2 直接失败，而不是静默通过。
     */
    private val blocks: List<Block> = List(14) { i ->
        Paragraph(if (i % 3 == 0) "甲乙丙丁".repeat(9) else "戊己庚".repeat(4))
    }

    /** `paragraphSpacingPx` 传 0 是占位，会被 `withBlankLineParagraphSpacing` 覆盖。 */
    private val base = Typography(
        fontSizePx = 36f,
        lineSpacingMultiplier = 1.6f,
        paragraphSpacingPx = 0f,
        fontFamilyId = "instrumented",
    )

    private class Probe {
        var reports = 0
        var pageWasNullOnFirstReport: Boolean? = null
        var areaWidthPx = -1
        var areaHeightPx = -1
        var pageCount = 0
        var shown: Page? = null
        var layout: TextLayoutResult? = null
        var prev = 0
        var next = 0
    }

    /**
     * 把 `PageSurface` 组合起来，并在正文可用区被报出来时**当场**用真实断行器分页、
     * 把第 [pageIndex] 页交回去显示——这与生产里 `ReaderScreen` + `ReaderViewModel` 的
     * 数据流同构，只是把 ViewModel 换成了探针。
     *
     * `densityPx` 是 state，所以同一次组合里可以切 density：切换后 `breaker` 重建
     * （`remember(measurer, density)`）、内边距的 px 值改变，于是可用区被重新报出。
     */
    private fun composeSurface(probe: Probe, densityPx: () -> Float, pageIndex: Int = 0) {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(densityPx())) {
                val measurer = rememberTextMeasurer()
                val density = LocalDensity.current
                val breaker = remember(measurer, density) { ComposeLineBreaker(measurer, density) }
                val aligned = remember(breaker) { breaker.withBlankLineParagraphSpacing(base) }
                var shown by remember { mutableStateOf<Page?>(null) }
                // 断行器换了（density 变了）就必须丢掉旧分页，否则会拿旧页面去新宽度上渲染。
                LaunchedEffect(breaker) { shown = null }

                PageSurface(
                    page = shown,
                    blocks = blocks,
                    breaker = breaker,
                    typography = aligned,
                    onTextAreaChanged = { widthPx, heightPx ->
                        if (probe.reports == 0) probe.pageWasNullOnFirstReport = shown == null
                        probe.reports++
                        probe.areaWidthPx = widthPx
                        probe.areaHeightPx = heightPx
                        val pages = Paginator(breaker).paginate(
                            blocks,
                            blocks.indices,
                            Viewport(widthPx.toFloat(), heightPx.toFloat()),
                            aligned,
                        )
                        probe.pageCount = pages.size
                        val page = pages[pageIndex.coerceAtMost(pages.lastIndex)]
                        probe.shown = page
                        shown = page
                    },
                    onPrev = { probe.prev++ },
                    onNext = { probe.next++ },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(SURFACE_TAG),
                    onTextLayout = { probe.layout = it },
                )
            }
        }
        rule.waitForIdle()
    }

    /**
     * 等到正文真的被排过一次版为止。
     *
     * **不能只靠一次 `waitForIdle()`**：`BasicText` 是在"可用区报出来 → 分页 → 设置页面"
     * 之后的一次重组里才出现的，它的布局发生在更后面的一个 pass 上。
     *
     * 超时说明正文这一子树始终没有被布局过。已知的一种成因**不是代码问题**：设备
     * （不是模拟器）处于 `mWakefulness=Asleep` 时，窗口在首次 measure 之后就不再做布局，
     * 于是后来才加进来的子树永远排不上——见 task-10-report.md 的记录。
     */
    private fun awaitTextLayout(probe: Probe): TextLayoutResult {
        rule.waitUntil(timeoutMillis = LAYOUT_TIMEOUT_MS) { probe.layout != null }
        return probe.layout!!
    }

    // ── (A) 不死锁：page 还是 null 时视口就已经报出来了 ──────────────────────────

    @Test
    fun theTextAreaIsReportedBeforeAnyPageExists() {
        val probe = Probe()
        composeSurface(probe, { 2.625f })

        assertTrue("至少要报出一次可用区，否则永远分不出页", probe.reports >= 1)
        assertEquals(
            "第一次报出可用区时页面必须还是 null——这就是'纸面无条件组合'的含义",
            true,
            probe.pageWasNullOnFirstReport,
        )
        assertTrue("可用区宽必须为正：${probe.areaWidthPx}", probe.areaWidthPx > 0)
        assertTrue("可用区高必须为正：${probe.areaHeightPx}", probe.areaHeightPx > 0)
        assertTrue("分页必须真的产出了页面", probe.pageCount >= 1)
        assertNotNull("页面产出后必须真的渲染了正文", awaitTextLayout(probe))
    }

    // ── (B) 分页宽 == BasicText 实收约束宽（多 density） ─────────────────────────

    @Test
    fun paginationWidthEqualsTheWidthBasicTextReceives() {
        val probe = Probe()
        var density by mutableFloatStateOf(2.625f)
        composeSurface(probe, { density })

        // 初始那一档用首次组合的结果。
        assertWidthConverges(probe, 2.625f)

        // 2.625：48dp → 126px 整；2.7：48dp → 129.6px，`roundToPx` 取 130——分数那一档才
        // 真正压到取整逻辑上。3.0 再加一档整数对照，最后回到 2.625 验证可逆。
        //
        // 每一档都必须与**上一档不同**：清掉 `probe.layout` 之后若 density 没变，就不会有新的
        // 布局 pass，`awaitTextLayout` 只会超时。这不是假设——第一版把 2.625 也放进循环，
        // 实测就是 `ComposeTimeoutException: Condition still not satisfied after 5000 ms`。
        for (d in listOf(2.7f, 3.0f, 2.625f)) {
            // 清掉上一轮的结果，否则 awaitTextLayout 会立刻返回**旧** density 的那一份，
            // 这条断言就变成反复比对同一组数——最容易写出来的假绿之一。
            rule.runOnIdle {
                probe.layout = null
                density = d
            }
            rule.waitForIdle()
            assertWidthConverges(probe, d)
        }
    }

    private fun assertWidthConverges(probe: Probe, density: Float) {
        val layout = awaitTextLayout(probe)
        assertEquals(
            "density=$density：BasicText 实收的约束宽必须等于交给 Paginator 的宽",
            probe.areaWidthPx,
            layout.layoutInput.constraints.maxWidth,
        )
    }

    // ── (C) 渲染行数 == 分页行数 + 块段间的空行数 ────────────────────────────────

    @Test
    fun renderedLineCountEqualsPaginatedLinesPlusBlankSeparators() {
        val probe = Probe()
        composeSurface(probe, { 2.625f })

        val page = probe.shown!!
        val segments = segmentCount(page)
        // fixture 守卫：段数为 1 时下面的 `segments - 1` 恒为 0，公式退化、这条断言白测。
        assertTrue(
            "fixture 选得不对：页面只有 $segments 个块段，测不到块间空行那一项",
            segments >= 2,
        )

        val layout = awaitTextLayout(probe)
        assertEquals(
            "渲染行数 = 分页行数(${page.lines.size}) + 块段间空行数(${segments - 1})",
            page.lines.size + (segments - 1),
            layout.lineCount,
        )
    }

    // ── (D) 渲染高不超过视口高 ──────────────────────────────────────────────────

    @Test
    fun renderedHeightDoesNotExceedTheViewport() {
        val probe = Probe()
        // 用第 0 页：它是被填满的那一页（末页可能很短，测不出溢出）。
        composeSurface(probe, { 2.625f }, pageIndex = 0)

        val layout = awaitTextLayout(probe)
        assertTrue("fixture 应被拆成多页，否则第 0 页不一定是满页", probe.pageCount > 1)
        assertTrue(
            "渲染高 ${layout.size.height} 不得超过视口高 ${probe.areaHeightPx}",
            layout.size.height <= probe.areaHeightPx,
        )
    }

    // ── (E) 翻页热区 ────────────────────────────────────────────────────────────

    @Test
    fun tapZonesFireOnceOnEachSideAndNeverInTheMiddle() {
        val probe = Probe()
        composeSurface(probe, { 2.625f })

        rule.onNodeWithTag(SURFACE_TAG).performTouchInput {
            click(Offset(width * 0.1f, height * 0.5f))
        }
        rule.waitForIdle()
        assertEquals("左侧 10% 应触发一次上一页", 1, probe.prev)
        assertEquals("左侧 10% 不该触发下一页", 0, probe.next)

        rule.onNodeWithTag(SURFACE_TAG).performTouchInput {
            click(Offset(width * 0.9f, height * 0.5f))
        }
        rule.waitForIdle()
        assertEquals("右侧 90% 应触发一次下一页", 1, probe.next)
        assertEquals("右侧 90% 不该再触发上一页", 1, probe.prev)

        rule.onNodeWithTag(SURFACE_TAG).performTouchInput {
            click(Offset(width * 0.5f, height * 0.5f))
        }
        rule.waitForIdle()
        assertEquals("中点不该触发上一页", 1, probe.prev)
        assertEquals("中点不该触发下一页", 1, probe.next)
    }

    /**
     * 页面里"块段"的个数：同一个块的**连续**行合并成一段。
     *
     * 这里刻意复刻 `renderPage` 的分组方式（不用 `groupBy`）——`renderPage` 也是这么分的，
     * 而 `groupBy` 会把同一块的非连续行并成一段，段数就不对了。
     */
    private fun segmentCount(page: Page): Int {
        var count = 0
        var i = 0
        while (i < page.lines.size) {
            val blockIndex = page.lines[i].blockIndex
            var j = i
            while (j + 1 < page.lines.size && page.lines[j + 1].blockIndex == blockIndex) j++
            count++
            i = j + 1
        }
        return count
    }

    private companion object {
        const val SURFACE_TAG = "ink-page-surface"
        const val LAYOUT_TIMEOUT_MS = 5_000L
    }
}
