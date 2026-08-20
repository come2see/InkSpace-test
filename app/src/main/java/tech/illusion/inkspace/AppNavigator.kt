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
 * 成败全在下面那条"换书前 flush"上，而 composable 里的时序在纯 JVM 下没法断言。
 *
 * ### ⚠️ 换书之前必须 await 一次 flush —— 这是主机制
 *
 * `ProgressRepository` 的待写值**只有一格、不按 bookId 分桶**（它的契约第 3 条）。于是
 * `record(A, …)` 之后若不 flush 就 `record(B, …)`，A 的位置**永久丢失**——症状正是"退出重进
 * 位置不丢"反过来。而"离开阅读器"这个动作**不触发** `Activity.onPause`（阅读器与书架是同一个
 * Activity 里的分支切换），所以生命周期回调救不了它。
 *
 * [open] 因此在**构造下一本书的 [ReaderViewModel] 之前** `suspend` 等 `vm.flush()` 返回。
 * 返回时前一本必已落盘：`flush` 的整个"读快照 → upsert → CAS 清空"都在它自己的 `withLock`
 * 内完成（见 `ProgressRepository.flush`）。
 *
 * **这条是确定性的，且有可执行哨兵**：
 * `switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed`
 * 断言事件序列恰好是 `[flushed:A, created:B]`——删掉这次 flush、或把它挪到构造之后，都变红。
 *
 * `ReaderScreen` 的 `DisposableEffect` 那一路是**尽力而为的第二道**（它的 KDoc 说明了残余窗口），
 * 不能替代本条。
 *
 * ### ⚠️ [gate] 把两次导航串起来，理由是 [back] 先清状态后 flush
 *
 * [back] 先把 [reader] 置空（让 UI 立刻响应），再 flush 上一本。若此时另一次 [open] 能并发挤进来，
 * 它看到 `reader == null` 就会跳过自己那次 flush，于是新书的 [ReaderViewModel] 可能在旧书的
 * flush 取到快照**之前**就 record 上去——那一格待写值被覆盖，旧书位置丢失。
 *
 * **这个窗口在生产里很窄，但 [gate] 让它按构造不存在。** 窄是因为 B 的第一次 record 要等
 * `ReaderScreen` 组合出来、`LaunchedEffect { restore() }` 跑完，真实 Room 的 upsert 通常早就
 * 落完了；`AppRoot` 里 `back()` 与 `open()` 是同一个作用域上两次独立的 `launch`，所以它们**确实**
 * 会在挂起点上交错，不是纯理论。代价是解析期间第二次点击会排队（[opening] 就是为了让这件事
 * 在界面上看得见）。
 *
 * **有哨兵**：`leavingTheReaderFlushesBeforeTheNextBookCanBeOpened` —— 并发 `back()` + `open(B)`，
 * 去掉 [gate] 后事件序列翻转成 `[created:B, flushed:A]` 变红。**它依赖假 DAO 里那段 `delay` 把
 * 窗口撑开**（delay 去掉后即使删了 [gate] 这条也全绿，实测），见 `LoggingProgressDao` 的 KDoc。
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
     */
    suspend fun open(file: File) = gate.withLock {
        // ① 主机制：换书前 await 一次 flush。见类 KDoc。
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
     * 回到书架，并把当前这本落盘。
     *
     * 先清状态、后 flush：清状态是同步的，用户点"书架"立刻就走；flush 在 [gate] 内继续，
     * 下一次 [open] 排在它后面（见类 KDoc）。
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
