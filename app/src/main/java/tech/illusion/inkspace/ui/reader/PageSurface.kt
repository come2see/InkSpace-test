package tech.illusion.inkspace.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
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

/** 首次提示遮罩的黑色不透明度。判断值，见 [TapHintOverlay]。 */
private const val TapHintScrimAlpha = 0.45f

/**
 * 正文区：一块不透明的"纸" + 整页文本 + 左右翻页热区 + 首次进入的热区提示遮罩。
 *
 * ### ⚠️ 输入判定一条都不在本函数里
 *
 * 落点属于左区/右区/死带、这一下点击是消费遮罩还是翻页、摇杆去抖——**全部**在
 * `ReaderInput.kt`（[tapZoneOf] / [resolveTap] / [ThumbstickPager] / [axisValueOf]），
 * 由 `ReaderInputTest` 在纯 JVM 下逐条钉住。本函数只做**渲染与分派**。
 *
 * 理由是可测性，不是洁癖：`docs/engineering/device-pipeline.md` §5 实测
 * **`pico-cli shell input tap` 对空间容器一个事件都送不到**，所以"射线真的点到了左热区"
 * 只能人工验收。留在这里的判定就只能靠戴头显发现它写错了。
 *
 * ### 摇杆左右翻页（spec §7.3）**本轮没有做**，而且是刻意的
 *
 * 曾经在这里接过一层 `onKeyEvent` + `focusRequester` + `focusTarget()` 收方向键，
 * 已于 2026-08-21 按用户裁决**整段移除**（判定层 `ThumbstickPager` / `axisValueOf` 一并删除）。
 *
 * 移除的理由与"实现质量"无关，是**三个未验证前提叠加一个未验证风险**：
 *
 * 1. PICO 手柄摇杆左右在 Planar `WindowContainer` 里会不会变成 `KEYCODE_DPAD_LEFT/RIGHT`
 *    到达这里 —— Android 的 `InputReader` 对 HAT 轴做这个合成、对左摇杆的 `AXIS_X/Y` **不**做，
 *    PICO 的映射未知。
 * 2. 系统外壳会不会先把摇杆吃掉（面板应用里摇杆常被外壳用来移动/滚动窗口）。
 * 3. `x > 0` 到底是不是"右"（`ThumbstickValue` 的 KDoc：orientation depends on device mapping）。
 *
 * 而为了收键事件必须 `focusTarget()` 抢焦点，那本身又是一个未验证的风险
 * （会不会影响 `BookPickerSheet` 那个 `BasicSheet` 弹层）。**为一个未验证的功能引入一个
 * 未验证的风险，不划算。**
 *
 * ⚠️ 所以**本函数现在完全不持有焦点**，modifier 链上没有 `focusRequester` /
 * `focusTarget` / `focusable` / `onKeyEvent` 任何一个。重新做摇杆时先在头显上确认事件形态，
 * 再决定要不要抢焦点。
 *
 * 顺带记下一条**当时核实出来、重做时能省一轮的结论**：SDK 里那个现成的摇杆 API
 * （`com.pico.spatial.tracking.controller.ControllerTrackingProvider` →
 * `ControllerActionData.left/right.thumbstickValue`）与 `ControllerActionData` 都标了
 * **`@RequiredFullSpace`**，注解 KDoc 明说 "Using it outside the 'FullSpace' state may result
 * in errors or invalid data"。InkSpace 是 `Form.Planar` 的面板应用，**不在 FullSpace**，
 * 所以那条路走不通。SpatialUI 6.0.0 的 `design`/`foundation`/`platform` sources jar 里
 * 也**没有**任何摇杆/轴值封装。
 *
 * ### 纸面配色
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
 * @param hintStore 首次提示那一位的存取。默认从 `LocalContext` 取生产实现，所以
 *   `ReaderScreen` / `AppRoot` **一行都不用改**（`AppRoot.kt` 是 Task 13 的地盘）。
 *   instrumented test 注入假件即可控制遮罩显不显示。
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
    hintStore: ReaderHintStore = rememberReaderHintStore(),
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

    // 遮罩可见性。初值从 hintStore 读一次——"整个安装期一次"由那一位保证，不由这个状态保证。
    // remember(hintStore) 而不是 remember(Unit)：注入了新 store（用例）就该重读那一位。
    var hintVisible by remember(hintStore) { mutableStateOf(shouldShowTapHint(hintStore)) }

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
                    // 判定在 resolveTap 里，这里只分派。★ 遮罩可见时永不翻页，
                    // 理由见 resolveTap 的 KDoc。
                    when (resolveTap(offset.x, size.width, hintVisible)) {
                        TapOutcome.Prev -> prev()
                        TapOutcome.Next -> next()
                        TapOutcome.DismissHint -> {
                            hintVisible = false
                            hintStore.markTapHintShown()
                        }
                        TapOutcome.None -> Unit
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
        if (hintVisible) TapHintOverlay()
    }
}

/**
 * 首次进入阅读页的热区提示：左右两块黑色半透明遮罩，分别标注「上一页」「下一页」。
 *
 * ## 遮罩的价值就是"它盖住的正好是热区"
 *
 * 所以它按 [TAP_ZONE_FRACTION] 分三栏：左 40% 盖住、**中间 20% 露出来**、右 40% 盖住。
 * 中间那条不盖不是省事——**露出来的那条就是死带的可视化**。若整屏一层遮罩再画两个字，
 * 用户看到的是"哪里都能点"，恰好是错的。判定与遮罩读的是**同一个**
 * [TAP_ZONE_FRACTION] 常量，所以边界不可能对不上。
 *
 * ## 参数都是判断值
 *
 * `alpha = 0.45f`（[TapHintScrimAlpha]）：**选低（比如 0.2）的代价**是在米黄/夜间纸主题上
 * 看不出边界，遮罩白出现一次；**选高（比如 0.75）的代价**是把正文遮死，用户第一眼看到的
 * 不是自己的书而是一块黑板。0.45 应当能让文字压住底下的正文而仍看得见正文轮廓。
 * 文字用 `PicoTheme.typography.titleMedium` + 纯白，因为它压在黑遮罩上，不能跟随
 * `LocalInkPaper.ink`（夜间纸的 ink 本身就是浅色，压在黑上会糊）。
 *
 * **以上每一个数都只能人工验。哨兵状态：无**——本仓库没有任何断言能判断"0.45 好不好看"。
 * 人工核对清单见 [PageSurface] 的 KDoc 与本函数下方。
 *
 * ## 它不消费点击
 *
 * 两块遮罩都**不挂** `pointerInput`/`clickable`。点击整个交给父 `Box` 那一个
 * `detectTapGestures` 处理，由 [resolveTap] 判定；于是"点掉遮罩的那一下不翻页"只有
 * **一个**落点，不会出现"遮罩自己消费了一半、父节点又翻了页"这类两处各写一半的裂缝。
 *
 * ## ⚠️ 人工核对清单（本轮一条都没验）
 *
 * 1. 遮罩真的出现在**首次**进入阅读页时，且**点一下就消失、且没有翻页**（底栏百分比不动）。
 * 2. 退出应用再进 ⇒ **不再出现**（`commit()` 落盘生效）。
 * 3. 左右两块的边界看起来是 40%/20%/40%，中间那条确实透出正文。
 * 4. 「上一页」「下一页」四个字在遮罩上读得清（三套纸主题各看一遍）。
 * 5. 射线**能**点到遮罩覆盖的位置（遮罩不消费点击，理论上应当穿透到父节点；
 *    未验证空间容器里的 hit-test 是否如此）。
 */
