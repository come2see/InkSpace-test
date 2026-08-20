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
     * - 除下面两种"排不出任何一行"的情况外，每一页至少含一行。页面永不为空是**防死循环
     *   的核心**：只要每页吃掉至少一行，翻页就一定在前进；若视口矮到装不下一个行高时产出零行
     *   页面，翻页会永远停在原地。
     * - 空页只出现在两种情况，均返回 `listOf(Page(emptyList()))`：
     *   1. 范围内没有任何可排内容（空 [blocks]、空 [blockRange]、范围完全落在 `blocks.indices`
     *      之外、或范围内全是零长度块如 `ImageBlock`）；
     *   2. [viewport] 病态（宽或高非有限、或 <= 0），见实现里的兜底说明。
     *
     *   **注意**空页的 `startAnchor` 会退化为 `Anchor.START`，而不是 [blockRange] 的起点，
     *   见 [Page] 的 KDoc。
     * - 病态的 [Typography.paragraphSpacingPx]（负数/NaN）与病态的 [LineBreaker.lineHeightPx]
     *   返回值（<= 0/非有限）都被兜底，不会产出无界长页或把整章塞进一页。
     *
     * 超出 `blocks.indices` 的下标被静默跳过（区间先 clamp 再遍历），方便调用方直接传
     * "当前章 ± 1 章"的粗范围。
     *
     * ### 单空页不是一个位置（调用方必读）
     *
     * 满足 `pages.size == 1 && pages[0].lines.isEmpty()` 时，返回的列表**不代表任何位置**：
     * **不得据此持久化锚点、不得把它当作 page 0。** 这一条对下面两种成因都成立。
     *
     * 但**"接下来怎么办"必须分成因**，因为这个判据同时命中上面列的两种空页：
     *
     * - **成因 2（视口瞬态）**：Compose 首帧 0×0 之类。内容本身没问题，等真实视口到达后重新分页
     *   即可。
     * - **成因 1（内容退化）**：范围内确实排不出任何一行——空 [blocks]、空 [blockRange]、范围完全
     *   落在 `blocks.indices` 之外，或范围内全是零长度块（例如**整章只有一张 `ImageBlock`**）。
     *   这时**重排多少次结果都一样**，把它当成"视口还没准备好"去等待会让调用方空转。应按"空章"
     *   处理，例如直接跳到下一章。
     *
     * 单凭这个判据分不开两种成因。需要区分时，调用方自己判断更省事：检查 [blockRange] 内是否存在
     * `text.isNotEmpty()` 的块（没有 ⇒ 成因 1），或用一个已知有效的视口重排一次看结果是否变化。
     *
     * 这与 [Page] KDoc 第 0 条"`indexOfLast` 可能返回 -1、必须 `coerceAtLeast(0)`"是**两个
     * 不同的坑**：那条防的是 -1，这条防的是**貌似合法的 0**。空页的 `startAnchor` 退化为
     * `Anchor.START`（见 [Page]），于是**任何**已存锚点都满足 `startAnchor <= anchor`，
     * `indexOfLast` 返回 0 而不是 -1，`coerceAtLeast(0)` 对它完全无效。此时从这一页读回的锚点是
     * `Anchor(0, 0)`，一旦持久化，阅读位置就**静默退回全书开头**。
     *
     * 这不是边缘情形：Compose 首帧 measure 给出 0×0 视口，走的就是这条路径。按章分页时症状尤其
     * 明确——正常视口下 `paginate(blocks, 5..9, …)` 的第 0 页从 `Anchor(5, 0)` 开始，
     * 而病态视口下的单空页自称位于 `Anchor(0, 0)`。
     */
    fun paginate(
        blocks: List<Block>,
        blockRange: IntRange,
        viewport: Viewport,
        typography: Typography,
    ): List<Page> {
        // 病态视口一律返回单空页。**不是理论情形**：Compose 首帧 measure 给出 0 宽是真实瞬态。
        // 两种失败都必须挡住：
        // - 0/负宽：断行器退化成每行 1 字，一章排出十万级页面——全是首帧过后立刻被丢弃的垃圾，
        //   还要白付一遍 O(字符数) 的排版。
        // - NaN：下面所有 `used + … > heightPx` 恒假，整章被静默塞进一页。**不崩、不报错、
        //   结果全错**是最难查的一类失败，比抛异常危险得多。
        // 非有限值（含 +Infinity）一并拒绝：它会让断行器里的 `maxWidthPx / fontSizePx` 溢出成
        // Int.MAX_VALUE。将来若要支持"无界高度"的滚动模式，应显式加参数，不要靠 Infinity 走进来。
        // 由 `degenerate viewport yields a single empty page` 钉住。
        if (!viewport.widthPx.isFinite() || viewport.widthPx <= 0f) return listOf(Page(emptyList()))
        if (!viewport.heightPx.isFinite() || viewport.heightPx <= 0f) return listOf(Page(emptyList()))

        // 行高兜底。`coerceAtLeast(1f)` 挡 <= 0：行高为 0 会让 used 永不增长、整章挤进一页
        // （这里不会死循环——本方法所有循环跑的都是有限的 blockRange / ends 列表——但一页装下
        // 十万行同样不可用）。`isFinite` 挡 NaN/Infinity：**`coerceAtLeast` 对 NaN 无效**
        // （`NaN < 1f` 为假，NaN 会原样穿过去），之后每个换页比较都恒假，同样把整章塞进一页。
        // 由 `non positive or non finite line height falls back to a positive floor` 钉住。
        val rawLineHeight = breaker.lineHeightPx(typography)
        val lineHeight = if (rawLineHeight.isFinite()) rawLineHeight.coerceAtLeast(1f) else 1f

        // 段间距兜底，理由与行高同构：负间距让 used 向下漂移，单页无界堆行（实测 -100 → 5 段
        // 全挤一页）；NaN 让 used 变成 NaN，之后所有换页比较恒假。同样是静默错误。
        // 由 `negative or non finite paragraph spacing is treated as zero` 钉住。
        val paragraphSpacing = typography.paragraphSpacingPx
            .let { if (it.isFinite()) it.coerceAtLeast(0f) else 0f }
        val pages = mutableListOf<Page>()
        var current = mutableListOf<LineBox>()
        var used = 0f

        fun flush() {
            // 这个判空与下面行循环里 `current.isNotEmpty() &&` 那半个条件**互为冗余**：
            // 实测单删任何一处，12 条用例全绿、行为不变；只有**两处同时**删掉才会产出空页面，
            // 此时 `viewport too short for even one line still yields one line per page` 变红。
            //
            // ⚠️ 早先这里写的是"**空页永不产出的真正防线就在这个 if**"，而下面那句写着"这半个
            // 条件并不是那道防线"。两句合起来会让人放心删掉下面那半个条件——**那个措辞过强、
            // 与同一份实测矛盾，已按实测统一**：两处谁都不是"真正的那一个"，谁都不能凭
            // "另一处才是防线"被删。改动任一处都必须重跑上面那条用例。
            if (current.isNotEmpty()) {
                pages += Page(current.toList())
                current = mutableListOf()
                used = 0f
            }
        }

        // 先把区间收进 blocks.indices 再遍历，而不是在循环体里逐个判 `!in blocks.indices`：
        // 本方法的 KDoc 明确鼓励调用方传"当前章 ± 1 章"的粗范围，逐个判的代价是 O(range) 而不是
        // O(blocks)——实测 `Int.MIN_VALUE..Int.MAX_VALUE` 要 1.9 秒。clamp 之后循环体里的
        // blockIndex 必然合法（IntRange 步长为 1、首尾都已收进 indices），所以那道判断被删掉了：
        // 留着就是不可达的死代码。空 blocks 时 lastIndex 为 -1，区间自然为空。
        // 这一步**行为等价**、纯性能修复，无用例能区分；由
        // `block range far outside blocks indices behaves like the clamped range` 钉住结果一致性。
        val clamped = blockRange.first.coerceAtLeast(0)..blockRange.last.coerceAtMost(blocks.lastIndex)
        for (blockIndex in clamped) {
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
                if (used + paragraphSpacing + lineHeight > viewport.heightPx) {
                    flush()
                } else {
                    used += paragraphSpacing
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
                // 但**这半个 `current.isNotEmpty() &&` 不是单独承重的**：`flush()` 自己也判空，
                // 两者互为冗余，单删任何一个行为都不变（实测：单删本条件、或单删 flush 里的判空，
                // 12 条用例全绿）——反过来也一样，那一处也不是"真正的防线"，见它的注释。
                // 只有两处同时删掉才会产出空页面，此时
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
