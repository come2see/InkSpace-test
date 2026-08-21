package tech.illusion.inkspace.ui.library

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
                    onDelete = {},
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
                    onDelete = {},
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
                    onDelete = {},
                )
            }
        }

        rule.onNodeWithText("broken.epub").assertExists()
        rule.onNodeWithText("不是支持的格式").assertExists()
        rule.onNodeWithText(LibraryText.ALL_FAILED).assertExists()
        // ★ 空态引导语**不许**出现 —— 出现了就是"空态吃掉错误"。
        rule.onNodeWithText(LibraryText.EMPTY).assertDoesNotExist()
    }

    // ── 删除：`…` → 确认框 → 回调 ────────────────────────────────────────────────
    //
    // ⚠️⚠️ 下面四条**本轮没有跑过**（不碰设备）。它们验的仍然只是**分派逻辑**：
    // `…` 被点了 → 菜单出现 → 确认 → `onDelete` 拿到哪一个目标。真机上射线点不点得到那颗
    // 32dp 的 `…`、`Menu` 弹层落在哪、确认框会不会挡住卡片，**一条都不覆盖** —— 哨兵状态：无。
    //
    // ⚠️ 还有一条**未验证的前提**：`Menu` 走 `SpatialDialogAsPopup`、`AlertDialog` 走
    // `SpatialDialogDelegate`（都读过 6.0.0 的源码确认），也就是说它们的内容在**独立 window**
    // 里，不在主 composition 的节点树上。`BasicSheetTestabilityInstrumentedTest` 已经实测
    // **同一族**的 `BasicSheet` 内容对 `createComposeRule()` 是可见的，所以有理由预期这两个
    // 也可见 —— 但**没有实测**。下面 [theMoreMenuAndTheConfirmDialogAreVisibleToComposeRule]
    // 就是照那条探针的形状写的同款前提探针：**它红了的话，本节其余三条的绿都不可信**
    // （查不到节点 ⇒ `performClick` 会抛，不会假绿；但 `assertDoesNotExist` 那类否定断言会
    // **平凡通过**）。先跑它。

    /**
     * 前提探针：`Menu` 与 `AlertDialog` 的内容对 `createComposeRule()` 可见吗？
     *
     * 形状照 `BasicSheetTestabilityInstrumentedTest`：先 `assertExists`（在语义树里），
     * 再 `assertIsDisplayed`（真的量到了非零尺寸）。只过第一级说明查得到但没布局，
     * 那是另一回事，必须分得清。
     */
    @Test
    fun theMoreMenuAndTheConfirmDialogAreVisibleToComposeRule() {
        val rows = listOf(LibraryItem.Book(book("id-1", "第一本"), percent = null))
        rule.setContent {
            PicoTheme {
                LibraryScreen(
                    state = libraryScreenState(rows),
                    onOpenBook = {},
                    onImport = {},
                    onDelete = {},
                )
            }
        }

        rule.onNodeWithText(LibraryText.MORE).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(LibraryText.DELETE).assertExists()
        rule.onNodeWithText(LibraryText.DELETE).assertIsDisplayed()

        rule.onNodeWithText(LibraryText.DELETE).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(DeleteText.TITLE_BOOK).assertExists()
        rule.onNodeWithText(DeleteText.TITLE_BOOK).assertIsDisplayed()
    }

    /**
     * ★ 点第**二**格的 `…` 再确认，`onDelete` 必须拿到**第二本**。
     *
     * 断言是**绝对**的 `bookId`。"回调被调过一次"对"每个 `…` 都捕获了第一本"这个错法
     * 完全是绿的 —— 而那个错法的后果是**用户点谁都删掉第一本**，不可逆。
     *
     * `onNodeWithText(MORE)[1]` 取第二个 `…`：三格各有一颗，顺序与 `items` 一致。
     */
    @Test
    fun deletingViaTheSecondCardsMenuDispatchesThatBookNotTheFirstOne() {
        val rows = listOf(
            LibraryItem.Book(book("id-1", "第一本"), percent = null),
            LibraryItem.Book(book("id-2", "第二本"), percent = 0.5f),
            LibraryItem.Book(book("id-3", "第三本"), percent = 0f),
        )
        var deleted: DeleteTarget? = null

        rule.setContent {
            PicoTheme {
                LibraryScreen(
                    state = libraryScreenState(rows),
                    onOpenBook = {},
                    onImport = {},
                    onDelete = { deleted = it },
                )
            }
        }

        rule.onAllNodesWithText(LibraryText.MORE)[1].performClick()
        rule.waitForIdle()
        rule.onNodeWithText(LibraryText.DELETE).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(DeleteText.CONFIRM).performClick()
        rule.waitForIdle()

        assertEquals(
            "点第二格的菜单必须删第二本",
            DeleteTarget.Book(bookId = "id-2", displayName = "第二本"),
            deleted,
        )
    }

    /**
     * ★ **二次确认真的在挡着**：只打开菜单、只点「删除」菜单项，**不许**发生任何删除。
     *
     * 这一条防的是"把 `onDelete` 直接接到菜单项上"那种顺手写法 —— 那样删除就没有确认了，
     * 而删除不可逆（spec §3.5 要求确认）。取消之后同样不许派发。
     */
    @Test
    fun openingTheMenuAndCancellingDeletesNothing() {
        val rows = listOf(LibraryItem.Book(book("id-1", "第一本"), percent = null))
        var deleted: DeleteTarget? = null

        rule.setContent {
            PicoTheme {
                LibraryScreen(
                    state = libraryScreenState(rows),
                    onOpenBook = {},
                    onImport = {},
                    onDelete = { deleted = it },
                )
            }
        }

        rule.onNodeWithText(LibraryText.MORE).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(LibraryText.DELETE).performClick()
        rule.waitForIdle()
        // ★ 菜单项点完、确认框刚弹出来 —— 此刻**还什么都没删**。
        assertNull("菜单项点完就删了 ⇒ 二次确认被绕过", deleted)

        rule.onNodeWithText(DeleteText.CANCEL).performClick()
        rule.waitForIdle()
        assertNull("取消之后仍然派发了删除", deleted)
    }

    /**
     * ★ 失败卡也能被移除，而且派发的是 [DeleteTarget.Failure]（**不是** `Book`）。
     *
     * 两支的后果不同：书籍那一支会删应用私有目录里的副本，失败卡那一支只删一行记录 ——
     * 它的 `sourcePath` 指向**用户自己的书**。派发错类型就是替用户删掉他的文件。
     *
     * 顺带钉住"失败卡的菜单项用的是它自己那句话"（[LibraryText.REMOVE_FAILURE]）：
     * 两支共用「删除」二字会让用户以为那个文件要被删掉。
     */
    @Test
    fun removingAFailureCardDispatchesAFailureTargetNotABookTarget() {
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
        var deleted: DeleteTarget? = null

        rule.setContent {
            PicoTheme {
                LibraryScreen(
                    state = libraryScreenState(items),
                    onOpenBook = {},
                    onImport = {},
                    onDelete = { deleted = it },
                )
            }
        }

        rule.onNodeWithText(LibraryText.MORE).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(LibraryText.REMOVE_FAILURE).performClick()
        rule.waitForIdle()
        // 标题也必须是失败卡那一支的（"移除这条记录？"，不是"删除这本书？"）。
        rule.onNodeWithText(DeleteText.TITLE_FAILURE).assertExists()
        rule.onNodeWithText(DeleteText.CONFIRM).performClick()
        rule.waitForIdle()

        assertEquals(
            DeleteTarget.Failure(sourcePath = "/sdcard/broken.epub", displayName = "broken.epub"),
            deleted,
        )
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
