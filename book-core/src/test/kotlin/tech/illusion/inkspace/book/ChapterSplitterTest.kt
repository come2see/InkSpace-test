package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterSplitterTest {

    @Test
    fun `splits on chinese numeral chapter headings`() {
        val paragraphs = listOf(
            "第一章 初见",
            "正文正文正文",
            "第二章 重逢",
            "正文正文",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(2, chapters.size)
        assertEquals("第一章 初见", chapters[0].title)
        assertEquals(0, chapters[0].startBlock)
        assertEquals("第二章 重逢", chapters[1].title)
        assertEquals(2, chapters[1].startBlock)
    }

    @Test
    fun `splits on arabic numeral chapter headings`() {
        val paragraphs = listOf("第1章 开端", "正文", "第12章 终局", "正文")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(2, chapters.size)
        assertEquals(2, chapters[1].startBlock)
    }

    @Test
    fun `splits on 节 回 卷 headings`() {
        val paragraphs = listOf("第一卷 少年", "正文", "第三回 遇险", "正文", "第二节 小结", "正文")
        assertEquals(3, ChapterSplitter.split(paragraphs).size)
    }

    @Test
    fun `splits on english chapter headings`() {
        val paragraphs = listOf("Chapter 1", "body", "CHAPTER 27", "body")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(2, chapters.size)
        assertEquals("CHAPTER 27", chapters[1].title)
    }

    @Test
    fun `does not treat a long paragraph mentioning 第一章 as a heading`() {
        // 章节标题必须独占一段且足够短，否则正文里提到"第一章"就会被误切
        val paragraphs = listOf(
            "他翻开书，第一章 讲的是风雪山神庙的故事，读起来很有意思，于是他继续往下读了很久很久。",
            "正文",
        )
        assertEquals(1, ChapterSplitter.split(paragraphs).size)
        assertEquals("第 1 节", ChapterSplitter.split(paragraphs)[0].title)
    }

    @Test
    fun `falls back to fixed size sections when no headings found`() {
        val paragraphs = List(250) { "正文$it" }
        val chapters = ChapterSplitter.split(paragraphs, fallbackParagraphsPerSection = 100)
        assertEquals(3, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
        assertEquals(0, chapters[0].startBlock)
        assertEquals(100, chapters[1].startBlock)
        assertEquals(200, chapters[2].startBlock)
    }

    @Test
    fun `first chapter starts at block zero even if heading appears later`() {
        // 开头有序言但没有章节标题时，第 0 块必须属于某个章节，否则跳转会落空
        val paragraphs = listOf("序言正文", "第一章 开始", "正文")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(0, chapters.first().startBlock)
        assertEquals(2, chapters.size)
    }

    @Test
    fun `empty input yields no chapters`() {
        assertEquals(emptyList<Chapter>(), ChapterSplitter.split(emptyList()))
    }
}
