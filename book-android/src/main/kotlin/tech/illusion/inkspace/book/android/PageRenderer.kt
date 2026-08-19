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
 * ### 为什么这里不用 `ParagraphStyle`，而用 `\n` 连接块
 *
 * 块之间必须硬断行（块 b+1 的首字不得续在块 b 末行的尾巴上）。两种表达方式：给每个块套一层
 * `withStyle(ParagraphStyle(...))`，或把块文本用 `\n` 连起来。本实现选后者，理由：
 *
 * - `\n` 硬断行的语义是本任务**必须**验证的契约（见 [tech.illusion.inkspace.book.layout.LineBreaker]
 *   的三条 `\n` 口径），androidTest 已逐条实测；而"空 `ParagraphStyle` 区间是否一定产生段落边界、
 *   零长度区间是否会被合并掉"是额外的、未经验证的分叉版行为。少一个未验证假设。
 * - `ParagraphStyle` 需要 sp 单位的 `lineHeight`，而 [Typography] 全是 px；在这里再做一次 px→sp
 *   换算就等于把样式的真相源一分为二（另一半在 [ComposeLineBreaker.textStyle]），两边一旦漂移，
 *   症状就是"分页与渲染的断行不一致"这种最难查的偏差。
 *
 * 代价（已知边界，见报告）：
 * - 渲染文本比"块文本的拼接"每个块间界**多一个 `\n` 字符**。渲染偏移 → [tech.illusion.inkspace.book.Anchor]
 *   的映射因此不是简单相加，M3 做选区/划线时必须按下面「偏移映射」一节算。
 * - 无法表达段落级样式（首行缩进、段前距）。需要它们时得改用每块一个 `ParagraphStyle`，届时必须
 *   补上"空 `ParagraphStyle` 区间也产生一行"的实测。
 * - **[Typography.paragraphSpacingPx] 不被渲染。** `Paginator` 为块间距预留了高度，本函数画不出来
 *   （单个 `AnnotatedString` 无法表达段前距）。方向是安全的——预留 > 实绘，只会在页底多出
 *   `(块数 - 1) × paragraphSpacingPx` 的空白，永不溢出——但视觉上段落之间没有间隙。
 *   M1 的取舍见报告的"交接"一节。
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
 * 这一步与块间的 `\n` 连接符**都是承重的**，各有哨兵：去掉去尾 ⇒
 * `renderedPageHasExactlyThePaginatedLineCount` 在 `rendered="路。\n"` 那一页报"1 行变 2 行"；
 * 去掉连接符 ⇒ 同一条用例在 `rendered="块。单"` 那一页报"2 行变 1 行"（两个块被并进了一行）。
 *
 * ### 偏移映射（给 M3 的选区/划线）
 *
 * 设本页的块片段依次为 `s0, s1, …`（已按上面规则去掉行尾 `\n`），则片段 `si` 的第一个字符在返回值
 * 中的偏移是 `Σ(j<i) (si.length + 1)`。反向映射时注意：被去掉的那个 `\n` 在块里真实存在、占一个
 * 锚点字符位，但在渲染文本里不存在。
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
            if (!firstSegment) append('\n')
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
 * **这层 clamp 没有哨兵**：删掉它 androidTest 11 条全绿，因为真实断行器 + `Paginator` 产出的
 * `LineBox` 从不越界（`lastEndEqualsTextLengthAndAllEndsAreInBounds` 已经证明了这一点）。
 * 它防的是"将来某个 LineBox 来源不再守契约"，不是当前存在的 bug。
 */
private fun segmentText(text: String, first: LineBox, last: LineBox): String {
    val start = first.startChar.coerceIn(0, text.length)
    val end = last.endChar.coerceIn(start, text.length)
    return text.substring(start, end).removeSuffix("\n")
}
