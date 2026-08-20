package tech.illusion.inkspace

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.BookMeta
import tech.illusion.inkspace.book.BookParser
import tech.illusion.inkspace.book.Paragraph
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.TxtParser
import tech.illusion.inkspace.data.ProgressDao
import tech.illusion.inkspace.data.ProgressEntity
import tech.illusion.inkspace.data.ProgressRepository
import java.io.File

/**
 * `AppRoot` 的接线哨兵 —— 关掉"`AppNavigator` 测得再好、调用它的那几行写错就全绿"这个缺口。
 *
 * 为什么必须是 instrumented：`AppRoot` 是 composable，它的分支切换、`LaunchedEffect` 的定时
 * 循环、以及 `flushScope` 取自哪一层 `remember`，在纯 JVM 下都没有可断言的时序。
 * `AppNavigatorTest` 覆盖的是导航器本身，覆盖不到"谁来调它"。
 *
 * 三条断言各自对应一处**静默**失败：
 * 1. [shelfAndReaderBranchesAreWiredToNavigatorState] —— 分支接反 / 接成常量；
 * 2. [theBackPillCallsNavigatorBackRatherThanLocalState] —— "‹ 书架"只改本地状态；
 * 3. [leavingTheReaderPersistsThePendingAnchor] —— 离开阅读器时 `onDispose` 那次落盘没执行。
 *    注意它**不**守 `flushScope` 取自哪一层：那条试过，变异下不红，见该方法 KDoc。
 *
 * 另有两条：
 * - [theFlushTimerSurvivesOneTransientDatabaseFailure] 守定时落盘的 `runCatching`；
 * - [leavingAndReopeningABookKeepsItsPosition] 是 M1 验收准则 6 的设备哨兵，走真实
 *   [TxtParser] + 真实 [ProgressRepository] + 真实书架点击，跑完"打开 A → 翻页 → 回书架 →
 *   打开 B → 回书架 → 再打开 A"整条回路。这条回路此前只有 JVM 哨兵。
 *
 * 全类共 5 条。**核实条数请直数 `@Test`**：Task 12 自己的一个 patch 吞掉过一个 `@Test`，
 * 症状是 "Starting 4 tests"（少一条）而**不是**变红。
 */
class AppRootWiringInstrumentedTest {

    @get:Rule
    val rule = createComposeRule()

    /**
     * 记账 DAO：可让**前 n 次** upsert 抛异常，其余正常。
     *
     * [suspendBeforeWrite] 是 [leavingTheReaderPersistsThePendingAnchor] 的
     * **承重开关**。`ReaderScreen` 用 `CoroutineStart.UNDISPATCHED` 启动那次落盘，若 DAO 一路
     * 不挂起，整个 `flush` 会在 `onDispose` 内**同步跑完**，于是 `flushScope` 是否已被取消
     * 根本观测不到——实测：不带这个开关时，把 `flushScope` 挪进阅读器分支**五条全绿**。
     * 让写入前真的挂起一次，协程才会 park，作用域的取消才有机会生效。
     */
    private class RecordingDao(
        private var failFirst: Int = 0,
        private val suspendBeforeWrite: Boolean = false,
    ) : ProgressDao {
        val upsertAttempts = mutableListOf<ProgressEntity>()
        private val rows = mutableMapOf<String, ProgressEntity>()

        override suspend fun upsert(progress: ProgressEntity) {
            if (suspendBeforeWrite) delay(50)
            upsertAttempts += progress
            if (failFirst > 0) {
                failFirst--
                throw IllegalStateException("transient database failure (test)")
            }
            rows[progress.bookId] = progress
        }

        override suspend fun byBook(bookId: String): ProgressEntity? = rows[bookId]
    }

    private class FakeParser(private val book: ParsedBook) : BookParser {
        override fun sniff(file: File) = true
        override fun parseMeta(file: File) = book.meta
        override fun parse(file: File) = book
    }

    private fun bookOf(paragraphs: Int): ParsedBook = ParsedBook(
        meta = BookMeta(title = "fixture", format = BookFormat.TXT, charset = "UTF-8"),
        chapters = emptyList(),
        blocks = List(paragraphs) { Paragraph("第 $it 段。" + "文字".repeat(40)) },
    )

    private val created = mutableListOf<File>()

    @After
    fun cleanUp() {
        created.forEach { it.delete() }
    }

    /**
     * 等到节点真的进了组合再点。`waitUntil { state.reader == null }` 在状态翻转的那一刻就返回，
     * 而书架的 `LazyColumn` 此时可能还没把行组合出来——直接点会报
     * "could not find any node"，那是夹具竞态，不是产品缺陷。
     */
    private fun clickWhenReady(text: String) {
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText(text).performClick()
    }

