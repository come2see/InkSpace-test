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
     * ★ 书籍那一支必须说清**后果**：副本会删、进度会丢、不可撤销。
     *
     * ## 这条替代了原先的 `theBookDeletionMessageCarriesTheUninstallWarning`
     *
     * 那一条钉的是 spec §3.5 逐字要求的「卸载应用会一并清除书库。」。**用户在真机上看到确认框
     * 之后要求删掉那句话**（删一本书时提示"卸载会清空整个书库"是不相干的恐吓），spec §3.5 已
     * 标为撤回。断言**没有整条消失**：确认文案剩下的承重内容改由这一条与
     * [theBookDeletionMessagePromisesNotToTouchTheUsersOwnFile] 接手 —— 否则删掉那句话的同时
     * 会把"这支文案到底说了什么"整个变成散文。
     *
     * 断言用**字面量**而不是 `DeleteText` 常量：拿常量去在拼了同一个常量的串里找它，鉴别力为零
     * （改常量取值时红集是空的）。
     */
    @Test
    fun theBookDeletionMessageStatesTheConsequences() {
        val message = deleteConfirmMessage(bookTarget)
        assertTrue("没说副本会删：$message", message.contains("副本"))
        assertTrue("没说进度会丢：$message", message.contains("阅读进度"))
        assertTrue("没说不可撤销：$message", message.contains("不可撤销"))
    }

    /**
     * ★ 书籍那一支**也**必须承诺不动用户的原文件。
     *
     * 导入是**复制**进应用私有目录的，删除只删副本。用户不知道这一点 —— 他看到"这本书会被删掉"
     * 时的默认假设是"我磁盘上那个文件要没了"。这一句是在拆掉那个假设。
     *
     * 与失败卡那一支的 [theFailureMessagePromisesNotToTouchTheUsersOwnFile] 是**两条**用例：
     * 两支的措辞不同（书籍那支要在"副本会删"的对比里说，失败那支根本没有副本），
     * 合成一条会让两支被迫共用一个字面量。
     */
    @Test
    fun theBookDeletionMessagePromisesNotToTouchTheUsersOwnFile() {
        val message = deleteConfirmMessage(bookTarget)
        assertTrue("没说清原文件不会被动：$message", message.contains("原文件不会被动"))
    }

    /**
     * ★ 撤回后的**负向**哨兵：那句卸载提示**两支都不许再出现**。
     *
     * 这条是撤回本身的守卫。没有它，"把 `UNINSTALL_WARNING` 原样拼回去"这个写法红不了 ——
     * 而用户明确要求删掉它。**两支一起钉**：原先只有失败那一支有否定断言，书籍那一支是肯定的，
     * 所以撤回之后必须把书籍那一支也纳进来，否则回归只在失败支被拦住。
     */
    @Test
    fun neitherMessageMentionsUninstallingTheApp() {
        for (target in listOf<DeleteTarget>(bookTarget, failureTarget)) {
            val message = deleteConfirmMessage(target)
            assertFalse("用户已要求删掉那句卸载提示，它又回来了：$message", message.contains("卸载"))
        }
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
