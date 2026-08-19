# InkSpace M0+M1：TXT 阅读闭环 实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 PICO 头显上打开一本真实中文 TXT 小说，翻页读完，退出重进位置不丢。

**Architecture:** 统一块流文档模型 + `Anchor(blockIndex, charOffset)` 单一坐标系；分页算法关在纯 JVM 模块内、通过注入的 `LineBreaker` 抽象与 Compose 解耦，从而可用 Fake 断行器做确定性单测；UI 为单个 `WindowContainer` 主窗口，正文用 SpatialUI 的 `BasicText` 渲染。

**Tech Stack:** Kotlin 2.0.0 / AGP 8.13.2 / PICO Spatial SDK BOM 6.0.0（分叉版 Compose）/ Room / juniversalchardet / JUnit 4

**Spec:** `docs/superpowers/specs/2026-08-19-inkspace-design.md`

## Global Constraints

以下约束适用于**每一个** task，不再逐条重复：

- **UI 只允许使用 SpatialUI（`com.pico.spatial.ui.*`）并包裹 `PicoTheme`。禁止 `androidx.compose.material`、`material3`、`MaterialTheme`。** 违反即为任务失败。
- 必须在 `app/build.gradle.kts` 中排除 androidx 原版 Compose，否则与分叉版冲突：
  ```kotlin
  configurations.all {
      exclude(group = "androidx.compose.ui", module = "ui")
      exclude(group = "androidx.compose.ui", module = "ui-graphics")
      exclude(group = "androidx.compose.ui", module = "ui-text")
      exclude(group = "androidx.compose.foundation", module = "foundation")
      exclude(group = "androidx.compose.foundation", module = "foundation-android")
  }
  ```
- Spatial SDK BOM 版本：`6.0.0`（`com.pico.spatial:bom`）
- `compileSdk = 35`、`minSdk = 35`、`targetSdk = 35`、`jvmTarget = "11"`、`ndk { abiFilters.add("arm64-v8a") }`
- `applicationId` / `namespace`：`tech.illusion.inkspace`
- **`Anchor` 是全应用唯一的位置坐标系。** 任何位置信息（进度、划线、书签、搜索结果、目录跳转）都不得引入第二种表示（页码、像素偏移、全局字符数）作为持久化形式。
- 每个 task 以一次 commit 结束。测试先行：先写失败的测试，跑一次确认它失败，再写实现。
- 参考项目 `/Users/yuqiaozhu/Documents/GitHub/StoryPico` 为同一作者的 PICO Spatial 应用，遇到 SpatialUI 用法疑问优先参照它，而不是猜测 API。

---

## File Structure

本计划创建/修改的文件及其单一职责：

```
settings.gradle.kts                 模块注册
gradle/libs.versions.toml           版本目录
app/build.gradle.kts                应用构建配置、androidx Compose 排除

book-core/                          纯 Kotlin JVM，无 Android 依赖，跑本地单测
  src/main/kotlin/tech/illusion/inkspace/book/
    Model.kt                        Block / ParsedBook / BookMeta / Chapter / BookFormat
    Anchor.kt                       Anchor 类型与比较
    BookIndex.kt                    锚点数学：全局偏移、百分比、章节归属
    CharsetDetector.kt              字符集探测
    ChapterSplitter.kt              TXT 章节切分
    TxtParser.kt                    TXT → ParsedBook
    BookParser.kt                   解析器接口
    layout/
      LineBreaker.kt                断行抽象（供 Compose 实现注入）
      Typography.kt                 排版参数与视口
      Page.kt                       Page / LineBox
      Paginator.kt                  按章分页算法
  src/test/kotlin/...               上述每个文件的对应单测 + FakeLineBreaker

book-android/                       Android 库：Compose 相关实现
  src/main/kotlin/tech/illusion/inkspace/book/android/
    ComposeLineBreaker.kt           用 Compose TextMeasurer 实现 LineBreaker
    PageRenderer.kt                 Page → AnnotatedString

data/                               Android 库：Room
  src/main/kotlin/tech/illusion/inkspace/data/
    InkSpaceDatabase.kt             Room 数据库
    BookEntity.kt / ProgressEntity.kt
    BookDao.kt / ProgressDao.kt
    ProgressRepository.kt           进度读写 + flush 策略

app/src/main/kotlin/tech/illusion/inkspace/
  MainActivity.kt                   WindowContainer 入口
  AppGraph.kt                       手写依赖装配
  ui/theme/InkTheme.kt              PicoTheme 包装 + 纸质配色
  ui/shelf/DevShelfScreen.kt        M1 开发用极简书架（M2 将被真正的书库页替换）
  ui/reader/ReaderScreen.kt         阅读页容器
  ui/reader/ReaderViewModel.kt      阅读状态：当前页、锚点、分页缓存
  ui/reader/PageSurface.kt          单页正文渲染 + 左右翻页热区
```

拆分依据是**职责**而非技术分层：分页算法（易错、需大量回归）与其测试同处 `book-core`，可脱离设备快速迭代；Compose 相关实现单独隔离在 `book-android`，因为它们无法在纯 JVM 下测试。

**本计划不创建 `:source` 模块**（导入通道属 M2），也不创建划线/书签相关表（属 M3）。

M1 相对 spec 第 7 章的**有意简化**（不是遗漏，执行者不要自行补齐）：

| spec 中的能力 | M1 状态 | 归属 |
|---|---|---|
| 顶部磨砂工具栏、闲置 3s 淡出 | 不做，底部只放一行章节名与进度文本 | M5/M7 |
| 摇杆翻页、拖动滚动 | 不做，只做点击左右 1/4 热区翻页 | M5 |
| 分页结果内存 LRU + 磁盘缓存 | 不做，每次换章重新分页 | M5 |
| 排版设置面板 | 不做，用一组固定的默认排版参数 | M5 |
| 主题切换 | 三套配色已在 `InkTheme` 中定义，但 M1 固定用 `PaperLight` | M5 |

---

## Task 1: 环境修复与项目脚手架

**Files:**
- Create: 由 `pico-cli project create` 生成的整个 Gradle 工程
- Modify: `app/build.gradle.kts`、`gradle/libs.versions.toml`

**Interfaces:**
- Consumes: 无（首个任务）
- Produces: 一个可 `./gradlew assembleDebug` 通过的 planar 模板工程，包名 `tech.illusion.inkspace`

- [ ] **Step 1: 修复 primer 环境（安装模板与 Agent Vault）**

`pico-cli project create` 依赖本地模板，当前未安装。执行：

```bash
pico-cli primer doctor --fix
```

Expected: `Templates` 与 `Agent Vault` 两项从 `not installed` 变为 `[ok]`。

- [ ] **Step 2: 确认修复生效**

```bash
pico-cli primer doctor
```

Expected: 输出中不再有 `[error] Agent Vault` 与 `Templates: not installed`。若仍失败，停止并报告——这是网络/registry 可达性问题，不要重复跑同一条命令。

- [ ] **Step 3: 生成 planar 模板工程**

`planar` 是面板优先、以 2D UI 为主的模板，对应 spec 选定的单一 `WindowContainer` 悬浮面板形态。

```bash
cd /Users/yuqiaozhu/Documents/GitHub/VibeCodingApps/InkSpace
pico-cli project create \
  --template planar \
  --name InkSpace \
  --package tech.illusion.inkspace \
  --sdk 6.0.0 \
  --dir .
```

- [ ] **Step 4: 确认工程落在仓库根目录而非嵌套子目录**

```bash
ls -la
```

Expected: 根目录下能看到 `settings.gradle.kts`、`gradlew`、`app/`。
若模板生成到了 `./InkSpace/` 子目录，把内容上移一层后删除空目录：

```bash
[ -d InkSpace ] && { mv InkSpace/* InkSpace/.[!.]* . 2>/dev/null; rmdir InkSpace; }
ls -la
```

- [ ] **Step 5: 对齐构建配置**

打开 `app/build.gradle.kts`，确认或改成以下值（模板可能已包含部分内容，缺什么补什么）：

```kotlin
android {
    namespace = "tech.illusion.inkspace"
    compileSdk = 35
    defaultConfig {
        applicationId = "tech.illusion.inkspace"
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters.add("arm64-v8a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
    buildFeatures { compose = true }
}

configurations.all {
    exclude(group = "androidx.compose.ui", module = "ui")
    exclude(group = "androidx.compose.ui", module = "ui-graphics")
    exclude(group = "androidx.compose.ui", module = "ui-text")
    exclude(group = "androidx.compose.foundation", module = "foundation")
    exclude(group = "androidx.compose.foundation", module = "foundation-android")
}
```

在 `gradle/libs.versions.toml` 中确认 `bom = "6.0.0"`；若模板写的是别的版本，改成 `6.0.0`。

- [ ] **Step 6: 验证构建**

```bash
./gradlew assembleDebug
```

Expected: `BUILD SUCCESSFUL`。若失败，先看是否为 androidx/pico Compose 重复类冲突——那说明 Step 5 的 `exclude` 块没生效。

- [ ] **Step 7: 配置项目上下文路由**

```bash
pico-cli project context doctor \
  --project /Users/yuqiaozhu/Documents/GitHub/VibeCodingApps/InkSpace \
  --plugin pico-spatial-agentic-tools \
  --tool claude-code \
  --fix --format json
```

Expected: `tool_status` 为 `SUCCESS`，项目根目录出现 `AGENTS.md`。

- [ ] **Step 8: Commit**

```bash
git add -A
git commit -m "chore: planar 模板脚手架，BOM 6.0.0，排除 androidx Compose"
```

---

## Task 2: 多模块骨架

**Files:**
- Create: `book-core/build.gradle.kts`、`book-android/build.gradle.kts`、`data/build.gradle.kts`
- Create: `book-core/src/test/kotlin/tech/illusion/inkspace/book/SmokeTest.kt`
- Modify: `settings.gradle.kts`、`app/build.gradle.kts`