    private fun externalFile(name: String, content: String): File {
        val dir = InstrumentationRegistry.getInstrumentation()
            .targetContext.getExternalFilesDir(null)!!
        return File(dir, name).also {
            it.writeText(content)
            created += it
        }
    }

    // ── 哨兵 (a)：定时落盘的 runCatching ────────────────────────────────────────

    /**
     * **一次瞬时数据库故障不得让定时落盘永久停摆。**
     *
     * `AppRoot` 的定时循环是 `while (true) { delay(10s); runCatching { vm.flush() } }`。
     * `ProgressRepository.flush` 按契约第 4 条**故意不吞异常**，所以少了 `runCatching`，
     * 第一次异常就会终止整个 `LaunchedEffect`——之后再也不落盘，而且**没有任何征兆**。
     *
     * 变异对照：删掉 `AppRoot.kt` 那句 `runCatching`，upsert 尝试次数从 2 掉到 1，本条变红。
     */
    @Test
    fun theFlushTimerSurvivesOneTransientDatabaseFailure() {
        val dao = RecordingDao(failFirst = 1)
        val repo = ProgressRepository(dao)
        val navigator = AppNavigator(
            parser = FakeParser(bookOf(40)),
            progressRepo = repo,
            bookIdOf = { "fixture-id" },
        )
        runBlocking { navigator.open(File("fixture.txt")) }
        // 待写值：让每一次 flush 都真的有活干。第一次 upsert 抛异常后 CAS 不清空，
        // 所以第二次 tick 仍然看得到它。
        repo.record("fixture-id", Anchor(3, 0), 0.1f)

        rule.mainClock.autoAdvance = false
        rule.setContent { AppRoot(navigator = navigator) }
        rule.mainClock.advanceTimeBy(25_000)

        assertEquals(
            "定时落盘应在第一次数据库异常后继续（10s 与 20s 各一次），" +
                "实际尝试=${dao.upsertAttempts.size}",
            2,
            dao.upsertAttempts.size,
        )
    }

    // ── 哨兵 (b)：AppRoot 接线 ─────────────────────────────────────────────────

    /** `state.reader == null` 组合书架，非空组合阅读器。分支接反或写成常量即变红。 */
    @Test
    fun shelfAndReaderBranchesAreWiredToNavigatorState() {
        val navigator = AppNavigator(
            parser = FakeParser(bookOf(40)),
            progressRepo = ProgressRepository(RecordingDao()),
            bookIdOf = { "fixture-id" },
        )
        rule.setContent { AppRoot(navigator = navigator) }

        rule.onNodeWithText("书架（开发版）").assertExists()
        rule.onNodeWithText("‹ 书架").assertDoesNotExist()

        runBlocking { navigator.open(File("fixture.txt")) }
        rule.waitForIdle()

        rule.onNodeWithText("‹ 书架").assertExists()
        rule.onNodeWithText("书架（开发版）").assertDoesNotExist()
    }

    /** "‹ 书架"必须调到 `navigator.back()`，而不是只改一个本地 `remember`。 */
    @Test
    fun theBackPillCallsNavigatorBackRatherThanLocalState() {
        val navigator = AppNavigator(
            parser = FakeParser(bookOf(40)),
            progressRepo = ProgressRepository(RecordingDao()),
            bookIdOf = { "fixture-id" },
        )
        runBlocking { navigator.open(File("fixture.txt")) }
        rule.setContent { AppRoot(navigator = navigator) }
        rule.waitForIdle()
        assertNotNull("前置条件：应当先在阅读器里", navigator.state.value.reader)

        rule.onNodeWithText("‹ 书架").performClick()
        rule.waitUntil(5_000) { navigator.state.value.reader == null }

        assertNull("点击'‹ 书架'必须让导航器状态回到书架", navigator.state.value.reader)
        rule.onNodeWithText("书架（开发版）").assertExists()
    }

