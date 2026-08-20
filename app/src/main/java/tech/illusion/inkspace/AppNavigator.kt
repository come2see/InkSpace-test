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
import tech.illusion.inkspace.data.ProgressRepository
import tech.illusion.inkspace.ui.reader.ReaderViewModel
import java.io.File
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
 * 组合 `DevShelfScreen`，而 [open] 的唯一发起点就在那里：
 *
 * ```
 * 读 A → 点"‹ 书架"（back() 清状态后 flush A）→ 书架 → 点 B（open(B) 在 gate 外排队）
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
 * ### 解析必须隔离
 *
 * 一本坏书只能让这一本打不开。[parser] 的 `parse` 会抛（`BookTooLargeException`、编码/IO 故障），
 * 所以它被 `runCatching` 包着，失败写进 [AppState.error]，书架照常可用。
 * `BookTooLargeException.message` 本来就是面向用户的中文，直接展示。
 *
 * @param parseDispatcher 解析跑在这里。`TxtParser.parse` 会一次性读全文并切段，
 *   32MiB 的上限意味着它可能占用秒级 CPU，绝不能在 Main 上跑。
 * @param bookIdOf 书的身份。默认是**文件内容哈希**，不是路径——同一本书换个文件名仍是同一本，
 *   而不同内容占用同一个文件名不会互相冒领进度。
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
     * 打开一本书：先把上一本落盘，再解析，再构造状态机。
     *
     * 无论解析成功与否，那次 flush 都已经发生——把它放在解析**之前**而不是"成功之后、构造之前"，
     * 是因为"坏书打不开"和"上一本的位置该不该保住"是两件无关的事。
     *
     * 那次 flush 是**前向护栏**（当前 UI 走不到，M2 会让它变成主路径），不是主机制；
     * 主机制是 [back] 那一路。见类 KDoc。
     */
    suspend fun open(file: File) = gate.withLock {
        // ① 前向护栏：换书前 await 一次 flush。当前 UI 走不到，M2 会让它变成主路径。见类 KDoc。
        _state.value.reader?.let { flushBestEffort(it.vm) }

        _state.value = AppState(opening = file.nameWithoutExtension)

        // ② 解析隔离。runCatching 里全是非 suspend 调用，所以它不会吞掉 CancellationException。
        val loaded = withContext(parseDispatcher) {
            runCatching { bookIdOf(file) to parser.parse(file) }
        }

        _state.value = loaded.fold(
            onSuccess = { (id, book) -> AppState(reader = OpenBook(id, book, readerFactory(book, id))) },
            onFailure = { cause -> AppState(error = openFailureMessage(file, cause)) },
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
 * 打开失败时给用户的一句话。
 *
 * 统一带上"无法打开《书名》"的前缀，即使 `cause.message` 自己也提到了文件名
 * （`BookTooLargeException` 就是这样，于是书名会出现两次）。宁可重复：换成"有 message 就
 * 原样显示"的话，`FileNotFoundException` 这类只带路径的消息就完全看不出是哪本书。
 */
internal fun openFailureMessage(file: File, cause: Throwable): String =
    "无法打开《${file.nameWithoutExtension}》：" + (cause.message ?: cause::class.java.simpleName)

/**
 * 文件内容的 SHA-256，小写十六进制。用作 `bookId`。
 *
 * 流式读、64KiB 缓冲：`TxtParser` 允许 32MiB 的书，`readBytes()` 再多吃一份那么大的数组是
 * 纯浪费——哈希本来就不需要整块内容同时在内存里。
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
