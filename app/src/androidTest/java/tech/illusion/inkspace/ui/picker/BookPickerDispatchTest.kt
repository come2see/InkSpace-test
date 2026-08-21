package tech.illusion.inkspace.ui.picker

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import tech.illusion.inkspace.source.FileSource
import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.source.SourcePath
import tech.illusion.inkspace.source.StorageAccess
import java.io.File
import java.io.InputStream

/**
 * `BookPickerSheet` 的**分派**覆盖。
 *
 * ## ⚠️ 这三条验的是分派逻辑，不是真机空间输入链路
 *
 * `device-pipeline.md` §5：`pico-cli shell input tap` 对空间容器**一个事件都送不到**
 * （点击前后两张截图逐位相同）。`performClick()` 走的是 Compose 测试框架**直接注入**语义节点的
 * 那条路，它证明"这个节点存在、可点、点了之后组合切换到了另一支"，
 * **不证明**戴上头显用手柄射线真的点得到它。
 *
 * 同一句话已经挂在 `ReaderSurfaceInstrumentedTest.tapZonesFireOnceOnEachSideAndNeverInTheMiddle`
 * 上（`android-layout-and-reader-ui.md` §5 要求它必须留着），**这里逐字复述是有意的**：
 * 后来者读到本文件"全绿"时，必须同时读到"绿不代表交互可用"。
 *
 * 选择器上**只能人工验**的清单（每条哨兵状态：**无**）见 `BookPickerSheet` 的 KDoc。
 *
 * ## 它依赖 Task 1 的 P4
 *
 * `BasicSheet` 内部走 `SpatialDialogDelegate`（Compose 的对话框/弹层路径），弹层内容**不在**
 * 主 composition 的节点树里。`createComposeRule` 能不能看见它是 Task 1 的 P4，
 * 已带变异对照实测为**成立**（`BasicSheetTestabilityInstrumentedTest` 保留为回归护栏）。
 * P4 若哪天不成立，本文件三条会一起变红，那时的正确反应是把 UI 整体标为"只能人工"，
 * 而不是放宽这里的断言。
 *
 * ## ⚠️ 本轮**没有在设备上跑过**
 *
 * 本任务的纪律是"不碰设备、不跑 androidTest"。所以这三条是**已写未跑**：
 * 它们编译通过（`:app:compileDebugAndroidTestKotlin`），但**没有一次绿的记录**。
 * 别把"文件存在"当成"验过了"。
 */
@RunWith(AndroidJUnit4::class)
class BookPickerDispatchTest {

    @get:Rule
    val rule = createComposeRule()

    /** 一个什么都不做的源：分派用例不关心目录内容，只关心组合了哪一支。 */
    private class StubSource(private val entries: List<SourceEntry> = emptyList()) : FileSource {
        override suspend fun list(path: SourcePath): List<SourceEntry> = entries
        override suspend fun open(path: SourcePath): InputStream = throw UnsupportedOperationException()
        override suspend fun copyTo(path: SourcePath, dest: File): Long = 0L
        override suspend fun probeReadable(path: SourcePath): Boolean = true
    }

    private val categories = listOf(PickerCategory("下载", SourcePath("downloads")))

    private fun compose(granted: () -> Boolean, source: FileSource = StubSource()) {
        rule.setContent {
            BookPickerSheet(
                fileSource = source,
                storageAccess = StorageAccess(granted),
                categories = categories,
                onDismiss = {},
                onPicked = {},
            )
        }
    }

    /**
     * **PD1：没授权 ⇒ 组合的是说明屏，浏览器一个节点都不该有。**
     *
     * 两个方向都断：只断"说明屏在"的话，一个把两支**同时**组合出来的实现也全绿——
     * 而那正是最可能的写错方式（把 `if/else` 写成两个独立的 `if`）。
     */
    @Test
    fun theSheetShowsThePermissionHintWhenAccessIsDenied() {
        compose(granted = { false })

        rule.onNodeWithTag(BookPickerText.TAG_PERMISSION_HINT).assertExists()
        rule.onNodeWithTag(BookPickerText.TAG_PERMISSION_HINT).assertIsDisplayed()
        rule.onNodeWithText(BookPickerText.PERMISSION_TITLE).assertExists()
        rule.onNodeWithTag(BookPickerText.TAG_BROWSER).assertDoesNotExist()
    }

