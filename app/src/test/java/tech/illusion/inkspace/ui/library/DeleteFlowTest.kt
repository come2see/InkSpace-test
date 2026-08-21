package tech.illusion.inkspace.ui.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.illusion.inkspace.data.BookEntity
import tech.illusion.inkspace.data.ImportFailureEntity
import tech.illusion.inkspace.data.LibraryItem

/**
 * 二次确认的状态机与两支文案。
 *
 * 删除**不可逆**，而它在真机上只能人工验（射线点击测不到）。所以判定全在 [DeleteFlow] /
 * [deleteConfirmMessage] 里，composable 只负责把它画出来。
 */
class DeleteFlowTest {

    private val bookTarget = DeleteTarget.Book(bookId = "abc123", displayName = "三体")
    private val failureTarget =
        DeleteTarget.Failure(sourcePath = "/sdcard/Download/broken.txt", displayName = "broken.txt")

    // ── 状态机 ──────────────────────────────────────────────────────────────────

    @Test
    fun aFreshFlowHasNoConfirmationOpen() {
        assertNull(DeleteFlow().pending)
    }

    /**
     * ★ 确认框记住的是**值**，不是"当前高亮的那一格"。
     *
     * 书库列表是 `BookRepository.library()` 的 `Flow`，它在**任何**一次 `books`/`progress`
     * 表变动时重发（那个查询 JOIN 了 `progress`，所以一次 10 秒的定时 flush 就够）。
     * 若确认框只记下标或"当前项"，一次重排就会让"是的，删掉"落到另一本书上。
     */
    @Test
    fun theConfirmationRemembersTheTargetItWasOpenedWith() {
        val flow = DeleteFlow().asked(bookTarget)
        assertEquals(bookTarget, flow.pending)
        // id 与名字都是当时抓下来的那一份，列表怎么重排都无关。
        assertEquals("abc123", (flow.pending as DeleteTarget.Book).bookId)
    }

    @Test
    fun cancellingClosesTheConfirmationWithoutYieldingATarget() {
        val flow = DeleteFlow().asked(bookTarget).dismissed()
        assertNull(flow.pending)
        assertNull("取消之后还能确认出一个目标来", flow.confirmed().second)
    }

    @Test
    fun confirmingYieldsTheTargetAndClosesTheConfirmation() {
        val (next, target) = DeleteFlow().asked(bookTarget).confirmed()
        assertEquals(bookTarget, target)
        assertNull("确认之后确认框还开着", next.pending)
    }

    /**
     * ★ 确认按钮不许生效两次。空间容器里射线点击落两下不是稀奇事，而 `AlertDialog` 走独立
     * window，关闭动画期间第二下能不能进来**没在真机上验过**。
     *
     * 变异对照：把 `confirmed()` 写成 `this to pending`（不清空）⇒ 本条红，
     * 第二个分量仍是那本书 ⇒ 删除会被调用两次。
     *
     * ⚠️ 这条守卫的**必要性**（真机上到底会不会落两下）哨兵状态：无。它是构造上的廉价保险。
     */
    @Test
    fun confirmingTwiceYieldsTheTargetOnlyOnce() {
        val (afterFirst, first) = DeleteFlow().asked(bookTarget).confirmed()
        assertEquals(bookTarget, first)
        assertNull("第二次确认还能拿到目标 ⇒ 删除会跑两遍", afterFirst.confirmed().second)
    }

    @Test
    fun confirmingWithNothingPendingYieldsNothing() {
        assertNull(DeleteFlow().confirmed().second)
    }

    /** 两个菜单同时开着时，"最后点的那个"就是用户当前的意图。忽略会让第二次点击看起来没反应。 */
    @Test
    fun askingAgainReplacesTheTargetInsteadOfBeingIgnored() {
        val flow = DeleteFlow().asked(bookTarget).asked(failureTarget)
        assertEquals(failureTarget, flow.pending)
    }

    // ── 从列表项算目标 ──────────────────────────────────────────────────────────

    @Test
    fun aBookRowBecomesABookTargetCarryingItsId() {
        val row = LibraryItem.Book(
            book = BookEntity(
                id = "hash-of-content",
                title = "三体",
                author = "刘慈欣",
                format = "txt",
                filePath = "/files/books/hash-of-content.txt",
                importedAt = 1,
                lastReadAt = null,
            ),
            percent = 0.3f,
        )
        assertEquals(
            DeleteTarget.Book(bookId = "hash-of-content", displayName = "三体"),
            deleteTargetOf(row),
        )
    }

