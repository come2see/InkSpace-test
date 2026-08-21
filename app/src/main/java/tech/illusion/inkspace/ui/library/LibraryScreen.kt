package tech.illusion.inkspace.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.LinearProgressIndicator
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.R as SpatialDesignR
import com.pico.spatial.ui.design.ScrollIndicator
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.menu.Menu
import com.pico.spatial.ui.design.menu.MenuItem
import com.pico.spatial.ui.design.windows.AlertDialog
import com.pico.spatial.ui.foundation.haptic.controllerHapticFeedback
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import tech.illusion.inkspace.data.BookRepository
import tech.illusion.inkspace.data.LibraryItem
import tech.illusion.inkspace.data.LibrarySort

/**
 * 书库页面向用户的字面量与 test tag，**集中一处**。形状照 `BookPickerText`（同样的理由：
 * 把中文散在 composable 里会让 instrumented 用例**复制**同一个串，复制之后两边就能各自漂移）。
 *
 * ## ★ test tag 存在的理由：断言必须钉在**标识符**上，不能钉在字面文案上
 *
 * Task 12 之前，`AppRootWiringInstrumentedTest` 的分支哨兵写的是
 * `onNodeWithText("书架（开发版）").assertDoesNotExist()`。Task 13 把那个占位页整体删掉之后，
 * 那条断言会**平凡通过** —— 页面不在了，那句话当然不存在。这就是"绿而空"：
 * 断言还在、还是绿的，而它守的东西已经没了。
 *
 * ⇒ 每一支分支各有一个**正向锚点**（`assertExists` 一个 tag），另一支的否定断言才有意义。
 * tag 是生产常量，改文案不会让哨兵失效；删掉那一支渲染会让**正向**那条立刻变红。
 */
object LibraryText {
    const val TITLE = "书库"
    const val IMPORT = "导入"

    /** 空态引导语。只在**一本书都没有、也没有失败项**时出现，见 [LibraryScreenState.Empty]。 */
    const val EMPTY = "还没有书。用导入按钮从设备里选一个 TXT 文件。"

    /** ★ 全部导入失败时的引导语。**不能**是空态那句，见 [libraryScreenState] 的 KDoc。 */
    const val ALL_FAILED = "这次导入的文件都没能加进书库，原因见下面各条。"

    /**
     * 卡片右上角那颗菜单按钮的无障碍描述。**不是**画在屏幕上的字。
     *
     * ## ⚠️ 撤回记录：这里曾经是一个字形常量 `MORE = "…"`
     *
     * 原先的论证是"仓库里没有任何矢量图标资源，SpatialUI 的 `Icon` 需要一个 painter，我们没有"，
     * 于是取 U+2026 HORIZONTAL ELLIPSIS 画一个假图标（还论证了为什么不用三个 ASCII 句点、
     * 为什么不用 U+22EF）。**那个前提是错的**：SpatialUI 自己带了 22 个图标，就在
     * `design-6.0.0.aar` 的 `res/drawable/` 下，其中 `ic_sui_badge_ellipsis` 正是官方省略号。
     * AAR 里**没有 `public.txt`** ⇒ 资源默认全部公开可引用。
     *
     * 所以字形方案整个撤回，改用官方图标。**别让下一个人以为字形是刻意选择** ——
     * 它是"以为没有图标"的将就。同一份 drawable 清单里还有 `ic_sui_back_arrow_left`，
     * 是阅读页那个文字 `‹` 的官方对应物（不在本轮范围内）。
     */
    const val MORE_DESC = "更多操作"

    /** 菜单里的那一项。 */
    const val DELETE = "删除"

    /** 失败卡菜单里的那一项。与书籍那一支**用词不同**，理由见 [deleteConfirmMessage]。 */
    const val REMOVE_FAILURE = "移除这条记录"

    // ── test tag ──────────────────────────────────────────────────────────────
    /** 书库页整体。分支哨兵的正向锚点。 */
    const val TAG_ROOT = "library-root"

    /** 「导入」按钮。 */
    const val TAG_IMPORT = "library-import"

    /** 封面墙（有内容时才存在）。空态/加载态下**不存在**，所以它也是一个正向锚点。 */
    const val TAG_GRID = "library-grid"

    /** 二次确认框。 */
    const val TAG_CONFIRM = "library-delete-confirm"

    /** 确认框里那颗真正执行删除的按钮。 */
    const val TAG_CONFIRM_DELETE = "library-delete-confirm-yes"
}

