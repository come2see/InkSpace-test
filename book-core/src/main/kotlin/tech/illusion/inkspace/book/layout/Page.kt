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
 * [Paginator] 保证返回列表里每一页至少有一行（例外见 [Paginator.paginate]），因此 [startAnchor]
 * 沿列表**严格递增**，`pages.indexOfLast { it.startAnchor <= anchor }` 能唯一确定当前页。
 * 三条陷阱：
 *
 * 0. **那个表达式会返回 -1，必须 `.coerceAtLeast(0)`。** 它只在"anchor 不早于第 0 页起点"时才
 *    落在合法下标上，而以下两种情况都会让第 0 页的 [startAnchor] 晚于一个真实存在、且会被持久化
 *    的锚点，`indexOfLast` 于是返回 -1，直接拿去索引数组就是 `IndexOutOfBounds`：
 *    - **按章分页**：`paginate(blocks, 1..2, …)` 的第 0 页从 `Anchor(1, 0)` 开始，传入
 *      `Anchor(0, 0)` / `Anchor(0, 5)`（上一章的位置）即为 -1。
 *    - **章首是零长度块**：见下面第 2 条。
 *
 *    ⚠️ **这里早先写着"这是 M1 的常规路径，不是边缘情形"，那句是错的。** 两个触发点在 M1 的
 *    生产路径上**都不可达**，依据是结构性的：第一种要求 `chapters[0].startBlock != 0`，而
 *    `ChapterSplitter.split` 有显式守卫（首个标题不在块 0 时补一条 `第 1 节`、`startBlock = 0`），
 *    固定分节回退也从 0 起，因此 `TxtParser`——M1 里唯一的 `BookParser` 实现——产出的章表首项
 *    恒为 0；第二种要求 `ImageBlock`，而生产代码从不构造它。当前覆盖这两条的用例
 *    （`ReaderViewModelTest` 的两条）用的是**人工夹具**。
 *
 *    **兜底仍然必须留着**：本类是 `book-core` 的公开类型，任何调用方都可以传任意 `blockRange`；
 *    而 M2 的 EPUB 会同时带来"封面/版权页在首章之前"与"章首插图"两种形态，那时它就变成常规
 *    路径了。缺了 `coerceAtLeast(0)` 的后果是 `IndexOutOfBounds` 崩在阅读页上。
 *
 *    **`coerceAtLeast(0)` 只挡这一个方向。** 反方向那个坑它挡不住，而且不在本文件里：视口病态或
 *    内容退化时 [Paginator.paginate] 返回**单空页**，其 [startAnchor] 退化为 `Anchor.START`，
 *    于是**任何**已存锚点都满足 `startAnchor <= anchor`，`indexOfLast` 返回**貌似合法的 0**——
 *    读回来的锚点是 `Anchor(0, 0)`，持久化下去阅读位置就静默退回全书开头。必须按
 *    [Paginator.paginate] KDoc 的"单空页不是一个位置"一节先识别并跳过这种页面列表。
 * 1. **要持久化的是 [startAnchor]，不是 [endAnchor]。** 在块边界上 `endAnchor` 等于
 *    `Anchor(b, len_b)`，严格小于下一页的 `Anchor(b + 1, 0)`，用它去 `indexOfLast` 会定位到
 *    **上一页**（表现为"重开 App 退了一页"）。
 * 2. 零长度块（`ImageBlock`）产不出任何 [LineBox]，[startAnchor] 序列会整块跳过它。落在图片上的
 *    锚点因此解析到**它前面那一页**——但**这只对块流中段的图片成立**。若图片是分页范围的第一个
 *    块（章首插图/EPUB 封面），它前面没有任何页，`Anchor(0, 0)` 会得到 -1 而不是 0。
 *    M1 不渲染图片，先接受，但 -1 必须按第 0 条兜住。
 */
data class Page(val lines: List<LineBox>) {

    val startAnchor: Anchor
        get() = lines.firstOrNull()?.let { Anchor(it.blockIndex, it.startChar) } ?: Anchor.START

    val endAnchor: Anchor
        get() = lines.lastOrNull()?.let { Anchor(it.blockIndex, it.endChar) } ?: Anchor.START
}