    /** **PD2：授权了 ⇒ 反过来。** 这一格是 PD1 的阳性对照，缺了它 PD1 零鉴别力。 */
    @Test
    fun theSheetShowsTheBrowserWhenAccessIsGranted() {
        compose(granted = { true })

        rule.onNodeWithTag(BookPickerText.TAG_BROWSER).assertExists()
        rule.onNodeWithTag(BookPickerText.TAG_BROWSER).assertIsDisplayed()
        rule.onNodeWithTag(BookPickerText.TAG_PERMISSION_HINT).assertDoesNotExist()
        // 左栏分类必须真的渲染出来，否则"浏览器在"可能只是一个空 Row。
        rule.onNodeWithText("下载").assertExists()
    }

    /**
     * **PD3：「我已授予，重新检查」按钮真的接上了 [PermissionGate.recheck]。**
     *
     * 这一条是那个按钮**唯一**的自动化覆盖，而它存在的理由是 `ON_RESUME` 在 `BasicSheet`
     * （独立 window）下是否触发**属未验证的平台行为**（见 `PermissionGate` 的 KDoc）。
     * 所以"按钮点了之后确实会重新探测"这件事必须有哨兵——否则退路本身是坏的都没人知道。
     *
     * 探针在第一次被问时说 `false`、之后说 `true`（代表用户去设置里打开了开关）：
     * 于是首帧渲染说明屏，点一次按钮后应切到浏览器。
     *
     * ⚠️ **它验的是分派逻辑（按钮的 onClick 接到了 recheck、状态变化触发了重组），
     * 不是真机空间输入链路。**
     */
    @Test
    fun tappingRecheckAfterTheGrantSwitchesToTheBrowser() {
        var asked = 0
        compose(granted = { asked++ > 0 })

        rule.onNodeWithTag(BookPickerText.TAG_PERMISSION_HINT).assertExists()

        rule.onNodeWithText(BookPickerText.PERMISSION_RECHECK).performClick()
        rule.waitForIdle()

        rule.onNodeWithTag(BookPickerText.TAG_BROWSER).assertExists()
        rule.onNodeWithTag(BookPickerText.TAG_PERMISSION_HINT).assertDoesNotExist()
    }

    /**
     * **PD4：文件行渲染出来了，点一次之后"导入这本"按钮出现。**
     *
     * 这是 `PickerState.tapped` → `canConfirm` → 那个按钮之间的**接线**哨兵。
     * 单选语义本身由 `PickerStateTest` 的 P4/P5 覆盖；本条只管"UI 真的把点击转成了一次
     * state 变换，并且按钮真的跟着出现"。
     *
     * ⚠️ **它验的是分派逻辑，不是真机空间输入链路。** 头显上射线能不能点到这一行，
     * 只能人工验（哨兵状态：无）。
     */
    @Test
    fun tappingAFileRowMakesTheConfirmButtonAppear() {
        val root = SourcePath("downloads")
        val entries = listOf(
            SourceEntry("三国演义.txt", isDirectory = false, sizeBytes = 12L, lastModified = 0L, path = root.child("三国演义.txt")),
        )
        compose(granted = { true }, source = StubSource(entries))

        rule.onNodeWithText(BookPickerText.CONFIRM).assertDoesNotExist()
        rule.onNodeWithText("三国演义.txt").assertExists()

        rule.onNodeWithText("三国演义.txt").performClick()
        rule.waitForIdle()

        rule.onNodeWithText(BookPickerText.CONFIRM).assertExists()
    }
}
