package tech.illusion.inkspace.ui.picker

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.ScrollIndicator
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.VerticalDivider
import com.pico.spatial.ui.design.windows.BasicSheet
import com.pico.spatial.ui.foundation.haptic.controllerHapticFeedback
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import tech.illusion.inkspace.source.FileSource
import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.source.SourcePath
import tech.illusion.inkspace.source.StorageAccess

/**
 * 面向用户的字面量与 test tag，**集中一处**。
 *
 * 为什么不是 `R.string`：本轮是 MVP，还没有多语言需求，而把二十条中文散在 composable 里
 * 会让 instrumented 用例必须**复制**同一个串（复制之后两边就能各自漂移，
 * 这正是本项目反复吃过的那类缺陷）。等真要出英文版时，改的是这一个对象。
 *
 * ⚠️ **不要从 StoryPico 把 `R.string.*` 引用照搬过来**——那是另一个项目的资源 id，
 * 在本仓库里根本不存在（编译期就会红，但也别在这里试）。
 */
object BookPickerText {
    const val TITLE = "选择要导入的书"
    const val PERMISSION_TITLE = "还不能访问你的文件"
    const val PERMISSION_BODY = "InkSpace 需要「访问全部文件」的权限，才能列出你手机或头显里的书。" +
        "点下面的按钮去系统设置里打开它，回来后会自动重新检查。"
    const val PERMISSION_GO = "去系统设置授权"
    const val PERMISSION_RECHECK = "我已授予，重新检查"
    const val CONFIRM = "导入这本"
    const val DISMISS = "关闭"
    const val EMPTY_DIR = "这个目录里没有可导入的书。"
    const val EMPTY_DIR_ALL = "这个目录是空的。"
    const val SHOW_ALL_ON = "只看 TXT"
    const val SHOW_ALL_OFF = "显示所有文件"
    const val SIDEBAR_TITLE = "文件"

    /** 目录/选中态的行首标记。用字形而不是矢量图，理由见 [FileRow] 的 KDoc。 */
    const val MARK_DIRECTORY = "▸"
    const val MARK_SELECTED = "✓"

    /** 面包屑分隔符。 */
    const val SEPARATOR = "/"

    // ── test tag：instrumented 分派用例靠它们区分"渲染了哪一支" ──────────────
    const val TAG_PERMISSION_HINT = "picker-permission-hint"
    const val TAG_BROWSER = "picker-browser"
    const val TAG_FILE_LIST = "picker-file-list"
}

