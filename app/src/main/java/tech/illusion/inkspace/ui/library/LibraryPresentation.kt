package tech.illusion.inkspace.ui.library

import tech.illusion.inkspace.data.BookEntity
import tech.illusion.inkspace.data.LibraryItem
import kotlin.math.roundToInt

/**
 * 书库页要画哪一种屏。**这是一个纯函数的判定，不是 composable 里的一串 `if`** ——
 * 理由见 [libraryScreenState]。
 */
sealed interface LibraryScreenState {

    /**
     * 还没从 `Flow` 收到第一次发射。
     *
     * **不是多余的一态。** `collectAsState(initial = emptyList())` 的第一帧是空列表，
     * 于是每次进书库都会先闪一下"还没有书，去导入一本吧"的引导屏，再被真实列表替掉。
     * 用 `null` 表示"还没收到"、映射到本态，那一帧显示的是空白而不是一句假话。
     */
    data object Loading : LibraryScreenState

    /** 库里一本书都没有、**也没有失败项**。这是唯一可以显示"去导入一本吧"引导屏的情形。 */
    data object Empty : LibraryScreenState

    /**
     * 有东西要列。[failures] 与 [books] 分开，**不是**一个混合列表 —— 见 [libraryScreenState]
     * 里"空态吃掉错误"那一段：混在一起时调用方几乎一定会写
     * `items.filterIsInstance<Book>().isEmpty()` 去判空态，而那正是要防的 bug。
     *
     * [failures] 在 [books] **之前**渲染（`BookRepository.library` 也是这个顺序）：
     * 错误需要用户动手，排在下面等于藏起来。
     */
    data class Content(
        val failures: List<LibraryItem.Failure>,
        val books: List<LibraryItem.Book>,
    ) : LibraryScreenState {

        /**
         * ★ **一本没导进来、全是失败项。** 引导语必须说"都失败了"，不能说"还没有书"。
         *
         * 这是本文件存在的头号理由。见 [libraryScreenState]。
         */
        val allImportsFailed: Boolean get() = books.isEmpty() && failures.isNotEmpty()
    }
}

/**
 * ★ 把 `BookRepository.library()` 的一次发射判定成"这一屏画什么"。
 *
 * ## 为什么这是一个可测的纯函数，而不是 composable 里的 `if`
 *
 * `pico-cli shell input tap` 对空间容器**一个事件都送不到**（实测），所以书库页的点击交互
 * **无法自动化**。能自动验的只剩"给定这批数据，该画哪一屏" —— 而那恰恰是下面这个 bug
 * 唯一的藏身处。把判定留在 composable 里，等于把它交给人工验收。
 *
 * ## 它防的具体 bug：**空态吃掉错误**
 *
 * 审查列为风险第 4 条。自然的写法是：
 *
 * ```kotlin
 * val books = items.filterIsInstance<LibraryItem.Book>()
 * if (books.isEmpty()) { EmptyGuide(); return }   // ← bug
 * ```
 *
 * 于是**全部导入失败**时（0 本书 + N 条失败）用户看到的是"还没有书，去导入一本吧" ——
 * 一个**看起来完全正常的空态页**。没有崩、没有红字、没有任何异样，而"错误可见"这条验收标准
 * 被直接否定了。用户会以为自己没点到导入按钮，再导一次，再"成功"地看到空态。
 *
 * ⇒ 空态的判据是 **`items` 整体为空**（失败项也在这个列表里，见 `LibraryItem`），
 * 不是"书为空"。由 `zeroBooksWithFailuresIsNotTheEmptyState` 钉住。
 *
 * @param items `null` = 还没收到 `Flow` 的第一次发射（⇒ [LibraryScreenState.Loading]）。
 *   **不要**把它折叠成 `emptyList()`，那会让空态引导屏在每次进页面时闪一帧。
 */
fun libraryScreenState(items: List<LibraryItem>?): LibraryScreenState {
    if (items == null) return LibraryScreenState.Loading
    // ⚠️ 判据是**整个列表**为空，不是 books 为空。见本函数 KDoc。
    if (items.isEmpty()) return LibraryScreenState.Empty
    return LibraryScreenState.Content(
        failures = items.filterIsInstance<LibraryItem.Failure>(),
        books = items.filterIsInstance<LibraryItem.Book>(),
    )
}

/** 书名为空且源路径也给不出名字时的兜底显示名。 */
const val UntitledBook: String = "未命名"