**Interfaces:**
- Consumes: Task 1 的工程骨架
- Produces: `:book-core`（纯 JVM，可跑 `./gradlew :book-core:test`）、`:book-android`、`:data` 三个模块，且 `:app` 依赖它们

- [ ] **Step 1: 注册模块**

`settings.gradle.kts` 的 include 列表改为：

```kotlin
include(":app")
include(":book-core")
include(":book-android")
include(":data")
```

- [ ] **Step 2: 创建 `book-core/build.gradle.kts`（纯 JVM）**

```kotlin
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin { jvmToolchain(11) }

dependencies {
    implementation("com.github.albfernandez:juniversalchardet:2.4.0")
    testImplementation("junit:junit:4.13.2")
}
```

在 `gradle/libs.versions.toml` 的 `[plugins]` 中补上：

```toml
kotlin-jvm = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
```

- [ ] **Step 3: 写冒烟测试，证明纯 JVM 单测能跑**

创建 `book-core/src/test/kotlin/tech/illusion/inkspace/book/SmokeTest.kt`：

```kotlin
package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Test

class SmokeTest {
    @Test
    fun `jvm unit tests run`() {
        assertEquals(4, 2 + 2)
    }
}
```

- [ ] **Step 4: 跑测试**

```bash
./gradlew :book-core:test
```

Expected: `BUILD SUCCESSFUL`，1 个测试通过。**这一步的意义是证明纯 JVM 测试链路通了**——后面所有解析与分页的测试都靠它。

- [ ] **Step 5: 创建 `book-android/build.gradle.kts`**

```kotlin
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "tech.illusion.inkspace.book.android"
    compileSdk = 35
    defaultConfig { minSdk = 35 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
    buildFeatures { compose = true }
}

configurations.all {
    exclude(group = "androidx.compose.ui", module = "ui")
    exclude(group = "androidx.compose.ui", module = "ui-graphics")
    exclude(group = "androidx.compose.ui", module = "ui-text")
    exclude(group = "androidx.compose.foundation", module = "foundation")
    exclude(group = "androidx.compose.foundation", module = "foundation-android")
}

dependencies {
    api(project(":book-core"))
    implementation(platform(libs.bom))
    implementation(libs.foundation)
    implementation(libs.design)
}
```

在 `libs.versions.toml` 的 `[plugins]` 中补 `android-library = { id = "com.android.library", version.ref = "agp" }`。

- [ ] **Step 6: 创建 `data/build.gradle.kts`**

```kotlin
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "tech.illusion.inkspace.data"
    compileSdk = 35
    defaultConfig { minSdk = 35 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
}

dependencies {
    api(project(":book-core"))
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
}
```

在 `libs.versions.toml` 中补：

```toml
[versions]
ksp = "2.0.0-1.0.24"

[plugins]
ksp = { id = "com.google.devtools.ksp", version.ref = "ksp" }
```

并在根 `build.gradle.kts` 的 `plugins` 块加 `alias(libs.plugins.ksp) apply false` 与 `alias(libs.plugins.android.library) apply false`。

- [ ] **Step 7: 让 `:app` 依赖三个模块**

在 `app/build.gradle.kts` 的 `dependencies` 中追加：

```kotlin
implementation(project(":book-core"))
implementation(project(":book-android"))
implementation(project(":data"))
```

- [ ] **Step 8: 验证整体构建**

```bash
./gradlew assembleDebug :book-core:test
```

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 9: Commit**

```bash
git add -A
git commit -m "chore: 建立 book-core/book-android/data 三模块骨架"
```

---

## Task 3: 文档模型与锚点数学

**Files:**
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/Model.kt`
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/Anchor.kt`
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/BookIndex.kt`
- Test: `book-core/src/test/kotlin/tech/illusion/inkspace/book/BookIndexTest.kt`

**Interfaces:**
- Consumes: Task 2 的 `:book-core` 模块
- Produces:
  - `Anchor(blockIndex: Int, charOffset: Int) : Comparable<Anchor>`
  - `Block` 密封接口，成员 `Paragraph`、`Heading`、`Quote`、`CodeBlock`、`ImageBlock`，统一暴露 `val text: String`
  - `Chapter(title: String, startBlock: Int)`、`BookMeta`、`ParsedBook`
  - `BookIndex(blocks)`：`totalChars: Int`、`globalOffset(Anchor): Int`、`anchorAt(Int): Anchor`、`percent(Anchor): Float`、`chapterIndexOf(Anchor, List<Chapter>): Int`

- [ ] **Step 1: 写失败的测试**

创建 `book-core/src/test/kotlin/tech/illusion/inkspace/book/BookIndexTest.kt`：

```kotlin
package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Test

class BookIndexTest {

    // 三个块，长度分别为 5 / 3 / 4，全书共 12 字
    private val blocks = listOf(
        Paragraph("abcde"),
        Paragraph("fgh"),
        Paragraph("ijkl"),
    )
    private val index = BookIndex(blocks)

    @Test
    fun `totalChars sums all block lengths`() {
        assertEquals(12, index.totalChars)
    }

    @Test
    fun `globalOffset accumulates preceding blocks`() {
        assertEquals(0, index.globalOffset(Anchor(0, 0)))
        assertEquals(3, index.globalOffset(Anchor(0, 3)))
        assertEquals(5, index.globalOffset(Anchor(1, 0)))
        assertEquals(9, index.globalOffset(Anchor(2, 1)))
    }

    @Test
    fun `anchorAt is the inverse of globalOffset`() {
        assertEquals(Anchor(0, 0), index.anchorAt(0))
        assertEquals(Anchor(0, 3), index.anchorAt(3))
        assertEquals(Anchor(1, 0), index.anchorAt(5))
        assertEquals(Anchor(2, 1), index.anchorAt(9))
    }

    @Test
    fun `anchorAt clamps out of range input`() {
        assertEquals(Anchor(0, 0), index.anchorAt(-100))
        assertEquals(Anchor(2, 4), index.anchorAt(999))
    }

    @Test
    fun `percent is char based`() {
        assertEquals(0f, index.percent(Anchor(0, 0)), 0.0001f)
        assertEquals(0.5f, index.percent(Anchor(1, 1)), 0.0001f)
        assertEquals(1f, index.percent(Anchor(2, 4)), 0.0001f)
    }

    @Test
    fun `empty book does not divide by zero`() {
        val empty = BookIndex(emptyList())
        assertEquals(0, empty.totalChars)
        assertEquals(0f, empty.percent(Anchor(0, 0)), 0.0001f)
        assertEquals(Anchor(0, 0), empty.anchorAt(10))
    }

    @Test
    fun `image blocks have zero length but still occupy an index`() {
        val withImage = BookIndex(listOf(Paragraph("ab"), ImageBlock("cover.jpg"), Paragraph("cd")))
        assertEquals(4, withImage.totalChars)
        assertEquals(2, withImage.globalOffset(Anchor(1, 0)))
        assertEquals(2, withImage.globalOffset(Anchor(2, 0)))
    }

    @Test
    fun `anchors compare in reading order`() {
        assertEquals(true, Anchor(0, 5) < Anchor(1, 0))
        assertEquals(true, Anchor(1, 2) < Anchor(1, 3))
        assertEquals(0, Anchor(2, 2).compareTo(Anchor(2, 2)))
    }

