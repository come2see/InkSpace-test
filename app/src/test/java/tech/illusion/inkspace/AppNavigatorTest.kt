package tech.illusion.inkspace

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.BookMeta
import tech.illusion.inkspace.book.BookParser
import tech.illusion.inkspace.book.BookTooLargeException
import tech.illusion.inkspace.book.Chapter
import tech.illusion.inkspace.book.Paragraph
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.TxtParser
import tech.illusion.inkspace.data.ProgressDao
import tech.illusion.inkspace.data.ProgressEntity
import tech.illusion.inkspace.book.UnsupportedBookFormatException
import tech.illusion.inkspace.data.ProgressRepository
import tech.illusion.inkspace.import.BookRejection
import tech.illusion.inkspace.ui.reader.ReaderViewModel
import java.io.File
import java.io.IOException

/**
 * [AppNavigator] 的导航时序回归。
 *
 * 时序那几条用替身解析器与替身 DAO，[File] 只当"名字 + 身份"用（[AppNavigator] 的 `bookIdOf`
 * 被替换成 `nameWithoutExtension`，所以不碰磁盘）。所有解析都跑在 `StandardTestDispatcher` 上，
 * 于是整条链路在虚拟时间里单线程推进，时序断言是确定的而不是碰运气。
 *
 * **文件末尾那几条例外**：`sniff` 的判据、`parse` 的大小守卫、以及
 * "`sniff` → `parse` → `bookIdOf`"的顺序，只有对着**真实** `TxtParser` 和**真实文件**才测得到
 * （[TableParser] 的 `sniff` 恒为 `true`，拿它测这些等于测夹具）。那几条用 [tmp] 造临时文件，
 * 仍然是纯 JVM、不需要设备。
 *
 * ### 本文件真正要守的是"离开阅读器时 flush"，**不是** [AppNavigator.open] 的预 flush
 *
 * `ProgressRepository` 的待写值只有一格、不按 bookId 分桶（它的契约第 3 条），而"离开阅读器"
 * 不触发 `Activity.onPause`。所以 M1 验收标准第 6 条（退出重进位置不丢）压在这条**生产路径**上：
 *
 * ```
 * 读 A → 点"‹ 书架"（back() 清状态后 flush A）→ 书架 → 点 B（open(B) 在 gate 外排队）
 * ```
 *
 * 承重的用例是 [leavingTheReaderThenOpeningAnotherBookFlushesFirst]（顺序，走生产路径）与
 * [leavingTheReaderFlushesBeforeTheNextBookCanBeOpened]（并发，钉 `gate`）。
 *
 * [switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed] 守的是
 * `reader != null` 时直接换书——**当前 UI 走不到**（`AppRoot` 只在书架分支里调 `open`），
 * 它是给 M2 的前向护栏。别把验收第 6 条记在它头上。
 *
 * [eventLog] 让"flush 有没有发生、发生在构造下一本的 ViewModel 之前还是之后"成为可断言的事实。
 *
 * 每条用例的变异对照记在 task-11-report.md。
 */
class AppNavigatorTest {

    /**
     * 时序探针：flush（`upsert` 落到假 DAO）与"下一本书的 ViewModel 被构造"按发生顺序写进这里。
     *
     * 只有**顺序**能区分"await 了 flush"与"忘了 await / 顺序写反了"，单看"有没有 flush 过"
     * 两种实现都会绿。
     */
    private val eventLog = mutableListOf<String>()

    private val dao = LoggingProgressDao(eventLog)
    private val repo = ProgressRepository(dao)

    private fun book(title: String) = ParsedBook(
        meta = BookMeta(title = title, format = BookFormat.TXT),
        chapters = listOf(Chapter(title = "第一章", startBlock = 0)),
        blocks = listOf(Paragraph("正文" + title)),
    )

    /** 只按文件名分派：`parse` 抛什么、还是给一本好书，全在这张表里。 */
    private class TableParser(private val table: Map<String, () -> ParsedBook>) : BookParser {
        override fun sniff(file: File) = true

        override fun parseMeta(file: File) =
            BookMeta(title = file.nameWithoutExtension, format = BookFormat.TXT)

        override fun parse(file: File): ParsedBook =
            (table[file.name] ?: error("测试夹具没给 ${file.name} 配解析结果")).invoke()
    }

    /**
     * 记录每一次 `upsert` 的假 DAO。
     *
     * ### [upsertDelayMillis] 只对**串行化**那一条承重（实测，别推广）
     *
     * 它是 `flush` 路径上**唯一**的挂起点：`ProgressRepository.flush` 的 `Mutex` 在无竞争时走
     * `tryLock` 快路径不挂起，所以 `upsertDelayMillis = 0` 时整个 `flush` 是同步跑完的。
     *
     * 实测（把两处 `= 50` 改成 `= 0` 后重跑变异矩阵）：
     *
     * - `leavingTheReaderFlushesBeforeTheNextBookCanBeOpened`：**依赖它**。去掉 delay 之后，
     *   即使把 [AppNavigator] 的那把 `Mutex` 整个删掉，这条也**全绿**——因为 `back()` 不再挂起，
     *   并发的 `open(B)` 根本没有机会插进去。
     * - `switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed`：**不依赖它**。
     *   delay=0 时删掉换书前的 flush 仍然稳定变红（事件序列少了一项，不是顺序问题）。
     *
     * 所以这个字段的作用是"把并发窗口撑开到虚拟时间里可观测"，不是"让顺序断言普遍有鉴别力"。
     */
    private class LoggingProgressDao(private val log: MutableList<String>) : ProgressDao {
        val stored = mutableMapOf<String, ProgressEntity>()
        var upsertDelayMillis: Long = 0

        override suspend fun upsert(progress: ProgressEntity) {
            if (upsertDelayMillis > 0) delay(upsertDelayMillis)
            stored[progress.bookId] = progress
            log += "flushed:${progress.bookId}"
        }

        override suspend fun byBook(bookId: String): ProgressEntity? = stored[bookId]

        /**
         * 也进 [log]：本文件的用例断言的是**事件序列**，而删除若将来进了导航路径
         * （"读着这本、从侧栏删了它"），它相对于 flush 的位置就是要看的东西。
         * 本轮没有用例走这一支。
         */
        override suspend fun deleteByBook(bookId: String): Int {
            val had = stored.remove(bookId) != null
            log += "deleted:$bookId"
            return if (had) 1 else 0
        }
    }

    private fun navigator(
        table: Map<String, () -> ParsedBook>,
        dispatcher: TestDispatcher,
    ) = AppNavigator(
        parser = TableParser(table),
        progressRepo = repo,
        parseDispatcher = dispatcher,
        bookIdOf = { it.nameWithoutExtension },
        readerFactory = { parsed, id ->
            eventLog += "created:$id"
            ReaderViewModel(parsed, repo, id)
        },
    )

