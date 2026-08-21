package tech.illusion.inkspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.data.BookRepository
import tech.illusion.inkspace.ui.library.DeleteTarget
import tech.illusion.inkspace.ui.library.LibraryScreen
import tech.illusion.inkspace.ui.library.displayTitle
import tech.illusion.inkspace.ui.picker.BookPickerSheet
import tech.illusion.inkspace.ui.picker.defaultBookCategories
import tech.illusion.inkspace.ui.reader.ReaderScreen
import tech.illusion.inkspace.ui.theme.LocalInkPaper
import java.io.File

/** 定时落盘周期。断电（摘下头显）最多丢这么长时间的阅读位置。 */
private const val FlushIntervalMillis = 10_000L

/** 正文字号，以 dp 表达后换成 px。**待真机校准**（spec 7.6，Task 12）。 */
private val BodyFontSize = 20.dp

/**
 * 阅读器 chrome 的字面量与 test tag。理由与 `LibraryText` 相同（断言钉标识符、不钉文案）。
 */
object AppRootText {
    /** 返回书库。文案指着**目的地**，所以 Task 13 把"‹ 书架"改成了"‹ 书库"。 */
    const val BACK_TO_LIBRARY = "‹ 书库"

    /** 阅读器整体。分支哨兵的正向锚点，见 `LibraryText.TAG_ROOT` 的 KDoc。 */
    const val TAG_READER = "reader-root"

    /** 那颗返回按钮。 */
    const val TAG_BACK = "reader-back"
}

/**
 * 应用入口：装配依赖、托管导航状态机、并把选择器接到导入流水线上。
 *
 * `AppGraph` 是**进程级单例**（构造器私有，唯一入口 `AppGraph.get`），所以那一格待写值不会
 * 分裂成两格 —— 见 `AppGraph` 的 KDoc。这里的 `remember` 只是省掉每次重组的一次 `get`，
 * **不再**是"单例性"的唯一保障。
 */
@Composable
fun AppRoot(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val graph = remember(context.applicationContext) { AppGraph.get(context.applicationContext) }
    val navigator = remember(graph) { AppNavigator(graph.txtParser, graph.progressRepository) }

    // 导入跑在 AppRoot 自己的作用域上，而**不是**选择器的：`onPicked` 的第一件事就是关掉
    // sheet（用户不该盯着一个空着的选择器等复制完成），若 launch 在 sheet 的作用域上，
    // 关闭的同时协程就被取消了 —— 一个"点了导入什么也没发生"的静默失败。
    val importScope = rememberCoroutineScope()

    AppRoot(
        navigator = navigator,
        library = graph.library,
        modifier = modifier,
    ) { dismiss ->
        BookPickerSheet(
            fileSource = graph.fileSource,
            storageAccess = graph.storageAccess,
            categories = defaultBookCategories,
            onDismiss = dismiss,
            onPicked = { path ->
                dismiss()
                importScope.launch { graph.importOne(path) }
            },
        )
    }
}

