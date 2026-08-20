package tech.illusion.inkspace.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.pico.spatial.ui.design.PicoTheme

/**
 * 纸质静默：正文区是一块**不透明**的"纸"。
 *
 * [background] 刻意不走 `backgroundMaterial`（磨砂材质）：那会把环境纹理透进正文底下，
 * 长文阅读时字与底的对比度随头显朝向变化。
 *
 * ⚠️ 原文接着写的"chrome（章节名 / 页码条）才用磨砂"**已被真机反馈推翻**：现在
 * [background] 是**整块阅读面板**的底色（顶栏 + 正文 + 底栏），不再只是正文区的。
 * 因果与实测见 `ReaderChrome` 的 KDoc。
 *
 * [ink] 是唯一允许对 `ComposeLineBreaker.textStyle` 做 `copy` 的字段类别——颜色不改变
 * 字形推进宽度，因此不会让渲染与分页的断行分叉。字号 / 字重 / 字体 / 行高一律不许在这里改
 * （见 `ComposeLineBreaker.textStyle` 的 KDoc）。
 */
data class InkPaper(
    val background: Color,
    val ink: Color,
)

val PaperLight = InkPaper(background = Color(0xFFF7F4EC), ink = Color(0xFF23201B))
val PaperSepia = InkPaper(background = Color(0xFFF2E5CE), ink = Color(0xFF3B3126))
val PaperNight = InkPaper(background = Color(0xFF15161A), ink = Color(0xFFC8C6C0))

val LocalInkPaper = staticCompositionLocalOf { PaperLight }

/**
 * 在 [PicoTheme] 之内再叠一层"纸"。
 *
 * ⚠️ 早先这里写的分工是"chrome 用 [PicoTheme] 的 token（原生观感），正文区用 [InkPaper]"，
 * **底色**那一半已被真机反馈推翻：整块阅读面板（顶栏 / 正文 / 底栏）统一用
 * [InkPaper.background]，chrome 的文字色用 [InkPaper.ink]，才能保证在这块纸上可读。
 *
 * 仍然跟随系统 [PicoTheme] 的是**控件与字体度量**：`Button`（"‹ 书架"药丸）保持原生观感，
 * chrome 的字号仍取 `PicoTheme.typography`。两套配色分开的原始理由依然成立——正文的底色/墨色
 * 要能独立于系统主题切换（日/夜/护眼）。
 */
@Composable
fun InkTheme(paper: InkPaper = PaperLight, content: @Composable () -> Unit) {
    PicoTheme {
        CompositionLocalProvider(LocalInkPaper provides paper) {
            content()
        }
    }
}