    /**
     * 只有 sniff / 大小守卫那三条用真实 [tech.illusion.inkspace.book.TxtParser] 的用例需要真文件。
     * 其余用例的 [File] 仍然只当"名字 + 身份"用，不碰磁盘。
     */
    @get:Rule
    val tmp = TemporaryFolder()

    /** 每次 `bookIdOf` 调用都记一笔——用来断言"超限文件没有被白哈希一遍"。 */
    private val hashedFiles = mutableListOf<String>()

    /**
     * 用**真实**解析器的 navigator。sniff 的判据、`parse` 的大小守卫、以及 `open` 里
     * `sniff → parse → bookIdOf` 的顺序都只有对着真实实现才测得到——[TableParser] 的
     * `sniff` 恒为 `true`，用它测这些等于测夹具。
     */
    private fun realParserNavigator(
        parser: BookParser,
        dispatcher: TestDispatcher,
    ) = AppNavigator(
        parser = parser,
        progressRepo = repo,
        parseDispatcher = dispatcher,
        bookIdOf = {
            hashedFiles += it.name
            it.nameWithoutExtension
        },
        readerFactory = { parsed, id ->
            eventLog += "created:$id"
            ReaderViewModel(parsed, repo, id)
        },
    )

    // ── Task 12：展示名由调用方给 ─────────────────────────────────────────────

    /**
     * ★ **书名位置不许漏出内容哈希。** 这是 Task 4 实测出的缺口，修法在展示层。
     *
     * ### 缺口的形状
     *
     * 导入的副本按**内容哈希**定名（`<bookId>.txt`，见 `BookImporter`），而 [open] 原先
     * 两处都取 `file.nameWithoutExtension` ⇒ 用户看到"正在打开《3a5f…64 位十六进制…》…"
     * 与"无法打开《3a5f…》：这个文件里没有可读的文字"。文件名在导入通道落地之后
     * **不再是**人认得的名字。
     *
     * ### 修法：[open] 的第二个参数
     *
     * 展示名由**调用方**给。书库页给的是 `BookEntity.title`（`parseMeta` 在**源文件**上取的
     * 那个名字），见 `LibraryScreen` 与 `displayTitle`。本条钉住两处泄漏点都被这一个参数关掉。
     *
     * ### 三个断言各管一件事，缺一不可
     *
     * 1. `opening` 用的是传进来的名字（"正在打开《…》…"那一处）；
     * 2. `error` 的《》里是传进来的名字（`openFailureMessage` 那一处）；
     * 3. **哈希一个字符都没漏出去** —— 这一半是承重的：没有它，把
     *    `openFailureMessage` 写成恒返回 `"无法打开《三国演义》：…"` 也能让第 2 条绿。
     *
     * ### 变异对照（实测，两个变异各自的真实红集）
     *
     * ⚠️ 初版这里写的是"**红一格**"，**实测是红 2 条**。红集写成集合而不是"恰好一条"：
     * 后者会在别人加用例时静默变成假话。
     *
     * **变异 A**：把 [openFailureMessage] 的调用改回
     * `openFailureMessage(file.nameWithoutExtension, cause)` ⇒ 红集 =
     * `{本条, BookImporterTest 里那条 KNOWN LIMITATION - a whitespace only file …}`。
     * 第二条是 Task 4 那条用例 —— 它现在也走 `open(…, displayTitle = imported.title)`，
     * 所以同一个回退会同时打红它。两条消息逐字：
     *
     * ```text
     * 《》里必须是调用方给的书名，不是文件名。实际：无法打开《3a5f0c1e9b7d4a628f31c05e7a94d6b2
     * 8e1f4c0d9a35b7e6f2814c9d0b3a5e7f》：测试夹具的解析故障
     *
     * 书名位置必须是 title 而不是 bookId。实际：无法打开《c951654ccd24b7d4a94c026f26641adccbe
     * 9ca53ee44e953d17c5baab4ec051a》：这个文件里没有可读的文字，它可能只包含空格和换行。
     * ```
     *
     * **变异 B**：只把 `opening` 那一处改回 `file.nameWithoutExtension` ⇒ 红集 = `{本条}`，
     * 消息是第 1 条断言的
     * `"正在打开《…》"用的必须是调用方给的书名 expected:<三国演义> but was:<3a5f…>`。
     *
     * ⇒ 两处泄漏点**各有一条断言**，修一处漏一处会被抓到；而 A 与 B 的红集不同，
     * 所以"红了"之后能读出漏的是哪一处。
     */
    @Test
    fun theDisplayTitleComesFromTheCallerSoAHashNamedCopyDoesNotLeakHex() = runTest {
        val hash = "3a5f0c1e9b7d4a628f31c05e7a94d6b28e1f4c0d9a35b7e6f2814c9d0b3a5e7f"
        // 逐字复现导入通道的产物：副本以内容哈希命名。File 只当"名字 + 身份"用，不碰磁盘。
        val copy = File("$hash.txt")
        // ⚠️ `opening` 那一帧**不能**用 `launch { open(…) } + runCurrent()` 去观测：
        // parseDispatcher 与 runTest 自己的 dispatcher 是**同一个**，于是
        // `withContext(parseDispatcher)` 一次也不 dispatch，整个 open 在一次 runCurrent 里跑完，
        // 读到的 state 已经是最终的 error 帧（实测：`expected:<三国演义> but was:<null>`）。
        // 所以从**解析器内部**观测 —— 那一刻正是 open 的第 ② 步，state 恰是 opening 帧。
        var openingWhileParsing: String? = "«解析器没被调用»"
        var navRef: AppNavigator? = null
        val nav = navigator(
            mapOf(
                "$hash.txt" to {
                    openingWhileParsing = navRef!!.state.value.opening
                    error("测试夹具的解析故障")
                },
            ),
            StandardTestDispatcher(testScheduler),
        )
        navRef = nav

        nav.open(copy, displayTitle = "三国演义")

        assertEquals(
            "\"正在打开《…》\"用的必须是调用方给的书名",
            "三国演义",
            openingWhileParsing,
        )

        val shown = nav.state.value.error
        assertNotNull(shown)
        assertTrue(
            "《》里必须是调用方给的书名，不是文件名。实际：$shown",
            shown!!.startsWith("无法打开《三国演义》："),
        )
        assertFalse(
            "内容哈希一个字符都不许出现在面向用户的文案里。实际：$shown",
            shown.contains(hash),
        )
    }

    /**
     * 反向的一半：**不传** [displayTitle] 时它回落到 `file.nameWithoutExtension`。
     *
     * 这不是在钉一个 bug，而是在钉那个默认值的**适用范围**：对"文件名就是用户起的名字"的
     * 调用方（`DevShelfScreen` 列的是 `adb push` 上去的源文件）它是**正确**取值。
     * 哈希命名的副本**只从书库页来**，那里显式传 `title`（上一条用例）。
     *
     * 没有这一条，把默认值改成常量（例如 `"这本书"`）不会有任何东西变红。
     */
    @Test
    fun withoutADisplayTitleItFallsBackToTheFileName() = runTest {
        val nav = navigator(
            mapOf("三国演义.txt" to { error("测试夹具的解析故障") }),
            StandardTestDispatcher(testScheduler),
        )

        nav.open(File("三国演义.txt"))

        assertEquals(
            "无法打开《三国演义》：测试夹具的解析故障",
            nav.state.value.error,
        )
    }

