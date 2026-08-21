package tech.illusion.inkspace.ui.reader

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pico.spatial.ui.design.PicoTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.BookMeta
import tech.illusion.inkspace.book.Chapter
import tech.illusion.inkspace.book.Paragraph
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.data.ProgressDao
import tech.illusion.inkspace.data.ProgressEntity
import tech.illusion.inkspace.data.ProgressRepository

/**
 * `ReaderScreen` 的**重排触发路径**。
 *
 * 这是 Important-1 的哨兵。被它抓住的 bug 是：`vm.onLayoutChanged` 只挂在 `PageSurface` 的
 * `onTextAreaChanged` 上时，改字号只会让 `aligned` 与 `BasicText` 的样式立刻更新，而 `vm`
 * 手里还是**旧分页**——`renderPage` 的 `require` 仍然通过（`aligned` 自洽），于是静默分叉：
 * 按旧字号切出来的 `LineBox` 用新字号去渲染。
 *
 * 纯 JVM 那条 `changingTypographyRepaginatesAndKeepsThePosition` 只能钉住
 * `ReaderViewModel.onLayoutChanged` **被调用之后**的行为；"它到底会不会被调用"是
 * `ReaderScreen` 的接线问题，只有把整个 composable 组合起来才测得到。
 */
@RunWith(AndroidJUnit4::class)
class ReaderScreenRelayoutInstrumentedTest {

    @get:Rule
    val rule = createComposeRule()

    /** 纯内存 DAO。本文件不测持久化，它只是让 `ProgressRepository` 能被构造出来。 */
    private class InMemoryProgressDao : ProgressDao {
        private var stored: ProgressEntity? = null
        override suspend fun upsert(progress: ProgressEntity) {
            stored = progress
        }

        override suspend fun byBook(bookId: String): ProgressEntity? =
            stored?.takeIf { it.bookId == bookId }

        /** 本文件不测删除；实现它只为满足接口。 */
        override suspend fun deleteByBook(bookId: String): Int {
            val had = stored?.bookId == bookId
            if (had) stored = null
            return if (had) 1 else 0
        }
    }

