package tech.illusion.inkspace.ui.shelf

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import java.io.File

/**
 * M1 的临时入口：列出 `getExternalFilesDir(null)` 下的 `.txt`。
 *
 * 放书：`adb push book.txt /sdcard/Android/data/tech.illusion.inkspace/files/`。
 * 这个路径 **adb push 即可写入且不需要任何运行时权限**，是 M1 最短的验证路径
 * （真正的导入通道属 M2）。
 *
 * **M2 会用真正的书库页整体替换它，不要在它上面投入打磨成本。** 唯一超出"能点开"的功能是那个
 * 刷新按钮：`adb push` 通常发生在应用已经跑起来之后，没有它就得杀掉进程重进才能看见新书，
 * 而 Task 12 要在真机上反复推不同的书。
 *
 * ### ⚠️ 它按**扩展名**筛，与 `BookParser.sniff` 的"不看扩展名"是**有意的分工**，不是漏洞
 *
 * `sniff` 的契约明说"不看扩展名——网络来源的文件扩展名经常是错的"，而这里 `filter { extension
 * == "txt" }`。两者不矛盾，但**分工必须写清，否则会各自漂移**（Task 6 就发生过 `sniff` 单方面
 * 撤销 `CharsetDetector` 编码支持的事故）：
 *
 * - **本函数的筛选只决定"列出哪些候选"**，图的是省事——目录里还有 Room 的 `.db` 之类。
 *   代价是"扩展名是错的真书"（`三国演义.dat`）在 M1 里**看不见**，只能先改名。M2 的导入通道
 *   会改成对候选文件逐个 `sniff`，那时扩展名只作为排序提示。
 * - **"这是不是一本书"的判定归 `sniff`**，它在 `AppNavigator.open` 里、`parse` 之前跑。
 *   所以反过来那一半——`.txt` 扩展名的**假**文本（改名的二进制）——**会**被挡住并给出
 *   "这不是纯文本文件"，而不是被当成一本乱码书打开。那条链路见 `AppNavigator.open` 的 KDoc。
 *
 * @param opening 非空表示正在解析这本书。真机上解析大 TXT 是秒级的，缺了这个提示会像点了没反应。
 */
@Composable
fun DevShelfScreen(
    onOpen: (File) -> Unit,
    opening: String? = null,
    error: String? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val dir = remember(context) { context.getExternalFilesDir(null) }
    // 目录内容不是 Compose 的可观察状态，所以只能靠这个计数器显式失效。
    var reloads by remember { mutableStateOf(0) }
    val files = remember(dir, reloads) {
        (dir?.listFiles() ?: emptyArray())
            .filter { it.isFile && it.extension.equals("txt", ignoreCase = true) }
            .sortedBy { it.name }
    }

    Column(modifier = modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "书架（开发版）",
                color = PicoTheme.colorScheme.labelPrimary,
                style = PicoTheme.typography.titleLarge,
            )
            Button(onClick = { reloads++ }) { Text(text = "刷新") }
        }

        Spacer(modifier = Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(16.dp))

        if (opening != null) {
            Text(
                text = "正在打开《$opening》…",
                color = PicoTheme.colorScheme.labelSecondary,
                style = PicoTheme.typography.bodyLarge,
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        if (error != null) {
            Text(
                text = error,
                color = PicoTheme.colorScheme.labelPrimary,
                style = PicoTheme.typography.bodyLarge,
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        if (files.isEmpty()) {
            Text(
                text = "没有找到 txt。用 adb push 推到 " +
                    "/sdcard/Android/data/${context.packageName}/files/ 再点刷新。",
                color = PicoTheme.colorScheme.labelSecondary,
                style = PicoTheme.typography.bodyLarge,
            )
            return@Column
        }

        LazyColumn(modifier = Modifier.fillMaxWidth()) {
            items(files, key = { it.absolutePath }) { file ->
                Text(
                    text = file.nameWithoutExtension,
                    color = PicoTheme.colorScheme.labelPrimary,
                    style = PicoTheme.typography.bodyLarge,
                    modifier = Modifier
                        .fillMaxWidth()
                        .spatialHoverEffect()
                        .clickable { onOpen(file) }
                        .padding(vertical = 16.dp),
                )
            }
        }
    }
}
