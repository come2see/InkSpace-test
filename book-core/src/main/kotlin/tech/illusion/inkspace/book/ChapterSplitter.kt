package tech.illusion.inkspace.book

/**
 * TXT 没有结构化目录，只能靠标题正则切分。
 *
 * 关键约束：标题必须**独占一段且足够短**。否则正文里出现"第一章"字样就会被误判成章节，
 * 在长篇小说里这种误切会产生几百个假章节，目录直接不可用。两道守卫（`^` 锚点 +
 * [MAX_HEADING_LENGTH]）对**所有** [HEADING_PATTERNS] 一视同仁，新增模式不得绕过。
 *
 * **输出契约**：返回值按 [Chapter.startBlock] **严格升序**。[BookIndex.chapterIndexOf] 明确要求
 * 调用方保证章节有序且自身不做校验，本类是 `chapters` 的生产方之一，因此有序性由这里负责。
 */
object ChapterSplitter {

    private const val MAX_HEADING_LENGTH = 30

    /**
     * 无编号标题词表，长词在前（`序章` 必须排在 `序` 之前，否则可读性差，虽然回溯后结果相同）。
     * 这些词都可能作为普通词出现在正文里，所以 [UNNUMBERED_HEADING] 要求"整段就是该词"或
     * "该词 + 可选编号 + **显式分隔符** + 短后缀"，不允许裸后缀——`^序言.*$` 会把
     * "序言正文"、"序言里写道，……" 一类正文误切成章节。
     */
    private const val UNNUMBERED_WORDS =
        "番外篇|番外|楔子|引子|序章|序言|序|前言|后记|後記|尾声|尾聲|终章|終章"

    /** 编号标题里允许出现的数字字符。`两/兩` 覆盖网文高频的"第两百三十五章"；繁体形随 Big5 语料一并支持。 */
    private const val NUMERALS = "0-9零一二三四五六七八九十百千万两兩"

    private val HEADING_PATTERNS = listOf(
        // 编号标题：第X章/节/回/卷/篇
        Regex("""^第[$NUMERALS]+[章节回卷篇].*$"""),
        // 英文编号标题
        Regex("""^chapter\s+\d+.*$""", RegexOption.IGNORE_CASE),
        // 无编号标题：楔子/序章/番外/后记 一类。后缀必须由分隔符引出，见 UNNUMBERED_WORDS 说明。
        Regex("""^(?:$UNNUMBERED_WORDS)(?:[$NUMERALS]+)?(?:[\s　·:：、．.\-—－]+.*)?$"""),
    )

    fun split(paragraphs: List<String>, fallbackParagraphsPerSection: Int = 200): List<Chapter> {
        if (paragraphs.isEmpty()) return emptyList()

        // 单趟顺序扫描是升序契约的基础：index 严格递增且互不重复。
        // 若将来改成"按模式分多趟扫描再拼接"，产出的 startBlock 会乱序，
        // 静默破坏 BookIndex.chapterIndexOf 的前置条件。
        val found = mutableListOf<Chapter>()
        paragraphs.forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.length <= MAX_HEADING_LENGTH && HEADING_PATTERNS.any { it.matches(line) }) {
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

    private fun fixedSections(total: Int, perSection: Int): List<Chapter> {
        val size = perSection.coerceAtLeast(1)
        return (0 until total step size).mapIndexed { i, start ->
            Chapter(title = "第 ${i + 1} 节", startBlock = start)
        }
    }
}