/**
 * 文件选择器。**形态照 StoryPico 的 `MediaPickerSheet`**（用户自己写的、他说测过没问题的那份），
 * 剪裁到 MVP 需要的部分。
 *
 * ## 照抄了什么
 *
 * - `BasicSheet` + 固定尺寸的 `Box` + `clip(RoundedCornerShape)` + `PicoTheme`；
 * - 「没权限就整块换成说明屏」这个分派（StoryPico 的 `NoPermissionHint`），
 *   以及 `ON_RESUME` 复检；
 * - 左栏分类 + `VerticalDivider` + 右栏（面包屑行 → `HorizontalDivider` → 列表 +
 *   `ScrollIndicator`）；
 * - 面包屑每段可点、点了截断到**含**那一段；最后一段加粗且不可点；
 * - 行与分类项的 `clip → spatialHoverEffect → controllerHapticFeedback → background →
 *   clickable → padding` 这个修饰符顺序（顺序会影响 hover 高亮的形状，照它）；
 * - 单选语义：再点一次取消，点别的替换（StoryPico 的 `maxCount == 1` 分支）。
 *
 * ## 剪裁了什么，以及为什么
 *
 * | 剪掉 | 理由 |
 * | --- | --- |
 * | 多选（`maxCount > 1`、`LinkedHashSet`、按钮上的 `(n)`） | **用户裁决只做单选。** 它顺带消掉"一批里第 3 本坏了怎么办"整类语义 |
 * | 图片/视频/音频分类（`DIRECTORY_PICTURES` 等） | 本应用只读书。左栏就三项，见 [defaultBookCategories] |
 * | `CloudDriveContent` / `CloudAssetContent` / `AttributionsDialog` | 网盘与公共素材不在 M2；`AlertDialog` 也就不需要了 |
 * | 局域网 / SMB 分类 | M6（`SmbFileSource`），见 `FileSource.copyTo` 的"M6 墓碑" |
 * | 上传/下载任务（`DownloadVM`、`CircularProgressIndicator`） | 没有远端源就没有传输态 |
 * | `Build.VERSION.SDK_INT >= R` 分支 | **依据是 `minSdk = 35`**（`app/build.gradle.kts`）。同 `StorageAccess` 的口径；⚠️ 谁把 minSdk 降到 30 以下必须回头看这一条 |
 * | 矢量图标（`ic_folder` / `ic_tick_circle`） | 本仓库没有这两个 drawable。用字形代替，见 [FileRow] |
 * | 文件大小/修改时间两列 | MVP 用不上，且长文件名在 720dp 宽里更需要空间 |
 *
 * ## ★ `backgroundMaterial` 被**去掉**了，这与计划相反，依据是读 6.0.0 的实现
 *
 * 计划的裁决是"照 StoryPico 写（`clip` 在 `backgroundMaterial` 之前）"，并把
 * `android-layout-and-reader-ui.md` §4 那条"`backgroundMaterial` 会破坏面板圆角"列为已知风险。
 * 实读 `design-6.0.0` 的 `windows/Sheets.kt` 之后**这个权衡不必做**：
 * `BasicSheet` 自己就把 `material = Material.Thick` 和 `cornerRadius`（默认
 * `RadiusExtraLarge`）交给了 `SpatialWindowProperties` ——磨砂与圆角**由窗口层提供**。
 * 在它里面再加一层 `Modifier.backgroundMaterial()` 是重复的，而那一层恰是 §4 认定会
 * 逃出圆角裁剪的写法。所以：**窗口层负责材质与圆角，内容层只用 Compose 绘制的底色**
 * （`PicoTheme.colorScheme` 的 token，会被正常裁圆）。
 *
 * StoryPico 那边加它是合理的（它跑在 **BOM 0.13.3** 上，那一版的 `BasicSheet` 未必自带材质）。
 * ⚠️ **哨兵状态：无。** 加上或去掉 `backgroundMaterial()` **不会让任何测试变红**——
 * 它不走 Compose 绘制，语义树里没有它。必须在头显上人工核对（见下方清单）。
 *
 * ## ⚠️ 哪些事只能人工验（不要用临时钩子把它们伪装成通过）
 *
 * `device-pipeline.md` §5：`pico-cli shell input tap` 对空间容器**一个事件都送不到**。所以：
 *
 * | 只能人工验 | 哨兵状态 |
 * | --- | --- |
 * | 射线真的点得到文件行 / 面包屑段 / 分类项 / 确认按钮 | **无** |
 * | sheet 的尺寸、圆角、磨砂观感 | **无** |
 * | `spatialHoverEffect` 与 `controllerHapticFeedback` 跟不跟手 | **无** |
 * | 长文件名的截断（[TextOverflow.Ellipsis] + `maxLines = 1`）在真机字体下好不好看 | **无** |
 * | ⚠️ `ON_RESUME` 在 `BasicSheet`（对话框、独立 window）下**到底触发不触发** | **无**，退路是 [BookPickerText.PERMISSION_RECHECK] 那个按钮 |
 * | [BookPickerText.MARK_DIRECTORY] / [BookPickerText.MARK_SELECTED] 两个字形在 PICO 的默认字体里有没有字 | **无** |
 *
 * instrumented 能覆盖的只有**分派**（哪一支被组合出来），见 `BookPickerDispatchTest`。
 *
 * @param fileSource 列目录用。**只用到 `list`**——读、复制、可读性探测都是导入器的事。
 * @param storageAccess 权限探测。生产传 `StorageAccess.real()`；用例传 `StorageAccess { … }`。
 * @param categories 左栏分类。生产用 [defaultBookCategories]，它与 `LocalFileSource` 的
 *   `roots` 必须用**同一批 rootId**（否则 `list` 会抛 `IllegalArgumentException`）。
 *   那份对应关系是接线期（Task 13）的事，不在本文件里写死。
 * @param onDismiss 关闭。
 * @param onPicked 用户确认了一个文件。**本 composable 不导入**——它只把 [SourcePath] 交出去，
 *   由调用方喂给 `BookImporter`。这条分层是 M2 定下的：选择器不认识导入流水线。
 */
