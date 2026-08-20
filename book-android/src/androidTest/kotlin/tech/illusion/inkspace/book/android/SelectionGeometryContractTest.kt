package tech.illusion.inkspace.book.android

import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.Paragraph
import tech.illusion.inkspace.book.layout.Page
import tech.illusion.inkspace.book.layout.Paginator
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.book.layout.Viewport

/**
 * 分叉版 Compose 的**选区几何**契约：`getOffsetForPosition` 与 `getPathForRange`。
 *
 * spec §11 的头号风险有两半：「排版度量」那半（`getLineEnd` / `getLineTop`）已由
 * [ComposeLineBreakerContractTest] 在 M1 钉住；**这一半是「选区几何」**，是 M3 划线的地基。
 *
 * ### ⚠️ 为什么所有用例都必须穿过 [renderPage]，不能在裸字符串上测
 *
 * [renderPage] 用 `append("\n\n")` 连接页内的块片段，所以喂给 `BasicText` 的 [AnnotatedString] 里
 * **有源文本中不存在的注入分隔符**，而选区偏移是**这个 AnnotatedString 上的偏移**，不是源文本上的。
 * 在裸字符串上验这两个 API，犯的就是 `textIndent` 那次失败的同一个错误（见
 * `docs/engineering/android-layout-and-reader-ui.md` §2）：**测的粒度不是生产的粒度**。
 *
 * 所以夹具由真实的 [Paginator] + [renderPage] 产出，并且 [assertFixtureShape] 自检：页面集合里
 * **既有跨块页**（含至少一处注入的 `"\n\n"`），**也有块中间开始的续排页**（长章节里绝大多数页都是
 * 这种）。少了任何一种，对应的契约就等于没测。
 *
 * ### ★ 本套用例发现的主机制：`getPathForRange` 的**行尾延伸**
 *
 * 这不是"每行一个矩形"。实测（48px 字 / 320px 宽 / 行高 87）：区间覆盖到某一行的 `end` 时，
 * 那一行会**额外**产出一个从 `getLineRight(line)` 延伸到**整个 layout 宽度**的矩形，而且
 * `end` 落在行边界上时 `getLineForOffset(end)` 已经是**下一行**，于是路径还会多覆盖一行。
 * 后果集中体现在三处：
 *
 * - 跨 n+1 行的区间产出 `2n+1` 个矩形，不是 `n+1` 个（[pathForRangeEmitsAFullWidthLineEndExtension]）；
 * - 单字区间 `getPathForRange(i, i+1)` 在 `i` 是行末字时**跨两行、占满宽**
 *   （[pathForRangeOfALineEndGlyphSpansTwoLinesAtFullWidth]）；
 * - **区间跨过注入的 `"\n\n"` 时，那个空行被整宽覆盖**
 *   （[pathForRangeCrossingTheInjectedSeparatorCoversTheBlankLineAtFullWidth]）——
 *   这条直接决定 M3 必须自己拆区间。
 *
 * 这套行为不是分叉版自己加的：分叉版 `AndroidParagraph.getPathForRange` 只是把调用转给平台的
 * `android.text.Layout.getSelectionPath`（源码层核对，见报告），所以它是**平台行为**。
 */
