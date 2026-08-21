package tech.illusion.inkspace.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ★ 结构侧护栏：`:app` 的源码里**一个** Material / Material3 的 import 都没有。
 *
 * ## 这条为什么是新加的（派发的一处论断被证伪）
 *
 * 本轮的派发说「`androidx.compose.material` / `material3` / `MaterialTheme` **禁止**
 * （有构建期护栏，**且有一条测试扫源码**）」。前半句成立 —— `app/build.gradle.kts` 的
 * `configurations.all` 里有三条 `exclude`，KDoc 记着实测：无 exclude 时 APK 的 dex 里有
 * **922 个** `androidx/compose/material/` 类定义，有 exclude 时是 **0 个**。
 *
 * **后半句在 `5c4926d` 上不成立。** 逐个扫过全部 `src/test` 与 `src/androidTest` 的 `.kt`：
 * 唯一一条"扫源码"的用例是 `:source` 的 `canReadIsNotCalledAnywhereInTheModuleCode`
 * （它扫 `canRead`），全仓库**没有**任何用例扫 material。所以本文件是**补上那条不存在的
 * 护栏**，不是复述一条已有的。
 *
 * ## 构建期 exclude 已经很硬了，为什么还要这一条
 *
 * `exclude` 挡的是**依赖**，它让 `import androidx.compose.material.*` 变成一个
 * **编译错误** —— 已经足够硬。但它有两个缝：
 *
 * 1. **它是一行 Gradle 配置，删掉它不会有任何断言变红。** 那三条 `exclude` 自己没有哨兵；
 *    有人为了"让 IDE 别报错"把它注释掉，构建照样成功、APK 悄悄胖 922 个类。本文件让
 *    "源码里出现 material import"这件事**在测试层**也红一次，于是删 exclude + 加 import
 *    这个组合动作有了一条独立的防线。
 * 2. **`MaterialTheme` 可以从别的包漏进来。** exclude 按 group 精确匹配；哪天某个传递件在
 *    另一个坐标下提供同名 API，import 就编译得过。这里搜的是**符号名**，不是坐标。
 *
 * ⚠️ 注释先被剥掉再搜，否则本文件自己的这段 KDoc（它逐字写着那几个包名）会把自己打红 ——
 * 与 `:source` 那条护栏同一个处理。
 * ⚠️ 找不到源码目录时**必须失败**，不许静默通过：`m2-preflight.md` §6 记过"测试静默不存在"
 * 这个失败形状。
 */
class SpatialUiOnlyGuardrailTest {

    @Test
    fun noAppSourceFileImportsMaterialOrMaterialThree() {
        val roots = locateSourceDirs()
        val files = roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }
        }
        assertTrue("源码目录里应当有 .kt 文件：$roots", files.isNotEmpty())

        val offenders = files.filter { file ->
            stripComments(file.readText()).lineSequence().any { line ->
                val trimmed = line.trim()
                trimmed.startsWith("import ") && FORBIDDEN.any { trimmed.contains(it) }
            }
        }

        assertEquals(
            "UI 只用 SpatialUI（com.pico.spatial.ui.*）+ PicoTheme。" +
                "Material 那批类是对 androidx Compose 1.0.0 编译的，运行时会链到 PICO 的分叉版" +
                "（NoSuchMethodError 风险），而且白占 APK 体积。命中文件（已剥注释）：" +
                offenders.map { it.name },
            emptyList<String>(),
            offenders.map { it.name },
        )
    }

    /**
     * 阳性对照：这台扫描器**真的**认得出一个违规 import。
     *
     * 没有这一格，上面那条可以被一个"永远返回空列表"的扫描器（例如把
     * `startsWith("import ")` 写成 `startsWith("imports ")`）静默骗过去 —— 那正是
     * `:source` 那条护栏的 KDoc 里"测试静默不存在"要防的形状。
     */
    @Test
    fun theScannerActuallyRecognisesAForbiddenImport() {
        // ⚠️ 违规 import 必须**拼**出来，不能写成一个字面串 —— 写成字面串的话本文件自己就成了
        // 命中项，上面那条会红在自己身上（实测发生过：`stripComments` 只剥注释，不剥字符串）。
        val forbiddenImport = "import androidx.compose." + "material3.MaterialTheme"
        val sample = "package x\n$forbiddenImport\nfun f() = Unit\n"
        val hit = stripComments(sample).lineSequence().any { line ->
            val trimmed = line.trim()
            trimmed.startsWith("import ") && FORBIDDEN.any { trimmed.contains(it) }
        }
        assertTrue("扫描器认不出 material3 的 import ⇒ 上面那条的绿是假的", hit)
    }

    /** 只在 `import` 行上匹配，所以这些串出现在标识符里（`materialize(...)`）不会误伤。 */
    private val FORBIDDEN = listOf(
        "androidx.compose.material",
        "MaterialTheme",
    )

    private fun locateSourceDirs(): List<File> {
        val candidates = listOf(
            // Gradle 的 Test 任务默认工作目录 = 模块目录
            listOf(File("src/main/java"), File("src/test/java"), File("src/androidTest/java")),
            // 从仓库根跑（某些 IDE 配置）
            listOf(
                File("app/src/main/java"),
                File("app/src/test/java"),
                File("app/src/androidTest/java"),
            ),
        )
        return candidates.firstOrNull { group -> group.all { it.isDirectory } }
            ?: throw AssertionError(
                "定位不到 :app 的源码目录。工作目录=${File("").absolutePath}。" +
                    "别让这条护栏静默通过 —— 见类 KDoc 最后一段。",
            )
    }

    /** 剥掉行注释与块注释。Kotlin 的块注释会嵌套，所以这里数深度而不是找第一个结束符。 */
    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        var depth = 0
        while (i < source.length) {
            when {
                depth == 0 && source.startsWith("/" + "*", i) -> {
                    depth++
                    i += 2
                }
                depth > 0 && source.startsWith("/" + "*", i) -> {
                    depth++
                    i += 2
                }
                depth > 0 && source.startsWith("*" + "/", i) -> {
                    depth--
                    i += 2
                }
                depth > 0 -> i++
                source.startsWith("//", i) -> {
                    while (i < source.length && source[i] != '\n') i++
                }
                else -> {
                    out.append(source[i])
                    i++
                }
            }
        }
        return out.toString()
    }
}
