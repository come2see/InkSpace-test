package tech.illusion.inkspace.ui.reader

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.BookIndex
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.layout.Page
import tech.illusion.inkspace.book.layout.Paginator
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.book.layout.Viewport
import tech.illusion.inkspace.data.ProgressRepository

/**
 * 阅读页的可渲染状态。
 *
 * [page] 为 `null` 表示"当前没有可显示的页面"，只在两种情况下出现：还没收到过视口，
 * 或页面列表退化成单空页（见 [ReaderViewModel] 的"单空页"一节）。
 * [pageInChapter] 是 1 基的；[page] 为 null 时它与 [pagesInChapter] 都是 0。
 */
data class ReaderState(
    val page: Page? = null,
    val chapterTitle: String = "",
    val pageInChapter: Int = 0,
    val pagesInChapter: Int = 0,
    val percent: Float = 0f,
)

/**
 * 阅读状态机。持有当前章的分页结果与当前锚点。
 *
 * 唯一的位置真相是 [anchor]；页码是它的派生量。视口或排版变化时重新分页，再用同一个锚点找回
 * 所在页——这就是"改字号不丢位置"的实现。本类不认识 Compose，因此可以在纯 JVM 下用假断行器
 * 与假 DAO 做确定性回归。
 *
 * ### 锚点归一化：[anchor] 在 [publish] 之后总等于所在页的 `startAnchor`
 *
 * [publish] 解析出当前页之后会把 [anchor] 覆写成 `pages[i].startAnchor`。两个理由：
 *
 * - `ProgressRepository` 的契约第 1 条要求持久化的是**页面的 `startAnchor`**。不归一化的话，
 *   换视口后重排出来的页与旧锚点不再对齐（旧锚点可能落在新页中段），存下去就不是"页面的
 *   startAnchor"了。归一化之后 [record][ProgressRepository.record] 拿到的字面上就是
 *   `pages[i].startAnchor`。
 * - 它顺带修掉 `indexOfLast` 返回 -1 的那两种输入（见下）：被 `coerceAtLeast(0)` 兜到第 0 页的
 *   锚点会被向前对齐到该章第一页的页首，不会一直停在"比第 0 页还早"的位置上。
 *
 * **永不存 `endAnchor`。** `endAnchor` 是不含语义，跨块时严格小于下一页的 `startAnchor`，
 * 用它去 `indexOfLast` 会定位回上一页，症状是"重开 App 退了一页"（`Page` KDoc 第 1 条）。
 *
 * ### `indexOfLast` 会返回 -1（两个真实触发点，都有用例）
 *
 * `pages.indexOfLast { it.startAnchor <= anchor }` 只在"锚点不早于第 0 页起点"时落在合法下标上。
 * 本类按章分页，所以下面两种输入都会让它返回 -1，必须 `.coerceAtLeast(0)`：
 *
 * 1. **锚点早于本章第一页**：首章之前有前置内容（封面/版权页）时，
 *    `BookIndex.chapterIndexOf` 对落在前置内容里的锚点返回 0（它的 KDoc 明确了这一点），
 *    而第 0 章的第一页从 `chapters[0].startBlock` 开始，于是页首晚于锚点。
 * 2. **章首是零长度块**：章的第一个块是 `ImageBlock` 时它产不出任何 `LineBox`，
 *    第一页的 `startAnchor` 跳到了下一个块，而 `Anchor(章首块, 0)` 仍属于本章。
 *
 * ### 单空页不是一个位置，而且"接下来怎么办"要分成因
 *
 * `pages.size == 1 && pages[0].lines.isEmpty()` 时页面列表不代表任何位置：它的 `startAnchor`
 * 退化成 `Anchor.START`，于是 `indexOfLast` 给出**貌似合法的 0**，`coerceAtLeast(0)` 对它完全
 * 无效。若在这种状态下归一化并 record，阅读位置就静默退回全书开头。因此 [currentPageIndex]
 * 在这种页面列表上返回 `null`，[publish] 见 `null` 就既不归一化也不 record。
 *
 * 但**"接下来怎么办"必须分成因**（`Paginator.paginate` KDoc 的那一节）：
 *
 * - **成因 2（视口瞬态）**：Compose 首帧 0×0 之类。内容没问题，等真实视口到达后重排即可，
 *   所以这里**什么都不做**、保留 [anchor]，页面暂时显示为空。
 * - **成因 1（内容退化）**：范围内确实排不出一行（整章只有一张 `ImageBlock`）。重排多少次结果
 *   都一样，等下去就是空转，所以按"空章"处理——继续往同一方向跳章。
 *
 * 判别方式是 [hasRenderableText]：范围内是否存在 `text.isNotEmpty()` 的块。它**先把区间 clamp
 * 进 `blocks.indices` 再遍历**，因为本类传给 `Paginator` 的区间末端可能是 `blocks.lastIndex`
 * 之外（章表末章 + 空 blocks），逐个判 `in indices` 的代价是 O(range) 而不是 O(blocks)。
 *
 * ### 两条**互相独立**的 record 守卫
 *
 * `ProgressRepository` 的契约第 2 条列了两条，命中任一条就必须跳过 record：
 *
 * - **(2a) 页面列表退化时** —— 由 [currentPageIndex] 返回 `null` 实现。
 * - **(2b) [restore] 尚未完成时** —— 由 [restored] 实现。这条**不被 (2a) 覆盖**：
 *   [anchor] 的初值是 `Anchor.START`，若一次带着**合法**视口的 [onLayoutChanged] 先于 [restore]
 *   到达，页面列表**不退化**、(2a) 放行，record 下去的却是那个尚未被还原覆盖的 `Anchor.START`——
 *   症状同样是"重开 App 回到全书开头"。两个触发源（`LaunchedEffect { restore() }` 与布局回调）
 *   互不排序，所以这不是理论情形。
 *
 * 两条各有独立用例（`aLegalLayoutBeforeRestoreDoesNotRecord` / `aDegenerateViewportDoesNotRecord`），
 * 且各自的变异对照只打红自己那一条——见 task-10-report.md 的变异矩阵。
 *
 * ### 位置比较一律用 `Anchor.compareTo`
 *
 * 绝不用 `BookIndex.globalOffset` 判等或排序：它在**每个块边界**上都是多对一
 * （见 `BookIndex.globalOffset` 的 KDoc）。本类里 `globalOffset` 只经由 [BookIndex.percent]
 * 出现一次，那是它唯一允许的用途。
 */
