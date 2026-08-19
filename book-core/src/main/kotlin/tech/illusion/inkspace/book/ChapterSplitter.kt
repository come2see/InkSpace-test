package tech.illusion.inkspace.book

/**
 * TXT 没有结构化目录，只能靠标题正则切分。
 *
 * 关键约束：标题必须**独占一段、足够短、且不是一个句子**。否则正文里出现"第一章"字样就会被
 * 误判成章节，在长篇小说里这种误切会产生几百个假章节，目录直接不可用。三道通用守卫
 * （`^` 锚点、[MAX_HEADING_LENGTH]、[SENTENCE_END_CHARS]）对**所有** [HEADING_PATTERNS]
 * 一视同仁，新增模式不得绕过——见 [isHeading]。
 *
 * **输出契约**：返回值按 [Chapter.startBlock] **严格升序**。[BookIndex.chapterIndexOf] 明确要求
 * 调用方保证章节有序且自身不做校验，本类是 `chapters` 的生产方之一，因此有序性由这里负责。
 */
object ChapterSplitter {

    private const val MAX_HEADING_LENGTH = 30

    /**
     * 句末标点守卫：候选段以这些字符结尾时一律不判为标题。
     *
     * 集合刻意**只收纯句末标点**。`！？…` 与半角 `.` 被排除，因为它们在真实标题里出现：
     * `第三章 谁在敲门？`、`第五章 快跑！`、`第一章 未完待续……`、`Chapter 1.` 都是常见写法，
     * 纳入会让这些章节整章从目录消失。按本项目已确立的严重度排序（见 Task 5 对 `两` 漏切的
     * 判断），**目录空洞比多一条假条目更糟**。而目前全部已知误切样本都以 `。` 结尾，收窄后
     * 拦截率不变。取舍由 ChapterSplitterTest 中
     * `keeps chapter titles ending with question or exclamation marks` 与
     * `keeps english headings ending with a period` 两条用例钉住。
     */
    private const val SENTENCE_END_CHARS = "。；;"

    /**
     * 无编号标题词表，长词在前（`序章` 必须排在 `序` 之前，否则可读性差，虽然回溯后结果相同）。
     * 这些词都可能作为普通词出现在正文里，所以下面第三条模式要求"整段就是该词"或
     * "该词 + 可选编号 + **显式分隔符** + 短后缀"，不允许裸后缀——`^序言.*$` 会把
     * "序言正文"、"序言里写道，……" 一类正文误切成章节。
     */
    private const val UNNUMBERED_WORDS =
        "番外篇|番外|楔子|引子|序章|序言|序|前言|后记|後記|尾声|尾聲|终章|終章"

    /** 编号标题里允许出现的数字字符。`两/兩` 覆盖网文高频的"第两百三十五章"；繁体形随 Big5 语料一并支持。 */
    private const val NUMERALS = "0-9零一二三四五六七八九十百千万两兩"

    /**
     * 无编号标题的后缀分隔符。含空白、间隔号、中英文冒号顿号句点、连接号，以及**左括号**
     * （`楔子（上）`、`序章(一)`、`楔子[上]` 是比 `楔子·雪夜` 更常见的写法）。右括号无需单列，
     * 由左括号引出后缀即可。
     */
    private const val SUFFIX_DELIMITERS = """\s　·:：、．.\-—－（(\[〔【"""

    private val HEADING_PATTERNS = listOf(
        // 编号标题：第X章/节/回/卷/篇
        Regex("""^第[$NUMERALS]+[章节回卷篇].*$"""),
        // 英文编号标题
        Regex("""^chapter\s+\d+.*$""", RegexOption.IGNORE_CASE),
        // 无编号标题：楔子/序章/番外/后记 一类。后缀必须由分隔符引出，见 UNNUMBERED_WORDS 说明。
        Regex("""^(?:$UNNUMBERED_WORDS)(?:[$NUMERALS]+)?(?:[$SUFFIX_DELIMITERS]+.*)?$"""),
    )

