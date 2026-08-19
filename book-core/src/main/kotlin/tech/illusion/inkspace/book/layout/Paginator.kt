package tech.illusion.inkspace.book.layout

import tech.illusion.inkspace.book.Block

/**
 * 按章分页。全书一次性分页在大部头上不可接受（改一次字号要卡数秒），
 * 因此调用方只对当前章及相邻章调用本方法。
 *
 * 断行由注入的 [LineBreaker] 完成，本类不认识字体也不认识 Compose——这正是分页算法能在
 * 纯 JVM 下用固定字宽的替身做确定性回归的原因。
 */
class Paginator(private val breaker: LineBreaker) {

    /**
     * 把 [blocks] 中下标落在 [blockRange] 内的块排进页面。
     *
     * **保证**：
     * - 返回的列表非空；
     * - 除"整个范围排不出任何一行"这一种情况外，每一页至少含一行。页面永不为空是**防死循环
     *   的核心**：只要每页吃掉至少一行，翻页就一定在前进；若视口矮到装不下一个行高时产出零行
     *   页面，翻页会永远停在原地。
     * - 唯一的空页出现在范围内没有任何可排内容时（空 [blocks]、空 [blockRange]、或范围内全是
     *   零长度块如 `ImageBlock`），此时返回 `listOf(Page(emptyList()))`。**注意**它的
     *   `startAnchor` 会退化为 `Anchor.START`，而不是 [blockRange] 的起点，见 [Page] 的 KDoc。
     *
     * 超出 `blocks.indices` 的下标被静默跳过，方便调用方直接传"当前章 ± 1 章"的粗范围。
     */
    fun paginate(
        blocks: List<Block>,
        blockRange: IntRange,
        viewport: Viewport,
        typography: Typography,
    ): List<Page> {
        // coerceAtLeast(1f)：行高为 0（fontSizePx=0 之类的病态输入）会让 used 永不增长，
        // 整章挤进一页。这里不会死循环——本方法所有循环跑的都是有限的 blockRange / ends 列表——
        // 但一页装下十万行同样是不可用的，所以给行高兜一个正下限。
        // **无用例钉住**：需要 lineHeightPx 返回 <= 0 的病态断行器，M1 的两个实现都不会。
        val lineHeight = breaker.lineHeightPx(typography).coerceAtLeast(1f)
        val pages = mutableListOf<Page>()
        var current = mutableListOf<LineBox>()
        var used = 0f

        fun flush() {
            // **空页永不产出的真正防线就在这个 if。** 详见下面行循环里那句同义守卫的说明。
            if (current.isNotEmpty()) {
                pages += Page(current.toList())
                current = mutableListOf()
                used = 0f
            }
        }

        for (blockIndex in blockRange) {
            if (blockIndex !in blocks.indices) continue
            val text = blocks[blockIndex].text
            // 零长度块（ImageBlock）不产行。**这一步的位置是承重的**：挪到段间距之后（或删掉），
            // 每个零长度块都会吃掉一份段间距，两段之间夹一张图就凭空多出一个空段的高度。
            // 由 `zero length block yields no line and no paragraph spacing` 钉住（删掉本行即变红）。
            if (text.isEmpty()) continue

            // `current.isNotEmpty()` 是承重的：页首不累加段间距，否则每页都被凭空吃掉一份段间距，
            // 分页位置随之偏移（删掉这层包裹后同样由上面那条零长度块用例抓住）。
            //
            // 内层的"段间距 + 一个行高放不下就先换页"则**与直接累加段间距行为等价**——若只
            // `used += spacing`，紧接着的行循环会因 used + lineHeight > heightPx 换页，flush 把这份
            // 段间距一起丢弃，结果完全相同（实测：把这里换成无条件累加，12 条用例全绿）。保留它
            // 只为表达"段间距不跨页"的意图，并避免让 used 短暂带上一份注定被丢弃的间距。
            if (current.isNotEmpty()) {
                if (used + typography.paragraphSpacingPx + lineHeight > viewport.heightPx) {
                    flush()
                } else {
                    used += typography.paragraphSpacingPx
                }
            }

            val ends = breaker.breakLines(text, typography, viewport.widthPx)
            var lineStart = 0
            for (end in ends) {
                // 跳过零长度行。[LineBreaker] 的返回值是非严格递增的：块以 `\n` 结尾时末尾会
                // 多出一个与前一项相等的 end。放进去就是一个渲染不出字符、却白吃一个行高的
                // LineBox。注意 `endAnchor` 恰好**不会**变（末行 endChar 与前一行相同），所以
                // 锚点断言抓不到它，症状只有"页面多一行空行、每页行数虚高"——
                // 由 `trailing hard break does not produce a zero length line box` 专门钉住。
                if (end <= lineStart) continue
                // 已有内容且放不下这一行 → 换页。视口比行高还矮时（`used + lineHeight > heightPx`
                // 恒真）必须强行把这一行放进空页面，否则产出零行页面、翻页永远前进不了。
                //
                // 但**这半个 `current.isNotEmpty() &&` 并不是那道防线**：`flush()` 自己也判空，
                // 两者互为冗余，单删任何一个行为都不变（实测：单删本条件、或单删 flush 里的判空，
                // 12 条用例全绿）。只有两处同时删掉才会产出空页面，此时
                // `viewport too short for even one line still yields one line per page` 变红——
                // 它是这条不变式唯一的哨兵，改这两处任何一处时都必须重跑它。
                if (current.isNotEmpty() && used + lineHeight > viewport.heightPx) flush()
                current += LineBox(blockIndex, lineStart, end)
                used += lineHeight
                lineStart = end
            }
        }

        flush()
        return if (pages.isEmpty()) listOf(Page(emptyList())) else pages
    }
}
