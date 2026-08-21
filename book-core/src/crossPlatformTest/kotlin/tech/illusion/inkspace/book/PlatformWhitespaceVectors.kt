package tech.illusion.inkspace.book

/**
 * **双平台一致性向量。同一份输入、同一份期望值，由 JVM 单测与设备 instrumented 测试各断一次。**
 *
 * ## 为什么这个文件在一个奇怪的目录里
 *
 * 它位于 `book-core/src/crossPlatformTest/kotlin`，**同时**被两个源集编译：
 *
 * - `:book-core` 的 `test`（纯 JVM）——见 `book-core/build.gradle.kts` 里的 `srcDir`；
 * - `:book-android` 的 `androidTest`（真机 / 模拟器）——见 `book-android/build.gradle.kts`
 *   里指向 `../book-core/src/crossPlatformTest/kotlin` 的 `srcDir`。
 *
 * **共享而不是复制两份，是承重的。** 这些向量的全部价值在于"两边断的是同一个期望值"；一旦复制
 * 成两份，改了一侧、另一侧照旧全绿，两套测试就会各自绿在**不同的坐标系**上——而那正是本轮要
 * 消灭的那个失败形态（见 [REGEX_WHITESPACE_CODE_POINTS] 的 KDoc 与
 * `docs/engineering/verification-methodology.md` 里"平台语义分歧"那一节）。谁要把它挪回某一侧的
 * 源码树，请先说明如何保证两边不漂移。
 *
 * ## 为什么每个用例前面都塞了一个真空行
 *
 * [ParagraphCase.text] 一律以 `"甲" + LF + LF + "乙" + ...` 开头，不是为了好看。
 * `TxtParser.splitParagraphs` 在两种分段模式之间选，于是 `"甲 LF <某个空白> LF 乙"` 这种最自然的
 * 小夹具**测不出任何东西**——
 *
 * - 该空白算空白 ⇒ 走空行模式 ⇒ 切出 `[甲, 乙]`；
 * - 该空白不算空白 ⇒ 这份输入一个空行都没有 ⇒ 走逐行模式 ⇒ `trim()` 把那行清空并 filter 掉
 *   ⇒ 还是 `[甲, 乙]`。
 *
 * 两条路殊途同归，夹具全绿。**这就是 106 条 JVM 单测漏掉 U+3000 分歧的机理**：小夹具两条路
 * 同一个结果，而 5.9MB 真实语料落在空行模式里。前置那个真空行把整个用例钉在空行模式上
 * （它自己就贡献了足够的空行占比），差异才观测得到。改这些向量时**不要**把它删掉。
 *
 * ⚠️ 这一段早先写的机制是"空行模式只切出 1 段时改为按行分段"，那是**旧判据**，已被
 * `SYSTEMATIC_BLANK_LINE_RATIO`（空行占比）取代——结论没变，理由换了。新判据下多了一种
 * 观测得到的差异：一个空白字符的归属可以**翻转整篇的分段模式**（而不只是挪动一个块边界），
 * 见 `paragraphCases` 最后那条向量。
 */
object PlatformWhitespaceVectors {

    /** LF。写成常量是为了让下面的向量里没有肉眼不可见的字符。 */
    private const val LF = "\n"

    /** 一个段落切分向量。 */
    class ParagraphCase(
        val name: String,
        val text: String,
        val expectedBlocks: List<String>,
    )

    /** 一个 `Char.isWhitespace()` 向量——`String.trim()` 走的就是它。 */
    class TrimCase(val codePoint: Int, val isWhitespace: Boolean)

    /** 一个章节标题向量，走 [ChapterSplitter.split] 这个 public API。 */
    class HeadingCase(
        val name: String,
        val paragraph: String,
        val expectedTitles: List<String>,
    )

    private fun cp(value: Int): String = value.toChar().toString()

    /**
     * 把一个"孤立字符行"包装成一个**一定落在空行模式**的输入，见类 KDoc。
     *
     * 该字符算空白 ⇒ `[甲, 乙, 丙]`；不算 ⇒ `[甲, "乙 LF <字符> LF 丙"]`。
     */
    private fun isolatedLine(filler: String): String =
        "甲" + LF + LF + "乙" + LF + filler + LF + "丙"

