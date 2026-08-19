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
    fun `splits on unnumbered headings with bracket suffixes`() {
        // 「楔子（上）」在中文 TXT 里比「楔子·雪夜」更常见。左括号必须算分隔符。
        val paragraphs = listOf(
            "楔子（上）", "正文",
            "序章（一）", "正文",
            "尾声（完）", "正文",
            "后记（代序）", "正文",
            "番外（一）雪夜", "正文",
            "序章(一)", "正文",
            "楔子[上]", "正文",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(
            listOf("楔子（上）", "序章（一）", "尾声（完）", "后记（代序）", "番外（一）雪夜", "序章(一)", "楔子[上]"),
            chapters.map { it.title },
        )
        assertEquals(listOf(0, 2, 4, 6, 8, 10, 12), chapters.map { it.startBlock })
    }

    @Test
    fun `does not treat a sentence ending paragraph as a heading`() {
        // 无编号标题词都是常用词，分隔符规则挡不住「序言、」「前言：」这类正文开头。
        // 真实章节标题几乎不会以句号结尾，这道守卫对三条模式一律生效。
        val paragraphs = listOf(
            "序言、后记都写好了。",
            "前言：他这样说。",
            "尾声、高潮、结局。",
            "终章 已经不远了，他想。",
            "第三章 我还没写完呢。",
            "第两三节课后。",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(1, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
    }

    @Test
    fun `keeps chapter titles ending with question or exclamation marks`() {
        // 句末标点守卫刻意不收 ！？…：中文标题以问号/叹号/省略号结尾是真实写法，
        // 收进去会让整章从目录消失，而目录空洞比多一条假条目更糟（见 `两` 漏切的判断）。
        val paragraphs = listOf(
            "第三章 谁在敲门？", "正文",
            "第五章 快跑！", "正文",
            "第一章 未完待续……", "正文",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(
            listOf("第三章 谁在敲门？", "第五章 快跑！", "第一章 未完待续……"),
            chapters.map { it.title },
        )
    }

    @Test
    fun `keeps english headings ending with a period`() {
        // 同理，半角 `.` 不进句末标点守卫——`Chapter 1.` 是常见英文标题写法。
        val paragraphs = listOf("Chapter 1.", "body", "Chapter 2.", "body")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(listOf("Chapter 1.", "Chapter 2."), chapters.map { it.title })
    }

    @Test
    fun `does not treat body text containing 序言 as a heading`() {
        // 无编号标题词都是正文里的常用词。第二段以「序言」开头、够短、且**不以句末标点结尾**，
        // 三道通用守卫全部放行，只有"后缀必须由分隔符引出"这条规则能拦下它。
        // 结尾刻意不用句号：否则句末标点守卫会抢先拦截，这条用例就测不到分隔符规则了。
        val paragraphs = listOf(
            "他在序言里写道，这本书献给母亲。",
            "序言里写道，这本书是献给母亲的",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(1, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
    }

    @Test
    fun `does not treat a long paragraph starting with 第一章 as a heading`() {
        // 只违反长度守卫：以「第一章」开头（^ 锚点命中）、不以句末标点结尾（句末守卫放行），
        // 只剩 MAX_HEADING_LENGTH 能拦下它。结尾刻意不用句号，理由同上一条。
        val paragraphs = listOf(
            "第一章的内容其实是从这里才真正开始展开的，作者用了很长的篇幅来铺陈那个雪夜",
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
    fun `handles empty and blank paragraphs without crashing`() {
        // isHeading 里的 line.last() 只对非空串有意义。调用方传的是 raw.trim()，空段落和
        // 纯空白段都会 trim 成空串——这在 TXT 里很常见，不是构造出来的极端输入。
        // 判空一旦排到 last() 之后，这里抛的是 NoSuchElementException 而不是断言失败。
        val paragraphs = listOf("", "   ", "第一章 初见", "正文")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(listOf("第 1 节", "第一章 初见"), chapters.map { it.title })
        assertEquals(listOf(0, 2), chapters.map { it.startBlock })

        // 全是空白段时走 fallback 路径，同样不能崩。
        val blankOnly = ChapterSplitter.split(listOf("", "  "))
        assertEquals(listOf("第 1 节"), blankOnly.map { it.title })
    }

    @Test
    fun `empty input yields no chapters`() {
        assertEquals(emptyList<Chapter>(), ChapterSplitter.split(emptyList()))
    }

    // ---- 段内换行（标题与正文首行同段）-----------------------------------------

    /**
     * 中文网络小说 TXT 里非常主流的一种形态：**段间空行、标题与正文首行只隔单换行**。
     * `TxtParser` 的空行模式会把"标题 + 正文首行"切成**同一个段落**，段内留着 `\n`。
     *
     * 此前 [ChapterSplitter] 用整段去匹配，而 [HEADING_PATTERNS] 都以 `.*$` 收尾、`.`
     * 默认不跨 `\n`，于是**整段失配**——不是少切一两章，而是全书一章都切不出来，目录塌成
     * 一条 `第 1 节` 固定分节回退。M1 的验收标准之一是"目录切分合理"，这条是它的护栏。
     *
     * 修法是只用段落**首行**参与判定（块结构一字不动，排版层与硬折行文件都不受影响）。
     * 第二段刻意在标题后留了尾随空格，用来钉住首行必须 `trim`——否则 `Chapter.title`
     * 会带着看不见的空格进目录。
     */
    @Test
    fun `treats the first line of a paragraph as the heading`() {
        val paragraphs = listOf(
            "第一章 甲\n林冲提着花枪。",
            "第二章 乙  \n鲁智深倒拔垂杨柳。",
            "第三章 丙\n武松打虎。",
        )
        val chapters = ChapterSplitter.split(paragraphs)

        assertEquals(listOf("第一章 甲", "第二章 乙", "第三章 丙"), chapters.map { it.title })
        assertEquals(listOf(0, 1, 2), chapters.map { it.startBlock })
    }

    /**
     * 取首行不能削弱 `^` 锚点守卫：首行不以标题词开头，照样不是标题。
     * （单行版本见 `does not treat a short mid-paragraph mention of 第一章 as a heading`。）
     */
    @Test
    fun `anchor guard still holds for multi-line paragraphs`() {
        val paragraphs = listOf("他说第一章很好\n然后走了", "正文")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(1, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
    }

    /**
     * 取首行不能削弱句末标点守卫：判定对象变成首行，守卫也就作用在**首行末尾**。
     * 这里首行以 `。` 结尾，仍应被拦下。
     */
    @Test
    fun `sentence end guard still holds for multi-line paragraphs`() {
        val paragraphs = listOf("第三章 我还没写完呢。\n作者留言。", "正文")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(1, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
    }

    /** 取首行不能削弱长度守卫：首行本身就超长，仍应被拦下。 */
    @Test
    fun `length guard still holds for multi-line paragraphs`() {
        val paragraphs = listOf(
            "第一章的内容其实是从这里才真正开始展开的，作者用了很长的篇幅来铺陈那个雪夜\n（此处省略两千字）",
            "正文",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(1, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
    }

    /**
     * **已知局限，不是期望行为**——"取首行"引入的新误切形态，如实钉住。
     *
     * 硬折行的正文（每行二三十字、段内折行）若恰好满足三个条件，就会被误切成章节：
     * 首行以编号标题模式开头、首行 ≤ [MAX_HEADING_LENGTH]、且句子的句号落在**下一行**
     * （于是句末守卫抓不到）。修复前这种形态是被"整段失配"**顺带**挡住的——那不是守卫
     * 在起作用，只是多行本身让 `.*$` 匹配不上。
     *
     * 为什么接受这个交换：按本项目已确立的严重度排序（见 [SENTENCE_END_CHARS] 里对
     * `两` 漏切的判断），**目录空洞比多一条假条目更糟**。被修掉的 bug 是全书目录塌陷，
     * 新引入的是特定折行宽度下多一条假条目，方向明确有利。
     *
     * 真要收窄，正解是让 [TxtParser] 在分段阶段区分"段内硬折行"与"标题后换行"，
     * 而不是在这里加更多正则守卫。
     */
    @Test
    fun `KNOWN LIMITATION - hard-wrapped body text starting with a heading pattern is miscut`() {
        val paragraphs = listOf("第一章讲的是风雪山神庙\n的故事，读起来很有意思。", "正文")
        val chapters = ChapterSplitter.split(paragraphs)

        // 期望的本该是 1（只有 sentinel），实际是这一段被当成了标题。
        assertEquals(listOf("第一章讲的是风雪山神庙"), chapters.map { it.title })
    }
}
