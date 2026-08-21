package tech.illusion.inkspace.ui.reader

import kotlin.math.roundToInt

/**
 * 阅读页输入的**全部判定**。**不认识 Compose、不认识 Android**，因此可以在纯 JVM 下
 * 确定性地测（`ReaderInputTest`）。
 *
 * ## 为什么一条判定都不许留在 composable 里
 *
 * `docs/engineering/device-pipeline.md` §5：**`pico-cli shell input tap` 对空间容器一个事件
 * 都送不到**（点击前后两张截图 ImageChops 逐位相同）。也就是说"射线真的点到了左热区"这件事
 * **只能人工验收**。留在 composable 里的判定只能靠戴头显发现它写错了——发现成本极高。
 *
 * 所以本文件承担三件事，`PageSurface` 只做**渲染与分派**：
 *
 * 1. [TapZone] / [tapZoneOf]：落点属于左区 / 右区 / 死带。
 * 2. [TapOutcome] / [resolveTap]：这一下点击是**消费首次提示遮罩**还是翻页。
 * 3. [formatBookPercent]：底栏那个全书百分比的字面。
 *
 * ## 摇杆左右翻页（spec §7.3）**不在这里，也不在任何地方**
 *
 * 曾经有过一层 `ThumbstickPager`（施密特双阈值去抖）+ `axisValueOf`（方向键 → 轴值），
 * 已于 2026-08-21 按用户裁决**整段移除**，连带 `PageSurface` 那边的 `onKeyEvent` /
 * `focusRequester` / `focusTarget()` 事件源。
 *
 * 裁决的理由不是"实现得不好"，而是**它有三个未验证前提**（PICO 摇杆在 Planar
 * `WindowContainer` 里会不会变成 DPAD 键事件、系统外壳会不会先吃掉它、`x > 0` 是不是"右"），
 * 而为了收键事件它必须 `focusTarget()` 抢焦点 —— 那又是一个未验证的风险
 * （会不会影响 `BookPickerSheet` 那个 `BasicSheet` 弹层）。
 * **为一个未验证的功能引入一个未验证的风险，不划算。**
 *
 * 重做时的起点：先在头显上确认摇杆事件到底以什么形态到达面板应用（键事件？
 * `onGenericMotionEvent` 的 `AXIS_X`？还是根本到不了），**再**决定去抖层长什么样。
 * 当时那套阈值的取舍理由记在移除它的那次提交信息里。
 *
 * 与 `PickerState` / `PermissionGate` 同一形态：判定是纯值/纯函数，UI 侧只 `remember` 它。
 */

/** 左右各占这么宽的一条竖带作为翻页热区。取值理由见 [tapZoneOf]。 */
internal const val TAP_ZONE_FRACTION = 0.40f

/**
 * 一次点击落在哪一条竖带上。
 *
 * [Dead] 是**刻意保留**的中间死带，不是"还没实现的区域"——见 [tapZoneOf]。
 */
enum class TapZone { Prev, Next, Dead }

/**
 * 落点 [xPx] 在宽 [widthPx] 的正文区里属于哪一条竖带。
 *
 * ## 左右各 40%，中间留 20% 死带
 *
 * 原值是各 25%（死带 50%）。用户在真机上的实际抱怨是"点不到、以为要滑动"——50% 的死带
 * 意味着一半的面板面积按下去毫无反应，而"哪半"是看不见的。改成各 40% 之后死带收到 20%。
 *
 * **死带没有被取消，这是刻意的**：正中央是长文阅读时视线最常落的位置，也是将来划线/选区
 * （spec §7.3 的「长按 300ms 进入选区模式」）要用的地方。把热区做成左右各 50%、完全消掉
 * 死带，会让"想点正文里的一个词"变成"必然翻页"。
 *
 * 40% 与 `1f - 0.40f = 0.60f` 之间那 20% 就是死带，[TapZone.Dead]。
 *
 * ⚠️ 边界是**严格**不等号（`< 0.40f` / `> 0.60f`），所以 `x == 0.4f * w` 与
 * `x == 0.6f * w` 两个点本身落在死带里。这不是遗漏——闭区间会让两边各多一个像素、
 * 却让"死带宽度恰好是 20%"这句话变成假的，而遮罩正是按 40%/20%/40% 画的
 * （见 `PageSurface` 的 `TapHintOverlay`）：判定与遮罩必须描述**同一条**边界，
 * 否则遮罩边缘那一列像素会"看着盖住了却不翻页"。
 *
 * @param widthPx 正文区宽度。`<= 0`（尚未测量）时一律返回 [TapZone.Dead]——
 *   宁可不翻页，也不要在 `0` 宽上把任何落点都判成 `Next`（`x > 0 * 0.6` 对任何正 x 成立）。
 */
fun tapZoneOf(xPx: Float, widthPx: Int): TapZone {
    if (widthPx <= 0) return TapZone.Dead
    val w = widthPx.toFloat()
    return when {
        xPx < w * TAP_ZONE_FRACTION -> TapZone.Prev
        xPx > w * (1f - TAP_ZONE_FRACTION) -> TapZone.Next
        else -> TapZone.Dead
    }
}