/**
 * 书库 ⇄ 阅读器的渲染层。状态机本体在 [AppNavigator]（那里才是可测的部分）。
 *
 * ### 闭环的形状（Task 13）
 *
 * ```text
 * 书库页（首屏）──点「导入」──▶ [picker] 弹层
 *                                 │ 未授权 ⇒ 权限门说明屏（跳系统设置 / 手动复检）
 *                                 └ 已授权 ⇒ 浏览 → 单选 → 确认
 *                                              │
 *                                    AppGraph.importOne
 *                                    （BookImporter 五步 → ImportSink 落库）
 *                                              │
 *                        BookRepository.library() 的 Flow 自己发一次新列表
 *                                              ▼
 *                          书库页多一张卡（或一条失败卡）──点开──▶ 阅读器
 *                                              ◀──「‹ 书库」back() + flush──┘
 * ```
 *
 * **没有任何一步是"刷新"**。M1 的 `DevShelfScreen` 有一颗刷新按钮，因为它列的是目录
 * （目录不是 Compose 的可观察状态）；书库页列的是 Room 行，Flow 自己会来。
 *
 * ### ⚠️ 进度必须走 Flow，一次性 `suspend` 读会显示 10 秒前的百分比
 *
 * [AppNavigator.back] 是"先清状态、后 flush"，所以书库页重组时上一本的 flush 还没落盘。
 * 一次性读拿到的必然是**上一个 flush 周期**的旧百分比，症状是"读了 5 分钟退回书库、
 * 进度显示 5 分钟前的位置"——**看起来像进度没保存**。这里传的是 [BookRepository] 本体
 * （由 `LibraryScreen` 的 `collectAsState` 收），不是一份快照列表，正是为此。
 *
 * ### ⚠️ [ReaderScreen] 的 `flushScope` 必须在**阅读器分支之外** remember
 *
 * 判据是"在哪一层 `remember`"，不是"是不是 `rememberCoroutineScope()`"。这里取的
 * [flushScope] 属于 `AppRoot` 本身——书架/阅读器切换时它不会被取消，所以阅读器
 * `onDispose` 里那次 fire-and-forget 的 flush 真的会跑。
 *
 * 若把它挪进 `else` 分支内部（或换成 `LaunchedEffect` 里的 `this`），后果是**静默的**：
 * `launch(start = UNDISPATCHED)` 在已取消的作用域上**一行都不执行**，没有异常、没有日志。
 * 见 `ReaderScreen` 的 KDoc。**这条护栏是散文，没有可执行断言**——真正的保障是
 * [AppNavigator.open] 里"换书前 await flush"那条主机制，它有哨兵。
 *
 * ### ⚠️ 定时 flush 必须包 `runCatching`
 *
 * `ProgressRepository.flush` 按契约第 4 条**故意不吞异常**。裸写
 * `while (true) { delay(…); vm.flush() }` 会因**一次**瞬时数据库故障让整个循环**永久停摆**
 * （异常终止循环并向上传播），此后"待写值保留、下一次 flush 仍能落盘"这条性质就没有"下一次"
 * 可依。`ReaderScreen` 早先自带的那份定时器已由 Task 10 删除，避免两份同时跑。
 *
 * ### ⚠️ 阅读器分支的那个 `Column` 必须自己画底色
 *
 * 顶栏那个 `Row` 早先**没有**画背景，于是露出的是**窗口容器自己的** `Material.Regular`
 * （`AndroidManifest` 里 `pico.spatial.windowcontainer.materialbackground = 1`）。
 * 那就是真机截图里"顶栏是灰的"的成因——不是我们画了灰色，而是我们**什么都没画**。
 * 书库页至今仍是这个样子（整块灰、四角圆），那里是自洽的，所以不动它。
 * ⚠️ **哨兵状态：无**（背景是绘制，语义树里没有它）。
 *
 * `fillMaxSize()` 是承重的：底色要铺满整块面板，容器的圆角裁剪才有东西可裁。
 * 不需要在这里 `clip(RoundedCornerShape(r))`——圆角由容器给，见 `ReaderChrome` 的 KDoc。
 *
 * ### `ON_PAUSE` 不能替代"离开阅读器时 flush"
 *
 * 阅读器与书架是同一个 Activity 里的分支切换，返回书架时 Activity 一直是 resumed，
 * **`ON_PAUSE` 不会触发**。这一路只覆盖"切到别的应用 / 头显休眠"。离开阅读器由
 * [AppNavigator.back] 与 [AppNavigator.open] 承担。
 *
 * @param library 书库页的数据源。传 [BookRepository] 本体而不是一份列表，见上面那段。
 * @param picker 选择器弹层。**是一个插槽**（`null` ⇒ 「导入」按钮点了不弹任何东西）。
 *   为什么是插槽而不是在这里直接组合 `BookPickerSheet`：那样本函数就要认识
 *   `FileSource` / `StorageAccess` / `AppGraph`，而 5 条接线哨兵一条都不关心选择器 ——
 *   它们会被迫各造一份权限探针与文件源夹具。参数是 `(onDismiss) -> Unit` 而不是
 *   `@Composable () -> Unit`：关闭时机由本函数持有（`pickerOpen`），插槽里那个 sheet
 *   拿到的是"怎么关"，而不是自己维护一份可见性 —— 两份可见性状态会漂移。
 */