    private val fileA = File("A.txt")
    private val fileB = File("B.txt")

    private fun goodTable() = mapOf<String, () -> ParsedBook>(
        "A.txt" to { book("A") },
        "B.txt" to { book("B") },
    )

    @Test
    fun openingABookEntersTheReaderAndGoingBackReturnsToTheShelf() = runTest {
        val nav = navigator(goodTable(), StandardTestDispatcher(testScheduler))

        assertNull("初始状态应当在书架上", nav.state.value.reader)

        nav.open(fileA)
        val reader = nav.state.value.reader
        assertNotNull("打开一本好书之后应当在阅读页", reader)
        assertEquals("bookId 必须来自注入的 bookIdOf（文件名），不是别的什么", "A", reader!!.bookId)
        assertEquals(
            "块流必须原样来自解析结果，而不是被谁替换/清空过（夹具每本一段）",
            1,
            reader.book.blocks.size,
        )
        assertNull("成功打开时不应留下错误提示", nav.state.value.error)
        assertNull(
            "成功打开之后 opening 必须清掉，否则书架上会一直挂着「正在打开」",
            nav.state.value.opening,
        )

        nav.back()
        assertNull("返回之后应当回到书架", nav.state.value.reader)

        // 已经在书架上再返回一次：无操作，不得抛（back() 的 `?: return@withLock` 那一支）。
        nav.back()
        assertNull("在书架上再 back() 一次必须是无操作，不得把状态搅乱", nav.state.value.reader)
    }

    /**
     * **前向护栏，不是验收第 6 条的哨兵**：`reader != null` 时直接换书（不经过书架）。
     *
     * ### ⚠️ 当前 UI 走不到这条路径
     *
     * `AppRoot` 只在 `state.reader == null` 的分支里组合 `DevShelfScreen`，而 `open` 的唯一
     * 发起点就在那里。所以生产里唯一能让 `open` 看见非空 `reader` 的时机，是"点了 A、解析还没
     * 完成时又点了 B"——而那时 A 的 [ReaderViewModel] **从未被 `ReaderScreen` 组合过**、
     * `restore()` 没跑过，那一格待写值必然是空的，**那次 flush 是空转**。
     *
     * ### 那它为什么必须留着
     *
     * M2 的书库页一旦提供"阅读器内直接跳到另一本"（侧栏、目录、搜索结果），这条就**立刻变成
     * 主路径**，而它的失败是静默的（上一本的位置无声丢失）。**这不是 YAGNI，删掉它等于把一个
     * 已知会到来的缺陷预埋进去。**
     *
     * 验收第 6 条的哨兵是 [leavingTheReaderThenOpeningAnotherBookFlushesFirst]
     * 与 [leavingTheReaderFlushesBeforeTheNextBookCanBeOpened]。
     *
     * ### 夹具说明
     *
     * `repo.record(...)` 直接摆出"A 读到了 (7, 3)"——那正是 `ReaderViewModel.publish()` 落到
     * Repository 上的那**同一个**调用（它不做别的事），所以不必为这条时序断言搭整套分页夹具。
     * 断言的是**顺序**而不是"有没有写过"：写过但写在构造之后，B 的第一次 record 已经把那一格
     * 冲掉了。
     */
    @Test
    fun switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed() = runTest {
        val nav = navigator(goodTable(), StandardTestDispatcher(testScheduler))
        nav.open(fileA)

        repo.record("A", Anchor(blockIndex = 7, charOffset = 3), 0.42f)
        dao.upsertDelayMillis = 50
        eventLog.clear()

        nav.open(fileB)

        assertEquals(
            "换书必须先把 A 落盘再构造 B 的 ViewModel",
            listOf("flushed:A", "created:B"),
            eventLog,
        )
        val storedA = dao.stored["A"]
        assertNotNull("A 的进度必须真的进了库", storedA)
        assertEquals(7, storedA!!.blockIndex)
        assertEquals(3, storedA.charOffset)
    }

    /**
     * **M1 验收第 6 条的生产路径哨兵之一（并发那一半）**：`gate` 的串行化。
     *
     * [AppNavigator.back] 先清状态、后 flush，所以"返回"与"随后打开另一本"必须串行——否则
     * 新书的 ViewModel 可能在旧书的 flush 取到快照之前就把那一格待写值 record 掉。
     * `AppRoot` 里这两次导航是同一个作用域上两次独立的 `launch`，会在挂起点交错，不是纯理论。
     *
     * 这里让两次导航**并发**发起：`back()` 先拿到闸门并在假 DAO 的 `delay` 上挂起，
     * `open(B)` 必须一直等在闸门外。去掉那把 [kotlinx.coroutines.sync.Mutex] 则事件顺序翻转。
     *
     * ### ⚠️ 这条的鉴别力**依赖夹具的 `upsertDelayMillis`**
     *
     * 实测：把它改成 0 之后，即使把 `gate` 整个删掉这条也**全绿**（`flush` 全程不挂起，
     * 并发的 `open` 没机会插进去）。见 [LoggingProgressDao] 的 KDoc。承重的另一半是
     * [leavingTheReaderThenOpeningAnotherBookFlushesFirst]——它走顺序路径，**不依赖那段 delay**。
     */
    @OptIn(ExperimentalCoroutinesApi::class) // advanceUntilIdle
    @Test
    fun leavingTheReaderFlushesBeforeTheNextBookCanBeOpened() = runTest {
        val nav = navigator(goodTable(), StandardTestDispatcher(testScheduler))
        nav.open(fileA)

        repo.record("A", Anchor(blockIndex = 9, charOffset = 9), 0.9f)
        dao.upsertDelayMillis = 50
        eventLog.clear()

        launch { nav.back() }
        launch { nav.open(fileB) }
        advanceUntilIdle()

        assertEquals(
            "返回书架时那次 flush 必须挡住下一本书的 ViewModel",
            listOf("flushed:A", "created:B"),
            eventLog,
        )
        assertEquals("B", nav.state.value.reader?.bookId)
    }

