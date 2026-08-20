package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Test

class BookIndexTest {

    // 三个块，长度分别为 5 / 3 / 4，全书共 12 字
    private val blocks = listOf(
        Paragraph("abcde"),
        Paragraph("fgh"),
        Paragraph("ijkl"),
    )
    private val index = BookIndex(blocks)

    @Test
    fun `totalChars sums all block lengths`() {
        assertEquals(12, index.totalChars)
    }

    @Test
    fun `globalOffset accumulates preceding blocks`() {
        assertEquals(0, index.globalOffset(Anchor(0, 0)))
        assertEquals(3, index.globalOffset(Anchor(0, 3)))
        assertEquals(5, index.globalOffset(Anchor(1, 0)))
        assertEquals(9, index.globalOffset(Anchor(2, 1)))
    }

    @Test
    fun `anchorAt is a right inverse of globalOffset`() {
        assertEquals(Anchor(0, 0), index.anchorAt(0))
        assertEquals(Anchor(0, 3), index.anchorAt(3))
        assertEquals(Anchor(1, 0), index.anchorAt(5))
        assertEquals(Anchor(2, 1), index.anchorAt(9))
    }

    @Test
    fun `anchorAt clamps out of range input`() {
        assertEquals(Anchor(0, 0), index.anchorAt(-100))
        assertEquals(Anchor(2, 4), index.anchorAt(999))
    }

    @Test
    fun `percent is char based`() {
        assertEquals(0f, index.percent(Anchor(0, 0)), 0.0001f)
        assertEquals(0.5f, index.percent(Anchor(1, 1)), 0.0001f)
        assertEquals(1f, index.percent(Anchor(2, 4)), 0.0001f)
    }

    @Test
    fun `empty book does not divide by zero`() {
        val empty = BookIndex(emptyList())
        assertEquals(0, empty.totalChars)
        assertEquals(0f, empty.percent(Anchor(0, 0)), 0.0001f)
        assertEquals(Anchor(0, 0), empty.anchorAt(10))
    }

    @Test
    fun `image blocks have zero length but still occupy an index`() {
        val withImage = BookIndex(listOf(Paragraph("ab"), ImageBlock("cover.jpg"), Paragraph("cd")))
        assertEquals(4, withImage.totalChars)
        assertEquals(2, withImage.globalOffset(Anchor(1, 0)))
        assertEquals(2, withImage.globalOffset(Anchor(2, 0)))
    }

    @Test
    fun `anchors compare in reading order`() {
        assertEquals(true, Anchor(0, 5) < Anchor(1, 0))
        assertEquals(true, Anchor(1, 2) < Anchor(1, 3))
        assertEquals(0, Anchor(2, 2).compareTo(Anchor(2, 2)))
    }

    @Test
    fun `chapterIndexOf finds the last chapter starting at or before the anchor`() {
        val chapters = listOf(
            Chapter("第一章", startBlock = 0),
            Chapter("第二章", startBlock = 2),
        )
        assertEquals(0, index.chapterIndexOf(Anchor(0, 0), chapters))
        assertEquals(0, index.chapterIndexOf(Anchor(1, 1), chapters))
        assertEquals(1, index.chapterIndexOf(Anchor(2, 0), chapters))
    }

    // ---- 修复轮 1：审查新增用例 ----

    /** Important-1：首块零长度（EPUB 封面图）时 anchorAt(0) 必须仍是 Anchor.START。 */
    @Test
    fun `anchorAt zero returns START even when the first block is zero length`() {
        val withCover = BookIndex(listOf(ImageBlock("cover.jpg"), Paragraph("ab")))
        assertEquals(Anchor.START, withCover.anchorAt(0))
        assertEquals(Anchor.START, withCover.anchorAt(-1))
    }

    /** Important-1：全零长度块的书（纯图册/漫画）不得把 0% 定位到书末。 */
    @Test
    fun `all zero length blocks still anchor at the start`() {
        val allImages = BookIndex(listOf(ImageBlock("p1.jpg"), ImageBlock("p2.jpg")))
        assertEquals(Anchor.START, allImages.anchorAt(0))
        assertEquals(Anchor.START, allImages.anchorAt(999))
        assertEquals(0, allImages.totalChars)
        assertEquals(0f, allImages.percent(Anchor.START), 0.0001f)
        assertEquals(0f, allImages.percent(Anchor(1, 0)), 0.0001f)
    }

    /** anchorAt 是 globalOffset 的右逆：globalOffset(anchorAt(g)) == g 对全部合法 g 成立。 */
    @Test
    fun `globalOffset of anchorAt is the identity for every valid offset`() {
        val mixed = BookIndex(
            listOf(Paragraph("ab"), ImageBlock("a.jpg"), ImageBlock("b.jpg"), Paragraph("cd")),
        )
        for (g in 0..mixed.totalChars) {
            assertEquals(g, mixed.globalOffset(mixed.anchorAt(g)))
        }
    }

    /**
     * Important-3：globalOffset 在每个块边界上都是多对一——即使一个零长度块都没有。
     * 前块末尾与后块开头的 globalOffset 相同，但它们是不同的位置。位置判等/排序必须用 compareTo。
     */
    @Test
    fun `globalOffset collides on block boundaries but anchors stay ordered`() {
        val two = BookIndex(listOf(Paragraph("abcde"), Paragraph("fgh")))
        assertEquals(two.globalOffset(Anchor(0, 5)), two.globalOffset(Anchor(1, 0)))
        assertEquals(true, Anchor(0, 5) < Anchor(1, 0))
        assertEquals(false, Anchor(0, 5) == Anchor(1, 0))
    }

    /** Minor-1：首章不从块 0 开始时，早于首章起点的锚点返回 0（与"位于第 0 章"不可区分）。 */
    @Test
    fun `chapterIndexOf returns zero for anchors before the first chapter start`() {
        val chapters = listOf(
            Chapter("第一章", startBlock = 3),
            Chapter("第二章", startBlock = 5),
        )
        assertEquals(0, index.chapterIndexOf(Anchor(0, 0), chapters))
        assertEquals(0, index.chapterIndexOf(Anchor(2, 0), chapters))
        assertEquals(0, index.chapterIndexOf(Anchor(3, 0), chapters))
        assertEquals(1, index.chapterIndexOf(Anchor(5, 0), chapters))
    }
}
