package tech.illusion.inkspace.book

/**
 * 全应用唯一的位置坐标系：第几个块、块内第几个字符。
 *
 * 它不绑定渲染方式，因此翻页/滚动切换、改字号、换字体都不会使其失效。
 * 任何位置信息都不得以页码或像素偏移的形式持久化。
 */
data class Anchor(val blockIndex: Int, val charOffset: Int) : Comparable<Anchor> {
    override fun compareTo(other: Anchor): Int =
        if (blockIndex != other.blockIndex) blockIndex.compareTo(other.blockIndex)
        else charOffset.compareTo(other.charOffset)

    companion object {
        val START = Anchor(0, 0)
    }
}