@Composable
fun AppRoot(
    navigator: AppNavigator,
    library: BookRepository,
    modifier: Modifier = Modifier,
    picker: (@Composable (onDismiss: () -> Unit) -> Unit)? = null,
) {
    val state by navigator.state.collectAsState()

    // ⚠️ 必须在阅读器分支之外，见本函数 KDoc。
    val flushScope = rememberCoroutineScope()
    val navScope = rememberCoroutineScope()

    // 删除跑在这里，而**不是**书库页分支内部的作用域上：删除的第一件事就是让那张卡从
    // `Flow` 里消失，卡消失会让书库页重组。作用域取在 AppRoot 本身，重组不会取消它。
    // （与 `AppRoot(modifier)` 里 `importScope` 同一个理由：那里是"关掉 sheet 就取消导入"。）
    val deleteScope = rememberCoroutineScope()

    // 选择器的可见性。**唯一**一份，见 picker 参数的 KDoc。
    var pickerOpen by remember { mutableStateOf(false) }


    val density = LocalDensity.current
    val typography = remember(density) {
        Typography(
            fontSizePx = with(density) { BodyFontSize.toPx() },
            lineSpacingMultiplier = 1.8f,
            // 随便给一个值：ReaderScreen 会用 withBlankLineParagraphSpacing 覆盖它
            // （那是唯一正确的取值入口，因为它依赖实测行高）。
            paragraphSpacingPx = 0f,
            fontFamilyId = "system",
        )
    }

    val reader = state.reader
    if (reader == null) {
        LibraryScreen(
            repository = library,
            // ★ displayTitle 而不是 file.nameWithoutExtension：副本按**内容哈希**定名，
            // 取文件名会让"正在打开《…》"与"无法打开《…》"两处漏出 64 位十六进制
            // （Task 4 实测的那条缺口，修法就在这一行）。见 AppNavigator.open 的 ★ 段。
            onOpenBook = { row ->
                navScope.launch {
                    navigator.open(File(row.book.filePath), displayTitle(row.book))
                }
            },
            onImport = { pickerOpen = true },
            // 二次确认已经在书库页里做完了（见 LibraryScreen 的 onDelete 参数 KDoc）——
            // 这里**不要**再问一次。两支各自的删除语义见 DeleteTarget 的表：
            // 书籍删副本 + 进度 + 行，失败卡只删那一行记录（它的 sourcePath 指向用户自己的书）。
            onDelete = { target ->
                deleteScope.launch {
                    when (target) {
                        is DeleteTarget.Book -> library.delete(setOf(target.bookId))
                        is DeleteTarget.Failure -> library.clearFailure(target.sourcePath)
                    }
                }
            },
            opening = state.opening,
            error = state.error,
            modifier = modifier,
        )
        // 弹层组合在书库页**之后**：BasicSheet 走独立 window，顺序不影响遮挡，
        // 但放在这里读起来与"书库页上弹出一层"一致。
        if (pickerOpen && picker != null) {
            picker { pickerOpen = false }
        }
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag(AppRootText.TAG_READER)
            .background(LocalInkPaper.current.background),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.Start,
        ) {
            Button(
                onClick = { navScope.launch { navigator.back() } },
                modifier = Modifier.testTag(AppRootText.TAG_BACK),
            ) { Text(text = AppRootText.BACK_TO_LIBRARY) }
        }
        ReaderScreen(
            vm = reader.vm,
            // 传原始 typography：段间距对齐由 ReaderScreen 内部做。
            // 块流**不**从这里传：它必须与页面同源，所以由 vm 自己交出（见 ReaderScreen 的 KDoc）。
            typography = typography,
            flushScope = flushScope,
            modifier = Modifier.weight(1f),
        )
    }

    // 定时落盘。runCatching 是承重的，见本函数 KDoc。
    LaunchedEffect(reader.vm) {
        while (true) {
            delay(FlushIntervalMillis)
            runCatching { reader.vm.flush() }
        }
    }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, reader.vm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                // flushScope 而不是 navScope：两者生命周期在这里相同，但语义上这是一次
                // 落盘而不是一次导航。runCatching 同上：抛到作用域的未捕获异常处理会崩 App。
                flushScope.launch { runCatching { reader.vm.flush() } }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}
