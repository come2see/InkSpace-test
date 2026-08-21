package tech.illusion.inkspace.ui.reader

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import tech.illusion.inkspace.book.android.ComposeLineBreaker
import tech.illusion.inkspace.book.layout.Paginator
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.book.layout.Viewport
import tech.illusion.inkspace.ui.theme.LocalInkPaper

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
 * `renderPage` 要求 `paragraphSpacingPx == lineHeightPx(typography)`，差一整个行高（没走 helper 的
 * 典型形态）直接抛；容差是 0.5px，所以它拦的是"整体没对齐"，不是亚像素漂移
 * （见 `SPACING_TOLERANCE_PX` 的 KDoc）。取值的唯一
 * 正确入口是 `withBlankLineParagraphSpacing`，而它**依赖实测行高**，所以必须在拿到 `breaker`
 * 之后算、并随 `typography` 变化重算。放在这里而不是要求调用方先对齐，是因为"忘了对齐"的后果
 * 是阅读页第一次渲染就崩；而这个 helper 是幂等的（对已对齐的输入原样返回同一个值），
 * 调用方多做一次也无害。
 *
 * ### ⚠️ 重排的触发路径：视口**与**排版都要能触发
 *
 * `vm.onLayoutChanged` **不能**只挂在 `PageSurface` 的 `onTextAreaChanged` 上。那样接线时
 * `typography` 变化只会让 [aligned] 与 `BasicText` 的样式立刻更新，而 `vm` 手里还是**旧分页**——
 * 而且 `renderPage` 的 `require` 仍然通过（[aligned] 自身是自洽的），于是**静默分叉**：
 * 按旧字号切出来的 `LineBox` 用新字号去渲染，页底溢出且逐行文本与切片错位。
 * `ReaderViewModel.onLayoutChanged` 的 KDoc 把"改字号"列为触发条件，那条路径必须真的存在。
 *
 * 因此把最近一次视口存进 [textArea]，由 `LaunchedEffect(vm, paginator, aligned, area)` 统一
 * 驱动重排——**视口变、排版变、断行器实例变**都会重新走一遍分页，位置由锚点保住。
 * 由 instrumented 用例 `changingTypographyRepaginatesThroughTheScreen` 钉住
 * （把这一路改回"只挂在 onTextAreaChanged 上"即变红）。
 *
 * ### ⚠️ 但仍有**一帧**分叉，这是设计使然，不是"没有分叉"
 *
 * 上一段说的"静默分叉"指的是**永久**分叉（改字号后一直用旧分页）。修好之后仍剩**一帧**：
 * `LaunchedEffect` 跑在**组合之后**，所以改字号的那一帧里 `BasicText` 已经用新的 [aligned]
 * 样式渲染，而 `state.page` 还是按**旧** typography 分出来的页。
 *
 * 后果与自愈：不崩（`renderPage` 的 `substring` 做了 clamp，见它的 KDoc），下一帧
 * `onLayoutChanged` 完成重排后自我纠正。视觉上是一帧的行数偏差。
 *
 * 要彻底消除它，得把分页搬到**组合阶段**（在组合里同步算出当前 typography 对应的页面，
 * 而不是经由效应回写 ViewModel）——那会把分页的耗时挪进组合、并且要求 `ReaderViewModel`
 * 交出"当前页由谁计算"的所有权。**本轮不做**，先记下这一帧的存在。
 *
 * ### 离开阅读器时的 flush
 *
 * 阅读器与书架是同一个 Activity 里的分支切换，返回书架**不触发** `ON_PAUSE`。于是"离开
 * 阅读器"这个动作若不显式 flush，随后打开另一本书的 record 会把上一本的待写值冲掉
 * （`ProgressRepository` 契约第 3 条：待写值只有一格、不按 bookId 分桶）。
 *
 * **主次要分清**（这是两重机制，不是一重）：
 *
 * - **主机制在 Task 11**：换书前 `await` 一次 `vm.flush()`，然后才构造下一本书的 ViewModel。
 *   这条是**确定性**的，能彻底关掉下面那个残余窗口。
 * - **本函数这一路是尽力而为的第二道**：`DisposableEffect` 的 `onDispose` 里用 [flushScope]
 *   flush 一次。`CoroutineStart.UNDISPATCHED` 让协程体在 `onDispose` 内**同步**执行到第一个
 *   真正的挂起点，于是 `ProgressRepository.flush` 在锁内取待写值快照这一步发生在 `onDispose`
 *   返回之前（复审已核对 kotlinx 1.9.0 源码：`withLock` 是 `suspend inline`，`lock` 在未占用时
 *   走 `tryLock` 快路径、不挂起）。**残余窗口**：若此刻恰有另一次 flush 持着那把锁，
 *   `withLock` 会真的挂起，快照就晚于 `onDispose` 返回；新书的 record 若抢在快照之前，
 *   上一本的位置仍会丢。
 *
 * ### ⚠️ [flushScope] 填错是**静默**失败
 *
 * 判据是**在哪一层 `remember`**，不是"是不是 `rememberCoroutineScope()`"——
 * 在 `AppRoot`（阅读器分支之外、始终留在组合中）取的 `rememberCoroutineScope()`
 * 生命周期是够的；在阅读器分支内部取的就不够。
 *
 * 填错的后果没有任何信号：`launch(start = UNDISPATCHED)` 在**已取消**的作用域上
 * **一行都不执行**（不是"延迟执行"、不是抛异常），连日志都没有。
 * **这条护栏是散文，不是可执行断言**，本仓库已两次判定"仅靠注释的护栏不算护栏"——
 * 这里接受这个弱点：作用域的生命周期在这个边界上无法用可执行断言表达
 * （`onDispose` 运行时作用域可能刚好还没被取消，检查会漏；已取消时检查本身也在一个
 * 不执行的协程体内）。真正的保障是上面那条"主机制在 Task 11"。
 *
 * ### 定时 flush **不在这里**
 *
 * 定时落盘归 Task 11（它的计划里已有 10s 定时器 + `ON_PAUSE`，而且它才拿得到
 * `LifecycleOwner`）。本函数早先自带一个 15s 定时器，那是越界且会与 Task 11 的那个**同时跑
 * 两份**，已删除。Task 11 写那个循环时**必须**把 `vm.flush()` 包在 `runCatching` 里：
 * `flush` 按契约第 4 条故意不吞异常，裸写 `while(true){ delay(); flush() }` 会因一次瞬时
 * 数据库故障**永久终止**循环（并向上传播），此后"待写值保留、下一次 flush 仍能落盘"这条
 * 性质就没有"下一次"可依。
 *
 * ### ⚠️ 块流从 [vm] 取，**不接受**调用方传入
 *
 * 早先本函数有一个 `blocks: List<Block>` 参数（`AppRoot` 从 `OpenBook.book.blocks` 传进来），
 * 而页面来自 `vm` 私有的 `parsed.blocks`。`LineBox.blockIndex` 只在产出它的那份列表里有意义，
 * 所以两份不一致时 `renderPage` 会**静默取到别的块的文本**或整段不画——不抛、不报错，
 * 它那道 `require` 只管段间距。两份列表之间没有任何类型层面的绑定，"传错一份"只能靠文档拦，
 * 而本仓库已两次判定"仅靠散文的护栏不算护栏"。
 *
 * 现在两者都从同一个 `vm` 取（`state.page` 与 `vm.blocks` 必然出自同一个 `parsed`），
 * 于是这个错误在构造上不可能发生。见 `ReaderViewModel.blocks` 的 KDoc。
 *
 * @param typography 基础排版参数。**不需要**调用方先对齐段间距，本函数会做。
 * @param flushScope 生命周期长于阅读器分支的作用域，用于离开阅读器时落盘。
 */
