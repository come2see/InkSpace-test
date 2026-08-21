package tech.illusion.inkspace

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.BookMeta
import tech.illusion.inkspace.book.BookParser
import tech.illusion.inkspace.book.Paragraph
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.TxtParser
import tech.illusion.inkspace.data.BookEntity
import tech.illusion.inkspace.data.BookRepository
import tech.illusion.inkspace.data.InkSpaceDatabase
import tech.illusion.inkspace.data.ProgressDao
import tech.illusion.inkspace.data.ProgressEntity
import tech.illusion.inkspace.data.ProgressRepository
import tech.illusion.inkspace.ui.library.LibraryText
import tech.illusion.inkspace.ui.library.LibraryTitleOrder
import java.io.File

/**
 * `AppRoot` 的接线哨兵 —— 关掉"`AppNavigator` 测得再好、调用它的那几行写错就全绿"这个缺口。
 *
 * 为什么必须是 instrumented：`AppRoot` 是 composable，它的分支切换与 `LaunchedEffect` 的定时
 * 循环在纯 JVM 下都没有可断言的时序。`AppNavigatorTest` 覆盖的是导航器本身，覆盖不到"谁来调它"。
 *
 * ## ★ Task 13 的迁移：断言从**字面文案**搬到**稳定标识符**上
 *
 * 迁移前这些哨兵压在 `DevShelfScreen` 上，判据是 `onNodeWithText("书架（开发版）")`。
 * Task 13 把那个占位页整体删掉之后：
 *
 * - `onNodeWithText("书架（开发版）").assertDoesNotExist()` 会**平凡通过** —— 页面不在了，
 *   那句话当然不存在。断言还在、还是绿的，而它守的东西已经没了。这就是"绿而空"。
 * - `onNodeWithText("书架（开发版）").assertExists()` 会变红，但它红得**没有信息**：
 *   看不出是"分支接反了"还是"换页面了"。
 *
 * ⇒ 现在两支各有一个**正向锚点**：[LibraryText.TAG_ROOT] 与 [AppRootText.TAG_READER]，
 * 都是生产常量。改文案不会让哨兵失效；删掉某一支渲染会让**正向**那条立刻变红。
 *
 * ## ★ 两条的夹具数据源整体换了：`getExternalFilesDir` → Room 的 `books` 行
 *
 * [leavingTheReaderPersistsThePendingAnchor] 与 [leavingAndReopeningABookKeepsItsPosition]
 * 原先往 `getExternalFilesDir(null)` 丢 `.txt`，因为 `DevShelfScreen` 列的是那个目录。
 * 书库页列的是 **Room 的 `books` 行**，所以夹具必须改成插 [BookEntity]。
 * 顺带修掉一个真实的坑：`connectedAndroidTest` 收尾会卸载 APK、连带删掉
 * `/sdcard/Android/data/<pkg>/files/`（M1 因此丢过全部 10 个语料文件），
 * 而现在的副本落在 `filesDir` 下的一个测试子目录里、由 [cleanUp] 自己清。
 *
 * ## 六条断言各自对应一处**静默**失败
 *
 * 1. [theFlushTimerSurvivesOneTransientDatabaseFailure] —— 定时落盘缺 `runCatching`；
 * 2. [libraryAndReaderBranchesAreWiredToNavigatorState] —— 分支接反 / 接成常量；
 * 3. [theBackPillCallsNavigatorBackRatherThanLocalState] —— "‹ 书库"只改本地状态；
 * 4. [leavingTheReaderPersistsThePendingAnchor] —— 离开阅读器那次落盘没执行。
 *    注意它**既不**守 `flushScope` 取自哪一层（Task 12 实测否证），**也不**守
 *    `ReaderScreen` 的 `onDispose`（Task 13 实测否证：删掉那句仍六条全绿）。见该方法 KDoc；
 * 5. [leavingAndReopeningABookKeepsItsPosition] —— M1 验收准则 6 的整条回路，
 *    Task 13 起走**真实 Room**（真 `ProgressDao`，不再是记账假 DAO）；
 * 6. [tappingImportOpensThePickerSlotAndTheSlotCanCloseIt] —— 「导入」按钮没接上插槽 /
 *    弹层自己维护第二份可见性状态。
 *
 * ## ★ 迁移后的鉴别力：三格变异的实测红集（emulator-5554，`am instrument`）
 *
 * | 变异 | 改了什么 | 红集 |
 * | --- | --- | --- |
 * | **M-1a** 分支接成常量 | `if (reader == null)` → `if (reader == null \|\| true)` | 1、2、3、4、5（6 绿） |
 * | **M-2** `back()` 只改本地状态 | 返回按钮的 `onClick` 换成 `wentBackLocally = true`，分支条件补上它 | 3、4、5 |
 * | **M-3** 删 `ReaderScreen.onDispose` 的 flush | 删掉那一句 | **空** ⇒ 见第 4 条的 KDoc |
 *
 * 红集写成**集合**，不写"恰好只有这几条"：别人加一条测试不该让这段话变成假话。
 *
 * ### ⚠️ 两处"变异做不出来"，如实记下
 *
 * 1. **真正的"分支反接"（两个分支体互换）不可编译**：阅读器分支需要一个**非空**的
 *    `OpenBook`，而书库分支的前提正是它为空。所以 `if (reader != null) { 书库 } else { 阅读器 }`
 *    这种写法在类型层面就不存在 —— 能做出来的最接近的活变异是 M-1a（接成常量）。
 *    ⇒ "分支接反"这个失败模式**部分地由类型系统排除**，不全靠断言。
 * 2. **`assertDoesNotExist(LibraryText.TAG_ROOT)` 那一半没有干净变异**：要让书库页在阅读器
 *    状态下也画出来，就得删掉那个 `return`，而删掉它就丢了 smart-cast，补 `!!` 之后六条里
 *    五条以 `NullPointerException` 变红 —— 那是崩溃，不是断言，对这一半零鉴别力。
 *    ⇒ 那一行断言防的是一个**类型系统已经排除**的状态；留着它成本为零，但**不要**把它
 *    算作"有哨兵看管"的一项。
 *
 * **核实条数请直数 `@Test`**：Task 12 自己的一个 patch 吞掉过一个 `@Test`，
 * 症状是 "Starting 5 tests"（少一条）而**不是**变红。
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

        /** 本文件没有用例走删除路径；实现它只为满足接口。 */
        override suspend fun deleteByBook(bookId: String): Int =
            if (rows.remove(bookId) != null) 1 else 0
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

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /**
     * 内存 Room。书库页读的是 `books` / `import_failures` / `progress` 三张真表，
     * 所以夹具给的是一个**真的**数据库，而不是一份手写的 `LibraryRow` 列表 ——
     * 后者会让"书库页真的接到了 `BookRepository`"这件事无从观测。
     */
    private lateinit var db: InkSpaceDatabase
    private lateinit var library: BookRepository

    /** 副本落 `filesDir` 下的测试子目录，见类 KDoc 的"夹具数据源"段。 */
    private val fixtureDir = File(context.filesDir, "test-books")

    @Before
    fun openDatabase() {
        db = Room.inMemoryDatabaseBuilder(context, InkSpaceDatabase::class.java).build()
        library = BookRepository(
            bookDao = db.bookDao(),
            failureDao = db.importFailureDao(),
            // titleOrder 没有默认值（Task 12 删了），所以这里必须显式注入 —— 生产侧的
            // 注入点是 AppGraph 构造 BookRepository 那一行。
            titleOrder = LibraryTitleOrder,
            // progress 同样没有默认值（本轮加的删除功能要它清那一格待写值）。
            // 这里的取值与生产一致：**同一个** ProgressRepository 实例，见 AppGraph 的 KDoc。
            progress = ProgressRepository(db.progressDao()),
        )
        fixtureDir.mkdirs()
    }

    @After
    fun cleanUp() {
        db.close()
        fixtureDir.deleteRecursively()
    }

    /**
     * 等到节点真的进了组合再点。`waitUntil { state.reader == null }` 在状态翻转的那一刻就返回，
     * 而书库的 `LazyColumn` 此时可能还没把行组合出来——直接点会报
     * "could not find any node"，那是夹具竞态，不是产品缺陷。
     */
    private fun clickWhenReady(text: String) {
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText(text).performClick()
    }

    private fun clickTagWhenReady(tag: String) {
        rule.waitUntil(10_000) {
            rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag(tag).performClick()
    }

    /**
     * 往 `books` 插一行，并在 [fixtureDir] 下落一个真实文件。
     *
     * `filePath` 指着那个真实文件：书库页点开时走的是 `AppNavigator.open(File(row.filePath))`，
     * 所以夹具必须同时提供**行**与**文件**——只插行的话，点开会拿到
     * `BookFileMissingException`，那是另一条路径。
     */
    private fun insertBook(title: String, body: String, importedAt: Long): BookEntity {
        val id = title + "-id"
        val copy = File(fixtureDir, "$id.txt").also { it.writeText(body) }
        val row = BookEntity(
            id = id,
            title = title,
            author = null,
            format = "txt",
            filePath = copy.absolutePath,
            importedAt = importedAt,
            lastReadAt = null,
            sizeBytes = copy.length(),
            addedAtSourcePath = "downloads://$title.txt",
        )
        runBlocking { db.bookDao().upsert(row) }
        return row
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
        rule.setContent { AppRoot(navigator = navigator, library = library) }
        rule.mainClock.advanceTimeBy(25_000)

        assertEquals(
            "定时落盘应在第一次数据库异常后继续（10s 与 20s 各一次），" +
                "实际尝试=${dao.upsertAttempts.size}",
            2,
            dao.upsertAttempts.size,
        )
    }

    // ── 哨兵 (b)：AppRoot 接线 ─────────────────────────────────────────────────

    /**
     * `state.reader == null` 组合书库页，非空组合阅读器。分支接反或写成常量即变红。
     *
     * ★ 两支各有一个**正向锚点**（`assertExists` 一个生产 tag）。这是 Task 13 迁移的核心：
     * 只写"另一支的东西不存在"会在页面被删掉时平凡通过，见类 KDoc。
     */
    @Test
    fun libraryAndReaderBranchesAreWiredToNavigatorState() {
        val navigator = AppNavigator(
            parser = FakeParser(bookOf(40)),
            progressRepo = ProgressRepository(RecordingDao()),
            bookIdOf = { "fixture-id" },
        )
        rule.setContent { AppRoot(navigator = navigator, library = library) }

        rule.onNodeWithTag(LibraryText.TAG_ROOT).assertExists()
        rule.onNodeWithTag(AppRootText.TAG_READER).assertDoesNotExist()

        runBlocking { navigator.open(File("fixture.txt")) }
        rule.waitForIdle()

        rule.onNodeWithTag(AppRootText.TAG_READER).assertExists()
        rule.onNodeWithTag(LibraryText.TAG_ROOT).assertDoesNotExist()
    }

    /** "‹ 书库"必须调到 `navigator.back()`，而不是只改一个本地 `remember`。 */
    @Test
    fun theBackPillCallsNavigatorBackRatherThanLocalState() {
        val navigator = AppNavigator(
            parser = FakeParser(bookOf(40)),
            progressRepo = ProgressRepository(RecordingDao()),
            bookIdOf = { "fixture-id" },
        )
        runBlocking { navigator.open(File("fixture.txt")) }
        rule.setContent { AppRoot(navigator = navigator, library = library) }
        rule.waitForIdle()
        assertNotNull("前置条件：应当先在阅读器里", navigator.state.value.reader)

        rule.onNodeWithTag(AppRootText.TAG_BACK).performClick()
        rule.waitUntil(5_000) { navigator.state.value.reader == null }

        assertNull("点击返回必须让导航器状态回到书库", navigator.state.value.reader)
        // 正向锚点：光看 navigator 的状态翻了不够——"只改本地状态"的错法里 navigator 不动，
        // 而"改了 navigator 但没重组"这半边要靠这一行。
        rule.onNodeWithTag(LibraryText.TAG_ROOT).assertExists()
    }

    /**
     * **离开阅读器必须真的把待写锚点落盘。**
     *
     * ### ⚠️ 它守的**不是** `ReaderScreen` 的 `onDispose`（Task 13 实测否证）
     *
     * 迁移前这段写着"守的是 `ReaderScreen` 的 `onDispose` 那次 flush 确实执行到了写库"。
     * **不成立。** 变异 M-3 = 把 `ReaderScreen` 里那句
     * `flushScope.launch(start = UNDISPATCHED) { runCatching { vm.flush() } }` **整句删掉**，
     * 本类**六条全绿**（`OK (6 tests)`）。
     *
     * 原因是两条路径**冗余**：`AppNavigator.back()` 自己就 `flushBestEffort(leaving.vm)`，
     * 而本条的可观测量（`dao.upsertAttempts`）分不出这一次 upsert 是哪条路径发起的。
     * ⇒ 本条真正守的是**"离开阅读器这个动作确实落盘"（两条路径任一）**。
     * `onDispose` 那一路属"尽力而为的第二道"，它**没有**独立哨兵 —— 哨兵状态：无。
     *
     * 那一路的价值在**残余窗口**（`ReaderScreen` 的 KDoc 已论证）与"进程被杀/切走"这类
     * `back()` 跑不到的场景，两者都不是本条能观测的。
     *
     * ### ⚠️ 它**不是** `flushScope` 取自哪一层的哨兵（实测否证，别再声称）
     *
     * Task 12 试过把它做成那条哨兵，失败了。变异 M2 = 把 `rememberCoroutineScope()` 从 `AppRoot`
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
     *
     * ### 数据源（Task 13）
     *
     * 本条**不需要**书库里有书（它从阅读器开场），所以夹具不插 `BookEntity` —— 但它仍然要一个
     * 真的 [BookRepository]，因为 `AppRoot` 的书库分支在 `back()` 之后会组合出来。
     * 进度侧刻意保留 [RecordingDao]：本条唯一的可观测量是 **upsert 尝试次数与内容**，
     * 而真 DAO 给不出"尝试过但抛了"这个区分。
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
        rule.setContent { AppRoot(navigator = navigator, library = library) }
        rule.waitForIdle()

        repo.record("fixture-id", Anchor(7, 0), 0.25f)
        assertTrue("前置条件：离开前不应已经写过库", dao.upsertAttempts.isEmpty())

        rule.onNodeWithTag(AppRootText.TAG_BACK).performClick()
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
     * **书库 → 打开 A → 读 → 返回 → 打开 B → 返回 → 再打开 A，A 的位置还在。**
     *
     * 走的是真实 [TxtParser]、真实 [ProgressRepository]、真实书库点击。
     *
     * ### Task 13 的两处升级
     *
     * 1. **数据源换成 Room 的 `books` 行**（原先是 `getExternalFilesDir` 下的 `.txt`）。
     *    点开时走的是 `File(row.book.filePath)`，所以夹具同时给行与文件，见 [insertBook]。
     * 2. **进度也走真 Room**（原先是记账假 DAO）。于是这条回路现在覆盖
     *    "`ProgressRepository.flush` → `progress` 表 → `restore()` 读回来"整条，
     *    而不只是覆盖到 Repository 那一格待写值。
     *
     * 点击仍然按**书名文本**而不是 tag：书名是夹具自己给的数据，不是生产字面量，
     * 所以它不会因为改文案而失效；而且"第 N 行显示的是不是第 N 本"正是要一起钉住的事。
     */
    @Test
    fun leavingAndReopeningABookKeepsItsPosition() {
        val body = (1..60).joinToString("\n\n") { "第 $it 段。" + "文字".repeat(60) }
        insertBook("aa-t13-a", body, importedAt = 200L)
        insertBook("aa-t13-b", body, importedAt = 100L)

        val repo = ProgressRepository(db.progressDao())
        val navigator = AppNavigator(parser = TxtParser(), progressRepo = repo)
        rule.setContent { AppRoot(navigator = navigator, library = library) }

        // ① 打开 A（真实书库点击）
        clickWhenReady("aa-t13-a")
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

        // ③ 返回书库 → ④ 打开 B → ⑤ 返回
        clickTagWhenReady(AppRootText.TAG_BACK)
        rule.waitUntil(10_000) { navigator.state.value.reader == null }

        clickWhenReady("aa-t13-b")
        rule.waitUntil(10_000) { navigator.state.value.reader != null }
        rule.waitUntil(10_000) { navigator.state.value.reader!!.vm.state.value.page != null }
        clickTagWhenReady(AppRootText.TAG_BACK)
        rule.waitUntil(10_000) { navigator.state.value.reader == null }

        // ⑥ 再打开 A —— 位置必须还在
        clickWhenReady("aa-t13-a")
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

    // ── Task 13：导入入口的接线 ───────────────────────────────────────────────

    /**
     * 「导入」按钮必须打到 `AppRoot` 的选择器插槽上，而且**关闭由插槽收到的那个回调决定**。
     *
     * 两个静默失败：
     * 1. 按钮的 `onClick` 是 `{}`（`LibraryScreen.onImport` 早先想给默认值，正是这个形状）
     *    ⇒ 点了没反应，没有任何异常；
     * 2. 弹层自己维护第二份可见性状态 ⇒ 关掉之后 `pickerOpen` 还是 `true`，下一次点"导入"
     *    看起来没反应（它以为已经开着了）。
     *
     * 断言钉的是"插槽的内容在不在组合里"，不是"回调被调了几次"：后者对第 2 类完全是绿的。
     */
    @Test
    fun tappingImportOpensThePickerSlotAndTheSlotCanCloseIt() {
        val navigator = AppNavigator(
            parser = FakeParser(bookOf(40)),
            progressRepo = ProgressRepository(RecordingDao()),
            bookIdOf = { "fixture-id" },
        )
        rule.setContent {
            AppRoot(navigator = navigator, library = library) { dismiss ->
                Box(modifier = Modifier.testTag(PICKER_SLOT_TAG)) {
                    Button(onClick = dismiss) { Text(text = CLOSE_SLOT_LABEL) }
                }
            }
        }

        rule.onNodeWithTag(PICKER_SLOT_TAG).assertDoesNotExist()
        rule.onNodeWithTag(LibraryText.TAG_IMPORT).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(PICKER_SLOT_TAG).assertExists()

        rule.onNodeWithText(CLOSE_SLOT_LABEL).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(PICKER_SLOT_TAG).assertDoesNotExist()

        // 再点一次还得能开——第 2 类失败（两份可见性状态）就在这里露出来。
        rule.onNodeWithTag(LibraryText.TAG_IMPORT).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(PICKER_SLOT_TAG).assertExists()
    }

    private companion object {
        /** 夹具自己的 tag：生产侧的选择器是 `BookPickerSheet`，本条不关心它长什么样。 */
        const val PICKER_SLOT_TAG = "test-picker-slot"
        const val CLOSE_SLOT_LABEL = "夹具关闭"
    }
}
