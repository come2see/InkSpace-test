package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **双平台哨兵的 JVM 一侧。** 设备一侧是 `:book-android` 的
 * `PlatformWhitespaceInstrumentedTest`，两边跑的是**同一份**向量与**同一份**断言体
 * （[PlatformWhitespaceVectors] / [PlatformWhitespaceChecks]，见它们的 KDoc 说明为什么必须共享）。
 *
 * 存在的理由：`\s` 在 JDK 上是 ASCII 口径、在 Android（ICU）上是 Unicode 口径，于是同一本书在
 * 两个平台上切出不同的块数，而 [Anchor] 按 `blockIndex` 存。完整实测与取舍见
 * [REGEX_WHITESPACE_CODE_POINTS] 的 KDoc。
 *
 * ### 变异对照（实测，Task 13）
 *
 * 把 `TxtParser` 的 `BLANK_LINE_SEPARATOR` 改回 `Regex("\n\\s*\n")`：
 *
 * - **JVM 侧红 1 条** —— `paragraphSplittingAgreesWithTheSharedVectors`，首个失败向量是 #0
 *   「一行只有全角空格 U+3000：算空行」，消息形如
 *   `期望 [甲, 乙, 丙]，实际 [甲, 乙<U+000A><U+3000><U+000A>丙]`。JVM 的 `\s` 不认 U+3000。
 * - **设备侧也红 1 条** —— 同名的 instrumented 方法，但失败向量是 **#1**
 *   「一行只有不换行空格 U+00A0：不算空行」：Android 的 `\s` 命中 `\p{Z}`，把 NBSP 那行也当空行。
 *
 * **两个平台红在不同的向量上**，这正是这组向量的设计目的：任一侧的口径漂移都抓得住，而不是
 * 只在恰好偏向某一侧时才抓得住。
 *
 * 另一个变异 **M-CS**：把 `ChapterSplitter` 的 `SUFFIX_DELIMITERS` 与英文模式改回 `\s` / `\d`
 * ——**JVM 侧全绿、设备侧红 1 条**（`headingSplittingAgreesWithTheSharedVectors`，向量「楔子 +
 * 不换行空格 + 后缀」，实际得到 `[楔子<U+00A0>上]`）。这是刻意记下来的**不对称**结果：
 * `ChapterSplitter` 那两处 shorthand 的分歧**只在设备上可观测**，纯 JVM 的测试套无论多绿都抓
 * 不到它。谁要评估"能不能只跑 JVM 单测就合并"，请先读这一段。
 */
class PlatformWhitespaceContractTest {

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun paragraphSplittingAgreesWithTheSharedVectors() {
        PlatformWhitespaceChecks.checkParagraphSplitting { name, bytes ->
            temp.newFile(name).apply { writeBytes(bytes) }
        }
    }

    @Test
    fun trimSemanticsAgreeWithTheSharedVectors() {
        PlatformWhitespaceChecks.checkTrimSemantics()
    }

    @Test
    fun headingSplittingAgreesWithTheSharedVectors() {
        PlatformWhitespaceChecks.checkHeadingSplitting()
    }

    /**
     * **这一条是平台专属的，故意不共享。** 它钉住的是"JDK 的 `\s`/`\d` 就是 ASCII 口径"这个
     * 事实本身——设备侧有一条对称的、期望值相反的同名测试。两条合起来才是那份平台分歧的
     * 存档：哪天某个 JDK 或某个 ICU 版本改了口径，会有一侧变红，而不是无人知晓。
     *
     * 上面三条是"同输入同期望"的一致性哨兵；这一条是"口径快照"。别把它们混为一谈，也别为了
     * 让两边看起来一样而删掉任何一条。
     */
    @Test
    fun theJdkShorthandClassesAreAsciiOnlyOnThisPlatform() {
        val s = Regex("[\\s]")
        assertTrue("ASCII 空格必须命中 \\s", s.matches(" "))
        assertTrue("TAB 必须命中 \\s", s.matches("\t"))
        // 下面这些设备上**会**命中，见设备侧同名测试。
        listOf(0x0085, 0x00A0, 0x1680, 0x2000, 0x2003, 0x2007, 0x2009, 0x200A,
            0x2028, 0x2029, 0x202F, 0x205F, 0x3000).forEach {
            assertFalse("JDK 的 \\s 不该命中 U+%04X（设备上会）".format(java.util.Locale.ROOT, it), s.matches(it.toChar().toString()))
        }
        // 这些两个平台都不命中——记下来是为了让上面那份"分歧集"有边界。
        listOf(0x0000, 0x001C, 0x001F, 0x200B, 0xFEFF).forEach {
            assertFalse("U+%04X 两个平台都不该命中 \\s".format(java.util.Locale.ROOT, it), s.matches(it.toChar().toString()))
        }

        val d = Regex("[\\d]")
        assertTrue("ASCII 数字必须命中 \\d", d.matches("7"))
        listOf(0xFF10, 0x0660, 0x06F0).forEach {
            assertFalse("JDK 的 \\d 不该命中 U+%04X（设备上会）".format(java.util.Locale.ROOT, it), d.matches(it.toChar().toString()))
        }

        val w = Regex("[\\w]")
        assertTrue("ASCII 字母必须命中 \\w", w.matches("A"))
        listOf(0xFF21, 0x4E00, 0xFF10).forEach {
            assertFalse("JDK 的 \\w 不该命中 U+%04X（设备上会）".format(java.util.Locale.ROOT, it), w.matches(it.toChar().toString()))
        }
        assertFalse("JDK 的 \\b 靠 ASCII 的 \\w，汉字两侧没有词边界（设备上有）", Regex("""\b甲\b""").containsMatchIn(" 甲 "))
    }

    /**
     * **`.` 的行终止符集合也分歧，而且这一条推翻了一句既有的 KDoc。**
     *
     * `ChapterSplitter.isHeading` 的 KDoc 里写着"`\u000B`(VT) 与 `\u000C`(FF) 不算 Java 的行
     * 终止符，`.` 会匹配它们，于是**匹配成功、`Chapter.title` 里带上控制字符**"。那句话对 JVM
     * 成立（本条钉住它），但**对设备不成立**：ICU 把 VT/FF 也算作行终止符，`.` 不匹配它们，于是
     * 后果翻转成另一个——**整段失配、漏切**。设备侧同名测试断的就是相反的期望值。
     *
     * 两处 KDoc 已按实测更正。VT/FF 经 `TxtParser` 不可达（`splitParagraphs` 只归一 CRLF/CR，
     * 但 `trim()` 认 VT/FF，所以只有**段落内部**的 VT/FF 能活下来），所以这不是待修缺陷，
     * 而是一条要如实记下来的平台边界。
     */
    @Test
    fun theJdkDotMatchesVerticalTabAndFormFeedOnThisPlatform() {
        assertEquals("JDK 的 `.` 匹配 VT", true, Regex("^甲.乙$").matches("甲" + 0x000B.toChar() + "乙"))
        assertEquals("JDK 的 `.` 匹配 FF", true, Regex("^甲.乙$").matches("甲" + 0x000C.toChar() + "乙"))
        // 两个平台一致的部分：真正的行终止符两边都不匹配。
        listOf(0x000A, 0x000D, 0x0085, 0x2028, 0x2029).forEach {
            assertEquals(
                "U+%04X 两个平台的 `.` 都不该匹配".format(java.util.Locale.ROOT, it),
                false,
                Regex("^甲.乙$").matches("甲" + it.toChar() + "乙"),
            )
        }
    }
}