/**
 * 占位封面的配色表。
 *
 * ## 为什么是自定义的一组色，而不是 `PicoTheme.colorScheme` 的 token
 *
 * 主题 token 是**语义**色（`labelPrimary` / `fillSecondary` …），它们刻意互相接近 ——
 * 那正是设计系统要的。但封面墙需要的恰好相反：六格要**互相分得开**，用户才能靠颜色在一屏
 * 里认出某本书。拿语义 token 凑六格会得到六块差不多的灰。
 *
 * 取值沿 `InkPaper` 那条"纸质静默"的基调（spec §7.2）：低饱和、中低明度，配白字。
 * **不叠 `Modifier.backgroundMaterial()`** —— §7.2 有一条真机推翻的记录：它不走 Compose 绘制、
 * 由合成器按节点的**矩形边界**渲染、**没有 shape 参数**，所以会把圆角吃掉（阅读页栽过一次）。
 * 卡片要圆角，所以封面块用 `background(color)` + `clip(RoundedCornerShape)` 自己画。
 *
 * ⚠️ 长度必须等于 [COVER_PALETTE_SIZE]（[coverPaletteIndex] 用它取模），由
 * `theCoverPaletteHasExactlyAsManyColoursAsTheIndexRange` 钉住 —— 那条用例的期望值是
 * 字面量 `6`，**不是** `COVER_PALETTE_SIZE`，否则两边引用同一个常量、鉴别力为零。
 */
private val CoverPalette: List<Color> = listOf(
    Color(0xFF6E7B5E), // 苔绿
    Color(0xFF8A6A52), // 陶土
    Color(0xFF4F6272), // 石青
    Color(0xFF7C5C6E), // 干玫瑰
    Color(0xFF8A7A46), // 亚麻黄
    Color(0xFF5E6B78), // 靛灰
)

private val CARD_CORNER = 12.dp
private val COVER_CORNER = 10.dp
private val CARD_WIDTH = 168.dp
/** `…` 菜单按钮的边长（视觉尺寸 == 热区）。40dp 是**判断值**，理由见 [MoreMenu] 的 KDoc。 */
private val MENU_BUTTON = 40.dp

/** 封面块的宽高比。2:3 是纸书封面的常见比例，一屏能排下更多列。 */
private const val COVER_ASPECT = 2f / 3f

