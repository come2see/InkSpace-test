package tech.illusion.inkspace.book.android

import android.util.Log
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.ImageBlock
import tech.illusion.inkspace.book.Paragraph
import tech.illusion.inkspace.book.layout.Paginator
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.book.layout.Viewport
import kotlin.math.abs

/**
 * [ComposeLineBreaker] 的契约验证。**必须是 instrumented test**：Task 7 交接清单里的第 1、2、3、
 * 4、7 条全部只能对着真实的 `TextMeasurer` 才能验证，纯 JVM 侧的 `FakeLineBreaker` 只能证明
 * "替身自己遵守契约"。这些偏差（尤其是 `getLineEnd` 重载选错导致的锚点漂移一个字符）不会报错、
 * 不会产生缝隙，靠肉眼验收几乎不可能发现。
 *
 * 全部 [Typography] 都用 px 直接给值，不依赖设备 density：px→sp→px 的往返在同一个 [Density] 下
 * 是恒等的，所以断言在任何 dpi 上都成立。`fontScale` 固定 1f，避免系统字体缩放污染结果。
 */
@RunWith(AndroidJUnit4::class)
class ComposeLineBreakerContractTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val density = Density(context.resources.displayMetrics.density, fontScale = 1f)
    private val measurer = TextMeasurer(
        createFontFamilyResolver(context),
        density,
        LayoutDirection.Ltr,
    )
    private val breaker = ComposeLineBreaker(measurer, density)

    private fun typography(
        fontSizePx: Float = 48f,
        lineSpacingMultiplier: Float = 1.8f,
        paragraphSpacingPx: Float = 0f,
    ) = Typography(
        fontSizePx = fontSizePx,
        lineSpacingMultiplier = lineSpacingMultiplier,
        paragraphSpacingPx = paragraphSpacingPx,
        fontFamilyId = "system",
    )

    // ---------------------------------------------------------------- 契约 1：末项与空串

    @Test
    fun emptyTextYieldsSingleZero() {
        assertEquals(listOf(0), breaker.breakLines("", typography(), 400f))
    }

    @Test
    fun lastEndEqualsTextLengthAndAllEndsAreInBounds() {
        // 交接 7：契约要求 ends 全部落在 0..text.length 且末项等于 text.length，Paginator 依赖
        // 但不校验，越界只会在渲染层 substring 时才崩。这里逐条钉住。
        for (text in CONTRACT_FIXTURES) {
            for (width in listOf(80f, 200f, 640f, 4000f)) {
                val ends = breaker.breakLines(text, typography(), width)
                assertEquals(
                    "末项必须等于 text.length；text=${text.debug()} width=$width ends=$ends",
                    text.length,
                    ends.last(),
                )
                assertTrue(
                    "ends 必须落在 0..${text.length}；text=${text.debug()} width=$width ends=$ends",
                    ends.all { it in 0..text.length },
                )
                assertTrue(
                    "ends 必须非递减；text=${text.debug()} width=$width ends=$ends",
                    ends.zipWithNext().all { (a, b) -> a <= b },
                )
            }
        }
    }

    // ---------------------------------------------------------------- 契约 2/3：三条 `\n` 口径

    @Test
    fun newlineAfterAFullLineStaysOnThatLine() {
        // 口径 (a)：`\n` 计入它所结束的那一行、不占宽度 ⇒ "恰好填满一行的内容 + \n" 的内容与换行符
        // 仍在**同一行**。承重断言是 `ends.first() == 11`：
        // - 若 `\n` 被挤到下一行（口径 a 不成立），首项会是 10；
        // - 若误用 getLineEnd(i, visibleEnd = true)（排除行尾分隔符），首项同样是 10。
        //   两种错误都表现为持久化锚点整体漂移一个字符，不报错、不产生缝隙。
        // 末尾那个重复的 11 是口径 (c)：文本以 `\n` 结尾 ⇒ 多一个零长度行。两条口径在这条 fixture 上
        // 同时生效，FakeLineBreaker 对同一输入也给出 [11, 11]。
        val ty = typography()
        val full = "字".repeat(10)
        val exactWidth = measurer.measure(
            text = full,
            style = breaker.textStyle(ty),
            constraints = Constraints(),
            density = density,
        ).size.width.toFloat()

        val withoutBreak = breaker.breakLines(full, ty, exactWidth)
        assertEquals("10 个汉字应恰好占满一行；width=$exactWidth ends=$withoutBreak", listOf(10), withoutBreak)

        val withBreak = breaker.breakLines("$full\n", ty, exactWidth)
        assertEquals("满行 + \\n：\\n 必须留在满行的末尾（首项 11 而不是 10）", listOf(11, 11), withBreak)
    }

    @Test
    fun consecutiveNewlinesEachProduceTheirOwnLine() {
        // 口径 (b)：连续 `\n` 各自成行（空行也占一个行高）。
        val ends = breaker.breakLines("甲\n\n乙", typography(), 1200f)
        assertEquals(listOf(2, 3, 4), ends)
    }

    @Test
    fun trailingNewlineAppendsAZeroLengthLine() {
        // 口径 (c)：文本以 `\n` 结尾 ⇒ 末尾多一个零长度行，返回值非严格递增。
        // Paginator 依赖这一条（`if (end <= lineStart) continue`），renderPage 依赖它的镜像
        // （去掉片段末尾的一个 `\n`）。
        val ends = breaker.breakLines("甲乙\n", typography(), 1200f)
        assertEquals(listOf(3, 3), ends)
    }

    // ---------------------------------------------------------------- 交接 1：行高常量性

    @Test
    fun lineHeightIsConstantAcrossFontFallback() {
        // 头号交接项。Paginator 只调用 lineHeightPx 一次并把它当作每行的固定高度；Compose 若不显式
        // 约束行高，实际行框会随字体回退（中英混排、数字、半角标点）逐行变化，"算的是常量、渲染的
        // 是变量"，表现为页底溢出或留白且随内容漂移。
        val ty = typography()
        val layout = measurer.measure(
            text = MIXED_SCRIPT_TEXT,
            style = breaker.textStyle(ty),
            constraints = Constraints(maxWidth = 460),
            density = density,
        )
        assertTrue("混排 fixture 必须断出足够多的行才有意义；lineCount=${layout.lineCount}", layout.lineCount >= 8)

        val deltas = (0 until layout.lineCount - 1).map { layout.getLineTop(it + 1) - layout.getLineTop(it) }
        Log.i(
            TAG,
            "lineCount=${layout.lineCount} lineHeightPx=${breaker.lineHeightPx(ty)} " +
                "arithmetic=${ty.fontSizePx * ty.lineSpacingMultiplier} deltas=$deltas",
        )
        val first = deltas.first()
        assertTrue(
            "getLineTop 的逐行间距必须恒等（字体回退不得改变行高）；deltas=$deltas",
            deltas.all { abs(it - first) < 0.01f },
        )
        // lineHeightPx 必须精确等于实测间距。**不是 tolerance 断言**：算术值 86.4 与实测 87.0 相差
        // 0.6px，一页十几行就够把末行裁掉一截，所以这里要求严格相等——把 lineHeightPx 改回返回
        // 算术值，这条立刻变红。
        assertEquals(
            "lineHeightPx 必须等于平台实际排出的逐行间距",
            first,
            breaker.lineHeightPx(ty),
            0.001f,
        )
    }

    @Test
    fun lineHeightProbeAgreesWithWrappedText() {
        // lineHeightPx 用一个 `\n` 两行探针实测行高，而页面上的行是靠宽度折出来的。这条钉住"硬断行
        // 的行距 == 折行的行距"，否则探针量的是另一回事。
        val ty = typography(fontSizePx = 33f, lineSpacingMultiplier = 1.5f)
        val wrapped = measurer.measure(
            text = MIXED_SCRIPT_TEXT,
            style = breaker.textStyle(ty),
            constraints = Constraints(maxWidth = 300),
            density = density,
        )
        assertTrue(wrapped.lineCount >= 8)
        val wrappedDelta = wrapped.getLineTop(1) - wrapped.getLineTop(0)
        Log.i(TAG, "probe=${breaker.lineHeightPx(ty)} wrappedDelta=$wrappedDelta arithmetic=${33f * 1.5f}")
        assertEquals("探针行高与折行行高必须一致", wrappedDelta, breaker.lineHeightPx(ty), 0.001f)
    }

    // ---------------------------------------------------------------- 交接 4：铺满不变式

    @Test
    fun paginationInvariantsHoldWithTheRealBreaker() {
        // Task 7 的 G2 在真断行器上重跑：换真断行器时最容易被静默破坏的四条不变式。
        val paginator = Paginator(breaker)
        var checkedConfigs = 0
        var sawMultiBlockPage = false
        var sawSplitBlock = false
        for (width in listOf(180f, 320f, 560f)) {
            for (height in listOf(60f, 200f, 520f)) {
                for (spacing in listOf(0f, 24f)) {
                    val ty = typography(paragraphSpacingPx = spacing)
                    val viewport = Viewport(width, height)
                    val pages = paginator.paginate(FIXTURE_BLOCKS, FIXTURE_BLOCKS.indices, viewport, ty)
                    val where = "viewport=${width}x$height spacing=$spacing"
                    checkedConfigs++

                    // 不变式 1：无空页。
                    assertTrue("$where：不得产出空页", pages.all { it.lines.isNotEmpty() })
                    // 不变式 2：startAnchor 严格递增。
                    assertTrue(
                        "$where：startAnchor 必须严格递增",
                        pages.map { it.startAnchor }.zipWithNext().all { (a, b) -> a < b },
                    )
                    // 不变式 4：无零长度行。
                    assertTrue(
                        "$where：不得出现零长度 LineBox",
                        pages.all { page -> page.lines.all { it.endChar > it.startChar } },
                    )
                    // 不变式 3：每个非空块被精确铺满 0..text.length，无缝无叠。
                    val byBlock = pages.flatMap { it.lines }.groupBy { it.blockIndex }
                    FIXTURE_BLOCKS.forEachIndexed { index, block ->
                        val boxes = byBlock[index].orEmpty()
                        if (block.text.isEmpty()) {
                            assertTrue("$where：零长度块 $index 不应产出行", boxes.isEmpty())
                            return@forEachIndexed
                        }
                        assertEquals("$where：块 $index 未从 0 开始", 0, boxes.first().startChar)
                        assertEquals("$where：块 $index 未铺到末尾", block.text.length, boxes.last().endChar)
                        boxes.zipWithNext().forEach { (a, b) ->
                            assertEquals("$where：块 $index 在 ${a.endChar} 处有缝隙或重叠", a.endChar, b.startChar)
                        }
                        if (boxes.size > 1) sawSplitBlock = true
                    }
                    if (pages.any { page -> page.lines.map { it.blockIndex }.distinct().size > 1 }) {
                        sawMultiBlockPage = true
                    }
                }
            }
        }
        // 性质测试最容易悄悄失效的地方：fixture 与参数组合根本走不到那条路径。这里把"确实走到了"
        // 写成断言，而不是靠读代码相信。
        assertEquals(18, checkedConfigs)
        assertTrue("fixture 没有产生跨块的页面，不变式 2/3 的跨块部分等于没测", sawMultiBlockPage)
        assertTrue("fixture 没有任何块被拆到多页，不变式 3 的接缝部分等于没测", sawSplitBlock)
    }

    // ---------------------------------------------------------------- renderPage 与分页一致

    @Test
    fun renderedPageHasExactlyThePaginatedLineCount() {
        // 这条是把 Task 7 的分页结果与 Task 8 的渲染串起来的唯一端到端断言：整页合成的
        // AnnotatedString 用同一份 textStyle、同一个宽度测量出来的行数，必须等于该页的 LineBox 数。
        // 多一行就溢出页底，少一行就丢内容。
        val ty = typography()
        val paginator = Paginator(breaker)
        var pagesChecked = 0
        var multiBlockPagesChecked = 0
        for (width in listOf(180f, 320f, 560f)) {
            // 173f 是承重 fixture：实测行高 87.0，两行 174 > 173，所以这个高度只能装一行。若
            // lineHeightPx 退回算术值 86.4，分页会认为两行（172.8 <= 173）装得下，下面的
            // "渲染高度不得超过视口"就变红。没有这个高度，那条断言在 200f/520f 上永远走不到边界。
            for (height in listOf(173f, 200f, 520f)) {
                val pages = paginator.paginate(FIXTURE_BLOCKS, FIXTURE_BLOCKS.indices, Viewport(width, height), ty)
                pages.forEachIndexed { pageIndex, page ->
                    val rendered = renderPage(page, FIXTURE_BLOCKS, ty)
                    val layout = measurer.measure(
                        text = rendered,
                        style = breaker.textStyle(ty),
                        constraints = Constraints(maxWidth = width.toInt()),
                        density = density,
                    )
                    assertEquals(
                        "viewport=${width}x$height page=$pageIndex 渲染行数与分页行数不一致；" +
                            "rendered=${rendered.text.debug()}",
                        page.lines.size,
                        layout.lineCount,
                    )
                    // 渲染高度不得超过视口高度——这才是"页底不溢出"本身。唯一的例外是视口比一个行高
                    // 还矮时 Paginator 强行塞入一行（防死循环），那种页面注定溢出。
                    if (page.lines.size > 1) {
                        assertTrue(
                            "viewport=${width}x$height page=$pageIndex 渲染高度 ${layout.size.height} " +
                                "超过视口高度（行数 ${page.lines.size}，lineHeightPx=${breaker.lineHeightPx(ty)}）",
                            layout.size.height <= height,
                        )
                    }
                    pagesChecked++
                    if (page.lines.map { it.blockIndex }.distinct().size > 1) multiBlockPagesChecked++
                }
            }
        }
        assertTrue("没有检查到任何页面", pagesChecked > 10)
        assertTrue("没有检查到跨块的页面，块间 \\n 连接等于没测", multiBlockPagesChecked > 0)
    }

    @Test
    fun renderedLinesMatchTheLineBoxSlices() {
        // 逐行对照文本内容，而不是只对行数：行数相同但整体错位一个字符（getLineEnd 重载选错的症状）
        // 在这里会暴露。单块的页面才能逐行直接比对——跨块页面的块间多一个 `\n` 连接符。
        val ty = typography()
        val block = FIXTURE_BLOCKS[4]
        val pages = Paginator(breaker).paginate(listOf(block), 0..0, Viewport(320f, 300f), ty)
        assertTrue("fixture 应被拆成多页", pages.size > 1)
        pages.forEach { page ->
            val rendered = renderPage(page, listOf(block), ty)
            val layout = measurer.measure(
                text = rendered,
                style = breaker.textStyle(ty),
                constraints = Constraints(maxWidth = 320),
                density = density,
            )
            assertEquals(page.lines.size, layout.lineCount)
            val base = page.lines.first().startChar
            page.lines.forEachIndexed { i, box ->
                val renderedLine = rendered.text.substring(
                    layout.getLineStart(i),
                    layout.getLineEnd(i),
                )
                assertEquals(
                    "第 $i 行文本与 LineBox 切片不一致",
                    block.text.substring(box.startChar, box.endChar),
                    renderedLine,
                )
                assertEquals("第 $i 行起点错位", box.startChar - base, layout.getLineStart(i))
            }
        }
    }

    // ---------------------------------------------------------------- 段间距：算的 = 画的

    /**
     * `Paginator` 为每一页预留的高度是 `行数 × lineHeightPx + (页内块段数 - 1) × paragraphSpacingPx`。
     * `paragraphSpacingPx = 0` 时，渲染高度必须与预留**逐像素相等**——不是"不超过"，而是相等：
     * 少一像素说明有内容没画出来，多一像素就是页底溢出。
     */
    @Test
    fun renderedHeightEqualsPaginatorReservedHeight() {
        val ty = typography(paragraphSpacingPx = 0f)
        val lineHeight = breaker.lineHeightPx(ty)
        var multiBlockPages = 0
        var checked = 0
        for (width in listOf(180f, 320f, 560f)) {
            for (height in listOf(200f, 520f)) {
                val pages = Paginator(breaker)
                    .paginate(FIXTURE_BLOCKS, FIXTURE_BLOCKS.indices, Viewport(width, height), ty)
                pages.forEachIndexed { pageIndex, page ->
                    val reserved = page.lines.size * lineHeight
                    val rendered = measurer.measure(
                        text = renderPage(page, FIXTURE_BLOCKS, ty),
                        style = breaker.textStyle(ty),
                        constraints = Constraints(maxWidth = width.toInt()),
                        density = density,
                    ).size.height
                    assertEquals(
                        "viewport=${width}x$height page=$pageIndex：spacing=0 时渲染高必须等于预留高" +
                            "（行数 ${page.lines.size}，lineHeightPx=$lineHeight）",
                        reserved,
                        rendered.toFloat(),
                        0.001f,
                    )
                    checked++
                    if (blockRunsOf(page) > 1) multiBlockPages++
                }
            }
        }
        assertTrue("没有检查到任何页面", checked > 10)
        assertTrue("没有检查到跨块页面，块段计数那一项等于没测", multiBlockPages > 0)
    }

    /**
     * **KNOWN LIMITATION（已知缺口，非遗漏）**：`paragraphSpacingPx > 0` 时 `Paginator` 会为块间距
     * 预留高度，而 `renderPage` 画不出来（单个 `AnnotatedString` 表达不出段前距；实测 `ParagraphStyle`
     * 里根本没有段间距字段）。于是"预留 > 实绘"，页底出现预留但未绘制的空白。
     *
     * 方向是安全的（永不溢出），但可用面积被吃掉。本用例把这个缺口**钉成可见的事实**：一旦将来有人
     * 让 `renderPage` 真的画出了段间距，这条会变红，提醒他同时删掉这条用例与 `paragraphSpacingPx`
     * 必须为 0 的调用方契约。
     */
    @Test
    fun paragraphSpacingIsReservedButNotRenderedKnownLimitation() {
        val lineHeight = breaker.lineHeightPx(typography())
        val ty = typography(paragraphSpacingPx = lineHeight)
        val blocks: List<Block> = listOf(Paragraph("甲".repeat(12)), Paragraph("乙".repeat(12)))
        val pages = Paginator(breaker).paginate(blocks, 0..1, Viewport(480f, 1000f), ty)
        var sawGap = false
        pages.forEach { page ->
            val runs = blockRunsOf(page)
            val reserved = page.lines.size * lineHeight + (runs - 1) * lineHeight
            val rendered = measurer.measure(
                text = renderPage(page, blocks, ty),
                style = breaker.textStyle(ty),
                constraints = Constraints(maxWidth = 480),
                density = density,
            ).size.height
            Log.i(TAG, "[KNOWN LIMITATION] runs=$runs 预留=$reserved 实绘=$rendered")
            if (runs > 1) {
                assertTrue(
                    "跨块页面上 spacing 必须表现为'预留 > 实绘'；预留=$reserved 实绘=$rendered",
                    rendered < reserved,
                )
                assertEquals(
                    "缺口应恰好等于未绘制的那 (runs-1) 份段间距",
                    (runs - 1) * lineHeight,
                    reserved - rendered,
                    0.001f,
                )
                sawGap = true
            }
        }
        assertTrue("fixture 没有产生跨块页面，这条 KNOWN LIMITATION 等于没测", sawGap)
    }

    // ---------------------------------------------------------------- 非整数视口宽

    /**
     * 生产里 `onSizeChanged` 减掉 dp padding 后几乎必然是非整数，而 `safeMaxWidth` 对宽度做的是
     * `toInt()` **截断**。这条钉住当前行为：`w` 与 `floor(w)` 给出完全相同的断行，因此调用方必须把
     * **同一个整数**同时交给 `Paginator` 与 `BasicText`——否则分页在 `floor(w)` 上断行、渲染在 `w` 上
     * 断行，逐行文本与 `LineBox` 切片错位，锚点与选区随之错。
     */
    @Test
    fun nonIntegerViewportWidthTruncatesConsistently() {
        val ty = typography()
        val text = "戊".repeat(30)
        // 480 与 479 分别能容纳不同的字数，因此 [479.0, 480.0) 区间内的任何值都必须与 479 一致。
        val at480 = breaker.breakLines(text, ty, 480f)
        val at479 = breaker.breakLines(text, ty, 479f)
        assertTrue("fixture 选得不对：479 与 480 必须给出不同断行，否则这条测不出截断", at480 != at479)
        for (w in listOf(479.0f, 479.1f, 479.5f, 479.9f)) {
            assertEquals("width=$w 必须与 floor(w)=479 一致（截断，不是四舍五入）", at479, breaker.breakLines(text, ty, w))
        }
        for (w in listOf(480.0f, 480.4f, 480.9f)) {
            assertEquals("width=$w 必须与 floor(w)=480 一致", at480, breaker.breakLines(text, ty, w))
        }
        // 端到端：分页与渲染都拿 floor 之后的整数，逐行文本必须对齐。
        val widthPx = 479.7f
        val intWidth = widthPx.toInt()
        val blocks: List<Block> = listOf(FIXTURE_BLOCKS[4])
        val pages = Paginator(breaker).paginate(blocks, 0..0, Viewport(widthPx, 400f), ty)
        assertTrue("fixture 应被拆成多页", pages.size > 1)
        pages.forEach { page ->
            val rendered = renderPage(page, blocks, ty)
            val layout = measurer.measure(
                text = rendered,
                style = breaker.textStyle(ty),
                constraints = Constraints(maxWidth = intWidth),
                density = density,
            )
            assertEquals("取整后分页与渲染的行数必须一致", page.lines.size, layout.lineCount)
        }
    }

    // ---------------------------------------------------------------- 交接 6：fontSizePx 无兜底

    @Test
    fun degenerateTypographyDoesNotCrash() {
        // Paginator 兜了行高/宽/高/段间距，但没兜 fontSizePx——按契约那是 LineBreaker 实现方的责任。
        // Compose 的 ParagraphStyle 对负数/NaN 行高会抛 IllegalStateException，因此这里必须兜住，
        // 否则设置页或首帧给出一个 NaN 就直接崩在阅读页上。
        val text = "混排 mixed 2026 文本"
        for (ty in DEGENERATE_TYPOGRAPHIES) {
            val ends = breaker.breakLines(text, ty, 320f)
            assertEquals("ty=$ty", text.length, ends.last())
            assertTrue("ty=$ty ends=$ends", ends.all { it in 0..text.length })
            assertTrue("ty=$ty lineHeightPx 必须是有限非负值", breaker.lineHeightPx(ty).let { it.isFinite() && it >= 0f })
        }
        // 病态视口宽度不得让 Constraints 抛异常。
        for (width in listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -10f, 1e12f)) {
            val ends = breaker.breakLines(text, typography(), width)
            assertEquals("width=$width", text.length, ends.last())
        }
    }

    /** 页内"连续同块的行"合并后的段数，与 `renderPage` 的分段规则一致。 */
    private fun blockRunsOf(page: tech.illusion.inkspace.book.layout.Page): Int =
        page.lines.map { it.blockIndex }.let { b -> b.zipWithNext().count { (x, y) -> x != y } + 1 }

    private fun String.debug(): String = replace("\n", "\\n")

    private companion object {
        const val TAG = "InkSpaceLineBreaker"

        /** 中英混排 + 数字 + 半角标点：行高不恒定的诱因正是这种字体回退。 */
        val MIXED_SCRIPT_TEXT = (
            "在 PICO OS 6 上写阅读器，正文里混着 English words、数字 2026 与半角标点 (a, b; c) " +
                "以及 ASCII 引号 \"quote\"——这正是字体回退最容易改变行框的地方。" +
                "再接一段纯中文作对比：山重水复疑无路，柳暗花明又一村。"
            ).repeat(3)

        val CONTRACT_FIXTURES = listOf(
            "单",
            "短句一行。",
            "块内单换行\n后面还有内容",
            "空行前。\n\n空行后。",
            "以换行结尾。\n",
            "\n",
            "\n\n\n",
            MIXED_SCRIPT_TEXT,
        )

        /**
         * 与 Task 7 的 G2 fixture 同构，但换成真实的混排文本：短块、含段内换行的块、图片块、
         * 含空行的块、长块、以 `\n` 结尾的块、单字块。以 `\n` 结尾的块是承重 fixture——只有它能让
         * 断行器产出重复的末尾 end（零长度末行），"无零长度行"那条子断言才活得起来。
         */
        val FIXTURE_BLOCKS: List<Block> = listOf(
            Paragraph("短句一行。"),
            Paragraph("中英混排 mixed content 2026，" + "山重水复疑无路。".repeat(3) + "\n" + "块内单换行后的第二段 tail."),
            ImageBlock("plate.png"),
            Paragraph("空行前。\n\n空行后，还有 English 与 42。"),
            Paragraph("很长的一段：" + "柳暗花明又一村，山重水复疑无路。".repeat(8)),
            Paragraph("以换行结尾的块。\n"),
            Paragraph("单"),
        )

        val DEGENERATE_TYPOGRAPHIES = listOf(
            Typography(0f, 1.8f, 0f, "system"),
            Typography(-24f, 1.8f, 0f, "system"),
            Typography(Float.NaN, 1.8f, 0f, "system"),
            Typography(Float.POSITIVE_INFINITY, 1.8f, 0f, "system"),
            Typography(48f, 0f, 0f, "system"),
            Typography(48f, -1f, 0f, "system"),
            Typography(48f, Float.NaN, 0f, "system"),
        )
    }
}
