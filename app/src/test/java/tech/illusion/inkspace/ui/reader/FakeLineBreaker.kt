package tech.illusion.inkspace.ui.reader

import tech.illusion.inkspace.book.layout.LineBreaker
import tech.illusion.inkspace.book.layout.Typography

/**
 * `:app` 侧的测试断行器：每个字符宽度恒等于 `fontSizePx`，行高恒等于
 * `fontSizePx * lineSpacingMultiplier`。由此"每行几个字、每页几行"完全可预测，
 * [ReaderViewModel] 的翻页/跨章/定位逻辑可以在纯 JVM 下确定性回归。
 *
 * 与 `:book-core` 测试源集里的同名替身**同构但独立**：那个源集不导出，跨模块共享它需要
 * 一个测试专用产物或 `testFixtures`，为一个 50 行的替身引入那套配置不划算。
 *
 * **必须实现 [LineBreaker] 的 `\n` 硬断行契约**（契约第 2 条）。`Block.text` 可以含 `\n`
 * （TXT 空行模式下段内单换行原样保留，`"正文三\n正文四"` 是**一个** `Paragraph`），
 * 而生产实现 `ComposeLineBreaker` 背后的 `TextMeasurer` 一定在那里硬断行。按"宽度等分"
 * 忽略 `\n` 的朴素替身会让测试验证一个真实实现不遵守的契约。
 *
 * 折行规则：先按 `\n` 切成硬行，每条硬行再按每行字符数折行。`\n` 计入它所结束的那一行的
 * 区间、但不占宽度，因此 perLine=10 时 `"0123456789\n"` 是**一行 11 个字符位**。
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
            // 条件用 `<` 而不是 `<=`：内容长度恰为 perLine 整数倍时不能在末尾多切一个零长度行。
            var pos = segStart
            while (pos + perLine < contentEnd) {
                pos += perLine
                ends += pos
            }
            // 硬行的末行吃掉行尾的 `\n`（若有）。空硬行（连续 `\n`）仍产出一行，长度为 1。
            ends += if (nl < 0) contentEnd else nl + 1
            if (nl < 0) return ends
            segStart = nl + 1
            // text 以 `\n` 结尾时下一轮会追加一个与前一项相等的 end：末尾的零长度行。
            // 这正是契约第 3 条"非严格递增"的来源，Compose 对 `"ab\n"` 同样给出 2 行。
        }
    }

    override fun lineHeightPx(typography: Typography): Float =
        typography.fontSizePx * typography.lineSpacingMultiplier
}