/**
 * 书库页：**`LazyVerticalGrid` 封面墙**（spec §7.5）。
 *
 * ```text
 * ┌────────────────────────────────────────────────┐
 * │ 书库                                    [导入] │
 * │ ────────────────────────────────────────────── │
 * │ ┌──────┐  ┌──────┐  ┌──────┐  ┌──────┐        │
 * │ │ 失败 │  │  三 …│  │  红 …│  │  D  …│        │  ← 失败卡在前
 * │ │  卡  │  │      │  │      │  │      │        │
 * │ └──────┘  │      │  │      │  │      │        │
 * │           └──────┘  └──────┘  └──────┘        │
 * │            三体      红楼梦     Dune           │
 * │            刘慈欣    曹雪芹                    │
 * │            ▁▁▃ 37%   ▁▁▁▁▁ 4%                 │
 * └────────────────────────────────────────────────┘
 * ```
 *
 * ## 本轮做了什么、明确没做什么
 *
 * **做**：封面墙、占位封面（[coverPlaceholder]）、进度（[progressDisplay]）、
 * 每张卡的 `…` 菜单与删除、**失败卡也能删**。
 *
 * **没做**（保持 MVP 范围，不是漏了）：搜书 UI、排序 UI、分组筛选、重试按钮、骨架屏、
 * 多选批删。`BookRepository.library` 的 `sort` / `query` 两个参数**已经**支持排序与搜索，
 * `delete` 也**已经**收一个集合，缺的只是驱动它们的控件。
 *
 * ## 三分：哪些能自动验、哪些只能人工验
 *
 * `pico-cli shell input tap` 对空间容器**一个事件都送不到**（实测），所以：
 *
 * | 层 | 覆盖什么 |
 * | --- | --- |
 * | **纯 JVM**（重心） | 空态/有书/有错误的判定、书名排序键、进度的文本**与条长同源**、占位封面的取字与配色（含代理对与 `Int.MIN_VALUE` 两个坑）、确认状态机与两支文案。全在 [libraryScreenState] / [LibraryTitleOrder] / [progressDisplay] / [coverPlaceholder] / [DeleteFlow] / [deleteConfirmMessage] 里 |
 * | **instrumented** | 分派逻辑（点某一格会调到谁）。见 `LibraryDispatchInstrumentedTest`。⚠️ 它验的是**分派**，不是真机空间输入链路 |
 * | **只能人工验** | 射线真的点得到卡片和那颗 `…`；`Menu` 弹层的落位；`…` 看起来像不像按钮；配色好不好看；字号/行距/留白的观感。**哨兵状态：无** |
 *
 * 本 composable 刻意**不含任何判定**：它接一个已经判好的 [LibraryScreenState]。
 * 每加一个 `if`，就有一格从上面第一行掉到第三行去。
 *
 * ## ⚠️ 这块面板的底色仍是**窗口容器自己的** `Material.Regular`
 *
 * `AndroidManifest` 里 `pico.spatial.windowcontainer.materialbackground = 1`，而本页面
 * 从未画过背景 —— 真机截图里"整块灰、四角圆"就是这么来的，不是我们画了灰色。阅读页已经
 * 改成自己画 `LocalInkPaper.background`（`ReaderChrome` 的 KDoc 记了因果），书库页**本轮
 * 不动**：磨砂底 + 六色封面块看起来是自洽的，而改它会连带要重定 `PicoTheme` 那些 token
 * 在纸底上的对比度。⚠️ **哨兵状态：无**（背景是绘制，语义树里没有它）。
 *
 * @param state 由 [libraryScreenState] 从 `BookRepository.library()` 的一次发射算出来。
 * @param onOpenBook 参数是 [LibraryItem.Book]（**带 `percent`**）而不是 `BookEntity`：
 *   调用方要的是"用户点了哪一格"，而格的身份包含它显示的进度。
 * @param onImport 点「导入」。**没有默认值**，理由同 `BookRepository.titleOrder`：
 *   给它一个 `{}` 默认值，接线时漏传就是一个"按钮点了没反应"的静默失败，
 *   而**没有任何断言会红**（本页面在没有选择器的用例里照样渲染得出来）。
 *   ⚠️ 本 composable **不弹选择器、不认识 `BookPickerSheet`** —— 它只报告"用户想导入"。
 * @param onDelete 用户已经**二次确认**过要删的那一项。同样**没有默认值**，理由更硬：
 *   删除是不可逆的，一个 `{}` 默认值意味着"确认框弹了、点了删除、什么也没发生"，
 *   而用户会以为删掉了。⚠️ 传进来的时候确认已经做完了 —— 本 composable 负责问，
 *   调用方负责删，别在调用方再问一次。
 */
