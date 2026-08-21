package tech.illusion.inkspace.ui.picker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.source.SourcePath
import java.io.File

/**
 * [PickerState] 的全部判定，纯 JVM。
 *
 * ## 为什么重心在这里而不在 instrumented
 *
 * `device-pipeline.md` §5：`pico-cli shell input tap` 对空间容器**一个事件都送不到**。
 * ⇒ "射线真的点得到那一行"只能人工验。所以凡是能从 composable 里抽出来的判定，
 * 一条都不留在那边；这个文件就是那些判定的全部覆盖。
 *
 * ## 期望值口径
 *
 * 面包屑一律断言**完整序列**而不是长度或末项——`verification-methodology.md` §2 第 7 条：
 * 只钉一个标量对"整条串错了但长度对"零鉴别力。列表过滤同样断言**完整列表**。
 */
class PickerStateTest {

    private companion object {
        const val R_DOWN = "downloads"
        const val R_DOCS = "documents"

        val CATEGORIES = listOf(
            PickerCategory("下载", SourcePath(R_DOWN)),
            PickerCategory("文档", SourcePath(R_DOCS)),
        )
    }

    private fun state() = PickerState(CATEGORIES)

    private fun dir(name: String, parent: SourcePath) =
        SourceEntry(name, isDirectory = true, sizeBytes = 0L, lastModified = 0L, path = parent.child(name))

    private fun file(name: String, parent: SourcePath, size: Long = 10L) =
        SourceEntry(name, isDirectory = false, sizeBytes = size, lastModified = 0L, path = parent.child(name))

    /** 面包屑的显示名序列，断言用。 */
    private fun PickerState.labels(): List<String> = breadcrumb.map { it.label }

    // ── P1：进目录 ─────────────────────────────────────────────────────────────

    /**
     * **P1：进一层目录就多一段面包屑，且 `currentDir` 跟着走。**
     *
     * 变异对照：把 [PickerState.tapped] 的目录分支从 `segments + entry.name` 改成
     * `listOf(entry.name)`（"换成最后一段"）⇒ 本条红在**完整序列**那一句
     * （`[下载, 小说]` 而不是 `[下载, 小说, 武侠]`）。
     */
    @Test
    fun enteringADirectoryPushesABreadcrumbAndListsIt() {
        var s = state()
        assertEquals(listOf("下载"), s.labels())

        s = s.tapped(dir("小说", s.currentDir))
        s = s.tapped(dir("武侠", s.currentDir))

        assertEquals("面包屑必须是完整那三段，按这个顺序", listOf("下载", "小说", "武侠"), s.labels())
        assertEquals(
            "currentDir 必须等于面包屑最后一段指的目录",
            s.breadcrumb.last().dir,
            s.currentDir,
        )
        assertEquals(SourcePath(R_DOWN, listOf("小说", "武侠")), s.currentDir)
    }

    // ── P2：★ 面包屑截断的 off-by-one ─────────────────────────────────────────

    /**
     * ★ **P2：点第 n 段面包屑，截断到**含**那一段。** 这是 off-by-one 的经典位置。
     *
     * 变异对照：把 [PickerState.tappedBreadcrumb] 的 `segments.take(index)` 改成
     * `segments.take(index - 1)` 或 `segments.take(index + 1)` ⇒ 本条红。
     * 断言写成完整序列，所以失败消息直接印出错了几段。
     */
    @Test
    fun tappingABreadcrumbSegmentTruncatesToThatSegmentInclusive() {
        var s = state()
        s = s.tapped(dir("小说", s.currentDir))
        s = s.tapped(dir("武侠", s.currentDir))
        assertEquals("夹具前提：三段", listOf("下载", "小说", "武侠"), s.labels())

        // 索引 1 = "小说"。截断后必须**含**它。
        val truncated = s.tappedBreadcrumb(1)

        assertEquals(listOf("下载", "小说"), truncated.labels())
        assertEquals(SourcePath(R_DOWN, listOf("小说")), truncated.currentDir)

        // 索引 0 = 分类根。
        assertEquals(listOf("下载"), s.tappedBreadcrumb(0).labels())
        assertEquals(SourcePath(R_DOWN), s.tappedBreadcrumb(0).currentDir)

        // 点最后一段是无操作（用户点当前位置不该有反应），而不是"回退一层"。
        assertEquals("点最后一段必须什么也不变", s, s.tappedBreadcrumb(2))

        // 越界不抛、也不变——面包屑是渲染出来的，越界只可能是代码错，崩在选择器里更糟。
        assertEquals(s, s.tappedBreadcrumb(9))
        assertEquals(s, s.tappedBreadcrumb(-1))
    }

