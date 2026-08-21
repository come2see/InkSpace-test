package tech.illusion.inkspace.ui.picker

import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.source.SourcePath
import java.util.Locale

/**
 * 选择器左栏的一个分类。[root] 是它的根目录，[label] 是面包屑第一段显示的名字。
 *
 * `SourcePath.name` 在根上返回 `rootId`（一个接线用的标识符，例如 `"downloads"`），
 * 那不是给用户看的字。所以显示名单独一个字段，而不是从 [root] 推。
 */
data class PickerCategory(val label: String, val root: SourcePath)

/**
 * 面包屑的一段。[dir] 是点它之后要去的目录。
 *
 * 之所以是一个类而不是直接用 `SourcePath`：第一段的显示名是**分类标签**
 * （`下载`），不是 `rootId`。见 [PickerCategory]。
 */
data class PickerCrumb(val label: String, val dir: SourcePath)

/**
 * 文件选择器的**全部判定**。**不认识 Compose，也不认识 Android**，因此可以在纯 JVM 下
 * 确定性地测（`PickerStateTest`）。
 *
 * ## 为什么判定一条都不许留在 composable 里
 *
 * `device-pipeline.md` §5：**`pico-cli shell input tap` 对空间容器一个事件都送不到**
 * （点击前后两张截图 ImageChops 逐位相同）。也就是说"射线真的点得到那一行文件"这件事
 * **只能人工验收**。凡是留在 composable 里的判定，就只能靠人戴头显去发现它写错了——
 * 发现成本极高。所以面包屑推进/截断、单选语义、扩展名白名单、能不能确认，
 * 全部搬到这里，由纯 JVM 用例逐条钉住；`BookPickerSheet` 只做**渲染与分派**。
 *
 * ## 形态：不可变 + 纯变换，而不是可变持有者
 *
 * 每个"交互"都是一个返回**新** [PickerState] 的函数。理由有两条：
 *
 * 1. 可变持有者要么用 `mutableStateOf`（那就认识 Compose 了，违反上面那条），
 *    要么自己造一套通知机制（凭空多一层）。不可变值加 `remember { mutableStateOf(state) }`
 *    把"Compose 怎么观察它"整个留在 UI 侧。
 * 2. 用例可以直接比**整个** state 的相等性，不必逐字段断言。
 *
 * ## ★ 单选，而且是**用户裁决过的**单选
 *
 * StoryPico 的 `MediaPickerSheet` 支持 `maxCount > 1` 的多选（`LinkedHashSet` 保留勾选顺序）。
 * 本项目 MVP **只做单选**，这是用户的明确裁决，不是简化偷懒。它顺带消掉了整整一类语义问题：
 * "一批里第 3 本坏了怎么办"、"导入顺序是不是勾选顺序"、"部分成功怎么展示"。
 * 因此本类**没有** `maxCount`、**没有**集合、**没有**顺序概念——[selected] 是一个可空的
 * [SourcePath]。
 *
 * ⚠️ **谁将来要加多选，不要把 [selected] 改成 `Set`就完事**：那会同时把上面那三个语义问题
 * 一起请回来，而它们各自需要 UI 上的答案（失败卡、部分成功、重试）。先看
 * `docs/superpowers/plans/2026-08-21-inkspace-m2-import-loop.md` 的 Task 5（`ImportQueue`）。
 *
 * ## 目录内容不在本类里
 *
 * 列目录是 `suspend` 的 I/O（`FileSource.list`），本类是纯值。所以"这个目录里有什么"由
 * 调用方读进来、当参数传给 [visibleEntries]。本类只负责**过滤**（白名单 + 目录永远可见）。
 *
 * @param categories 左栏分类，**至少一项**（`init` 里 `require`）。
 * @param selectedIndex 当前分类在 [categories] 里的下标。
 * @param segments 当前分类根目录**之下**的路径段。空 ⇒ 停在分类根上。
 *   ⚠️ 它是**相对于分类根**的，不是 `SourcePath.segments` 的全量拷贝——分类根自己也可能带
 *   segments（例如"整机浏览"指向 `/sdcard` 的某个子目录）。[currentDir] 负责把两段拼起来。
 * @param selected 当前选中的**文件**（目录永远进不来，见 [tapped]）。`null` ⇒ 没选。
 * @param showAllFiles 「显示所有文件」开关。默认关。见 [visibleEntries] 的 KDoc。
 * @param whitelist 候选扩展名（**小写、不含点**）。默认只有 `txt`。
 */