    @Test
    fun `chapterIndexOf finds the last chapter starting at or before the anchor`() {
        val chapters = listOf(
            Chapter("第一章", startBlock = 0),
            Chapter("第二章", startBlock = 2),
        )
        assertEquals(0, index.chapterIndexOf(Anchor(0, 0), chapters))
        assertEquals(0, index.chapterIndexOf(Anchor(1, 1), chapters))
        assertEquals(1, index.chapterIndexOf(Anchor(2, 0), chapters))
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

```bash
./gradlew :book-core:test --tests '*BookIndexTest*'
```

Expected: 编译失败，`Unresolved reference: BookIndex` / `Paragraph` / `Anchor`。

- [ ] **Step 3: 实现模型**

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/Model.kt`：

```kotlin
package tech.illusion.inkspace.book

/** 所有格式解析后收敛到的统一块流单元。`text` 的长度即该块在锚点坐标系中占据的字符数。 */
sealed interface Block {
    val text: String
}

data class Paragraph(override val text: String) : Block
data class Heading(val level: Int, override val text: String) : Block
data class Quote(override val text: String) : Block
data class CodeBlock(override val text: String) : Block

/** 图片不占字符，但占据一个块索引，这样锚点在图片前后仍能稳定表达。 */
data class ImageBlock(val ref: String) : Block {
    override val text: String get() = ""
}

enum class BookFormat { TXT, MARKDOWN, EPUB, PDF }

data class Chapter(val title: String, val startBlock: Int)

data class BookMeta(
    val title: String,
    val author: String? = null,
    val format: BookFormat,
    val coverPath: String? = null,
    val charset: String? = null,
)

data class ParsedBook(
    val meta: BookMeta,
    val chapters: List<Chapter>,
    val blocks: List<Block>,
)
```

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/Anchor.kt`：

```kotlin
package tech.illusion.inkspace.book

/**
 * 全应用唯一的位置坐标系：第几个块、块内第几个字符。
 *
 * 它不绑定渲染方式，因此翻页/滚动切换、改字号、换字体都不会使其失效。
 * 任何位置信息都不得以页码或像素偏移的形式持久化。
 */
data class Anchor(val blockIndex: Int, val charOffset: Int) : Comparable<Anchor> {
    override fun compareTo(other: Anchor): Int =
        if (blockIndex != other.blockIndex) blockIndex.compareTo(other.blockIndex)
        else charOffset.compareTo(other.charOffset)

    companion object {
        val START = Anchor(0, 0)
    }
}
```

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/BookIndex.kt`：

```kotlin
package tech.illusion.inkspace.book

/**
 * 锚点数学。预计算每个块的起始全局偏移，使 [globalOffset] 与 [anchorAt] 都是 O(1)/O(log n)。
 */
class BookIndex(private val blocks: List<Block>) {

    /** prefix[i] = 前 i 个块的字符总数；长度为 blocks.size + 1 */
    private val prefix: IntArray = IntArray(blocks.size + 1).also { arr ->
        for (i in blocks.indices) arr[i + 1] = arr[i] + blocks[i].text.length
    }

    val totalChars: Int get() = prefix.last()

    fun globalOffset(anchor: Anchor): Int {
        if (blocks.isEmpty()) return 0
        val bi = anchor.blockIndex.coerceIn(0, blocks.lastIndex)
        val co = anchor.charOffset.coerceIn(0, blocks[bi].text.length)
        return prefix[bi] + co
    }

    fun anchorAt(globalOffset: Int): Anchor {
        if (blocks.isEmpty()) return Anchor.START
        val target = globalOffset.coerceIn(0, totalChars)
        // 找到最后一个 prefix[i] <= target 的块，跳过零长度块使锚点落在有内容的块上
        var lo = 0
        var hi = blocks.lastIndex
        var found = 0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (prefix[mid] <= target) { found = mid; lo = mid + 1 } else { hi = mid - 1 }
        }
        while (found < blocks.lastIndex && blocks[found].text.isEmpty()) found++
        return Anchor(found, target - prefix[found])
    }

    fun percent(anchor: Anchor): Float =
        if (totalChars == 0) 0f else globalOffset(anchor).toFloat() / totalChars

    /** 返回起始块号不晚于 anchor 的最后一个章节的下标；无章节时返回 0。 */
    fun chapterIndexOf(anchor: Anchor, chapters: List<Chapter>): Int {
        if (chapters.isEmpty()) return 0
        var result = 0
        for (i in chapters.indices) {
            if (chapters[i].startBlock <= anchor.blockIndex) result = i else break
        }
        return result
    }
}
```

- [ ] **Step 4: 跑测试确认通过**

```bash
./gradlew :book-core:test --tests '*BookIndexTest*'
```

Expected: 9 个测试全部 PASS。

- [ ] **Step 5: Commit**

```bash
git add book-core/
git commit -m "feat(book-core): 块流文档模型与 Anchor 锚点数学"
```

---

## Task 4: 字符集探测

**Files:**
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/CharsetDetector.kt`
- Test: `book-core/src/test/kotlin/tech/illusion/inkspace/book/CharsetDetectorTest.kt`

**Interfaces:**
- Consumes: Task 2 的 juniversalchardet 依赖
- Produces: `object CharsetDetector { fun detect(bytes: ByteArray): java.nio.charset.Charset }`

中文 TXT 大量是 GBK/GB18030，按 UTF-8 读会整本乱码——这是 TXT 阅读体验的头号杀手，所以单独成任务并单独测试。

- [ ] **Step 1: 写失败的测试**

创建 `book-core/src/test/kotlin/tech/illusion/inkspace/book/CharsetDetectorTest.kt`：

```kotlin
package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.charset.Charset

class CharsetDetectorTest {

    private val sample = "第一章 风雪山神庙。林冲提着花枪，挑着酒葫芦，踏着那瑞雪，迎着北风，飞也似奔到草料场。"

    @Test
    fun `detects GBK encoded chinese text`() {
        val bytes = sample.toByteArray(Charset.forName("GBK"))
        val detected = CharsetDetector.detect(bytes)
        // GBK 与 GB18030 是同族，探测器可能返回任一个，两者都能正确解码 GBK 字节
        assertEquals(sample, String(bytes, detected))
    }

    @Test
    fun `detects UTF-8 encoded chinese text`() {
        val bytes = sample.toByteArray(Charsets.UTF_8)
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(bytes))
    }

    @Test
    fun `strips UTF-8 BOM aware content correctly`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val bytes = bom + sample.toByteArray(Charsets.UTF_8)
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(bytes))
    }

    @Test
    fun `detects UTF-16LE`() {
        val bytes = sample.toByteArray(Charsets.UTF_16LE)
        assertEquals(sample, String(bytes, CharsetDetector.detect(bytes)))
    }

    @Test
    fun `falls back to UTF-8 for empty input`() {
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(ByteArray(0)))
    }

    @Test
    fun `falls back to UTF-8 for pure ascii`() {
        assertEquals(Charsets.UTF_8, CharsetDetector.detect("hello world".toByteArray()))
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

```bash
./gradlew :book-core:test --tests '*CharsetDetectorTest*'
```

Expected: `Unresolved reference: CharsetDetector`。

- [ ] **Step 3: 实现**

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/CharsetDetector.kt`：

```kotlin
package tech.illusion.inkspace.book

import org.mozilla.universalchardet.UniversalDetector
import java.nio.charset.Charset

/**
 * 探测文本字节的字符集。探测不出结果时回落到 UTF-8。
 *
 * 探测器对纯 ASCII 不给结论（因为任何编码都能解），此时 UTF-8 是安全选择。
 */
object CharsetDetector {

    fun detect(bytes: ByteArray): Charset {
        if (bytes.isEmpty()) return Charsets.UTF_8

        val detector = UniversalDetector(null)
        detector.handleData(bytes, 0, bytes.size)
        detector.dataEnd()
        val name = detector.detectedCharset
        detector.reset()

        if (name.isNullOrBlank()) return Charsets.UTF_8
        return runCatching { Charset.forName(name) }.getOrDefault(Charsets.UTF_8)
    }
}
```

- [ ] **Step 4: 跑测试确认通过**

```bash
./gradlew :book-core:test --tests '*CharsetDetectorTest*'
```

Expected: 6 个测试全部 PASS。若 GBK 那条失败，检查 juniversalchardet 依赖是否真的进了 classpath。

- [ ] **Step 5: Commit**

```bash
git add book-core/
git commit -m "feat(book-core): TXT 字符集探测，GBK/UTF-8/UTF-16 全覆盖"
```

---

## Task 5: TXT 章节切分

**Files:**
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/ChapterSplitter.kt`
- Test: `book-core/src/test/kotlin/tech/illusion/inkspace/book/ChapterSplitterTest.kt`

**Interfaces:**
- Consumes: `Chapter`（Task 3）
- Produces: `object ChapterSplitter { fun split(paragraphs: List<String>, fallbackParagraphsPerSection: Int = 200): List<Chapter> }`
  —— 入参是已按空行切好的段落列表，返回值中 `Chapter.startBlock` 即段落下标

- [ ] **Step 1: 写失败的测试**

创建 `book-core/src/test/kotlin/tech/illusion/inkspace/book/ChapterSplitterTest.kt`：

```kotlin
package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterSplitterTest {

    @Test
    fun `splits on chinese numeral chapter headings`() {
        val paragraphs = listOf(
            "第一章 初见",
            "正文正文正文",
            "第二章 重逢",
            "正文正文",
        )
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(2, chapters.size)
        assertEquals("第一章 初见", chapters[0].title)
        assertEquals(0, chapters[0].startBlock)
        assertEquals("第二章 重逢", chapters[1].title)
        assertEquals(2, chapters[1].startBlock)
    }

    @Test
    fun `splits on arabic numeral chapter headings`() {
        val paragraphs = listOf("第1章 开端", "正文", "第12章 终局", "正文")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(2, chapters.size)
        assertEquals(2, chapters[1].startBlock)
    }

    @Test
    fun `splits on 节 回 卷 headings`() {
        val paragraphs = listOf("第一卷 少年", "正文", "第三回 遇险", "正文", "第二节 小结", "正文")
        assertEquals(3, ChapterSplitter.split(paragraphs).size)
    }

    @Test
    fun `splits on english chapter headings`() {
        val paragraphs = listOf("Chapter 1", "body", "CHAPTER 27", "body")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(2, chapters.size)
        assertEquals("CHAPTER 27", chapters[1].title)
    }

    @Test
    fun `does not treat a long paragraph mentioning 第一章 as a heading`() {
        // 章节标题必须独占一段且足够短，否则正文里提到"第一章"就会被误切
        val paragraphs = listOf(
            "他翻开书，第一章 讲的是风雪山神庙的故事，读起来很有意思，于是他继续往下读了很久很久。",
            "正文",
        )
        assertEquals(1, ChapterSplitter.split(paragraphs).size)
        assertEquals("第 1 节", ChapterSplitter.split(paragraphs)[0].title)
    }

    @Test
    fun `falls back to fixed size sections when no headings found`() {
        val paragraphs = List(250) { "正文$it" }
        val chapters = ChapterSplitter.split(paragraphs, fallbackParagraphsPerSection = 100)
        assertEquals(3, chapters.size)
        assertEquals("第 1 节", chapters[0].title)
        assertEquals(0, chapters[0].startBlock)
        assertEquals(100, chapters[1].startBlock)
        assertEquals(200, chapters[2].startBlock)
    }

    @Test
    fun `first chapter starts at block zero even if heading appears later`() {
        // 开头有序言但没有章节标题时，第 0 块必须属于某个章节，否则跳转会落空
        val paragraphs = listOf("序言正文", "第一章 开始", "正文")
        val chapters = ChapterSplitter.split(paragraphs)
        assertEquals(0, chapters.first().startBlock)
        assertEquals(2, chapters.size)
    }

    @Test
    fun `empty input yields no chapters`() {
        assertEquals(emptyList<Chapter>(), ChapterSplitter.split(emptyList()))
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

```bash
./gradlew :book-core:test --tests '*ChapterSplitterTest*'
```

Expected: `Unresolved reference: ChapterSplitter`。

- [ ] **Step 3: 实现**

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/ChapterSplitter.kt`：

```kotlin
package tech.illusion.inkspace.book

/**
 * TXT 没有结构化目录，只能靠标题正则切分。
 *
 * 关键约束：标题必须**独占一段且足够短**。否则正文里出现"第一章"字样就会被误判成章节，
 * 在长篇小说里这种误切会产生几百个假章节，目录直接不可用。
 */
object ChapterSplitter {

    private const val MAX_HEADING_LENGTH = 30

    private val HEADING_PATTERNS = listOf(
        Regex("""^第[0-9零一二三四五六七八九十百千万]+[章节回卷篇].*$"""),
        Regex("""^chapter\s+\d+.*$""", RegexOption.IGNORE_CASE),
    )

    fun split(paragraphs: List<String>, fallbackParagraphsPerSection: Int = 200): List<Chapter> {
        if (paragraphs.isEmpty()) return emptyList()

        val found = mutableListOf<Chapter>()
        paragraphs.forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.length <= MAX_HEADING_LENGTH && HEADING_PATTERNS.any { it.matches(line) }) {
                found += Chapter(title = line, startBlock = index)
            }
        }

        if (found.isEmpty()) return fixedSections(paragraphs.size, fallbackParagraphsPerSection)

        // 首个标题之前的内容（序言等）必须归属某个章节，否则跳转到书首会落空
        if (found.first().startBlock != 0) {
            found.add(0, Chapter(title = "第 1 节", startBlock = 0))
        }
        return found
    }

    private fun fixedSections(total: Int, perSection: Int): List<Chapter> {
        val size = perSection.coerceAtLeast(1)
        return (0 until total step size).mapIndexed { i, start ->
            Chapter(title = "第 ${i + 1} 节", startBlock = start)
        }
    }
}
```

- [ ] **Step 4: 跑测试确认通过**

```bash
./gradlew :book-core:test --tests '*ChapterSplitterTest*'
```

Expected: 8 个测试全部 PASS。

- [ ] **Step 5: Commit**

```bash
git add book-core/
git commit -m "feat(book-core): TXT 章节切分，含误切防护与固定分节回退"
```

---

## Task 6: TxtParser

**Files:**
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/BookParser.kt`
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/TxtParser.kt`
- Test: `book-core/src/test/kotlin/tech/illusion/inkspace/book/TxtParserTest.kt`

**Interfaces:**
- Consumes: `CharsetDetector`（Task 4）、`ChapterSplitter`（Task 5）、`ParsedBook`/`Block`（Task 3）
- Produces:
  - `interface BookParser { fun sniff(file: File): Boolean; fun parseMeta(file: File): BookMeta; fun parse(file: File): ParsedBook }`
  - `class TxtParser : BookParser`

- [ ] **Step 1: 写失败的测试**

创建 `book-core/src/test/kotlin/tech/illusion/inkspace/book/TxtParserTest.kt`：

```kotlin
package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset

class TxtParserTest {

