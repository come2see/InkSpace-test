package tech.illusion.inkspace.book.layout

import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.ImageBlock
import tech.illusion.inkspace.book.Paragraph
import org.junit.Assert.assertEquals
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
}
