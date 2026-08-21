package tech.illusion.inkspace.ui.library

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pico.spatial.ui.design.PicoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import tech.illusion.inkspace.data.BookEntity
import tech.illusion.inkspace.data.ImportFailureEntity
import tech.illusion.inkspace.data.LibraryItem

/**
 * `LibraryScreen` 的**分派逻辑**：点某一行会调到谁、带的是哪一条数据。
 *
 * ## ⚠️ 它验的是分派逻辑，不是真机空间输入链路
 *
 * `pico-cli shell input tap` 对空间容器**一个事件都送不到**（实测），所以真机上"射线到底
 * 点得到不到这张卡片"**无法自动化**，只能人工验收。本文件用 `createComposeRule()` 在
 * Compose 的测试输入链路上派发点击，验的是**从"某一行被点了"到"回调被调用"这一段接线**
 * ——它跳过了空间输入链路（射线、命中测试、容器焦点）。
 *
 * **哨兵状态（真机射线可点性 / 观感）：无。** 不要因为本文件绿了就认为"点得到"已被覆盖。
 *
 * ## 为什么这一段值得单独测
 *
 * 纯 JVM 那层（[LibraryPresentationTest]）覆盖的是"给定这批数据画哪一屏"，它拿不到
 * "第 N 行的 `onClick` 里闭包捕获的是不是第 N 行"。`items(state.books) { row -> … }` 里
 * 少见但真实的错法是把外层的某个变量捕进去（例如 `state.books.first()`），
 * 症状是**点任何一本都打开第一本** —— 一个纯 JVM 层完全看不见的 bug。
 */
@RunWith(AndroidJUnit4::class)
class LibraryDispatchInstrumentedTest {

    @get:Rule
    val rule = createComposeRule()

    /**
     * ★ 点第**二**行，回调必须拿到第二本 —— 不是第一本、不是最后一本。
     *
     * 断言写的是**绝对**的 `bookId`，不是"回调被调过一次"：后者对
     * "点任何一行都派发第一本"这个错法完全是绿的。
     *
     * 三本书刻意给**不同的进度**（`null` / `0f` / `0.5f`），这样回调里带回来的
     * `LibraryItem.Book` 是不是那一行**自己的**也一并钉住 —— 只比 `bookId` 的话，
     * "派发对了书但配错了进度"抓不到。
     */
    @Test
    fun clickingASpecificRowDispatchesThatRowNotTheFirstOne() {
        val rows = listOf(
            LibraryItem.Book(book("id-1", "第一本"), percent = null),
            LibraryItem.Book(book("id-2", "第二本"), percent = 0.5f),
            LibraryItem.Book(book("id-3", "第三本"), percent = 0f),
        )
        var dispatched: LibraryItem.Book? = null

        rule.setContent {
            PicoTheme {
                LibraryScreen(
                    state = libraryScreenState(rows),
                    onOpenBook = { dispatched = it },
                    onImport = {},
                )
            }
        }

        rule.onNodeWithText("第二本").performClick()
        rule.waitForIdle()

        assertEquals("点第二行必须派发第二本", "id-2", dispatched?.book?.id)
        assertEquals("带回来的进度必须是那一行自己的", 0.5f, dispatched?.percent)
    }

    /**
     * 失败卡**不可点**（本轮没有重试入口）。点它一下不许派发任何书。
     *
     * 这一条防的是"把 `FailureRow` 也塞进同一个 `clickable`"那种顺手写法 ——
     * 那会让用户点一条错误卡就去打开一本不相干的书。
     */
    @Test
    fun clickingAFailureCardDispatchesNothing() {
        val items = listOf(
            LibraryItem.Failure(
                ImportFailureEntity(
                    sourcePath = "/sdcard/broken.epub",
                    fileName = "broken.epub",
                    reason = "不是支持的格式",
                    reasonClass = "UnsupportedBookFormatException",
                    failedAt = 10L,
                ),
            ),
            LibraryItem.Book(book("id-1", "第一本"), percent = null),
        )
        var dispatched: LibraryItem.Book? = null

        rule.setContent {
            PicoTheme {
                LibraryScreen(
                    state = libraryScreenState(items),
                    onOpenBook = { dispatched = it },
                    onImport = {},
                )
            }
        }

        rule.onNodeWithText("broken.epub").performClick()
        rule.waitForIdle()

        assertNull("失败卡不该派发任何书", dispatched)
    }

    /**
     * ★ 全部导入失败时，屏上**同时**能读到那句"都失败了"的引导语与失败原因。
     *
     * 这是审查风险第 4 条在**渲染层**的那一半：判定由
     * `zeroBooksWithFailuresIsNotTheEmptyState`（纯 JVM）钉住，本条钉住那个判定真的被画出来
     * ——而且"还没有书"那句空态引导语**没有**同时出现。
     */
    @Test
    fun anAllFailedImportShowsTheErrorsAndNotTheEmptyGuide() {
        val items = listOf(
            LibraryItem.Failure(
                ImportFailureEntity(
                    sourcePath = "/sdcard/broken.epub",
                    fileName = "broken.epub",
                    reason = "不是支持的格式",
                    reasonClass = "UnsupportedBookFormatException",
                    failedAt = 10L,
                ),
            ),
        )

        rule.setContent {
            PicoTheme {
                LibraryScreen(
                    state = libraryScreenState(items),
                    onOpenBook = {},
                    onImport = {},
                )
            }
        }

        rule.onNodeWithText("broken.epub").assertExists()
        rule.onNodeWithText("不是支持的格式").assertExists()
        rule.onNodeWithText(LibraryText.ALL_FAILED).assertExists()
        // ★ 空态引导语**不许**出现 —— 出现了就是"空态吃掉错误"。
        rule.onNodeWithText(LibraryText.EMPTY).assertDoesNotExist()
    }

    private fun book(id: String, title: String) = BookEntity(
        id = id,
        title = title,
        author = null,
        format = "txt",
        filePath = "/data/files/$id.txt",
        importedAt = 1L,
        lastReadAt = null,
    )
}