@Composable
fun LibraryScreen(
    state: LibraryScreenState,
    onOpenBook: (LibraryItem.Book) -> Unit,
    onImport: () -> Unit,
    onDelete: (DeleteTarget) -> Unit,
    opening: String? = null,
    error: String? = null,
    modifier: Modifier = Modifier,
) {
    // 二次确认的那一格。形状照 PickerState：不可变值 + `flow = flow.xxx()`。
    var flow by remember { mutableStateOf(DeleteFlow()) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag(LibraryText.TAG_ROOT)
            .padding(horizontal = 48.dp, vertical = 32.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = LibraryText.TITLE,
                color = PicoTheme.colorScheme.labelPrimary,
                style = PicoTheme.typography.titleLarge,
            )
            Button(
                onClick = onImport,
                modifier = Modifier.testTag(LibraryText.TAG_IMPORT),
            ) { Text(text = LibraryText.IMPORT) }
        }
        Spacer(modifier = Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(16.dp))

        if (opening != null) {
            Note("正在打开《$opening》…")
        }
        if (error != null) {
            // ⚠️ 用 labelPrimary 而不是 labelSecondary：打开失败是要用户读的一句话。
            Note(error, secondary = false)
        }

        when (state) {
            // 还没收到第一次发射。**刻意什么都不画** —— 见 LibraryScreenState.Loading 的 KDoc：
            // 画空态引导屏会在每次进页面时闪一句假话。
            LibraryScreenState.Loading -> Unit

            LibraryScreenState.Empty -> Note(LibraryText.EMPTY)

            is LibraryScreenState.Content -> {
                // ★ 全部导入失败时的引导语。**不能**是"还没有书，去导入一本吧" ——
                // 那会让一屏错误变成一个看起来完全正常的空态页。见 libraryScreenState 的 KDoc。
                if (state.allImportsFailed) {
                    Note(LibraryText.ALL_FAILED, secondary = false)
                }
                // ★ 滚动条。用户原话：书库页要加滚动条。
                //
                // 网格本身一直能滚，但头显上**没有任何滚动提示** —— 用户既看不出"下面还有书"，
                // 也没有可抓的把手。`ScrollIndicator` 是 SpatialUI 内置件
                // （design 6.0.0 的 ScrollIndicator.kt，`LazyGridState` 那个重载在第 352 行）。
                //
                // ⚠️ 两个由签名决定的**硬约束**，不是风格选择：
                // 1. 它是 `BoxScope` 的扩展函数 ⇒ 网格**必须**套在一个 `Box` 里，否则不可调用。
                // 2. 状态要**外提**成 `rememberLazyGridState()` 并同时交给网格和指示器 ——
                //    两边拿的必须是同一个实例，否则指示器读的是一个永不滚动的状态。
                //
                // `weight(1f)` 让这个 Box 正好是滚动视口：指示器默认 `alignment = CenterEnd`，
                // 贴的是 Box 的右缘，Box 高度不等于视口时把手位置就会飘。
                // 写法照用户那份参照实现里给网格用的那处（StoryPico MediaPickerSheet.kt:1130，
                // `ScrollIndicator(state = gridState)`）。
                val gridState = rememberLazyGridState()
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    LazyVerticalGrid(
                        // Adaptive 而不是 Fixed：面板宽度在空间里是用户可调的（窗口可拉伸），
                        // 固定列数会在窄面板上把卡片压成一条。
                        columns = GridCells.Adaptive(minSize = CARD_WIDTH),
                        modifier = Modifier.fillMaxSize().testTag(LibraryText.TAG_GRID),
                        state = gridState,
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        // 失败项在前：错误要用户动手，排在下面等于藏起来。
                        items(state.failures, key = { it.failure.sourcePath }) { item ->
                            FailureCard(
                                item = item,
                                onAskDelete = { flow = flow.asked(deleteTargetOf(item)) },
                            )
                        }
                        items(state.books, key = { it.book.id }) { row ->
                            BookCard(
                                row = row,
                                onOpen = { onOpenBook(row) },
                                onAskDelete = { flow = flow.asked(deleteTargetOf(row)) },
                            )
                        }
                    }
                    ScrollIndicator(state = gridState)
                }
            }
        }
    }

    // 二次确认。删除不可逆 ⇒ 必须问一次（spec §3.5）。
    flow.pending?.let { target ->
        DeleteConfirmDialog(
            target = target,
            onCancel = { flow = flow.dismissed() },
            onConfirm = {
                // 取出并清空，见 DeleteFlow.confirmed 的 KDoc（第二下点击拿不到目标）。
                val (next, confirmed) = flow.confirmed()
                flow = next
                confirmed?.let(onDelete)
            },
        )
    }
}

/**
 * 收 `Flow` 的那一层。`initial = null` 是承重的 —— 见 [LibraryScreenState.Loading]。
 *
 * ### ⚠️ 进度**必须**这样收，不能改成一次性 `suspend` 读
 *
 * `AppNavigator.back()` 是"先清状态、后 flush"，所以书库页重组时上一本的 flush 还没落盘。
 * 一次性读拿到的必然是**上一个 flush 周期（10 秒）**的旧百分比，症状是"读了 5 分钟退回书库，
 * 进度显示 5 分钟前的位置"——**看起来像进度没保存**。完整论证见
 * `BookDao.libraryByRecentlyRead` 的 KDoc；`[0.30, 0.42]` 三段时序由
 * `theProgressPercentReadByTheLibraryIsAFlowSoItUpdatesAfterTheFlushLands` 钉住。
 *
 * ### 删除之后**不需要**任何刷新
 *
 * `delete` 动的是 `books` / `progress` / `import_failures` 三张表，而
 * `libraryByRecentlyRead` JOIN 了前两张、`allAsFlow` 观察第三张 ⇒ Room 的
 * `InvalidationTracker` 会让这个 `Flow` 自己再发一次，卡片就消失了。这条与"导入之后卡片
 * 自己出现"是同一个机制（见 `AppRoot` 的 KDoc："没有任何一步是刷新"）。
 *
 * ### ⚠️ [LibraryTitleOrder] 的注入点**不在这里**（Task 12 的 KDoc 说反了，Task 13 实测更正）
 *
 * 早先这段写的是"`titleOrder` 在这里显式注入 —— 漏掉它是编译错误"。**不成立**：`titleOrder`
 * 是 `BookRepository` 的**构造参数**，不是 `library()` 的参数，所以本函数拿到的
 * [repository] 早就带着它了。真正的注入点是 `AppGraph` 构造 `BookRepository` 的那一行。
 * "漏掉是编译错误"这条性质本身是对的，只是它作用在 `AppGraph` 上，不在本文件。
 */