    // ── P3：换分类 ─────────────────────────────────────────────────────────────

    /**
     * **P3：换分类必须把面包屑重置到那个分类的根。**
     *
     * 变异对照：把 [PickerState.selectCategory] 里的 `segments = emptyList()` 去掉
     * （只改 `selectedIndex`）⇒ 面包屑变成 `[文档, 小说]`，指向一个根本不存在的目录 ⇒ 红。
     */
    @Test
    fun switchingCategoryResetsTheBreadcrumbToThatCategoryRoot() {
        var s = state()
        s = s.tapped(dir("小说", s.currentDir))
        assertEquals("夹具前提：先在下载里进了一层", listOf("下载", "小说"), s.labels())

        s = s.selectCategory(1)

        assertEquals(listOf("文档"), s.labels())
        assertEquals(SourcePath(R_DOCS), s.currentDir)
        assertEquals("文档", s.category.label)
    }

    // ── P4：★ 单选语义 ────────────────────────────────────────────────────────

    /**
     * ★ **P4：单选就是单选——点另一个是**替换**，不是追加。**
     *
     * 这是用户裁决"只做单选"在代码里的落点。变异对照：把 [PickerState.tapped] 的
     * `else -> copy(selected = entry.path)` 改成任何"累积"的写法（例如把 `selected` 换成
     * `Set` 再 `+`）⇒ 本条红。
     *
     * ⚠️ 顺带钉住"**没有**勾选顺序这个概念"：`selected` 是一个可空的 `SourcePath`，
     * 结构上就存不下第二个。多选与它带来的三个语义问题（部分成功、失败卡、重试）
     * 见 [PickerState] 的 KDoc。
     */
    @Test
    fun tappingAnotherFileReplacesTheSelectionInsteadOfAddingToIt() {
        var s = state()
        val a = file("三国演义.txt", s.currentDir)
        val b = file("水浒传.txt", s.currentDir)

        s = s.tapped(a)
        assertEquals(a.path, s.selected)

        s = s.tapped(b)
        assertEquals("点第二个必须替换掉第一个", b.path, s.selected)
        assertTrue("确认按钮该亮着", s.canConfirm)
    }

    /**
     * **P5：再点一次已选的那个 ⇒ 取消。** 照 StoryPico 的 `maxCount == 1` 分支。
     *
     * 变异对照：把 `selected == entry.path -> copy(selected = null)` 那一支删掉
     * ⇒ 反选变成"再选一次同一个"，[PickerState.canConfirm] 仍为 `true` ⇒ 红。
     */
    @Test
    fun tappingTheSelectedFileAgainDeselectsIt() {
        var s = state()
        val a = file("三国演义.txt", s.currentDir)

        s = s.tapped(a)
        assertTrue(s.canConfirm)

        s = s.tapped(a)

        assertNull("再点一次必须取消", s.selected)
        assertFalse(s.canConfirm)
    }

    /**
     * ★ **P6：选中项跨目录、跨分类导航都活着。**
     *
     * 这一条**照 StoryPico**（它的 `selectedFiles` 不按 `currentDir` 重新 `remember`），
     * 并且是**明知接受**的行为：用户在"下载"里选了一本、逛到"文档"，确认按钮仍亮着、
     * 导入的是"下载"里那本。反过来（一导航就清空）会让"我明明选了"变成"按钮突然消失"。
     *
     * 变异对照：在 [PickerState.tapped] 的目录分支或 [PickerState.selectCategory] 里加上
     * `selected = null` ⇒ 本条红。
     */
    @Test
    fun theSelectionSurvivesNavigatingAcrossDirectoriesAndCategories() {
        var s = state()
        val picked = file("三国演义.txt", s.currentDir)
        s = s.tapped(picked)

        s = s.tapped(dir("小说", s.currentDir))
        assertEquals("进子目录之后选中项必须还在", picked.path, s.selected)

        s = s.selectCategory(1)
        assertEquals("换分类之后选中项必须还在", picked.path, s.selected)

        s = s.tappedBreadcrumb(0)
        assertEquals("点面包屑根之后选中项必须还在", picked.path, s.selected)
        assertTrue(s.canConfirm)
    }

