package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import java.io.File
import java.util.Locale

/**
 * [PlatformWhitespaceVectors] 的断言体。**逻辑也共享**，不只是数据共享。
 *
 * 两侧的测试类（`PlatformWhitespaceContractTest` / `PlatformWhitespaceInstrumentedTest`）都只是
 * 薄壳：提供一个建临时文件的工厂，然后调用这里的三个 `check*`。这样"同输入、同期望"是
 * **结构性**保证的——不是靠两边的作者记得抄一样的断言。
 *
 * 只用 public API（[TxtParser]、[ChapterSplitter]）。**不能**碰 `internal` 的
 * `REGEX_WHITESPACE_CLASS`：本文件也被 `:book-android` 的 androidTest 编译，跨模块看不见
 * `internal`。这不是遗憾——通过公开行为验证比读一眼常量更有力。
 */
object PlatformWhitespaceChecks {

    /**
     * 段落切分：[PlatformWhitespaceVectors.paragraphCases] 逐条比对整个 block 列表。
     *
     * @param newTxtFile 建一个内容为给定字节的临时 `.txt`。两侧各自实现（JVM 用
     *   `TemporaryFolder`，设备上用 `cacheDir`）。
     */
    fun checkParagraphSplitting(newTxtFile: (String, ByteArray) -> File) {
        // BOM 前缀是刻意的：CharsetDetector 对这些几十字节的短片段并不稳定，而本组用例要验的
        // 是分段、不是编码探测。TxtParser.parse 会 removePrefix 掉这个 BOM。
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val parser = TxtParser()
        PlatformWhitespaceVectors.paragraphCases.forEachIndexed { i, case ->
            val file = newTxtFile("ws-$i.txt", bom + case.text.toByteArray(Charsets.UTF_8))
            val actual = parser.parse(file).blocks.map { (it as Paragraph).text }
            assertEquals(
                "段落切分向量 #$i「${case.name}」：期望 ${describe(case.expectedBlocks)}，" +
                    "实际 ${describe(actual)}",
                case.expectedBlocks,
                actual,
            )
        }
    }

    /** `Char.isWhitespace()`（即 `String.trim()` 的口径）逐码位比对。 */
    fun checkTrimSemantics() {
        PlatformWhitespaceVectors.trimCases.forEach { case ->
            val c = case.codePoint.toChar()
            assertEquals(
                "${hex(case.codePoint)} 的 Char.isWhitespace()",
                case.isWhitespace,
                c.isWhitespace(),
            )
            // trim() 是真正的生产路径；上面那条只是它的判据。两条一起断，防的是"哪天
            // trim 换了实现、isWhitespace 还是老样子"。
            val padded = c.toString() + "甲" + c.toString()
            assertEquals(
                "${hex(case.codePoint)} 被 trim() 剥掉与否",
                if (case.isWhitespace) "甲" else padded,
                padded.trim(),
            )
        }
    }

    /** 章节标题：[PlatformWhitespaceVectors.headingCases] 逐条比对标题列表。 */
    fun checkHeadingSplitting() {
        PlatformWhitespaceVectors.headingCases.forEach { case ->
            val actual = ChapterSplitter.split(listOf(case.paragraph)).map { it.title }
            assertEquals(
                "标题向量「${case.name}」：期望 ${describe(case.expectedTitles)}，" +
                    "实际 ${describe(actual)}",
                case.expectedTitles,
                actual,
            )
        }
    }

    /**
     * `U+XXXX`。**刻意不用 `"%04X".format(x)`**：无 `Locale` 的 `String.format` 走
     * `Locale.getDefault()`，而某些 locale 会给数字换字形——那正是本组测试要消灭的那类
     * 平台/环境相关口径，不该在它自己的失败消息里再犯一次。
     */
    private fun hex(codePoint: Int): String =
        "U+" + Integer.toHexString(codePoint).uppercase(Locale.ROOT).padStart(4, '0')

    /** 把不可见字符写成 `U+XXXX`，否则失败消息里的空白全是一片空的、读不出问题在哪。 */
    private fun describe(blocks: List<String>): String = blocks.joinToString(
        prefix = "[",
        postfix = "]",
        separator = ", ",
    ) { block ->
        block.map { ch ->
            if (ch.code < 0x20 || ch.code == 0x7F || ch.isWhitespace() || ch.code in 0x200B..0x200F) {
                "<${hex(ch.code)}>"
            } else {
                ch.toString()
            }
        }.joinToString("")
    }
}