    @get:Rule val temp = TemporaryFolder()

    private val parser = TxtParser()

    private fun writeTxt(name: String, content: String, charset: Charset = Charsets.UTF_8): File =
        temp.newFile(name).apply { writeBytes(content.toByteArray(charset)) }

    @Test
    fun `parses paragraphs split by blank lines`() {
        val file = writeTxt("a.txt", "第一段\n\n第二段\n\n\n第三段\n")
        val book = parser.parse(file)
        assertEquals(3, book.blocks.size)
        assertEquals("第一段", book.blocks[0].text)
        assertEquals("第三段", book.blocks[2].text)
    }

    @Test
    fun `treats every non blank line as a paragraph when there are no blank lines`() {
        // 很多中文 TXT 每行就是一段，没有空行分隔
        val file = writeTxt("b.txt", "第一段\n第二段\n第三段\n")
        val book = parser.parse(file)
        assertEquals(3, book.blocks.size)
    }

    @Test
    fun `decodes GBK content correctly`() {
        val text = "第一章 风雪\n\n林冲提着花枪。"
        val file = writeTxt("gbk.txt", text, Charset.forName("GBK"))
        val book = parser.parse(file)
        assertEquals("第一章 风雪", book.blocks[0].text)
        assertEquals("林冲提着花枪。", book.blocks[1].text)
    }

    @Test
    fun `produces chapters from headings`() {
        val file = writeTxt("c.txt", "第一章 甲\n\n正文\n\n第二章 乙\n\n正文")
        val book = parser.parse(file)
        assertEquals(2, book.chapters.size)
        assertEquals(0, book.chapters[0].startBlock)
        assertEquals(2, book.chapters[1].startBlock)
    }

    @Test
    fun `meta title falls back to file name without extension`() {
        val file = writeTxt("水浒传.txt", "正文")
        assertEquals("水浒传", parser.parseMeta(file).title)
        assertEquals(BookFormat.TXT, parser.parseMeta(file).format)
    }

    @Test
    fun `meta records detected charset`() {
        val file = writeTxt("gbk2.txt", "第一章 风雪山神庙的故事", Charset.forName("GBK"))
        assertTrue(parser.parseMeta(file).charset!!.uppercase().startsWith("GB"))
    }

