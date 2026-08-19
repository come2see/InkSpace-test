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
    fun `anchorAt is the inverse of globalOffset`() {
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
}
