package tech.illusion.inkspace.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.android.ComposeLineBreaker
import tech.illusion.inkspace.book.android.renderPage
import tech.illusion.inkspace.book.layout.Page
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.ui.theme.LocalInkPaper

/** 正文区左右留白。 */
private val PageHorizontalPadding = 48.dp

/** 正文区上下留白。 */
private val PageVerticalPadding = 40.dp

/** 左右各占这么宽的一条竖带作为翻页热区；中间留给将来的划线/选区。 */
private const val TapZoneFraction = 0.25f

/**
 * 正文区：一块不透明的"纸" + 整页文本 + 左右翻页热区。
 *
 * 刻意**不使用** `backgroundMaterial`——透出的环境纹理会破坏长文阅读所需的稳定对比度。
 * chrome 才用磨砂材质。
 *
 * ### ⚠️ 非整数视口宽：分页与渲染必须收敛到同一个 Int
 *
 * `ComposeLineBreaker` 的调用方契约第 2 条：传给 `breakLines` 的 `maxWidthPx` 与传给
 * `BasicText` 的宽度约束**必须是同一个整数**。它内部对宽度做的是 `toInt()` **截断**，
 * 所以分页在 `floor(w)` 上断行；渲染若拿到别的宽度，逐行文本与 `LineBox` 切片就会错位——
 * 不溢出、不报错，但锚点与选区全错。
 *
 * 本函数用**整数 px 全程**避开这件事，一步都不经过 `Dp`：
 *
 * 1. `onSizeChanged` 给出的 `IntSize` 本身就是整数 px。
 * 2. 内边距用 `Dp.roundToPx()` 换成 `Int`，不是 `toPx()` 的 `Float`。
 * 3. `textWidthPx = size.width - 2 * padX` 因此是 `Int`。交给 `Paginator` 的是
 *    `Viewport(textWidthPx.toFloat(), …)`——小整数在 `Float` 上精确可表示，
 *    所以 `ComposeLineBreaker` 里的 `toInt()` 截断是恒等变换。
 * 4. 渲染侧**不用** `Modifier.width(dp)`：那会走一次 px→dp→px 的往返，凑巧相等而非保证相等。
 *    改用 [pageTextArea] 这个 `Modifier.layout`，直接把 `Constraints(maxWidth = textWidthPx)`
 *    交给 `BasicText`，与断行器收到的整数**逐位相同**。同一个 `Modifier.layout` 顺带用
 *    整数 px 偏移把文本摆到内边距之后——`Modifier.padding(dp)` 会再一次缩减约束，那就又回到
 *    dp 往返了。
 *
 * ### 为什么 [page] 可空、以及为什么测量与渲染必须在同一个 composable 里
 *
 * 视口是分页的输入，页面是分页的输出：若"有页面才组合出被测量的容器"，首帧就没有容器、
 * 没有视口、永远分不出页——死锁。所以这块纸**无条件组合**（它本来就是背景），
 * [page] 为 `null` 时只是不画字。也因此测量的容器与画字的 `BasicText` 必须在同一个
 * composable 里：内边距的 px 值是两边共用的那个数，拆开就会各算一份。
 *
 * @param typography 必须已经过 `ComposeLineBreaker.withBlankLineParagraphSpacing`，
 *   否则 [renderPage] 的 `require` 会抛。`ReaderScreen` 负责这一步。
 * @param onTextAreaChanged 正文可用区尺寸（整数 px，已扣除内边距）变化时回调。
 */
@Composable
fun PageSurface(
    page: Page?,
    blocks: List<Block>,
    breaker: ComposeLineBreaker,
    typography: Typography,
    onTextAreaChanged: (widthPx: Int, heightPx: Int) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val paper = LocalInkPaper.current
    val density = LocalDensity.current
    val padX = with(density) { PageHorizontalPadding.roundToPx() }
    val padY = with(density) { PageVerticalPadding.roundToPx() }

    // 分页与渲染共用的那个 Int。0 表示"还没被测量过"。
    var textWidthPx by remember { mutableIntStateOf(0) }

    // 热区回调用 rememberUpdatedState 读最新值，`pointerInput` 的 key 才能是 Unit：
    // onPrev/onNext 是方法引用，每次重组都是新实例，直接当 key 会让手势检测每帧重启。
    val prev by rememberUpdatedState(onPrev)
    val next by rememberUpdatedState(onNext)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(paper.background)
            .onSizeChanged { size ->
                val w = (size.width - 2 * padX).coerceAtLeast(1)
                val h = (size.height - 2 * padY).coerceAtLeast(1)
                textWidthPx = w
                onTextAreaChanged(w, h)
            }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    when {
                        offset.x < size.width * TapZoneFraction -> prev()
                        offset.x > size.width * (1f - TapZoneFraction) -> next()
                        else -> Unit
                    }
                }
            },
    ) {
        if (page != null && textWidthPx > 0) {
            BasicText(
                // style 必须是 breaker.textStyle 原样 + 只改颜色：颜色不影响字形推进宽度，
                // 因此断行不变。改字号/字重/字体/行高就等于改了断行，当前分页立即失效
                // （见 ComposeLineBreaker.textStyle 的 KDoc）。
                text = breaker.renderPage(page, blocks, typography),
                style = breaker.textStyle(typography).copy(color = paper.ink),
                modifier = Modifier.pageTextArea(padX, padY, textWidthPx),
            )
        }
    }
}

/**
 * 把文本约束到**恰好** [widthPx] 个像素宽，并按整数 px 偏移摆放到内边距之后。
 *
 * 这是"分页宽度与渲染宽度是同一个 Int"的落地点，理由见 [PageSurface] 的 KDoc。
 * 高度不设上限：分页已经保证一页装得下，渲染这边不该再截断——真出现溢出要看得见，
 * 而不是被静默裁掉。
 *
 * 自身尺寸报父容器的约束上限（父是 `fillMaxSize` 的 Box，因此有界）。无界时退回
 * "文本尺寸 + 偏移"，避免把 `Constraints.Infinity` 当成像素数传给 `layout`。
 */
private fun Modifier.pageTextArea(offsetXPx: Int, offsetYPx: Int, widthPx: Int) =
    layout { measurable, constraints ->
        val placeable = measurable.measure(Constraints(maxWidth = widthPx))
        val width =
            if (constraints.hasBoundedWidth) constraints.maxWidth else placeable.width + offsetXPx
        val height =
            if (constraints.hasBoundedHeight) constraints.maxHeight else placeable.height + offsetYPx
        layout(width, height) { placeable.place(offsetXPx, offsetYPx) }
    }
