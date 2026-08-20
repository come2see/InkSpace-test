package tech.illusion.inkspace.book.android

import org.junit.Assert.assertEquals
import org.junit.Test
import tech.illusion.inkspace.book.layout.LineBox

/**
 * [segmentText] 那层防御性 clamp 的哨兵。**纯 JVM，不需要设备。**
 *
 * ### 它为什么必须存在
 *
 * `LineBox` 不变式的"不越界"这一端由三段论证串起来，而**中间两段都明说自己不做校验**：
 *
 * 1. `ComposeLineBreaker.breakLines` 刻意**不** clamp 平台返回的 `ends`，并把"越界不会崩"
 *    这件事**外包给** `renderPage` 的 `substring` clamp（它的 KDoc 原文）。
 * 2. `Paginator` 依赖 `LineBreaker` 契约第 4 条但**不校验**，会把越界 `end` 原样封进 `LineBox`
 *    （`book-core` 的 `a line breaker that returns out of bounds ends produces out of bounds
 *    line boxes` 钉住这一半）。
 * 3. 于是越界值一路到达 [segmentText]，**只有这里挡得住**。
 *
 * 而第 3 段的 KDoc 长期写着"这层 clamp 没有哨兵：删掉它 androidTest 16 条全绿……防的是将来"。
 * 按那句字面提示删掉它，第 1 段的论证就**静默失效**：阅读页 `StringIndexOutOfBoundsException`，
 * 而且**删与不删测试都全绿**——这正是本仓库反复踩到的"测试全绿但守的东西是空的"。
 *
 * ### 为什么钉 [segmentText] 而不是 `renderPage`
 *
 * `renderPage` 是 `ComposeLineBreaker` 的扩展函数，需要真实的 `TextMeasurer` + `Density`，
 * 纯 JVM 下构造不出来；而它对越界的处理**全部**发生在 [segmentText] 里（`renderPage` 自己只做
 * 段间距 `require` 与片段拼接）。所以判据本体改成 `internal`、在这里直接喂参数——与 `book-core`
 * 把 `looksLikeText` 开放到 `internal` 是同一个做法。整页渲染的哨兵仍在 androidTest。
 *
 * 每条断言都给**绝对期望值**，不只是"没抛异常"：只断言"不抛"的话，一个把 clamp 改成
 * "越界就返回空串"的实现也会绿，而那是内容被静默丢掉。
 */
class PageRendererSegmentTest {

    /** 界内的正常路径：半开区间 `[first.startChar, last.endChar)`。 */
    @Test
    fun inBoundsSliceIsTakenVerbatim() {
        assertEquals("乙丙", segmentText("甲乙丙丁", LineBox(0, 1, 2), LineBox(0, 2, 3)))
        assertEquals("甲乙丙丁", segmentText("甲乙丙丁", LineBox(0, 0, 1), LineBox(0, 3, 4)))
    }

    /**
     * 行尾的**一个** `\n` 被去掉（保持行数一致，理由见 `renderPage` 的 KDoc）；
     * 两个只去一个，那个空行必须留下。
     */
    @Test
    fun exactlyOneTrailingNewlineIsRemoved() {
        assertEquals("甲", segmentText("甲\n", LineBox(0, 0, 2), LineBox(0, 0, 2)))
        assertEquals("甲\n", segmentText("甲\n\n", LineBox(0, 0, 3), LineBox(0, 0, 3)))
        // 段内的 `\n` 不在末尾，一个都不动。
        assertEquals("甲\n乙", segmentText("甲\n乙", LineBox(0, 0, 3), LineBox(0, 0, 3)))
    }

    /**
     * **上界越界**：`endChar` 大于 `text.length`。这是 `ComposeLineBreaker` 那条论证真正依赖的
     * 情形（平台给了越界 end / 某个替身不守契约）。
     *
     * 变异对照：删掉 `end` 那一行的 `coerceIn`，本条以 `StringIndexOutOfBoundsException` 变红
     * （不是断言不等）。
     */
    @Test
    fun anEndBeyondTheTextIsClampedToTheTextEnd() {
        val text = "甲乙丙丁"

        assertEquals(text, segmentText(text, LineBox(0, 0, 1), LineBox(0, 3, 99)))
        assertEquals("丙丁", segmentText(text, LineBox(0, 2, 3), LineBox(0, 3, Int.MAX_VALUE)))
    }

    /**
     * **下界越界**：`startChar` 为负。
     *
     * 变异对照：删掉 `start` 那一行的 `coerceIn`，本条以 `StringIndexOutOfBoundsException` 变红。
     */
    @Test
    fun aNegativeStartIsClampedToZero() {
        assertEquals("甲乙", segmentText("甲乙丙丁", LineBox(0, -7, 0), LineBox(0, 0, 2)))
        assertEquals("甲乙丙丁", segmentText("甲乙丙丁", LineBox(0, Int.MIN_VALUE, 0), LineBox(0, 0, 99)))
    }

    /**
     * 两个方向同时坏 / 区间逆序时的**确定**结果：`end` 被 `coerceIn(start, text.length)` 收成
     * `start`，于是得到空串。
     *
     * 这一条不是"随便什么都行"的兜底断言——它钉住"宁可少画几个字，也不该崩"这个取舍的具体形态：
     * 越界不会被悄悄扩成整段文本，也不会抛。
     */
    @Test
    fun aReversedOrFullyOutOfRangeIntervalYieldsAnEmptySegment() {
        // 逆序：start=3、end=1 → end 被抬到 3 → 空。
        assertEquals("", segmentText("甲乙丙丁", LineBox(0, 3, 4), LineBox(0, 0, 1)))
        // start 越过末尾 → 收成 text.length → 空。
        assertEquals("", segmentText("甲乙丙丁", LineBox(0, 99, 100), LineBox(0, 100, 200)))
        // 空文本 + 越界区间 → 空，且不抛。
        assertEquals("", segmentText("", LineBox(0, 0, 5), LineBox(0, 0, 5)))
    }
}