    private fun splits(): List<String> = listOf("甲", "乙", "丙")

    private fun doesNotSplit(filler: String): List<String> =
        listOf("甲", "乙" + LF + filler + LF + "丙")

    /**
     * 段落切分向量。
     *
     * 前两条是这轮修复的核心：**U+3000 必须切、U+00A0 必须不切**。这个组合是一个
     * "双向"哨兵——谁把字符类改回 `\s`，**两个平台都会红，而且红的是不同的那一条**：
     * JVM 的 `\s` 不认 U+3000（第 1 条红），Android 的 `\s` 认 U+00A0（第 2 条红）。
     */
    val paragraphCases: List<ParagraphCase> = listOf(
        ParagraphCase(
            name = "一行只有全角空格 U+3000：算空行（中文网文里这就是视觉空行）",
            text = isolatedLine(cp(0x3000)),
            expectedBlocks = splits(),
        ),
        ParagraphCase(
            name = "一行只有不换行空格 U+00A0：不算空行（它的语义就是'不要在这里断'）",
            text = isolatedLine(cp(0x00A0)),
            expectedBlocks = doesNotSplit(cp(0x00A0)),
        ),
        ParagraphCase(
            name = "一行只有 U+2007 FIGURE SPACE：不算空行（同为不换行空格）",
            text = isolatedLine(cp(0x2007)),
            expectedBlocks = doesNotSplit(cp(0x2007)),
        ),
        ParagraphCase(
            name = "一行只有 U+202F 窄不换行空格：不算空行",
            text = isolatedLine(cp(0x202F)),
            expectedBlocks = doesNotSplit(cp(0x202F)),
        ),
        ParagraphCase(
            name = "一行只有 U+2028 LINE SEPARATOR：刻意不支持（管线只归一 CRLF/CR）",
            text = isolatedLine(cp(0x2028)),
            expectedBlocks = doesNotSplit(cp(0x2028)),
        ),
        ParagraphCase(
            name = "一行只有 U+001F 单元分隔符：不算空行（控制码，不渲染成空白）",
            text = isolatedLine(cp(0x001F)),
            expectedBlocks = doesNotSplit(cp(0x001F)),
        ),
        ParagraphCase(
            name = "一行只有 U+200B 零宽空格：不算空行，且活过 trim",
            text = isolatedLine(cp(0x200B)),
            expectedBlocks = doesNotSplit(cp(0x200B)),
        ),
        ParagraphCase(
            name = "一行只有 NUL：不算空行，且活过 trim（sniff 必要性那条论证压在这上面）",
            text = isolatedLine(cp(0x0000)),
            expectedBlocks = doesNotSplit(cp(0x0000)),
        ),
        ParagraphCase(
            name = "一行只有 U+2003 EM SPACE：算空行",
            text = isolatedLine(cp(0x2003)),
            expectedBlocks = splits(),
        ),
        ParagraphCase(
            name = "半角空格 + TAB + 全角空格混排的一行：算空行",
            text = isolatedLine(" \t" + cp(0x3000) + " "),
            expectedBlocks = splits(),
        ),
        ParagraphCase(
            name = "全角空格紧贴正文时不参与分段，但被 trim 剥掉（这是 trim 口径，不是字符类口径）",
            text = "甲" + LF + LF + cp(0x3000) + "乙" + cp(0x3000),
            expectedBlocks = listOf("甲", "乙"),
        ),
        ParagraphCase(
            name = "不换行空格紧贴正文时也被 trim 剥掉（trim 收它，字符类不收——两套口径故意不同）",
            text = "甲" + LF + LF + cp(0x00A0) + "乙" + cp(0x00A0),
            expectedBlocks = listOf("甲", "乙"),
        ),
        // 这一条**刻意没有**前置真空行：它验的不是块边界，而是"一个空白字符的归属会翻转整篇的
        // 分段模式"。全篇唯一的候选空行就是那行全角空格（5 行 / 1 空行 = 20%）：
        //   算空白 ⇒ 占比 20% ⇒ 空行模式 ⇒ 段内硬换行留在段落里，2 块；
        //   不算   ⇒ 占比  0% ⇒ 逐行模式 ⇒ 每个硬换行各成一段，4 块。
        // 这是 SYSTEMATIC_BLANK_LINE_RATIO 带来的**新的**爆炸半径：旧判据下一个空白字符最多挪动
        // 一个块边界，新判据下它能改变整本书的切法。段内硬换行是承重的——没有它，两条路又会
        // 殊途同归（逐行模式下那行空格会被 trim + filter 掉，结果同样是 [甲, 乙]）。
        ParagraphCase(
            name = "全篇唯一的空行是一行全角空格：它的归属翻转整篇的分段模式",
            text = "甲一" + LF + "甲二" + LF + cp(0x3000) + LF + "乙一" + LF + "乙二",
            expectedBlocks = listOf("甲一" + LF + "甲二", "乙一" + LF + "乙二"),
        ),
    )

