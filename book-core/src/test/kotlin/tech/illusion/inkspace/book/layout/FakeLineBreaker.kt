package tech.illusion.inkspace.book.layout

/**
 * 测试用断行器：每个字符宽度恒等于 `fontSizePx`，行高恒等于 `fontSizePx * lineSpacingMultiplier`。
 * 由此每行容纳的字符数完全可预测，分页结果可断言——分页算法因此能在纯 JVM 下确定性回归，
 * 不需要设备、不需要 Compose。
 *
 * **本类必须实现 [LineBreaker] 的 `\n` 硬断行契约。** 只按 `maxWidthPx / fontSizePx` 等分、
 * 忽略 `\n` 的朴素替身会让测试验证一个真实实现不遵守的契约：Compose 的 `TextMeasurer`
 * （生产实现，见 :book-android 的 ComposeLineBreaker）一定在 `\n` 处硬断行，而 Block.text
 * 确实可以含 `\n`（TXT 空行模式下段内单换行原样保留，`"正文三\n正文四"` 是一个 Paragraph）。
 * 两者不一致时，分页结果的偏差只会在设备上暴露。
 *
 * 折行规则：先按 `\n` 切成硬行，每条硬行再按每行字符数折行。`\n` 计入它所结束的那一行的
 * 区间、但不占宽度，因此 perLine=10 时 `"0123456789\n"` 是**一行 11 个字符位**，而不是
 * 10 字一行、`\n` 再单独占一行。
 *
 * 已知局限：`maxWidthPx` 非有限时 `perLine` 会溢出成 `Int.MAX_VALUE`、`pos + perLine` 随之翻负，
 * 折行循环失控。本类不自己防这一手——[Paginator] 已在入口拒绝非有限/非正视口，经由 `paginate`
 * 走不到；直接单测 `breakLines` 时请传有限正宽。
 */
class FakeLineBreaker : LineBreaker {

    override fun breakLines(text: String, typography: Typography, maxWidthPx: Float): List<Int> {
        if (text.isEmpty()) return listOf(0)
        val perLine = (maxWidthPx / typography.fontSizePx).toInt().coerceAtLeast(1)
        val ends = mutableListOf<Int>()
        var segStart = 0
        while (true) {
            val nl = text.indexOf('\n', segStart)
            val contentEnd = if (nl < 0) text.length else nl
            // 硬行内部按宽度折行。条件用 `<` 而不是 `<=`：内容长度恰为 perLine 整数倍时
            // 不能在末尾多切出一个零长度行。
            var pos = segStart
            while (pos + perLine < contentEnd) {
                pos += perLine
                ends += pos
            }
            // 硬行的末行吃掉行尾的 `\n`（若有）。空硬行（连续 `\n`）在这里仍产出一行，
            // 长度为 1（只有那个换行符）——空行也占一个行高。
            ends += if (nl < 0) contentEnd else nl + 1
            if (nl < 0) return ends
            segStart = nl + 1
            // text 以 `\n` 结尾时，这里 segStart == text.length，下一轮 indexOf 返回 -1、
            // contentEnd == text.length，于是追加一个与前一项相等的 end：末尾的零长度行。
            // 这与 Compose 对 `"ab\n"` 给出 2 行（末行空）一致，也是契约里"非严格递增"的来源。
        }
    }

    override fun lineHeightPx(typography: Typography): Float =
        typography.fontSizePx * typography.lineSpacingMultiplier
}
