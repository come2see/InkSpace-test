package tech.illusion.inkspace.book.android

import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import tech.illusion.inkspace.book.layout.LineBreaker
import tech.illusion.inkspace.book.layout.Typography
import java.util.concurrent.ConcurrentHashMap

/**
 * 用 Compose 的 [TextMeasurer] 提供真实字宽下的断行位置，即 [LineBreaker] 的生产实现。
 *
 * ### 与渲染层的一致性
 *
 * 断行结果必须与阅读页实际渲染时的断行完全一致，因此二者必须使用**同一份 [TextStyle]**：
 * 本类的 [textStyle] 是那一份的唯一来源，渲染层（`PageSurface` 的 `BasicText`）必须原样使用它，
 * 不得另建一个"看起来一样"的 `TextStyle`。`renderPage` 之所以不接受 [Typography] 之外的样式参数，
 * 原因也在这里——见 [renderPage] 的 KDoc。
 *
 * ### [textStyle] 显式钉住的四个字段，哪些是承重的
 *
 * [Paginator][tech.illusion.inkspace.book.layout.Paginator] 全程只调用 [lineHeightPx] **一次**，
 * 把返回值当作每一行的固定高度。Compose 默认让行框由字体度量推导，于是行高会随字体回退变化，
 * "算的是常量、渲染的是变量"，表现为页底溢出或留白且随内容漂移。
 *
 * 下面的"承重/冗余"判定全部来自 androidTest 上的变异对照（把该字段改坏，看是否恰有用例变红），
 * **不是**从文档推的：
 *
 * 1. `lineHeight` —— **承重**。显式给出常量行高，不让字体度量决定行距。
 * 2. `lineHeightStyle.trim = Trim.None` —— **承重**。删掉它（退回默认的 `Trim.Both`）实测把
 *    **首行**行距变成 69.0px 而其余行仍是 87.0px，`lineHeightIsConstantAcrossFontFallback` 立刻变红。
 * 3. `platformStyle = PlatformTextStyle(includeFontPadding = false)` —— **实测冗余，无哨兵**。
 *    删掉它 16 条用例全绿：`Trim.None` 已经把每一行都撑成设定的行高，字体 padding 不再影响行框。
 *    保留它只为在将来有人改动 `trim` 时不必同时想起这一条，**不要把它当成行高常量性的防线**。
 * 4. `lineBreak = LineBreak.Simple` —— **三种改法结论各不相同，别当成一条**：
 *
 *    - **改成 `LineBreak.Paragraph`（HighQuality/Strict）会唯一打红
 *      `renderedLinesMatchTheLineBoxSlices`。** 该用例的 fixture 含拉丁文与数字，HighQuality 在那里
 *      给出与贪心不同的断点（实测：同一段拉丁文在 460px 宽下 `Simple` 给 `[20, 40, 58, …]`、
 *      `Paragraph` 给 `[16, 31, 50, …]`）。**这一条在前三轮曾被记成"实测冗余"，那是当时的 fixture
 *      全是纯中文、走不到差异；fixture 补上段内 `\n` 与拉丁文之后它才变红。**
 *    - **改成 `LineBreak.Heading`（Balanced/Loose）实测仍然全绿**（复审跑的 `MUT-E3`，我本轮未复跑）。
 *      注意这**不是**"没触发差异"：`Heading` 的断点确实与 `Simple` 不同（复审实测 w=320：
 *      `Simple […, 30, 33, 39, 46, …]` vs `Heading […, 27, 33, 39, 44, …]`），只是那处差异碰巧不被
 *      任何用例抓住。**所以"改成别的策略都会被抓住"是假的**——别据此以为这行有全面的护栏。
 *    - **整条删掉仍然全绿**（16 条）。归因已被复审在源码层面验实，不只是"删掉后全绿"这个结果：
 *      分叉版 `ParagraphStyle.kt:470` 写着
 *      `if (style.lineBreak == LineBreak.Unspecified) LineBreak.Simple else style.lineBreak`，
 *      设备探针也印证（在三种策略断点互不相同的 fixture 上，`Unspecified` 的 ends 与 `Simple` 逐位相同）。
 *      所以"显式写出来"这个动作本身仍无哨兵；写出来是为了把策略钉死，免得分叉版将来改默认值——
 *      那会是一次静默的全书重排。
 *
 *    **`MUT-E1` 变红的真实机制**（早先这里的解释归因偏了，现更正）：不是"块间用 `"\n\n"` 隔开所以
 *    分块测量与整页测量等价"，而是**一页只装某个块的一个片段**——而 HighQuality 是**段落全局**的
 *    优化，把片段单独重排的结果与在整块里排出来的那几行不同，于是逐行文本对不上。
 *    而 `renderedHeightEqualsPaginatorReservedHeight` 这类**按页测量**的用例抓不到它，也**不是**因为
 *    `"\n\n"`，只是因为**行数恰好没变**（复审探针：三种策略在两个 fixture 上 lineCount 分别为
 *    23/23/23 与 27/27/27）。行数一样、字不一样，只有逐行文本对照看得见。
 *
 * ### 行高是常量，但**不等于** `fontSizePx * lineSpacingMultiplier`
 *
 * Task 7 的交接清单建议 `lineHeightPx` 直接返回设定的那个常量，理由是"实测行框会随内容变化"。
 * androidTest（`lineHeightIsConstantAcrossFontFallback`）实测的结论分两半：
 *
 * - **常量性成立。** 中英混排 + 数字 + 半角标点的 33 行文本上，`getLineTop(i+1) - getLineTop(i)`
 *   全部相等。所以"实测值会随内容变化"这一半在钉住上面四个字段之后**不成立**，用实测值是安全的。
 * - **但平台把行高向上量化到整像素。** 设定 48 × 1.8 = 86.4px 时，实测逐行间距恒为 **87.0px**。
 *
 * 于是 `lineHeightPx` 返回**实测的那个常量**（按 [Typography] 缓存），而不是算术值。若返回 86.4，
 * 分页按 86.4 估算容量、渲染按 87.0 实际排版，每行少算 0.6px：一页 12 行就少算 7px，页面稍紧时
 * 末行被裁掉一截。方向是错的那一边（估得比实际小 ⇒ 溢出），所以必须用实测值。
 *
 * 打破循环：[textStyle] 用的是**算术值** [configuredLineHeightPx]（它是"我们要求平台做到的行高"），
 * [lineHeightPx] 才是"平台实际做到的行高"。两者不可互换。
 *
 * ### 病态 [Typography] 的兜底在这里，不在 Paginator
 *
 * `Paginator` 兜了 `lineHeightPx`/宽/高/段间距，但**没有兜 [Typography.fontSizePx]**——按契约那是
 * [LineBreaker] 实现方的责任。这里必须兜，因为 Compose 的 `ParagraphStyle` 会对负数/NaN 行高
 * 抛 `IllegalStateException`（"lineHeight can't be negative"），首帧或设置页给出一个 NaN 就直接
 * 崩在阅读页上。因此 [safeFontSizePx] 与 [configuredLineHeightPx] 把非有限值与负值收敛成 `0f`。
 * 两处兜底**各自都是承重的**（`degenerateTypographyDoesNotCrash` 的不同循环迭代分别打红它们：
 * 单删字号兜底 → `lineHeight can't be negative (-21.599998)`；单删行距倍数兜底 →
 * `lineHeight can't be negative (-24.0)`。注意是同一条用例的两个迭代，不是两条用例）。
 * `safeMaxWidth` 的宽度 clamp 同样承重：删掉它，`width = 0f` / `NaN` 会让 `Constraints` 抛
 * `IllegalArgumentException: maxWidth must be >= than minWidth`。
 *
 * ### ⚠️ 两条调用方契约
 *
 * 1. **[Typography.paragraphSpacingPx] 必须等于 [lineHeightPx]，走 [withBlankLineParagraphSpacing] 取值。**
 *    [renderPage] 把每个块边界画成**恰好一个空行**，而 `Paginator` 按 `paragraphSpacingPx` 预留高度；
 *    只有"段间距 == 一个行高"时两者才逐像素相等（偏小 ⇒ 页底溢出，偏大 ⇒ 白扔空白，**两者本身都不
 *    报错**）。因此 [renderPage] 开头有一道 `require` 硬失败。
 *
 *    ⚠️ **但这道 `require` 的强度是有限的，早先这里写的"违约在开发期就崩"过强、已更正。**
 *    它的容差是 0.5px，拦得住的是**整体性误用**——`paragraphSpacingPx` 停在 `0f`（仓库里所有
 *    现存字面量用的值），差一整个行高（实测 44~87px）。而**亚像素错配约有一半会被放行**：
 *    行高被平台向上取整到整像素，"算术值 vs 实测值"的差在 `[0, 1)` 上大致均匀分布，
 *    `48×1.81 → 差 0.12`、`40×1.52 → 差 0.20` 都过得去（实测，见 [renderPage] 所在文件里
 *    `SPACING_TOLERANCE_PX` 的 KDoc，那里有完整的数据与"放行后果可忽略、因此接受"的论证）。
 *    所以正确说法是"**绕过 helper** 会在开发期崩"，不是"任何违约都会崩"。
 *
 *    段首缩进则**做不到**，理由见 [renderPage] 的 KDoc「为什么不用 textIndent」一节。
 * 2. **传给 [breakLines] 的 `maxWidthPx` 与传给 `BasicText` 的宽度约束必须是同一个整数。**
 *    [safeMaxWidth] 对宽度做的是 `toInt()` **截断**：分页在 `floor(w)` 上断行，而渲染若拿到未截断的
 *    `w`，两边的断点会错位——不溢出，但逐行文本与 `LineBox` 切片对不上，锚点与选区随之错。
 *    生产里 `onSizeChanged` 减掉 dp padding 后几乎必然是非整数，所以调用方应**先取整再分叉**给两边。
 *    当前行为由 `nonIntegerViewportWidthTruncatesConsistently` 钉住。
 */