    /**
     * **离开阅读器必须真的把待写锚点落盘。**
     *
     * 守的是 `ReaderScreen` 的 `onDispose` 那次 flush 确实执行到了写库——它是"退出重进位置不丢"
     * 的第二道防线（第一道是 `AppNavigator.open`/`back` 里的 await flush）。
     *
     * ### ⚠️ 它**不是** `flushScope` 取自哪一层的哨兵（实测否证，别再声称）
     *
     * 本轮试过把它做成那条哨兵，失败了。变异 M2 = 把 `rememberCoroutineScope()` 从 `AppRoot`
     * 顶层挪进阅读器分支内部（`Column` 之前），**五条全绿**，两种 DAO 都是：
     *
     * - 不挂起的 DAO：`CoroutineStart.UNDISPATCHED` 让整个 `flush` 在 `onDispose` 内**同步跑完**，
     *   作用域有没有被取消根本没机会生效；
     * - 写入前 `delay(50)` 真的挂起的 DAO（[RecordingDao.suspendBeforeWrite]，本条现在就用它）：
     *   仍然全绿——挂起点之后的恢复跑在了作用域取消生效之前。
     *
     * ⇒ **Task 11 判定的"`flushScope` 位置无可执行断言"仍然成立**，instrumented 侧也没绕过去。
     * 那条不变量目前只由 `ReaderScreen` 的 KDoc（"[flushScope] 填错是**静默**失败"）看管。
     * 谁要再试，请先让本条在 M2 下变红，再改它的名字。
     */
    @Test
    fun leavingTheReaderPersistsThePendingAnchor() {
        val dao = RecordingDao(suspendBeforeWrite = true)
        val repo = ProgressRepository(dao)
        val navigator = AppNavigator(
            parser = FakeParser(bookOf(40)),
            progressRepo = repo,
            bookIdOf = { "fixture-id" },
        )
        runBlocking { navigator.open(File("fixture.txt")) }
        rule.setContent { AppRoot(navigator = navigator) }
        rule.waitForIdle()

        repo.record("fixture-id", Anchor(7, 0), 0.25f)
        assertTrue("前置条件：离开前不应已经写过库", dao.upsertAttempts.isEmpty())

        rule.onNodeWithText("‹ 书架").performClick()
        rule.waitUntil(5_000) { navigator.state.value.reader == null }
        rule.waitUntil(5_000) { dao.upsertAttempts.isNotEmpty() }

        assertEquals(
            "离开阅读器时 onDispose 那次 flush 必须真的落盘",
            7,
            dao.upsertAttempts.last().blockIndex,
        )
    }

    // ── M1 验收准则 6 的设备哨兵 ───────────────────────────────────────────────

    /**
     * **书架 → 打开 A → 读 → 返回 → 打开 B → 返回 → 再打开 A，A 的位置还在。**
     *
     * 生产路径此前只有 JVM 哨兵（`AppNavigatorTest`），设备侧从未走过整条回路。
     * 这里走的是真实 [TxtParser]、真实 [ProgressRepository]、真实书架点击。
     */
    @Test
    fun leavingAndReopeningABookKeepsItsPosition() {
        val body = (1..60).joinToString("\n\n") { "第 $it 段。" + "文字".repeat(60) }
        externalFile("aa-t12-a.txt", body)
        externalFile("aa-t12-b.txt", body)

        val repo = ProgressRepository(RecordingDao())
        val navigator = AppNavigator(
            parser = TxtParser(),
            progressRepo = repo,
        )
        rule.setContent { AppRoot(navigator = navigator) }

        // ① 打开 A（真实书架点击）
        clickWhenReady("aa-t12-a")
        rule.waitUntil(10_000) { navigator.state.value.reader != null }
        val vmA = navigator.state.value.reader!!.vm
        rule.waitUntil(10_000) { vmA.state.value.page != null }

        // ② 往后翻几页
        repeat(3) {
            vmA.nextPage()
            rule.waitForIdle()
        }
        val leftAt = vmA.state.value.pageInChapter
        assertTrue("前置条件：应当已经离开第 1 页，实际 page=$leftAt", leftAt > 1)

        // ③ 返回书架 → ④ 打开 B → ⑤ 返回
        clickWhenReady("‹ 书架")
        rule.waitUntil(10_000) { navigator.state.value.reader == null }

        clickWhenReady("aa-t12-b")
        rule.waitUntil(10_000) { navigator.state.value.reader != null }
        rule.waitUntil(10_000) { navigator.state.value.reader!!.vm.state.value.page != null }
        clickWhenReady("‹ 书架")
        rule.waitUntil(10_000) { navigator.state.value.reader == null }

        // ⑥ 再打开 A —— 位置必须还在
        clickWhenReady("aa-t12-a")
        rule.waitUntil(10_000) { navigator.state.value.reader != null }
        val vmA2 = navigator.state.value.reader!!.vm
        rule.waitUntil(10_000) { vmA2.state.value.page != null }
        rule.waitUntil(10_000) { vmA2.state.value.pageInChapter == leftAt }

        assertEquals(
            "退出重进后 A 的阅读位置必须恢复到离开时那一页",
            leftAt,
            vmA2.state.value.pageInChapter,
        )
    }
}
