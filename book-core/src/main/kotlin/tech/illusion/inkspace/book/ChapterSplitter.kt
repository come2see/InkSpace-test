package tech.illusion.inkspace.book

/**
 * TXT 没有结构化目录，只能靠标题正则切分。
 *
 * 关键约束：标题必须**独占一段且足够短**。否则正文里出现"第一章"字样就会被误判成章节，
 * 在长篇小说里这种误切会产生几百个假章节，目录直接不可用。
 *
 * **输出契约**：返回值按 [Chapter.startBlock] **严格升序**。[BookIndex.chapterIndexOf] 明确要求
 * 调用方保证章节有序且自身不做校验，本类是 `chapters` 的生产方之一，因此有序性由这里负责。
 */
object ChapterSplitter {

    private const val MAX_HEADING_LENGTH = 30

    private val HEADING_PATTERNS = listOf(
        Regex("""^第[0-9零一二三四五六七八九十百千万]+[章节回卷篇].*$"""),
        Regex("""^chapter\s+\d+.*$""", RegexOption.IGNORE_CASE),
    )

    fun split(paragraphs: List<String>, fallbackParagraphsPerSection: Int = 200): List<Chapter> {
        if (paragraphs.isEmpty()) return emptyList()

        val found = mutableListOf<Chapter>()
        paragraphs.forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.length <= MAX_HEADING_LENGTH && HEADING_PATTERNS.any { it.matches(line) }) {
                found += Chapter(title = line, startBlock = index)
            }
        }

        if (found.isEmpty()) return fixedSections(paragraphs.size, fallbackParagraphsPerSection)

        // 首个标题之前的内容（序言等）必须归属某个章节，否则跳转到书首会落空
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
