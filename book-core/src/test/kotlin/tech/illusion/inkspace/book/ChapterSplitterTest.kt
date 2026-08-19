package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun `splits on 两 as a chapter numeral`() {
        // 「第两百…章」是网文高频写法。漏掉 `两` 会让 200~299 那一段整段漏切，
        // 目录出现一个大洞而其余章节正常，比完全切不出来更难排查。繁体 `兩` 同理。
        val paragraphs = listOf("第两百三十五章 决战", "正文", "第兩百三十六章 收场", "正文")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(2, chapters.size)
        assertEquals("第两百三十五章 决战", chapters[0].title)
        assertEquals("第兩百三十六章 收场", chapters[1].title)
        assertEquals(2, chapters[1].startBlock)
    }

    @Test
    fun `splits on unnumbered headings like 楔子 序章 番外 后记`() {
        val paragraphs = listOf(
            "楔子", "正文",
            "序章", "正文",
            "第一章 开始", "正文",
            "番外一·雪夜", "正文",
            "后记", "正文",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(
            listOf("楔子", "序章", "第一章 开始", "番外一·雪夜", "后记"),
            chapters.map { it.title },
        )
        assertEquals(listOf(0, 2, 4, 6, 8), chapters.map { it.startBlock })
    }

    @Test
    fun `does not treat body text containing 序言 as a heading`() {
        // 无编号标题词都是正文里的常用词。第二段以「序言」开头且很短，两道通用守卫都放行，
        // 只有"后缀必须由分隔符引出"这条规则能拦下它。
        val paragraphs = listOf(
            "他在序言里写道，这本书献给母亲。",
            "序言里写道，这本书是献给母亲的。",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(1, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
    }

    @Test
    fun `does not treat a long paragraph starting with 第一章 as a heading`() {
        // 只违反长度守卫：以「第一章」开头，^ 锚点会命中，靠 MAX_HEADING_LENGTH 拦下。
        val paragraphs = listOf(
            "第一章的内容其实是从这里才真正开始展开的，作者用了很长的篇幅来铺陈那个雪夜。",
            "正文",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(1, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
    }

    @Test
    fun `does not treat a short mid-paragraph mention of 第一章 as a heading`() {
        // 只违反独占一段守卫：远短于 MAX_HEADING_LENGTH，长度守卫放行，靠 ^ 锚点拦下。
        val paragraphs = listOf("他说第一章很好", "正文")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(1, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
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
    fun `chapters are strictly ascending by startBlock`() {
        // BookIndex.chapterIndexOf 要求 chapters 按 startBlock 升序且自身不校验，
        // ChapterSplitter 是生产方之一，有序性责任在这里。这条同时覆盖多种标题模式混排
        // 与序言 sentinel 插入——"按模式分多趟扫描再拼接"会在这里露馅。
        val paragraphs = listOf(
            "作者的话", "序章", "正文", "第一章 开始", "正文", "第二章 继续", "番外一·雪夜", "正文",
        )
        val starts = ChapterSplitter.split(paragraphs).map { it.startBlock }
        assertTrue("用例应产出多个章节，实际 $starts", starts.size >= 4)
        assertEquals("序言 sentinel 必须落在 0", 0, starts.first())
        assertTrue(
            "startBlock 必须严格升序，实际 $starts",
            starts.zipWithNext().all { (a, b) -> a < b },
        )
    }

    @Test
    fun `empty input yields no chapters`() {
        assertEquals(emptyList<Chapter>(), ChapterSplitter.split(emptyList()))
    }
}