    @Test
    fun `sniff accepts decodable text and rejects binary`() {
        assertTrue(parser.sniff(writeTxt("t.txt", "普通文本内容")))

        val binary = temp.newFile("x.txt")
        binary.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x00, 0x03, 0x00, 0x00, 0x04))
        assertEquals(false, parser.sniff(binary))
    }

    @Test
    fun `trims trailing whitespace and drops blank paragraphs`() {
        val file = writeTxt("d.txt", "  第一段  \n\n   \n\n第二段\n")
        val book = parser.parse(file)
        assertEquals(2, book.blocks.size)
        assertEquals("第一段", book.blocks[0].text)
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

```bash
./gradlew :book-core:test --tests '*TxtParserTest*'
```

Expected: `Unresolved reference: TxtParser`。

- [ ] **Step 3: 实现解析器接口**

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/BookParser.kt`：

```kotlin
package tech.illusion.inkspace.book

import java.io.File

/**
 * 所有格式的统一解析契约。新增格式 = 新增一个实现，上层零改动。
 */
interface BookParser {
    /** 依据文件头内容判断能否解析，**不看扩展名**——网络来源的文件扩展名经常是错的。 */
    fun sniff(file: File): Boolean

    /** 快路径：导入时调用，只取书库卡片需要的元数据。 */
    fun parseMeta(file: File): BookMeta

    /** 慢路径：首次打开时调用，产出完整块流。 */
    fun parse(file: File): ParsedBook
}
```

- [ ] **Step 4: 实现 TxtParser**

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/TxtParser.kt`：

```kotlin
package tech.illusion.inkspace.book

import java.io.File

class TxtParser : BookParser {

    /** sniff 只读文件头这么多字节，避免为了识别而读完整本大文件。 */
    private val sniffBytes = 4096

    override fun sniff(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val head = file.inputStream().use { input ->
            val buf = ByteArray(minOf(sniffBytes.toLong(), file.length()).toInt())
            input.read(buf)
            buf
        }
        // NUL 字节密集出现是二进制的强信号；UTF-16 文本也含 NUL，故按比例而非有无判断
        val nulRatio = head.count { it == 0.toByte() }.toFloat() / head.size
        return nulRatio < 0.3f
    }

    override fun parseMeta(file: File): BookMeta {
        val charset = CharsetDetector.detect(file.readBytesUpTo(sniffBytes))
        return BookMeta(
            title = file.nameWithoutExtension,
            format = BookFormat.TXT,
            charset = charset.name(),
        )
    }

    override fun parse(file: File): ParsedBook {
        val bytes = file.readBytes()
        val charset = CharsetDetector.detect(bytes)
        val text = String(bytes, charset).removePrefix("﻿")

        val paragraphs = splitParagraphs(text)
        val blocks: List<Block> = paragraphs.map { Paragraph(it) }
        val chapters = ChapterSplitter.split(paragraphs)

        return ParsedBook(
            meta = BookMeta(
                title = file.nameWithoutExtension,
                format = BookFormat.TXT,
                charset = charset.name(),
            ),
            chapters = chapters,
            blocks = blocks,
        )
    }

    /**
     * 有空行时按空行分段；整篇没有空行时（很多中文 TXT 是这样）退化为按行分段。
     */
    private fun splitParagraphs(text: String): List<String> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val byBlankLine = normalized.split(Regex("\n\\s*\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (byBlankLine.size > 1) return byBlankLine

        return normalized.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun File.readBytesUpTo(max: Int): ByteArray = inputStream().use { input ->
        val size = minOf(max.toLong(), length()).toInt()
        val buf = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buf, read, size - read)
            if (n <= 0) break
            read += n
        }
        if (read == size) buf else buf.copyOf(read)
    }
}
```

- [ ] **Step 5: 跑测试确认通过**

```bash
./gradlew :book-core:test --tests '*TxtParserTest*'
```

Expected: 8 个测试全部 PASS。

- [ ] **Step 6: Commit**

```bash
git add book-core/
git commit -m "feat(book-core): TxtParser，含 sniff 二进制识别与双模式分段"
```

---

## Task 7: 分页引擎（纯逻辑）

**Files:**
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/layout/LineBreaker.kt`
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/layout/Typography.kt`
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/layout/Page.kt`
- Create: `book-core/src/main/kotlin/tech/illusion/inkspace/book/layout/Paginator.kt`
- Test: `book-core/src/test/kotlin/tech/illusion/inkspace/book/layout/FakeLineBreaker.kt`
- Test: `book-core/src/test/kotlin/tech/illusion/inkspace/book/layout/PaginatorTest.kt`

**Interfaces:**
- Consumes: `Block`、`Anchor`（Task 3）
- Produces:
  - `interface LineBreaker { fun breakLines(text: String, typography: Typography, maxWidthPx: Float): List<Int>; fun lineHeightPx(typography: Typography): Float }`
  - `data class Typography(fontSizePx: Float, lineSpacingMultiplier: Float, paragraphSpacingPx: Float, fontFamilyId: String)`
  - `data class Viewport(widthPx: Float, heightPx: Float)`
  - `data class LineBox(blockIndex: Int, startChar: Int, endChar: Int)`
  - `data class Page(lines: List<LineBox>)`，含 `startAnchor: Anchor` / `endAnchor: Anchor`
  - `class Paginator(breaker: LineBreaker) { fun paginate(blocks: List<Block>, blockRange: IntRange, viewport: Viewport, typography: Typography): List<Page> }`

把断行抽象成接口、由外部注入，是本任务的核心设计：**分页算法因此可以在纯 JVM 下用一个"每个字符固定宽度"的 Fake 断行器做完全确定性的测试**，不需要设备、不需要 Compose。

- [ ] **Step 1: 写 Fake 断行器**

创建 `book-core/src/test/kotlin/tech/illusion/inkspace/book/layout/FakeLineBreaker.kt`：

```kotlin
package tech.illusion.inkspace.book.layout

/**
 * 测试用断行器：每个字符宽度恒等于 fontSizePx，行高恒等于 fontSizePx * lineSpacingMultiplier。
 * 由此每行容纳的字符数完全可预测，分页结果可断言。
 */
class FakeLineBreaker : LineBreaker {

    override fun breakLines(text: String, typography: Typography, maxWidthPx: Float): List<Int> {
        if (text.isEmpty()) return listOf(0)
        val perLine = (maxWidthPx / typography.fontSizePx).toInt().coerceAtLeast(1)
        val ends = mutableListOf<Int>()
        var pos = perLine
        while (pos < text.length) {
            ends += pos
            pos += perLine
        }
        ends += text.length
        return ends
    }

    override fun lineHeightPx(typography: Typography): Float =
        typography.fontSizePx * typography.lineSpacingMultiplier
}
```

- [ ] **Step 2: 写失败的测试**

创建 `book-core/src/test/kotlin/tech/illusion/inkspace/book/layout/PaginatorTest.kt`：

```kotlin
package tech.illusion.inkspace.book.layout

import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaginatorTest {

    // 字号 10px、行距 1.0 → 行高 10px；视口宽 100px → 每行 10 字；高 40px → 每页 4 行
    private val typography = Typography(
        fontSizePx = 10f,
        lineSpacingMultiplier = 1f,
        paragraphSpacingPx = 0f,
        fontFamilyId = "test",
    )
    private val viewport = Viewport(widthPx = 100f, heightPx = 40f)
    private val paginator = Paginator(FakeLineBreaker())

    private fun para(n: Int) = Paragraph("字".repeat(n))

    @Test
    fun `single short paragraph fits one page with one line`() {
        val pages = paginator.paginate(listOf(para(5)), 0..0, viewport, typography)
        assertEquals(1, pages.size)
        assertEquals(1, pages[0].lines.size)
        assertEquals(LineBox(0, 0, 5), pages[0].lines[0])
    }

    @Test
    fun `paragraph longer than one page splits across pages`() {
        // 65 字 → 7 行（6 行满 10 字 + 1 行 5 字）→ 每页 4 行 → 2 页
        val pages = paginator.paginate(listOf(para(65)), 0..0, viewport, typography)
        assertEquals(2, pages.size)
        assertEquals(4, pages[0].lines.size)
        assertEquals(3, pages[1].lines.size)
        assertEquals(LineBox(0, 0, 10), pages[0].lines[0])
        assertEquals(LineBox(0, 40, 50), pages[1].lines[0])
        assertEquals(LineBox(0, 60, 65), pages[1].lines[2])
    }

    @Test
    fun `multiple paragraphs pack onto the same page`() {
        val pages = paginator.paginate(listOf(para(10), para(10)), 0..1, viewport, typography)
        assertEquals(1, pages.size)
        assertEquals(2, pages[0].lines.size)
        assertEquals(LineBox(0, 0, 10), pages[0].lines[0])
        assertEquals(LineBox(1, 0, 10), pages[0].lines[1])
    }

    @Test
    fun `paragraph spacing consumes vertical space`() {
        // 行高 10 + 段间距 10：两段各 1 行 → 10 + 10 + 10 = 30 <= 40 仍是一页
        // 三段各 1 行 → 10 + 10 + 10 + 10 + 10 = 50 > 40 → 两页
        val spaced = typography.copy(paragraphSpacingPx = 10f)
        val two = paginator.paginate(listOf(para(5), para(5)), 0..1, viewport, spaced)
        assertEquals(1, two.size)

        val three = paginator.paginate(listOf(para(5), para(5), para(5)), 0..2, viewport, spaced)
        assertEquals(2, three.size)
    }

    @Test
    fun `page anchors point at first and last character of the page`() {
        val pages = paginator.paginate(listOf(para(65)), 0..0, viewport, typography)
        assertEquals(Anchor(0, 0), pages[0].startAnchor)
        assertEquals(Anchor(0, 40), pages[0].endAnchor)
        assertEquals(Anchor(0, 40), pages[1].startAnchor)
        assertEquals(Anchor(0, 65), pages[1].endAnchor)
    }

    @Test
    fun `pagination is restricted to the requested block range`() {
        val blocks: List<Block> = listOf(para(10), para(10), para(10))
        val pages = paginator.paginate(blocks, 1..1, viewport, typography)
        assertEquals(1, pages.size)
        assertEquals(1, pages[0].lines.size)
        assertEquals(1, pages[0].lines[0].blockIndex)
    }

    @Test
    fun `empty block list yields a single empty page`() {
        val pages = paginator.paginate(emptyList(), IntRange.EMPTY, viewport, typography)
        assertEquals(1, pages.size)
        assertTrue(pages[0].lines.isEmpty())
    }

    @Test
    fun `viewport too short for even one line still yields one line per page`() {
        // 防死循环：视口高度小于一个行高时不能产出零行页面，否则翻页永远前进不了
        val tiny = Viewport(widthPx = 100f, heightPx = 5f)
        val pages = paginator.paginate(listOf(para(30)), 0..0, tiny, typography)
        assertEquals(3, pages.size)
        pages.forEach { assertEquals(1, it.lines.size) }
    }
}
```

- [ ] **Step 3: 跑测试确认失败**

```bash
./gradlew :book-core:test --tests '*PaginatorTest*'
```

Expected: `Unresolved reference: Paginator` / `Typography` / `Viewport`。

- [ ] **Step 4: 实现类型与算法**

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/layout/Typography.kt`：

```kotlin
package tech.illusion.inkspace.book.layout

data class Typography(
    val fontSizePx: Float,
    val lineSpacingMultiplier: Float,
    val paragraphSpacingPx: Float,
    val fontFamilyId: String,
)

data class Viewport(val widthPx: Float, val heightPx: Float)
```

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/layout/LineBreaker.kt`：

```kotlin
package tech.illusion.inkspace.book.layout

/**
 * 断行抽象。分页算法只依赖这个接口，从而与 Compose 完全解耦、可在纯 JVM 下测试。
 * 生产实现见 :book-android 的 ComposeLineBreaker。
 */
interface LineBreaker {
    /**
     * 把 [text] 按 [maxWidthPx] 断行，返回每行的**结束偏移（不含）**。
     * 最后一个元素恒为 text.length。空串返回 listOf(0)。
     */
    fun breakLines(text: String, typography: Typography, maxWidthPx: Float): List<Int>

    fun lineHeightPx(typography: Typography): Float
}
```

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/layout/Page.kt`：

```kotlin
package tech.illusion.inkspace.book.layout

import tech.illusion.inkspace.book.Anchor

/** 一行正文在块流坐标系中的范围。 */
data class LineBox(val blockIndex: Int, val startChar: Int, val endChar: Int)

data class Page(val lines: List<LineBox>) {

    val startAnchor: Anchor
        get() = lines.firstOrNull()?.let { Anchor(it.blockIndex, it.startChar) } ?: Anchor.START

    val endAnchor: Anchor
        get() = lines.lastOrNull()?.let { Anchor(it.blockIndex, it.endChar) } ?: Anchor.START
}
```

创建 `book-core/src/main/kotlin/tech/illusion/inkspace/book/layout/Paginator.kt`：

```kotlin
package tech.illusion.inkspace.book.layout

import tech.illusion.inkspace.book.Block

/**
 * 按章分页。全书一次性分页在大部头上不可接受（改一次字号要卡数秒），
 * 因此调用方只对当前章及相邻章调用本方法。
 */
class Paginator(private val breaker: LineBreaker) {

    fun paginate(
        blocks: List<Block>,
        blockRange: IntRange,
        viewport: Viewport,
        typography: Typography,
    ): List<Page> {
        val lineHeight = breaker.lineHeightPx(typography).coerceAtLeast(1f)
        val pages = mutableListOf<Page>()
        var current = mutableListOf<LineBox>()
        var used = 0f

        fun flush() {
            if (current.isNotEmpty()) {
                pages += Page(current.toList())
                current = mutableListOf()
                used = 0f
            }
        }

        for (blockIndex in blockRange) {
            if (blockIndex !in blocks.indices) continue
            val text = blocks[blockIndex].text
            if (text.isEmpty()) continue

            // 段间距只在页内已有内容时生效，避免页首出现空白顶头
            if (current.isNotEmpty()) {
                if (used + typography.paragraphSpacingPx + lineHeight > viewport.heightPx) {
                    flush()
                } else {
                    used += typography.paragraphSpacingPx
                }
            }

            val ends = breaker.breakLines(text, typography, viewport.widthPx)
            var lineStart = 0
            for (end in ends) {
                if (end <= lineStart) continue
                // 已有内容且放不下这一行 → 换页；页面为空时必须强行放下，否则永远前进不了
                if (current.isNotEmpty() && used + lineHeight > viewport.heightPx) flush()
                current += LineBox(blockIndex, lineStart, end)
                used += lineHeight
                lineStart = end
            }
        }

        flush()
        return if (pages.isEmpty()) listOf(Page(emptyList())) else pages
    }
}
```

- [ ] **Step 5: 跑测试确认通过**

```bash
./gradlew :book-core:test --tests '*PaginatorTest*'
```

Expected: 8 个测试全部 PASS。

- [ ] **Step 6: 跑全部 book-core 测试，确认没有回归**

```bash
./gradlew :book-core:test
```

Expected: 全部 PASS。

- [ ] **Step 7: Commit**

```bash
git add book-core/
git commit -m "feat(book-core): 按章分页引擎，断行抽象注入使其可在纯 JVM 下确定性测试"
```

---

## Task 8: Compose 断行器与页面渲染

**Files:**
- Create: `book-android/src/main/kotlin/tech/illusion/inkspace/book/android/ComposeLineBreaker.kt`
- Create: `book-android/src/main/kotlin/tech/illusion/inkspace/book/android/PageRenderer.kt`

**Interfaces:**
- Consumes: `LineBreaker`、`Typography`、`Page`、`LineBox`（Task 7）、`Block`（Task 3）
- Produces:
  - `class ComposeLineBreaker(measurer: TextMeasurer, density: Density) : LineBreaker`
  - `fun renderPage(page: Page, blocks: List<Block>, typography: Typography): AnnotatedString`

本任务没有单测：Compose 文本测量依赖 Android 运行时，用单测覆盖它性价比极低。它的正确性由 Task 12 的设备验收保证——**分页算法本身已在 Task 7 被完整测试，这里只是把真实的字宽喂进去。**

- [ ] **Step 1: 实现 ComposeLineBreaker**

创建 `book-android/src/main/kotlin/tech/illusion/inkspace/book/android/ComposeLineBreaker.kt`：

```kotlin
package tech.illusion.inkspace.book.android

import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import tech.illusion.inkspace.book.layout.LineBreaker
import tech.illusion.inkspace.book.layout.Typography

/**
 * 用 Compose 的 TextMeasurer 提供真实字宽下的断行位置。
 *
 * 注意：这里的断行结果必须与阅读页实际渲染时的断行一致，
 * 因此二者必须使用**同一份 TextStyle**——见 [textStyle]。
 */
class ComposeLineBreaker(
    private val measurer: TextMeasurer,
    private val fontSizeToSp: (Float) -> TextUnit = { it.sp },
) : LineBreaker {

    fun textStyle(typography: Typography): TextStyle = TextStyle(
        fontSize = fontSizeToSp(typography.fontSizePx),
        lineHeight = typography.lineSpacingMultiplier.em,
    )

    override fun breakLines(
        text: String,
        typography: Typography,
        maxWidthPx: Float,
    ): List<Int> {
        if (text.isEmpty()) return listOf(0)
        val result = measurer.measure(
            text = text,
            style = textStyle(typography),
            constraints = Constraints(maxWidth = maxWidthPx.toInt().coerceAtLeast(1)),
            softWrap = true,
        )
        return (0 until result.lineCount).map { result.getLineEnd(it, visibleEnd = true) }
            .let { ends -> if (ends.isEmpty() || ends.last() != text.length) ends + text.length else ends }
    }

    override fun lineHeightPx(typography: Typography): Float =
        typography.fontSizePx * typography.lineSpacingMultiplier
}
```

- [ ] **Step 2: 实现 PageRenderer**

创建 `book-android/src/main/kotlin/tech/illusion/inkspace/book/android/PageRenderer.kt`：

```kotlin
package tech.illusion.inkspace.book.android

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.sp
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.layout.Page
import tech.illusion.inkspace.book.layout.Typography

/**
 * 把一页的行框还原成可渲染的 AnnotatedString。
 *
 * 整页合成**单个** AnnotatedString 是刻意的：整页共享一个 TextLayoutResult，
 * 使 M3 的选区计算全部落在同一个坐标系里，无需跨 composable 拼接。
 */
fun renderPage(
    page: Page,
    blocks: List<Block>,
    typography: Typography,
): AnnotatedString = buildAnnotatedString {
    // 同一个块的连续行属于同一段，合并后交给 Compose 自行断行——
    // 断行位置与 ComposeLineBreaker 一致，因为二者用的是同一份 TextStyle。
    val segments = page.lines.groupBy { it.blockIndex }.toSortedMap()

    segments.entries.forEachIndexed { i, (blockIndex, lines) ->
        val block = blocks.getOrNull(blockIndex) ?: return@forEachIndexed
        val start = lines.first().startChar
        val end = lines.last().endChar
        val text = block.text.substring(
            start.coerceIn(0, block.text.length),
            end.coerceIn(0, block.text.length),
        )

        withStyle(
            ParagraphStyle(
                lineHeight = (typography.fontSizePx * typography.lineSpacingMultiplier).sp,
            ),
        ) {
            append(text)
        }
        if (i < segments.size - 1) append("\n")
    }
}
```

- [ ] **Step 3: 验证编译**

```bash
./gradlew :book-android:assembleDebug
```

Expected: `BUILD SUCCESSFUL`。若 `getLineEnd` 或 `Constraints` 报未解析，说明分叉版 Compose 的签名与官方不同——**这是 spec 第 11 节列的头号风险，命中了就立刻停下来报告实际签名，不要绕开。**

- [ ] **Step 4: Commit**

```bash
git add book-android/
git commit -m "feat(book-android): Compose 断行器与整页 AnnotatedString 渲染"
```

---

## Task 9: 阅读进度持久化

**Files:**
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/BookEntity.kt`
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/ProgressEntity.kt`
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/BookDao.kt`
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/ProgressDao.kt`
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/InkSpaceDatabase.kt`
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/ProgressRepository.kt`

**Interfaces:**
- Consumes: `Anchor`（Task 3）
- Produces:
  - `class ProgressRepository(dao: ProgressDao)`：
    - `suspend fun load(bookId: String): Anchor?`
    - `fun record(bookId: String, anchor: Anchor, percent: Float)` —— 只更新内存中的待写值，不落盘
    - `suspend fun flush()` —— 把待写值写入数据库
  - `InkSpaceDatabase.get(context): InkSpaceDatabase`

M1 只建 `books` 与 `progress` 两张表。划线、书签、分组表属于后续里程碑，此处**不要预建**。

- [ ] **Step 1: 定义实体**

创建 `data/src/main/kotlin/tech/illusion/inkspace/data/BookEntity.kt`：

```kotlin
package tech.illusion.inkspace.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "books")
data class BookEntity(
    @PrimaryKey val id: String,          // 文件内容哈希
    val title: String,
    val author: String?,
    val format: String,
    val filePath: String,
    val importedAt: Long,
    val lastReadAt: Long?,
)
```

创建 `data/src/main/kotlin/tech/illusion/inkspace/data/ProgressEntity.kt`：

```kotlin
package tech.illusion.inkspace.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 进度以 Anchor 的两个分量持久化。**不存页码**——页码依赖字号与视口，换了就失效。
 */
@Entity(tableName = "progress")
data class ProgressEntity(
    @PrimaryKey val bookId: String,
    val blockIndex: Int,
    val charOffset: Int,
    val percent: Float,
    val updatedAt: Long,
)
```

- [ ] **Step 2: 定义 DAO**

创建 `data/src/main/kotlin/tech/illusion/inkspace/data/BookDao.kt`：

```kotlin
package tech.illusion.inkspace.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface BookDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(book: BookEntity)

    @Query("SELECT * FROM books ORDER BY lastReadAt DESC, importedAt DESC")
    suspend fun all(): List<BookEntity>

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun byId(id: String): BookEntity?
}
```

创建 `data/src/main/kotlin/tech/illusion/inkspace/data/ProgressDao.kt`：

```kotlin
package tech.illusion.inkspace.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ProgressDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(progress: ProgressEntity)

    @Query("SELECT * FROM progress WHERE bookId = :bookId")
    suspend fun byBook(bookId: String): ProgressEntity?
}
```

- [ ] **Step 3: 定义数据库**

创建 `data/src/main/kotlin/tech/illusion/inkspace/data/InkSpaceDatabase.kt`：

```kotlin
package tech.illusion.inkspace.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [BookEntity::class, ProgressEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class InkSpaceDatabase : RoomDatabase() {

    abstract fun bookDao(): BookDao
    abstract fun progressDao(): ProgressDao

    companion object {
        @Volatile private var instance: InkSpaceDatabase? = null

        fun get(context: Context): InkSpaceDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    InkSpaceDatabase::class.java,
                    "inkspace.db",
                ).build().also { instance = it }
            }
    }
}
```

- [ ] **Step 4: 实现进度仓库**

创建 `data/src/main/kotlin/tech/illusion/inkspace/data/ProgressRepository.kt`：

```kotlin
package tech.illusion.inkspace.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tech.illusion.inkspace.book.Anchor

/**
 * 进度读写。
 *
 * 翻页可能每秒发生数次，每次都写盘既浪费又拖慢翻页。因此 [record] 只更新内存待写值，
 * 由调用方在定时器与 onPause 时调用 [flush] 落盘——摘下头显直接断电也最多丢一个 flush 周期。
 */
class ProgressRepository(private val dao: ProgressDao) {

    private data class Pending(val bookId: String, val anchor: Anchor, val percent: Float)

    private val mutex = Mutex()
    @Volatile private var pending: Pending? = null

    suspend fun load(bookId: String): Anchor? =
        dao.byBook(bookId)?.let { Anchor(it.blockIndex, it.charOffset) }

    fun record(bookId: String, anchor: Anchor, percent: Float) {
        pending = Pending(bookId, anchor, percent)
    }

    suspend fun flush() {
        val snapshot = pending ?: return
        mutex.withLock {
            dao.upsert(
                ProgressEntity(
                    bookId = snapshot.bookId,
                    blockIndex = snapshot.anchor.blockIndex,
                    charOffset = snapshot.anchor.charOffset,
                    percent = snapshot.percent,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            if (pending == snapshot) pending = null
        }
    }
}
```

- [ ] **Step 5: 验证编译**

```bash
./gradlew :data:assembleDebug
```

Expected: `BUILD SUCCESSFUL`，KSP 生成 Room 实现类无报错。

- [ ] **Step 6: Commit**

```bash
git add data/
git commit -m "feat(data): Room 书籍与进度表，进度按 Anchor 持久化并做写入合并"
```

---

## Task 10: 阅读页

**Files:**
- Create: `app/src/main/kotlin/tech/illusion/inkspace/ui/theme/InkTheme.kt`
- Create: `app/src/main/kotlin/tech/illusion/inkspace/ui/reader/ReaderViewModel.kt`
- Create: `app/src/main/kotlin/tech/illusion/inkspace/ui/reader/PageSurface.kt`
- Create: `app/src/main/kotlin/tech/illusion/inkspace/ui/reader/ReaderScreen.kt`

**Interfaces:**
- Consumes: `Paginator`、`Page`、`Typography`、`Viewport`（Task 7）、`ComposeLineBreaker`、`renderPage`（Task 8）、`ProgressRepository`（Task 9）、`TxtParser`、`BookIndex`（Task 3/6）
- Produces:
  - `class ReaderViewModel(parsed: ParsedBook, progressRepo: ProgressRepository, bookId: String)`，公开成员：
    - `val state: StateFlow<ReaderState>`
    - `fun onLayoutChanged(paginator: Paginator, viewport: Viewport, typography: Typography)`
    - `fun nextPage()` / `fun prevPage()`
    - `suspend fun restore()` / `suspend fun flush()`
  - `data class ReaderState(page: Page?, chapterTitle: String, pageInChapter: Int, pagesInChapter: Int, percent: Float)`
  - `@Composable fun ReaderScreen(vm: ReaderViewModel, blocks: List<Block>, typography: Typography, modifier: Modifier = Modifier)`
  - `@Composable fun PageSurface(page, blocks, typography, textStyle, onPrev, onNext, modifier)`
  - `@Composable fun InkTheme(paper: InkPaper = PaperLight, content: @Composable () -> Unit)`、`LocalInkPaper`

- [ ] **Step 1: 主题**

创建 `app/src/main/kotlin/tech/illusion/inkspace/ui/theme/InkTheme.kt`：

```kotlin
package tech.illusion.inkspace.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.pico.spatial.ui.design.PicoTheme

/** 纸质静默：正文区是一块不透明的"纸"，不使用 backgroundMaterial。 */
data class InkPaper(
    val background: Color,
    val ink: Color,
)

val PaperLight = InkPaper(background = Color(0xFFF7F4EC), ink = Color(0xFF23201B))
val PaperSepia = InkPaper(background = Color(0xFFF2E5CE), ink = Color(0xFF3B3126))
val PaperNight = InkPaper(background = Color(0xFF15161A), ink = Color(0xFFC8C6C0))

val LocalInkPaper = staticCompositionLocalOf { PaperLight }

@Composable
fun InkTheme(paper: InkPaper = PaperLight, content: @Composable () -> Unit) {
    PicoTheme {
        androidx.compose.runtime.CompositionLocalProvider(LocalInkPaper provides paper) {
            content()
        }
    }
}
```

- [ ] **Step 2: 阅读状态机**

创建 `app/src/main/kotlin/tech/illusion/inkspace/ui/reader/ReaderViewModel.kt`：

```kotlin
package tech.illusion.inkspace.ui.reader

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tech.illusion.inkspace.book.Anchor
import tech.illusion.inkspace.book.BookIndex
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.layout.Page
import tech.illusion.inkspace.book.layout.Paginator
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.book.layout.Viewport
import tech.illusion.inkspace.data.ProgressRepository

data class ReaderState(
    val page: Page? = null,
    val chapterTitle: String = "",
    val pageInChapter: Int = 0,
    val pagesInChapter: Int = 0,
    val percent: Float = 0f,
)

/**
 * 阅读状态机。持有当前章的分页结果与当前锚点。
 *
 * 唯一的位置真相是 [anchor]；页码是它的派生量。视口或排版变化时重新分页，
 * 再用同一个锚点找回所在页——这就是"改字号不丢位置"的实现。
 */
class ReaderViewModel(
    private val parsed: ParsedBook,
    private val progressRepo: ProgressRepository,
    private val bookId: String,
) {
    private val index = BookIndex(parsed.blocks)
    private val _state = MutableStateFlow(ReaderState())
    val state: StateFlow<ReaderState> = _state.asStateFlow()

    private var anchor: Anchor = Anchor.START
    private var pages: List<Page> = emptyList()
    private var chapterIndex: Int = 0

    private var paginator: Paginator? = null
    private var viewport: Viewport? = null
    private var typography: Typography? = null

    fun onLayoutChanged(paginator: Paginator, viewport: Viewport, typography: Typography) {
        this.paginator = paginator
        this.viewport = viewport
        this.typography = typography
        repaginate()
    }

    suspend fun restore() {
        anchor = progressRepo.load(bookId) ?: Anchor.START
        repaginate()
    }

    suspend fun flush() = progressRepo.flush()

    fun nextPage() {
        val current = currentPageIndex()
        if (current < pages.lastIndex) {
            anchor = pages[current + 1].startAnchor
            publish()
        } else if (chapterIndex < parsed.chapters.lastIndex) {
            chapterIndex++
            anchor = Anchor(parsed.chapters[chapterIndex].startBlock, 0)
            repaginate()
        }
    }

    fun prevPage() {
        val current = currentPageIndex()
        if (current > 0) {
            anchor = pages[current - 1].startAnchor
            publish()
        } else if (chapterIndex > 0) {
            chapterIndex--
            anchor = Anchor(parsed.chapters[chapterIndex].startBlock, 0)
            repaginate()
            // 跳到上一章的最后一页
            if (pages.isNotEmpty()) {
                anchor = pages.last().startAnchor
                publish()
            }
        }
    }

    private fun repaginate() {
        val p = paginator ?: return
        val vp = viewport ?: return
        val ty = typography ?: return

        chapterIndex = index.chapterIndexOf(anchor, parsed.chapters)
        val start = parsed.chapters.getOrNull(chapterIndex)?.startBlock ?: 0
        val end = parsed.chapters.getOrNull(chapterIndex + 1)?.startBlock?.minus(1)
            ?: parsed.blocks.lastIndex

        pages = p.paginate(parsed.blocks, start..end, vp, ty)
        publish()
    }

    /** 找到包含当前锚点的页；锚点落在页边界时归属后一页。 */
    private fun currentPageIndex(): Int {
        if (pages.isEmpty()) return 0
        val found = pages.indexOfLast { it.startAnchor <= anchor }
        return found.coerceAtLeast(0)
    }

    private fun publish() {
        val pageIdx = currentPageIndex()
        val percent = index.percent(anchor)
        progressRepo.record(bookId, anchor, percent)
        _state.value = ReaderState(
            page = pages.getOrNull(pageIdx),
            chapterTitle = parsed.chapters.getOrNull(chapterIndex)?.title.orEmpty(),
            pageInChapter = pageIdx + 1,
            pagesInChapter = pages.size,
            percent = percent,
        )
    }
}
```

- [ ] **Step 3: 单页正文与翻页热区**

创建 `app/src/main/kotlin/tech/illusion/inkspace/ui/reader/PageSurface.kt`：

```kotlin
package tech.illusion.inkspace.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.foundation.text.BasicText
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.android.renderPage
import tech.illusion.inkspace.book.layout.Page
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.ui.theme.LocalInkPaper

/**
 * 正文区。刻意不使用 backgroundMaterial——透出的环境纹理会破坏长文阅读所需的稳定对比度。
 */
@Composable
fun PageSurface(
    page: Page,
    blocks: List<Block>,
    typography: Typography,
    textStyle: TextStyle,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val paper = LocalInkPaper.current
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(paper.background)
            .pointerInput(page) {
                detectTapGestures { offset ->
                    when {
                        offset.x < size.width * 0.25f -> onPrev()
                        offset.x > size.width * 0.75f -> onNext()
                        else -> Unit
                    }
                }
            }
            .padding(horizontal = 48.dp, vertical = 40.dp),
    ) {
        BasicText(
            text = renderPage(page, blocks, typography),
            style = textStyle.copy(color = paper.ink),
        )
    }
}
```

**注意**：`BasicText` 的导入路径以分叉版 SpatialUI 实际提供的为准。若 `com.pico.spatial.ui.foundation.text.BasicText` 不存在，先在 StoryPico 中 `grep -rn "BasicText" ` 找到正确路径再改，**不要改用 Material 的 `Text`**。

- [ ] **Step 4: 阅读页容器**

创建 `app/src/main/kotlin/tech/illusion/inkspace/ui/reader/ReaderScreen.kt`：

```kotlin
package tech.illusion.inkspace.ui.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.Text
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.android.ComposeLineBreaker
import tech.illusion.inkspace.book.layout.Paginator
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.book.layout.Viewport

@Composable
fun ReaderScreen(
    vm: ReaderViewModel,
    blocks: List<Block>,
    typography: Typography,
    modifier: Modifier = Modifier,
) {
    val state by vm.state.collectAsState()
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val breaker = remember(measurer) {
        ComposeLineBreaker(measurer) { px -> with(density) { px.toSp() } }
    }
    val paginator = remember(breaker) { Paginator(breaker) }

    Column(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { size ->
                    // 减去 PageSurface 的内边距，得到真正的文本可用区
                    val hPad = with(density) { 96.dp.toPx() }
                    val vPad = with(density) { 80.dp.toPx() }
                    vm.onLayoutChanged(
                        paginator,
                        Viewport(
                            widthPx = (size.width - hPad).coerceAtLeast(1f),
                            heightPx = (size.height - vPad).coerceAtLeast(1f),
                        ),
                        typography,
                    )
                },
        ) {
            state.page?.let { page ->
                PageSurface(
                    page = page,
                    blocks = blocks,
                    typography = typography,
                    textStyle = breaker.textStyle(typography),
                    onPrev = vm::prevPage,
                    onNext = vm::nextPage,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = state.chapterTitle)
            Text(
                text = "${state.pageInChapter}/${state.pagesInChapter} · " +
                    "${(state.percent * 100).toInt()}%",
            )
        }
    }

    LaunchedEffect(vm) { vm.restore() }
}
```

**注意**：`com.pico.spatial.ui.design.Text` 的实际导入路径同样以 SDK 为准，参照 StoryPico 中的用法。

- [ ] **Step 5: 验证编译**

```bash
./gradlew assembleDebug
```

Expected: `BUILD SUCCESSFUL`。导入路径若报错，按 Step 3/4 的注意事项从 StoryPico 里查正确的 SpatialUI 符号，**禁止回退到 Material**。

- [ ] **Step 6: Commit**

```bash
git add app/
git commit -m "feat(app): 阅读页、纸质主题与翻页热区"
```

---

## Task 11: 开发用书架与进度落盘

**Files:**
- Create: `app/src/main/kotlin/tech/illusion/inkspace/AppGraph.kt`
- Create: `app/src/main/kotlin/tech/illusion/inkspace/ui/shelf/DevShelfScreen.kt`
- Modify: `app/src/main/kotlin/tech/illusion/inkspace/MainActivity.kt`

**Interfaces:**
- Consumes: `TxtParser`（Task 6）、`ProgressRepository`/`InkSpaceDatabase`（Task 9）、`ReaderViewModel`/`ReaderScreen`（Task 10）
- Produces: 可运行的应用：启动 → 书架列表 → 点开一本 → 阅读 → 返回

M1 没有导入通道（属 M2），所以书架直接扫 `context.getExternalFilesDir(null)` 目录下的 `.txt`。
这个路径 **adb push 即可写入且无需任何权限**，是最短的验证路径。
`DevShelfScreen` 在 M2 会被真正的书库页整体替换——**不要在它上面投入打磨成本**。

- [ ] **Step 1: 依赖装配**

创建 `app/src/main/kotlin/tech/illusion/inkspace/AppGraph.kt`：

```kotlin
package tech.illusion.inkspace

import android.content.Context
import tech.illusion.inkspace.book.TxtParser
import tech.illusion.inkspace.data.InkSpaceDatabase
import tech.illusion.inkspace.data.ProgressRepository

/** 手写依赖装配。不引 Hilt，避免与分叉版 Compose 的注解处理器冲突。 */
class AppGraph(context: Context) {
    private val db = InkSpaceDatabase.get(context)
    val progressRepository = ProgressRepository(db.progressDao())
    val txtParser = TxtParser()
}
```

- [ ] **Step 2: 开发用书架**

创建 `app/src/main/kotlin/tech/illusion/inkspace/ui/shelf/DevShelfScreen.kt`：

```kotlin
package tech.illusion.inkspace.ui.shelf

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import java.io.File

/**
 * M1 的临时入口：列出 getExternalFilesDir 下的 .txt。
 * 用 `adb push book.txt /sdcard/Android/data/tech.illusion.inkspace/files/` 放书。
 * M2 会用真正的书库页替换它。
 */
@Composable
fun DevShelfScreen(onOpen: (File) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val files = (context.getExternalFilesDir(null)?.listFiles() ?: emptyArray())
        .filter { it.isFile && it.extension.equals("txt", ignoreCase = true) }
        .sortedBy { it.name }

    Column(modifier = modifier.fillMaxSize().padding(32.dp)) {
        Text(text = "书架（开发版）")
        if (files.isEmpty()) {
            Text(text = "没有找到 txt。用 adb push 推到 Android/data/tech.illusion.inkspace/files/")
            return@Column
        }
        LazyColumn(modifier = Modifier.fillMaxWidth()) {
            items(files) { file ->
                Text(
                    text = file.nameWithoutExtension,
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
```

- [ ] **Step 3: 接线 MainActivity（解析失败必须被隔离）**

修改 `app/src/main/kotlin/tech/illusion/inkspace/MainActivity.kt`。保留模板生成的 `WindowContainer` 声明方式，把内容替换为：

```kotlin
package tech.illusion.inkspace

import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.DisposableEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.book.layout.Typography
import tech.illusion.inkspace.ui.reader.ReaderScreen
import tech.illusion.inkspace.ui.reader.ReaderViewModel
import tech.illusion.inkspace.ui.shelf.DevShelfScreen
import tech.illusion.inkspace.ui.theme.InkTheme
import java.io.File
import java.security.MessageDigest

// 模板生成的 Activity 基类与 WindowContainer 声明保持不变，仅替换 setContent 内的内容。

private val defaultTypography = Typography(
    fontSizePx = 24f,
    lineSpacingMultiplier = 1.8f,
    paragraphSpacingPx = 24f,
    fontFamilyId = "system",
)

// 在 Activity 的 setContent 中：
// InkTheme {
//     AppRoot(graph = remember { AppGraph(applicationContext) })
// }

@androidx.compose.runtime.Composable
fun AppRoot(graph: AppGraph) {
    var opened by remember { mutableStateOf<Pair<String, ParsedBook>?>(null) }
    var vm by remember { mutableStateOf<ReaderViewModel?>(null) }
    var openError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val current = opened
    if (current == null) {
        openError?.let { message ->
            com.pico.spatial.ui.design.Text(text = message)
        }
        DevShelfScreen(onOpen = { file ->
            scope.launch {
                // 解析必须隔离：一本坏书只能让这一本打不开，不得让整个应用崩溃。
                val result = withContext(Dispatchers.IO) {
                    runCatching { graph.txtParser.parse(file) to file.contentHash() }
                }
                result.fold(
                    onSuccess = { (parsed, id) ->
                        openError = null
                        opened = id to parsed
                        vm = ReaderViewModel(parsed, graph.progressRepository, id)
                    },
                    onFailure = { e ->
                        openError = "无法打开《${file.nameWithoutExtension}》：" +
                            (e.message ?: e::class.java.simpleName)
                    },
                )
            }
        })
    } else {
        val reader = vm ?: return
        ReaderScreen(vm = reader, blocks = current.second.blocks, typography = defaultTypography)

        // 定时 flush + onPause 强制 flush：摘下头显直接断电最多丢一个周期
        LaunchedEffect(reader) {
            while (true) {
                kotlinx.coroutines.delay(10_000)
                reader.flush()
            }
        }
        val owner = LocalLifecycleOwner.current
        DisposableEffect(owner, reader) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) scope.launch { reader.flush() }
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
    }
}

private fun File.contentHash(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
```

- [ ] **Step 4: 验证编译**

```bash
./gradlew assembleDebug
```

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: Commit**

```bash
git add app/
git commit -m "feat(app): 开发用书架、依赖装配与进度定时/onPause 落盘"
```

---

## Task 12: 设备验收

**Files:**
- Modify: `AGENTS.md`（记录项目实际状态与下一步）

**Interfaces:**
- Consumes: 前 11 个 task 的全部产出
- Produces: 一个在 PICO 模拟器/设备上跑通的 M1 验收结论

代码写完不等于做完。本任务是 M1 的真正验收——**没有跑完它就不得声称 M1 完成。**

- [ ] **Step 1: 确认设备可用**

```bash
pico-cli device list
```

若没有设备，启动模拟器：

```bash
pico-cli emulator start
```

- [ ] **Step 2: 安装**

```bash
./gradlew assembleDebug
pico-cli app install app/build/outputs/apk/debug/app-debug.apk
```

- [ ] **Step 3: 推一本真实的中文长篇 TXT**

准备一本**真实的**中文小说（至少 20 万字、含"第X章"标题、GBK 编码优先），不要用手写的几行样例——
样例文件测不出编码探测、章节误切和大文件性能这三类真问题。

```bash
pico-cli files push <本地路径>/book.txt /sdcard/Android/data/tech.illusion.inkspace/files/
```

- [ ] **Step 4: 启动并截图**

```bash
pico-cli app launch tech.illusion.inkspace
pico-cli capture screenshot --output /tmp/inkspace-shelf.png
```

- [ ] **Step 5: 逐条验收**

打开那本书，逐项确认并记录结果：

1. 中文**不乱码**（GBK 书尤其要看）
2. 目录切分**合理**，没有几百个假章节
3. 翻页流畅，主观无明显延迟
4. 底部显示 `章节名 · 页码 · 百分比`，翻页时百分比单调递增
5. 翻到章末继续翻页能进入下一章
6. **退出应用再进入，位置回到退出时那一页**（这是 M1 的核心验收项）
7. 从头翻到尾不崩溃
8. **推一个损坏文件验证隔离**：`printf '\x00\x01\x02\x00\x03\x00\x00' > /tmp/broken.txt` 后 push 到同一目录，
   点开它应看到"无法打开《broken》：…"的提示且应用不崩溃，返回后仍能正常打开好书

截图留证：

```bash
pico-cli capture screenshot --output /tmp/inkspace-reading.png
```

- [ ] **Step 6: 查日志确认无异常**

```bash
pico-cli log --filter tech.illusion.inkspace
```

Expected: 无 `FATAL EXCEPTION`、无 `ANR`。

- [ ] **Step 7: 记录项目状态**

在 `AGENTS.md` 末尾追加一节，写明：当前完成到 M1、模块结构、如何跑单测（`./gradlew :book-core:test`）、
如何推书验证、以及下一步是 M2（导入闭环）。

- [ ] **Step 8: Commit**

```bash
git add -A
git commit -m "docs: M1 验收记录与项目状态"
```

---

## 后续里程碑（各自独立成计划，不在本文档内）

| 计划 | 内容 | 关键前置 |
|---|---|---|
| M2 | `:source` 模块、本地文件选择器、WorkManager 导入队列、真正的书库页（替换 `DevShelfScreen`） | M1 的阅读闭环 |
| M3 | `SelectableSurface` 选区引擎、抗抖四件套、划线与书签持久化 | M1 的 `Anchor` 与整页 `AnnotatedString` |
| M4 | MD / EPUB / PDF 解析器（PDF 需 `:book-android` 扩展与 PdfBox） | M1 的 `BookParser` 契约 |
| M5 | 书内搜索、外观设置面板、滚动模式、分页磁盘缓存 | M1 的分页引擎 |
| M6 | SMB（smbj）接入 `FileSource` | M2 的 `FileSource` 抽象 |
| M7 | 真机可读性校准、性能预算达标、错误文案打磨 | 全部 |