@RunWith(AndroidJUnit4::class)
class SelectionGeometryContractTest {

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
    ) = Typography(fontSizePx, lineSpacingMultiplier, paragraphSpacingPx, "system")

    // ================================================================ 夹具

    /** 一页的"渲染真相"：分页结果 + 渲染文本 + 真实 layout，三者同属一个坐标系。 */
    private class Rendered(
        val index: Int,
        val page: Page,
        val blocks: List<Block>,
        val text: AnnotatedString,
        val layout: TextLayoutResult,
        val width: Int,
    ) {
        /** 页内块段数。> 1 表示这一页含至少一处注入的 `"\n\n"`。 */
        val blockRuns: Int =
            page.lines.map { it.blockIndex }.let { b -> b.zipWithNext().count { (x, y) -> x != y } + 1 }

        /** 本页第一行是否从块中间开始（跨页续排页）。 */
        val isContinuation: Boolean = page.lines.first().startChar > 0

        /**
         * **注入**分隔符 `"\n\n"` 在渲染文本里的起始偏移，按出现顺序。
         *
         * ⚠️ **不能用 `text.indexOf("\n\n")` 找它。** 块文本自己就可能含 `"\n\n"`（"用空行分段、
         * 段内硬换行"的 TXT 里，一个块内部完全可以有空行——夹具里 `空行前。\n\n空行后…` 就是），
         * 而在渲染文本里**注入的分隔符与块内空行长得一模一样**。这条不是洁癖：变异对照 MUT-S1
         * （把 `append("\n\n")` 改成 `append("\n")`）在按文本搜索的版本下**21 条全绿**，
         * 因为搜索退回去命中了块内那处空行，注入分隔符等于没测。
         *
         * 所以这里按 [renderPage] 自己的分段逻辑**结构性地**重算偏移：片段 `si` 的首字偏移是
         * `Σ(j<i)(sj.length + 2)`，那个 `+2` 就是分隔符。这也顺带成为「偏移 → Anchor 的反向映射
         * 必须走结构、不能走文本扫描」这条给 M3 的结论的可执行证据。
         */
        val injectedSeparatorOffsets: List<Int> = buildList {
            var offset = 0
            var first = true
            val lines = page.lines
            var i = 0
            while (i < lines.size) {
                val blockIndex = lines[i].blockIndex
                var j = i
                while (j + 1 < lines.size && lines[j + 1].blockIndex == blockIndex) j++
                val blockText = blocks.getOrNull(blockIndex)?.text
                if (blockText != null) {
                    if (!first) {
                        add(offset)
                        offset += 2
                    }
                    first = false
                    offset += segmentText(blockText, lines[i], lines[j]).length
                }
                i = j + 1
            }
        }

        /** `i` 是否是某一行的最后一个字符（即 `i + 1` 恰好落在行边界上）。 */
        fun isLineEndGlyph(i: Int): Boolean = layout.getLineForOffset(i) != layout.getLineForOffset(i + 1)

        override fun toString() = "page$index(w=$width runs=$blockRuns cont=$isContinuation " +
            "lines=${layout.lineCount} len=${text.text.length} size=${layout.size})"
    }

    private fun render(width: Float, height: Float, blocks: List<Block> = SELECTION_BLOCKS): List<Rendered> {
        val ty = typography()
        val renderTy = breaker.withBlankLineParagraphSpacing(ty)
        val pages = Paginator(breaker).paginate(blocks, blocks.indices, Viewport(width, height), renderTy)
        return pages.mapIndexed { i, page ->
            val text = breaker.renderPage(page, blocks, renderTy)
            Rendered(
                index = i,
                page = page,
                blocks = blocks,
                text = text,
                layout = measurer.measure(
                    text = text,
                    style = breaker.textStyle(renderTy),
                    constraints = Constraints(maxWidth = width.toInt()),
                    density = density,
                ),
                width = width.toInt(),
            )
        }
    }

    /**
     * 夹具形状自检。**这不是装饰**：跨块页缺失 ⇒ 契约 3/10 走不到注入分隔符；续排页缺失 ⇒
     * 整个夹具退化成"每页都是块首"，而那正是 `textIndent` 那次失败里**唯一没有暴露问题**的页型。
     */
    private fun assertFixtureShape(pages: List<Rendered>) {
        assertTrue("夹具只有 ${pages.size} 页，撑不出续排页", pages.size >= 3)
        assertTrue(
            "夹具没有跨块页，注入的 \\n\\n 等于没测：${pages.map { it.toString() }}",
            pages.any { it.blockRuns > 1 },
        )
        assertTrue(
            "夹具没有块中间开始的续排页：${pages.map { it.toString() }}",
            pages.any { it.isContinuation },
        )
        assertTrue("夹具没有一页含注入分隔符", pages.any { it.injectedSeparatorOffsets.isNotEmpty() })
    }

    private fun pagesWithSeparator(pages: List<Rendered>) = pages.filter { it.injectedSeparatorOffsets.isNotEmpty() }

    // ================================================================ 几何工具（测量，不猜）

    /** 路径的轮廓长度列表。矩形轮廓长 = 2(w+h)，所以轮廓**个数**就是矩形个数。 */
    private fun contourLengths(path: Path): List<Float> {
        val platformPath = path.asAndroidPath()
        if (platformPath.isEmpty) return emptyList()
        val m = android.graphics.PathMeasure(platformPath, false)
        val out = mutableListOf<Float>()
        while (true) {
            out += m.length
            if (!m.nextContour()) break
        }
        return out.filter { it > 0f }
    }

    /** 把路径切到 `[top, bottom]` 这一条水平带里，返回交集的 bounds；空则 null。 */
    private fun bandBounds(path: Path, top: Float, bottom: Float): Rect? {
        val src = path.asAndroidPath()
        if (src.isEmpty) return null
        val band = android.graphics.Path().apply {
            addRect(-100000f, top + 0.5f, 100000f, bottom - 0.5f, android.graphics.Path.Direction.CW)
        }
        val clipped = android.graphics.Path(src)
        clipped.op(band, android.graphics.Path.Op.INTERSECT)
        if (clipped.isEmpty) return null
        val r = android.graphics.RectF()
        @Suppress("DEPRECATION")
        clipped.computeBounds(r, true)
        return Rect(r.left, r.top, r.right, r.bottom)
    }

    private fun TextLayoutResult.lineMidY(line: Int) = (getLineTop(line) + getLineBottom(line)) / 2f

    private fun String.debug() = replace("\n", "\\n")

    // ================================================================
    // 契约 A1：半字归属 —— 以字形中线为界
    // ================================================================

    @Test
    fun offsetForPositionSplitsAGlyphAtItsHorizontalMidpoint() {
        val pages = render(320f, 520f)
        assertFixtureShape(pages)
        var probed = 0
        for (p in pages) {
            for (line in 0 until p.layout.lineCount) {
                for (off in p.layout.getLineStart(line) until (p.layout.getLineEnd(line) - 1)) {
                    if (p.text.text[off] == '\n') continue
                    val box = p.layout.getBoundingBox(off)
                    if (box.width < 8f) continue
                    val y = p.layout.lineMidY(line)
                    assertEquals(
                        "左半应归本字：$p off=$off char='${p.text.text[off]}' box=$box",
                        off,
                        p.layout.getOffsetForPosition(Offset(box.left + box.width * 0.25f, y)),
                    )
                    assertEquals(
                        "右半应归下一字：$p off=$off char='${p.text.text[off]}' box=$box",
                        off + 1,
                        p.layout.getOffsetForPosition(Offset(box.left + box.width * 0.75f, y)),
                    )
                    probed++
                    if (probed > 400) return
                }
            }
        }
        assertTrue("没有探到任何字形，用例等于没跑", probed > 20)
    }

    @Test
    fun offsetForPositionSplitsFullWidthCjkOnePixelEitherSideOfItsMidpoint() {
        // 全角 CJK 单独钉一条，且探点收到中线两侧各 1px：这才是"以字形中线为界"本身，
        // 0.25/0.75 只能证明"大致对半"。48px 全角字上 1px 是 1/48 的分辨率。
        val pages = render(320f, 520f)
        var probed = 0
        for (p in pages) {
            for (line in 0 until p.layout.lineCount) {
                for (off in p.layout.getLineStart(line) until (p.layout.getLineEnd(line) - 1)) {
                    val c = p.text.text[off]
                    if (c.code < 0x4E00 || c.code > 0x9FFF) continue
                    val box = p.layout.getBoundingBox(off)
                    val y = p.layout.lineMidY(line)
                    val mid = box.left + box.width / 2f
                    assertEquals(
                        "中线左侧 1px 应归本字：$p off=$off char='$c' box=$box",
                        off,
                        p.layout.getOffsetForPosition(Offset(mid - 1f, y)),
                    )
                    assertEquals(
                        "中线右侧 1px 应归下一字：$p off=$off char='$c' box=$box",
                        off + 1,
                        p.layout.getOffsetForPosition(Offset(mid + 1f, y)),
                    )
                    probed++
                    if (probed > 200) return
                }
            }
        }
        assertTrue("没有探到任何 CJK 全角字", probed > 20)
    }

    @Test
    fun offsetForPositionAtExactlyTheMidpointBreaksTiesTowardTheLineMaxOffset() {
        // ⚠️ **实测发现，不是从文档推的**：点**恰好**落在字形中线上时，归属既不是恒定"向下取"
        // 也不是恒定"向上取"。同一页 page0 的两条行、几何完全相同（6 个 48px 全角字、边界
        // x = 0/48/…/288），结果相反：
        //   line2（软换行行）x=216 -> 12（取上）
        //   line4（layout 末行）x=216 -> 23（取下），而 x=264 -> 25（取上）
        //
        // 规律（先从数据里读出来，再当成预测钉住，本用例就是那个预测）：平局时**该行的
        // `max` 偏移胜出**，其中
        //   `max = getLineEnd(line)`      —— layout 的最后一行
        //   `max = getLineEnd(line) - 1`  —— 其余（软换行）行，即"回避行边界"那个偏移
        // 于是 `off + 1 == max` 时取上，否则取下。上面三个样本逐条对得上：
        //   line2 max=12，off=11 ⇒ off+1==max ⇒ 取上 12
        //   line4 max=25，off=23 ⇒ 24!=25   ⇒ 取下 23；off=24 ⇒ 25==max ⇒ 取上 25
        //
        // 机制**是推断、不是实测**：这与 AOSP `Layout.getOffsetForHorizontal` 用 `max` 给
        // `bestdist` 播种、且只在"严格更近"时才替换候选的写法一致。本用例只保证那条**规律**成立，
        // 不保证机制解释正确。
        //
        // 对 M3 的操作性结论不变：**永远不要在中线上取点**——离开中线 1px 就完全确定
        // （[offsetForPositionSplitsFullWidthCjkOnePixelEitherSideOfItsMidpoint]）。
        val pages = render(320f, 520f)
        val report = StringBuilder()
        var down = 0
        var up = 0
        for (p in pages) {
            for (line in 0 until p.layout.lineCount) {
                val max = if (line == p.layout.lineCount - 1) {
                    p.layout.getLineEnd(line)
                } else {
                    p.layout.getLineEnd(line) - 1
                }
                for (off in p.layout.getLineStart(line) until p.layout.getLineEnd(line)) {
                    if (p.text.text[off] == '\n') continue
                    val box = p.layout.getBoundingBox(off)
                    if (box.width < 8f) continue
                    val mid = box.left + box.width / 2f
                    val got = p.layout.getOffsetForPosition(Offset(mid, p.layout.lineMidY(line)))
                    if (got == off) down++ else if (got == off + 1) up++
                    report.append("$p line=$line max=$max off=$off mid=$mid -> $got\n")
                    assertEquals(
                        "中线平局的归属与「max 胜出」规律不符：$p line=$line max=$max off=$off mid=$mid\n" +
                            report.takeLast(2000),
                        if (off + 1 == max) off + 1 else off,
                        got,
                    )
                }
            }
        }
        Log.i(TAG, "中线平局探针（down=$down up=$up）:\n$report")
        // 自检：两种结果都真的出现过，否则这条规律没有鉴别力
        assertTrue("中线平局全部取下（down=$down up=$up），规律没有鉴别力", up > 0)
        assertTrue("中线平局全部取上（down=$down up=$up），规律没有鉴别力", down > 0)
    }

    // ================================================================
    // 契约 A2：软换行歧义（最重要的一条）
    // ================================================================

    @Test
    fun theTwoVisualSidesOfASoftWrapReturnDifferentOffsets() {
        // ⚠️ **实测结论与"两者相同"的直觉相反。** 软换行处 `getLineEnd(N) == getLineStart(N+1)`
        // （同一个偏移、两个视觉位置），但两侧探点给出的是**相差 1 的两个值**：
        //   第 N 行末尾右侧 -> getLineEnd(N) - 1   （即该行最后一个**字符**，不是行边界）
        //   第 N+1 行开头左侧 -> getLineStart(N+1) （即那个行边界本身）
        // 实测样本：page0 line=2 end=13，行N右侧=12，行N+1左侧=13，lineRight=288.0。
        //
        // 对 M3 的含义：这个 API **能**区分"行尾"与"下一行行首"，代价是行尾一侧永远取不到
        // 行边界那个偏移。划线的终点若靠在行尾，会少选最后一个字。
        val pages = render(320f, 520f)
        assertFixtureShape(pages)
        var probed = 0
        val report = StringBuilder()
        for (p in pages) {
            for (line in 0 until p.layout.lineCount - 1) {
                val endN = p.layout.getLineEnd(line)
                val startN1 = p.layout.getLineStart(line + 1)
                // 只要软换行：行尾带 `\n` 的是硬断行，不是"同一个偏移两个位置"
                if (p.text.text.getOrNull(endN - 1) == '\n') continue
                assertEquals(
                    "软换行处 getLineEnd(N) 应等于 getLineStart(N+1)：$p line=$line",
                    endN,
                    startN1,
                )
                val rightOfLineN = p.layout.getOffsetForPosition(
                    Offset(p.layout.getLineRight(line) + 20f, p.layout.lineMidY(line)),
                )
                val leftOfLineN1 = p.layout.getOffsetForPosition(
                    Offset(-20f, p.layout.lineMidY(line + 1)),
                )
                report.append(
                    "$p line=$line end=$endN 行N右侧=$rightOfLineN 行N+1左侧=$leftOfLineN1 " +
                        "lineRight=${p.layout.getLineRight(line)}\n",
                )
                assertEquals(
                    "第 N 行末尾右侧应返回该行最后一个字符的偏移（end-1）：$p line=$line\n$report",
                    endN - 1,
                    rightOfLineN,
                )
                assertEquals(
                    "第 N+1 行开头左侧应返回行边界本身（start）：$p line=$line\n$report",
                    startN1,
                    leftOfLineN1,
                )
                assertTrue(
                    "两侧应返回不同的值，否则本用例的结论要重写：$p line=$line\n$report",
                    rightOfLineN != leftOfLineN1,
                )
                probed++
            }
        }
        Log.i(TAG, "软换行两侧:\n$report")
        assertTrue("没有探到任何软换行边界", probed > 5)
    }

    // ================================================================
    // 契约 A3：注入的 "\n\n" 上的点
    // ================================================================

    @Test
    fun offsetForPositionOnTheInjectedBlankLineAlwaysLandsInsideTheSeparator() {
        val pages = pagesWithSeparator(render(320f, 520f))
        assertTrue("没有含注入分隔符的页面", pages.isNotEmpty())
        val report = StringBuilder()
        var probed = 0
        for (p in pages) {
            for (sep in p.injectedSeparatorOffsets) {
                // 先钉住"结构算出来的那个位置真的是注入的两个 `\n`"。少了这条，把
                // `append("\n\n")` 改成 `append("\n")` 也测不出来（变异对照 MUT-S1）。
                assertEquals(
                    "结构算出的注入分隔符位置 $sep 上不是两个 \\n：" +
                        "text='${p.text.text.debug()}' $p",
                    "\\n\\n",
                    p.text.text.substring(sep, sep + 2).debug(),
                )
                // 分隔符的第一个 `\n` 结束上一段末行，第二个 `\n` 自成那个空行
                val blankLine = p.layout.getLineForOffset(sep) + 1
                assertEquals(
                    "空行的 start 应是分隔符第二个 \\n：$p sep=$sep",
                    sep + 1,
                    p.layout.getLineStart(blankLine),
                )
                assertEquals("空行的 end 应是分隔符之后：$p sep=$sep", sep + 2, p.layout.getLineEnd(blankLine))
                val y = p.layout.lineMidY(blankLine)
                val at = intArrayOf(0, 1, 40, 160, 319).map { x ->
                    x to p.layout.getOffsetForPosition(Offset(x.toFloat(), y))
                }
                report.append("$p sep=$sep blankLine=$blankLine 探点=$at\n")
                at.forEach { (x, off) ->
                    // 实测：空行上**任何** x 都落在分隔符内部（第二个 `\n` 的位置 sep+1），
                    // 不被吸附到相邻块。M3 必须自己把这两个偏移排除出选区。
                    assertEquals(
                        "空行 x=$x 应落在分隔符内部（sep+1）：$p sep=$sep\n$report",
                        sep + 1,
                        off,
                    )
                }
                probed++
            }
        }
        Log.i(TAG, "注入空行探针:\n$report")
        assertTrue("没有探到任何注入空行", probed > 0)
    }

    // ================================================================
    // 契约 A4：越界钳制
    // ================================================================

    @Test
    fun offsetForPositionClampsOutOfBoundsPointsInsteadOfThrowing() {
        // 实测：**纵向钳到首/末行，横向钳到那一行的两端**，两个维度各自独立钳制、都不抛。
        // 注意"末行下方"返回的**不是** text.length，而是"末行 + 该 x 处"的偏移——
        // 纵向钳制不会顺带把横向也推到行尾。这一条曾被我写成 text.length，实测否证。
        val pages = render(320f, 520f)
        assertFixtureShape(pages)
        val report = StringBuilder()
        for (p in pages) {
            val h = p.layout.size.height.toFloat()
            val w = p.layout.size.width.toFloat()
            val last = p.layout.lineCount - 1
            val probes = listOf(
                "首行上方(x=10)" to Offset(10f, -10000f),
                "末行下方(x=10)" to Offset(10f, h + 10000f),
                "行首左侧(首行)" to Offset(-10000f, p.layout.lineMidY(0)),
                "行尾右侧(末行)" to Offset(w + 10000f, p.layout.lineMidY(last)),
                "左上角外" to Offset(-10000f, -10000f),
                "右下角外" to Offset(w + 10000f, h + 10000f),
            )
            val got = probes.map { (name, o) -> name to p.layout.getOffsetForPosition(o) }
            report.append("$p $got\n")
            got.forEach { (name, off) ->
                assertTrue("$name 返回 $off 越界（len=${p.text.text.length}）：$p", off in 0..p.text.text.length)
            }
            // 纵向钳制 == 行钳制：上方 -> 首行，下方 -> 末行
            assertEquals(
                "首行上方(x=10) 应等于首行同 x 处：$p\n$report",
                p.layout.getOffsetForPosition(Offset(10f, p.layout.lineMidY(0))),
                got[0].second,
            )
            assertEquals(
                "末行下方(x=10) 应等于末行同 x 处：$p\n$report",
                p.layout.getOffsetForPosition(Offset(10f, p.layout.lineMidY(last))),
                got[1].second,
            )
            // 横向钳制 == 行两端
            assertEquals("行首左侧应钳到首行 start：$p\n$report", p.layout.getLineStart(0), got[2].second)
            assertEquals("左上角外应钳到 0：$p\n$report", 0, got[4].second)
            assertEquals(
                "行尾右侧(末行) 与右下角外应一致：$p\n$report",
                got[3].second,
                got[5].second,
            )
            // 末行是 layout 的最后一行，没有软换行要回避，所以右侧钳到 end 本身
            assertEquals(
                "末行右侧应钳到末行 end：$p\n$report",
                p.layout.getLineEnd(last),
                got[3].second,
            )
        }
        Log.i(TAG, "越界钳制探针:\n$report")
    }

    // ================================================================
    // 契约 A5：零长末行
    // ================================================================

    @Test
    fun offsetForPositionOnTheZeroLengthTrailingLineReturnsTextLength() {
        // Task 8 已钉住"尾随 `\n` 会产出一个零长度行"（trailingNewlineAppendsAZeroLengthLine）。
        // 这里问的是**点落在那一行上返回什么**。实测：所有 x 都返回 text.length。
        //
        // ⚠️ 可达性说明：`renderPage` 去掉片段末尾的**一个** `\n`，所以要让渲染文本以 `\n` 结尾，
        // 块文本必须以 `"\n\n"` 结尾（去掉一个还剩一个）。这条路径在生产上是否出现取决于
        // `TxtParser`，本用例只负责钉住"出现时的行为"。
        val blocks = listOf(Paragraph("尾部空行块。\n\n"))
        val ty = typography()
        val renderTy = breaker.withBlankLineParagraphSpacing(ty)
        val pages = Paginator(breaker).paginate(blocks, blocks.indices, Viewport(320f, 520f), renderTy)
        val text = breaker.renderPage(pages.first(), blocks, renderTy)
        assertTrue(
            "夹具没能造出以 \\n 结尾的渲染文本（实际 '${text.text.debug()}'），本用例等于没测",
            text.text.endsWith("\n"),
        )
        val layout = measurer.measure(
            text = text,
            style = breaker.textStyle(renderTy),
            constraints = Constraints(maxWidth = 320),
            density = density,
        )
        val last = layout.lineCount - 1
        assertEquals("末行应是零长度行", layout.getLineStart(last), layout.getLineEnd(last))
        val y = layout.lineMidY(last)
        val got = intArrayOf(0, 40, 160, 319).map { x -> x to layout.getOffsetForPosition(Offset(x.toFloat(), y)) }
        Log.i(TAG, "零长末行探针 text='${text.text.debug()}' lineCount=${layout.lineCount} got=$got")
        got.forEach { (x, off) ->
            assertEquals(
                "零长末行 x=$x 应返回 text.length：text='${text.text.debug()}' got=$got",
                text.text.length,
                off,
            )
        }
    }

    // ================================================================
    // 契约 A6：单调性与行内封闭性（性质测试）
    // ================================================================

    @Test
    fun offsetForPositionIsMonotonicAlongALine() {
        val pages = render(320f, 520f)
        assertFixtureShape(pages)
        var scanned = 0
        for (p in pages) {
            for (line in 0 until p.layout.lineCount) {
                val y = p.layout.lineMidY(line)
                var prev = -1
                var x = -30f
                while (x <= p.width + 30f) {
                    val off = p.layout.getOffsetForPosition(Offset(x, y))
                    assertTrue("沿行扫描不单调：$p line=$line x=$x off=$off prev=$prev", off >= prev)
                    prev = off
                    x += 1f
                }
                scanned++
            }
        }
        assertTrue("没有扫描到任何行", scanned > 10)
    }

    @Test
    fun offsetForPositionStaysWithinTheLineItWasProbedOn() {
        // 单调性之外的第二条性质：一行上的点不会返回别的行的偏移。**这条钉住的是
        // "点 -> 行" 与 "行 -> 偏移" 两步没有串台**。
        val pages = render(320f, 520f)
        val violations = mutableListOf<String>()
        for (p in pages) {
            for (line in 0 until p.layout.lineCount) {
                val y = p.layout.lineMidY(line)
                val lo = p.layout.getLineStart(line)
                val hi = p.layout.getLineEnd(line)
                var x = 0f
                while (x <= p.width) {
                    val off = p.layout.getOffsetForPosition(Offset(x, y))
                    if (off < lo || off > hi) violations += "$p line=$line x=$x off=$off 不在 [$lo,$hi]"
                    x += 4f
                }
            }
        }
        assertTrue("行内探点返回了行外偏移：\n${violations.take(20).joinToString("\n")}", violations.isEmpty())
    }

    // ================================================================
    // 契约 B7：跨行区间的路径构成 —— 行尾延伸
    // ================================================================

    @Test
    fun pathForRangeEmitsAFullWidthLineEndExtension() {
        // ⚠️ **实测推翻"每行一个矩形"。** 跨 n+1 行的区间产出 `2n+1` 个矩形：
        // 中间每一行都额外有一个"从 getLineRight(line) 延伸到整个 layout 宽度"的矩形，
        // 最后一行没有（它的 end 在行内，没被覆盖到）。
        //
        // 实测样本（page0，range=[3,10)，跨 line0..line2）：轮廓长 [366, 334, 814, 462, 174]，
        // 换算宽度（w = L/2 - 87）= [96, 80, 320, 144, 0]：
        //   96  = line0 的正文（偏移 3..5，两个字）
        //   80  = line0 的延伸（lineRight 240 -> layout 宽 320）
        //   0   = line1（注入空行）的正文，零宽（`\n` 无推进宽度）
        //   320 = line1 的延伸（整宽）
        //   144 = line2 的正文（偏移 7..10，三个字）
        val pages = render(320f, 520f)
        assertFixtureShape(pages)
        val report = StringBuilder()
        var probed = 0
        for (p in pages) {
            if (p.layout.lineCount < 4) continue
            val start = (p.layout.getLineStart(0) + p.layout.getLineEnd(0)) / 2
            val end = (p.layout.getLineStart(2) + p.layout.getLineEnd(2)) / 2
            val path = p.layout.getPathForRange(start, end)
            val firstLine = p.layout.getLineForOffset(start)
            val lastLine = p.layout.getLineForOffset(end)
            val contours = contourLengths(path)
            report.append(
                "$p range=[$start,$end) 行 $firstLine..$lastLine 轮廓数=${contours.size} " +
                    "轮廓长=$contours 宽=${contours.map { it / 2f - 87f }} bounds=${path.getBounds()}\n",
            )
            assertEquals(
                "跨 ${lastLine - firstLine + 1} 行的区间应产出 ${2 * (lastLine - firstLine) + 1} 个矩形" +
                    "（每行正文 + 除末行外每行一个行尾延伸）：$p\n$report",
                2 * (lastLine - firstLine) + 1,
                contours.size,
            )
            // 每一行的带内都有非空交集
            for (line in firstLine..lastLine) {
                assertNotNull("第 $line 行带内没有路径：$p\n$report", bandBounds(path, p.layout.getLineTop(line), p.layout.getLineBottom(line)))
            }
            // 中间各行（含首行）被延伸到整个 layout 宽度；末行没有
            for (line in firstLine until lastLine) {
                val b = bandBounds(path, p.layout.getLineTop(line), p.layout.getLineBottom(line))!!
                assertEquals(
                    "第 $line 行应被延伸到 layout 右边界：$p\n$report",
                    p.layout.size.width.toFloat().toDouble(),
                    b.right.toDouble(),
                    0.6,
                )
            }
            val lastBand = bandBounds(path, p.layout.getLineTop(lastLine), p.layout.getLineBottom(lastLine))!!
            assertTrue(
                "末行不应被延伸到 layout 右边界（right=${lastBand.right}）：$p\n$report",
                lastBand.right < p.layout.size.width.toFloat() - 1f,
            )
            probed++
        }
        Log.i(TAG, "跨行路径构成:\n$report")
        assertTrue("没有探到 4 行以上的页面", probed > 0)
    }

    @Test
    fun pathForRangeOfALineEndGlyphSpansTwoLinesAtFullWidth() {
        // 行尾延伸的最小可复现形态，也是往返性质在行尾崩掉的**直接原因**：
        // `getPathForRange(i, i+1)` 里 `i` 是软换行行末字时，`i+1` 已经属于下一行
        // （`getLineForOffset(i+1) == line+1`），于是路径 = 本行[x(i), lineRight] + 本行延伸到整宽
        // + 下一行的零宽起点，bounds 跨两行、左边界被下一行的零宽矩形拉到 0。
        // 实测样本：page0 i=12，bounds=(0.0, 174.0, 320.0, 348.0)，而 getBoundingBox(12)=(240,174,288,261)。
        val pages = render(320f, 520f)
        val report = StringBuilder()
        var probed = 0
        for (p in pages) {
            for (line in 0 until p.layout.lineCount - 1) {
                val i = p.layout.getLineEnd(line) - 1
                if (i < 0 || p.text.text[i] == '\n') continue
                if (!p.isLineEndGlyph(i)) continue
                val b = p.layout.getPathForRange(i, i + 1).getBounds()
                val box = p.layout.getBoundingBox(i)
                report.append("$p i=$i char='${p.text.text[i]}' bounds=$b box=$box\n")
                assertEquals(
                    "行尾字的路径应从本行顶部开始：$p i=$i\n$report",
                    p.layout.getLineTop(line).toDouble(), b.top.toDouble(), 0.6,
                )
                assertEquals(
                    "行尾字的路径应延伸到**下一行**底部：$p i=$i\n$report",
                    p.layout.getLineBottom(line + 1).toDouble(), b.bottom.toDouble(), 0.6,
                )
                assertEquals(
                    "行尾字的路径应占满 layout 宽度：$p i=$i\n$report",
                    p.layout.size.width.toFloat().toDouble(), b.right.toDouble(), 0.6,
                )
                assertEquals("行尾字的路径左边界应被拉到 0：$p i=$i\n$report", 0.0, b.left.toDouble(), 0.6)
                probed++
            }
        }
        Log.i(TAG, "行尾字的单字路径:\n$report")
        assertTrue("没有探到任何软换行行尾字", probed > 5)
    }

    // ================================================================
    // 契约 B8：坐标空间（与已验证的 getLineTop / getBoundingBox 交叉核对）
    // ================================================================

    @Test
    fun pathForRangeSharesTheCoordinateSpaceOfGetLineTop() {
        // **本尖刺最有价值的一类断言**：把新 API 绑到已经验证过的 API 上。
        // 为了把"坐标空间"与"行尾延伸"两件事分开，这里刻意只取**严格落在一行内部**的区间
        // （`[lineStart, lineEnd - 1)`），这样 `getLineForOffset(end)` 仍是本行。
        // 结论：纵向就是 `[getLineTop, getLineBottom]`，**不需要再叠加任何偏移**——
        // 与 `getLineTop` / `getLineEnd` 同一个坐标系。
        val pages = render(320f, 520f)
        assertFixtureShape(pages)
        val report = StringBuilder()
        var probed = 0
        for (p in pages) {
            for (line in 0 until p.layout.lineCount) {
                val s = p.layout.getLineStart(line)
                val e = p.layout.getLineEnd(line) - 1
                if (e <= s) continue
                if (p.text.text.substring(s, e).isBlank()) continue
                assertEquals("区间不应跨行，用例前提破了：$p line=$line", line, p.layout.getLineForOffset(e))
                val b = p.layout.getPathForRange(s, e).getBounds()
                val top = p.layout.getLineTop(line)
                val bottom = p.layout.getLineBottom(line)
                report.append(
                    "$p line=$line [$s,$e) bounds=$b getLineTop=$top getLineBottom=$bottom " +
                        "getLineLeft=${p.layout.getLineLeft(line)} getLineRight=${p.layout.getLineRight(line)}\n",
                )
                assertEquals(
                    "路径 top 与 getLineTop 不同空间：$p line=$line\n$report",
                    top.toDouble(), b.top.toDouble(), 0.6,
                )
                assertEquals(
                    "路径 bottom 与 getLineBottom 不同空间：$p line=$line\n$report",
                    bottom.toDouble(), b.bottom.toDouble(), 0.6,
                )
                probed++
            }
        }
        Log.i(TAG, "坐标空间交叉核对:\n$report")
        assertTrue("没有核对到任何行", probed > 10)
    }

    @Test
    fun pathForRangeOfASingleGlyphMatchesGetBoundingBox() {
        // 横向的交叉核对。同样必须排除行尾字（那里有行尾延伸，见
        // [pathForRangeOfALineEndGlyphSpansTwoLinesAtFullWidth]）。
        val pages = render(320f, 520f)
        var probed = 0
        var skippedLineEnd = 0
        for (p in pages) {
            for (line in 0 until p.layout.lineCount) {
                for (off in p.layout.getLineStart(line) until p.layout.getLineEnd(line)) {
                    if (p.text.text[off] == '\n') continue
                    if (p.isLineEndGlyph(off)) { skippedLineEnd++; continue }
                    val box = p.layout.getBoundingBox(off)
                    val b = p.layout.getPathForRange(off, off + 1).getBounds()
                    assertEquals(
                        "单字区间路径 left 与 getBoundingBox 不一致：$p off=$off box=$box bounds=$b",
                        box.left.toDouble(), b.left.toDouble(), 0.6,
                    )
                    assertEquals(
                        "单字区间路径 right 与 getBoundingBox 不一致：$p off=$off box=$box bounds=$b",
                        box.right.toDouble(), b.right.toDouble(), 0.6,
                    )
                    probed++
                    if (probed > 300) return
                }
            }
        }
        assertTrue("没有核对到任何字形", probed > 20)
        assertTrue("没有跳过任何行尾字，说明夹具没有软换行", skippedLineEnd > 0)
    }

    // ================================================================
    // 契约 B9：空区间
    // ================================================================

    @Test
    fun pathForEmptyRangeIsAnEmptyPath() {
        // 实测：`MultiParagraph.getPathForRange` 在 `start == end` 时直接 `return Path()`，
        // 是**空路径**（`isEmpty == true`，bounds 全零），**不是零宽矩形**。
        // 所以 M3 不能靠 bounds 判断"光标在哪"——空区间没有几何，要用 `getCursorRect`。
        val pages = render(320f, 520f)
        val report = StringBuilder()
        for (p in pages.take(2)) {
            for (i in listOf(0, 1, p.text.text.length / 2, p.text.text.length)) {
                val path = p.layout.getPathForRange(i, i)
                val platformPath = path.asAndroidPath()
                report.append("$p i=$i isEmpty=${platformPath.isEmpty} bounds=${path.getBounds()}\n")
                assertTrue("空区间应返回空路径：$p i=$i\n$report", platformPath.isEmpty)
            }
        }
        Log.i(TAG, "空区间:\n$report")
    }

    // ================================================================
    // 契约 B10：区间跨过注入的 "\n\n" —— 直接决定 M3 要不要自己拆区间
    // ================================================================

    @Test
    fun pathForRangeCrossingTheInjectedSeparatorCoversTheBlankLineAtFullWidth() {
        // ★ **本尖刺给 M3 的头号结论：高亮会把注入的空行整宽刷掉。**
        // 实测样本：page0 sep=5，range=[2,10)，空行带 = (0.0, 87.5, 320.0, 173.5)，layout 宽 320。
        // 视觉后果是块间那一整行被刷成高亮色（很丑，而且那一行在源文本里根本不存在）。
        // ⇒ **M3 必须自己把选区按块拆成多段，逐段调 getPathForRange，跳过注入分隔符。**
        val pages = pagesWithSeparator(render(320f, 520f))
        assertTrue("没有含注入分隔符的页面", pages.isNotEmpty())
        val report = StringBuilder()
        var probed = 0
        for (p in pages) {
            for (sep in p.injectedSeparatorOffsets) {
                val prevLine = p.layout.getLineForOffset(sep)
                val blankLine = prevLine + 1
                if (blankLine + 1 >= p.layout.lineCount) continue
                val start = (p.layout.getLineStart(prevLine) + sep) / 2
                val end = (p.layout.getLineStart(blankLine + 1) + p.layout.getLineEnd(blankLine + 1)) / 2
                val path = p.layout.getPathForRange(start, end)
                val blankBand = bandBounds(path, p.layout.getLineTop(blankLine), p.layout.getLineBottom(blankLine))
                val prevBand = bandBounds(path, p.layout.getLineTop(prevLine), p.layout.getLineBottom(prevLine))
                report.append(
                    "$p sep=$sep range=[$start,$end) blankLine=$blankLine 空行带=$blankBand " +
                        "上一行带=$prevBand layoutWidth=${p.layout.size.width} 轮廓=${contourLengths(path)}\n",
                )
                assertNotNull("上一块末行必须被覆盖：$p\n$report", prevBand)
                assertNotNull(
                    "空行**没有**被覆盖 —— 若这条变成 null，M3 就不必自己拆区间，本结论要重写：$p\n$report",
                    blankBand,
                )
                assertEquals(
                    "空行被覆盖的宽度应是整个 layout 宽（这才是那个视觉后果本身）：$p\n$report",
                    p.layout.size.width.toFloat().toDouble(),
                    blankBand!!.width.toDouble(),
                    0.6,
                )
                assertEquals("空行覆盖应从 x=0 开始：$p\n$report", 0.0, blankBand.left.toDouble(), 0.6)
                probed++
            }
        }
        Log.i(TAG, "跨注入分隔符的高亮:\n$report")
        assertTrue("没有探到任何跨分隔符的区间", probed > 0)
    }

    // ================================================================
    // 契约 B11：反向区间与越界区间（钳制责任落在哪一边）
    // ================================================================

    @Test
    fun pathForRangeThrowsOnReversedAndOutOfBoundsRangesInsteadOfClamping() {
        // 本项目对"钳制是谁的责任"是有约定的：`breakLines` 刻意**不** clamp、`Paginator` 也不校验，
        // clamp 的唯一落点是 `:book-android` 的 `segmentText`（见 PageRenderer 的 KDoc）。
        // 实测结论：这两个 API 站在**"不 clamp"那一边** —— `getPathForRange` 直接抛
        // `IllegalArgumentException`（而 `getOffsetForPosition` 是钳制，见契约 A4）。
        // 所以 M3 的区间钳制**必须由我们自己做**，和 `segmentText` 同一个位置的责任。
        //
        // ⚠️ 顺带记一条上游的文案 bug：消息写 `[0..25)` 而检查是 `end <= 25`，
        // 所以 `end == length` 合法却被消息描述成越界。这与官方 Compose 同源，不是分叉版引入的。
        val p = render(320f, 520f).first()
        val len = p.text.text.length
        val cases = listOf(
            "反向" to (5 to 2),
            "end 越界" to (0 to (len + 1)),
            "start 负" to (-1 to 3),
            "两端都越界" to (-5 to (len + 10)),
        )
        val report = StringBuilder()
        for ((name, r) in cases) {
            val ex = assertThrows(
                "$name 区间 ${r.first}..${r.second} 没有抛异常（len=$len）",
                IllegalArgumentException::class.java,
            ) { p.layout.getPathForRange(r.first, r.second) }
            report.append("$name ${r.first}..${r.second} -> ${ex.javaClass.name}: ${ex.message}\n")
        }
        Log.i(TAG, "getPathForRange 越界/反向:\n$report")
        // 界内边界值必须**不**抛：0..0、0..len、len..len 都是合法区间
        p.layout.getPathForRange(0, 0)
        p.layout.getPathForRange(0, len)
        p.layout.getPathForRange(len, len)
    }

    // ================================================================
    // 契约 C12：往返性质（最有价值的一类）
    // ================================================================

    @Test
    fun roundTripHoldsForEveryOffsetThatIsNotALineEndGlyph() {
        // ★ 往返性质的**可用形态**：`getOffsetForPosition(getPathForRange(i, i+1) 的左半) == i`。
        //
        // 用"左半"而不是"bounds 中心"，因为中心恰好落在字形中线上，而中线是不稳定的平局
        // （见 [offsetForPositionAtExactlyTheMidpointIsAnUnstableTieAndMustNeverBeProbedThere]）。
        // 这不是为了让契约"看起来一致"而调期望值——中心失败的**根因已经单独钉住**，
        // 这里换探点是为了把"往返本身成不成立"与"中线平局"两件事分开测。
        val pages = render(320f, 520f)
        assertFixtureShape(pages)
        val failures = mutableListOf<String>()
        var probed = 0
        var skippedLineEnd = 0
        for (p in pages) {
            for (i in 0 until p.text.text.length) {
                if (p.isLineEndGlyph(i)) { skippedLineEnd++; continue }
                val path = p.layout.getPathForRange(i, i + 1)
                if (path.asAndroidPath().isEmpty) {
                    failures += "$p i=$i char='${p.text.text[i].toString().debug()}' 单字区间是空路径"
                    continue
                }
                val b = path.getBounds()
                val back = p.layout.getOffsetForPosition(Offset(b.left + b.width * 0.25f, b.center.y))
                if (back != i) {
                    failures += "$p i=$i char='${p.text.text[i].toString().debug()}' bounds=$b -> $back"
                }
                probed++
            }
        }
        Log.i(TAG, "往返（左半探点）probed=$probed 跳过行尾字=$skippedLineEnd 失败=${failures.size}")
        assertTrue("探测点太少", probed > 100)
        assertTrue("没有跳过任何行尾字，说明夹具没有软换行", skippedLineEnd > 5)
        assertTrue(
            "往返性质在 ${failures.size} 个非行尾位置不成立：\n${failures.take(25).joinToString("\n")}",
            failures.isEmpty(),
        )
    }

    @Test
    fun roundTripBreaksAtLineEndGlyphsAndInsideTheInjectedSeparator() {
        // ★ 往返性质的**失效集合**，逐类给出。这是 M3 地基上那两道裂缝，
        // 比任何单点断言都重要，所以要有一条专门的哨兵**证明它们仍然裂着**——
        // 哪天平台改了行为，这条会变红，那是好事。
        //
        // 失效的两类位置：
        //   (a) 软换行的行末字：单字路径跨两行占满宽（行尾延伸），bounds 中心落到下一行；
        //   (b) 注入分隔符的两个 `\n`：它们本身就是行边界 + 零宽内容，路径同样被延伸。
        val pages = render(320f, 520f)
        assertFixtureShape(pages)
        val lineEndResults = mutableListOf<String>()
        val separatorResults = mutableListOf<String>()
        var lineEndHeld = 0
        var separatorHeld = 0
        for (p in pages) {
            val seps = p.injectedSeparatorOffsets.flatMap { listOf(it, it + 1) }.toSet()
            for (i in 0 until p.text.text.length) {
                val isSep = i in seps
                if (!p.isLineEndGlyph(i) && !isSep) continue
                val path = p.layout.getPathForRange(i, i + 1)
                if (path.asAndroidPath().isEmpty) continue
                val b = path.getBounds()
                val back = p.layout.getOffsetForPosition(Offset(b.center.x, b.center.y))
                val line = "$p i=$i char='${p.text.text[i].toString().debug()}' bounds=$b -> $back"
                if (isSep) {
                    separatorResults += line
                    if (back == i) separatorHeld++
                } else {
                    lineEndResults += line
                    if (back == i) lineEndHeld++
                }
            }
        }
        Log.i(
            TAG,
            "往返失效集合：行尾字 ${lineEndResults.size} 个（其中仍成立 $lineEndHeld），" +
                "分隔符 ${separatorResults.size} 个（其中仍成立 $separatorHeld）\n" +
                lineEndResults.take(12).joinToString("\n") + "\n" +
                separatorResults.take(8).joinToString("\n"),
        )
        assertTrue("没有探到行尾字", lineEndResults.size > 5)
        assertTrue("没有探到分隔符位置", separatorResults.size > 1)
        assertEquals(
            "行尾字上的 bounds-中心往返**居然成立了** $lineEndHeld 次 —— 行尾延伸可能被平台改掉了，" +
                "本尖刺的结论要重新测：\n${lineEndResults.take(12).joinToString("\n")}",
            0,
            lineEndHeld,
        )
        assertEquals(
            "注入分隔符上的 bounds-中心往返**居然成立了** $separatorHeld 次，结论要重新测：\n" +
                separatorResults.joinToString("\n"),
            0,
            separatorHeld,
        )
    }

    // ================================================================
    // 契约 D13：RTL / bidi（记录行为，v1 不解决）
    // ================================================================

    @Test
    fun rtlAndBidiBreakTheMonotonicityProperty() {
        // v1 只做中文，所以这条**不解决**、只记录。但它必须是一条会红的哨兵而不是纯日志：
        // 实测 RTL/bidi 行上沿 x 扫描的返回值**不单调**（LTR 纯中文行上单调，见
        // [offsetForPositionIsMonotonicAlongALine]）。M2/M3 一旦引入含 RTL 的书，
        // 任何"按 x 单调"的选区算法都会错。
        // 实测样本（page0 line=0，阿拉伯语混排）：扫描 = [0,1,2,2,3,5,8,6,10] —— 8 之后回落到 6。
        val blocks = listOf(
            Paragraph("中文开头 مرحبا بالعالم 中文结尾。".repeat(4)),
            Paragraph("עברית שלום עולם mixed 2026。".repeat(4)),
        )
        val pages = render(320f, 520f, blocks)
        assertTrue("RTL 夹具没有产出页面", pages.isNotEmpty())
        val report = StringBuilder()
        var nonMonotonicLines = 0
        var totalLines = 0
        for (p in pages) {
            report.append("$p text='${p.text.text.take(40).debug()}'\n")
            for (line in 0 until p.layout.lineCount) {
                val s = p.layout.getLineStart(line)
                val e = p.layout.getLineEnd(line)
                val y = p.layout.lineMidY(line)
                val scan = (0..p.width step 40).map { p.layout.getOffsetForPosition(Offset(it.toFloat(), y)) }
                val monotonic = scan.zipWithNext().all { (a, b) -> a <= b }
                if (!monotonic) nonMonotonicLines++
                totalLines++
                val path = if (e > s) p.layout.getPathForRange(s, e) else null
                report.append(
                    "  line=$line [$s,$e) 扫描=$scan 单调=$monotonic " +
                        "轮廓数=${path?.let { contourLengths(it).size }} bounds=${path?.getBounds()}\n",
                )
                // 即使不单调，返回值也仍然在文本界内
                scan.forEach {
                    assertTrue("RTL 行返回越界偏移 $it：$p line=$line", it in 0..p.text.text.length)
                }
            }
        }
        Log.i(TAG, "RTL/bidi 行为记录:\n$report")
        assertTrue(
            "RTL/bidi 夹具上**所有** $totalLines 行都单调 —— 那么单调性可能是普适的，" +
                "本用例的结论要重写：\n$report",
            nonMonotonicLines > 0,
        )
    }

    // ================================================================
    // ★ 分叉版 vs 平台：行尾延伸到底是谁的行为
    // ================================================================

    @Test
    fun theLineEndExtensionComesFromThePlatformNotFromTheFork() {
        // ★ 这条回答 spec §11 头号风险的核心问法："分叉版与官方 Compose 是否一致"。
        //
        // 不能在同一个 APK 里同时装官方 `androidx.compose.ui:ui-text` 与分叉版（同包名冲突），
        // 所以这里换一条**在同一进程内就能做完**的对照：直接用平台的 `StaticLayout` +
        // `getSelectionPath` / `getOffsetForHorizontal` 跑同一批问题。
        //
        // 论证链是：分叉版 `AndroidParagraph.getPathForRange` 的全部实现就是
        // `layout.getSelectionPath(start, end, path)`（源码核对，`ui-text-android-1.0.5-sources.jar`），
        // `getOffsetForPosition` 就是 `layout.getLineForVertical(y.toInt())` +
        // `layout.getOffsetForHorizontal(line, x)`。所以只要平台在裸 `StaticLayout` 上表现出
        // **同一套机制**，这套行为就与"哪个 Compose"无关，官方版必然相同。
        //
        // ⚠️ 这**不是**与官方 Compose 二进制的直接 A/B（本仓库排除了官方 ui-text，装不进同一 APK）。
        // 它证明的是"行为源自平台 android.text.Layout"，不是"官方 Compose 实测一致"。
        val text = "柳暗花明又一村，山重水复疑无路。".repeat(3)
        val paint = android.text.TextPaint().apply { textSize = 48f }
        val width = 320
        val layout = android.text.StaticLayout.Builder
            .obtain(text, 0, text.length, paint, width)
            .setIncludePad(false)
            .build()
        assertTrue("裸 StaticLayout 没有软换行，对照等于没做", layout.lineCount >= 3)

        val report = StringBuilder("裸 StaticLayout lineCount=${layout.lineCount} width=$width\n")

        // (1) 行尾延伸：区间末端落在软换行边界上时，路径是否延伸到整个 layout 宽度
        val line0End = layout.getLineEnd(0)
        val platformPath = android.graphics.Path()
        layout.getSelectionPath(0, line0End, platformPath)
        val r = android.graphics.RectF()
        @Suppress("DEPRECATION")
        platformPath.computeBounds(r, true)
        report.append(
            "  [0,$line0End) bounds=$r lineRight(0)=${layout.getLineRight(0)} " +
                "lineBottom(0)=${layout.getLineBottom(0)} lineBottom(1)=${layout.getLineBottom(1)}\n",
        )
        assertEquals(
            "平台的 getSelectionPath 也把行尾延伸到整个 layout 宽度 —— 若这条不等，" +
                "行尾延伸就是分叉版自己加的，结论要重写\n$report",
            width.toFloat().toDouble(), r.right.toDouble(), 0.6,
        )
        assertTrue(
            "平台的 getSelectionPath 也把区间末端推进到下一行 —— 若不然，结论要重写\n$report",
            r.bottom >= layout.getLineBottom(1) - 0.6f,
        )

        // (2) 中线平局的「max 胜出」规律：平台的 getOffsetForHorizontal 上是否同样成立
        var down = 0
        var up = 0
        for (line in 0 until layout.lineCount) {
            val max = if (line == layout.lineCount - 1) layout.getLineEnd(line) else layout.getLineEnd(line) - 1
            for (off in layout.getLineStart(line) until layout.getLineEnd(line)) {
                val l = layout.getPrimaryHorizontal(off)
                val rr = layout.getPrimaryHorizontal(off + 1)
                if (rr - l < 8f) continue
                val got = layout.getOffsetForHorizontal(line, (l + rr) / 2f)
                if (got == off) down++ else if (got == off + 1) up++
                report.append("  line=$line max=$max off=$off mid=${(l + rr) / 2f} -> $got\n")
                assertEquals(
                    "平台上的中线平局与「max 胜出」规律不符 —— 那条规律就不是平台行为\n" +
                        report.takeLast(1500),
                    if (off + 1 == max) off + 1 else off,
                    got,
                )
            }
        }
        Log.i(TAG, "平台对照:\n$report")
        assertTrue("平台对照上两种平局方向没有都出现（down=$down up=$up）", up > 0 && down > 0)
    }

    // ================================================================
    // 夹具形状本身的哨兵
    // ================================================================

    @Test
    fun fixtureContainsBothACrossBlockPageAndAContinuationPage() {
        val pages = render(320f, 520f)
        assertFixtureShape(pages)
        Log.i(TAG, "夹具形状: ${pages.map { it.toString() }}")
        Log.i(TAG, "夹具渲染文本:\n" + pages.joinToString("\n") { "  ${it.index}: '${it.text.text.debug()}'" })
    }

    private companion object {
        const val TAG = "InkSpaceSelection"

        /**
         * 选区几何夹具。三条形状要求（由 `assertFixtureShape` 强制）：
         * 短块打头 ⇒ 第 0 页跨块（含注入 `"\n\n"`）；长块居中 ⇒ 产出块中间开始的续排页；
         * 含段内空行的块 ⇒ 让"块内换行"与"注入分隔符"在同一页里可区分。
         */
        val SELECTION_BLOCKS: List<Block> = listOf(
            Paragraph("短句一行。"),
            Paragraph("很长的一段：" + "柳暗花明又一村，山重水复疑无路。".repeat(8)),
            Paragraph("空行前。\n\n空行后，还有 English 与 42。"),
            Paragraph("尾块单行。"),
        )
    }
}