/**
 * ★ 卡片上显示的书名。**这是"十六进制书名"那条缺口的修法所在。**
 *
 * ## 缺口回顾（Task 4 实测，不是推测）
 *
 * 导入的副本按**内容哈希**定名（`<bookId>.txt`，见 `BookImporter`），而
 * `openFailureMessage` 取的是 `file.nameWithoutExtension` ⇒ 用户看到
 * "无法打开《3a5f…64 位十六进制…》：这个文件里没有可读的文字"。
 * Task 4 已用一条断言钉住了当时的现状并注明"修法在展示层"。
 *
 * ## 修法：展示名的**唯一来源**是 [BookEntity.title]，展示层往下游传它
 *
 * `title` 是 `parseMeta` 在**源文件**上取的（TXT 上等于源文件的 `nameWithoutExtension`），
 * 所以它是用户认得的那个名字。书库页拿着它：
 *
 * 1. 列表上显示它；
 * 2. 打开时把它作为 `displayTitle` 传给 `AppNavigator.open` ⇒ "正在打开《…》"与
 *    "无法打开《…》"两处都不再漏哈希。
 *
 * ## ⚠️ 兜底**绝对不能**回落到 [BookEntity.filePath]
 *
 * 那正是哈希名本身 —— 兜底回落到它等于把刚修掉的 bug 又请回来，只是换了个触发条件
 * （从"打开失败"变成"书名恰好是空的"）。所以顺序是
 * `title` → [BookEntity.addedAtSourcePath] 的文件名 → [UntitledBook]，
 * **`filePath` 一次都不出现**。由 `aBlankTitleFallsBackToTheSourceNameNeverToTheHashedCopy`
 * 钉住（那条用例的 `filePath` 里放了一个假哈希，回落到它就会红）。
 *
 * `title` 是非空 `String`，但它来自 `parseMeta`，而"源文件名去掉扩展名"可以是空串
 * （`.txt` 这种文件名）。所以 `isBlank` 的分支是**可达**的，不是防御性代码。
 */
fun displayTitle(book: BookEntity): String {
    val title = book.title.trim()
    if (title.isNotEmpty()) return title
    val fromSource = book.addedAtSourcePath
        ?.substringAfterLast('/')
        ?.substringBeforeLast('.')
        ?.trim()
        .orEmpty()
    // ⚠️ 这里**没有** filePath 那一档，那是承重的。见本函数 KDoc。
    return fromSource.ifEmpty { UntitledBook }
}

/** 作者行。空白等同于没有作者 —— `parseMeta` 在 TXT 上给的是 `null`，但空串也要当没有。 */
fun authorLabel(author: String?): String? = author?.trim()?.ifEmpty { null }

/**
 * 进度百分比的显示文本。`null` 表示**不显示** —— 与 `"0%"` 是两件事。
 *
 * `LibraryRow.percent` 的 `null` = 从未记录过进度，`0f` = 记录过、停在开头
 * （SQL 侧刻意没写 `IFNULL(percent, 0)`，见 `LibraryRow` 的 KDoc）。把 `null` 也画成
 * "0%" 就把这个区分抹掉了：没读过的书和读了又退回开头的书长得一样。
 *
 * ## 为什么是 `roundToInt` 而不是 `floor`
 *
 * `floor` 在 `Float` 上会**少报一格**。实测：`0.29f` 的实际值是 `0.28999999165534973`，
 * `* 100 = 28.999999…`，`floor` 得 **28** ⇒ 界面显示 28% 而进度真是 29%。
 * `roundToInt` 得 29。由 `roundingNeverUndershootsBecauseFloatIsNotExact` 钉住这个绝对值。
 *
 * ## 但 100% 要单独兜：**只有真的读完才显示 100%**
 *
 * `roundToInt` 会把 `0.995f` 及以上都进到 100，于是没读完的书显示"100%"，
 * 而"读完了"是用户会据此做决定的信息（要不要删、要不要接着读）。所以 `< 1f` 一律封顶 99。
 * 由 `almostFinishedNeverClaimsOneHundredPercent` 钉住。
 *
 * 越界值（`< 0` / `> 1`）先夹住：`percent` 是别处算的，这里不该因为上游一次算错而显示
 * "-3%" 或 "137%"。
 */
fun progressLabel(percent: Float?): String? = progressDisplay(percent)?.label