@Composable
fun BookPickerSheet(
    fileSource: FileSource,
    storageAccess: StorageAccess,
    categories: List<PickerCategory>,
    onDismiss: () -> Unit,
    onPicked: (SourcePath) -> Unit,
) {
    val context = LocalContext.current
    val gate = remember(storageAccess) {
        PermissionGate(
            access = storageAccess,
            openSettings = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.fromParts("package", context.packageName, null),
                    )
                )
            },
        )
    }
    // gate.granted 不是 Compose 的可观察状态（PermissionGate 刻意不认识 Compose），
    // 所以这里镜像一份。每次 recheck 之后同步。
    var hasAccess by remember(gate) { mutableStateOf(gate.granted) }

    // 从系统设置回来时自动复检。⚠️ 这条在 BasicSheet（独立 window）下是否触发未在设备上验证，
    // 退路是说明屏上那个"我已授予，重新检查"按钮。见 PermissionGate 的 KDoc。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, gate) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) hasAccess = gate.recheck()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BasicSheet(
        onDismissRequest = onDismiss,
        // usePlatformDefaultWidth = false 是必须的：下面那个 Box 写死 720dp，
        // 平台默认宽会把它压回对话框宽度。照 StoryPico。
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .size(width = SHEET_WIDTH, height = SHEET_HEIGHT)
                // 圆角在这里再裁一次是为了内容层的底色（fillSecondary/fillTertiary）不越出
                // 窗口的圆角。窗口自己的圆角与磨砂由 BasicSheet 提供，见函数 KDoc 的 ★ 段。
                .clip(RoundedCornerShape(SHEET_CORNER))
        ) {
            PicoTheme {
                if (!hasAccess) {
                    NoPermissionHint(
                        onGoToSettings = { gate.requestGrant() },
                        onRecheck = { hasAccess = gate.recheck() },
                    )
                } else {
                    PickerBrowser(
                        fileSource = fileSource,
                        categories = categories,
                        onDismiss = onDismiss,
                        onPicked = onPicked,
                    )
                }
            }
        }
    }
}

/**
 * 生产用的三个分类，**照 spec §6**：`下载` / `文档` / `整机浏览`。
 *
 * 只给 rootId 与显示名，**不碰 `Environment`**——把 rootId 映射到真实目录是
 * `LocalFileSource` 的 `roots` 的事（接线期，Task 13）。这样本文件在纯 JVM 下也能被引用，
 * 而"这个 root 指向哪"是一处集中的接线决定而不是散在 UI 里的常量
 * （`LocalFileSource` 的 `roots` 参数 KDoc 已经写了这条）。
 *
 * spec 还列了「分隔 / `局域网`」，那是 M6。
 */
val defaultBookCategories: List<PickerCategory> = listOf(
    PickerCategory("下载", SourcePath(ROOT_DOWNLOADS)),
    PickerCategory("文档", SourcePath(ROOT_DOCUMENTS)),
    PickerCategory("整机浏览", SourcePath(ROOT_ALL)),
)

const val ROOT_DOWNLOADS = "downloads"
const val ROOT_DOCUMENTS = "documents"
const val ROOT_ALL = "all"

