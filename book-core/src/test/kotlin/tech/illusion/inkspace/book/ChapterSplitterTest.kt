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

    /**
     * 上一条注入了 `perSection = 100`，所以**默认值 200 此前无人看管**。而
     * [ChapterSplitter.firstLineOf] 与两条 Critical-2 用例的 KDoc 现在按
     * `ceil(段数 / 200)` 描述"切不出章时目录会变成什么样"——那句话要成立，默认值就得钉住。
     *
     * 顺带把"塌成**一条** `第 1 节`"这个旧说法证伪：450 段得到 **3 条**，
     * 而不是 1 条。1824 段的真实小说按同一公式是 10 条。
     */
    @Test
    fun `the default fallback section size is 200 paragraphs`() {
        val chapters = ChapterSplitter.split(List(450) { "正文$it" })

        assertEquals(3, chapters.size)
        assertEquals(listOf("第 1 节", "第 2 节", "第 3 节"), chapters.map { it.title })
        assertEquals(listOf(0, 200, 400), chapters.map { it.startBlock })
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
     * 默认不跨 `\n`，于是**整段失配**——不是少切一两章，而是全书一章都切不出来，目录退化成
     * `ceil(段数 / 200)` 条 `第 N 节` 的固定分节回退。M1 的验收标准之一是"目录切分合理"，
     * 这条是它的护栏。
     *
     * ⚠️ 这段早先写的是"塌成**一条** `第 1 节`"——**那只在 ≤200 段的书上成立**，也就是本文件
     * 全部夹具的规模，1824 段的真实小说会得到 10 条。措辞已按块数给公式，见
     * [ChapterSplitter.firstLineOf] 的 KDoc。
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
     * **已知局限，不是期望行为**——"取首行"把三道守卫的作用域从"段"收窄到"首行"，
     * 丢掉的那块覆盖在这里如实钉住。
     *
     * 误切条件是：首行以某条 [HEADING_PATTERNS] 开头、首行 ≤ [MAX_HEADING_LENGTH]、
     * 且**首行末字不在** [SENTENCE_END_CHARS] 里。注意第三条——它不是"句号落在下一行"：
     * 硬折行断在**逗号**处（下面第二组）一样误切，而断在逗号或无标点处比断在句号处常见得多。
     * 中英文模式**都**中招（下面第三组）。
     *
     * **不要照抄一句被推翻的旧理由**：这一段早期写着"修复前是被整段失配顺带挡住的，
     * 不是守卫在起作用"。实测推翻——第一组 fixture 整段 24 字、末字 `。`，修复前**先短路
     * 在设计好的段级句末守卫上，正则根本没被求值**。完整论证见 `ChapterSplitter.firstLineOf`
     * 的 KDoc。
     *
     * 为什么仍然接受这个交换：按本项目已确立的严重度排序（见 [SENTENCE_END_CHARS] 里对
     * `两` 漏切的判断），**目录空洞比多一条假条目更糟**。被修掉的是全书目录塌陷，代价是
     * "首行恰好以标题模式开头"这个稀有前提下多几条假条目。
     *
     * 真要收窄，正解是让 `TxtParser` 在分段阶段区分"段内硬折行"与"标题后换行"，
     * 而不是在这里加更多正则守卫。
     */
    @Test
    fun `KNOWN LIMITATION - hard-wrapped body text starting with a heading pattern is miscut`() {
        // 一、折在无标点处：整段末字是 `。`，修复前由段级句末守卫拦下
        assertEquals(
            listOf("第一章讲的是风雪山神庙"),
            ChapterSplitter.split(listOf("第一章讲的是风雪山神庙\n的故事，读起来很有意思。", "正文"))
                .map { it.title },
        )

        // 二、折在逗号处：首行末字 `，` 不在句末守卫集合里，同样误切。
        //     这才是硬折行的常见形态——真实条件是"首行末字不是句末标点"。
        assertEquals(
            listOf("第一章讲的是风雪山神庙，"),
            ChapterSplitter.split(listOf("第一章讲的是风雪山神庙，\n的故事。", "正文")).map { it.title },
        )

        // 三、英文编号模式同样受影响，不只是中文。
        assertEquals(
            listOf("Chapter 1 was the best of"),
            ChapterSplitter.split(listOf("Chapter 1 was the best of\ntimes, it was the worst.", "body"))
                .map { it.title },
        )
    }

    /**
     * **已知局限：标题不在段落首行则永久不可见。** 这是"只看首行"的**结构性上界**，
     * 不是可以靠加守卫补上的漏洞——将来在 [ChapterSplitter] 里加多少模式都不会覆盖它。
     * 修复前同样漏切（整段失配），不是取首行引入的回归，但取首行把它固化成了设计约束。
     *
     * 正解在**分段阶段**：让 `TxtParser` 区分"段内硬折行"与"标题后换行"。
     */
    @Test
    fun `KNOWN LIMITATION - a heading that is not on the first line is never seen`() {
        val chapters = ChapterSplitter.split(listOf("上一章完\n第二章 乙", "正文"))

        // 一条 sentinel 都没有：没找到任何标题 → 走固定分节回退。
        assertEquals(listOf("第 1 节"), chapters.map { it.title })
        assertEquals(listOf(0), chapters.map { it.startBlock })
    }

    /**
     * **已知局限：[MAX_HEADING_LENGTH] 的段级覆盖也随取首行一起丢了**——丢的不止句末守卫一处。
     *
     * 这一例本身是**期望行为**（标题后紧跟一大段正文，理应切出章节），列在这里是为了把
     * "覆盖面缩了哪些"记全：整段 506 字远超 30，修复前长度守卫会拦下整段，修复后按首行判定即通过。
     */
    @Test
    fun `length guard no longer applies to the whole paragraph`() {
        val longBody = "正".repeat(500)
        val chapters = ChapterSplitter.split(listOf("第一章 甲\n$longBody", "正文"))

        assertEquals(listOf("第一章 甲"), chapters.map { it.title })
    }

    /**
     * 「集」是网文常见的卷级标记，与「第N章」在同一份平面文本里交替出现（真实语料实测：43 条
     * 位于 block 首行的卷标记，加入前识别 0 条）。
     *
     * 第二组刻意**不带分隔符**：真实语料里存在把卷名与首章名直接连写的合法卷标记
     * （形如 `第四十七集<卷名>第三百二十三章<章名>`）。所以"要求「集」后必须跟分隔符"这种
     * 用来压低误切风险的收窄办法**不能用**——它会造成真实漏切。这一组就是看管这条结论的。
     */
    @Test
    fun `splits on 第N集 volume headings`() {
        val paragraphs = listOf(
            "第一集 甲卷",
            "正文",
            "第四十七集乙卷第三百二十三章 丙",
            "正文",
        )

        assertEquals(
            "卷标记未被识别 ⇒ 整本书退化成固定分节的「第 N 节」",
            listOf("第一集 甲卷", "第四十七集乙卷第三百二十三章 丙"),
            ChapterSplitter.split(paragraphs).map { it.title },
        )
    }

    /**
     * 卷标记的长度额度是 `2 × MAX_HEADING_LENGTH`（见
     * [ChapterSplitter.MAX_VOLUME_HEADING_LENGTH] 的 KDoc：60 是判断值，不是从实测的 31/32
     * 拟合出来的）。这条用例把三个方向一起钉住：
     *
     * 1. 32 字的卷标记要放行——实测被 30 字上限拒掉的 3 条就是 31/32 字；
     * 2. 同长的**章**标记仍要被拒——豁免不得漏给 `章/节/回/卷/篇`，那五个没有裁决支撑；
     * 3. 卷标记的额度是有限的 60，不是无穷——60 放行、61 拒掉。
     */
    @Test
    fun `volume headings get a longer length allowance than chapter headings`() {
        val volume32 = "第四十七集" + "甲".repeat(27)
        val chapter32 = "第四十七章" + "甲".repeat(27)
        val volume60 = "第四十七集" + "甲".repeat(55)
        val volume61 = "第四十七集" + "甲".repeat(56)

        assertEquals(
            "32 字的卷标记应由豁免额度放行（实测被 30 字上限拒掉的真实卷标记就是 31/32 字）",
            listOf(volume32),
            ChapterSplitter.split(listOf(volume32, "正文")).map { it.title },
        )
        assertEquals(
            "豁免只给卷标记：同样 32 字的「第N章」仍应被 30 字上限拒掉，退回固定分节",
            listOf("第 1 节"),
            ChapterSplitter.split(listOf(chapter32, "正文")).map { it.title },
        )
        assertEquals(
            "卷标记额度的上边界：恰好 60 字应当放行",
            listOf(volume60),
            ChapterSplitter.split(listOf(volume60, "正文")).map { it.title },
        )
        assertEquals(
            "卷标记的额度是 60 而不是无穷：61 字应当被拒，退回固定分节",
            listOf("第 1 节"),
            ChapterSplitter.split(listOf(volume61, "正文")).map { it.title },
        )
    }

    /**
     * **已知局限，不是期望行为**——把「集」加进编号模式（为了认下 43 条真实卷标记）的代价：
     * `第[数字]+集` 会命中「第二集团军……」这类正文短句，把它误切成卷标记。落进
     * `KNOWN LIMITATION - hard-wrapped body text starting with a heading pattern is miscut`
     * 的同一个家族：**宽松边界必须有测试看管**。
     *
     * ⚠️ **真实语料里没有这个形状的正文，所以这份风险是"未测量"，不是"零"。** 这条用例是本项目
     * 目前对它唯一的度量——它测的是"行为如此"，不是"样本如此"。
     *
     * 第二组把**豁免自身**的代价也钉住：45 字的同形正文在 30 字额度下会被长度守卫拦住，是
     * [ChapterSplitter.MAX_VOLUME_HEADING_LENGTH] 把误切窗口从 30 扩到 60 才放它进来的。
     * 也就是说豁免**放宽的正是新引入风险的那个模式**，方向上是逆的（裁决已认），代价在这里可见。
     */
    @Test
    fun `KNOWN LIMITATION - body text starting with 第N集 is miscut as a volume heading`() {
        assertEquals(
            "已知边界：「第二集团军…」这类正文被误切成卷标记",
            listOf("第二集团军在拂晓时分发起了突击"),
            ChapterSplitter.split(listOf("第二集团军在拂晓时分发起了突击", "正文")).map { it.title },
        )

        val body45 = "第二集团军" + "甲".repeat(40)
        assertEquals(
            "已知边界：45 字的同形正文只有在卷标记的 60 字额度下才会被误切（30 字额度会拦住它）",
            listOf(body45),
            ChapterSplitter.split(listOf(body45, "正文")).map { it.title },
        )
    }
}