    @Test
    fun changingTypographyRepaginatesThroughTheScreen() {
        // 一章 24 段、每段 50 字。段落刻意短，好让每页装进多个块段（块间空行也参与分页）。
        val book = ParsedBook(
            meta = BookMeta(title = "夹具", format = BookFormat.TXT),
            chapters = listOf(Chapter("第一章", 0)),
            blocks = List(24) { Paragraph("甲乙丙丁戊".repeat(10)) },
        )
        val vm = ReaderViewModel(book, ProgressRepository(InMemoryProgressDao()), BOOK_ID)
        val flushScope = CoroutineScope(Dispatchers.Main)
        var fontSizePx by mutableFloatStateOf(30f)

        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2.625f)) {
                PicoTheme {
                    ReaderScreen(
                        vm = vm,
                        // 块流不再由调用方传：它必须与页面同源，所以 ReaderScreen 从 vm 取
                        // （见 ReaderViewModel.blocks 的 KDoc）。
                        // paragraphSpacingPx 传 0f：ReaderScreen 自己会过
                        // withBlankLineParagraphSpacing，这也顺带验证了那一步真的在做。
                        typography = Typography(fontSizePx, 1.6f, 0f, "instrumented"),
                        flushScope = flushScope,
                    )
                }
            }
        }
        rule.waitForIdle()

        // 先翻两页，好让"位置不丢"这件事有内容可测（停在第 0 页时它恒真、测不出东西）。
        rule.runOnIdle {
            vm.nextPage()
            vm.nextPage()
        }
        rule.waitForIdle()

        val before = vm.state.value
        assertNotNull("首帧之后必须已经分好页", before.page)
        assertTrue("fixture 应被拆成多页：${before.pagesInChapter}", before.pagesInChapter > 2)
        assertTrue("应该已经翻到第 3 页：${before.pageInChapter}", before.pageInChapter == 3)
        val anchorBefore = before.page!!.startAnchor

        // 只改排版，容器尺寸一动不动。这就是 Important-1 的那条路径。
        rule.runOnIdle { fontSizePx = 60f }
        rule.waitForIdle()

        val after = vm.state.value
        assertTrue(
            "字号翻倍后页数必须变多（这一句就是 Important-1 的哨兵）：" +
                "${before.pagesInChapter} -> ${after.pagesInChapter}",
            after.pagesInChapter > before.pagesInChapter,
        )
        val page = after.page!!
        // 夹具里没有零长度块，所以"原位置落在新页的 [startAnchor, endAnchor) 内"成立。
        assertTrue("页首不得晚于原位置：${page.startAnchor} vs $anchorBefore", page.startAnchor <= anchorBefore)
        assertTrue("页尾必须晚于原位置：${page.endAnchor} vs $anchorBefore", anchorBefore < page.endAnchor)
    }

    /**
     * 底栏**只**显示章节名 + 全书百分比，页码已删除（用户裁决）。
     *
     * ⚠️ **它验的是渲染出来的字面，不是真机观感。** `ReaderChrome` 是 private composable，
     * 纯 JVM 测不到它 —— 纯 JVM 那一侧覆盖的是 `formatBookPercent` 的字面
     * （`ReaderInputTest` 四条）。本用例补的是"chrome 真的调了它、而且真的不再拼页码"。
     *
     * ### 这条断言自带诊断：第一句先证明 SpatialUI 的 `Text` 进得了语义树
     *
     * `com.pico.spatial.ui.design.Text` 会不会把文字放进 Compose 语义树，**本轮没有验证过**。
     * 所以先断言"百分比那个节点存在"：
     *
     * - 它红了 ⇒ 大概率是**语义树问题**（SpatialUI 的 `Text` 不上语义），是夹具问题，
     *   **不是** chrome 回归。那时候把这一条改成读 `vm.state` 而不是查节点。
     * - 它绿了、而第二句红了 ⇒ 才是真的回归：页码被加回了底栏。
     */
    @Test
    fun theChromeShowsOnlyTheWholeBookPercentAndNoPageNumbers() {
        val book = ParsedBook(
            meta = BookMeta(title = "夹具", format = BookFormat.TXT),
            chapters = listOf(Chapter("第一章", 0)),
            blocks = List(24) { Paragraph("甲乙丙丁戊".repeat(10)) },
        )
        val vm = ReaderViewModel(book, ProgressRepository(InMemoryProgressDao()), BOOK_ID)
        val flushScope = CoroutineScope(Dispatchers.Main)

        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2.625f)) {
                PicoTheme {
                    ReaderScreen(
                        vm = vm,
                        typography = Typography(30f, 1.6f, 0f, "instrumented"),
                        flushScope = flushScope,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.runOnIdle {
            vm.nextPage()
            vm.nextPage()
        }
        rule.waitForIdle()

        val state = vm.state.value
        assertTrue("夹具应被拆成多页：${state.pagesInChapter}", state.pagesInChapter > 2)

        // (1) 自诊断：百分比那一格必须查得到。红了先怀疑语义树，不要先怀疑 chrome。
        val percent = formatBookPercent(state.percent)
        rule.onNodeWithText(percent).assertExists()

        // (2) 真正的回归哨兵：旧格式的"页内页码"绝不许再出现在任何节点上。
        val oldPageNumbers = "${state.pageInChapter}/${state.pagesInChapter}"
        assertEquals(
            "底栏不得再出现按章页码 '$oldPageNumbers'——用户明确要求去掉具体页数",
            0,
            rule.onAllNodesWithText(oldPageNumbers, substring = true)
                .fetchSemanticsNodes().size,
        )
    }

    private companion object {
        const val BOOK_ID = "instrumented-book"
    }
}