class ReaderViewModel(
    private val parsed: ParsedBook,
    private val progressRepo: ProgressRepository,
    private val bookId: String,
) {
    private val index = BookIndex(parsed.blocks)
    private val _state = MutableStateFlow(ReaderState())
    val state: StateFlow<ReaderState> = _state.asStateFlow()

    /** 唯一的位置真相。[publish] 之后它总等于当前页的 `startAnchor`（见类 KDoc 的归一化一节）。 */
    private var anchor: Anchor = Anchor.START
    private var pages: List<Page> = emptyList()
    private var chapterIndex: Int = 0

    /** [restore] 是否已完成。守卫 (2b)，见类 KDoc。 */
    private var restored: Boolean = false

    private var paginator: Paginator? = null
    private var viewport: Viewport? = null
    private var typography: Typography? = null

    /**
     * 视口或排版变化时调用（首帧、改字号、窗口缩放）。位置由 [anchor] 保住，页码重新推导。
     *
     * 传进来的 [typography] 必须已经过
     * `ComposeLineBreaker.withBlankLineParagraphSpacing`——否则渲染时 `renderPage` 的 `require`
     * 会抛。`ReaderScreen` 负责这一步，本类不重复校验（它拿不到 `ComposeLineBreaker`）。
     *
     * [viewport] 的宽必须与交给 `BasicText` 的宽度约束收敛到**同一个 Int**，理由见
     * `ComposeLineBreaker` 的调用方契约第 2 条；这件事由 `PageSurface` 保证。
     */
    fun onLayoutChanged(paginator: Paginator, viewport: Viewport, typography: Typography) {
        this.paginator = paginator
        this.viewport = viewport
        this.typography = typography
        relayout()
    }

    /**
     * 从数据库还原位置。**必须在任何 record 之前完成**，否则会把未还原的 `Anchor.START`
     * 记成阅读位置——守卫 (2b) 就是为此存在的（见类 KDoc）。
     *
     * 库里没有记录时按"从头开始"处理，[restored] 同样置位：那也是一个还原完毕的结果。
     */
    suspend fun restore() {
        anchor = progressRepo.load(bookId) ?: Anchor.START
        restored = true
        relayout()
    }

    /**
     * 把待写值落盘。定时器与 `Activity.ON_PAUSE` 用。
     *
     * **不吞异常**（`ProgressRepository.flush` 的契约第 4 条）：数据库出错会原样抛出，
     * 但待写值保留，下一次 [flush] 仍能把同一个位置落盘。
     *
     * ⚠️ **离开阅读器时必须显式调用一次。** 阅读器与书架是同一个 Activity 里的 Compose 分支
     * 切换，返回书架**不触发** `ON_PAUSE`，而定时 flush 的 `LaunchedEffect` 会随阅读器一起被
     * 取消——于是离开阅读器一次 flush 都不会发生，随后打开另一本书的 record 会把上一本的待写值
     * 冲掉（`ProgressRepository` 契约第 3 条：待写值只有一格、不按 bookId 分桶）。
     * `ReaderScreen` 用一个 `DisposableEffect` + 外部注入的 `flushScope` 承担这件事，
     * 细节与残余窗口见 `ReaderScreen` 的 KDoc。
     */
    suspend fun flush() = progressRepo.flush()

    /** 下一页；已在本章末页则进入下一章的第一页。 */
    fun nextPage() {
        // null ⇔ 页面列表退化（单空页）。此时页面列表不代表任何位置，不能拿 index ± 1 去翻。
        val current = currentPageIndex() ?: return
        if (current < pages.lastIndex) {
            anchor = pages[current + 1].startAnchor
            publish()
        } else {
            moveToChapter(chapterIndex + 1, atEnd = false)
        }
    }

    /** 上一页；已在本章首页则回到上一章的**最后一页**（不是第一页）。 */
    fun prevPage() {
        val current = currentPageIndex() ?: return
        if (current > 0) {
            anchor = pages[current - 1].startAnchor
            publish()
        } else {
            moveToChapter(chapterIndex - 1, atEnd = true)
        }
    }

    /**
     * 用当前 [anchor] 重新分页并发布。位置不变，页码重算。
     *
     * 章号从 [anchor] 反推而不是沿用 [chapterIndex]：归一化保证了 [anchor] 落在当前章内，
     * 两者一致；从锚点推导则让"锚点是唯一真相"这条在代码里也成立，[restore] 装进来的外部锚点
     * 不需要额外一步同步章号。
     */
    private fun relayout() {
        val p = paginator ?: return
        val vp = viewport ?: return
        val ty = typography ?: return

        val idx = index.chapterIndexOf(anchor, parsed.chapters)
        val range = chapterRange(idx)
        val fresh = p.paginate(parsed.blocks, range, vp, ty)

        if (isDegenerate(fresh) && !hasRenderableText(range)) {
            // 成因 1：这一章本身排不出任何一行（例如整章只有一张 ImageBlock）。重排救不了它，
            // 按"空章"处理：先往后找，找不到再往前找。两边都找不到就保持原状。
            if (!moveToChapter(idx + 1, atEnd = false)) moveToChapter(idx - 1, atEnd = true)
            return
        }

        chapterIndex = idx
        pages = fresh
        // 成因 2（视口瞬态）也走到这里：[publish] 会因 [currentPageIndex] 返回 null 而
        // 既不归一化也不 record，只把 page 置空等真实视口。
        publish()
    }

    /**
     * 从 [from] 开始沿一个方向找到第一个能排出内容的章并落在它上面。
     *
     * @param atEnd `true` 落在该章**最后一页**（往前翻页用），`false` 落在第一页。
     *   它同时决定跳过空章的方向——往前翻遇到空章要继续往前，不能反向。
     * @return 是否真的换到了一个能排出内容的章。`false` 有三种成因：没有更多章、
     *   剩下的全是空章、或视口当前是病态的（此时**不推进**，等真实视口到达后由
     *   [onLayoutChanged] 重新驱动）。
     */
    private fun moveToChapter(from: Int, atEnd: Boolean): Boolean {
        val p = paginator ?: return false
        val vp = viewport ?: return false
        val ty = typography ?: return false

        val step = if (atEnd) -1 else 1
        var idx = from
        while (idx in parsed.chapters.indices) {
            val range = chapterRange(idx)
            val candidate = p.paginate(parsed.blocks, range, vp, ty)
            if (isDegenerate(candidate)) {
                // 成因 2（视口瞬态）：内容是好的，换哪一章都排不出来，早退别白扫。
                //
                // **这一句实测无哨兵，而且是行为等价的**（变异 M8b：删掉它 12 条用例全绿）。
                // 原因是本循环在候选页退化时**从不提交任何状态**：走成因 2 早退返回 false，
                // 或走成因 1 一路扫到章表边界同样返回 false——两条路径的可观测结果完全相同，
                // 只差扫描的章数。留着它是为了表达"视口没准备好时不该假装在找空章"，
                // **不要把它当成一道防线**。
                //
                // 而 [relayout] 里同构的那一处分成因**是承重的**（变异 M8a：删掉它
                // `aDegenerateViewportDoesNotRecordAndDoesNotLoseThePosition` 立刻变红），
                // 因为那一处会决定"到底 publish 还是跳章"。两处形状相同、承重与否相反。
                if (hasRenderableText(range)) return false
                // 成因 1（空章）：继续往同一方向跳。
                idx += step
                continue
            }
            chapterIndex = idx
            pages = candidate
            anchor = if (atEnd) candidate.last().startAnchor else candidate.first().startAnchor
            publish()
            return true
        }
        return false
    }

    /**
     * 当前锚点所在页的下标；页面列表退化时返回 `null`。
     *
     * `null` 与 `0` 的区别是承重的：退化的单空页会让 `indexOfLast` 返回**貌似合法的 0**
     * （它的 `startAnchor` 是 `Anchor.START`，任何锚点都满足 `<=`），把它当成第 0 页就会把
     * 阅读位置归一化并 record 成 `Anchor(0, 0)`——静默退回全书开头。
     *
     * `coerceAtLeast(0)` 挡的是相反方向的 -1（见类 KDoc 的两个触发点），两者各挡一头，
     * 缺一不可。
     */
    private fun currentPageIndex(): Int? {
        if (isDegenerate(pages)) return null
        if (pages.isEmpty()) return null
        return pages.indexOfLast { it.startAnchor <= anchor }.coerceAtLeast(0)
    }

    private fun publish() {
        val pageIdx = currentPageIndex()
        if (pageIdx == null) {
            // 单空页/空列表：不代表任何位置。既不归一化 [anchor]，也不 record。
            // percent 仍按 [anchor] 算——它没被污染，进度条不该因为一次首帧 0×0 跳回 0%。
            _state.value = ReaderState(
                page = null,
                chapterTitle = parsed.chapters.getOrNull(chapterIndex)?.title.orEmpty(),
                pageInChapter = 0,
                pagesInChapter = 0,
                percent = index.percent(anchor),
            )
            return
        }

        anchor = pages[pageIdx].startAnchor
        val percent = index.percent(anchor)
        // 守卫 (2b)。与上面 pageIdx == null 的 (2a) 互相独立：那条挡退化页面列表，
        // 这条挡"还原之前到达的合法重排"。
        if (restored) progressRepo.record(bookId, anchor, percent)
        _state.value = ReaderState(
            page = pages[pageIdx],
            chapterTitle = parsed.chapters.getOrNull(chapterIndex)?.title.orEmpty(),
            pageInChapter = pageIdx + 1,
            pagesInChapter = pages.size,
            percent = percent,
        )
    }

    /**
     * 第 [chapterIndex] 章覆盖的块区间（闭区间）。
     *
     * 无章表时退化成"整本书是一章"。末端允许越过 `blocks.lastIndex`——`Paginator.paginate` 的
     * KDoc 明确鼓励传粗范围，它自己会先 clamp。
     */
    private fun chapterRange(chapterIndex: Int): IntRange {
        val start = parsed.chapters.getOrNull(chapterIndex)?.startBlock ?: 0
        val end = parsed.chapters.getOrNull(chapterIndex + 1)?.startBlock?.minus(1)
            ?: parsed.blocks.lastIndex
        return start..end
    }

    /** 单空页/空列表：`Paginator` 用它表示"排不出任何一行"，见类 KDoc。 */
    private fun isDegenerate(pages: List<Page>): Boolean =
        pages.isEmpty() || (pages.size == 1 && pages[0].lines.isEmpty())

    /**
     * 区间内是否存在能产出行的块。用来把"视口瞬态"与"内容退化"分开（见类 KDoc）。
     *
     * **先 clamp 再遍历，主要是为了不越界。** [chapterRange] 的末端来自章表
     * （`chapters[i + 1].startBlock - 1`），章表与块流不同步时它会超过 `blocks.lastIndex`——
     * 直接 `parsed.blocks[i]` 就是 `IndexOutOfBoundsException`。由
     * `aChapterTableThatOverrunsTheBlockListDoesNotCrash` 钉住（删掉 clamp 即变红）。
     *
     * clamp 之后循环体里的下标必然合法（IntRange 步长为 1、首尾都已收进 indices）。
     * 空 `blocks` 时 `lastIndex` 为 -1，区间自然为空。
     *
     * `Paginator.paginate` 的 KDoc 还给了第二个理由——逐个判 `in indices` 的代价是 O(range)
     * 而不是 O(blocks)，它实测 `Int.MIN_VALUE..Int.MAX_VALUE` 要 1.9 秒。**那条在这里没有复现过**：
     * 本类的区间末端受章表取值约束，构造不出那种量级。当作继承的理由，不是本处的实测结论。
     */
    private fun hasRenderableText(range: IntRange): Boolean {
        val first = range.first.coerceAtLeast(0)
        val last = range.last.coerceAtMost(parsed.blocks.lastIndex)
        for (i in first..last) {
            if (parsed.blocks[i].text.isNotEmpty()) return true
        }
        return false
    }
}
