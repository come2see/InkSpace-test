package tech.illusion.inkspace.ui.picker

import org.junit.Assert.assertEquals
import org.junit.Test
import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.source.SourcePath

/**
 * [SourceEntryOrder]：选择器列表的顺序。`LocalFileSource` 的 `order` 参数没有默认值，
 * 所以这是接线期必须给的那一个。
 */
class SourceEntryOrderTest {

    private fun entry(name: String, dir: Boolean = false) = SourceEntry(
        name = name,
        isDirectory = dir,
        sizeBytes = 0L,
        lastModified = 0L,
        path = SourcePath("downloads", listOf(name)),
    )

    private fun sorted(vararg entries: SourceEntry) =
        entries.sortedWith(SourceEntryOrder).map { it.name }

    /**
     * 目录在前，**与名字无关**。
     *
     * 夹具刻意让目录的名字排在文件之后（`z-dir` vs `a.txt`）：两者同向时"目录在前"与
     * "纯按名字"给出同一个答案，那样的夹具对这一维零鉴别力。
     */
    @Test
    fun directoriesComeFirstEvenWhenTheirNamesSortLast() {
        assertEquals(
            listOf("z-dir", "a.txt"),
            sorted(entry("a.txt"), entry("z-dir", dir = true)),
        )
    }

    /**
     * 名字那一维委托给 `LibraryTitleOrder`：`lowercase(Locale.ROOT)` + 码位序，
     * 大小写只折叠不丢失。
     *
     * `B.txt` 排在 `a.txt` **后面**（折叠后 a < b）—— 这正是"不是逐字节 `compareTo`"的证据：
     * 裸 `compareTo` 下大写字母全部在小写之前，答案会是 `[B.txt, a.txt]`。
     */
    @Test
    fun namesFoldCaseInsteadOfComparingRawCodeUnits() {
        assertEquals(
            listOf("a.txt", "B.txt"),
            sorted(entry("B.txt"), entry("a.txt")),
        )
    }

    /**
     * 折叠后相等时用原串定序 —— 也就是"同一个目录两次列出来顺序相同"。
     *
     * 没有这一步，`A.txt` / `a.txt` 的相对顺序取决于 `sortedWith` 的稳定性 ⇒
     * 取决于 `listFiles()` 的返回顺序（文件系统给什么就是什么）。
     */
    @Test
    fun caseOnlyDifferencesGetADeterministicTiebreak() {
        assertEquals(
            listOf("A.txt", "a.txt"),
            sorted(entry("a.txt"), entry("A.txt")),
        )
        assertEquals(
            "换一个输入顺序，输出必须一样",
            listOf("A.txt", "a.txt"),
            sorted(entry("A.txt"), entry("a.txt")),
        )
    }
}
