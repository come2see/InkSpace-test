package tech.illusion.inkspace.book.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.illusion.inkspace.book.PlatformWhitespaceChecks
import java.io.File

/**
 * **双平台哨兵的设备一侧。** JVM 一侧是 `:book-core` 的 `PlatformWhitespaceContractTest`，
 * 两边跑的是**同一份**向量与**同一份**断言体（`PlatformWhitespaceVectors` /
 * `PlatformWhitespaceChecks`，源文件在 `book-core/src/crossPlatformTest/kotlin`，由两个源集各自
 * 编译一遍——见那两个文件的 KDoc 说明为什么必须共享而不是复制）。
 *
 * 为什么这条必须跑在设备上：Android 的正则由 ICU 承担，`\s` 按 Unicode 口径展开、`\d` 等于
 * `\p{Nd}`，与 JDK 不同。`:book-core` 那 106 条 JVM 单测再绿，也只证明 JVM 上的行为——而
 * 生产平台是这一边。Task 12 的实测：同一本 5.9MB 语料，JVM 切 39,466 块、设备切 39,467 块。
 *
 * ### 变异对照（实测，Task 13）
 *
 * 把 `TxtParser` 的 `BLANK_LINE_SEPARATOR` 改回 `Regex("\n\\s*\n")`，本类的
 * `paragraphSplittingAgreesWithTheSharedVectors` 变红，首个失败向量是 **#1**
 * 「一行只有不换行空格 U+00A0：不算空行」——设备的 `\s` 命中 `\p{Z}`，把 NBSP 那行当成了空行。
 * JVM 一侧同名测试也红，但红在向量 **#0**（U+3000）。**红在不同向量上是设计意图**，见 JVM 侧
 * 那个类的 KDoc。
 *
 * 变异 **M-CS**：把 `ChapterSplitter` 的 `SUFFIX_DELIMITERS` 与英文模式改回 `\s` / `\d`
 * ——**只有本类红**（`headingSplittingAgreesWithTheSharedVectors`，向量「楔子 + 不换行空格 +
 * 后缀」，实际 `[楔子<U+00A0>上]`），JVM 侧全绿。那两处分歧**只在设备上可观测**，所以这条
 * instrumented 哨兵不是"顺手加的对称件"，它是那两处修复的**唯一**护栏。
 */
@RunWith(AndroidJUnit4::class)
class PlatformWhitespaceInstrumentedTest {

    private val created = mutableListOf<File>()

    private fun newTxtFile(name: String, bytes: ByteArray): File {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        return File(dir, name).apply { writeBytes(bytes) }.also { created += it }
    }

    @org.junit.After
    fun cleanUp() {
        created.forEach { it.delete() }
    }

    @Test
    fun paragraphSplittingAgreesWithTheSharedVectors() {
        PlatformWhitespaceChecks.checkParagraphSplitting(::newTxtFile)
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
     * **平台专属的口径快照，与 JVM 侧那两条对称测试期望值相反。** 上面三条是"同输入同期望"的
     * 一致性哨兵，这一组不是——两侧的口径快照合起来才是那份平台分歧的存档：哪天某个 ICU 或某个
     * JDK 改了口径，会有一侧变红，而不是无人知晓。
     *
     * 表格全部来自 emulator-5554（SDK 36）实测，不是从 ICU 文档抄的。
     */
    @Test
    fun theAndroidShorthandClassesAreUnicodeAwareOnThisPlatform() {
        val s = Regex("[\\s]")
        assertTrue("ASCII 空格必须命中 \\s", s.matches(" "))
        // 这一串在 JVM 上**全部不命中**——这就是那份分歧集。注意 U+0085 NEL 也在里面：
        // ICU 的 \s 是 [\t\n\x0B\f\r\x{85}\p{Z}]，NEL 单独列着。
        listOf(0x0085, 0x00A0, 0x1680, 0x2000, 0x2003, 0x2007, 0x2009, 0x200A,
            0x2028, 0x2029, 0x202F, 0x205F, 0x3000).forEach {
            assertTrue("设备上的 \\s 应当命中 U+" + hex(it) + "（JVM 上不会）", s.matches(it.toChar().toString()))
        }
        // 两个平台都不命中的部分，给分歧集划出边界。
        listOf(0x0000, 0x001C, 0x001F, 0x200B, 0xFEFF).forEach {
            assertFalse("U+" + hex(it) + " 两个平台都不该命中 \\s", s.matches(it.toChar().toString()))
        }

        val d = Regex("[\\d]")
        assertTrue("ASCII 数字必须命中 \\d", d.matches("7"))
        listOf(0xFF10, 0x0660, 0x06F0).forEach {
            assertTrue("设备上的 \\d 等于 \\p{Nd}，应当命中 U+" + hex(it) + "（JVM 上不会）", d.matches(it.toChar().toString()))
        }

        val w = Regex("[\\w]")
        listOf(0xFF21, 0x4E00, 0xFF10).forEach {
            assertTrue("设备上的 \\w 是 Unicode 口径，应当命中 U+" + hex(it) + "（JVM 上不会）", w.matches(it.toChar().toString()))
        }
        assertTrue("设备上 \\b 认汉字为词字符，汉字两侧有词边界（JVM 上没有）", Regex("""\b甲\b""").containsMatchIn(" 甲 "))
    }

    /**
     * **`.` 的行终止符集合也分歧，而且这一条推翻了一句既有的 KDoc。**
     *
     * `ChapterSplitter.isHeading` 的 KDoc 原文说 VT/FF"不算行终止符、`.` 会匹配它们，于是匹配
     * 成功、标题里带上控制字符"。那是 **JVM** 的行为。**设备上 ICU 把 VT/FF 也算行终止符**，
     * `.` 不匹配它们 ⇒ 整段失配 ⇒ **漏切**，后果正好翻到另一边。两处 KDoc 已按实测更正。
     */
    @Test
    fun theAndroidDotRejectsVerticalTabAndFormFeedOnThisPlatform() {
        assertEquals("设备上 `.` 不匹配 VT（JVM 上匹配）", false, Regex("^甲.乙$").matches("甲" + 0x000B.toChar() + "乙"))
        assertEquals("设备上 `.` 不匹配 FF（JVM 上匹配）", false, Regex("^甲.乙$").matches("甲" + 0x000C.toChar() + "乙"))
        listOf(0x000A, 0x000D, 0x0085, 0x2028, 0x2029).forEach {
            assertEquals(
                "U+" + hex(it) + " 两个平台的 `.` 都不该匹配",
                false,
                Regex("^甲.乙$").matches("甲" + it.toChar() + "乙"),
            )
        }
    }

    private fun hex(codePoint: Int): String =
        Integer.toHexString(codePoint).uppercase(java.util.Locale.ROOT).padStart(4, '0')
}
