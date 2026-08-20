package tech.illusion.inkspace.ui.reader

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.android.ComposeLineBreaker
import tech.illusion.inkspace.book.layout.Paginator
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.book.layout.Viewport

/** 定时落盘周期。摘下头显直接断电最多丢这么久的阅读位置。 */
private const val FlushIntervalMs = 15_000L

/**
 * 阅读页容器：正文区 + 底部 chrome。
 *
 * ### 断行器实例的生命周期是承重的
 *
 * `remember(measurer, density)` **不是**随手写的 key：`ComposeLineBreaker` 内部按
 * `Typography` 缓存**实测**行高，靠"measurer / density 变化必然要求新建实例"来保证缓存不过期
 * （见它的 KDoc）。少写一个 key 就等于让缓存跨 density 变化存活，行高静默用错。
 *
 * ### 段间距对齐在这里做，不交给调用方
 *
 * `renderPage` 要求 `paragraphSpacingPx == lineHeightPx(typography)`，违约直接抛。取值的唯一
 * 正确入口是 `withBlankLineParagraphSpacing`，而它**依赖实测行高**，所以必须在拿到 `breaker`
 * 之后算、并随 `typography` 变化重算。放在这里而不是要求调用方先对齐，是因为"忘了对齐"的后果
 * 是阅读页第一次渲染就崩；而这个 helper 是幂等的（对已对齐的输入原样返回同一个值），
 * 调用方多做一次也无害。
 *
 * ### 离开阅读器时的 flush
 *
 * 定时 flush 挂在 `LaunchedEffect` 上，会随本 composable 一起被取消；而阅读器与书架是同一个
 * Activity 里的分支切换，返回书架**不触发** `ON_PAUSE`。于是"离开阅读器"这个动作若不显式
 * flush，就一次都不会落盘，随后打开另一本书的 record 会把上一本的待写值冲掉
 * （`ProgressRepository` 契约第 3 条：待写值只有一格）。
 *
 * 因此本函数要求传入 [flushScope]——**一个生命周期长于阅读器分支的作用域**（Activity 级或
 * Application 级；不能是 `rememberCoroutineScope()`，那个会跟着一起被取消），并在
 * `DisposableEffect` 的 `onDispose` 里用它 flush 一次。
 *
 * `CoroutineStart.UNDISPATCHED` 是刻意的：它让协程体在 `onDispose` 内**同步**执行到第一个真正
 * 的挂起点，于是 `ProgressRepository.flush` 在锁内取待写值快照这一步发生在 `onDispose` 返回
 * 之前——换书时新书的第一次 record 一定晚于这个快照。
 *
 * **残余窗口（未消除，实测未做）**：若此刻恰有另一次 flush 持着 `ProgressRepository` 的锁，
 * `mutex.withLock` 会真的挂起，快照就晚于 `onDispose` 返回。此时若新书的 record 抢在快照之前，
 * 上一本的位置仍会丢。要彻底关掉这个窗口，得由 Task 11 在构造下一本书的 ViewModel **之前**
 * `await` 一次 `vm.flush()`（`suspend fun flush()` 就是留给这条路径的）。
 *
 * @param typography 基础排版参数。**不需要**调用方先对齐段间距，本函数会做。
 * @param flushScope 生命周期长于阅读器分支的作用域，用于离开阅读器时落盘。
 */
@Composable
fun ReaderScreen(
    vm: ReaderViewModel,
    blocks: List<Block>,
    typography: Typography,
    flushScope: CoroutineScope,
    modifier: Modifier = Modifier,
) {
    val state by vm.state.collectAsState()
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val breaker = remember(measurer, density) { ComposeLineBreaker(measurer, density) }
    val paginator = remember(breaker) { Paginator(breaker) }
    // 段间距对齐后的那一份，交给 Paginator 与 renderPage 的都是它，不是入参。
    val aligned = remember(breaker, typography) { breaker.withBlankLineParagraphSpacing(typography) }

    Column(modifier = modifier.fillMaxSize()) {
        PageSurface(
            page = state.page,
            blocks = blocks,
            breaker = breaker,
            typography = aligned,
            onTextAreaChanged = { widthPx, heightPx ->
                vm.onLayoutChanged(
                    paginator,
                    Viewport(widthPx.toFloat(), heightPx.toFloat()),
                    aligned,
                )
            },
            onPrev = vm::prevPage,
            onNext = vm::nextPage,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        )
        ReaderChrome(state = state, modifier = Modifier.fillMaxWidth())
    }

    LaunchedEffect(vm) { vm.restore() }

    LaunchedEffect(vm) {
        while (true) {
            delay(FlushIntervalMs)
            vm.flush()
        }
    }

    DisposableEffect(vm) {
        onDispose {
            // UNDISPATCHED：让待写值的快照在 onDispose 内同步取到，见本函数 KDoc。
            flushScope.launch(start = CoroutineStart.UNDISPATCHED) { vm.flush() }
        }
    }
}

/**
 * 底部 chrome：章节名 + 页码 + 全书百分比。
 *
 * 这里**用**磨砂材质：chrome 是浮在纸上的一层原生控件，透出环境纹理是想要的效果；
 * 正文区则相反（见 [PageSurface]）。
 */
@Composable
private fun ReaderChrome(state: ReaderState, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .backgroundMaterial()
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = state.chapterTitle,
            color = PicoTheme.colorScheme.labelPrimary,
            style = PicoTheme.typography.bodyMedium,
        )
        Text(
            text = "${state.pageInChapter}/${state.pagesInChapter} · " +
                "${(state.percent * 100).toInt()}%",
            color = PicoTheme.colorScheme.labelSecondary,
            style = PicoTheme.typography.bodyMedium,
        )
    }
}
