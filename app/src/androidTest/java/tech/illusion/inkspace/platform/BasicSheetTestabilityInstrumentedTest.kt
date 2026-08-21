package tech.illusion.inkspace.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.windows.BasicSheet
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `BasicSheet` 的可测性契约（M2 Task 1 的 P4，保留为回归护栏而非一次性探针）。
 *
 * 验的是：`createComposeRule()` 在含 `BasicSheet` 的组合下**仍然能看见节点**。
 *
 * 这不是自明的。`BasicSheet`（6.0.0 实读 `Sheets.kt:202`）内部走 Compose 的对话框/弹层路径
 * （参数里有 `androidx.compose.ui.window.DialogProperties`），弹层内容不在主 composition
 * 的节点树里，而在一个**独立的 window/子组合**中。`onNodeWithText` 默认只查 merged 语义树的
 * 那一棵；如果 SpatialUI 的弹层落在 test rule 看不见的地方，Task 11 的选择器就整体失去
 * instrumented 覆盖。
 *
 * 因此断言分两级：先 `assertExists`（节点在语义树里），再 `assertIsDisplayed`（真的量到了
 * 非零尺寸）。只过第一级说明能查到但没布局，那是另一回事，必须分得清。
 *
 * 变异对照（2026-08-21 实跑，见 docs/engineering/m2-preflight.md §5 P4）：把断言串换成一个
 * **没有渲染**的串，恰好这一条变红，失败消息是
 * `could not find any node that satisfies: (Text + InputText + EditableText contains …)`
 * —— 即匹配器确实遍历了 BasicSheet 内部那棵真实语义树，上面的绿不是假阳性。
 */
@RunWith(AndroidJUnit4::class)
class BasicSheetTestabilityInstrumentedTest {

    @get:Rule
    val rule = createComposeRule()

    /** 对照组：不套 BasicSheet，证明 rule + PicoTheme + SpatialUI Text 这条基线本身是通的。 */
    @Test
    fun textWithoutSheetIsVisibleToComposeRule() {
        rule.setContent {
            PicoTheme {
                Text(text = BASELINE_TEXT)
            }
        }
        rule.onNodeWithText(BASELINE_TEXT).assertExists()
        rule.onNodeWithText(BASELINE_TEXT).assertIsDisplayed()
    }

    /** P4 本体：同样的 Text 放进 BasicSheet，看 rule 还查不查得到。 */
    @Test
    fun textInsideBasicSheetIsVisibleToComposeRule() {
        rule.setContent {
            PicoTheme {
                BasicSheet(onDismissRequest = {}) {
                    SheetBody()
                }
            }
        }
        rule.onNodeWithText(SHEET_TEXT).assertExists()
        rule.onNodeWithText(SHEET_TEXT).assertIsDisplayed()
    }

    @Composable
    private fun SheetBody() {
        Text(text = SHEET_TEXT)
    }

    private companion object {
        const val BASELINE_TEXT = "InkSheetProbeBaseline"
        const val SHEET_TEXT = "InkSheetProbeInsideSheet"
    }
}
