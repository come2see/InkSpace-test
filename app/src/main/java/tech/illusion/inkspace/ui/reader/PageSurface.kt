package tech.illusion.inkspace.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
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
 *
 * ### ⚠️ 但"chrome 才用磨砂材质"这半句已被真机反馈推翻
 *
 * 原设计是"正文区实心纸质、chrome 用 `backgroundMaterial` 磨砂材质浮起"（spec 7.2 也这么
 * 写着，那一节尚未同步）。用户在真机截图上要求**整块面板同一个颜色**，于是 `ReaderChrome`
 * 与 `AppRoot` 的顶栏都改成了同一个 `LocalInkPaper.background`。
 *
 * 顺带修掉的是底部直角：磨砂材质那一层**逃出**窗口容器的圆角裁剪，会把下面两个角盖成直角。
 * 完整的实测因果记在 [ReaderChrome] 的 KDoc 里。**本函数这一侧没有改动**——它一直画的就是
 * 实心底色，一直是被容器正确裁圆的那一半。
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
 * 4. 渲染侧直接把 `Constraints(maxWidth = textWidthPx)` 交给 `BasicText`
 *    （见 [pageTextArea]），与断行器收到的整数**逐位相同**。
 *
 * 由 `paginationWidthEqualsTheWidthBasicTextReceives` 在 density 2.625（分数 density，
 * 整个链路上最容易出现取整误差的一档）上钉住。
 *
 * **`Modifier.width(dp)` 这条路我没走，但"它会错"是我未证实的说法。** 早先这里写着
 * "px→dp→px 的往返凑巧相等而非保证相等"：复审在设备上算过，那条往返的误差约 `1e-4` px，
 * 远低于 `roundToPx` 的 0.5 取整阈值，所以它**实际上也会给出同一个 Int**。
 * 不走它的真实理由只是"少一次不必要的单位换算"，不是"它是错的"。
 *
 * ### 为什么测量与渲染必须在同一个 composable 里，以及 [page] 为什么可空
 *
 * **内边距的 px 值是两边共用的那个数。** `textWidthPx` 由 `size.width - 2 * padX` 得出，
 * 而 `BasicText` 拿到的约束也必须是同一个 `textWidthPx`；测量在一个 composable、内边距在
 * 另一个 composable 里各写一份 dp 常量，就是同一个数被算两次——这是 [page] 可空、
 * 纸面无条件组合的**真实理由**。
 *
 * **注意这里并不存在"死锁"这回事。** 抽象上"若测量容器本身也是条件组合的，首帧就没有容器、
 * 没有视口、永远分不出页"成立，但那是一个**条件句**：只要被测量的容器无条件组合、只有内容是
 * 条件的，就没有问题。复审在设备上实测了简报 Step 4 的确切形状（外层 `Box` 无条件 +
 * `state.page?.let { PageSurface(...) }`）：首帧即报出 `w=1200 h=800`、页面正常产出。
 * 所以**不要把"改成可空"的功劳记在防死锁上**，那个因果是假的。
 *
 * @param typography 必须已经过 `ComposeLineBreaker.withBlankLineParagraphSpacing`，
 *   否则 [renderPage] 的 `require` 会抛。`ReaderScreen` 负责这一步。
 * @param onTextAreaChanged 正文可用区尺寸（整数 px，已扣除内边距）变化时回调。
 * @param onTextLayout 正文的 `TextLayoutResult`。生产代码不用它（默认空实现），
 *   它是 instrumented test 唯一能观测到"`BasicText` 实收的约束宽是多少、排了几行、多高"的
 *   入口——那三件事只有 Compose 运行时才知道，靠推理会出错（复审的 Critical-1 就是一例）。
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
    onTextLayout: (TextLayoutResult) -> Unit = {},
) {
    val paper = LocalInkPaper.current
    val density = LocalDensity.current
    val padX = with(density) { PageHorizontalPadding.roundToPx() }
    val padY = with(density) { PageVerticalPadding.roundToPx() }

    // 存的是**容器原始尺寸**，不是扣完内边距的结果，于是宽/高在**组合阶段**派生。
    //
    // ⚠️ 这段理由被改过三次，**前两版都写了假因果**。第三版（本版）是唯一有实测支撑的，
    //    而它的结论是"**本形态没有哨兵**"——别再把它读成"某个测试钉住了它"。
    //
    // ❌ 第一版："density 变化而容器像素尺寸不变时 `onSizeChanged` **不会重新触发**，
    //    于是 `padX` 是新值、缓存的宽是旧值。" —— **假的，已独立复现证伪。** 把实现退回
    //    "在 `onSizeChanged` 里算好并缓存派生宽"的形态、在回调里打探针，4 档 density 循环下
    //    每一档都重新触发了：
    //        padX=126 derivedW=2308 → padX=130 derivedW=2300
    //                              → padX=144 derivedW=2272 → padX=126 derivedW=2308
    //    原因是那个 lambda 捕获了 `padX`，density 变化使 modifier 节点更新、回调被重新调用。
    //
    // ❌ 第二版（照抄复审）："真正的缺陷是**一帧偏斜**——`onSizeChanged` 跑在 layout 阶段、
    //    子节点测量之后，所以上报新面积的那一帧 `BasicText` 还按上一次组合的宽测量，
    //    分页器拿到 2300 而 `BasicText` 拿到 2308；缓存形态下 (B) 稳定变红 2/2。"
    //    —— **我复现不出来。** 同一个退回形态下：**7 条 instrumented 全绿**，(B) 不红；
    //    再加一道配对探针（每次派生 + 每次 `BasicText` 测量都打一行）显示**任何一次派生之后
    //    的每一次测量都用的是新宽**，没有出现过"派生成 2300 之后还在 2308 上测量"：
    //        derivedW=2308 → measure 2308, 2308
    //        derivedW=2300 → measure 2300, 2300
    //        derivedW=2272 → measure 2272, 2272
    //    即**偏斜在这个配置下根本没发生**，(B) 也就无从变红。
    //
    //    差异成因（**推断，未进一步实验**）：instrumented 用例在 `breaker` 重建时
    //    （density 变化必然重建）把 `shown` 置回 null，于是那一帧正文**根本没有被组合**，
    //    携带旧宽的那一次测量不存在。跨 density 保留页面的调用方才会暴露它。
    //
    // ✅ 本形态保留的真实理由：**构造性不变式，不是实测差异**。`padX` 与 `textWidthPx` 同属
    //    一次组合的产物，所以"分页器与 `BasicText` 拿到不同宽"这件事**按构造不可能**发生，
    //    无论调用方拿它的页面怎么办。退回缓存形态则把这一点变成"取决于调用方在 density 变化时
    //    是否恰好丢掉了旧页面"。
    //
    // **哨兵状态：无。** 退回形态 7 条全绿，所以本仓库**没有**任何用例能区分两种写法。
    // 改动这两行时不要指望测试会响。
    var containerSize by remember { mutableStateOf<IntSize?>(null) }
    val measured = containerSize
    // 分页与渲染共用的那个 Int。null 表示"还没被测量过"。
    val textWidthPx = measured?.let { (it.width - 2 * padX).coerceAtLeast(1) }
    val textHeightPx = measured?.let { (it.height - 2 * padY).coerceAtLeast(1) }

    // 热区回调用 rememberUpdatedState 读最新值，`pointerInput` 的 key 才能是 Unit：
    // onPrev/onNext 是方法引用，每次重组都是新实例，直接当 key 会让手势检测每帧重启。
    val prev by rememberUpdatedState(onPrev)
    val next by rememberUpdatedState(onNext)

    if (textWidthPx != null && textHeightPx != null) {
        LaunchedEffect(textWidthPx, textHeightPx) { onTextAreaChanged(textWidthPx, textHeightPx) }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(paper.background)
            .onSizeChanged { containerSize = it }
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
        if (page != null && textWidthPx != null) {
            BasicText(
                // style 必须是 breaker.textStyle 原样 + 只改颜色：颜色不影响字形推进宽度，
                // 因此断行不变。改字号/字重/字体/行高就等于改了断行，当前分页立即失效
                // （见 ComposeLineBreaker.textStyle 的 KDoc）。
                text = breaker.renderPage(page, blocks, typography),
                style = breaker.textStyle(typography).copy(color = paper.ink),
                modifier = Modifier.pageTextArea(padX, padY, textWidthPx),
                onTextLayout = onTextLayout,
            )
        }
    }
}