    /**
     * **P7：目录永远选不了。** 点它只推面包屑。
     *
     * 变异对照：把 [PickerState.tapped] 的 `entry.isDirectory ->` 那一支删掉
     * ⇒ 目录进了 `selected`，用户能"导入"一个目录 ⇒ 红两处（`selected` 与面包屑）。
     */
    @Test
    fun directoriesCanNeverBeSelected() {
        var s = state()
        val folder = dir("小说", s.currentDir)

        s = s.tapped(folder)

        assertNull("目录不得进入选中", s.selected)
        assertFalse("因此也不该能确认", s.canConfirm)
        assertEquals("而是推进了一层面包屑", listOf("下载", "小说"), s.labels())
    }

    // ── P8：★ 扩展名白名单 ────────────────────────────────────────────────────

    /**
     * ★ **P8：只有白名单里的扩展名会被列出；目录**永远**列出。**
     *
     * 断言的是**完整列表**（含顺序），因为 `FileSource.list` 的契约是"返回的顺序就是最终顺序，
     * 调用方不要再排一次" ⇒ [PickerState.visibleEntries] 必须**只过滤、不重排**。
     * 只断言 `size` 会对"过滤对了但顺序被打乱"零鉴别力。
     *
     * 变异对照：
     * - 把 `extensionOf(it.name) in whitelist` 去掉（恒真）⇒ `c.jpg` / `e.apk` 出现 ⇒ 红。
     * - 把 `it.isDirectory ||` 去掉 ⇒ 目录 `d` 消失、用户走不进子目录 ⇒ 红。
     * - 把 `sortedBy { it.name }` 之类加进 `visibleEntries` ⇒ 顺序变 ⇒ 红。
     */
    @Test
    fun onlyEntriesThatLookLikeBooksAreListedAndDirectoriesAlwaysAre() {
        val s = state()
        val here = s.currentDir
        val all = listOf(
            dir("d", here),
            file("a.txt", here),
            file("b.epub", here),
            file("c.jpg", here),
            file("e.apk", here),
            file("没有扩展名", here),
        )

        val visible = s.visibleEntries(all).map { it.name }

        assertEquals(
            "M2 的白名单只有 txt（TxtParser 是唯一解析器）；目录无条件列出；顺序不得变",
            listOf("d", "a.txt"),
            visible,
        )
    }

    /**
     * **P8b：大小写与 `Locale.ROOT`。** `A.TXT` 必须被认成候选。
     *
     * ⚠️ `Locale.ROOT` 是承重的：土耳其语 locale 下 `"TXT".lowercase()` 得到 `"tıt"`
     * （点上无 i），于是 `A.TXT` 会**消失**。本条在默认 locale 下跑，所以它钉的是
     * "大小写不敏感"这一半；`Locale.ROOT` 那一半由 [PickerState] 的 KDoc 与本注释担着。
     * **哨兵状态：部分**——要真钉住它得切默认 locale，那会污染同一 JVM 里别的用例。
     *
     * 变异对照：把 `lowercase(Locale.ROOT)` 删掉 ⇒ `A.TXT` 消失 ⇒ 红。
     */
    @Test
    fun theWhitelistIsCaseInsensitive() {
        val s = state()
        val here = s.currentDir
        val all = listOf(file("A.TXT", here), file("b.TxT", here), file("c.Jpg", here))

        assertEquals(listOf("A.TXT", "b.TxT"), s.visibleEntries(all).map { it.name })
    }

    /**
     * **P9：「显示所有文件」是白名单的出口。**
     *
     * 这是对 M1 那条代价（"扩展名是错的真书只能先改名"，见 `DevShelfScreen` 的 KDoc）的
     * **正面修补**：`三国演义.dat` 打开开关就看得见，选中之后由 `sniff` 判它到底是不是书。
     *
     * 变异对照：把 [PickerState.visibleEntries] 里的 `showAllFiles ||` 去掉 ⇒ 红。
     */
    @Test
    fun showingAllFilesListsEntriesOutsideTheWhitelist() {
        var s = state()
        val here = s.currentDir
        val all = listOf(dir("d", here), file("三国演义.dat", here), file("a.txt", here))

        assertEquals("默认关：dat 看不见", listOf("d", "a.txt"), s.visibleEntries(all).map { it.name })

        s = s.withShowAllFiles(true)

        assertEquals(
            "打开之后全部可见，且顺序仍是 list 给的那个",
            listOf("d", "三国演义.dat", "a.txt"),
            s.visibleEntries(all).map { it.name },
        )
        assertTrue(s.showAllFiles)
    }

    // ── P10：确认守卫 ──────────────────────────────────────────────────────────

