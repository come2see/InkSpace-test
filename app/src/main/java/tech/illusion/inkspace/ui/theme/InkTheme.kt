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
 * 长文阅读时字与底的对比度随头显朝向变化。chrome（章节名 / 页码条）才用磨砂。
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
 * chrome 用 [PicoTheme] 的 token（原生观感），正文区用 [InkPaper]——两套配色刻意分开：
 * 正文的底色/墨色要能独立于系统主题切换（日/夜/护眼），而按钮、标题栏应当跟随系统。
 */
@Composable
fun InkTheme(paper: InkPaper = PaperLight, content: @Composable () -> Unit) {
    PicoTheme {
        CompositionLocalProvider(LocalInkPaper provides paper) {
            content()
        }
    }
}