/** 一次点击的最终动作。 */
enum class TapOutcome {
    /** 上一页。 */
    Prev,

    /** 下一页。 */
    Next,

    /** 只关掉首次提示遮罩，**不翻页**。理由见 [resolveTap]。 */
    DismissHint,

    /** 什么都不做（死带）。 */
    None,
}

/**
 * 一次点击该做什么。**遮罩可见时永不翻页**，这一条是承重的。
 *
 * ## ★ 点掉遮罩的那一下不翻页
 *
 * 遮罩的全部价值是"让用户看清热区在哪"。若点掉它的同一下就翻了页，用户刚看清边界就已经
 * 莫名换了一页内容，于是他学到的是"这里一点就跳"，而不是"这里是上一页"——提示反而制造了
 * 它本来要消除的那个困惑。所以遮罩可见时任何落点都只返回 [TapOutcome.DismissHint]。
 *
 * **包括死带**：遮罩只盖左右两块，中间那 20% 是露出来的。但"点中间"这一下同样只关遮罩、
 * 不做别的——否则用户会需要点两次（一次穿过露出的中间、一次关遮罩）才能开始读。
 *
 * 哨兵：`aTapThatDismissesTheHintNeverTurnsAPage`（左/右/中三个落点各一遍）。
 *
 * @param hintVisible 首次提示遮罩此刻是否可见。
 */
fun resolveTap(xPx: Float, widthPx: Int, hintVisible: Boolean): TapOutcome {
    if (hintVisible) return TapOutcome.DismissHint
    return when (tapZoneOf(xPx, widthPx)) {
        TapZone.Prev -> TapOutcome.Prev
        TapZone.Next -> TapOutcome.Next
        TapZone.Dead -> TapOutcome.None
    }
}

/**
 * 底栏那个全书百分比的字面，**保留一位小数**，例如 `"0.3%"` / `"12.8%"` / `"100.0%"`。
 *
 * ## 为什么给小数位（这是本次改动里唯一一个我自己的判断）
 *
 * 底栏原本是 `第 1 节 · 1/3 · 0%`。用户去掉了页码，于是**这个百分比成了全书唯一的位置信号**。
 * 原实现 `(percent * 100).toInt()` 是截断：34.7 万字的书里 1% ≈ 3470 字 ≈ 8 页，
 * 所以整数版会让**前 8 页全都显示 `0%`**——恰好复现了"一本书为什么只有三页"那次困惑的
 * 内核（唯一的全书信号一动不动）。去掉页码之后再保留截断，等于把位置感彻底删掉。
 *
 * 一位小数把分辨率提到 0.1% ≈ 347 字 ≈ 0.8 页，于是**几乎每翻一页数字都会动**。
 * "它在动"是这一栏要提供的全部信息。
 *
 * 代价（记下来，不是没有）：小数位让这一栏更像仪表而不是书页，而且短篇里它会一次跳好几个
 * 0.1。两害相权，"读者看不出自己在动"比"数字跳得快"严重得多。
 *
 * ## 取最近 + `100.0%` 单独把关，而不是一律向下取整
 *
 * 两种取整各有一个坏处，所以两条都要处理：
 *
 * - 一律**四舍五入**：读到 99.99% 时显示 `100.0%`——书还没读完却写着读完了。
 * - 一律**向下取整**：`Float` 是二进制的，`0.5f` 之外的十进制值几乎都略小于字面值，
 *   于是读到正正好一半会显示 `49.9%`，而 `0.29f` 会显示 `28.9%`。系统性少报一档、
 *   而且看起来像算错了。
 *
 * 所以：**取最近**（消掉少报一档），再单独规定"只有 `percent >= 1f` 才允许出现 `100.0%`"
 * （消掉提前报完）。夹在中间的值一律封顶在 `99.9%`。
 *
 * 哨兵：`almostFinishedIsNeverRenderedAsOneHundredPercent`（去掉那道封顶即变红）。
 *
 * ## 不走 `String.format`
 *
 * `"%.1f"` 会跟随 `Locale`：`Locale.GERMANY` 下小数点是逗号（`0,3%`），`Locale.ROOT` 下才
 * 是点。底栏不该因为设备语言换掉小数点。手工拼两段整数彻底绕开这件事。
 *
 * 乘法放在 `Double` 上做只是为了少一次中间舍入，**哨兵状态：无**——`Float` 上算同样会得到
 * 现有夹具的每一个答案，本仓库没有任何用例能区分这两种写法。
 *
 * @param percent `[0, 1]` 的全书进度（`ReaderState.percent`，由 `BookIndex.percent` 给出）。
 *   越界值先 clamp——负数或 >1 只可能是上游算错，底栏不该因此显示 `-0.1%`。
 */
fun formatBookPercent(percent: Float): String {
    val clamped = percent.coerceIn(0f, 1f)
    if (clamped >= 1f) return "100.0%"
    val tenths = (clamped.toDouble() * 1000.0).roundToInt().coerceIn(0, 999)
    return "${tenths / 10}.${tenths % 10}%"
}
