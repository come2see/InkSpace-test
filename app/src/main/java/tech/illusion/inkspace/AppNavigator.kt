package tech.illusion.inkspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tech.illusion.inkspace.book.BookParser
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.UnsupportedBookFormatException
import tech.illusion.inkspace.data.ProgressRepository
import tech.illusion.inkspace.import.BookRejection
import tech.illusion.inkspace.ui.reader.ReaderViewModel
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** 当前打开的一本书：内容哈希、块流、状态机。三者同生同死，所以打包成一个对象。 */
class OpenBook internal constructor(
    val bookId: String,
    val book: ParsedBook,
    val vm: ReaderViewModel,
)

/**
 * 应用级导航状态。三个字段互斥使用：
 *
 * - [reader] 非空 ⇒ 在阅读页；
 * - [reader] 为空且 [opening] 非空 ⇒ 在书架上，正在解析这本书（解析大文件在真机上是秒级的，
 *   没有这个字段用户看不出点击是否生效）；
 * - [reader] 与 [opening] 都为空 ⇒ 在书架上，[error] 非空则同时显示上一次打开失败的原因。
 */
data class AppState(
    val reader: OpenBook? = null,
    val opening: String? = null,
    val error: String? = null,
)

/**
 * 书架 ⇄ 阅读器的导航状态机。**不认识 Compose**，因此可以在纯 JVM 下用假解析器与假 DAO
 * 做确定性回归（`AppNavigatorTest`）。`AppRoot` 只负责把 [state] 渲染出来。
 *
 * 把它从 composable 里抽出来不是为了分层美观：M1 验收标准第 6 条（"退出重进位置不丢"）的
 * 成败全在下面那些落盘时序上，而 composable 里的时序在纯 JVM 下没法断言。
 *
 * ## ⚠️ 两条落盘路径，主次别记反了（这里写反过一次）
 *
 * 共同前提：`ProgressRepository` 的待写值**只有一格、不按 bookId 分桶**（它的契约第 3 条）。
 * 于是 `record(A, …)` 之后若不 flush 就 `record(B, …)`，A 的位置**永久丢失**。而"离开阅读器"
 * 这个动作**不触发** `Activity.onPause`（阅读器与书架是同一个 Activity 里的分支切换），
 * 所以生命周期回调救不了它。
 *
 * ### 主机制 = [back] 的 flush + [gate] 的串行化
 *
 * 这是生产里**唯一实际发生**的换书路径，因为 `AppRoot` 只在 `state.reader == null` 的分支里
 * 组合 `LibraryScreen`（Task 13 之前是 `DevShelfScreen`），而 [open] 的唯一发起点就在那里：
 *
 * ```
 * 读 A → 点"‹ 书库"（back() 清状态后 flush A）→ 书库 → 点 B（open(B) 在 gate 外排队）
 * ```
 *
 * [back] 先把 [AppState.reader] 置空（UI 立刻响应），再 flush 上一本。若此时另一次 [open] 能
 * 并发挤进来，它看到 `reader == null` 就会跳过自己那次 flush，于是新书的 [ReaderViewModel]
 * 可能在旧书的 flush 取到快照**之前**就 record 上去——那一格待写值被覆盖，旧书位置丢失。
 * `AppRoot` 里这两次导航是同一个作用域上两次独立的 `launch`，**确实**会在挂起点上交错，
 * 不是纯理论；[gate] 让这个窗口按构造不存在。代价是解析期间第二次点击会排队
 * （[AppState.opening] 就是为了让这件事在界面上看得见）。
 *
 * **哨兵两条**：
 * - `leavingTheReaderThenOpeningAnotherBookFlushesFirst` —— **顺序**路径，逐字对应上面那条链，
 *   而且**不依赖夹具的 delay**。这是验收第 6 条最贴切的一条。
 * - `leavingTheReaderFlushesBeforeTheNextBookCanBeOpened` —— **并发** `back()` + `open(B)`，
 *   钉 [gate]；去掉 [gate] 后事件序列翻转成 `[created:B, flushed:A]` 变红。**它依赖假 DAO 里
 *   那段 `delay` 把窗口撑开**（delay 去掉后即使删了 [gate] 也全绿，实测），
 *   见 `LoggingProgressDao` 的 KDoc。
 *
 * ### 前向护栏 = [open] 里那次预 flush（**当前 UI 走不到，但必须留着**）
 *
 * [open] 在**构造下一本书的 [ReaderViewModel] 之前** `suspend` 等 `vm.flush()` 返回。
 * 返回时前一本必已落盘：`flush` 的整个"读快照 → upsert → CAS 清空"都在它自己的 `withLock`
 * 内完成（见 `ProgressRepository.flush`）。
 *
 * **但它在当前 UI 下几乎是空转**：能让 [open] 看见非空 `reader` 的唯一时机是"点了 A、解析
 * 还没完成时又点了 B"，而那时 A 的 [ReaderViewModel] 从未被 `ReaderScreen` 组合过、
 * `restore()` 没跑过，那一格待写值必然是空的。
 *
 * **不要因此把它当冗余删掉。** M2 的书库页一旦提供"阅读器内直接跳到另一本"（侧栏、目录、
 * 搜索结果），它**立刻变成主路径**，而它的失败是静默的。这是已知会到来的场景，不是 YAGNI。
 * 哨兵：`switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed`。
 *
 * ### 第三道：`ReaderScreen` 的 `DisposableEffect`
 *
 * 尽力而为，且有残余窗口（它的 KDoc 说明了）。不能替代上面任何一条。
 *
 * ### 解析必须隔离，且失败要**分类**
 *
 * 一本坏书只能让这一本打不开。[parser] 的 `parse` 会抛（`BookTooLargeException`、编码/IO 故障），
 * 所以它被 `runCatching` 包着，失败写进 [AppState.error]，书架照常可用。
 * `BookTooLargeException.message` 本来就是面向用户的中文，直接展示。
 *
 * "格式不支持"是**另一类**，而且**只能由 `sniff` 给出**：`parse` 在非文本输入上不保证抛异常
 * （详见 [open] 的 KDoc）。所以 [open] 在 `parse` 之前调一次 `sniff`，`false` 转成
 * [UnsupportedBookFormatException]，走同一个错误态。
 *
 * **但 `sniff` 的 `false` 有三个互不相关的成因**（不是普通文件、零字节、内容不像文本），一个
 * `Boolean` 分不出它们。所以拒收之后还要过一次 [whyItCannotBeOpened]，分出
 * [BookFileMissingException] / [EmptyBookFileException] / [UnsupportedBookFormatException]
 * 三类——否则"这本书刚被删掉"会被报成"它看起来不是纯文本文件"，那正是 spec 第 5 章要禁止的。
 * ⚠️ 那次分类的**判据本体已不在本文件**：它是 [tech.illusion.inkspace.import.BookRejection] 的
 * `of`，因为 M2 的导入通道要在导入侧做同样的分类，两边各写一份就会各自漂移。
 * [whyItCannotBeOpened] 只是转发。完整论证（含"为什么分类在 `sniff` 之后"、残余耦合、
 * spec 第 5 章那五类与本组异常类的对应关系）见 [open] 与
 * [tech.illusion.inkspace.import.BookRejection]。
 *
 * 还有**第四类**在 `sniff` 放行之后才判得出来：`parse` 解完一个块都没有（只含空白字符的文件），
 * 报 [BlankBookFileException]。见 [open] 的 KDoc"第三个问题：解得开 ≠ 读得到字"。
 *
 * @param parseDispatcher 解析跑在这里。`TxtParser.parse` 会一次性读全文并切段，
 *   32MiB 的上限意味着它可能占用秒级 CPU，绝不能在 Main 上跑。
 * @param bookIdOf 书的身份。默认是**文件内容哈希**，不是路径——同一本书换个文件名仍是同一本，
 *   而不同内容占用同一个文件名不会互相冒领进度。它读**整个文件**，所以 [open] 只在 `parse`
 *   （连带它的大小守卫）通过之后才调它，见 [open] 的 KDoc。
 * @param readerFactory 只为可测而存在：测试用它观测"第二本的 ViewModel 是在哪一刻被构造的"。
 *   生产代码用默认值。
 */
