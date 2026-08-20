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