data class PickerState(
    val categories: List<PickerCategory>,
    val selectedIndex: Int = 0,
    val segments: List<String> = emptyList(),
    val selected: SourcePath? = null,
    val showAllFiles: Boolean = false,
    val whitelist: Set<String> = DEFAULT_WHITELIST,
) {

    init {
        require(categories.isNotEmpty()) { "选择器至少要有一个分类，否则 currentDir 无从谈起" }
        require(selectedIndex in categories.indices) {
            "selectedIndex=$selectedIndex 越界，categories.size=${categories.size}"
        }
    }

    /** 当前分类。 */
    val category: PickerCategory get() = categories[selectedIndex]

    /** 当前目录：分类根 + [segments]。 */
    val currentDir: SourcePath
        get() = segments.fold(category.root) { acc, segment -> acc.child(segment) }

    /**
     * 面包屑，**完整序列**。第一段是分类标签，其后每段一个 [segments] 元素。
     *
     * `SourcePath` 的 KDoc 写过「第 n 层面包屑 = `segments.take(n)`」，这里就是它的实现，
     * 只是第一段的显示名换成了分类标签。
     */
    val breadcrumb: List<PickerCrumb>
        get() {
            val crumbs = mutableListOf(PickerCrumb(category.label, category.root))
            var dir = category.root
            for (segment in segments) {
                dir = dir.child(segment)
                crumbs += PickerCrumb(segment, dir)
            }
            return crumbs
        }

    /** 有没有东西可以确认导入。UI 用它决定"确认"按钮出不出现。 */
    val canConfirm: Boolean get() = selected != null

    /**
     * 换分类。**面包屑必须重置到那个分类的根**，否则会串成两段
     * （在"下载/小说"里切到"文档"，面包屑变成"文档/小说"，而那个目录根本不存在）。
     *
     * 选中项**不清**：见 [tapped] 的 KDoc 末段。
     */
    fun selectCategory(index: Int): PickerState =
        copy(selectedIndex = index, segments = emptyList())

    /**
     * 点面包屑的第 [index] 段：截断到**含**那一段。
     *
     * ★ `take(index + 1)` 而不是 `take(index)`：面包屑第 0 段是分类根（[segments] 为空），
     * 所以第 `index` 段对应 `segments.take(index)`。这是 off-by-one 的经典位置，
     * 由 `tappingABreadcrumbSegmentTruncatesToThatSegmentInclusive` 钉住。
     *
     * 点最后一段（当前目录）是无操作，这是**期望行为**：用户点当前位置不该有反应。
     * 越界下标同样无操作而不是抛——面包屑是渲染出来的，越界只可能来自代码错误，
     * 而在选择器里崩掉比少一次导航糟得多。
     */
    fun tappedBreadcrumb(index: Int): PickerState =
        if (index < 0 || index > segments.size) this
        else copy(segments = segments.take(index))

    /**
     * 点列表里的一项。
     *
     * - **目录** ⇒ 推进一层面包屑，**不进选中**。目录不是书，永远选不了
     *   （`directoriesCanNeverBeSelected`）。
     * - **文件** ⇒ 单选语义：点已选的那个 ⇒ 取消；点另一个 ⇒ **替换**（不是追加）。
     *   这一条逐字照 StoryPico 的 `maxCount == 1` 分支
     *   （`if (file in next) next.clear() else { next.clear(); next.add(file) }`）。
     *
     * ⚠️ 跨目录/跨分类导航**不清选中项**，这也是照 StoryPico
     * （它的 `selectedFiles` 不按 `currentDir` 重新 `remember`）。代价是：用户在"下载"里选了
     * 一本、逛到"文档"，"确认"按钮仍然亮着、导入的是"下载"里那本。这是**明知接受**的——
     * 反过来（一导航就清空）会让"我明明选了"变成"按钮突然消失"，那更让人困惑。
     * 由 `theSelectionSurvivesNavigatingAcrossDirectoriesAndCategories` 钉住。
     */
    fun tapped(entry: SourceEntry): PickerState = when {
        entry.isDirectory -> copy(segments = segments + entry.name)
        selected == entry.path -> copy(selected = null)
        else -> copy(selected = entry.path)
    }

    /** 「显示所有文件」开关。 */
    fun withShowAllFiles(show: Boolean): PickerState = copy(showAllFiles = show)

    /**
     * 从一层目录内容里筛出该展示的项。**顺序不动**——`FileSource.list` 返回的就是最终顺序
     * （它的契约：「返回的顺序是最终顺序（实现已排好），调用方不要再排一次」）。
     *
     * ### ★ 扩展名白名单与 `sniff` 的分工（写下来，否则会各自漂移）
     *
     * M1 的 `DevShelfScreen`（Task 13 已删）的 KDoc 写过一次这条分工，本类**继承并加强**它
     * ——那份论证随文件消失，所以下面这三条现在是它唯一的落点：
     *
     * - **白名单只决定"列出哪些候选"**，图的是别让用户在一堆 `.apk` / `.zip` / `.so` 里找书。
     *   代价是"扩展名是错的真书"（`三国演义.dat`）默认**看不见**。
     * - **"这是不是一本书"的判定归 `sniff`**，它在 `BookImporter` 的第 ③ 步跑。所以反过来那一半
     *   ——`.txt` 扩展名的**假**文本（改名的二进制）——**会**被挡住，并给出分类过的原因
     *   （`BookRejection`）。
     * - **M2 相对 M1 的加强**：M1 是"按扩展名筛完就直接开"，M2 是"筛完 → 导入时逐个 `sniff`"，
     *   于是 `sniff` 的调用点从 1 个变成 2 个（`BookImporter` 与 `AppNavigator.open`），
     *   **两处都走 `BookRejection`**。
     * - **给用户一个出口**：[showAllFiles] 打开后白名单不再生效，`三国演义.dat` 就看得见、
     *   可以交给 `sniff` 判。**这是对 M1 那条"只能先改名"代价的正面修补。**
     *
     * 目录**永远**出现，与白名单无关——否则用户没法走到子目录里去。
     *
     * 扩展名口径：`substringAfterLast('.')` + `lowercase(Locale.ROOT)`。
     * ⚠️ `Locale.ROOT` 是承重的：土耳其语 locale 下 `"TXT".lowercase()` 得到 `"tıt"`
     * （点上无 i），于是 `A.TXT` 在土耳其语设备上会**消失**。本项目在
     * `book-core` 的平台口径用例里已经吃过一次同族的教训。
     */
    fun visibleEntries(all: List<SourceEntry>): List<SourceEntry> =
        all.filter { it.isDirectory || showAllFiles || extensionOf(it.name) in whitelist }

    /**
     * 确认导入。**没选东西时是无操作**，[onConfirm] 一次都不调。
     *
     * 守卫留在这里而不是"UI 不画那个按钮"：后者是渲染决定，会被任何一次布局重构悄悄拿掉，
     * 而这里的守卫有用例（`confirmingWithNothingSelectedIsANoOp`）。两道都要。
     */
    fun confirm(onConfirm: (SourcePath) -> Unit) {
        val path = selected ?: return
        onConfirm(path)
    }

    private fun extensionOf(name: String): String =
        name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    companion object {
        /**
         * MVP 的候选扩展名。**只有 `txt`**，因为 `TxtParser` 是当前唯一的解析器。
         *
         * ⚠️ 加 `epub` / `pdf` 的时机是**解析器落地那一刻**，不是更早：白名单里出现一个没有
         * 解析器认的扩展名，用户就能选中它、导入、然后拿到"格式不支持"——那是**我们自己
         * 摆上去让他踩的**。M4 加 EPUB 时同时改这里与 `BookImporter` 的 `parsers`。
         */
        val DEFAULT_WHITELIST: Set<String> = setOf("txt")
    }
}