/**
 * 卡片上的进度：**一句文本 + 一条细条的填充比例**。`null` = 这一格不画。
 *
 * ## ★ 为什么两者必须由**同一个整数**推出来
 *
 * 卡片上同时有百分比文本和进度条，它们说的是同一件事。分开算就一定会漂移，而最刺眼的漂移
 * 正好在 100% 那个边界：[progressLabel] 已经把 `< 1f` 一律封顶 99（"只有真的读完才显示
 * 100%"，见它的 KDoc），若进度条直接吃 `percent`，`0.999f` 会画出一条**满**的条子配一句
 * "99%" —— 用户看到的是"条满了但没读完"，一个没有任何报错的自相矛盾。
 *
 * ⇒ [fraction] **由 [label] 的那个整数除以 100 得到**，不是由 `percent` 直接得到。
 * 由 `theBarIsDrivenByTheSameWholeNumberTheLabelShows` 钉住（那条用例的期望值是字面量
 * `0.99f`，不是 `whole / 100f` —— 两边都引用同一个表达式的断言鉴别力为零）。
 *
 * ## 为什么是细条而不是 spec §7.5 写的"进度环"
 *
 * spec 写的是"卡片显示封面、书名、作者、**进度环**"。本轮改成**卡片底边的一条细条**，
 * 理由三条：
 *
 * ⚠️ 上面那句刻意用顿号而不是斜杠。一个斜杠紧跟两个星号会拼出**块注释的起始符**，而
 * **Kotlin 的块注释会嵌套** —— 于是整个文件从那里起语法错（`Syntax error: Unclosed
 * comment`）。本文件已经踩过一次，改这段说明时又踩了第二次（说明里写出那两个字符本身
 * 就会重现它）。所以：KDoc 里凡是"A、B"要接粗体记号的地方，一律用顿号，
 * **也不要在注释里写出那个起始符本身**。
 *
 * 1. **尺寸账**：封面墙一格宽约 [CARD_WIDTH]（168dp）。一个在射线距离上读得出来的环至少要
 *    32dp 直径，那会盖掉封面区的一角；一条 4dp 高的细条只吃掉卡片底部 4dp，不与封面争地方。
 * 2. **精确值已经由文本承担**：环和文本并列时，环只是把同一个数再说一遍。把环换成条之后，
 *    "大概读到哪"由条的长度给（一眼可比多本书），"到底多少"由文本给，两者不重复。
 * 3. **SpatialUI 有现成件**：`LinearProgressIndicator(progress: () -> Float, …)` 与
 *    `CircularProgressIndicator` 都在 `design-6.0.0-sources.jar` 里（已核实），所以这不是
 *    "环做不出来"，是选择。用内置件而不是自己画一个，符合 `spatial-ui-design-style` 的
 *    "优先用内置组件"。
 *
 * ⚠️ 这条是与 spec §7.5 的**明确偏离**，记在这里而不是悄悄改。谁认为环更好，改这一处 +
 * `BookCard` 里那一行即可，判定层不用动（[fraction] 对环一样够用）。
 */
data class ProgressDisplay(
    /** 形如 `"37%"`。 */
    val label: String,
    /** `0f..1f`。**从 [label] 的整数换算而来**，见类 KDoc。 */
    val fraction: Float,
)

/**
 * 见 [ProgressDisplay]。`null` 表示**不显示** —— 与 `"0%"` 是两件事。
 *
 * `LibraryRow.percent` 的 `null` = 从未记录过进度，`0f` = 记录过、停在开头
 * （SQL 侧刻意没写 `IFNULL(percent, 0)`，见 `LibraryRow` 的 KDoc）。把 `null` 也画成
 * "0%" 就把这个区分抹掉了：没读过的书和读了又退回开头的书长得一样。
 *
 * ## 为什么是 `roundToInt` 而不是 `floor`
 *
 * `floor` 在 `Float` 上会**少报一格**。实测：`0.29f` 的实际值是 `0.28999999165534973`，
 * `* 100 = 28.999999…`，`floor` 得 **28** ⇒ 界面显示 28% 而进度真是 29%。
 * `roundToInt` 得 29。由 `roundingNeverUndershootsBecauseFloatIsNotExact` 钉住这个绝对值。
 *
 * ⚠️ 本项目实测过的一个坑：钉绝对值**也不一定够** —— 夹具用 `0.29f` 时 `0.29f * 100` 在
 * `Float` 上恰好舍入成 `29.0f`，于是"改成 `floor`"这个变异在某些写法下红不了。那条用例
 * 现在的夹具是特意选过的，别随手换数。
 *
 * ## 但 100% 要单独兜：**只有真的读完才显示 100%**
 *
 * `roundToInt` 会把 `0.995f` 及以上都进到 100，于是没读完的书显示"100%"，
 * 而"读完了"是用户会据此做决定的信息（要不要删、要不要接着读）。所以 `< 1f` 一律封顶 99。
 * 由 `almostFinishedNeverClaimsOneHundredPercent` 钉住。
 *
 * 越界值（`< 0` / `> 1`）先夹住：`percent` 是别处算的，这里不该因为上游一次算错而显示
 * "-3%" 或 "137%"。
 */
fun progressDisplay(percent: Float?): ProgressDisplay? {
    if (percent == null) return null
    val clamped = percent.coerceIn(0f, 1f)
    val whole = if (clamped >= 1f) 100 else (clamped * 100).roundToInt().coerceAtMost(99)
    // ⚠️ fraction 从 whole 来，**不是**从 clamped 来。见 ProgressDisplay 的 KDoc。
    return ProgressDisplay(label = "$whole%", fraction = whole / 100f)
}
