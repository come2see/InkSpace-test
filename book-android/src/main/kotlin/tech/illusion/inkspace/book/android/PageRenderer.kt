package tech.illusion.inkspace.book.android

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.layout.LineBox
import tech.illusion.inkspace.book.layout.Page
import tech.illusion.inkspace.book.layout.Typography

/**
 * 把一页的行框还原成可渲染的 [AnnotatedString]。
 *
 * 整页合成**单个** [AnnotatedString] 是刻意的：整页共享一个 `TextLayoutResult`，使 M3 的选区计算
 * 全部落在同一个坐标系里，无需跨 composable 拼接。
 *
 * 调用方必须把 [ComposeLineBreaker.textStyle] 的返回值原样用作 `BasicText(style = ...)`，
 * 否则断行与分页立刻分叉。
 *
 * ### 为什么这里不用 `ParagraphStyle`，而用 `"\n\n"` 连接块
 *
 * 块之间必须硬断行（块 b+1 的首字不得续在块 b 末行的尾巴上）。两种表达方式：给每个块套一层
 * `withStyle(ParagraphStyle(...))`，或把块文本用换行连起来。本实现选后者，理由：
 *
 * - `\n` 硬断行的语义是本任务**必须**验证的契约（见 [tech.illusion.inkspace.book.layout.LineBreaker]
 *   的三条 `\n` 口径），androidTest 已逐条实测；而"空 `ParagraphStyle` 区间是否一定产生段落边界、
 *   零长度区间是否会被合并掉"是额外的、未经验证的分叉版行为。少一个未验证假设。
 * - `ParagraphStyle` 需要 sp 单位的 `lineHeight`，而 [Typography] 全是 px；在这里再做一次 px→sp
 *   换算就等于把样式的真相源一分为二（另一半在 [ComposeLineBreaker.textStyle]），两边一旦漂移，
 *   症状就是"分页与渲染的断行不一致"这种最难查的偏差。
 *
 * 而且它还多解决一件事：`ParagraphStyle` **根本没有段间距字段**（实测解包 `ui-text-android:1.0.5`
 * 逐个 `javap`，只有 `textAlign` / `textDirection` / `lineHeight` / `textIndent` / `platformStyle` /
 * `lineHeightStyle` / `lineBreak` / `hyphens` / `textMotion`），而用换行可以把段间距画成一个真实的行。
 *
 * 代价（已知边界，见报告）：
 * - 渲染文本比"块文本的拼接"每个块间界**多两个 `\n` 字符**。渲染偏移 →
 *   [tech.illusion.inkspace.book.Anchor] 的映射因此不是简单相加，M3 做选区/划线时必须按下面
 *   「偏移映射」一节算。
 * - **段首缩进**表达不出来（理由见下面专门一节），段间距则只能表达"整整一个行高"这一档。
 *
 * ### ⚠️ 调用方契约：[Typography.paragraphSpacingPx] 必须等于 `lineHeightPx(typography)`
 *
 * 本实现把每个块边界画成**恰好一个空行**（块间用 `"\n\n"` 连接），而
 * [tech.illusion.inkspace.book.layout.Paginator] 按 [Typography.paragraphSpacingPx] 预留高度。
 * 两者只有在"段间距 == 一个行高"时才逐像素相等：
 *
 * - `spacing == lineHeightPx` ⇒ 预留 == 实绘（实测：900px 宽 / 24px 字 / 视口 600px、30 段落，
 *   9/9 页 `预留 == 实绘 == 572px`，含每页 4 段的多块页面）；
 * - `spacing < lineHeightPx`（含 `0f`）⇒ 实绘 **>** 预留 ⇒ **页底溢出**；
 * - `spacing > lineHeightPx` ⇒ 实绘 < 预留 ⇒ 白扔空白。
 *
 * **分页与渲染都不会因此报错**，所以这条约束不能靠注释维持。取得自洽 [Typography] 的唯一正确入口是
 * [ComposeLineBreaker.withBlankLineParagraphSpacing]——它把这条耦合变成一次显式调用，绕过它就必须
 * 自己写 `copy(paragraphSpacingPx = …)`，那是一个 code review 能看见的动作。
 *
 * 两条哨兵：`renderedHeightEqualsPaginatorReservedHeight`（经 helper 对齐时逐像素相等，覆盖多块多页）
 * 与 `paragraphSpacingMustEqualLineHeightKnownLimitation`（偏离时预留 != 实绘，两个方向都测）。
 *
 * ### ⚠️ 为什么**不用** `TextStyle.textIndent` 做段首缩进（两条独立理由，都已实测）
 *
 * 首行缩进看起来是更地道的中文排版做法，`TextStyle` 也确实有 `textIndent`，而且它在 `\n` 连接的整页上
 * 逐段生效。**但它不能用**，两条理由各自独立成立：
 *
 * 1. **粒度不匹配 ⇒ 分页与渲染系统性不一致。** 缩进的语义锚定在"每个硬断行段的首行"，而
 *    [ComposeLineBreaker.breakLines] 量的是**整块**、本函数量的是**页内片段**：跨页续排的片段在分页
 *    眼里是"续行、不缩进"，在渲染眼里却是"段首、要缩进"，断点整体前移、多挤出一行。
 *    实测 900px 宽 / 24px 字 / 视口 600px 的一段长文：**14 页里 12 页页底溢出**
 *    （分页 13 行 vs 渲染 14 行，渲染高 616px > 视口 600px）。只有块首那一页和有余量的末页是对的，
 *    而长章节里绝大多数页都是跨页续排。**参数写在共享 `textStyle` 上救不了这个问题**——
 *    共享的是参数，不一致的是测量对象。
 * 2. **它分不清"块边界的 `\n`"和"段内的 `\n`"。** 缩进按硬断行段生效，所以块内换行之后那一行**也会
 *    被缩进**（实测 480px 宽 / 48px 字：无缩进每行 10 字，加 2 字缩进后 `\n` 之后那一行同样只剩 8 字）。
 *    而 `Block.text` 的段内 `\n` 来自"用空行分段、但段落内部硬换行"的 TXT（见
 *    `TxtParser.splitParagraphs`），那是**软换行、不是新段落**，缩进它在视觉上就是错的。
 *    这条比第 1 条更根本：即使有人把粒度问题修好了，这条仍然成立。
 *
 * 要做首行缩进，得把片段再按硬断行切块、逐块套 `ParagraphStyle` 并按"是否紧跟 `\n`"决定缩进，
 * 同时先验证"空 `ParagraphStyle` 区间也产出一行"（孤立空行片段会退化成空区间）。那是一次真正的重构。
 *
 * ### 行尾 `\n` 会被去掉一个
 *
 * 每个块片段（segment）末尾若有一个 `\n`，这里会去掉它。这不是美化，是**保持行数一致**：
 * Android 的 `StaticLayout` 对以 `\n` 结尾的文本会多产出一个零长度末行，而 `Paginator` 明确跳过
 * 零长度行（见 `Paginator.paginate` 里 `if (end <= lineStart) continue`）。不去掉的话，
 * 每个"页面在块内换行处断开"的页面都会比分页时算的多绘一行，直接溢出页底。
 *
 * 去掉一个而不是全部：片段 `"甲\n\n"` 分页时是 2 行（`"甲\n"` 与 `"\n"`），去掉末尾一个得
 * `"甲\n"`，渲染仍是 2 行（"甲" + 一个空行），与分页一致；全部去掉就只剩 1 行，空行没了。
 *
 * 这一步与块间的 `"\n\n"` 连接符**都是承重的**，各有哨兵（实测红集合见报告 R2-4 的变异矩阵）：
 * 去掉去尾、或把连接符改回单个 `\n`、或整条删掉，都会打红
 * `renderedHeightEqualsPaginatorReservedHeight` 与 `renderedPageHasExactlyThePaginatedLineCount`。
 *
 * ### 偏移映射（给 M3 的选区/划线）
 *
 * 设本页的块片段依次为 `s0, s1, …`（已按上面规则去掉行尾 `\n`），则片段 `si` 的第一个字符在返回值
 * 中的偏移是 `Σ(j<i) (sj.length + 2)`——`+2` 是那个 `"\n\n"` 连接符。反向映射时注意两件事：
 * 连接符的两个字符在块里**都不存在**（它们是渲染层加的），而被去掉的那个行尾 `\n` 在块里**真实存在**、
 * 占一个锚点字符位却不在渲染文本里。
 *
 * ### [typography] 目前未被使用
 *
 * 保留在签名里是有意的，不是遗漏：所有与"行的几何"有关的样式都必须来自
 * [ComposeLineBreaker.textStyle]（调用方已经把它交给了 `BasicText`），本函数无法在没有 `Density`
 * 的前提下从 px 的 [Typography] 再算一份等价样式。将来加首行缩进/段前距时它就会被用上，届时改动
 * 不影响调用点。
 */
