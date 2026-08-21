package tech.illusion.inkspace.ui.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import tech.illusion.inkspace.data.BookRepository
import tech.illusion.inkspace.data.LibraryItem
import tech.illusion.inkspace.data.LibrarySort

/**
 * 书库页（**MVP 最小形态**）。
 *
 * ## 明确不做的（不是漏了）
 *
 * 封面墙 / 占位封面、搜书 UI、排序 UI、分组、批量操作、重试按钮。MVP 的目标是
 * "导入 TXT → 能读 → 进度保存"拿给同事试用，列表 + 点开 + 显示进度就够了。
 * `BookRepository.library` 的 `sort` / `query` 两个参数**已经**支持排序与搜索，
 * 缺的只是驱动它们的控件 —— 那是后续任务，不是这里的缺陷。
 *
 * ## 三分：哪些能自动验、哪些只能人工验
 *
 * `pico-cli shell input tap` 对空间容器**一个事件都送不到**（实测），所以：
 *
 * | 层 | 覆盖什么 |
 * | --- | --- |
 * | **纯 JVM**（重心） | 空态/有书/有错误的判定、书名排序键、百分比换算与格式、书名与作者的回退。全部在 [libraryScreenState] / [LibraryTitleOrder] / [progressLabel] / [displayTitle] / [authorLabel] 里，本文件只是把它们画出来 |
 * | **instrumented** | 分派逻辑（点某一行会调到谁）。见 `LibraryDispatchInstrumentedTest` |
 * | **只能人工验** | 射线真的点得到卡片；字号、行距、留白的观感。**哨兵状态：无** |
 *
 * 本 composable 刻意**不含任何判定**：它接一个已经判好的 [LibraryScreenState]。
 * 每加一个 `if`，就有一格从上面第一行掉到第三行去。
 *
 * @param state 由 [libraryScreenState] 从 `BookRepository.library()` 的一次发射算出来。
 * @param onOpenBook 参数是 [LibraryItem.Book]（**带 `percent`**）而不是 `BookEntity`：
 *   调用方要的是"用户点了哪一行"，而行的身份包含它显示的进度。
 */
@Composable
fun LibraryScreen(
    state: LibraryScreenState,
    onOpenBook: (LibraryItem.Book) -> Unit,
    opening: String? = null,
    error: String? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp)) {
        Text(
            text = "书库",
            color = PicoTheme.colorScheme.labelPrimary,
            style = PicoTheme.typography.titleLarge,
        )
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

            LibraryScreenState.Empty -> Note(
                "还没有书。用导入按钮从设备里选一个 TXT 文件。",
            )

            is LibraryScreenState.Content -> {
                // ★ 全部导入失败时的引导语。**不能**是"还没有书，去导入一本吧" ——
                // 那会让一屏错误变成一个看起来完全正常的空态页。见 libraryScreenState 的 KDoc。
                if (state.allImportsFailed) {
                    Note("这次导入的文件都没能加进书库，原因见下面各条。", secondary = false)
                }
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    // 失败项在前：错误要用户动手，排在下面等于藏起来。
                    items(state.failures, key = { it.failure.sourcePath }) { FailureRow(it) }
                    items(state.books, key = { it.book.id }) { row ->
                        BookRow(row = row, onOpen = { onOpenBook(row) })
                    }
                }
            }
        }
    }
}

/**
 * 收 `Flow` 的那一层。`initial = null` 是承重的 —— 见 [LibraryScreenState.Loading]。
 *
 * ### ⚠️ 进度**必须**这样收，不能改成一次性 `suspend` 读
 *
 * `AppNavigator.back()` 是"先清状态、后 flush"，所以书库页重组时上一本的 flush 还没落盘。
 * 一次性读拿到的必然是**上一个 flush 周期（10 秒）**的旧百分比，症状是"读了 5 分钟退回书库，
 * 进度环显示 5 分钟前的位置"——**看起来像进度没保存**。完整论证见
 * `BookDao.libraryByRecentlyRead` 的 KDoc；`[0.30, 0.42]` 三段时序由
 * `theProgressPercentReadByTheLibraryIsAFlowSoItUpdatesAfterTheFlushLands` 钉住。
 *
 * ### [LibraryTitleOrder] 在这里显式注入
 *
 * `BookRepository` 的 `titleOrder` **没有默认值**（Task 12 删掉了），所以漏掉它是编译错误。
 * 这就是那个"应用侧注入"的落点。
 */
@Composable
fun LibraryScreen(
    repository: BookRepository,
    onOpenBook: (LibraryItem.Book) -> Unit,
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
        opening = opening,
        error = error,
        modifier = modifier,
    )
}

/**
 * 一本书。**显示名走 [displayTitle]**，不是 `book.filePath` 的文件名 —— 后者是内容哈希，
 * 见 [displayTitle] 的 KDoc。
 */
@Composable
private fun BookRow(row: LibraryItem.Book, onOpen: () -> Unit) {
    val author = authorLabel(row.book.author)
    val progress = progressLabel(row.percent)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .spatialHoverEffect()
            .clickable(onClick = onOpen)
            .padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayTitle(row.book),
                color = PicoTheme.colorScheme.labelPrimary,
                style = PicoTheme.typography.bodyLarge,
            )
            if (author != null) {
                Text(
                    text = author,
                    color = PicoTheme.colorScheme.labelSecondary,
                    style = PicoTheme.typography.bodyMedium,
                )
            }
        }
        // progress == null ⇒ 从未记录过进度，这一格**不画** —— 与 "0%" 是两件事，
        // 见 progressLabel 的 KDoc。
        if (progress != null) {
            Spacer(modifier = Modifier.width(16.dp))
            Text(
                text = progress,
                color = PicoTheme.colorScheme.labelSecondary,
                style = PicoTheme.typography.bodyMedium,
            )
        }
    }
}

/**
 * 一条导入失败。
 *
 * 上屏的是 `failure.reason`（面向用户的中文一句话）；`reasonClass` **不上屏**
 * ——它是给统计与重试策略比较用的，见 `ImportFailureEntity` 的 KDoc。
 *
 * 本轮**没有重试按钮**（MVP 范围外）。`sourcePath` 已经持久化，重试是后续任务；
 * 现在的要求只是"错误可见"。
 */
@Composable
private fun FailureRow(item: LibraryItem.Failure) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
        Text(
            text = item.failure.fileName,
            color = PicoTheme.colorScheme.labelPrimary,
            style = PicoTheme.typography.bodyLarge,
        )
        Text(
            text = item.failure.reason,
            color = PicoTheme.colorScheme.labelSecondary,
            style = PicoTheme.typography.bodyMedium,
        )
    }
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