    /**
     * **M1 验收第 6 条的生产路径哨兵（顺序那一半，也是最贴近真实操作的一条）**：
     *
     * ```
     * 读 A → 点"‹ 书架" → 书架 → 点 B
     * ```
     *
     * 与 [switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed] 结构相同，
     * 区别是中间**经过书架**——这正是 `AppRoot` 当前唯一允许的换书方式。
     *
     * 它**不依赖** [LoggingProgressDao.upsertDelayMillis]（这里刻意保持默认的 0）：两次导航是
     * 顺序 `await` 的，`back()` 里那次 flush 要么发生在 `open(B)` 之前，要么根本没发生。
     * 这就是它比并发那条更结实的地方。
     */
    @Test
    fun leavingTheReaderThenOpeningAnotherBookFlushesFirst() = runTest {
        val nav = navigator(goodTable(), StandardTestDispatcher(testScheduler))
        nav.open(fileA)

        repo.record("A", Anchor(blockIndex = 5, charOffset = 30), 0.25f)
        eventLog.clear()

        nav.back()
        nav.open(fileB)

        assertEquals(
            "经书架换书时，A 必须在 B 的 ViewModel 之前落盘",
            listOf("flushed:A", "created:B"),
            eventLog,
        )
        val storedA = dao.stored["A"]
        assertNotNull("A 的进度必须真的进了库", storedA)
        assertEquals("落盘的 blockIndex 必须是 record 进去的那个", 5, storedA!!.blockIndex)
        assertEquals("落盘的 charOffset 必须是 record 进去的那个", 30, storedA.charOffset)
    }

    @Test
    fun aParseFailureShowsAnErrorInsteadOfCrashingAndAnotherBookStillOpens() = runTest {
        val nav = navigator(
            mapOf<String, () -> ParsedBook>(
                "A.txt" to { throw IOException("磁盘炸了") },
                "B.txt" to { book("B") },
            ),
            StandardTestDispatcher(testScheduler),
        )

        // 不抛就是"没崩"——runTest 会把逃出去的异常当失败。
        nav.open(fileA)

        assertNull("解析失败时不得进入阅读页", nav.state.value.reader)
        assertNull("失败后 opening 必须清掉", nav.state.value.opening)
        assertEquals("无法打开《A》：磁盘炸了", nav.state.value.error)

        // 坏书只毒害它自己：紧接着打开好书必须照常成功，且错误提示消失。
        nav.open(fileB)
        assertEquals("B", nav.state.value.reader?.bookId)
        assertNull("成功打开之后必须清掉上一次的错误提示", nav.state.value.error)
    }

    /**
     * `TxtParser` 的 32MiB 守卫抛的 [BookTooLargeException] 自带面向用户的中文消息
     * （它的 KDoc 明说可直接展示）。这条钉住那句话真的到了 [AppState.error] 里，
     * 而不是被换成类名之类的占位。
     */
    @Test
    fun theBookTooLargeMessageReachesTheUser() = runTest {
        val boom = BookTooLargeException(
            fileName = "巨著.txt",
            actualBytes = 40L * 1024 * 1024,
            limitBytes = 32L * 1024 * 1024,
        )
        val nav = navigator(
            mapOf<String, () -> ParsedBook>("巨著.txt" to { throw boom }),
            StandardTestDispatcher(testScheduler),
        )

        nav.open(File("巨著.txt"))

        val shown = nav.state.value.error
        assertNotNull(shown)
        assertTrue(
            "错误提示里必须带上异常自己的中文消息，实际是：$shown",
            shown!!.contains("40.0 MB") && shown.contains("超过 InkSpace 单本 32.0 MB 的上限"),
        )
        assertNull(nav.state.value.reader)
    }

    // ── sniff 接进 open 路径 ────────────────────────────────────────────────────

