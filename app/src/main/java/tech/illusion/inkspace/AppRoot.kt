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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.ui.reader.ReaderScreen
import tech.illusion.inkspace.ui.shelf.DevShelfScreen
import tech.illusion.inkspace.ui.theme.LocalInkPaper

/** 定时落盘周期。断电（摘下头显）最多丢这么长时间的阅读位置。 */
private const val FlushIntervalMillis = 10_000L

/** 正文字号，以 dp 表达后换成 px。**待真机校准**（spec 7.6，Task 12）。 */
private val BodyFontSize = 20.dp

/**
 * 应用入口：装配依赖并托管导航状态机。
 *
 * `AppGraph` 的键是 application context，所以整个组合期内只有一个
 * `ProgressRepository`——那一格待写值不会分裂成两格（见 `AppGraph` 的 KDoc）。
 */
@Composable
fun AppRoot(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val graph = remember(context.applicationContext) { AppGraph(context.applicationContext) }
    val navigator = remember(graph) { AppNavigator(graph.txtParser, graph.progressRepository) }
    AppRoot(navigator = navigator, modifier = modifier)
}

/**
 * 书架 ⇄ 阅读器的渲染层。状态机本体在 [AppNavigator]（那里才是可测的部分）。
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
 * 书架页至今仍是这个样子（整块灰、四角圆），那里是自洽的，所以不动它。
 *
 * `fillMaxSize()` 是承重的：底色要铺满整块面板，容器的圆角裁剪才有东西可裁。
 * 不需要在这里 `clip(RoundedCornerShape(r))`——圆角由容器给，见 `ReaderChrome` 的 KDoc。
 *
 * ### `ON_PAUSE` 不能替代"离开阅读器时 flush"
 *
 * 阅读器与书架是同一个 Activity 里的分支切换，返回书架时 Activity 一直是 resumed，
 * **`ON_PAUSE` 不会触发**。这一路只覆盖"切到别的应用 / 头显休眠"。离开阅读器由
 * [AppNavigator.back] 与 [AppNavigator.open] 承担。
 */
@Composable
fun AppRoot(navigator: AppNavigator, modifier: Modifier = Modifier) {
    val state by navigator.state.collectAsState()

    // ⚠️ 必须在阅读器分支之外，见本函数 KDoc。
    val flushScope = rememberCoroutineScope()
    val navScope = rememberCoroutineScope()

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
        DevShelfScreen(
            onOpen = { file -> navScope.launch { navigator.open(file) } },
            opening = state.opening,
            error = state.error,
            modifier = modifier,
        )
        return
    }

    Column(modifier = modifier.fillMaxSize().background(LocalInkPaper.current.background)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.Start,
        ) {
            Button(onClick = { navScope.launch { navigator.back() } }) { Text(text = "‹ 书架") }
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