    fun split(paragraphs: List<String>, fallbackParagraphsPerSection: Int = 200): List<Chapter> {
        if (paragraphs.isEmpty()) return emptyList()

        // 单趟顺序扫描是升序契约的基础：index 严格递增且互不重复。
        // 若将来改成"按模式分多趟扫描再拼接"，产出的 startBlock 会乱序，
        // 静默破坏 BookIndex.chapterIndexOf 的前置条件。
        val found = mutableListOf<Chapter>()
        paragraphs.forEachIndexed { index, raw ->
            // 判定与标题文本都取**首行**，见 [firstLineOf]。两者用同一个值，不会各自漂移。
            val line = firstLineOf(raw)
            if (isHeading(line)) {
                found += Chapter(title = line, startBlock = index)
            }
        }

        if (found.isEmpty()) return fixedSections(paragraphs.size, fallbackParagraphsPerSection)

        // 首个标题之前的内容（序言等）必须归属某个章节，否则跳转到书首会落空。
        // 守卫 `!= 0` 同时保证不会出现两个 startBlock == 0 的条目（那会破坏"严格"升序）。
        if (found.first().startBlock != 0) {
            found.add(0, Chapter(title = "第 1 节", startBlock = 0))
        }
        return found
    }

    /**
     * 取段落的**首行**（两端 trim）。判定与 [Chapter.title] 都用它。
     *
     * **为什么必须取首行**：`TxtParser` 的空行模式按空行分段，因此"段间空行、标题与正文
     * 首行只隔单换行"这种中文网络小说 TXT 的主流形态，会让"标题 + 正文首行"落进**同一个
     * 段落**，段内留着 `\n`。而 [HEADING_PATTERNS] 都以 `.*$` 收尾，正则的 `.` 默认不跨
     * `\n`，用整段去 `matches` 会**整段失配**——后果不是少切一两章，而是全书一章都切不出来，
     * 目录塌成一条 `第 1 节` 固定分节回退。由 `treats the first line of a paragraph as the
     * heading` 与 TxtParserTest 的 `splits chapters when a heading shares its paragraph
     * with the first body line` 钉住。
     *
     * 修在这里而不是改分段逻辑，是刻意的：块结构一字不动，排版层与"段内硬折行"的文件
     * 都不受影响，只修目录。
     *
     * **trim 是承重的**：`substringBefore('\n')` 会留下标题后的尾随空格，不 trim 则
     * `Chapter.title` 带着看不见的空格进目录。由上述第一条用例的第二段（标题后有尾随空格）
     * 钉住。
     *
     * **代价**：见 `KNOWN LIMITATION - hard-wrapped body text starting with a heading
     * pattern is miscut`。硬折行正文若首行短、以编号标题模式开头、且句号落在下一行，
     * 会被误切。修复前这种形态是被"整段失配"顺带挡住的，不是守卫在起作用。按本项目已确立
     * 的严重度排序（目录空洞比多一条假条目更糟），这个交换方向有利。
     */
    private fun firstLineOf(raw: String): String = raw.trim().substringBefore('\n').trim()

    /**
     * 三道通用守卫在模式匹配**之前**统一施加，因此对所有 [HEADING_PATTERNS] 等效生效。
     *
     * **入参必须是单行**（由 [firstLineOf] 保证）。传入多行字符串时，`.*$` 不跨 `\n`，
     * 所有模式都会失配——那正是本类曾经的 bug，不要把多行值喂进来。
     * 新增模式时不要把守卫写进正则内部——那样会给后来者留下绕过的口子。
     *
     * **顺序约束（改动前必读）**：判空必须排在 `line.last()` **之前**。调用方传入的是
     * `firstLineOf(raw)`，空段落和纯空白段（TXT 里都很常见）都会 trim 成空串，此时 `last()` 会抛
     * `NoSuchElementException` 而不是返回 false——这是崩溃而非误判。把判空移到句末标点守卫
     * 之后、或把守卫内联回调用处的循环，都会静默重新引入这个崩溃面。该约束由
     * ChapterSplitterTest 中 `handles empty and blank paragraphs without crashing` 钉住。
     */
    private fun isHeading(line: String): Boolean {
        if (line.isEmpty() || line.length > MAX_HEADING_LENGTH) return false
        if (line.last() in SENTENCE_END_CHARS) return false
        return HEADING_PATTERNS.any { it.matches(line) }
    }

    private fun fixedSections(total: Int, perSection: Int): List<Chapter> {
        val size = perSection.coerceAtLeast(1)
        return (0 until total step size).mapIndexed { i, start ->
            Chapter(title = "第 ${i + 1} 节", startBlock = start)
        }
    }
}