    /**
     * `Char.isWhitespace()` 向量。期望值 = `Character.isWhitespace(c) || Character.isSpaceChar(c)`
     * （Kotlin/JVM 的实现就是这两项**或**起来，所以三个不换行空格在这里是 `true`，尽管
     * `Character.isWhitespace` 单独对它们返回 `false`）。
     *
     * 这一支理论上两平台同源（都是 Unicode 字符数据），但本项目的规矩是**实测而不是假设**，
     * 所以照样两边各断一次。
     */
    val trimCases: List<TrimCase> = listOf(
        TrimCase(0x0000, false), // NUL —— 承重：sniff 必要性那条论证要求它活过 trim
        TrimCase(0x0009, true),
        TrimCase(0x000A, true),
        TrimCase(0x000B, true),
        TrimCase(0x000C, true),
        TrimCase(0x000D, true),
        TrimCase(0x001C, true),
        TrimCase(0x001F, true),
        TrimCase(0x0020, true),
        TrimCase(0x0085, false), // NEL：isWhitespace 与 isSpaceChar 都不认
        TrimCase(0x00A0, true), // 不换行空格：isSpaceChar 认它
        TrimCase(0x1680, true),
        TrimCase(0x2000, true),
        TrimCase(0x2003, true),
        TrimCase(0x2007, true),
        TrimCase(0x2009, true),
        TrimCase(0x200A, true),
        TrimCase(0x200B, false), // 零宽空格：两边都不认
        TrimCase(0x2028, true),
        TrimCase(0x2029, true),
        TrimCase(0x202F, true),
        TrimCase(0x205F, true),
        TrimCase(0x3000, true),
        TrimCase(0xFEFF, false),
    )

    /**
     * 章节标题向量。走 [ChapterSplitter.split]，覆盖 `SUFFIX_DELIMITERS` 里那处 `\s` 与英文
     * 模式里那处 `\d`。
     *
     * 非标题段落会退化成 [ChapterSplitter] 的固定分节，1 段书恰好是一条 `第 1 节`——期望值里
     * 的那个字符串就是它，不是笔误。
     */
    val headingCases: List<HeadingCase> = listOf(
        HeadingCase(
            name = "楔子 + 全角空格 + 后缀：是标题",
            paragraph = "楔子" + cp(0x3000) + "上",
            expectedTitles = listOf("楔子" + cp(0x3000) + "上"),
        ),
        HeadingCase(
            name = "楔子 + 半角空格 + 后缀：是标题",
            paragraph = "楔子 上",
            expectedTitles = listOf("楔子 上"),
        ),
        HeadingCase(
            name = "楔子 + 不换行空格 + 后缀：不是标题（设备上的 \\s 会误收它）",
            paragraph = "楔子" + cp(0x00A0) + "上",
            expectedTitles = listOf("第 1 节"),
        ),
        HeadingCase(
            name = "Chapter + 半角空格 + ASCII 数字：是标题",
            paragraph = "Chapter 12",
            expectedTitles = listOf("Chapter 12"),
        ),
        HeadingCase(
            name = "Chapter + 全角数字：不是标题（设备上的 \\d 等于 \\p{Nd}，会误收它）",
            paragraph = "Chapter " + cp(0xFF11),
            expectedTitles = listOf("第 1 节"),
        ),
        HeadingCase(
            name = "Chapter + 不换行空格 + 数字：不是标题",
            paragraph = "Chapter" + cp(0x00A0) + "1",
            expectedTitles = listOf("第 1 节"),
        ),
    )
}