private val SHEET_WIDTH = 720.dp
private val SHEET_HEIGHT = 480.dp
private val SHEET_CORNER = 16.dp
private val SIDEBAR_WIDTH = 200.dp

/**
 * 权限说明屏。照 StoryPico 的 `NoPermissionHint`，**多一个**「我已授予，重新检查」按钮。
 *
 * 多那一个的理由见 [PermissionGate] 的 KDoc：`ON_RESUME` 在 `BasicSheet` 下是否触发属
 * "待确认的平台行为"，而这个按钮把它变成"用户可自救"。成本 5 行。
 */
@Composable
private fun NoPermissionHint(onGoToSettings: () -> Unit, onRecheck: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PicoTheme.colorScheme.fillSecondary)
            .testTag(BookPickerText.TAG_PERMISSION_HINT)
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = BookPickerText.PERMISSION_TITLE,
            style = PicoTheme.typography.titleLarge,
            color = PicoTheme.colorScheme.labelPrimary,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = BookPickerText.PERMISSION_BODY,
            style = PicoTheme.typography.bodyMediumMultiline,
            color = PicoTheme.colorScheme.labelSecondary,
        )
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onGoToSettings) { Text(BookPickerText.PERMISSION_GO) }
            Button(onClick = onRecheck) { Text(BookPickerText.PERMISSION_RECHECK) }
        }
    }
}

/**
 * 浏览器本体：左栏分类 + 右栏（面包屑 → 分隔线 → 列表）。
 *
 * **所有判定都在 [PickerState] 里**，本函数只做三件事：把 state 渲染出来、把点击转成
 * 一次 state 变换、在 [PickerState.currentDir] 变化时重新列目录。
 */