class AppNavigator(
    private val parser: BookParser,
    private val progressRepo: ProgressRepository,
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val bookIdOf: (File) -> String = { it.contentHash() },
    private val readerFactory: (ParsedBook, String) -> ReaderViewModel =
        { book, id -> ReaderViewModel(book, progressRepo, id) },
) {

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    /** 串行化 [open] / [back]，见类 KDoc。 */
    private val gate = Mutex()

    /**
     * 打开一本书：先把上一本落盘，再判格式、解析、算身份，最后构造状态机。
     *
     * 无论解析成功与否，那次 flush 都已经发生——把它放在解析**之前**而不是"成功之后、构造之前"，
     * 是因为"坏书打不开"和"上一本的位置该不该保住"是两件无关的事。
     *
     * 那次 flush 是**前向护栏**（当前 UI 走不到，M2 会让它变成主路径），不是主机制；
     * 主机制是 [back] 那一路。见类 KDoc。
     *
     * ### ⚠️ 第 ② 步三件事的**顺序是承重的**，两条各自的理由
     *
     * **`sniff` 必须在 `parse` 之前，否则"这不是文本文件"根本没人报。** M1 的 `DevShelfScreen`
     * （Task 13 已删）按**扩展名**筛 `.txt`、从不调 `sniff`；Task 13 之后调用方换成了书库页，
     * 它打开的是导入时已经 `sniff` 过的副本 —— 但**这道闸一步都不能省**，因为副本躺在
     * `filesDir` 里可能被截断、被清空、或在 `libraryByRecentlyRead` 那一次发射之后消失
     * （下面那段"真实可达"已经按新路径重写）。而本方法只在 `parse` **抛异常**时才设
     * [AppState.error]——`TxtParser.parse` 在这里**抛不出来**：探测器返回 null → 回落 UTF-8 →
     * `String(bytes, UTF_8)` 把不可解码字节换成 U+FFFD → 而 **U+0000 在 Kotlin 的 `trim()` 口径下
     * 不算空白字符**（这句话只在这个口径下成立——Java 的 `String.trim()` 会剥掉 NUL，结论相反；
     * 见 `TxtParser.splitParagraphs` 的 KDoc），活过了 `trim` 与 `filter`。上游实测：一个 NUL 密集的二进制改名成 `.txt` 会被**当成一本
     * 乱码书正常打开**（那个样本 608 块、4 个"第 N 节"，NUL 比例 0.626）。`sniff` 本身一直是
     * 对的（0.626 >= 0.3 ⇒ 判二进制），只是 M1 的这条路径没用它。本轮的哨兵夹具是构造的
     * （4096 字节里 5/8 为 NUL ⇒ 0.625），块数/节数没有复算——那两个数是上游样本的性质，
     * 不是判据。spec 第 5 章要求"解析失败必须分类"，
     * [UnsupportedBookFormatException] 就是"格式不支持"那一类。
     * 哨兵：[tech.illusion.inkspace.AppNavigatorTest] 的
     * `aBinaryFileRenamedToTxtIsRejectedAsNotAText`。
     *
     * **但那个 `false` 不能直接翻译成"格式不支持"** ——它有**三个互不相关的成因**：不是普通文件、
     * 零字节、内容不像文本（`TxtParser.sniff` 的第一行就是前两个）。一个 `Boolean` 携带不了
     * "为什么"，而 [tech.illusion.inkspace.book.BookParser.sniff] 的返回类型必须留成 `Boolean`
     * （M2 的导入通道要遍历候选解析器，那里 `false` 不是错误，见它的 KDoc）。所以拒收之后由
     * [whyItCannotBeOpened] **补一次分类**，否则用户点了一本刚被 `rm` 掉的书，看到的会是
     * "它看起来不是纯文本文件（内容不像文字）"——而 spec 第 5 章要的恰恰是分类。
     *
     * ⚠️ **"真实可达"的理由在 Task 13 换了**（原来的理由已随 `DevShelfScreen` 失效）：
     * 书库页拿的是 Room 里的 `filePath`，而**行的存在不保证文件的存在**。用户清了应用数据的
     * 一部分、`filesDir/books` 下的副本被外部工具删掉、或者一次 `renameTo` 之后进程被杀，
     * 都会留下"有卡片、没文件"的状态 ⇒ [BookFileMissingException] 这一支照旧可达。
     * `import_failures` 那条路更直接：那张表的行本身就是"这个文件我们打不开"。
     *
     * 分类**故意放在 `sniff` 之后而不是之前**（"先自查 `isFile`/`length`，再问 `sniff`"是本轮
     * 先写后撤的写法）。两个理由：
     *
     * 1. 放在之前就成了**复制 `sniff` 的前置条件**——`sniff` 哪天改了第一行，这道前置闸就静默
     *    过期，那正是本条要修的形状。放在之后，`sniff` 仍是**唯一**决定"收不收"的闸，本方法
     *    只决定"这次拒收该怎么跟用户说"。
     * 2. 放在之前会让 `open` 在**成功路径上也去碰文件系统**，而 `AppNavigatorTest` 的时序用例
     *    刻意让 [File] 只当"名字 + 身份"用、完全不碰磁盘（见那个类的 KDoc）。实测：先写成前置
     *    闸时，那 6 条时序用例全部变红。
     *
     * **第三个问题：解得开 ≠ 读得到字。** `sniff` 判"收不收"、[whyItCannotBeOpened] 判"拒收了
     * 该怎么说"，两者都不回答"解出来还剩不剩内容"。`TxtParser.splitParagraphs` 会滤掉空白段落，
     * 于是一个只含空白字符的 `.txt`（`printf '\n\n\n' > x.txt`，3 字节）把**两道闸全过**：
     * `sniff` 返回 `true`（字节构成上无可指责）、`length() != 0`（确实不是 0 字节），而 `parse`
     * 返回一本 **0 块 0 章**的书。实测它会一路开进阅读页：`ReaderViewModel` 的退化分支兜住不崩
     * （`page=null`、翻页无动作），但用户看到的是一张白页、chrome 显示 `0/0 · 0%`、没有任何
     * 解释——正是 [EmptyBookFileException] 声称要防的症状，只是经由一个"不是 0 字节"的文件到达
     * （Task 12 里随手可造：只有空行的文件、被截断的 `adb push`、内容被清空但文件还在）。
     * 所以这里在 `parse` **之后**补一道 `book.blocks.isEmpty()`，报 [BlankBookFileException]。
     *
     * 放在 navigator 而不是 `sniff` / parser，理由与上面第 1 点同构：`sniff` 只看前 4096 字节、
     * 并且仍是**唯一**决定"收不收"的闸；"整份解出来还剩不剩内容"只有拿到 `parse` 的产物才知道，
     * 而本方法是唯一同时握着这两样的地方。**这不是给 `sniff` 加判据**——那件事
     * `TxtParser.looksLikeText` 已两次裁掉（要拿"正常的书打不开"这类假阴性去换），方向更糟。
     * 哨兵：`aWhitespaceOnlyFileIsRejectedInsteadOfOpeningABlankPage`。
     *
     * @see whyItCannotBeOpened 关于残余耦合的说明在那里。
     *
     * **已知代价（不修）**：`sniff` 挡不住 ASCII 密集的容器格式——真 JPEG 的头部 NUL 比例实测
     * 只有 0.0249，PDF 是 0.000，改名成 `.txt` 仍会被当书打开。那是 `TxtParser.looksLikeText`
     * 已裁定"只记录、不升级判据"的已知边界（升级判据要拿 GBK/Big5 短片段的假阴性去换，
     * 方向更糟），由 `KNOWN LIMITATION - an ASCII dense binary renamed to txt still opens as a
     * book` 钉成可执行文档。
     *
     * ### ⚠️ 打开失败会丢掉**当前已打开的那本书**（今天无害，M2 会变成回归）
     *
     * 第 ② 步之前就已经把状态设成了 `AppState(opening = …)`，所以失败时落到的是
     * `AppState(error = …)`、`reader == null`——用户不是"留在刚才那本书上"，而是被送回书架。
     * 今天走不到：本方法的唯一调用点在 `AppRoot` 的 `state.reader == null` 分支里，进来时
     * `reader` 本来就是 null。**但 M2 一加"阅读中直接跳到另一本"，它立刻变成一条真实的回归**
     * ——那正是第 ① 步那次预 flush 预留的场景（见类 KDoc"前向护栏"），两处前瞻性注释必须一起读。
     *
     * 本轮**只记录、不改**：当前 [AppState] 的三个字段是互斥的，表达不了"停在阅读页上同时显示
     * 一条打开失败"，所以"保住旧书"这件事需要先动状态形状。谁将来加那个入口，请同时决定
     * 失败语义（保住 `reader`，还是明确接受退回书架）。
     *
     * **[bookIdOf] 必须在 `parse` 之后**，因为它对**整个文件**做 SHA-256，而 `parse` 开头那道
     * 32MiB 守卫是唯一会拒收大文件的地方。反过来（本方法早先就是反的）意味着一个 33MiB 的文件
     * 要白算一次全量哈希才报"文件太大"，用户看到可见延迟。这是性能而非正确性，但顺序是免费的。
     * 哨兵：`anOversizedFileIsRejectedWithoutHashingIt`。
     *
     * ### ★ [displayTitle]：为什么打开一个文件还要额外告诉它"这本书叫什么"
     *
     * Task 4 实测出的缺口：导入的副本按**内容哈希**定名（`<bookId>.txt`），而本方法原先
     * 两处都取 `file.nameWithoutExtension` ⇒ 用户看到"正在打开《3a5f…》…"与
     * "无法打开《3a5f…64 位十六进制…》：…"。文件名在这条路径上**不再是**人认得的名字，
     * 所以显示名必须由调用方给。`:app` 的书库页给的是
     * [tech.illusion.inkspace.data.BookEntity.title]（`parseMeta` 在**源文件**上取的那个）。
     *
     * ### ⚠️ 那个默认值的辩护在 Task 13 之后**不再成立**（如实记下，不要照旧引用）
     *
     * 早先这里写的是：默认值"不是 `BookRepository.titleOrder` 那种陷阱，因为对
     * `DevShelfScreen` 这种'文件名就是用户起的名字'的调用方它是**正确**取值"。
     * Task 13 删掉了 `DevShelfScreen`，于是**生产侧一个用默认值的调用方都没有了** ——
     * 唯一的调用点（书库页）显式传 [tech.illusion.inkspace.ui.library.displayTitle]。
     * 默认值现在**只服务测试夹具**，也就是说它已经退化成 `titleOrder` 那种形状：
     * 第二个生产调用方漏传它，症状是"《3a5f…》"而**不是**编译错误。
     *
     * **本轮保留它**（删掉要改约二十处夹具调用，风险大于收益），但把这条记在这里：
     * 谁加第二个 [open] 的调用点，请显式传 `displayTitle`；谁有余量，请把默认值删掉、
     * 让夹具显式传。哨兵：`theDisplayTitleComesFromTheCallerSoAHashNamedCopyDoesNotLeakHex`
     * （它钉的是"传了就用传的那个"，**不钉**"漏传会怎样"）。
     */
    suspend fun open(file: File, displayTitle: String = file.nameWithoutExtension) = gate.withLock {
        // ① 前向护栏：换书前 await 一次 flush。当前 UI 走不到，M2 会让它变成主路径。见类 KDoc。
        _state.value.reader?.let { flushBestEffort(it.vm) }

        _state.value = AppState(opening = displayTitle)

        // ② 解析隔离。runCatching 里全是非 suspend 调用，所以它不会吞掉 CancellationException。
        //    四件事的顺序见本方法 KDoc，别重排：sniff（判能不能开，只读 4096 字节）→
        //    parse（含 32MiB 守卫）→ 空内容判据 → bookIdOf（全量 SHA-256）。
        val loaded = withContext(parseDispatcher) {
            runCatching {
                if (!sniffOrClassify(file)) throw whyItCannotBeOpened(file)
                val book = parser.parse(file)
                // 判据在 bookIdOf 之前：拒收的文件不该白算一次全量 SHA-256（同 32MiB 守卫的理由）。
                if (book.blocks.isEmpty()) throw BlankBookFileException(file.name)
                bookIdOf(file) to book
            }
        }

        _state.value = loaded.fold(
            onSuccess = { (id, book) -> AppState(reader = OpenBook(id, book, readerFactory(book, id))) },
            onFailure = { cause -> AppState(error = openFailureMessage(displayTitle, cause)) },
        )
    }

    /**
     * 回到书架，并把当前这本落盘。**这是 M1 验收第 6 条实际依赖的那次 flush。**
     *
     * 先清状态、后 flush：清状态是同步的，用户点"书架"立刻就走；flush 在 [gate] 内继续，
     * 下一次 [open] 排在它后面（见类 KDoc）。
     *
     * 哨兵：`leavingTheReaderThenOpeningAnotherBookFlushesFirst`（顺序）与
     * `leavingTheReaderFlushesBeforeTheNextBookCanBeOpened`（并发，钉 [gate]）。
     */
    suspend fun back() = gate.withLock {
        val leaving = _state.value.reader ?: return@withLock
        _state.value = AppState()
        flushBestEffort(leaving.vm)
    }

    /**
     * `sniff` 已经说了"不收"，本函数只回答"**为什么**不收"——把那个 `Boolean` 补回成 spec 第 5 章
     * 要求的分类。理由与"为什么放在 `sniff` 之后"见 [open] 的 KDoc。
     *
     * 注意本函数只处理"`sniff` 拒收"这一支。`sniff` **放行**之后仍可能解出一本 0 块的书
     * （只含空白字符的文件），那是 [BlankBookFileException] 的事，判据在 [open] 里 `parse`
     * 之后——它不能放到这里，因为这里还没有 `parse` 的产物。
     *
     * ### 每个分支都是关于这个文件的**独立为真**的事实，不是对 `sniff` 判据的镜像
     *
     * 这是本条路径与"前置闸"写法的关键差别。`!file.isFile` 与 `length() == 0L` 在
     * [BookRejection.of] 里被**重新求值**，成立才用；所以即使 `sniff` 的判据将来改了，
     * 那两个正分支也**说不出假话**——最坏的退化是某个新的"非内容"拒收原因落到 `else` 分支上，
     * 被说成"内容不像文字"，也就是**不够具体**，而不是**说错**。
     *
     * ### ⚠️ 判定本身已经搬走了：本函数只是转发
     *
     * 判据的**单一来源**是 [BookRejection.of]，因为 M2 的导入通道要在导入侧做**同样的**分类，
     * 两边各写一份就是 `de389cd` 那个 bug 的第二次发生（`book-core-contracts.md` §5.1：
     * 「两处判据会各自漂移」）。本函数保留成 `private` 转发，是为了不扩大 [AppNavigator] 的
     * 表面积——把它提成 `internal` 只为了可测会多暴露一个成员，而 [BookRejection.of] 本身
     * 就是公开可测的。
     *
     * 残余耦合（`else` 分支等价于断言"`sniff` 剩下的那个 `false` 只可能是内容不像文本"）、
     * 它为什么排除不了、以及"谁给 `sniff` 加第四个拒收原因该改哪几处"——全部跟着判定搬到了
     * [BookRejection] 的 KDoc。**别在这里重写一份**，那正是 §4「改了 A，B 里的论证静默过期」
     * 的形状。钉住那条耦合的哨兵仍在本文件的测试里：
     * `the sniff gate cannot tell these three apart - hence open classifies first`。
     */
    private fun whyItCannotBeOpened(file: File): IOException = BookRejection.of(file)

    /**
     * `sniff`，但**它抛 IO 异常时也当成"不收"**——因为对读不动的文件 `sniff` 抛而不是返回 `false`。
     *
     * ### 为什么这一层是必要的（M2 Task 11 发现，之前是一条静默的缺口）
     *
     * `TxtParser.sniff` 的第二行是 `file.readBytesUpTo(4096)`，它直通 `inputStream()`。
     * 所以一个"在盘上、但读不动"的文件（未授予 `MANAGE_EXTERNAL_STORAGE` 的
     * `/sdcard` 路径、被 `chmod 000` 的文件）会让 `sniff` **抛 `FileNotFoundException`**，
     * 而不是返回 `false`。那个异常被 [open] 的 `runCatching` 接住、经
     * [openFailureMessage] 上屏，用户看到的是「无法打开《书名》：/storage/emulated/0/…
     * (Permission denied)」——**一句英文路径**，正是 spec 第 5 章那条"解析失败必须分类"要禁止的。
     *
     * `BookImporter` 的第 ② 步（`probeReadable` 前置）在导入侧堵的是**同一个洞**；
     * 打开侧原先没有对应物。两侧现在都走 [BookRejection]，
     * 由 `AppNavigatorTest.theImportPathAndTheOpenPathClassifyTheSameFileIdentically`
     * 的第四行（`Fixture.UNREADABLE`）钉住。
     *
     * ⚠️ **已知代价**：一次**瞬时**的 IO 故障（读到一半磁盘掉了，重试就好了）也会被送进
     * [BookRejection.of]；那里的第三支会再读一次，若这次读成功就落到 `else`、
     * 被说成"格式不支持"——**那是假话**。选择接受它，理由是两害相权：
     * 常态是权限/文件消失（分类正确），瞬时 IO 故障在本地文件源上罕见；
     * 而把裸的 `FileNotFoundException` 上屏是**每次都错**。
     * ⚠️ 只 catch `IOException`：`OutOfMemoryError` 之类不该被说成"这本书的格式不支持"。
     */
    private fun sniffOrClassify(file: File): Boolean =
        try {
            parser.sniff(file)
        } catch (unreadable: IOException) {
            false
        }

    /**
     * flush 一次，吞掉数据库故障。
     *
     * `ProgressRepository.flush` 按契约第 4 条**故意不吞异常**；但在导航路径上把它抛出去，
     * 后果是"数据库出一次错 ⇒ 换不了书 / 退不回书架"，比丢一次进度更糟。而**待写值仍然保留**，
     * `AppRoot` 的定时器或下一次导航还能把同一个位置写下去。
     *
     * `CancellationException` 必须原样重抛：`flush` 会在 `Mutex.withLock` 上挂起，
     * 把取消当普通失败吞掉就会让本协程在已取消的状态下继续往下解析。
     */
    private suspend fun flushBestEffort(vm: ReaderViewModel) {
        try {
            vm.flush()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (ignored: Throwable) {
            // 见上。
        }
    }
}

/**
 * 要打开的文件已经不在了（或根本不是一个普通文件）。
 *
 * 与 [UnsupportedBookFormatException]、`BookTooLargeException` 并列，是 spec 第 5 章那组
 * "解析失败必须分类"里的一类；同样继承 [IOException]、同样自带面向用户的中文 [message]。
 *
 * **为什么定义在 `:app` 而不是 `book-core`**：这不是解析器对格式的裁定，而是导航层对"我这次
 * 要打开的那个 `File` 还在不在"的裁定。`BookParser` 的契约里没有、也不该有这一类——它拿到的
 * 就是一个 `File`，"这个 `File` 从哪来、还在不在"是调用方的问题。
 *
 * [message] 里刻意不带文件名，理由与 [UnsupportedBookFormatException] 相同：
 * [openFailureMessage] 已经拼了"无法打开《书名》："的前缀。
 */
class BookFileMissingException(
    /** 出问题的文件名（不含路径）。不进 [message]，理由见类 KDoc。 */
    val fileName: String,
) : IOException("打不开这个文件——它可能已被移走或删除，也可能根本不是一个普通文件。请回到书架刷新一次再试。")

/**
 * 要打开的文件是 0 字节。
 *
 * 与 [BookFileMissingException] 同族（定义在 `:app` 的理由见那里）。单独成一类是因为它与
 * "内容不像文本"是**两件不同的事**：0 字节的 `.txt` 是一个**没有内容**的文本文件，
 * 不是"内容不像文字"。
 *
 * 这一类顺带挡住一个只在 app 侧存在的坑：`TxtParser.parse` 对空文件**不抛**（`readBytes()`
 * 得到空数组 → 空文本 → `blocks` 为空列表），所以若把空文件放过这道闸，它会变成一本 0 块的
 * 书一路开进阅读页（`ReaderViewModel` 有退化分支兜着、不崩，但用户看到一页空白且没有任何解释）。
 *
 * ⚠️ **但 `length() == 0L` 只覆盖那个症状的一部分，别把它当成"白页"的防线。** 那道防线是
 * [BlankBookFileException]：只含空白字符的文件不是 0 字节，从这里过得去，却同样解成 0 块的书。
 * 本类的判据与文案都严格限定在"真的是 0 字节"上——它**不能**被拿去复用，否则会对一个 11 字节
 * 的文件声称"0 字节"，那是假话。
 */
class EmptyBookFileException(
    /** 出问题的文件名（不含路径）。不进 [message]，理由见 [BookFileMissingException]。 */
    val fileName: String,
) : IOException("这个文件是空的（0 字节），没有内容可读。")

/**
 * 文件在盘上（`isFile` 为真、`length()` 非零），但**一次真实读取尝试失败了**。
 *
 * 与 [BookFileMissingException]、[EmptyBookFileException]、[BlankBookFileException] 同族
 * （定义在 `:app` 的理由见前者）。它是 [BookRejection] KDoc 里那句
 * 「谁将来给 `sniff` 加第四个"非内容"的拒收原因（不可读、权限不足……），请同时在那两条
 * 用例里补一行、在 `of` 里补一个分支」**兑现的那个分支**。
 *
 * ### 为什么必须独立成类而不是复用上面任何一个
 *
 * 审查在 PICO OS 6 上实测（`m2-preflight.md` §4 的表，M2 Task 11 复核）：未授予
 * `MANAGE_EXTERNAL_STORAGE` 时 `/sdcard/Download` 下的文件 **`isFile` 返回 `true`、
 * `length()` 返回真实长度**，而 `inputStream()` 抛 `FileNotFoundException: EACCES`。
 * 于是这样的文件会**穿过** [BookFileMissingException] 与 [EmptyBookFileException] 两道闸，
 * 落到 `else` 上，被说成 [UnsupportedBookFormatException]——「它看起来不是纯文本文件
 * （内容不像文字）」。那不是"不够具体"，那是**说错**：文件可能是一本完好的书，
 * 缺的只是权限。这与 `de389cd` 修掉的那个 bug 是**同一形状**，只是成因换了一个。
 *
 * ### ⚠️ 两支文案，判据不同、给出的下一步动作也不同
 *
 * | [storagePermissionMissing] | 文案 | 下一步 |
 * | --- | --- | --- |
 * | `true` | 「…还没有『访问全部文件』的权限…」 | **由权限门跳系统设置**（本类**自己不起 Intent**） |
 * | `false` | 「读不到这个文件，它可能已被移走或删除…」 | **不引导跳设置** |
 *
 * 第二支**刻意不提权限**：权限已经给了，再把用户送去系统设置只会让人困惑
 * （他到了那儿会看到开关已经是开的）。这条与 [BookFileMissingException] 的文案接近
 * **是有意的**——用户要做的事确实一样（去看看那个文件还在不在）；两者仍是两个类，
 * 因为 `ImportFailureEntity.reasonClass` 是**会被代码比较**的值
 * （见 `ImportOutcome.Failed.reasonClass`），把"读不动"混进"不存在"会让重试策略分不出
 * "重试可能有用"（权限刚给上）与"重试必然无用"（文件真没了）。
 *
 * ### 谁决定这个 `Boolean`
 *
 * [BookRejection.of] 的 `storageGranted` 参数，由**接线层**注入
 * `StorageAccess::granted`。本类不认识 `Environment`、也不起 Intent——
 * "提示 + 跳转"归权限门（`ui/picker/PermissionGate`），
 * `BookImporter` 只负责返回一个可分辨的拒收类型。这条分层是 M2 定下的，别打破。
 */
class BookFileUnreadableException(
    /** 出问题的文件名（不含路径）。不进 [message]，理由见 [BookFileMissingException]。 */
    val fileName: String,
    /** `true` ⇒ 大概率是 `MANAGE_EXTERNAL_STORAGE` 没给；`false` ⇒ 已授权但就是读不动。 */
    val storagePermissionMissing: Boolean,
) : IOException(
    if (storagePermissionMissing) {
        "读不到这个文件——InkSpace 还没有「访问全部文件」的权限。请先允许 InkSpace 访问全部文件，再回来重试。"
    } else {
        "读不到这个文件，它可能已被移走或删除，也可能在一个 InkSpace 打不开的目录里。"
    }
)

/**
 * 文件不空、`sniff` 也认它是文本，但**解出来一个块都没有**（例如整个文件只有空行与空格）。
 *
 * 与 [BookFileMissingException]、[EmptyBookFileException] 同族（定义在 `:app` 的理由见前者）。
 * 单独成一类而不复用 [EmptyBookFileException]：那一类的文案会对一个 11 字节的文件声称
 * "0 字节"，那是**假话**；两者的判据也确实不同——一个问"文件有没有字节"，一个问
 * "解出来有没有字"。
 *
 * 为什么这道闸在 [AppNavigator.open] 而不在 `sniff` 或 `TxtParser`，见 `open` 的 KDoc
 * （"第三个问题：解得开 ≠ 读得到字"）。
 *
 * [message] 里刻意不带文件名，理由同 [BookFileMissingException]。
 */
class BlankBookFileException(
    /** 出问题的文件名（不含路径）。不进 [message]，理由见 [BookFileMissingException]。 */
    val fileName: String,
) : IOException("这个文件里没有可读的文字，它可能只包含空格和换行。")

/**
 * 打开失败时给用户的一句话。
 *
 * 统一带上"无法打开《书名》"的前缀，即使 `cause.message` 自己也提到了文件名
 * （`BookTooLargeException` 就是这样，于是书名会出现两次）。宁可重复：换成"有 message 就
 * 原样显示"的话，[UnsupportedBookFormatException]、[BookFileMissingException]、
 * [EmptyBookFileException]、[BlankBookFileException]、[BookFileUnreadableException]
 * 这五类**刻意不带文件名**的消息就完全看不出是哪本书——
 * 而书架上一次能看到好几本，"这个文件是空的"单独一句话没有指向。
 *
 * ⚠️ **早先这里举的例子是 `FileNotFoundException`（"这类只带路径的消息看不出是哪本书"）。
 * 那个例子现在已经不成立，别再照它推理**：[AppNavigator.open] 的第 ② 步先查 `isFile`，
 * 文件不存在时抛的是 [BookFileMissingException]，`parse` 里那次 `readBytes()` 根本走不到。
 * `FileNotFoundException` 如今只能从 `isFile` 通过之后、`readBytes()` / `contentHash()` 的
 * `inputStream()` 执行之前那个 TOCTOU 窗口里漏出来（或者权限问题），也就是**理论可达、
 * 实践上罕见**。上面换成了三个**当前真实可达**的例子。
 *
 * ### ⚠️ 第一个参数是**书名**，不再是 `File`（Task 12 改）
 *
 * 原签名是 `(file: File, cause: Throwable)`，书名取 `file.nameWithoutExtension`。
 * 那在导入通道落地之后就是错的：副本按内容哈希定名，《书名》位置漏出一串十六进制
 * （Task 4 用一条断言钉住了当时的现状，并注明"修法在展示层"）。
 * **把 `File` 换成 `String` 是承重的**：留着 `File` 参数，就一定会有人再从它身上取名字。
 * 现在这个函数**拿不到文件**，所以它无从取错。
 */
internal fun openFailureMessage(displayTitle: String, cause: Throwable): String =
    "无法打开《$displayTitle》：" + (cause.message ?: cause::class.java.simpleName)

/**
 * 文件内容的 SHA-256，小写十六进制。用作 `bookId`。
 *
 * 流式读、64KiB 缓冲：`TxtParser` 允许 32MiB 的书，`readBytes()` 再多吃一份那么大的数组是
 * 纯浪费——哈希本来就不需要整块内容同时在内存里。
 *
 * ### ⚠️ 调用顺序要求：**在体积守卫之后**调用
 *
 * 本函数无论文件多大都会**读完整个文件**（流式，所以不会 OOM，但时间是 O(文件大小)）。
 * 它没有、也不应该有自己的大小上限——身份计算不该猜"多大算太大"。因此调用方必须先让
 * `BookParser.parse` / `parseMeta` 的 `BookTooLargeException` 那道闸跑完：否则一个 33MiB 的
 * 超限文件会先白算一次全量 SHA-256，再报"文件太大"，用户等到的那段延迟毫无用处。
 * `AppNavigator.open` 的第 ② 步按 `sniff → parse → bookIdOf` 排序正是为此，
 * 由 `anOversizedFileIsRejectedWithoutHashingIt` 钉住。
 */
internal fun File.contentHash(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