class ComposeLineBreaker(
    private val measurer: TextMeasurer,
    private val density: Density,
) : LineBreaker {

    /**
     * 分页与渲染共用的那一份样式。渲染层必须原样使用它（`BasicText(style = ...)`）。
     *
     * ### `copy` 什么是安全的
     *
     * **只有不改变字形推进宽度（advance）的字段可以 `copy`**，实际上就是颜色一类：
     * `copy(color = …)`、`background`、`textDecoration`、`shadow`。
     *
     * **以下字段一律不许 `copy`，改了就等于改了断行、当前分页结果立即失效，必须重新分页**：
     * `fontSize`、`lineHeight`、`lineHeightStyle`、`platformStyle`、`lineBreak`，
     * **以及 `fontWeight` 与 `fontFamily`**。后两个特别容易被误认为"只是外观"——它们换的是字形，
     * 每个字的推进宽度随之变化，与改 `fontSize` 同类。
     *
     * **`textIndent` 比上面几个更危险，单独说：** 它不只是"改了要重新分页"，而是
     * **加上它就会让分页与渲染系统性地不一致，重新分页也救不回来**。原因是缩进按"每个硬断行段的
     * 首行"生效，而 [breakLines] 量的是**整块**、[renderPage] 量的是**页内片段**：跨页续排的片段
     * 在分页眼里是"续行、不缩进"，在渲染眼里却是"段首、要缩进"。实测（900px 宽、24px 字、
     * 一段长文）**14 页里 12 页溢出**：分页 13 行、渲染 14 行，渲染高 616px > 视口 600px。
     * 详见报告 R1-3。所以段首缩进**不能**靠这个字段实现。
     *
     * ### 换字体的正确路径**当前不存在**
     *
     * 本方法**从不设置 `fontFamily`**，所以实际字体完全由 [measurer] 的默认
     * `FontFamily.Resolver` 决定（生产环境即 `LocalFontFamilyResolver`）。
     * [Typography.fontFamilyId] **只是分页缓存与行高缓存的 key**，本类不解析它、不会据它去选字体。
     *
     * 因此"换字体"这件事在 M1 里还没有实现路径：调用方**不能**靠 `copy(fontFamily = …)` 来做
     * （那会让渲染与分页分叉）。真要支持，得由本类接收一个 `FontFamily` 并同时写进 [textStyle]
     * 与缓存 key，届时 `fontFamilyId` 才会从"标签"变成"真正的选择器"。
     */
    fun textStyle(typography: Typography): TextStyle = TextStyle(
        fontSize = with(density) { safeFontSizePx(typography).toSp() },
        lineHeight = with(density) { configuredLineHeightPx(typography).toSp() },
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Proportional,
            trim = LineHeightStyle.Trim.None,
        ),
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineBreak = LineBreak.Simple,
    )

    /**
     * 见 [LineBreaker.breakLines] 的契约。三处实现细节值得单独说明：
     *
     * - **`getLineEnd(i)` 用默认重载（`visibleEnd = false`）**，它**包含**行尾换行符，正是本模块
     *   契约要求的口径。误用 `visibleEnd = true` 会把 `\n` 从"上一行的末尾"挪到"下一行的开头"：
     *   不产生缝隙、不报错、铺满不变式照样成立，只表现为持久化锚点整体漂移一个字符。
     * - **不对返回值做 clamp。** 契约第 4 条（元素落在 `0..text.length`）由 androidTest 断言，而不是
     *   在这里静默修正——clamp 会把"平台给了越界值"这种真问题压成"内容被静默丢一段"。
     *
     *   ⚠️ **"越界不会导致崩溃"这半句是外包出去的，依赖方向必须写清**：它成立**只因为**
     *   [segmentText]（[renderPage] 的 helper）对 `substring` 的区间做了两次 `coerceIn`。
     *   `Paginator` 不校验、会把越界 `end` 原样封进 `LineBox`（`PaginatorTest` 的
     *   `a line breaker that returns out of bounds ends produces out of bounds line boxes` 钉住），
     *   所以那层 clamp 是这条论证的**唯一**落点。它早先自称"没有哨兵、删掉 16 条全绿、防的是
     *   将来"——按那句字面提示删掉，本处的论证就静默失效，症状是阅读页
     *   `StringIndexOutOfBoundsException`，而**两种写法测试都全绿**。现在那层 clamp 有了纯 JVM
     *   哨兵（`PageRendererSegmentTest`），改动这里或那里之前请先读对面那段 KDoc。
     * - **末尾补 `text.length` 是实测冗余、无哨兵的保险。** 删掉它 16 条用例全绿：真实 Compose 的
     *   末行 end 恒等于 `text.length`（`lastEndEqualsTextLengthAndAllEndsAreInBounds` 已在 8 个
     *   fixture × 4 个宽度上验证）。留着只为兜住"将来某个 overflow/maxLines 组合导致截断"。
     *
     *   注意这一句与上一句合起来才是 `LineBox` 那条不变式的两端（**不越界** + **铺满
     *   `0..text.length`**），而**两端都由自称冗余的代码维持**：上一句把不越界托给
     *   [segmentText] 的 clamp（那一端本轮已补上哨兵），本句这一端仍然只有"真实平台就是这样"
     *   这一条实测支撑，**保险本身没有哨兵**——`lastEndEqualsTextLengthAndAllEndsAreInBounds`
     *   验的是平台行为，不是这行代码。别把两端的证据强度记成一样。
     */
    override fun breakLines(
        text: String,
        typography: Typography,
        maxWidthPx: Float,
    ): List<Int> {
        if (text.isEmpty()) return listOf(0)
        val result = measurer.measure(
            text = text,
            style = textStyle(typography),
            // 显式给出，避免分叉版的默认值与官方不同：截断会让末行 end < text.length，
            // 于是契约第 1 条的保险把"被截掉的一大段"塞进最后一行，页面静默错乱。
            overflow = TextOverflow.Clip,
            softWrap = true,
            maxLines = Int.MAX_VALUE,
            constraints = Constraints(maxWidth = safeMaxWidth(maxWidthPx)),
            // layoutDirection 刻意不传：用 measurer 自己的默认值，也就是生产环境的
            // LocalLayoutDirection，将来支持 RTL 书时不需要改这里。
            // density 则显式传本类持有的那一份：Typography 全部是 px，px↔sp 的换算必须与
            // 测量时用的 density 完全一致，否则字号会被缩放。
            density = density,
        )
        val ends = ArrayList<Int>(result.lineCount + 1)
        for (i in 0 until result.lineCount) ends += result.getLineEnd(i)
        if (ends.isEmpty() || ends.last() != text.length) ends += text.length
        return ends
    }

    /**
     * 见 [LineBreaker.lineHeightPx]。返回**平台实际排出的**逐行间距，不是算术值——理由与实测数据见
     * 类 KDoc「行高是常量，但不等于 fontSizePx × lineSpacingMultiplier」一节。
     *
     * 按 [Typography] 缓存：[Paginator][tech.illusion.inkspace.book.layout.Paginator] 每次分页只调用
     * 一次，但每章都会分页，没有缓存就是每章一次多余的 `measure`。[Typography] 是 data class，
     * `fontFamilyId` 参与 hash，换字体会自然换 key。
     */
    override fun lineHeightPx(typography: Typography): Float =
        measuredLineHeights.getOrPut(typography) { measureLineHeight(typography) }

    /**
     * 把 [Typography.paragraphSpacingPx] 对齐成**恰好一个空行**，也就是 [lineHeightPx] 的实测值。
     *
     * **这是取得可用 [Typography] 的唯一正确入口**，不是可选的便利方法。[renderPage] 把每个块边界画成
     * 一个真实的空行（块间用 `"\n\n"` 连接），而
     * [Paginator][tech.illusion.inkspace.book.layout.Paginator] 按 `paragraphSpacingPx` 预留高度；
     * 两者只有在"段间距 == 一个行高"时才逐像素相等。差一点就是页底溢出（间距偏小）或白扔空白
     * （间距偏大），而且**分页与渲染都不会报错**。
     *
     * ### 这个 helper **不是**护栏，[renderPage] 里的 `require` 才是
     *
     * 本方法早先的 KDoc 声称"想绕过它就必须自己写 `copy(paragraphSpacingPx = …)`，那是一个能被
     * code review 看见的动作"。**那句是错的**：[Typography] 是 `book-core` 里 4 个参数全公开、
     * 无默认值的普通 data class，绕过本方法最自然的写法根本不是 `copy`，而是**直接调主构造函数**，
     * 比走 helper 还少打字：
     *
     * ```
     * // ⚠️ 反例：不会报错，但每页页底静默溢出（实测 900×600 这一配置：7/7 页各溢出 148px；
     * //    具体像素数随视口/字号/块长而变）
     * val typography = Typography(24f, 1.8f, 0f, "system")
     * ```
     *
     * 而且 `0f` 恰恰是最有吸引力的字面量——它是仓库里现存全部 `Typography(...)` 字面量用的值。
     * 所以真正的护栏是 [renderPage] 开头那道 `require`：段间距与一个行高相差 **>= 0.5px** 时
     * 抛 `IllegalArgumentException`。上面那个 `0f` 差的是一整个行高，被拦得稳稳的；
     * 亚像素错配则约有一半在容差内被放行（那是刻意接受的，见 `SPACING_TOLERANCE_PX` 的 KDoc）。
     * 本方法的作用是提供**正确答案**，不是阻止一切错误答案。
     *
     * ### 正确用法（Task 11 定义 `defaultTypography` 时）
     *
     * ```
     * val base = Typography(
     *     fontSizePx = 24f,
     *     lineSpacingMultiplier = 1.8f,
     *     paragraphSpacingPx = 0f,   // 占位：马上被 helper 覆盖成实测行高，不要直接用 base
     *     fontFamilyId = "system",
     * )
     * val typography = breaker.withBlankLineParagraphSpacing(base)   // ← 交给 Paginator / renderPage 的是这个
     * ```
     *
     * 传进去的 `paragraphSpacingPx` 是多少无关紧要，会被覆盖；**关键是别把 `base` 本身传下去**。
     *
     * 注意返回值**依赖实测行高**，因此换字号/行距/字体后必须**重新调用**——不能缓存一份
     * [Typography] 然后只改字号。由 `blankLineParagraphSpacingEqualsMeasuredLineHeight` 钉住。
     */
    fun withBlankLineParagraphSpacing(typography: Typography): Typography =
        typography.copy(paragraphSpacingPx = lineHeightPx(typography))

    /**
     * 用一个两行探针实测逐行间距。探针用 `\n` 硬断行而不是靠宽度折行——两者给出的间距相同
     * （`lineHeightProbeAgreesWithWrappedText` 用例把这一点钉住了），而硬断行不需要挑一个"一定会
     * 折行"的宽度。
     *
     * 兜底：探针给出非有限或非正值时退回算术值。病态 [Typography]（0 字号等）会走到这里，
     * 而 `Paginator` 自己还有一层 `coerceAtLeast(1f)` 的正下限。
     */
    private fun measureLineHeight(typography: Typography): Float {
        val configured = configuredLineHeightPx(typography)
        val layout = measurer.measure(
            text = LINE_HEIGHT_PROBE,
            style = textStyle(typography),
            constraints = Constraints(maxWidth = MAX_CONSTRAINT_WIDTH_PX),
            density = density,
        )
        if (layout.lineCount < 2) return configured
        val delta = layout.getLineTop(1) - layout.getLineTop(0)
        return if (delta.isFinite() && delta > 0f) delta else configured
    }

    /** "我们要求平台做到的行高"，即 [textStyle] 里写进 `lineHeight` 的那个值。 */
    private fun configuredLineHeightPx(typography: Typography): Float {
        val multiplier = typography.lineSpacingMultiplier
            .let { if (it.isFinite()) it.coerceAtLeast(0f) else 0f }
        return safeFontSizePx(typography) * multiplier
    }

    /** 非有限或负字号收敛为 `0f`：Compose 会对负/NaN 行高抛异常，详见类 KDoc。 */
    private fun safeFontSizePx(typography: Typography): Float =
        typography.fontSizePx.let { if (it.isFinite()) it.coerceAtLeast(0f) else 0f }

    /**
     * 实测行高缓存。用并发 Map 而不是普通 HashMap：分页可能在后台协程里跑（换字号时不该卡主线程），
     * 而同一个 [ComposeLineBreaker] 会被主线程的 `textStyle` 同时访问。
     *
     * **它没有上界，这是明知的选择。** key 是整个 [Typography]，所以 M5 的外观面板里每换一档
     * 字号/行距/字体就多一条，而条目只有一个 `Float`、且本对象随阅读页一起销毁——量级是几十条
     * 浮点数，加淘汰策略的复杂度不值得。**但若将来 key 里进了连续量**（例如用户可拖动的行距滑杆、
     * 或把视口宽度也并进 key），条目数就不再有"档位"这个天然上界，那时必须换成有界缓存
     * （LRU 或"只保留当前 [Typography]"）。
     */
    private val measuredLineHeights = ConcurrentHashMap<Typography, Float>()

    private companion object {
        /** 两行探针。内容无关（行高常量性已实测），只要能断出两行。 */
        const val LINE_HEIGHT_PROBE = "字\n字"

        /**
         * `Constraints` 的宽度是位打包的，过大的值会抛 `IllegalArgumentException`。
         * 正常路径进不来（`Paginator` 已挡掉非有限与 <= 0 的视口宽），这层只防"直接调用
         * [breakLines] 的调用方"把整个阅读页拖崩。65536 px 远超任何真实排版宽度。
         */
        const val MAX_CONSTRAINT_WIDTH_PX = 1 shl 16

        fun safeMaxWidth(maxWidthPx: Float): Int {
            if (!maxWidthPx.isFinite()) return MAX_CONSTRAINT_WIDTH_PX
            return maxWidthPx.toInt().coerceIn(1, MAX_CONSTRAINT_WIDTH_PX)
        }
    }
}
