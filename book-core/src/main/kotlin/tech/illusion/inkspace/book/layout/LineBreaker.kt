package tech.illusion.inkspace.book.layout

/**
 * 断行抽象。分页算法只依赖这个接口，从而与 Compose 完全解耦、可在纯 JVM 下测试。
 * 生产实现见 :book-android 的 ComposeLineBreaker；测试替身见 FakeLineBreaker。
 */
interface LineBreaker {
    /**
     * 把 [text] 按 [maxWidthPx] 断行，返回每行的**结束偏移（不含）**：第 0 行覆盖
     * `[0, ends[0])`，第 i 行覆盖 `[ends[i-1], ends[i])`。
     *
     * **契约（实现方必须满足，[Paginator] 依赖但不校验）**：
     *
     * 1. 最后一个元素恒为 `text.length`；空串返回 `listOf(0)`。
     * 2. **`\n` 强制断行。** 文本里的换行符是硬断行，其后的字符不得与其前的字符合并成一行。
     *    换行符本身**计入它所结束的那一行**的区间（与 Compose
     *    `TextLayoutResult.getLineEnd(i)` 含行尾分隔符的口径一致），但**不占宽度**——
     *    行尾换行符的 advance 为 0，因此"恰好填满一行的内容 + `\n`"是一行，而不是内容一行、
     *    换行符再单独一行。连续的 `\n` 各自产出一行（空行也占一个行高）。
     * 3. 返回值**非严格递增**：`text` 以 `\n` 结尾时末尾会多出一个零长度行（末两项相等，
     *    Compose 对 `"ab\n"` 同样给出 2 行、末行空）。调用方必须跳过 `end <= 上一行 end`
     *    的元素。
     * 4. 所有元素落在 `0..text.length` 内。
     *
     * 第 2 条是承重的，不是可选的严格化：`Block.text` 允许含 `\n`——TXT 空行模式下段内的
     * 单换行原样保留，`"正文三\n正文四"` 是**一个** `Paragraph`，那个 `\n` 计入
     * `text.length`、占一个锚点字符位。Compose 的 `TextMeasurer` 一定在那里硬断行；若某个
     * 实现（尤其是测试替身）按"宽度等分"忽略 `\n`，分页结果就会与真实渲染错位，而这种偏差
     * 只会在设备上暴露。
     */
    fun breakLines(text: String, typography: Typography, maxWidthPx: Float): List<Int>

    /** 一行占据的垂直高度（px），含行距。同一 [typography] 下必须是常量。 */
    fun lineHeightPx(typography: Typography): Float
}