@Suppress("UNUSED_PARAMETER")
fun renderPage(
    page: Page,
    blocks: List<Block>,
    typography: Typography,
): AnnotatedString = buildAnnotatedString {
    val lines = page.lines
    var i = 0
    var firstSegment = true
    while (i < lines.size) {
        // 同一个块的**连续**行合并成一个片段。刻意不用 groupBy：groupBy 会把同一 blockIndex 的
        // 非连续行也并成一段，一旦出现（不该出现，但 LineBox 列表是外部数据）就会把中间那个块的
        // 文本整段吞掉，而不是暴露出来。
        val blockIndex = lines[i].blockIndex
        var j = i
        while (j + 1 < lines.size && lines[j + 1].blockIndex == blockIndex) j++

        val text = blocks.getOrNull(blockIndex)?.text
        if (text != null) {
            // 块边界画成**恰好一个空行**：`"\n\n"` 里第一个 `\n` 结束上一段的末行、第二个 `\n` 自成
            // 一个空行。这个空行就是段间距的实体，所以它要求
            // `paragraphSpacingPx == lineHeightPx`（见 KDoc「调用方契约」）。
            //
            // **页首不加**，与 `Paginator` 里 `if (current.isNotEmpty())` 才累加段间距一一对应：
            // 页首那一块在分页时没有被预留段间距，这里也就不能画。两边都是"块段数 - 1"份。
            if (!firstSegment) append("\n\n")
            firstSegment = false
            append(segmentText(text, lines[i], lines[j]))
        }
        i = j + 1
    }
}

/**
 * 取块文本上 `[first.startChar, last.endChar)` 的片段，并去掉末尾的一个 `\n`（理由见 [renderPage]）。
 *
 * 区间做了防御性 clamp：契约要求 `LineBox` 落在 `0..text.length` 内，但
 * [tech.illusion.inkspace.book.layout.Paginator] 不校验，[ComposeLineBreaker] 也刻意不 clamp
 * 断行器的返回值。越界只会在这里 `substring` 时才崩，所以兜在这里——渲染宁可少画几个字，
 * 也不该让阅读页闪退。
 *
 * **这层 clamp 没有哨兵**：删掉它 androidTest 15 条全绿，因为真实断行器 + `Paginator` 产出的
 * `LineBox` 从不越界（`lastEndEqualsTextLengthAndAllEndsAreInBounds` 已经证明了这一点）。
 * 它防的是"将来某个 LineBox 来源不再守契约"，不是当前存在的 bug。
 */
private fun segmentText(text: String, first: LineBox, last: LineBox): String {
    val start = first.startChar.coerceIn(0, text.length)
    val end = last.endChar.coerceIn(start, text.length)
    return text.substring(start, end).removeSuffix("\n")
}
