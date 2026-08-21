package tech.illusion.inkspace.import

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tech.illusion.inkspace.BookFileMissingException
import tech.illusion.inkspace.BookFileUnreadableException
import tech.illusion.inkspace.EmptyBookFileException
import tech.illusion.inkspace.book.TxtParser
import tech.illusion.inkspace.book.UnsupportedBookFormatException
import java.io.File

/**
 * [BookRejection] 的分类判据。
 *
 * 这些用例断言的是**类 + 完整 message**，不是"抛了个异常"：后者对"报错了但报的是别的原因"
 * 零鉴别力，而本文件要守的恰恰是**分类**正确（`book-core-contracts.md` §5.1）。
 *
 * 与 `AppNavigatorTest` 的分工：
 *
 * - 本文件测**判据本体**（`BookRejection.of` 直接调用，不经导航）。
 * - `AppNavigatorTest` 里 `aMissingFileIsNotReportedAsAWrongFormat` /
 *   `anEmptyFileIsNotReportedAsAWrongFormat` /
 *   `aBinaryFileRenamedToTxtIsRejectedAsNotAText` 测**完整 `open` 路径**（判据 + 展示文案 +
 *   "没走到构造 ViewModel/哈希那一步"）。
 * - `theImportPathAndTheOpenPathClassifyTheSameFileIdentically`（也在 `AppNavigatorTest`，
 *   因为它需要一个 navigator）钉住两条路径**没有分岔**。
 *
 * ⚠️ 本文件**不动 `sniff` 的判据**，一个字节都不动：`book-core` 那两条
 * `KNOWN LIMITATION` 用例（ASCII 密集容器格式仍被当书打开）看管着阈值 0.3，
 * 收紧成 0.1 会**恰好**打红它们。抽取分类不是改判据的许可。
 */
class BookRejectionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** NUL 比例 5/8 = 0.625 > 0.3，且开头两字节不是 UTF-16 BOM，所以 `looksLikeText` 走字节口径。 */
    private fun nulDenseBytes() = ByteArray(4096) { i -> if (i % 8 < 5) 0 else (i % 250 + 1).toByte() }

    // ── R1..R3：三个成因、三个不同的类，逐字比 message ────────────────────────────

    /**
     * **R1：文件不在了 ≠ 格式不对。**
     *
     * `de389cd` 修掉的那个 bug 的正面用例：`sniff` 对"不是常规文件"也返回 `false`，直接映射成
     * "格式不支持"就会对点开一本刚被 `rm` 掉的书的用户**说错话**。
     *
     * 变异对照（M2 Task 4 实测，⚠️ **原先这里写的因果是错的**）：删掉 [BookRejection.of] 的
     * `!file.isFile ->` 那一行 ⇒ **落到 `length() == 0L`，不是落到 `else`**（不存在的文件
     * `length()` 也返回 `0`，这正是 [theBranchOrderIsLoadBearingBecauseAMissingFileAlsoHasZeroLength]
     * 那条顺序哨兵的前提）。于是类变成 `EmptyBookFileException`、message 变成
     * "这个文件是空的（0 字节），没有内容可读。" ⇒ 红。实测失败消息：
     * `类必须恰为 BookFileMissingException，实际：tech.illusion.inkspace.EmptyBookFileException`。
     *
     * 这一格全 `:app` **红 8 条**。原文说的"落到 `else`、变成'内容不像文字'"要 `length()`
     * 也一起被改坏才成立 —— 别照它推理。
     */
    @Test
    fun aMissingFileIsClassifiedAsBookFileMissing() {
        val vanished = File(tmp.root, "刚刚被删掉的书.txt")
        assertFalse("夹具前提：这个文件必须真的不存在", vanished.exists())

        val rejection = BookRejection.of(vanished)

        assertEquals(
            "类必须恰为 BookFileMissingException，实际：${rejection::class.java.name}",
            BookFileMissingException::class.java,
            rejection::class.java,
        )
        assertEquals(
            "message 必须逐字是既有那句面向用户的中文",
            "打不开这个文件——它可能已被移走或删除，也可能根本不是一个普通文件。请回到书架刷新一次再试。",
            rejection.message,
        )
    }

    /**
     * **R2：0 字节 ≠ 格式不对。** 一个 0 字节的 `.txt` 是一个**没有内容**的文本文件。
     *
     * 变异对照：把 `file.length() == 0L` 改成 `file.length() < 0L`（恒假）⇒ 落到 `else` ⇒ 红。
     */
    @Test
    fun aZeroByteFileIsClassifiedAsEmptyBookFile() {
        val empty = tmp.newFile("一个字都没有.txt")
        assertEquals("夹具前提：必须是 0 字节", 0L, empty.length())

        val rejection = BookRejection.of(empty)

        assertEquals(
            "类必须恰为 EmptyBookFileException，实际：${rejection::class.java.name}",
            EmptyBookFileException::class.java,
            rejection::class.java,
        )
        assertEquals(
            "message 必须逐字",
            "这个文件是空的（0 字节），没有内容可读。",
            rejection.message,
        )
    }

    /**
     * **R3：其余的 `false` 归到"内容不像文字"。** 这一支就是那条残余耦合本身
     * （见 [BookRejection] 的 KDoc"残余耦合"一节）。
     *
     * 变异对照：把 `else` 分支换成 `throw IllegalStateException(...)` ⇒ 红（抛异常而非断言失败）。
     */
    @Test
    fun anythingElseIsClassifiedAsUnsupportedFormat() {
        val binary = tmp.newFile("看起来像书.txt")
        binary.writeBytes(nulDenseBytes())

        val rejection = BookRejection.of(binary)

        assertEquals(
            "类必须恰为 UnsupportedBookFormatException，实际：${rejection::class.java.name}",
            UnsupportedBookFormatException::class.java,
            rejection::class.java,
        )
        assertEquals(
            "message 必须逐字",
            "它看起来不是纯文本文件（内容不像文字）。InkSpace 现在只能打开 TXT，" +
                "请确认这个文件没有被改成 .txt，或先转换成纯文本再试。",
            rejection.message,
        )
    }

    /**
     * **顺序哨兵：`!isFile` 必须排在 `length() == 0L` 之前，否则会说假话。**
     *
     * 这条守的是一个抽取前**没有任何用例覆盖**的性质：一个**不存在**的文件，`length()` 同样
     * 返回 `0`。所以两个分支反过来排的话，缺失文件会被分类成 [EmptyBookFileException]，
     * 用户看到"这个文件是空的（0 字节）"——那不是"不够具体"，那是**假话**（文件根本不在，
     * 谈不上它有几个字节）。[BookRejection] 那条"每个分支都是独立为真的事实"的性质，
     * 正是靠这个顺序才成立。
     *
     * 变异对照：把 [BookRejection.of] 的前两个分支交换 ⇒ 本条变红，失败消息是
     * "缺失文件不得被说成 0 字节"。⚠️ 注意 [aMissingFileIsClassifiedAsBookFileMissing]
     * **也会**在那个变异下变红——本条的价值不在"多红一条"，而在**红的时候把原因说清楚**：
     * 前者只会说"类不对"，本条会说"它把不存在说成了空"。
     */
    @Test
    fun theBranchOrderIsLoadBearingBecauseAMissingFileAlsoHasZeroLength() {
        val vanished = File(tmp.root, "不存在.txt")
        assertFalse("夹具前提：文件不存在", vanished.exists())
        assertEquals(
            "夹具前提（也是本条存在的理由）：不存在的文件 length() 也是 0",
            0L,
            vanished.length(),
        )

        val rejection = BookRejection.of(vanished)

        assertFalse(
            "缺失文件不得被说成 0 字节——那是假话，不只是不够具体。实际：${rejection.message}",
            rejection.message!!.contains("0 字节"),
        )
        assertEquals(
            BookFileMissingException::class.java,
            rejection::class.java,
        )
    }

    // ── R4：闸门分不出来，分类器分得出来 ────────────────────────────────────────

    /**
     * **R4：`sniff` 把三个成因塌成同一个 `false`，而 [BookRejection.of] 把它们分成三个类。**
     *
     * 这是 `AppNavigatorTest` 里那条
     * `the sniff gate cannot tell these three apart - hence open classifies first`
     * 的**姊妹条**，钉住互补的那一半。两条都留着，理由不同：
     *
     * - 那条断言"闸门自己分不出来"（三个 `false` + 一个 `true` 的反向对照），
     *   它是**残余耦合**的可执行文档，住在 `AppNavigator` 的测试里因为它守的是 `open` 路径的
     *   前提（"`sniff` 必须**返回 `false` 而不是抛**"，见那条用例的 KDoc）。
     * - 本条断言"分类器**确实**分得出来，而且分出来的是三个**互不相同**的类"——
     *   `assertEquals(3, distinct.size)` 这一句是关键：只断言"每个各自是什么类"的三条用例
     *   （R1/R2/R3）对"两个类被合并成一个"是**分别**变红，而本条把"三类必须互不相同"
     *   变成一个可读的单点。
     *
     * ⚠️ 本条**不修改也不复制** `sniff` 的判据，只是把它当黑盒问四次。
     *
     * ### ★ M2 Task 11 补了第四个成因：**读不动**（分类器 3 类 → 4 类）
     *
     * 那一支是审查项：设备实测未授权时 `isFile` 为 `true`、`length()` 是真实长度，于是这样的
     * 文件穿过前两道闸落到 `else`，被说成"内容不像文字"——**说错**。新分支
     * [BookRejection.of] 的 `!readsAtLeastOneByte` + 新类
     * [tech.illusion.inkspace.BookFileUnreadableException] 修的就是它。
     *
     * ⚠️ **但第四格问不了 `sniff`，而且这不是笔误。** `TxtParser.sniff` 的第二行是
     * `readBytesUpTo(4096)`，它直通 `inputStream()` ⇒ 对读不动的文件 `sniff` **抛异常**
     * 而不是返回 `false`。所以上面那三条 `assertFalse` 只能是三条；第四格改成断言
     * "它抛了"。**这正是 `BookImporter` 第 ② 步（`probeReadable` 前置）与
     * `AppNavigator.sniffOrClassify` 存在的全部理由**——若第四格也只是返回 `false`，
     * 那两处都不必要。
     *
     * 派发把这条写成"补一行、`distinct().size` 从 3 改 4"。前半对，后半也对，
     * 但**它没提第四格的 `sniff` 会抛**——照那句字面写会得到一条抛异常而非变红的用例。
     */
    @Test
    fun theSniffGateCannotTellTheseThreeApartButTheClassifierCan() {
        val parser = TxtParser()

        val missing = File(tmp.root, "不存在.txt")
        val empty = tmp.newFile("空的.txt")
        val binary = tmp.newFile("二进制.txt")
        binary.writeBytes(nulDenseBytes())
        val unreadable = tmp.newFile("读不动.txt")
        unreadable.writeBytes("内容其实是好的，只是读不到。\n".toByteArray())
        val text = tmp.newFile("正常.txt")
        text.writeBytes("第一段\n\n第二段\n".toByteArray())

        assertTrue(
            "夹具前提：这个平台必须真的支持撤销读权限，否则第四格零鉴别力",
            unreadable.setReadable(false, false),
        )
        try {
            assertFalse("文件不存在 ⇒ sniff false（成因①）", parser.sniff(missing))
            assertFalse("零字节 ⇒ sniff false（成因②）", parser.sniff(empty))
            assertFalse("内容不像文本 ⇒ sniff false（成因③）", parser.sniff(binary))
            assertTrue(
                "读不动 ⇒ sniff **抛**而不是返回 false（成因④）。这就是 probeReadable 前置的理由",
                runCatching { parser.sniff(unreadable) }.isFailure,
            )
            assertTrue("反向对照：正常文本必须 true，否则上面几条零鉴别力", parser.sniff(text))

            // 夹具前提：成因④ 必须真的穿过前两道闸，否则这一格测的是别的东西。
            assertTrue("④ 的 isFile 必须仍为 true", unreadable.isFile)
            assertTrue("④ 的 length() 必须仍是真实字节数", unreadable.length() > 0L)

            val classes = listOf(missing, empty, binary, unreadable)
                .map { BookRejection.of(it)::class.java }
            assertEquals(
                "分类器必须把这四个成因分成四个**互不相同**的类，实际：${classes.map { it.simpleName }}",
                4,
                classes.distinct().size,
            )
            assertEquals(
                "而且恰好是这四个类，按这个顺序",
                listOf(
                    BookFileMissingException::class.java,
                    EmptyBookFileException::class.java,
                    UnsupportedBookFormatException::class.java,
                    BookFileUnreadableException::class.java,
                ),
                classes,
            )
        } finally {
            unreadable.setReadable(true, true)
        }
    }

    /**
     * ★ **不可读那一支的两句文案，逐字，两支都钉。**
     *
     * 这条与上面那条的分工：那条钉"是四个不同的类"，本条钉"跟用户说的那句话对不对"。
     * 两支必须分开钉——它们的**下一步动作不同**（一支要跳系统设置，一支明确不要），
     * 而只钉类名对"两支文案调换了"零鉴别力。
     *
     * 变异对照：把 [tech.illusion.inkspace.BookFileUnreadableException] 里那个
     * `if (storagePermissionMissing)` 的两支交换 ⇒ 本条红两次
     * （两个 `assertEquals` 各一次），而 R4 与 R5 全绿——**这正是本条存在的理由**。
     */
    @Test
    fun theUnreadableBranchSaysDifferentThingsDependingOnWhetherPermissionIsMissing() {
        val locked = tmp.newFile("没有权限读的书.txt")
        locked.writeBytes("内容其实是好的，只是读不到。\n".toByteArray())
        assertTrue("夹具前提：平台支持撤销读权限", locked.setReadable(false, false))
        try {
            val denied = BookRejection.of(locked, storageGranted = { false })
            val granted = BookRejection.of(locked, storageGranted = { true })

            assertEquals(BookFileUnreadableException::class.java, denied::class.java)
            assertEquals(BookFileUnreadableException::class.java, granted::class.java)

            assertEquals(
                "未授权那一支必须指向「允许访问全部文件」——跳转由权限门做，本类不起 Intent",
                "读不到这个文件——InkSpace 还没有「访问全部文件」的权限。请先允许 InkSpace 访问全部文件，再回来重试。",
                denied.message,
            )
            assertEquals(
                "已授权那一支**不得**引导去系统设置：权限已经给了，跳过去只会让人困惑",
                "读不到这个文件，它可能已被移走或删除，也可能在一个 InkSpace 打不开的目录里。",
                granted.message,
            )
            assertFalse(
                "已授权那一支不许提权限二字，否则用户会白跑一趟设置。实际：${granted.message}",
                granted.message!!.contains("权限"),
            )
        } finally {
            locked.setReadable(true, true)
        }
    }

    // ── R6：分类器不是 sniff 的镜像 ─────────────────────────────────────────────

    /**
     * **R6：故意反着用——把一个 `sniff` 会放行的文件交给分类器。**
     *
     * 钉住 [BookRejection] 的核心性质："每个分支都是关于这个文件**独立为真**的事实"。
     * 分类器**从不调用 `sniff`**（它的签名里只有一个 `File`，结构上就调不到），所以它对
     * 一个正常文本文件不会崩、不会返回 null，只会退化成**不够具体**——落到 `else`、
     * 说"内容不像文字"。
     *
     * ⚠️ 对这个输入来说 `else` 给的答案**并不为真**，这不矛盾：那条"说不出假话"的性质
     * 适用范围是「**被 `sniff` 拒收的文件**」，而两个**正分支**（缺失 / 0 字节）在任何输入上
     * 都为真。本条守的是"误用的后果是钝，不是崩"这一半。
     *
     * 变异对照：把 `else` 改成 `error("sniff said false")` ⇒ 红（抛 `IllegalStateException`）。
     */
    @Test
    fun theClassifierIsNotAMirrorOfSniffAndReEvaluatesEachFact() {
        val healthy = tmp.newFile("一本正常的书.txt")
        healthy.writeBytes("第一章 开始\n\n正文第一段。\n".toByteArray())
        assertTrue(
            "夹具前提：sniff 放行它——本条正是要反着用分类器",
            TxtParser().sniff(healthy),
        )

        val rejection = BookRejection.of(healthy)

        assertNotNull("误用不得返回 null", rejection)
        assertEquals(
            "误用的后果必须是退化成最钝的那一类，而不是崩",
            UnsupportedBookFormatException::class.java,
            rejection::class.java,
        )
    }

    // ── 已知边界 ───────────────────────────────────────────────────────────────

    /**
     * **已知边界，不是期望行为，也不要顺手去修。** 完整论证见 [BookRejection] 的 KDoc
     * 里那节 `KNOWN LIMITATION：BlankBookFileException 在导入期检测不到`。
     *
     * 导入期**可达**的拒收类恰是四类：`BookFileMissingException` / `EmptyBookFileException` /
     * `UnsupportedBookFormatException`（三者经 [BookRejection.of]）+ `BookTooLargeException`
     * （由 `parseMeta` 的大小守卫抛）。**`BlankBookFileException` 抓不到**，因为它的判据是
     * `parse().blocks.isEmpty()`，而**导入只跑 `parseMeta`**。
     *
     * 于是一个只含空白字符的 `.txt` 会被**导入成功**、在书库里留下一张卡片，而用户点开它
     * 必然失败——**一张永远打不开的卡片**。这明知违反了
     * `book-core-contracts.md` §5.2 第 3 条 /（同一句话）`BookParser.parseMeta` 的 `@throws`
     * 那句「书库里多一张永远打不开的卡片，比当场报错更糟」的**精神**。
     * 本轮不修，因为三条候选修法都要动 `parseMeta`（快路径）与 `parse`（慢路径）的分工，
     * 那是架构决定而不是补丁。
     *
     * 下面四条断言把这条边界的**每一环**都钉住，所以谁修掉它，这里会变红：
     *
     * 1. 不是 0 字节 ⇒ 走不到 `EmptyBookFileException` 那道闸；
     * 2. `sniff` 放行 ⇒ 导入通道**根本不会去问** [BookRejection]；
     * 3. `parseMeta` **不抛** ⇒ 导入成功，书库多一张卡片；
     * 4. `parse().blocks` 为空 ⇒ 打开路径**必然**拒收（那一侧由
     *    `AppNavigatorTest.aWhitespaceOnlyFileIsRejectedInsteadOfOpeningABlankPage` 钉住）。
     *
     * **谁将来修掉它，请连同 [BookRejection] 里那段注释一起改，而不是把断言调宽松。**
     */
    @Test
    fun `KNOWN LIMITATION - a whitespace only file imports fine and can never be opened`() {
        val blank = tmp.newFile("只有空行.txt")
        blank.writeBytes("\n\n   \t\n\n".toByteArray())
        val parser = TxtParser()

        assertTrue("① 不是 0 字节，走不到 EmptyBookFileException 那道闸", blank.length() > 0L)
        assertTrue("② sniff 放行 ⇒ 导入通道根本不会去问 BookRejection", parser.sniff(blank))

        // ③ 导入只跑 parseMeta，而它对这个文件不抛 —— 于是书库多一张卡片。
        val meta = parser.parseMeta(blank)
        assertEquals("③ parseMeta 成功，书名照常取自文件名", "只有空行", meta.title)

        // ④ 而打开路径必然拒收：判据在 parse 之后，导入期拿不到这个产物。
        assertTrue(
            "④ parse 解出 0 块 ⇒ 打开必然抛 BlankBookFileException。这就是那张永远打不开的卡片",
            parser.parse(blank).blocks.isEmpty(),
        )
    }
}