@Composable
fun ReaderScreen(
    vm: ReaderViewModel,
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

    // 最近一次正文可用区（整数 px）。null 表示还没被测量过。
    var textArea by remember { mutableStateOf<IntSize?>(null) }

    Column(modifier = modifier.fillMaxSize()) {
        PageSurface(
            page = state.page,
            // 与 state.page 同源：两者都出自 vm 手里那一个 parsed，见本函数 KDoc。
            blocks = vm.blocks,
            breaker = breaker,
            typography = aligned,
            onTextAreaChanged = { widthPx, heightPx -> textArea = IntSize(widthPx, heightPx) },
            onPrev = vm::prevPage,
            onNext = vm::nextPage,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        )
        ReaderChrome(state = state, modifier = Modifier.fillMaxWidth())
    }

    val area = textArea
    // 视口、排版、断行器实例任一变化都要重排。见本函数 KDoc「重排的触发路径」。
    LaunchedEffect(vm, paginator, aligned, area) {
        if (area != null) {
            vm.onLayoutChanged(
                paginator,
                Viewport(area.width.toFloat(), area.height.toFloat()),
                aligned,
            )
        }
    }

    LaunchedEffect(vm) { vm.restore() }

    DisposableEffect(vm) {
        onDispose {
            // UNDISPATCHED：让待写值的快照在 onDispose 内同步取到，见本函数 KDoc。
            // runCatching：flush 按契约第 4 条不吞异常，而这里是 fire-and-forget——
            // 抛出去只会走到 flushScope 的未捕获异常处理（很可能崩掉整个 App），
            // 而"离开阅读器时落盘失败"不该有这个后果。待写值仍保留，Task 11 的定时器或
            // 下一次显式 flush 还能把同一个位置写下去。
            flushScope.launch(start = CoroutineStart.UNDISPATCHED) { runCatching { vm.flush() } }
        }
    }
}