@Composable
private fun TapHintOverlay() {
    Row(modifier = Modifier.fillMaxSize()) {
        HintZone(label = "上一页", weight = TAP_ZONE_FRACTION)
        // 死带：不盖，露出正文。它就是"这里点了不翻页"的可视化。
        Box(modifier = Modifier.weight(1f - 2f * TAP_ZONE_FRACTION))
        HintZone(label = "下一页", weight = TAP_ZONE_FRACTION)
    }
}

/** 遮罩的一块。[weight] 用 [TAP_ZONE_FRACTION] 表述，与判定共用同一个常量。 */
@Composable
private fun RowScope.HintZone(label: String, weight: Float) {
    Box(
        modifier = Modifier
            .weight(weight)
            .fillMaxHeight()
            .background(Color.Black.copy(alpha = TapHintScrimAlpha)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, color = Color.White, style = PicoTheme.typography.titleMedium)
    }
}

/**
 * 生产用的 [ReaderHintStore]：从 `LocalContext` 建一个 `SharedPreferences` 实现。
 *
 * `remember(context)` 而不是每次重组新建：`getSharedPreferences` 会走一次文件读，
 * 而这一位一辈子只变一次。
 */
@Composable
private fun rememberReaderHintStore(): ReaderHintStore {
    val context = LocalContext.current
    return remember(context) { SharedPreferencesReaderHintStore.of(context) }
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