    /**
     * 空书名的书：显示名走 [displayTitle]，回落到**源文件名**。
     *
     * ⚠️ **绝对不能**回落到 `filePath` —— 那是内容哈希，确认框会问用户
     * "确定要删除《3a5f…64 位十六进制…》吗"。字面量 `novel` 就是这条的证据。
     */
    @Test
    fun aBookWithABlankTitleIsNamedAfterItsSourceNotItsHashedCopy() {
        val row = LibraryItem.Book(
            book = BookEntity(
                id = "3a5f00",
                title = "",
                author = null,
                format = "txt",
                filePath = "/files/books/3a5f00.txt",
                importedAt = 1,
                lastReadAt = null,
                addedAtSourcePath = "/sdcard/Download/novel.txt",
            ),
            percent = null,
        )
        assertEquals("novel", deleteTargetOf(row).displayName)
    }

    /** 失败项的身份是 `sourcePath`（它没有 bookId —— 哈希从未算出来过）。 */
    @Test
    fun aFailureRowBecomesAFailureTargetCarryingItsSourcePath() {
        val row = LibraryItem.Failure(
            ImportFailureEntity(
                sourcePath = "/sdcard/Download/broken.txt",
                fileName = "broken.txt",
                reason = "这个文件里没有可读的文字。",
                reasonClass = "Blank",
                failedAt = 1,
            ),
        )
        assertEquals(failureTarget, deleteTargetOf(row))
    }

    // ── 文案 ────────────────────────────────────────────────────────────────────

    /**
     * ★ spec §3.5 逐字要求的那句话：「删除确认文案需说明「卸载应用会一并清除书库」」。
     *
     * 这条是把 spec 的一句文案要求变成**可执行**断言的最便宜办法 —— 否则它只是散文。
     * 断言用**字面量**而不是 `DeleteText.UNINSTALL_WARNING`：拿常量去在拼了同一个常量的
     * 串里找它，鉴别力为零（改常量取值时红集是空的）。
     */
    @Test
    fun theBookDeletionMessageCarriesTheUninstallWarning() {
        val message = deleteConfirmMessage(bookTarget)
        assertTrue("确认文案里没有那句卸载提示：$message", message.contains("卸载应用会一并清除书库"))
    }

    /**
     * 失败卡那一支**不带**卸载提示：它删的不是书，那句话在这里不相干。
     *
     * 这条与上一条**必须成对**。只写上一条时，"把卸载提示无条件拼到两支上"这个写法红不了。
     */
    @Test
    fun theFailureMessageDoesNotCarryTheUninstallWarning() {
        val message = deleteConfirmMessage(failureTarget)
        assertFalse("移除一条失败记录不该提卸载：$message", message.contains("卸载应用"))
    }

    /**
     * ★ 失败卡的文案**必须承诺不动用户的原文件**。
     *
     * 失败项的 `sourcePath` 指向的是**用户自己的书**（导入在复制之前就失败了，没有副本）。
     * 若这一支沿用书籍那句话，用户读到的是"这本书的文件会从 InkSpace 里删掉" ——
     * 他会以为点下去就丢文件，于是永远不敢清掉那张卡，缺陷照旧。
     */
    @Test
    fun theFailureMessagePromisesNotToTouchTheUsersOwnFile() {
        val message = deleteConfirmMessage(failureTarget)
        assertTrue("没说清原文件不会被删：$message", message.contains("原文件不会被删除"))
        assertFalse("失败卡没有副本可删，别说要删副本：$message", message.contains("副本"))
    }

    @Test
    fun bothMessagesNameTheThingBeingDeleted() {
        assertTrue(deleteConfirmMessage(bookTarget).contains("三体"))
        assertTrue(deleteConfirmMessage(failureTarget).contains("broken.txt"))
    }

    /** 面向用户的文案里不许有 Markdown 记号 —— `Text` 会把它们原样画出来。 */
    @Test
    fun neitherMessageLeaksMarkdownMarkup() {
        for (target in listOf<DeleteTarget>(bookTarget, failureTarget)) {
            val message = deleteConfirmMessage(target)
            assertFalse("文案里漏了 Markdown 粗体记号：$message", message.contains("**"))
        }
    }

    @Test
    fun theTwoTargetsGetDifferentTitles() {
        assertEquals(DeleteText.TITLE_BOOK, deleteConfirmTitle(bookTarget))
        assertEquals(DeleteText.TITLE_FAILURE, deleteConfirmTitle(failureTarget))
        // 两支的标题必须真的不同，否则用户分不出自己在删哪一种东西。
        assertFalse(deleteConfirmTitle(bookTarget) == deleteConfirmTitle(failureTarget))
    }
}