/**
 * 底部 chrome：章节名 + 全书百分比。底色与正文区**同一个** `LocalInkPaper.background`。
 *
 * ### ⚠️ 页码已删除，这是用户的明确裁决
 *
 * 原本是 `第 1 节 · 1/3 · 0%`。用户在真机上打开一本 34.7 万字、14 章的小说，底栏就是这一行，
 * 他的结论是**"一本书为什么只有三页"**。
 *
 * 因为页码是**按章**计的（`pageInChapter/pagesInChapter`），而"第 1 节"是前言哨兵章、
 * 只有 10 块 637 字 —— 真的就 3 页。全书信息只有那个 `0%`，没人会从"0%"推断出后面还有 13 章。
 * 用户的裁决是"下面的数字改成全书的百分比，不需要具体页数了"。
 *
 * **`ReaderState.pageInChapter` / `pagesInChapter` 两个字段保留**：它们是模型状态、有既有
 * `ReaderViewModelTest` 用例在用，只是 chrome 不再显示。删字段会连带打红一批与本次改动
 * 无关的用例。
 *
 * 百分比的字面（**一位小数**，以及为什么必须有小数位）见 [formatBookPercent] 的 KDoc。
 *
 * ### ⚠️ 这里早先写着"chrome **用**磨砂材质"，那条设计决定已被真机反馈推翻
 *
 * 原文：「chrome 是浮在纸上的一层原生控件，透出环境纹理是想要的效果；正文区则相反」。
 * 用户在真机截图上给出的判决是**整块面板必须同一个颜色**——三段配色（顶栏磨砂灰 /
 * 正文米色 / 底栏磨砂灰）在长文阅读里读作"面板被切成三块"，而不是"chrome 浮起"。
 *
 * ### 而且 `backgroundMaterial()` 同时是**底部直角**那个缺陷的唯一成因
 *
 * 这不是推测，是实测：`Modifier.backgroundMaterial()` 不走 Compose 的绘制，它在
 * `placeWithLayer` 里设 `SpatialGraphicsLayerScope.backgroundMaterial`
 * （见 SDK 的 `BackgroundMaterial.kt`），由合成器按该节点的**矩形边界**渲染一层材质。
 * 那一层**逃出**了窗口容器的圆角裁剪，于是把容器本该圆的两个下角**盖成直角**。
 *
 * 反过来，`Modifier.background(...)` 是普通的 Compose 绘制，**会**被容器的圆角裁掉。
 * 所以本函数改用 `background(paper.background)` 之后，四角圆角由容器统一给出，
 * 我们**不需要**自己 `clip(RoundedCornerShape(r))`，也就不必去猜系统的圆角半径
 * （`dumpsys window` 里那个 `SpaceWindowAttributes.cornerRadius` 是 `-1.0`，即"系统默认"，
 * SDK 没有把它作为公开 token 暴露出来——硬编码一个 r 只会在系统改半径时留下一圈灰边）。
 *
 * 判别实验（模拟器 emulator-5554，2160x1280 窗口）：把三段配色换成整块同色、**不加任何
 * clip**，四角即全部变圆；下角轮廓（y=1506→1538 时左边界 357→393）与上角
 * （y=712→740 时 387→357）**逐点镜像**。
 */
@Composable
private fun ReaderChrome(state: ReaderState, modifier: Modifier = Modifier) {
    val paper = LocalInkPaper.current
    Row(
        modifier = modifier
            .background(paper.background)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = state.chapterTitle,
            color = paper.ink,
            style = PicoTheme.typography.bodyMedium,
        )
        Text(
            text = formatBookPercent(state.percent),
            color = paper.ink.copy(alpha = 0.62f),
            style = PicoTheme.typography.bodyMedium,
        )
    }
}
