package tech.illusion.inkspace.book

/**
 * 锚点数学。预计算每个块的起始全局偏移，使 [globalOffset] 与 [anchorAt] 都是 O(1)/O(log n)。
 */
class BookIndex(private val blocks: List<Block>) {

    /** prefix[i] = 前 i 个块的字符总数；长度为 blocks.size + 1 */
    private val prefix: IntArray = IntArray(blocks.size + 1).also { arr ->
        for (i in blocks.indices) arr[i + 1] = arr[i] + blocks[i].text.length
    }

    val totalChars: Int get() = prefix.last()

    /**
     * 把锚点折算成全书字符偏移。**仅用于百分比与进度条换算。**
     *
     * **禁止用于位置判等或排序。** 本函数是多对一的，且不限于零长度块——在**每一个块边界**上，
     * 前块末尾与后块开头的返回值都相同。例如 `[Paragraph("abcde"), Paragraph("fgh")]` 中
     * `globalOffset(Anchor(0, 5)) == globalOffset(Anchor(1, 0)) == 5`，但这两个锚点是不同的
     * 位置（`Anchor(0, 5) < Anchor(1, 0)`）。零长度块（[ImageBlock]）只是让更多锚点撞到同一
     * 个偏移，不是撞车的唯一来源。
     *
     * 位置判等、排序、去重、区间比较一律使用 [Anchor] 自身的 [Comparable] 顺序。
     */
    fun globalOffset(anchor: Anchor): Int {
        if (blocks.isEmpty()) return 0
        val bi = anchor.blockIndex.coerceIn(0, blocks.lastIndex)
        val co = anchor.charOffset.coerceIn(0, blocks[bi].text.length)
        return prefix[bi] + co
    }

    fun anchorAt(globalOffset: Int): Anchor {
        if (blocks.isEmpty()) return Anchor.START
        val target = globalOffset.coerceIn(0, totalChars)
        // 书首必须映射回 Anchor.START。零长度块满足 prefix[k] == prefix[k+1]，因此若不早退，
        // 下面"取最大下标"的二分会在首块零长度时跳过它（EPUB 首块是封面图很常见），使
        // Anchor.START 与 anchorAt(0) 分裂成两个位置；全零长度块的书（纯图册/漫画）更会让
        // 任何 offset 都落到最后一块，导致 0% 定位到书末。
        if (target == 0) return Anchor.START
        // 二分取满足 prefix[i] <= target 的**最大**下标。由于零长度块的 prefix 与其后继相等，
        // "取最大"这一步本身就完成了消歧，使锚点落在该 offset 处真正有内容的那个块上。
        var lo = 0
        var hi = blocks.lastIndex
        var found = 0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (prefix[mid] <= target) { found = mid; lo = mid + 1 } else { hi = mid - 1 }
        }
        return Anchor(found, target - prefix[found])
    }

    fun percent(anchor: Anchor): Float =
        if (totalChars == 0) 0f else globalOffset(anchor).toFloat() / totalChars

    /**
     * 返回起始块号不晚于 anchor 的最后一个章节的下标；无章节时返回 0。
     *
     * **契约（由调用方保证，本函数不校验）**：[chapters] 必须按 [Chapter.startBlock] 升序排列。
     * 实现遇到第一个 `startBlock > anchor.blockIndex` 的章节即停止扫描，乱序输入会静默得到错误
     * 结果（例如 `[0, 5, 2]` 配 blockIndex=3 会返回 0 而非 2）。TOC 天然有序，把校验成本留给
     * 生产者，好过每次调用付一遍 O(n) 的 require。
     *
     * **语义**：anchor 早于首章起点时同样返回 0，因此"位于封面/版权页等任何章节之前"与"位于第
     * 0 章"不可区分。需要区分前置内容的调用方应自行判断
     * `anchor.blockIndex < chapters.first().startBlock`。
     */
    fun chapterIndexOf(anchor: Anchor, chapters: List<Chapter>): Int {
        if (chapters.isEmpty()) return 0
        var result = 0
        for (i in chapters.indices) {
            if (chapters[i].startBlock <= anchor.blockIndex) result = i else break
        }
        return result
    }
}
