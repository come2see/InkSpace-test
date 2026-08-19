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

    fun globalOffset(anchor: Anchor): Int {
        if (blocks.isEmpty()) return 0
        val bi = anchor.blockIndex.coerceIn(0, blocks.lastIndex)
        val co = anchor.charOffset.coerceIn(0, blocks[bi].text.length)
        return prefix[bi] + co
    }

    fun anchorAt(globalOffset: Int): Anchor {
        if (blocks.isEmpty()) return Anchor.START
        val target = globalOffset.coerceIn(0, totalChars)
        // 找到最后一个 prefix[i] <= target 的块，跳过零长度块使锚点落在有内容的块上
        var lo = 0
        var hi = blocks.lastIndex
        var found = 0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (prefix[mid] <= target) { found = mid; lo = mid + 1 } else { hi = mid - 1 }
        }
        while (found < blocks.lastIndex && blocks[found].text.isEmpty()) found++
        return Anchor(found, target - prefix[found])
    }

    fun percent(anchor: Anchor): Float =
        if (totalChars == 0) 0f else globalOffset(anchor).toFloat() / totalChars

    /** 返回起始块号不晚于 anchor 的最后一个章节的下标；无章节时返回 0。 */
    fun chapterIndexOf(anchor: Anchor, chapters: List<Chapter>): Int {
        if (chapters.isEmpty()) return 0
        var result = 0
        for (i in chapters.indices) {
            if (chapters[i].startBlock <= anchor.blockIndex) result = i else break
        }
        return result
    }
}