@Composable
private fun PickerBrowser(
    fileSource: FileSource,
    categories: List<PickerCategory>,
    onDismiss: () -> Unit,
    onPicked: (SourcePath) -> Unit,
) {
    var state by remember(categories) { mutableStateOf(PickerState(categories)) }
    var entries by remember { mutableStateOf(emptyList<SourceEntry>()) }

    // 列目录是 suspend I/O，所以它在这里而不在 PickerState 里。
    // ⚠️ key 必须是 currentDir 而不是 state：state 里任何一个字段变（例如选中项）都会
    // 触发一次重新列目录，那是白花的 I/O，而且会让列表在选中的瞬间闪一下。
    LaunchedEffect(state.currentDir) {
        entries = runCatching { fileSource.list(state.currentDir) }.getOrDefault(emptyList())
    }
    val visible = state.visibleEntries(entries)

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(PicoTheme.colorScheme.fillSecondary)
            .testTag(BookPickerText.TAG_BROWSER)
    ) {
        Column(
            modifier = Modifier
                .width(SIDEBAR_WIDTH)
                .fillMaxHeight()
                .background(PicoTheme.colorScheme.fillTertiary)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = BookPickerText.SIDEBAR_TITLE,
                style = PicoTheme.typography.titleLarge,
                color = PicoTheme.colorScheme.labelSecondary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            categories.forEachIndexed { index, category ->
                CategoryItem(
                    label = category.label,
                    selected = index == state.selectedIndex,
                    onClick = { state = state.selecteCategorySafely(index) },
                )
            }
            Spacer(Modifier.weight(1f))
            // 「显示所有文件」的出口。照计划 Step 2 最后一条：它是对 M1 那条
            // "扩展名错的真书只能先改名"代价的正面修补。
            CategoryItem(
                label = if (state.showAllFiles) BookPickerText.SHOW_ALL_ON else BookPickerText.SHOW_ALL_OFF,
                selected = state.showAllFiles,
                onClick = { state = state.withShowAllFiles(!state.showAllFiles) },
            )
        }

        VerticalDivider(modifier = Modifier.fillMaxHeight())

        Column(modifier = Modifier.weight(1f).fillMaxHeight().padding(horizontal = 12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).height(44.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    state.breadcrumb.forEachIndexed { index, crumb ->
                        if (index > 0) {
                            Text(
                                text = BookPickerText.SEPARATOR,
                                style = PicoTheme.typography.bodyMedium,
                                color = PicoTheme.colorScheme.labelTertiary,
                            )
                        }
                        val isLast = index == state.breadcrumb.lastIndex
                        Text(
                            text = crumb.label,
                            style = PicoTheme.typography.bodyMedium,
                            fontWeight = if (isLast) FontWeight.Bold else FontWeight.Normal,
                            color = if (isLast) {
                                PicoTheme.colorScheme.labelPrimary
                            } else {
                                PicoTheme.colorScheme.labelTertiary
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = if (isLast) {
                                Modifier.padding(horizontal = 6.dp)
                            } else {
                                Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .spatialHoverEffect()
                                    .controllerHapticFeedback()
                                    .clickable(
                                        indication = null,
                                        interactionSource = remember { MutableInteractionSource() },
                                    ) { state = state.tappedBreadcrumb(index) }
                                    .padding(horizontal = 6.dp)
                            },
                        )
                    }
                }

                // 确认按钮只在有选中时出现。守卫**同时**在 PickerState.confirm 里
                // （那一道有用例；这一道只是不画）。见 PickerState.confirm 的 KDoc。
                if (state.canConfirm) {
                    Button(onClick = { state.confirm(onPicked) }, modifier = Modifier.height(44.dp)) {
                        Text(BookPickerText.CONFIRM)
                    }
                }
                Button(onClick = onDismiss, modifier = Modifier.height(44.dp)) {
                    Text(BookPickerText.DISMISS)
                }
            }

            HorizontalDivider(modifier = Modifier.fillMaxWidth())

            if (visible.isEmpty()) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        // 两句不同的话：开着"显示所有文件"还空 ⇒ 目录真空；关着 ⇒ 可能只是没 TXT。
                        // ⚠️ 两者都**不是**"这个目录不可访问"。那第三态本轮做不到，理由见
                        // 本文件末尾的 KNOWN LIMITATION。
                        text = if (state.showAllFiles) {
                            BookPickerText.EMPTY_DIR_ALL
                        } else {
                            BookPickerText.EMPTY_DIR
                        },
                        style = PicoTheme.typography.bodyLarge,
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                }
            } else {
                val listState = rememberLazyListState()
                Box(modifier = Modifier.weight(1f).testTag(BookPickerText.TAG_FILE_LIST)) {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                        itemsIndexed(visible, key = { _, e -> e.name }) { index, entry ->
                            FileRow(
                                entry = entry,
                                isSelected = state.selected == entry.path,
                                onClick = { state = state.tapped(entry) },
                            )
                            if (index < visible.lastIndex) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            }
                        }
                    }
                    ScrollIndicator(state = listState)
                }
            }
        }
    }
}

/**
 * 换分类，但**不越界**。
 *
 * [PickerState] 的 `init` 对越界的 `selectedIndex` 是 `require`（构造期就炸），而这里的下标
 * 来自 `forEachIndexed`，结构上不可能越界。写成一个扩展只为了让"UI 侧不构造非法 state"
 * 这件事有个名字——真越界时宁可什么也不发生，也不要在选择器里崩掉。
 */
private fun PickerState.selecteCategorySafely(index: Int): PickerState =
    if (index in categories.indices) selectCategory(index) else this

/**
 * 左栏的一项。修饰符顺序照 StoryPico：`clip → spatialHoverEffect → controllerHapticFeedback →
 * background → clickable → padding`。
 *
 * ⚠️ 顺序不是风格：`clip` 在 `spatialHoverEffect` 之前，hover 高亮才是圆角的；
 * `background` 在 `clickable` 之前，点击热区才覆盖整块底色而不只是文字。
 * **哨兵状态：无**（这两条只能看出来）。
 */
