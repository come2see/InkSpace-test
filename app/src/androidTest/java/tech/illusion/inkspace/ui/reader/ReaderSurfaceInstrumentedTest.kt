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
     * 夹具：**长块与短块交替**，长块保证会折行。
     *
     * ### 第一版夹具是盲的（据实记录）
     *
     * 第一版是 `if (i % 3 == 0) "甲乙丙丁".repeat(9) else "戊己庚".repeat(4)`，即 36 字与 12 字。
     * 我当时按"约 1048px 宽、36 字占 2 行"估算，**那个算术是错的**：设备实测正文可用宽是
     * **2308px**，36px 字号下一行放得下 64 字，于是**每一块都恰好 1 行**，
     * `lines == segments == 11`。后果有两个，都是复审查出来的：
     *
     * - `(segments - 1)` 与 `(lines.size - 1)` **数值上恰好重合**，于是
     *   [renderedLineCountEqualsPaginatedLinesPlusBlankSeparators] **从来没有区分过**
     *   "块内的行"与"块间的分隔行"——两个错误的公式会给出同一个数。
     * - ±200px 改变不了任何一块的换行数，所以 [renderedHeightDoesNotExceedTheViewport]
     *   在那个夹具上看不见宽度偏差。我据此写下的"**(D) 不是宽度检测器**"结论**下得太狠**：
     *   那是夹具的性质，不是断言的性质。
     *
     * ### 这一版怎么保证不盲
     *
     * 长块 240 字 × 36px = 8640px 的推进宽度，**任何**现实可用宽（≤ 8640px）下都必然折行，
     * 因此 `lines.size` 必然大于 `segments`——两个公式项数值不同，(C) 才真的在区分它们。
     * 短块 30 字保证同一页里还混有单行块，段数不会退化到 1。
     *
     * 这两条性质不靠估算，[renderedLineCountEqualsPaginatedLinesPlusBlankSeparators] 里有
     * **两句 fixture 守卫**把它们钉住（`segments >= 2` 与 `lines.size > segments`），
     * 设备几何变了就会响，而不是静默退化成恒真断言。
     */
    private val blocks: List<Block> = List(14) { i ->
        Paragraph(if (i % 2 == 0) "甲乙丙丁戊己庚辛".repeat(30) else "壬癸子丑寅".repeat(6))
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
    private fun composeSurface(
        probe: Probe,
        densityPx: () -> Float,
        pageIndex: Int = 0,
        hintStore: ReaderHintStore = FakeHintStore(shown = true),
    ) {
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
                    // 默认注入"提示已经给过了"的假件。**不注入就等于让真机上的
                    // SharedPreferences 决定测试结果**：全新安装时遮罩可见，第一次点击只会
                    // 关遮罩、不翻页，于是 (E) 会红——而那是夹具问题，不是回归。
                    hintStore = hintStore,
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

    /**
     * 取"当场分页并交回显示"的那一页，带一句可读的失败消息。
     *
     * 直接写 `probe.shown!!` 时，页面从未产出的失败会表现为一个**裸 NPE**——变异 A1
     * （只有 `page != null` 才报视口）打红 (C) 就是这么红的，看堆栈才知道发生了什么。
     * 断言消息让"根本没分出页"与"页数对不上"一眼可分。
     */
    private fun shownPage(probe: Probe): Page {
        assertNotNull("分页必须已经产出并交回一页，否则下面的断言全是空转", probe.shown)
        return probe.shown!!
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

        val page = shownPage(probe)
        val segments = segmentCount(page)
        // fixture 守卫 1：段数为 1 时下面的 `segments - 1` 恒为 0，公式退化、这条断言白测。
        assertTrue(
            "fixture 选得不对：页面只有 $segments 个块段，测不到块间空行那一项",
            segments >= 2,
        )
        // fixture 守卫 2：**这一句是第一版缺的那道**。lines.size == segments 时
        // `lines.size + (segments - 1)` 与 `2 * segments - 1`、`2 * lines.size - 1` 等价，
        // 断言分不出"块内的行"和"块间的分隔行"——第一版夹具正是 11 == 11，白测了。
        assertTrue(
            "fixture 选得不对：行数 ${page.lines.size} 必须严格大于块段数 $segments，" +
                "否则公式的两项数值重合、区分不出块内行与分隔行",
            page.lines.size > segments,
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

    // ── (F) 热区放宽到各 40% ────────────────────────────────────────────────────

    /**
     * 30% / 70% 两个落点在**旧的**各 25% 下都落在死带里，各 40% 下才分别翻页。
     *
     * ⚠️ **它验的是分派逻辑，不是真机空间输入链路。** `performTouchInput` 走的是 Compose 的
     * 测试注入通道，与头显上"射线打到面板"完全是两码事——`docs/engineering/device-pipeline.md`
     * §5 实测 `pico-cli shell input tap` 对空间容器**一个事件都送不到**。
     * 所以本用例绿了只说明"落点 → 回调"这一段接对了；"手真的点得到"只能人工验。
     */
    @Test
    fun theWidenedHotZonesReachThirtyPercentInFromEitherEdge() {
        val probe = Probe()
        composeSurface(probe, { 2.625f })

        rule.onNodeWithTag(SURFACE_TAG).performTouchInput {
            click(Offset(width * 0.30f, height * 0.5f))
        }
        rule.waitForIdle()
        assertEquals("左侧 30% 在各 40% 的热区下应翻上一页（各 25% 下是死带）", 1, probe.prev)

        rule.onNodeWithTag(SURFACE_TAG).performTouchInput {
            click(Offset(width * 0.70f, height * 0.5f))
        }
        rule.waitForIdle()
        assertEquals("右侧 70% 在各 40% 的热区下应翻下一页（各 25% 下是死带）", 1, probe.next)
    }

    // ── (G) 首次提示遮罩：点掉它的那一下不翻页 ──────────────────────────────────

    /**
     * ★ 遮罩可见时，点左热区**只关遮罩**，`onPrev` 一次都不该被调；关掉之后同一个落点才翻页。
     *
     * 与上面同一条免责声明：**它验的是分派逻辑，不是真机空间输入链路。**
     * 遮罩的观感（透明度、文字位置、射线能不能穿透它打到父节点）**只能人工验**，
     * 清单见 `PageSurface` 的 `TapHintOverlay` KDoc。
     */
    @Test
    fun theTapThatDismissesTheFirstRunHintDoesNotTurnAPage() {
        val probe = Probe()
        val store = FakeHintStore(shown = false)
        composeSurface(probe, { 2.625f }, hintStore = store)

        rule.onNodeWithTag(SURFACE_TAG).performTouchInput {
            click(Offset(width * 0.10f, height * 0.5f))
        }
        rule.waitForIdle()
        assertEquals("点掉遮罩的那一下绝不许翻页", 0, probe.prev)
        assertEquals("点掉遮罩的那一下绝不许翻页", 0, probe.next)
        assertTrue("遮罩被点掉时必须把那一位落盘，否则下次进来又出现一次", store.marked)

        // 遮罩已经没了，同一个落点这次应该翻页。
        rule.onNodeWithTag(SURFACE_TAG).performTouchInput {
            click(Offset(width * 0.10f, height * 0.5f))
        }
        rule.waitForIdle()
        assertEquals("遮罩关掉之后同一个落点应正常翻上一页", 1, probe.prev)
    }

    /** 已经看过提示的读者，第一下就正常翻页——不该被遮罩白挡一次。 */
    @Test
    fun aReaderWhoAlreadySawTheHintTurnsAPageOnTheFirstTap() {
        val probe = Probe()
        composeSurface(probe, { 2.625f }, hintStore = FakeHintStore(shown = true))

        rule.onNodeWithTag(SURFACE_TAG).performTouchInput {
            click(Offset(width * 0.90f, height * 0.5f))
        }
        rule.waitForIdle()
        assertEquals("看过提示的人第一下就该翻页", 1, probe.next)
    }

    /** [ReaderHintStore] 的假件。真实的 `SharedPreferences` 版本不进测试。 */
    private class FakeHintStore(private var shown: Boolean) : ReaderHintStore {
        var marked = false
            private set

        override fun tapHintShown(): Boolean = shown

        override fun markTapHintShown() {
            marked = true
            shown = true
        }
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
