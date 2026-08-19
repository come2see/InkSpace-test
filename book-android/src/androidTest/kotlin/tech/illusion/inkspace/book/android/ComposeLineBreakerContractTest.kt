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
import org.junit.Assert.assertThrows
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
        // 把 Task 7 的分页结果与 Task 8 的渲染串起来的端到端断言。`renderPage` 用 "\n\n" 连接块，
        // 所以每个块边界会多出**一个空行**——那正是段间距的实体。因此期望行数是
        // `LineBox 数 + (块段数 - 1)`，两边都用 helper 对齐过的 typography。
        val ty = breaker.withBlankLineParagraphSpacing(typography())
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
                    val rendered = breaker.renderPage(page, FIXTURE_BLOCKS, ty)
                    val layout = measurer.measure(
                        text = rendered,
                        style = breaker.textStyle(ty),
                        constraints = Constraints(maxWidth = width.toInt()),
                        density = density,
                    )
                    val runs = blockRunsOf(page)
                    assertEquals(
                        "viewport=${width}x$height page=$pageIndex 渲染行数与分页行数不一致；" +
                            "rendered=${rendered.text.debug()}",
                        page.lines.size + (runs - 1),
                        layout.lineCount,
                    )
                    // 渲染高度不得超过视口高度——这才是"页底不溢出"本身。唯一的例外是视口比一个行高
                    // 还矮时 Paginator 强行塞入一行（防死循环），那种页面注定溢出。
                    if (page.lines.size > 1) {
                        assertTrue(
                            "viewport=${width}x$height page=$pageIndex 渲染高度 ${layout.size.height} " +
                                "超过视口高度（行数 ${page.lines.size}，段数 $runs，" +
                                "lineHeightPx=${breaker.lineHeightPx(ty)}）",
                            layout.size.height <= height,
                        )
                    }
                    pagesChecked++
                    if (runs > 1) multiBlockPagesChecked++
                }
            }
        }
        assertTrue("没有检查到任何页面", pagesChecked > 10)
        assertTrue("没有检查到跨块的页面，块间 \\n\\n 连接等于没测", multiBlockPagesChecked > 0)
    }

    @Test
    fun renderedLinesMatchTheLineBoxSlices() {
        // 逐行对照文本内容，而不是只对行数：行数相同但整体错位一个字符（getLineEnd 重载选错的症状）
        // 在这里会暴露。单块的页面才能逐行直接比对——跨块页面的块间多**两个** `\n`（`"\n\n"` 连接符，
        // 那个空行就是段间距），逐行下标会错开。
        //
        // **两个 fixture 都是承重的**：纯中文块（无 `\n`）钉住普通折行；**含段内 `\n` 的块**钉住
        // "换行符归哪一行"——只有后者能让本用例在 MUT-A（`getLineEnd(visibleEnd = true)`）下变红，
        // 因为无换行的纯中文块上两个重载给出完全相同的结果。少了它，本用例在整个变异矩阵里没有哨兵。
        val ty = typography()
        val renderTy = breaker.withBlankLineParagraphSpacing(ty)
        var checkedPages = 0
        var checkedLinesEndingWithNewline = 0
        for (block in LINE_SLICE_FIXTURES) {
            val pages = Paginator(breaker).paginate(listOf(block), 0..0, Viewport(320f, 300f), ty)
            assertTrue("fixture 应被拆成多页：${block.text.take(8).debug()}…", pages.size > 1)
            pages.forEach { page ->
                val rendered = breaker.renderPage(page, listOf(block), renderTy)
                val layout = measurer.measure(
                    text = rendered,
                    style = breaker.textStyle(ty),
                    constraints = Constraints(maxWidth = 320),
                    density = density,
                )
                // **逐行文本对照放在行数断言之前**，且只走两者的公共前缀。否则行数一旦不同，
                // 行数那条会先抛，而它与 renderedPageHasExactlyThePaginatedLineCount 重复——
                // 真正独有的"逐行文本"断言就永远走不到（MUT-A 下正是如此）。
                val base = page.lines.first().startChar
                page.lines.take(layout.lineCount).forEachIndexed { i, box ->
                    val renderedLine = rendered.text.substring(
                        layout.getLineStart(i),
                        layout.getLineEnd(i),
                    )
                    val slice = block.text.substring(box.startChar, box.endChar)
                    // 片段末尾的那一个 `\n` 被 renderPage 去掉了（否则 StaticLayout 会多产出一个零长度
                    // 末行），所以只有**本页最后一行**要按去尾后的样子比；其余行的行尾 `\n` 都保留。
                    val expected = if (i == page.lines.lastIndex) slice.removeSuffix("\n") else slice
                    if (slice.endsWith("\n")) checkedLinesEndingWithNewline++
                    assertEquals(
                        "第 $i 行文本与 LineBox 切片不一致（fixture=${block.text.take(6).debug()}…）",
                        expected,
                        renderedLine,
                    )
                    assertEquals("第 $i 行起点错位", box.startChar - base, layout.getLineStart(i))
                }
                assertEquals("渲染行数与 LineBox 数不一致", page.lines.size, layout.lineCount)
                checkedPages++
            }
        }
        assertTrue("没有检查到足够的页面", checkedPages >= 4)
        // 自检：必须真的比对过"以 \n 结尾的行"，否则含段内换行的 fixture 等于没起作用，
        // MUT-A 的哨兵也就不存在了。
        assertTrue(
            "没有比对到任何以 \\n 结尾的行，含段内换行的 fixture 等于没测",
            checkedLinesEndingWithNewline >= 2,
        )
    }

    // ---------------------------------------------------------------- 段间距：算的 = 画的

    /**
     * `Paginator` 为每一页预留的高度是 `行数 × lineHeightPx + (页内块段数 - 1) × paragraphSpacingPx`。
     * `paragraphSpacingPx = 0` 时，渲染高度必须与预留**逐像素相等**——不是"不超过"，而是相等：
     * 少一像素说明有内容没画出来，多一像素就是页底溢出。
     */
    @Test
    fun renderedHeightEqualsPaginatorReservedHeight() {
        // `Paginator` 为每页预留 `行数 × lineHeightPx + (块段数 - 1) × paragraphSpacingPx`。
        // 经 withBlankLineParagraphSpacing 对齐后（spacing == lineHeightPx），渲染高度必须与预留
        // **逐像素相等**——不是"不超过"：少一像素说明有内容没画出来，多一像素就是页底溢出。
        val ty = breaker.withBlankLineParagraphSpacing(typography())
        val lineHeight = breaker.lineHeightPx(ty)
        var multiBlockPages = 0
        var checked = 0
        for (width in listOf(180f, 320f, 560f)) {
            for (height in listOf(200f, 520f)) {
                val pages = Paginator(breaker)
                    .paginate(FIXTURE_BLOCKS, FIXTURE_BLOCKS.indices, Viewport(width, height), ty)
                pages.forEachIndexed { pageIndex, page ->
                    val runs = blockRunsOf(page)
                    val reserved = page.lines.size * lineHeight + (runs - 1) * ty.paragraphSpacingPx
                    val rendered = measurer.measure(
                        text = breaker.renderPage(page, FIXTURE_BLOCKS, ty),
                        style = breaker.textStyle(ty),
                        constraints = Constraints(maxWidth = width.toInt()),
                        density = density,
                    ).size.height
                    assertEquals(
                        "viewport=${width}x$height page=$pageIndex：渲染高必须等于预留高" +
                            "（行数 ${page.lines.size}，段数 $runs，lineHeightPx=$lineHeight）",
                        reserved,
                        rendered.toFloat(),
                        0.001f,
                    )
                    checked++
                    if (runs > 1) multiBlockPages++
                }
            }
        }
        assertTrue("没有检查到任何页面", checked > 10)
        assertTrue("没有检查到跨块页面，段间距那一项等于没测", multiBlockPages > 0)

        // 再跑一遍生产量级的**多块多页**配置（正文区 900px、字号 24px、视口 600px、30 个段落）。
        // 上面那个小视口网格容易让每页只有一两段；这一组每页 4 段、共 9 页，是段间距真正被反复累加的
        // 场景，也是当初选定 "\n\n" 方案的那组实测数据。
        val prodTy = breaker.withBlankLineParagraphSpacing(
            Typography(24f, 1.8f, 0f, "system"),
        )
        val prodLineHeight = breaker.lineHeightPx(prodTy)
        val prodBlocks: List<Block> = List(30) { Paragraph("柳暗花明又一村，山重水复疑无路。".repeat(6)) }
        val prodPages = Paginator(breaker)
            .paginate(prodBlocks, prodBlocks.indices, Viewport(900f, 600f), prodTy)
        assertTrue("生产量级配置应产出多页，实际 ${prodPages.size} 页", prodPages.size >= 5)
        var prodMultiBlock = 0
        prodPages.forEachIndexed { pageIndex, page ->
            val runs = blockRunsOf(page)
            val reserved = page.lines.size * prodLineHeight + (runs - 1) * prodTy.paragraphSpacingPx
            val rendered = measurer.measure(
                text = breaker.renderPage(page, prodBlocks, prodTy),
                style = breaker.textStyle(prodTy),
                constraints = Constraints(maxWidth = 900),
                density = density,
            ).size.height
            Log.i(TAG, "[prod] page$pageIndex lines=${page.lines.size} runs=$runs 预留=$reserved 实绘=$rendered")
            assertEquals(
                "生产量级 page=$pageIndex：渲染高必须等于预留高（行数 ${page.lines.size}，段数 $runs）",
                reserved,
                rendered.toFloat(),
                0.001f,
            )
            assertTrue("生产量级 page=$pageIndex 渲染高 $rendered 超过视口 600", rendered <= 600)
            if (runs > 1) prodMultiBlock++
        }
        assertTrue("生产量级配置没有产生跨块页面，这一组等于没测", prodMultiBlock >= 5)
    }

    /**
     * **KNOWN LIMITATION（已知约束，非 bug）**：`renderPage` 只能把段间距画成**恰好一个空行**，
     * 所以 `paragraphSpacingPx` 必须等于 `lineHeightPx`。偏离这条约束时"预留 != 实绘"，而且
     * **两个方向都不报错**：
     *
     * - `spacing < lineHeightPx`（含 `0f`）⇒ 实绘 **>** 预留 ⇒ **页底溢出**；
     * - `spacing > lineHeightPx` ⇒ 实绘 < 预留 ⇒ 白扔空白。
     *
     * 正确取值路径是 [ComposeLineBreaker.withBlankLineParagraphSpacing]。本用例把这条约束钉成可见的
     * 事实：将来若有人让 `renderPage` 能画出任意段间距，这条会变红，提醒他一并删掉这条用例与
     * `withBlankLineParagraphSpacing` 的强制性说明。
     */
    @Test
    fun paragraphSpacingMustEqualLineHeightKnownLimitation() {
        val base = typography()
        val lineHeight = breaker.lineHeightPx(base)
        val blocks: List<Block> = listOf(Paragraph("甲".repeat(12)), Paragraph("乙".repeat(12)))
        var sawOverflow = false
        var sawSlack = false
        // spacing = 0（偏小）与 2 × lineHeight（偏大），各自代表一个方向。
        for (spacing in listOf(0f, 2f * lineHeight)) {
            val ty = base.copy(paragraphSpacingPx = spacing)
            val pages = Paginator(breaker).paginate(blocks, 0..1, Viewport(480f, 1000f), ty)
            pages.forEach { page ->
                val runs = blockRunsOf(page)
                if (runs <= 1) return@forEach
                val reserved = page.lines.size * lineHeight + (runs - 1) * spacing
                // 分页用偏离约束的 ty，**渲染必须用对齐过的**——否则 renderPage 的 require 会直接抛。
                // 这不影响测量：renderPage 的输出只由 page/blocks 决定，typography 只被 require 用到
                // （见 renderPage 的 KDoc「typography 只被 require 使用，不影响返回值」），所以这里量到的
                // 字符串与"偏离约束时会渲染出来的字符串"完全相同。
                val rendered = measurer.measure(
                    text = breaker.renderPage(page, blocks, breaker.withBlankLineParagraphSpacing(ty)),
                    style = breaker.textStyle(ty),
                    constraints = Constraints(maxWidth = 480),
                    density = density,
                ).size.height
                Log.i(TAG, "[KNOWN LIMITATION] spacing=$spacing runs=$runs 预留=$reserved 实绘=$rendered")
                // 实绘恒等于"行数 + 空行数"个行高，与 spacing 无关——这正是"只能画一个空行"的表现。
                assertEquals(
                    "spacing=$spacing：实绘恒为 (行数 + 段数-1) × lineHeightPx，与 spacing 无关",
                    (page.lines.size + runs - 1) * lineHeight,
                    rendered.toFloat(),
                    0.001f,
                )
                if (spacing < lineHeight) {
                    assertTrue("spacing=$spacing 偏小时实绘必须 > 预留；预留=$reserved 实绘=$rendered", rendered > reserved)
                    sawOverflow = true
                } else {
                    assertTrue("spacing=$spacing 偏大时实绘必须 < 预留；预留=$reserved 实绘=$rendered", rendered < reserved)
                    sawSlack = true
                }
            }
        }
        assertTrue("没有走到'偏小 ⇒ 溢出'那个方向", sawOverflow)
        assertTrue("没有走到'偏大 ⇒ 白扔空白'那个方向", sawSlack)
    }

    /**
     * 钉住 [ComposeLineBreaker.renderPage] 开头那道 `require`。
     *
     * **这是本轮新增的护栏，而且它挡的是最有吸引力的那条错误路径**：[Typography] 是 4 个参数全公开、
     * 无默认值的普通 data class，所以绕过 helper 的自然写法不是 `copy(...)` 而是**直接调主构造函数**
     * `Typography(24f, 1.8f, 0f, "system")`——比走 helper 还少打字，而 `0f` 恰恰是仓库里现存全部
     * `Typography(...)` 字面量用的值。没有这道 `require` 时，那条路径会让每页页底静默溢出。
     *
     * 三档偏离都要抛：`0f`（仓库里最常见的字面量）、`2 × lineHeight`（偏大）、
     * `lineHeight - 0.6f`（**只差 0.6px**，正好是"算术行高 vs 实测行高"的差，必须被容差 0.5px 拦下）。
     */
    @Test
    fun renderPageRejectsSpacingThatIsNotOneLineHeight() {
        val base = typography()
        val lineHeight = breaker.lineHeightPx(base)
        val blocks: List<Block> = listOf(Paragraph("甲".repeat(12)), Paragraph("乙".repeat(12)))
        val aligned = breaker.withBlankLineParagraphSpacing(base)
        val pages = Paginator(breaker).paginate(blocks, 0..1, Viewport(480f, 1000f), aligned)
        val page = pages.first { blockRunsOf(it) > 1 }

        // 复审给的那条绕过路径，逐字照用：Task 11 最自然的写法，无 copy。
        val bypass = Typography(24f, 1.8f, 0f, "system")
        for (offSpec in listOf(base.copy(paragraphSpacingPx = 0f),
                               base.copy(paragraphSpacingPx = 2f * lineHeight),
                               base.copy(paragraphSpacingPx = lineHeight - 0.6f),
                               bypass)) {
            val expected = breaker.lineHeightPx(offSpec)
            val thrown = assertThrows(
                "spacing=${offSpec.paragraphSpacingPx}（期望 $expected）必须被 require 拦下",
                IllegalArgumentException::class.java,
            ) { breaker.renderPage(page, blocks, offSpec) }
            val message = thrown.message.orEmpty()
            Log.i(TAG, "[require] ty=$offSpec -> $message")
            // 消息必须同时含实际值、期望值与正确入口，否则撞上它的人还得读源码才知道怎么办。
            assertTrue("消息缺少实际值 ${offSpec.paragraphSpacingPx}；message=$message",
                message.contains(offSpec.paragraphSpacingPx.toString()))
            assertTrue("消息缺少期望值 $expected；message=$message", message.contains(expected.toString()))
            assertTrue("消息缺少正确入口 withBlankLineParagraphSpacing；message=$message",
                message.contains("withBlankLineParagraphSpacing"))
        }

        // 反方向：对齐过的 typography 必须放行（否则 require 就是把功能整个禁掉了）。
        breaker.renderPage(page, blocks, aligned)
        // 容差之内的浮点噪声也必须放行。
        breaker.renderPage(page, blocks, base.copy(paragraphSpacingPx = lineHeight + 0.4f))
    }

    /** 钉住 helper 本身：它必须把段间距对齐成实测行高，且与传入的 spacing 无关。 */
    @Test
    fun blankLineParagraphSpacingEqualsMeasuredLineHeight() {
        for (base in listOf(
            typography(),
            typography(fontSizePx = 24f, lineSpacingMultiplier = 1.8f),
            typography(fontSizePx = 33f, lineSpacingMultiplier = 1.5f),
        )) {
            for (seed in listOf(0f, 7f, 999f)) {
                val aligned = breaker.withBlankLineParagraphSpacing(base.copy(paragraphSpacingPx = seed))
                assertEquals(
                    "helper 必须把 spacing 对齐成实测行高；base=$base seed=$seed",
                    breaker.lineHeightPx(base),
                    aligned.paragraphSpacingPx,
                    0.001f,
                )
                // 其余字段必须原样保留，否则会静默换掉字号/行距/缓存 key。
                assertEquals(base.fontSizePx, aligned.fontSizePx, 0f)
                assertEquals(base.lineSpacingMultiplier, aligned.lineSpacingMultiplier, 0f)
                assertEquals(base.fontFamilyId, aligned.fontFamilyId)
            }
        }
        // 对齐后的 Typography 必须是不动点：再对齐一次不变。
        val once = breaker.withBlankLineParagraphSpacing(typography())
        assertEquals(once, breaker.withBlankLineParagraphSpacing(once))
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
            val rendered = breaker.renderPage(page, blocks, breaker.withBlankLineParagraphSpacing(ty))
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

        /**
         * `renderedLinesMatchTheLineBoxSlices` 的两个 fixture。第二个含**两处段内 `\n`**——
         * `Block.text` 允许含 `\n`（TXT 空行模式下段内单换行原样保留），而这正是 MUT-A 能被逐行
         * 文本对照抓住的唯一路径。
         */
        val LINE_SLICE_FIXTURES: List<Block> = listOf(
            FIXTURE_BLOCKS[4],
            Paragraph(
                "柳暗花明又一村。".repeat(4) + "\n" +
                    "山重水复疑无路，中英混排 tail 2026。".repeat(3) + "\n" +
                    "第三段：再来一点内容把它撑到多页。".repeat(4),
            ),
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