    /**
     * **跨模块契约哨兵：`sniff` 必须真的挡在 `parse` 前面。**
     *
     * 三份并行审计查明的因果链（每环都查证过）：`DevShelfScreen` 按**扩展名**筛 `.txt`、
     * 从不调 `sniff`；[AppNavigator.open] 只在 `parse` **抛异常**时才设 [AppState.error]；
     * 而 `TxtParser.parse` 在这里**抛不出来**——探测器返回 null → 回落 UTF-8 →
     * `String(bytes, UTF_8)` 把不可解码字节换成 U+FFFD → 而 **U+0000 在 Kotlin 的 `trim()` 口径下
     * 不算空白字符**（只在这个口径下成立——Java 的 `String.trim()` 剥掉 NUL，结论相反；见
     * `TxtParser.splitParagraphs` 的 KDoc），活过了 `splitParagraphs` 的 `trim` 与 `filter`。于是一个 NUL 密集的二进制改名成 `.txt`
     * 会被**当成一本乱码书正常打开**（上游那个样本实测 608 块、4 个"第 N 节"、NUL 比例 0.626；
     * 那两个数是**那一个样本**的性质，本条不复算它们）。
     *
     * `sniff` 本身一直是对的：本夹具的 NUL 比例是 **5/8 = 0.625**（`i % 8 < 5` 那五个字节为 0），
     * 远超 0.3 阈值 ⇒ 判二进制。缺的只是"有人去问它"。
     *
     * 断言的是**完整的错误文案**，不是"error 非空"：非空对"报错了但报的是别的原因"零鉴别力，
     * 而这条要守的恰恰是**分类**正确（spec 第 5 章）。
     *
     * 变异对照：删掉 `open` 里那句 `if (!parser.sniff(file)) throw …`，本条立刻变红——
     * 失败消息是 `reader` 非空 / `error` 为 null，也就是"它被当成书打开了"。
     */
    @Test
    fun aBinaryFileRenamedToTxtIsRejectedAsNotAText() = runTest {
        val disguised = tmp.newFile("看起来像书.txt")
        // 4096 字节里 5/8 是 NUL；开头两字节不是 UTF-16 BOM，所以走字节口径。
        disguised.writeBytes(ByteArray(4096) { i -> if (i % 8 < 5) 0 else (i % 250 + 1).toByte() })

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))
        nav.open(disguised)

        assertNull("非文本文件不得进入阅读页", nav.state.value.reader)
        assertNull("失败后 opening 必须清掉", nav.state.value.opening)
        assertEquals(
            "错因必须分类成\"这不是文本文件\"，而且是用户看得懂的一句话",
            "无法打开《看起来像书》：它看起来不是纯文本文件（内容不像文字）。" +
                "InkSpace 现在只能打开 TXT，请确认这个文件没有被改成 .txt，或先转换成纯文本再试。",
            nav.state.value.error,
        )
        assertTrue(
            "被 sniff 拒掉的文件不该走到构造 ViewModel 那一步，实际事件：$eventLog",
            eventLog.isEmpty(),
        )
    }

    /**
     * **已知边界，不是期望行为，也不要顺手去修。**
     *
     * `sniff` 的 NUL 密度判据只挡得住 NUL 密集的二进制，挡不住 ASCII 密集的容器格式：
     * 本夹具（JFIF 文件头的前 64 字节）NUL 比例 **9/64 ≈ 0.141**，PDF 头是 0.000，
     * 真实完整 JPEG 更低（上游实测 0.0249）——都低于 0.3，于是改名成 `.txt` 仍会被当书打开。
     *
     * 升级判据（例如加"不可解码字节比例"）是本项目**已两次裁掉**的投机复杂度：收益是挡住这种
     * 边角输入，代价是拿"GBK/Big5 短片段被判成不可解码"这类**假阴性**去换，而假阴性的后果是
     * 正常的书打不开，方向更糟。所以这条把现状钉成可执行文档——**谁将来升级判据，这里会变红，
     * 那时请连同这段注释一起改，而不是把断言调宽松。**
     *
     * 与 `book-core` 那条 `KNOWN LIMITATION - sniff mistakes ASCII-dense binaries…` 的分工：
     * 那条测判据本体（`looksLikeText`），本条测**完整的 `open` 路径**——也就是"上一条用例新加的
     * 那道 sniff 闸门没有顺带改变这类输入的结局"。
     */
    @Test
    fun `KNOWN LIMITATION - an ASCII dense binary renamed to txt still opens as a book`() = runTest {
        val jpeg = tmp.newFile("其实是张图.txt")
        jpeg.writeBytes(
            byteArrayOf(
                0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
                0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x48,
                0x00, 0x48, 0x00, 0x00, 0xFF.toByte(), 0xDB.toByte(), 0x00, 0x43,
                0x00, 0x08, 0x06, 0x06, 0x07, 0x06, 0x05, 0x08,
                0x07, 0x07, 0x07, 0x09, 0x09, 0x08, 0x0A, 0x0C,
                0x14, 0x0D, 0x0C, 0x0B, 0x0B, 0x0C, 0x19, 0x12,
                0x13, 0x0F, 0x14, 0x1D, 0x1A, 0x1F, 0x1E, 0x1D,
                0x1A, 0x1C, 0x1C, 0x20, 0x24, 0x2E, 0x27, 0x20,
            ),
        )

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))
        nav.open(jpeg)

        val reader = nav.state.value.reader
        assertNotNull("已知边界：ASCII 密集的容器格式当前仍会被当成书打开", reader)
        assertNull("而且不会报任何错——这正是这条边界的危害所在", nav.state.value.error)
        assertTrue("解析出来的是乱码块流，但确实非空", reader!!.book.blocks.isNotEmpty())
    }

    // ── 打不开的三个不同原因必须分成三类 ──────────────────────────────────────────

    /**
     * **分类哨兵：文件不在了 ≠ 格式不对。**
     *
     * `sniff` 因**三个互不相关的原因**返回 `false`：不是普通文件、零字节、内容不像文本
     * （见 `TxtParser.sniff` 的第一行与 [tech.illusion.inkspace.book.looksLikeText]）。
     * 把这三者一起交给 `sniff` 判，它们就会塌成同一个 [UnsupportedBookFormatException]，
     * 用户明明是点了一本刚被删掉的书，看到的却是"它看起来不是纯文本文件（内容不像文字）"。
     * 这条路径在 Task 12 的验收流程里是**真实可达**的：`DevShelfScreen` 列一次目录、用户再点，
     * 中间发生 `adb push` / `rm` 是常事。
     *
     * 所以 `sniff` 说"不收"之后，`open` 还要过一次 `whyItCannotBeOpened` 把成因分开。断言的
     * 重点是**红的方向**：既钉住"给出了缺失文件那一类"，也钉住"**没有**落到格式那一类"——
     * 后半句才是这条用例存在的理由（"error 非空"对"报错了但报的是别的原因"零鉴别力）。
     *
     * 变异对照：把 `whyItCannotBeOpened` 的 `!file.isFile ->` 那一行删掉（成因落到 `else`），
     * 本条变红，失败消息就是上面那句"文件不存在必须**不是**……实际是：…不是纯文本文件…"。
     */
    @Test
    fun aMissingFileIsNotReportedAsAWrongFormat() = runTest {
        val vanished = File(tmp.root, "刚刚被删掉的书.txt")
        assertTrue("夹具前提：这个文件必须真的不存在", !vanished.exists())

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))
        nav.open(vanished)

        assertNull("打不开的书不得进入阅读页", nav.state.value.reader)
        assertNull("失败后 opening 必须清掉", nav.state.value.opening)
        val shown = nav.state.value.error
        assertNotNull(shown)
        assertFalse(
            "文件不存在必须**不是**\"格式不支持\"那一类，实际是：$shown",
            shown!!.contains("不是纯文本文件"),
        )
        assertEquals(
            "错因必须分类成\"文件不在了\"，而且是用户看得懂的一句话",
            "无法打开《刚刚被删掉的书》：打不开这个文件——它可能已被移走或删除，" +
                "也可能根本不是一个普通文件。请回到书架刷新一次再试。",
            shown,
        )
        assertTrue(
            "被这道闸拒掉的文件不该走到构造 ViewModel 那一步，实际事件：$eventLog",
            eventLog.isEmpty(),
        )
        assertEquals("也不该被哈希", emptyList<String>(), hashedFiles)
    }

    /**
     * **分类哨兵：空文件 ≠ 格式不对。**
     *
     * 姊妹条，理由同 [aMissingFileIsNotReportedAsAWrongFormat]：一个 0 字节的 `.txt`
     * 是一个**没有内容**的文本文件，不是"内容不像文字"。
     *
     * 变异对照：删掉 `whyItCannotBeOpened` 里 `file.length() == 0L ->` 那一行，本条变红。
     *
     * 这条还顺带挡住一个只在 app 侧存在的坑：`TxtParser.parse` 对空文件**不抛**
     * （`readBytes()` 得到空数组 → 空文本 → `blocks` 为空列表），所以"只把内容判据交给 `sniff`、
     * 空文件放它过去"会得到一本 0 块的书，一路开进阅读页（`ReaderViewModel` 有退化分支
     * 兜着，不崩，但用户看到的是一页空白，没有任何解释）。
     */
    @Test
    fun anEmptyFileIsNotReportedAsAWrongFormat() = runTest {
        val empty = tmp.newFile("一个字都没有.txt")
        assertEquals("夹具前提：这个文件必须是 0 字节", 0L, empty.length())

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))
        nav.open(empty)

        assertNull("空文件不得进入阅读页", nav.state.value.reader)
        assertNull("失败后 opening 必须清掉", nav.state.value.opening)
        val shown = nav.state.value.error
        assertNotNull(shown)
        assertFalse(
            "空文件必须**不是**\"格式不支持\"那一类，实际是：$shown",
            shown!!.contains("不是纯文本文件"),
        )
        assertEquals(
            "错因必须分类成\"这个文件是空的\"",
            "无法打开《一个字都没有》：这个文件是空的（0 字节），没有内容可读。",
            shown,
        )
        assertTrue("不该走到构造 ViewModel 那一步，实际事件：$eventLog", eventLog.isEmpty())
        assertEquals("也不该被哈希", emptyList<String>(), hashedFiles)
    }

    /**
     * **内容判据哨兵：解得开 ≠ 读得到字。**
     *
     * 这是上面两条空/缺失分类**漏掉的那个洞**，形状是"两个各自正确的判据合起来留了空隙"：
     * `sniff` 说"这是文本"（字节构成上无可指责）、`length() != 0` 说"非空"（确实不是 0 字节），
     * 而 `TxtParser.splitParagraphs` 会滤掉空白段落，于是只含空白字符的文件解出来是一本
     * **0 块 0 章**的书。实测（`printf '\n\n\n'`，3 字节；空格+制表符 11 字节同理）：
     * `sniff=true`、`blocks=0`、`chapters=0`，两道闸全过，一路开进阅读页。到了那里
     * `ReaderViewModel` 的退化分支兜住不崩（`page=null`、翻页无动作），但用户看到的是
     * 一张白页、chrome 显示 `0/0 · 0%`、点击无反应、**没有任何解释**——正是
     * [EmptyBookFileException] 声称要防的症状，只是经由一个"不是 0 字节"的文件到达。
     * Task 12 里随手可造：只有空行的文件、被截断的 `adb push`、内容被清空但文件还在。
     *
     * 判据因此放在 `parse` **之后**（`book.blocks.isEmpty()`），而不是给 `sniff` 加条件：
     * "整份解出来还剩不剩内容"是第三个问题，只有 `open` 同时握着 `sniff` 的裁定与 `parse`
     * 的产物。完整论证见 [AppNavigator.open] 的 KDoc"第三个问题"那一段；**不要**顺手把它
     * 挪进 `looksLikeText`——那条判据已两次裁定"只记录、不升级"。
     *
     * 也**不复用** [EmptyBookFileException]：它的文案会对一个 11 字节的文件声称"0 字节"，
     * 那是假话。下面那条 `不能说它是 0 字节` 的断言就是钉这件事的。
     *
     * 变异对照：删掉 `open` 里 `if (book.blocks.isEmpty()) throw BlankBookFileException(...)`
     * 那一行，本条变红（第一个断言，"只含空白的文件不得进入阅读页"）。
     */
    @Test
    fun aWhitespaceOnlyFileIsRejectedInsteadOfOpeningABlankPage() = runTest {
        val blank = tmp.newFile("只有空行.txt")
        blank.writeBytes("\n\n   \t\n\n".toByteArray())
        assertTrue("夹具前提：不是 0 字节，走的不是空文件那道闸", blank.length() > 0L)
        assertTrue(
            "夹具前提：sniff 放它过去——这个洞的存在正是本条的理由",
            TxtParser().sniff(blank),
        )

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))
        nav.open(blank)

        assertNull("只含空白的文件不得进入阅读页", nav.state.value.reader)
        assertNull("失败后 opening 必须清掉", nav.state.value.opening)
        val shown = nav.state.value.error
        assertNotNull(shown)
        assertFalse(
            "它不是\"格式不支持\"那一类——sniff 认它是文本。实际是：$shown",
            shown!!.contains("不是纯文本文件"),
        )
        assertFalse(
            "更不能说它是 0 字节：文件有 ${blank.length()} 字节，那会是假话。实际是：$shown",
            shown.contains("0 字节"),
        )
        assertEquals(
            "错因必须分类成\"没有可读的文字\"",
            "无法打开《只有空行》：这个文件里没有可读的文字，它可能只包含空格和换行。",
            shown,
        )
        assertTrue("不该走到构造 ViewModel 那一步，实际事件：$eventLog", eventLog.isEmpty())
        assertEquals("也不该被哈希——判据在 bookIdOf 之前", emptyList<String>(), hashedFiles)
    }

    /**
     * **耦合哨兵：钉住"[AppNavigator.open] 复制了 `sniff` 的前置条件"这件事本身。**
     *
     * `whyItCannotBeOpened` 重新求值 `isFile` 与 `length() == 0L`——那正是 `TxtParser.sniff`
     * 第一行的两个条件。这个重复**不能在编译期或构造上被排除**：`sniff` 的返回类型是
     * `Boolean`，一个 `false` 携带不了"为什么"（`BookParser.sniff` 的 KDoc 解释了为什么
     * 它必须是 `Boolean`：M2 的导入通道要遍历候选解析器，那里 `false` 不是错误）。
     * 要在构造上消除，只能把 `sniff` 改成三态返回——那要动 `book-core` 的公开契约，
     * 本轮不做。
     *
     * 于是退而用这条哨兵把重复**钉成可执行文档**：下面三个输入 `sniff` 全部返回 `false`，
     * 也就是说**它自己分不出这三者**；`whyItCannotBeOpened` 的 `else` 分支等价于断言
     * "剩下的那个 `false` 只可能是内容不像文本"，而这只是一个约定。
     *
     * ⚠️ **谁将来给 `sniff` 加第四个"非内容"的 `false` 原因（例如不可读、权限不足），
     * 这条用例不会自动变红——但请在这里补一行，并在 `whyItCannotBeOpened` 里补一个分支。**
     * 这是本轮明知的残余耦合，写在这里是为了让它有名字。注意退化方向是**不够具体**而不是
     * **说错**：那三个分支各自重新求值一个关于文件的独立事实，成立才用，所以说不出假话。
     *
     * 最后一个断言（正常文本返回 `true`）不是装饰：没有它，一个"`sniff` 恒返回 `false`"
     * 的实现也能让前三个断言全绿。
     *
     * 变异对照（意外的收获，说明这条不只是文档）：把 `TxtParser.sniff` 的第一行
     * `if (!file.isFile || file.length() == 0L) return false` **删掉**，本条与
     * [aMissingFileIsNotReportedAsAWrongFormat] 一起变红——但**红的形态是抛异常，不是断言失败**：
     * `readBytesUpTo` 的 `inputStream()` 直接抛 `FileNotFoundException`。也就是说
     * `whyItCannotBeOpened` 能给出"文件不在了"这一类，前提是 `sniff` **返回 `false` 而不是抛**；
     * 这个前提同样由这条用例带着。
     */
    @Test
    fun `the sniff gate cannot tell these three apart - hence open classifies first`() = runTest {
        val parser = TxtParser()

        val missing = File(tmp.root, "不存在.txt")
        val empty = tmp.newFile("空的.txt")
        val binary = tmp.newFile("二进制.txt")
        binary.writeBytes(ByteArray(4096) { i -> if (i % 8 < 5) 0 else (i % 250 + 1).toByte() })
        val text = tmp.newFile("正常.txt")
        text.writeBytes("第一段\n\n第二段\n".toByteArray())

        assertFalse("文件不存在 ⇒ sniff false（原因①）", parser.sniff(missing))
        assertFalse("零字节 ⇒ sniff false（原因②）", parser.sniff(empty))
        assertFalse("内容不像文本 ⇒ sniff false（原因③）", parser.sniff(binary))
        assertTrue("反向对照：正常文本必须 true，否则上面三条零鉴别力", parser.sniff(text))
    }

    /**
     * ★ **跨路径一致性：导入路径与打开路径对同一个文件给出同一个分类。**
     *
     * 判据的单一来源是 [tech.illusion.inkspace.import.BookRejection]。本条钉住"两条路径确实
     * 都走它"这件事——`whyItCannotBeOpened` 哪天被人写回一份自己的 `when`，这里会红。
     *
     * ### ⚠️ 为什么**不是** `assertEquals(importResult, openResult)`
     *
     * 那种写法只钉住两边的**关系**，对"**两边朝同一方向一起错**"零鉴别力：判据只有一份，
     * 改坏它，两条路径会**一起**给出同一个错答案，而"两者相等"照样成立、照样全绿。
     * 本项目在 task-11 栽过这个形状的坑。
     *
     * 所以本条把两条路径各自的产出**与一份写死的绝对期望值**比。期望值是一张
     * [RejectionExpectation] 三元组表，每一行三个字段：
     *
     * 1. `exceptionClass` —— 导入路径拿到的异常**类**（`BookRejection.of` 的直接返回值）；
     * 2. `message` —— 那个异常的**完整 message**（面向用户的中文，逐字）；
     * 3. `shownByOpenPath` —— 打开路径最终写进 `state.error` 的**完整展示文案**
     *    （`openFailureMessage` 拼的"无法打开《书名》："前缀 + 上面那句）。
     *
     * 前两个字段只有导入路径能满足，第三个只有打开路径能满足，而三者写在同一行里。于是：
     *
     * - 判据被改坏（例如 `else` 的消息改一个字）⇒ **绝对期望**那几条断言变红，
     *   即使两条路径仍然彼此相等；
     * - 两条路径分岔（有人给 `whyItCannotBeOpened` 写回一份独立的 `when`）⇒
     *   最后那条 `endsWith` 关系断言变红。
     *
     * 两半各管一种失败模式，缺一不可。**别把绝对期望改成"从另一条路径的结果推导出来"**，
     * 那等于把这条用例退回成"两边互比"。
     *
     * ### 变异对照（双向，实测记录见 Task 3 报告）
     *
     * - 把 `BookRejection.of` 的 `else` 消息改一个字（"内容不像文字" → "内容不像文本"）⇒
     *   **红在绝对期望那一半**（`message` 与 `shownByOpenPath` 两条），**不是**红在
     *   `endsWith` 那一半——后者仍然成立，因为两条路径一起变了。这正是这条用例存在的理由。
     * - 把 `whyItCannotBeOpened` 改回一份内联 `when`、并只在其中一个分支上改类 ⇒
     *   `endsWith` 与 `shownByOpenPath` 一起红。
     */
    @Test
    fun theImportPathAndTheOpenPathClassifyTheSameFileIdentically() = runTest {
        // ⚠️ 写死的绝对期望值。不得由任何一条路径的实际产出推导出来。
        val expectations = listOf(
            RejectionExpectation(
                fixture = Fixture.MISSING,
                fileName = "刚刚被删掉的书.txt",
                exceptionClass = BookFileMissingException::class.java,
                message = "打不开这个文件——它可能已被移走或删除，也可能根本不是一个普通文件。请回到书架刷新一次再试。",
                shownByOpenPath = "无法打开《刚刚被删掉的书》：" +
                    "打不开这个文件——它可能已被移走或删除，也可能根本不是一个普通文件。请回到书架刷新一次再试。",
            ),
            RejectionExpectation(
                fixture = Fixture.ZERO_BYTE,
                fileName = "一个字都没有.txt",
                exceptionClass = EmptyBookFileException::class.java,
                message = "这个文件是空的（0 字节），没有内容可读。",
                shownByOpenPath = "无法打开《一个字都没有》：这个文件是空的（0 字节），没有内容可读。",
            ),
            RejectionExpectation(
                fixture = Fixture.NUL_DENSE,
                fileName = "看起来像书.txt",
                exceptionClass = UnsupportedBookFormatException::class.java,
                message = "它看起来不是纯文本文件（内容不像文字）。InkSpace 现在只能打开 TXT，" +
                    "请确认这个文件没有被改成 .txt，或先转换成纯文本再试。",
                shownByOpenPath = "无法打开《看起来像书》：" +
                    "它看起来不是纯文本文件（内容不像文字）。InkSpace 现在只能打开 TXT，" +
                    "请确认这个文件没有被改成 .txt，或先转换成纯文本再试。",
            ),
            // ★ M2 Task 11 补的第四行。它是审查项：未授权时 `isFile`/`length()` 说真话
            // （文件在、长度对），只有真实读取会抛 EACCES ⇒ 这样的文件原先落到 `else`、
            // 被说成"内容不像文字"，那是**说错**。
            //
            // ⚠️ 这一行同时暴露了**打开路径原先的一个缺口**：`TxtParser.sniff` 对读不动的
            // 文件**抛**而不是返回 false，于是 `AppNavigator.open` 的 runCatching 会把一条裸的
            // `FileNotFoundException` 上屏（"无法打开《…》：/path (Permission denied)"，
            // 一句英文路径）。修法是 `AppNavigator.sniffOrClassify`。**本行是它唯一的哨兵。**
            RejectionExpectation(
                fixture = Fixture.UNREADABLE,
                fileName = "没有权限读的书.txt",
                exceptionClass = BookFileUnreadableException::class.java,
                // 打开路径读的是应用自己目录下的书，那里从不需要 MANAGE_EXTERNAL_STORAGE
                // ⇒ `BookRejection.of` 的 storageGranted 默认 `{ true }` ⇒ 已授权那一支。
                message = "读不到这个文件，它可能已被移走或删除，也可能在一个 InkSpace 打不开的目录里。",
                shownByOpenPath = "无法打开《没有权限读的书》：" +
                    "读不到这个文件，它可能已被移走或删除，也可能在一个 InkSpace 打不开的目录里。",
            ),
        )

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))

        // Fixture.UNREADABLE 会把一个文件 chmod 掉；跑完必须还原，否则 TemporaryFolder 的
        // 递归删除在某些平台上会留垃圾，而"上一条用例留下的脏状态"是最难查的一类失败。
        try {
        for (expected in expectations) {
            val file = materialize(expected)

            // ── 导入路径：直接问单一来源。与绝对期望比，不与打开路径比。
            val fromImport = BookRejection.of(file)
            assertEquals(
                "【导入路径】${expected.fileName} 的类必须恰为绝对期望里那个",
                expected.exceptionClass,
                fromImport::class.java,
            )
            assertEquals(
                "【导入路径】${expected.fileName} 的 message 必须逐字等于绝对期望",
                expected.message,
                fromImport.message,
            )

            // ── 打开路径：走生产的 open()。同样与绝对期望比。
            nav.open(file)
            val shown = nav.state.value.error
            assertNull("【打开路径】${expected.fileName} 不得进入阅读页", nav.state.value.reader)
            assertEquals(
                "【打开路径】${expected.fileName} 的展示文案必须逐字等于绝对期望",
                expected.shownByOpenPath,
                shown,
            )

            // ── 关系断言（第二半）：只管"两条路径没分岔"，不管"是否一起错"。
            assertTrue(
                "两条路径必须是同一份判据：展示文案应以导入路径那句结尾。" +
                    "实际展示=$shown，导入路径 message=${fromImport.message}",
                shown!!.endsWith(fromImport.message!!),
            )
        }
        } finally {
            tmp.root.listFiles()?.forEach { it.setReadable(true, true) }
        }
    }

    private enum class Fixture { MISSING, ZERO_BYTE, NUL_DENSE, UNREADABLE }

    /**
     * R5 的绝对期望值三元组（外加"造哪种夹具"与文件名两个字段）。
     *
     * [exceptionClass] 与 [message] 由导入路径满足，[shownByOpenPath] 由打开路径满足；
     * 三者写在同一行，所以"两边一起错"会打红前两者、"两边分岔"会打红后者。
     */
    private data class RejectionExpectation(
        val fixture: Fixture,
        val fileName: String,
        val exceptionClass: Class<out IOException>,
        val message: String,
        val shownByOpenPath: String,
    )

    /** 按 [RejectionExpectation.fixture] 造文件，并**先断言夹具前提成立**再交给被测代码。 */
    private fun materialize(expected: RejectionExpectation): File = when (expected.fixture) {
        Fixture.MISSING -> File(tmp.root, expected.fileName).also {
            assertFalse("夹具前提：${expected.fileName} 必须真的不存在", it.exists())
        }
        Fixture.ZERO_BYTE -> tmp.newFile(expected.fileName).also {
            assertEquals("夹具前提：${expected.fileName} 必须是 0 字节", 0L, it.length())
        }
        Fixture.NUL_DENSE -> tmp.newFile(expected.fileName).also {
            // 4096 字节里 5/8 是 NUL；开头两字节不是 UTF-16 BOM，所以走字节口径。
            it.writeBytes(ByteArray(4096) { i -> if (i % 8 < 5) 0 else (i % 250 + 1).toByte() })
            assertFalse("夹具前提：${expected.fileName} 必须被 sniff 拒收", TxtParser().sniff(it))
        }
        // ★ 纯 JVM 造不出 PICO OS 6 那个"未授权"的系统状态，但 `setReadable(false)` 造得出
        // **同一个可观测形状**：文件在、长度对、真实读取抛。两者机制不同（POSIX 权限 vs
        // Scoped Storage），而本用例断言的性质只依赖那个形状，不依赖机制。
        Fixture.UNREADABLE -> tmp.newFile(expected.fileName).also {
            it.writeBytes("内容其实是好的，只是读不到。\n".toByteArray())
            assertTrue(
                "夹具前提：这个平台必须真的支持撤销读权限，否则这一行零鉴别力",
                it.setReadable(false, false),
            )
            assertTrue("夹具前提：isFile 仍为 true —— 第一支闸因此过不去", it.isFile)
            assertTrue("夹具前提：length() 仍是真实字节数 —— 第二支闸因此过不去", it.length() > 0L)
            assertTrue(
                "夹具前提：sniff 在这个文件上**抛**而不是返回 false。" +
                    "这正是 AppNavigator.sniffOrClassify 存在的理由",
                runCatching { TxtParser().sniff(it) }.isFailure,
            )
        }
    }

    // ── 身份哈希与大小守卫的顺序 ────────────────────────────────────────────────

    /**
     * **顺序哨兵：`bookIdOf` 必须排在 `parse` 的大小守卫之后。**
     *
     * `contentHash` 对**整个文件**做 SHA-256（流式，所以不会 OOM，但耗时 O(文件大小)），
     * 而 `TxtParser.parse` 开头那道 32MiB 守卫是唯一会拒收大文件的地方。反过来排的话
     * （`bookIdOf(file) to parser.parse(file)` 就是反的，那是本轮之前的写法），一个 33MiB 的
     * 超限文件要白算一遍全量哈希才报"文件太大"，用户吃到一段毫无用处的延迟。
     *
     * 这是**性能而非正确性**问题，所以断言的是"哈希一次都没发生"这个可观测事实，
     * 而不是耗时。用注入的 `bookIdOf` 计数，不需要造 33MiB 文件。
     *
     * 变异对照：把 `open` 里那两句换回 `bookIdOf(file) to parser.parse(file)`，
     * 本条变红（`hashedFiles` 变成 `[巨著.txt]`）。
     *
     * ### 末尾那句只断言 `contains("超过")`，是**权衡后的选择**，不是遗漏
     *
     * 姊妹条 [theBookTooLargeMessageReachesTheUser] 断言了完整文案，本条**故意不**：
     * `BookTooLargeException` 的消息里嵌着算出来的体积（"40.0 MB"、"32.0 MB"），而本条的
     * `maxFileSizeBytes` 是 `file.length() - 1`，写死完整字符串就得跟着 `humanSize` 的格式
     * 和夹具文件的字节数走——那是纯脆性，而"文案有没有退化"已经由姊妹条守住了。
     *
     * 本条要守的只是**分类**：错的是"太大"而不是别的类。`contains("超过")` 今天**确实**有
     * 鉴别力——另外三类的文案里都没有"超过"二字（"它看起来不是纯文本文件…"、"打不开这个
     * 文件——它可能已被移走或删除…"、"这个文件是空的（0 字节）…"）。本轮新增了后两类，
     * 逐条核对过仍然成立。**代价是明知的**：`BookTooLargeException` 的文案哪天不再含"超过"，
     * 本条不会发现（姊妹条会）。⚠️ 将来若新增一类文案里带"超过"的错误，这条就退化成零鉴别力，
     * 那时请把它改成断言完整文案，而不是把断言调更宽。
     */
    @Test
    fun anOversizedFileIsRejectedWithoutHashingIt() = runTest {
        val file = tmp.newFile("巨著.txt")
        file.writeBytes("第一段\n\n第二段\n".toByteArray())
        // 比文件小一个字节的上限：sniff 仍会说它是文本（sniff 不看大小上限，由 book-core 的
        // `sniff still recognizes an oversized file as text` 钉住），parse 则拒收。
        val tight = TxtParser(maxFileSizeBytes = file.length() - 1)

        val nav = realParserNavigator(tight, StandardTestDispatcher(testScheduler))
        nav.open(file)

        assertEquals(
            "超限文件不得被哈希——大小守卫必须先跑",
            emptyList<String>(),
            hashedFiles,
        )
        assertNull(nav.state.value.reader)
        val shown = nav.state.value.error
        assertNotNull(shown)
        assertTrue("错因必须是\"太大\"而不是别的分类，实际是：$shown", shown!!.contains("超过"))
    }

    /**
     * 反向对照：**没超限**的书必须照常被哈希一次并进阅读页。
     *
     * 少了这条，上一条会被一个"干脆不叫 `bookIdOf` 了"的改动骗过去
     * （`hashedFiles` 恒空 ⇒ 恒绿），而那会让所有书共用同一个 bookId。
     */
    @Test
    fun aBookWithinTheLimitIsHashedExactlyOnce() = runTest {
        val file = tmp.newFile("小书.txt")
        file.writeBytes("第一段\n\n第二段\n".toByteArray())

        val nav = realParserNavigator(TxtParser(), StandardTestDispatcher(testScheduler))
        nav.open(file)

        assertEquals(listOf("小书.txt"), hashedFiles)
        assertEquals("小书", nav.state.value.reader?.bookId)
        assertEquals(2, nav.state.value.reader?.book?.blocks?.size)
    }
}