@Composable
fun LibraryScreen(
    repository: BookRepository,
    onOpenBook: (LibraryItem.Book) -> Unit,
    onImport: () -> Unit,
    onDelete: (DeleteTarget) -> Unit,
    sort: LibrarySort = LibrarySort.RECENTLY_READ,
    opening: String? = null,
    error: String? = null,
    modifier: Modifier = Modifier,
) {
    val items by remember(repository, sort) { repository.library(sort) }
        .collectAsState(initial = null)
    LibraryScreen(
        state = libraryScreenState(items),
        onOpenBook = onOpenBook,
        onImport = onImport,
        onDelete = onDelete,
        opening = opening,
        error = error,
        modifier = modifier,
    )
}

/**
 * 一格：占位封面 + 书名 + 作者 + 进度 + 右上角的 `…`。
 *
 * 修饰符顺序照 `BookPickerSheet` / StoryPico 的 `MediaPickerSheet`（都在 PICO 真机上验过）：
 * `clip → spatialHoverEffect → controllerHapticFeedback → background → clickable → padding`。
 * 顺序不是风格问题 —— `clip` 在 `spatialHoverEffect` **之前**，hover 的高光才会被圆角裁住；
 * `clickable` 在 `padding` 之前，padding 那一圈才不会变成可点区。
 *
 * `indication = null`：hover 高光由 `spatialHoverEffect` 给，再叠一层 ripple 会双重反馈。
 *
 * ⚠️ **`…` 那颗按钮必须在整格 `clickable` 的外面**（这里靠 `Box` 里的层叠实现），
 * 否则点菜单会**同时**打开这本书。这一条只能人工验 —— 哨兵状态：无。
 */
@Composable
private fun BookCard(
    row: LibraryItem.Book,
    onOpen: () -> Unit,
    onAskDelete: () -> Unit,
) {
    val cover = coverPlaceholder(row.book)
    val author = authorLabel(row.book.author)
    val progress = progressDisplay(row.percent)

    Box {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(CARD_CORNER))
                .spatialHoverEffect()
                .controllerHapticFeedback()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = onOpen,
                )
                .padding(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(COVER_ASPECT)
                    // clip 在 background 之前：颜色块要被圆角裁住。**不叠 backgroundMaterial**，
                    // 它没有 shape 参数、按矩形边界渲染，会把这个圆角吃掉。见 CoverPalette 的 KDoc。
                    .clip(RoundedCornerShape(COVER_CORNER))
                    .background(CoverPalette[cover.paletteIndex]),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = cover.glyph,
                    color = Color.White,
                    style = PicoTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                // ★ displayTitle 而不是 filePath 的文件名 —— 后者是内容哈希，见它的 KDoc。
                text = displayTitle(row.book),
                color = PicoTheme.colorScheme.labelPrimary,
                style = PicoTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (author != null) {
                Text(
                    text = author,
                    color = PicoTheme.colorScheme.labelSecondary,
                    style = PicoTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // progress == null ⇒ 从未记录过进度，这一格**不画** —— 与 "0%" 是两件事，
            // 见 progressDisplay 的 KDoc。
            if (progress != null) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = progress.label,
                    color = PicoTheme.colorScheme.labelTertiary,
                    style = PicoTheme.typography.bodyMedium,
                )
            }
        }
        MoreMenu(
            itemLabel = LibraryText.DELETE,
            onSelect = onAskDelete,
            modifier = Modifier.align(Alignment.TopEnd),
        )
    }
}

/**
 * 一格导入失败。
 *
 * 上屏的是 `failure.reason`（面向用户的中文一句话）；`reasonClass` **不上屏**
 * ——它是给统计与重试策略比较用的，见 `ImportFailureEntity` 的 KDoc。
 *
 * 本轮**没有重试按钮**（MVP 范围外）。但**有移除**：Task 12 之前这张卡一旦出现就一直挂着，
 * 用户没有任何办法清掉它 —— 用户原话里"也没有删除"这句话对错误卡同样成立。
 *
 * 整格**不可点**（点它没有目的地），所以这里没有 `clickable`；唯一的交互是右上角那颗 `…`。
 */
@Composable
private fun FailureCard(item: LibraryItem.Failure, onAskDelete: () -> Unit) {
    Box {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(CARD_CORNER))
                .background(PicoTheme.colorScheme.fillTertiary)
                .padding(12.dp),
        ) {
            Text(
                text = item.failure.fileName,
                color = PicoTheme.colorScheme.labelPrimary,
                style = PicoTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = item.failure.reason,
                color = PicoTheme.colorScheme.labelSecondary,
                style = PicoTheme.typography.bodyMedium,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        MoreMenu(
            itemLabel = LibraryText.REMOVE_FAILURE,
            onSelect = onAskDelete,
            modifier = Modifier.align(Alignment.TopEnd),
        )
    }
}