@Composable
private fun CategoryItem(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .clip(RoundedCornerShape(8.dp))
            .spatialHoverEffect()
            .controllerHapticFeedback()
            .background(if (selected) PicoTheme.colorScheme.lightenHover else Color.Transparent)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClick,
            )
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = label,
            style = PicoTheme.typography.bodyLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = PicoTheme.colorScheme.labelPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 列表的一行。
 *
 * ### 为什么行首标记是**字形**而不是矢量图
 *
 * StoryPico 用 `R.drawable.ic_folder` / `ic_tick_circle`，本仓库**没有这两个 drawable**
 * （`app/src/main/res/drawable/` 里只有启动图标与一个 `sci_fi_box.xml`）。两个选择：
 * 现造两个 vector（要设计，且本轮没有设计输入），或者用字形。选字形。
 *
 * ⚠️ **代价与哨兵状态：无。** [BookPickerText.MARK_DIRECTORY] / [MARK_SELECTED] 两个码位在
 * PICO 默认字体里**有没有字**，纯 JVM 与 instrumented 都测不出来（缺字渲染成豆腐块，
 * 语义树里仍然是那个字符串）。人工核对清单里有这一条。
 */
@Composable
private fun FileRow(entry: SourceEntry, isSelected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .spatialHoverEffect()
            .controllerHapticFeedback()
            .fillMaxWidth()
            .height(46.dp)
            .background(if (isSelected) PicoTheme.colorScheme.lightenHover else Color.Transparent)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClick,
            )
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = when {
                isSelected -> BookPickerText.MARK_SELECTED
                entry.isDirectory -> BookPickerText.MARK_DIRECTORY
                else -> " "
            },
            style = PicoTheme.typography.bodyLarge,
            color = if (isSelected) {
                PicoTheme.colorScheme.labelPrimary
            } else {
                PicoTheme.colorScheme.labelTertiary
            },
            modifier = Modifier.width(20.dp),
        )
        Text(
            text = entry.name,
            style = PicoTheme.typography.bodyLarge,
            fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
            color = PicoTheme.colorScheme.labelPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

// ⚠️ KNOWN LIMITATION：「空目录」与「这个目录不可访问」在本轮**分不出来**。
//
// （这段刻意用行注释：Kotlin 的块注释会嵌套，KDoc 里写一个块注释起始符会让整个文件从那里
//   开始语法错——本项目已撞过一次。）
//
// 计划把它列为 Task 11 的已知风险：`/sdcard` 的"整机浏览"在 Scoped Storage 下即使有
// MANAGE_EXTERNAL_STORAGE 也有若干目录读不出来（`Android/data` 下别的应用的私有目录），
// 而"列不出来时必须显示『此目录不可访问』而不是空目录"——空目录会让用户以为书不在那儿。
//
// **本轮不做**，理由是它需要一次 `:source` 的**接口**变更而不是 UI 补丁：
//   - `LocalFileSource.list` 现在把 `listFiles() == null`（不存在 / 不是目录 / 读不了）与
//     `isEmpty()` 都映射成空列表，那是它 KDoc 里写明的决定（"面包屑里的目录可能在用户浏览
//     期间被删掉，那不是错误状态，是一个空目录"）。要分两态得改 `FileSource.list` 的返回类型。
//   - **不能靠在这里补一次 `canRead()` 判定**：`m2-preflight.md` §4 实测未授权时
//     `canRead()` 返回 `true`。那条路已经被证伪了。
//   - 而 `probeReadable` 对**目录**没有意义（POSIX 上 `FileInputStream(dir)` 恒抛 IOException,
//     于是每个目录都会被报成"不可访问"）。
//
// 代价被压到：不可访问的目录显示成"这个目录里没有可导入的书"。**用户看到的话是不精确的，
// 但不是假话。** 谁将来做它，改的是 `FileSource.list` 的契约（两态），不是本文件。