    /**
     * **P10：没选东西时确认是无操作**，回调一次都不调。
     *
     * 变异对照：把 [PickerState.confirm] 的 `?: return` 换成 `!!` ⇒ 抛 NPE 而不是无操作 ⇒ 红；
     * 换成"传一个 currentDir 上去" ⇒ 下面 `confirmed` 会多一项 ⇒ 红。
     */
    @Test
    fun confirmingWithNothingSelectedIsANoOp() {
        val confirmed = mutableListOf<SourcePath>()
        var s = state()
        assertFalse("夹具前提：什么都没选", s.canConfirm)

        s.confirm { confirmed += it }

        assertEquals("没选东西时回调必须一次都不发生", emptyList<SourcePath>(), confirmed)

        // 阳性对照：选了之后必须**恰好**发生一次，且传的就是那个路径。
        // 少了这一格，上面的全绿可以被一个"永远什么都不做"的实现骗过去。
        val a = file("三国演义.txt", s.currentDir)
        s = s.tapped(a)
        s.confirm { confirmed += it }

        assertEquals(listOf(a.path), confirmed)
    }

    // ── P11：结构性——判定层不许认识 Android / Compose ─────────────────────────

    /**
     * ★ **P11：[PickerState] 与 [PermissionGate] 的源码里不得出现 `android.` / `androidx.`。**
     *
     * 为什么要一条结构性用例：这两个文件"能纯 JVM 测"是本任务全部测试策略的前提
     * （UI 那边的点击无法自动化）。一次"顺手加个 `LocalContext`"或"用
     * `mutableStateOf` 省事"的改动会**静默**把它们变成不可纯 JVM 测的东西——
     * 编译不会红，本文件里的用例也不会红（它们仍然跑），只是下一个人会发现
     * 判定又回到了 composable 里。所以判据写成"这两个包名一次都不许出现"。
     *
     * 形状照 `LocalFileSourceTest.canReadIsNotCalledAnywhereInTheModuleCode`：
     * 先剥注释再搜（否则解释"为什么不许"的 KDoc 会自己把它打红），
     * 定位不到源码目录时**必须失败**而不是静默通过（"测试静默不存在"是本项目有先例的
     * 失败形状，见 `m2-preflight.md` §6）。
     *
     * ⚠️ **`BookPickerSheet.kt` 不在检查范围内**——它是 UI 外壳，认识 Android 是它的工作。
     */
    @Test
    fun thePureLogicFilesMentionNeitherAndroidNorCompose() {
        val dir = locatePickerSourceDir()
        val guarded = listOf("PickerState.kt", "PermissionGate.kt").map { File(dir, it) }
        for (f in guarded) {
            assertTrue("找不到 ${f.path}——请修这个路径，不要删这条用例", f.isFile)
        }

        val offenders = guarded.filter { f ->
            val code = stripComments(f.readText())
            code.contains("android.") || code.contains("androidx.")
        }

        assertEquals(
            "判定层必须能纯 JVM 测（UI 侧的点击无法自动化，见类 KDoc）。命中文件（已剥注释）：" +
                offenders.map { it.name },
            emptyList<String>(),
            offenders.map { it.name },
        )
    }

    private fun locatePickerSourceDir(): File {
        val candidates = listOf(
            // Gradle 的 Test 任务默认工作目录 = 模块目录
            File("src/main/java/tech/illusion/inkspace/ui/picker"),
            // 从仓库根跑（某些 IDE 配置）
            File("app/src/main/java/tech/illusion/inkspace/ui/picker"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: throw AssertionError(
                "定位不到 ui/picker 源码目录。工作目录=${File(".").absolutePath}；" +
                    "试过 ${candidates.map { it.path }}。请修这个路径，不要删这条用例。"
            )
    }

    // 够用的注释剥离。（刻意用行注释而不是 KDoc：Kotlin 的块注释**会嵌套**，
    //  KDoc 里写一个块注释起始符就会开一个没有配对结束符的内层注释，
    //  整个文件从那里开始语法错。本项目撞过一次。）
    private fun stripComments(text: String): String =
        text
            .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
            .replace(Regex("""//[^\n]*"""), " ")

    // ── 构造期护栏 ────────────────────────────────────────────────────────────

    /** 空分类列表让 `currentDir` 无从谈起，所以构造期就拒。 */
    @Test
    fun anEmptyCategoryListIsRejectedAtConstruction() {
        try {
            PickerState(emptyList())
            throw AssertionError("空分类列表必须被拒")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("至少"))
        }
        try {
            PickerState(CATEGORIES, selectedIndex = 2)
            throw AssertionError("越界的 selectedIndex 必须被拒")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("越界"))
        }
    }
}