/**
 * 那颗 `…` 与它弹出的菜单。
 *
 * ## ★ 用 `Menu` + `MenuItem`，**已在 sources jar 里核实**
 *
 * 派发要求核实"SpatialUI 6.0.0 有没有 `DropdownMenu` 之类的"。核实结果（读
 * `~/.gradle/caches/.../com.pico.spatial.ui/design/6.0.0/…/design-6.0.0-sources.jar`）：
 *
 * - **没有** `DropdownMenu` 这个名字。
 * - **有** `com.pico.spatial.ui.design.menu.Menu` 与 `.MenuItem`（`menu/Menu.kt`、
 *   `menu/MenuItem.kt`），另有 `SubMenu`、`BasicMenuItem`、`rememberMenuPositionProvider`。
 *   `Menu` 的 KDoc 第一句逐字写着 "A dropdown menu is a compact way of displaying multiple
 *   choices. It appears upon interaction with an element (such as an icon or button)" ——
 *   它就是这里要的东西，名字不叫 DropdownMenu 而已。
 * - `Menu` 走 `SpatialDialogAsPopup`，`SpatialWindowProperties(cornerRadius = …,
 *   material = Material.Thick, layerType = LayerType.Level22)` ⇒ **它自己是一个独立空间窗口，
 *   圆角与材质由窗口给**。所以这里不需要（也不应该）自己画底色或圆角 —— 与 `BasicSheet`
 *   同一个形状（Task 11 核实过 `BasicSheet` 自带材质与圆角）。
 * - `MenuItem` 内部**已经**串了 `.spatialHoverEffect().controllerHapticFeedback(
 *   interactionSource = interactionSource)`（读它的源码确认）⇒ 菜单项的手感由组件给，
 *   这里再叠一层是双重反馈。**那颗 `…` 按钮**要自己叠，因为它是我们画的。
 * - `Menu` 的定位由 `rememberMenuPositionProvider()` 默认给（`alignStart` + `below`），
 *   而它"用父布局的位置定位自己"，所以这个 `Box` 就是锚点。⚠️ 落位在真机上对不对
 *   **只能人工验** —— 哨兵状态：无。
 *
 * 备选方案（`AlertDialog` / `BasicSheet` / `IconButton` 三件套拼一个）**没有采用**：
 * 一项菜单开一个模态对话框，会让"删除"变成两层对话框（菜单 + 确认），交互变重。
 *
 * ## ★ 改用 `IconButton` + 官方图标（原先是自排 `Box` + `…` 字形）
 *
 * 用户提了两条：`…` **不在按钮中间**、而且**颜色太浅看不出是按钮**。两条都由这次替换解决，
 * 而**都不是**靠加魔法数字 offset。
 *
 * ### 「不在中间」的真正原因：`contentAlignment = Center` 没错，错的是被居中的东西
 *
 * 原代码已经有 `contentAlignment = Alignment.Center`，所以偏移不来自对齐。`…`（U+2026）是
 * **基线对齐的标点**：字形本身贴在基线附近、字符盒上方留白远多于下方。`Text` 被居中的是
 * **整个字符盒**（含那段留白），于是墨迹的视觉重心落在盒子中心**偏下**、看起来盒子偏上。
 * 给 offset 只是拿一个判断值去抵一个字体度量值，换个字体就错。
 *
 * **换成 vector 之后这个问题从根上消失**：`ic_sui_badge_ellipsis` 的 viewBox 是 16×4，
 * 三个 r=1.5 的圆点圆心在 (2,2)/(8,2)/(14,2) —— 墨迹**就是** viewBox 的几何中心，
 * 居中 viewBox 等于居中墨迹。**所以这里没有、也不该有任何补偿 offset。**
 *
 * ### 尺寸：不会被拉伸，但也别指望它是正方形
 *
 * 图标原生 16dp×4dp（4:1 的扁条），按钮是正方形。**拉伸不是风险** —— `Icon` 内部走
 * `.paint(painter, contentScale = ContentScale.Fit)`（Icon.kt 已核实），`Fit` 保比例，
 * 圆点不会被压成椭圆。而且 `BasicButton` 把内容放进一个
 * `Row(horizontalArrangement = spacedBy(gap, CenterHorizontally), verticalAlignment = CenterVertically)`，
 * `BasicIconButton` 再套一层 `Box(propagateMinConstraints = true)`；该 Box 自身没有尺寸修饰符，
 * 从 Row 拿到的 min 约束是 0，**所以图标按 intrinsic 16×4 渲染并被 Row 双向居中**，
 * 不需要显式 size、也不需要 padding 去抵消约束传播。
 *
 * ### 颜色与"看起来像不像按钮"：直接吃 `IconButton` 的默认配色
 *
 * `labelSecondary` 是 `LabelUltradarkAlpha`（0xCC000000，八成不透明的黑）；这颗按钮压在
 * **深色封面**（`CoverPalette` 全是中深饱和色）的右上角，黑上压黑 ⇒ 用户说的"太浅/看不见"
 * 其实是"低对比"。换成 `labelPrimary`（0xFF000000，纯黑）**只会更黑**，方向是错的。
 *
 * `IconButtonDefaults.iconButtonColors()` 默认给的是
 * `containerColor = fillPrimary`（`FillDarkerAlpha` = 0xFF282828，不透明深灰）+
 * `contentColor = labelPrimaryLight`（`SubWhite100` = 纯白）。这**同时**解决两条：
 * - **有底**了 —— 一颗实心深灰圆片，明确是可点的（同一封面上的书名字形也是白的，风格一致）；
 * - **白色图标压深灰底**，对比度不再取决于底下是哪一格封面配色。
 *
 * 而且 `tint` 不用显式传：`BasicButton` 里 `ProvideContentColor(contentColor)` 已把
 * `LocalContentColor` 设成 `labelPrimaryLight`，而 `Icon` 的 `tint` 默认就是
 * `LocalContentColor.current`。图标 xml 里的 `fillColor="#ffffff"` 是占位，一定会被 tint 覆盖。
 *
 * ### 为什么现在改回 `IconButton`（当初弃用它的理由已失效）
 *
 * 当初的理由是"内容槽期待 `Icon`，而我们没有图标资源；塞 `Text` 会按图标尺寸算内边距、字被压"。
 * **有了真图标，那个理由整个消失。** 换回内置件还顺带拿到：`.spatialHoverEffect(enabled)` +
 * `.controllerHapticFeedback(interactionSource)`（Button.kt 的 `BasicButton` 里已核实自带，
 * 所以这里**不再手工串**，手工串会变双重反馈）、`semantics { role = Role.Button }`、
 * 以及按 `shape` 走的 `graphicsLayer` 裁剪（不必再自己 `clip` 在 hover 之前排序）。
 * `spatial-ui-design-style` 要求优先内置件，这次是真能用了。
 *
 * ### 热区 40dp 是**判断值**，不是测量值
 *
 * 原来是 32dp。spec 里那句「手柄命中热区 ≥ 56dp」在 **§4.4**，说的是**选区拖拽手柄**
 * （字符级选择的抗抖），**不是所有按钮的通用下限** —— 别把它当全局规则引。
 * 这里取 40dp：对齐 `IconButtonDefaults.Small` 的 minHeight（设计系统自己认可的一档），
 * 又不至于像 `Regular` 的 56dp 那样在 168dp 宽的卡片角上吃掉近三分之一 ——
 * 卡片**自己**是可点的（点开书），菜单热区越大就越容易抢掉"打开这本书"的点击。
 * 视觉尺寸与热区在这里**故意相等**：一个看不见的超大热区反而让用户猜不到边界在哪。
 *
 * ⚠️ 40dp 够不够、白图标压深灰圆片在真机上够不够醒目、以及"现在它看起来像不像一颗按钮"，
 * **全都只能人工验**。哨兵状态：无。
 */