/**
 * 把文本约束到**恰好** [widthPx] 个像素宽、**不给高度上限**，并按整数 px 偏移摆放到内边距之后。
 *
 * ### 它存在的唯一真实理由：不给高度上限
 *
 * 分页已经保证一页装得下，所以渲染这边只要如实排出来就行；一旦出现溢出，那是分页与渲染
 * 分叉的信号，**必须看得见**，不能被静默裁掉。`Modifier.padding(dp)` 会把 `maxHeight`
 * 收成有界值，溢出就会被截断——那正是最难查的一类失败（不崩、不报错、结果全错）。
 *
 * ### 早先这里写的承重理由是**假的**，已更正
 *
 * 原文写着"**不能用** `Modifier.padding(dp)`：它会在约束上再减一次 dp，又回到 px→dp→px
 * 往返了"。复审把 `Modifier.pageTextArea(...)` 原地换成
 * `Modifier.padding(horizontal = …, vertical = …)`，在 density 2.625 上重跑，得到
 * `w=1323 cw=1323 lines=16/16 rh=704 taps=1/1`——**逐位相同**。原因是
 * `Modifier.padding` 内部做的就是 `start.roundToPx() + end.roundToPx()`，与本文件里那个
 * `padX` 是**同一次 `roundToPx()`**，不存在任何"往返"。
 *
 * 所以：宽度收敛这件事 `padding` 也做得到，[pageTextArea] 在这一点上**不是承重的**。
 * 承重的只有"不给高度上限"这一条。
 *
 * ### 自身尺寸
 *
 * 报父容器的约束上限（父是 `fillMaxSize` 的 Box，因此有界）。无界时退回"文本尺寸 + 偏移"，
 * 避免把 `Constraints.Infinity` 当成像素数传给 `layout`。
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
