package tech.illusion.inkspace.book.layout

import tech.illusion.inkspace.book.Anchor

/**
 * 一行正文在块流坐标系中的范围：块 [blockIndex] 的 `text` 的 `[startChar, endChar)`。
 *
 * **半开区间**，且同一块内相邻行首尾相接（前一行的 [endChar] 即后一行的 [startChar]），
 * 因此一个块的所有行严格铺满 `0..text.length`，不重不漏。段内 `\n` 计入它所结束的那一行，
 * 所以行区间对块内换行也是连续的。
 */
data class LineBox(val blockIndex: Int, val startChar: Int, val endChar: Int)

/**
 * 一页的排版结果。只描述"哪些字符在这一页"，不含任何像素坐标——渲染层按同一套
 * [Typography] 重新量一次即可，页面本身不缓存像素。
 *
 * ### 锚点语义
 *
 * - [startAnchor] **包含**：指向本页第一个字符。
 * - [endAnchor] **不包含**：指向本页最后一个字符的**后一位**（即下一页的第一个字符位）。
 *   因此 65 字一段分成 4+3 行两页时，第 0 页的 [endAnchor] 是 `Anchor(0, 40)` 而不是
 *   `Anchor(0, 39)`。
 *
 * 由此，**同一块内**相邻两页满足 `pages[n].endAnchor == pages[n + 1].startAnchor`。
 * 但**跨块时两者不相等**：第 n 页末行是块 b 的最后一行时 `endAnchor == Anchor(b, len_b)`，
 * 而第 n+1 页首行是块 b+1 的第一行、`startAnchor == Anchor(b + 1, 0)`。这两个锚点的
 * `BookIndex.globalOffset` **相同**，但 [Anchor] 的顺序认为前者严格小于后者。
 * 位置判等/排序一律用 [Anchor] 自身的 [Comparable] 顺序，绝不能用 `globalOffset`
 * （见 `BookIndex.globalOffset` 的 KDoc）。
 *
 * ### 给定位当前页的调用方
 *
 * [Paginator] 保证返回列表里每一页至少有一行（唯一例外见 [Paginator.paginate]），因此
 * [startAnchor] 沿列表**严格递增**，`pages.indexOfLast { it.startAnchor <= anchor }` 是良定义的。
 * 两条陷阱：
 *
 * 1. **要持久化的是 [startAnchor]，不是 [endAnchor]。** 在块边界上 `endAnchor` 等于
 *    `Anchor(b, len_b)`，严格小于下一页的 `Anchor(b + 1, 0)`，用它去 `indexOfLast` 会定位到
 *    **上一页**。
 * 2. 零长度块（`ImageBlock`）产不出任何 [LineBox]，[startAnchor] 序列会整块跳过它，
 *    落在图片处的锚点会解析到它前面那一页。M1 不渲染图片，先接受。
 */
data class Page(val lines: List<LineBox>) {

    val startAnchor: Anchor
        get() = lines.firstOrNull()?.let { Anchor(it.blockIndex, it.startChar) } ?: Anchor.START

    val endAnchor: Anchor
        get() = lines.lastOrNull()?.let { Anchor(it.blockIndex, it.endChar) } ?: Anchor.START
}