@Composable
private fun MoreMenu(
    itemLabel: String,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        IconButton(
            onClick = { open = true },
            // 正方形热区 + 正圆。hover / haptic / 裁剪都由 IconButton 自带，见 KDoc。
            size = IconButtonDefaults.iconButtonSize(MENU_BUTTON),
            shape = RoundedCornerShape(MENU_BUTTON / 2),
        ) {
            Icon(
                // ★ 官方省略号图标。nonTransitiveRClass=true（gradle.properties）⇒ 必须走
                // **库自己的** R 类；用 app 的 R 会编译不过。
                painter = painterResource(SpatialDesignR.drawable.ic_sui_badge_ellipsis),
                contentDescription = LibraryText.MORE_DESC,
                // tint 不传：LocalContentColor 已由 BasicButton 设成 labelPrimaryLight。
            )
        }
        if (open) {
            Menu(onDismissRequest = { open = false }) {
                MenuItem(
                    title = { Text(text = itemLabel) },
                    onClick = {
                        // 先关菜单再上报：菜单是独立 window，留着它会挡在确认框前面。
                        open = false
                        onSelect()
                    },
                )
            }
        }
    }
}

/**
 * 二次确认。**删除不可逆 ⇒ 必须问一次**（spec §3.5，用户明确点名的验收条件）。
 *
 * 用 SpatialUI 的 `AlertDialog`（`windows/AlertDialog.kt`，签名已核实：
 * `AlertDialog(modifier, cornerRadius, properties, onDismissRequest, icon, title, content,
 * buttons, orientation, padding, followViewpoints)`）。它内部走 `BasicAlertDialog` →
 * `SpatialDialogDelegate`，`SpatialWindowProperties(material = Material.Thick, isModal = true,
 * priority = WindowPriority.P0, isCenterInContainer = true)` ⇒ **模态、居中、自带材质与圆角**，
 * 所以这里同样不自己画底色。
 *
 * 文案不在这里拼，在 [deleteConfirmMessage] 里 —— 那是纯 JVM 可测的，所以文案的承重内容
 * （后果、"原文件不会被动"、以及"不再提卸载"这条撤回）都是**可执行**断言，不是散文。
 *
 * ⚠️ 两颗按钮的**顺序**：取消在左、删除在右。这是 PICO 的习惯（确认动作在右），
 * 但**没有哨兵**，也没在真机上比对过原生对话框 —— 哨兵状态：无。
 *
 * ⚠️ 删除那颗的**红色在真机上够不够醒目、白字压红底对比度够不够**同样**只能人工验** ——
 * 哨兵状态：无。这里能证明的只有"取的是语义 token 而不是硬编码色"，那是代码层的事实；
 * "看上去像不像危险操作"不是。
 */
