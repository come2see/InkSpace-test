package tech.illusion.inkspace.book.layout

import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.BookIndex
import tech.illusion.inkspace.book.ImageBlock
import tech.illusion.inkspace.book.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaginatorTest {

    // 字号 10px、行距 1.0 → 行高 10px；视口宽 100px → 每行 10 字；高 40px → 每页 4 行
    private val typography = Typography(
        fontSizePx = 10f,
        lineSpacingMultiplier = 1f,
        paragraphSpacingPx = 0f,
        fontFamilyId = "test",
    )
    private val viewport = Viewport(widthPx = 100f, heightPx = 40f)
    private val paginator = Paginator(FakeLineBreaker())

    private fun para(n: Int) = Paragraph("字".repeat(n))

    @Test
    fun `single short paragraph fits one page with one line`() {
        val pages = paginator.paginate(listOf(para(5)), 0..0, viewport, typography)
        assertEquals(1, pages.size)
        assertEquals(1, pages[0].lines.size)
        assertEquals(LineBox(0, 0, 5), pages[0].lines[0])
    }

    @Test
    fun `paragraph longer than one page splits across pages`() {
        // 65 字 → 7 行（6 行满 10 字 + 1 行 5 字）→ 每页 4 行 → 2 页
        val pages = paginator.paginate(listOf(para(65)), 0..0, viewport, typography)
        assertEquals(2, pages.size)
        assertEquals(4, pages[0].lines.size)
        assertEquals(3, pages[1].lines.size)
        assertEquals(LineBox(0, 0, 10), pages[0].lines[0])
        assertEquals(LineBox(0, 40, 50), pages[1].lines[0])
        assertEquals(LineBox(0, 60, 65), pages[1].lines[2])
    }

    @Test
    fun `multiple paragraphs pack onto the same page`() {
        val pages = paginator.paginate(listOf(para(10), para(10)), 0..1, viewport, typography)
        assertEquals(1, pages.size)
        assertEquals(2, pages[0].lines.size)
        assertEquals(LineBox(0, 0, 10), pages[0].lines[0])
        assertEquals(LineBox(1, 0, 10), pages[0].lines[1])
    }

    @Test
    fun `paragraph spacing consumes vertical space`() {
        // 行高 10 + 段间距 10：两段各 1 行 → 10 + 10 + 10 = 30 <= 40 仍是一页
        // 三段各 1 行 → 10 + 10 + 10 + 10 + 10 = 50 > 40 → 两页
        val spaced = typography.copy(paragraphSpacingPx = 10f)
        val two = paginator.paginate(listOf(para(5), para(5)), 0..1, viewport, spaced)
        assertEquals(1, two.size)

        val three = paginator.paginate(listOf(para(5), para(5), para(5)), 0..2, viewport, spaced)
        assertEquals(2, three.size)

        // 追加（修复轮 1）：只断言页数抓不到"段间距生效但加错位置"——例如把间距记到页首、
        // 或让它落在错误的块之间，页数可能仍然对得上。把行内容一起钉住。
        assertEquals(listOf(LineBox(0, 0, 5), LineBox(1, 0, 5)), two[0].lines)
        assertEquals(listOf(LineBox(0, 0, 5), LineBox(1, 0, 5)), three[0].lines)
        assertEquals(listOf(LineBox(2, 0, 5)), three[1].lines)
    }

    @Test
    fun `page anchors point at first and last character of the page`() {
        val pages = paginator.paginate(listOf(para(65)), 0..0, viewport, typography)
        assertEquals(Anchor(0, 0), pages[0].startAnchor)
        assertEquals(Anchor(0, 40), pages[0].endAnchor)
        assertEquals(Anchor(0, 40), pages[1].startAnchor)
        assertEquals(Anchor(0, 65), pages[1].endAnchor)
    }

    @Test
    fun `pagination is restricted to the requested block range`() {
        val blocks: List<Block> = listOf(para(10), para(10), para(10))
        val pages = paginator.paginate(blocks, 1..1, viewport, typography)
        assertEquals(1, pages.size)
        assertEquals(1, pages[0].lines.size)
        assertEquals(1, pages[0].lines[0].blockIndex)
    }

    @Test
    fun `empty block list yields a single empty page`() {
        val pages = paginator.paginate(emptyList(), IntRange.EMPTY, viewport, typography)
        assertEquals(1, pages.size)
        assertTrue(pages[0].lines.isEmpty())
    }

    @Test
    fun `viewport too short for even one line still yields one line per page`() {
        // 防死循环：视口高度小于一个行高时不能产出零行页面，否则翻页永远前进不了
        val tiny = Viewport(widthPx = 100f, heightPx = 5f)
        val pages = paginator.paginate(listOf(para(30)), 0..0, tiny, typography)
        assertEquals(3, pages.size)
        pages.forEach { assertEquals(1, it.lines.size) }
    }

    // ---- 段内换行（Block.text 可以含 \n，Task 6 实测确立） ----

    @Test
    fun `intra-block newline forces a hard line break`() {
        // 5 字 + \n + 35 字 = 41 个字符位。`\n` 是硬断行，首行只有 6 个字符位（5 字 + 换行符），
        // 不得把后文填进来凑满 10 字——Compose 的 TextMeasurer 必然在此硬断行。
        // 若断行器忽略 \n 按 10 字等分，首行会是 [0, 10)，本用例即失败。
        val text = "字".repeat(5) + "\n" + "字".repeat(35)
        val pages = paginator.paginate(listOf(Paragraph(text)), 0..0, viewport, typography)
        assertEquals(2, pages.size)
        assertEquals(
            listOf(LineBox(0, 0, 6), LineBox(0, 6, 16), LineBox(0, 16, 26), LineBox(0, 26, 36)),
            pages[0].lines,
        )
        assertEquals(listOf(LineBox(0, 36, 41)), pages[1].lines)
        // 页内推进：上一页 endAnchor 即下一页 startAnchor（同块内，见 Page 的 KDoc）
        assertEquals(Anchor(0, 36), pages[0].endAnchor)
        assertEquals(Anchor(0, 36), pages[1].startAnchor)
        assertEquals(Anchor(0, 41), pages[1].endAnchor)
    }

    @Test
    fun `blank intra-block line occupies a full line height`() {
        // 10 字（恰好填满一行）+ \n + 空行的 \n + 30 字 = 42 个字符位。
        // 满行末尾的 \n 并入该行（11 个字符位，换行符不占宽度）；空行自己占一行（1 个字符位）。
        // 空行吃掉一个行高，于是第 4 段内容行被挤到第 2 页——空行若被丢弃，5 行会缩成 4 行、
        // 只剩 1 页，且所有偏移都会变。
        val text = "字".repeat(10) + "\n" + "\n" + "字".repeat(30)
        val pages = paginator.paginate(listOf(Paragraph(text)), 0..0, viewport, typography)
        assertEquals(2, pages.size)
        assertEquals(
            listOf(LineBox(0, 0, 11), LineBox(0, 11, 12), LineBox(0, 12, 22), LineBox(0, 22, 32)),
            pages[0].lines,
        )
        assertEquals(listOf(LineBox(0, 32, 42)), pages[1].lines)
    }

    @Test
    fun `trailing hard break does not produce a zero length line box`() {
        // 以 \n 结尾的块，断行器（Fake 与 Compose 同口径）会多给一个零长度末行：
        // ends = [6, 6]。分页器必须跳过它，否则页面里会多出一个 LineBox(0, 6, 6)：
        // 渲染不出任何字符却白吃一个行高。
        val pages = paginator.paginate(
            listOf(Paragraph("字".repeat(5) + "\n")),
            0..0,
            viewport,
            typography,
        )
        assertEquals(1, pages.size)
        assertEquals(listOf(LineBox(0, 0, 6)), pages[0].lines)
        assertEquals(Anchor(0, 6), pages[0].endAnchor)
    }

    @Test
    fun `zero length block yields no line and no paragraph spacing`() {
        // ImageBlock 的 text 是空串：既不产行，也不得吃掉一份段间距。
        // 行高 10 + 段间距 15：两段各 1 行跨一个图片块 → 10 + 15 + 10 = 35 <= 40，仍是一页。
        // 若图片块也吃一份段间距（跳过零长度块的判断被挪到段间距之后或删掉），
        // 就变成 10 + 15 + 15 + 10 = 50 > 40 → 两页。
        val spaced = typography.copy(paragraphSpacingPx = 15f)
        val blocks: List<Block> = listOf(para(5), ImageBlock("cover.png"), para(5))
        val pages = paginator.paginate(blocks, 0..2, viewport, spaced)
        assertEquals(1, pages.size)
        // 跳过的块仍然占一个块索引，第二段的 blockIndex 是 2 而不是 1
        assertEquals(listOf(LineBox(0, 0, 5), LineBox(2, 0, 5)), pages[0].lines)
    }

    // ---- 修复轮 1：契约缺口与病态输入护栏 ----

    @Test
    fun `across a block boundary endAnchor is strictly before the next startAnchor`() {
        // 本任务报告里的头号 Task 10 结论，之前没有任何用例钉住：
        // 跨块换页时 endAnchor 与下一页 startAnchor **不相等**，但 globalOffset 相同。
        // 40 字一段 = 4 行 = 满一页，所以第 1 页从块 1 的第 0 字开始。
        val blocks: List<Block> = listOf(para(40), para(40))
        val pages = paginator.paginate(blocks, 0..1, viewport, typography)
        assertEquals(2, pages.size)
        assertEquals(Anchor(0, 40), pages[0].endAnchor)
        assertEquals(Anchor(1, 0), pages[1].startAnchor)
        // 严格小于，而不是相等——同块内相邻页才相等（见 T2/T5/T9）
        assertTrue(pages[0].endAnchor < pages[1].startAnchor)
        // 而 globalOffset 认为这两个位置是同一个（约束 A：位置比较只能用 Anchor.compareTo）
        val index = BookIndex(blocks)
        assertEquals(index.globalOffset(pages[0].endAnchor), index.globalOffset(pages[1].startAnchor))
    }

    @Test
    fun `line boxes tile every block exactly across many viewports`() {
        // 不变式护栏：Task 8 换上真断行器后最容易被静默破坏的四条性质。
        // 混合 fixture：短块、含段内换行的块、图片块、含空行的块、长块、**以 \n 结尾的块**、单字块。
        // 以 \n 结尾的块是承重的 fixture：只有它能让断行器产出重复的末尾 end（零长度末行），
        // 从而让"无零长度行"那条子断言活起来——没有它，那条断言永远走不到（MUT-07 打不红本用例）。
        // 四条不变式里，修复轮 1 时是死断言的**恰好两条**：本条（无零长度行，缺以 \n 结尾的块）
        // 与"无空页"（缺 < 行高的视口高度，见下面 6f 的注释）。另两条当时已经是活的。
        val blocks: List<Block> = listOf(
            para(5),
            Paragraph("字".repeat(12) + "\n" + "字".repeat(3)),
            ImageBlock("plate.png"),
            Paragraph("字".repeat(7) + "\n" + "\n" + "字".repeat(21)),
            para(120),
            Paragraph("字".repeat(4) + "\n"),
            Paragraph("字"),
        )
        for (w in listOf(15f, 33f, 100f, 250f)) {
            // 高度 6f < 行高 10f 是承重的，但**只对"无空页"这一条**：空页只可能在视口装不下一个
            // 行高时产生（`0 + lineHeight > heightPx`，即 heightPx < 10），其余高度都 >= 11f，
            // 永远走不到。实测：加 6f 之前 MUT-17（两道空页守卫同时删）打不红本用例，加了才红。
            //
            // 「startAnchor 严格递增」**不依赖 6f**：lineStart 不推进时，同块内相邻页的 startAnchor
            // 直接相等，与视口高度无关——11f 就能触发（实测 MUT-11 在 15.0x11.0 上打红本用例）。
            //
            // 6f 放在**末尾**而不是开头：JUnit 首个断言即停，40 组视口只会暴露第一组；放最前会让
            // 本用例的所有失败都自称 x6.0，掩盖真正的首个失败组合。修复轮 2 就是这么误判成
            // 「6f 解锁了两条断言」的（实际只解锁了一条）。
            for (h in listOf(11f, 27f, 40f, 150f, 6f)) {
                for (s in listOf(0f, 12f)) {
                    val where = "viewport=${w}x$h spacing=$s"
                    val pages = paginator.paginate(
                        blocks,
                        blocks.indices,
                        Viewport(w, h),
                        typography.copy(paragraphSpacingPx = s),
                    )
                    assertTrue("$where：页列表不能为空", pages.isNotEmpty())
                    // 不变式 1：没有空页（否则 UI 层翻页不前进）
                    pages.forEachIndexed { i, page ->
                        assertTrue("$where：第 $i 页是空页", page.lines.isNotEmpty())
                    }
                    // 不变式 2：startAnchor 严格递增（否则 indexOfLast 定位当前页失效）
                    for (i in 1 until pages.size) {
                        assertTrue(
                            "$where：第 ${i - 1} 页与第 $i 页的 startAnchor 未严格递增",
                            pages[i - 1].startAnchor < pages[i].startAnchor,
                        )
                    }
                    // 不变式 3：每个非空块被 LineBox 精确铺满 0..text.length，无缝、无叠、无零长度行
                    val nextExpected = mutableMapOf<Int, Int>()
                    for (line in pages.flatMap { it.lines }) {
                        assertEquals(
                            "$where：块 ${line.blockIndex} 在 ${line.startChar} 处有缝隙或重叠",
                            nextExpected[line.blockIndex] ?: 0,
                            line.startChar,
                        )
                        assertTrue(
                            "$where：块 ${line.blockIndex} 出现零长度行 @${line.startChar}",
                            line.endChar > line.startChar,
                        )
                        nextExpected[line.blockIndex] = line.endChar
                    }
                    for (i in blocks.indices) {
                        val len = blocks[i].text.length
                        if (len == 0) {
                            assertNull("$where：零长度块 $i 不应产出行", nextExpected[i])
                        } else {
                            assertEquals("$where：块 $i 未被铺满", len, nextExpected[i])
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `leading zero length block leaves the first page starting at the next block`() {
        // 章首是图片时，第 0 页的 startAnchor 是 Anchor(1, 0)，**不是** Anchor(0, 0)。
        val blocks: List<Block> = listOf(ImageBlock("cover.png"), para(5), para(5))
        val pages = paginator.paginate(blocks, 0..2, viewport, typography)
        assertEquals(1, pages.size)
        assertEquals(Anchor(1, 0), pages[0].startAnchor)
        assertEquals(listOf(LineBox(1, 0, 5), LineBox(2, 0, 5)), pages[0].lines)
        // 由此：持久化的 Anchor(0, 0)（落在章首图片上）会让定位当前页的表达式返回 -1。
        // 这是 Task 10 必须 coerceAtLeast(0) 的原因，见 Page 的 KDoc。
        assertEquals(-1, pages.indexOfLast { it.startAnchor <= Anchor(0, 0) })
        assertEquals(0, pages.indexOfLast { it.startAnchor <= Anchor(0, 0) }.coerceAtLeast(0))
    }

    @Test
    fun `page capacity boundary keeps exactly four lines on one page`() {
        // 行高 10、视口高 40 → 恰好 4 行满页（判据是 `>`，不是 `>=`）。
        // 40 字 = 4 行 → 1 页；41 字 = 5 行 → 2 页。
        val exact = paginator.paginate(listOf(para(40)), 0..0, viewport, typography)
        assertEquals(1, exact.size)
        assertEquals(4, exact[0].lines.size)

        val overflow = paginator.paginate(listOf(para(41)), 0..0, viewport, typography)
        assertEquals(2, overflow.size)
        assertEquals(4, overflow[0].lines.size)
        assertEquals(listOf(LineBox(0, 40, 41)), overflow[1].lines)
    }

    @Test
    fun `non positive or non finite line height falls back to a positive floor`() {
        // 病态断行器：行高 <= 0 或非有限。若不兜底，used 永不增长（或恒为 NaN），
        // 整章无论多长都塞进一页。兜底为 1px 后，视口高 40 → 每页 40 行。
        // 410 字 = 41 行 → 2 页（40 + 1）。
        for (bad in listOf(0f, -5f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val pages = Paginator(FixedLineHeightBreaker(bad))
                .paginate(listOf(para(410)), 0..0, viewport, typography)
            assertEquals("lineHeightPx=$bad", 2, pages.size)
            assertEquals("lineHeightPx=$bad", 40, pages[0].lines.size)
            assertEquals("lineHeightPx=$bad", 1, pages[1].lines.size)
        }
    }

    @Test
    fun `degenerate viewport yields a single empty page`() {
        // Compose 首帧 measure 给出 0 宽是真实瞬态；NaN 更糟——所有换页比较恒假，
        // 整章被静默塞进一页（不崩、不报错、结果全错）。一律返回单空页，等真实视口到了再分页。
        val degenerate = listOf(
            Viewport(0f, 40f),
            Viewport(-5f, 40f),
            Viewport(Float.NaN, 40f),
            Viewport(Float.POSITIVE_INFINITY, 40f),
            Viewport(100f, 0f),
            Viewport(100f, -5f),
            Viewport(100f, Float.NaN),
            Viewport(100f, Float.POSITIVE_INFINITY),
        )
        for (v in degenerate) {
            val pages = paginator.paginate(listOf(para(65)), 0..0, v, typography)
            assertEquals("viewport=$v", 1, pages.size)
            assertTrue("viewport=$v", pages[0].lines.isEmpty())
        }
    }

    @Test
    fun `negative or non finite paragraph spacing is treated as zero`() {
        // 负间距会让 used 向下漂移、单页无界堆行；NaN 会让 used 变成 NaN、之后所有换页比较恒假。
        // 兜底为 0 后：5 段各 1 行、行高 10、视口高 40 → 4 行 + 1 行 = 2 页。
        val five = List(5) { para(5) }
        for (bad in listOf(-100f, Float.NaN, Float.NEGATIVE_INFINITY)) {
            val pages = paginator.paginate(
                five,
                0..4,
                viewport,
                typography.copy(paragraphSpacingPx = bad),
            )
            assertEquals("paragraphSpacingPx=$bad", 2, pages.size)
            assertEquals("paragraphSpacingPx=$bad", 4, pages[0].lines.size)
            assertEquals("paragraphSpacingPx=$bad", 1, pages[1].lines.size)
        }
    }

    @Test
    fun `block range far outside blocks indices behaves like the clamped range`() {
        val blocks: List<Block> = listOf(para(10), para(10))
        val exact = paginator.paginate(blocks, 0..1, viewport, typography)

        // 整个 Int 区间与精确区间结果相同（clamp 后代价是 O(blocks) 而不是 O(range)）
        assertEquals(exact, paginator.paginate(blocks, Int.MIN_VALUE..Int.MAX_VALUE, viewport, typography))
        assertEquals(exact, paginator.paginate(blocks, -100..100, viewport, typography))

        // 完全落在 indices 之外、以及逆序区间 → 排不出任何一行 → 单空页
        for (range in listOf(-50..-1, 7..9, 1..0, 5..2)) {
            val pages = paginator.paginate(blocks, range, viewport, typography)
            assertEquals("range=$range", 1, pages.size)
            assertTrue("range=$range", pages[0].lines.isEmpty())
        }
    }

    /**
     * **跨模块契约的一半。** [LineBreaker] 的契约第 4 条要求 `ends` 落在 `0..text.length` 内，
     * 而 [Paginator] **依赖但不校验**它（接口 KDoc 就是这么写的）。这条把"不校验"钉成可执行事实：
     * 越界的 `end` 被原样封进 [LineBox]，一路交给渲染层。
     *
     * 为什么这也值得一条用例：`:book-android` 的 `ComposeLineBreaker.breakLines` 刻意不 clamp
     * 平台返回值，它的 KDoc 把"越界不会崩"**外包给** `renderPage` 的 `substring` clamp；而那层
     * clamp 的 KDoc 长期写着"没有哨兵、删掉 16 条全绿、防的是将来"——按字面提示删掉，上游那条
     * 论证就静默失效，症状是阅读页 `StringIndexOutOfBoundsException`，而**两种写法测试都全绿**。
     * 修法是两端各补一个哨兵：本条钉"越界值真的会到达渲染层"（纯 JVM），
     * `:book-android` 的 `PageRendererSegmentTest` 钉"到了那里会被安全 clamp"（也是纯 JVM）。
     *
     * 断言用**绝对期望值**而不是"两边算出来一样"：`endChar` 必须恰好是断行器给的 99，
     * 且必须 > `text.length`（8），否则一个"顺手在 Paginator 里加了 clamp"的改动会让本条
     * 无声通过。
     */
    @Test
    fun `a line breaker that returns out of bounds ends produces out of bounds line boxes`() {
        val text = "字".repeat(8)
        val pages = Paginator(OutOfBoundsLineBreaker(end = 99))
            .paginate(listOf(Paragraph(text)), 0..0, viewport, typography)

        assertEquals(1, pages.size)
        assertEquals(1, pages[0].lines.size)
        assertEquals(LineBox(0, 0, 99), pages[0].lines[0])
        assertTrue(
            "Paginator 必须原样透传越界 end（不校验、不 clamp），实际 ${pages[0].lines[0].endChar}",
            pages[0].lines[0].endChar > text.length,
        )
        // 锚点也跟着越界——这正是渲染层那层 clamp 要接住的东西。
        assertEquals(Anchor(0, 99), pages[0].endAnchor)
    }
}

/**
 * 违约的断行器：对任何非空文本只给出一个**越界**的 end。用来钉住
 * [Paginator] "依赖但不校验" [LineBreaker] 契约第 4 条这件事。
 */
private class OutOfBoundsLineBreaker(private val end: Int) : LineBreaker {
    override fun breakLines(text: String, typography: Typography, maxWidthPx: Float): List<Int> =
        if (text.isEmpty()) listOf(0) else listOf(end)

    override fun lineHeightPx(typography: Typography): Float = typography.fontSizePx
}

/** 只为钉住行高兜底而存在：断行按 [FakeLineBreaker]，行高恒为给定的病态值。 */
private class FixedLineHeightBreaker(private val height: Float) : LineBreaker {
    private val delegate = FakeLineBreaker()

    override fun breakLines(text: String, typography: Typography, maxWidthPx: Float): List<Int> =
        delegate.breakLines(text, typography, maxWidthPx)

    override fun lineHeightPx(typography: Typography): Float = height
}