@Composable
private fun DeleteConfirmDialog(
    target: DeleteTarget,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        modifier = Modifier.testTag(LibraryText.TAG_CONFIRM),
        onDismissRequest = onCancel,
        title = {
            Text(
                text = deleteConfirmTitle(target),
                style = PicoTheme.typography.titleLarge,
                color = PicoTheme.colorScheme.labelPrimary,
            )
        },
        content = {
            Text(
                text = deleteConfirmMessage(target),
                style = PicoTheme.typography.bodyMediumMultiline,
                color = PicoTheme.colorScheme.labelSecondary,
            )
        },
        buttons = {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onCancel) { Text(text = DeleteText.CANCEL) }
                Button(
                    onClick = onConfirm,
                    modifier = Modifier.testTag(LibraryText.TAG_CONFIRM_DELETE),
                    // ★ 危险色。用户看到实机效果后要求"删除按钮变成红色"。
                    //
                    // 用 PicoTheme 的**语义 token** `colorScheme.error` 而不是 Color.Red：
                    // `error` 在 `defaultColorScheme` / `vibrantColorScheme` 里取
                    // `ColorTokens.Default.SubRed100`（0xFFFF4D4D），而在 `systemColorScheme`
                    // 里取 `R.color.pd_color_sub_red_100` —— 也就是说它跟着系统主题走。
                    // 硬编码 Color.Red 在夜间主题下不会跟着变（已在 design-6.0.0-sources.jar 的
                    // ColorScheme.kt / tokens/ColorTokens.kt 里核实）。
                    //
                    // 只覆盖 containerColor：`ButtonColors.copy` 用 `takeOrElse`，所以
                    // contentColor 保持默认的 labelPrimaryLight（SubWhite100）—— 白字压红底，
                    // 正是设计系统给"实心按钮"的那一对。
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PicoTheme.colorScheme.error,
                    ),
                ) { Text(text = DeleteText.CONFIRM) }
            }
        },
    )
}

@Composable
private fun Note(text: String, secondary: Boolean = true) {
    Column(verticalArrangement = Arrangement.Top) {
        Text(
            text = text,
            color = if (secondary) {
                PicoTheme.colorScheme.labelSecondary
            } else {
                PicoTheme.colorScheme.labelPrimary
            },
            style = PicoTheme.typography.bodyLarge,
        )
        Spacer(modifier = Modifier.height(12.dp))
    }
}

/**
 * 配色表长度必须与 [COVER_PALETTE_SIZE] 一致。**内部可见，只为让那条用例能看到它**
 * —— 配色表本身是 `private`（绘制细节），但"它有几格"是一条判定层的不变量。
 */
internal val coverPaletteSizeForTest: Int get() = CoverPalette.size
