# InkSpace M2：导入闭环（本地选择器 + WorkManager 队列 + 书库页）实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended)
> or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

- 日期：2026-08-21
- 基线：`main` @ `1cdc793`（M0+M1 合并点）
- Spec：`docs/superpowers/specs/2026-08-19-inkspace-design.md` 第 5/6/7.5/9/10/11 章
- 格式模板：`docs/superpowers/plans/2026-08-19-inkspace-m0-m1-reading-loop.md`

**Goal（spec §9 的验收标准，逐字）：一次导入 10 本（含 1 本坏文件）不中断、错误可见。**

**Architecture:** 导入被切成**三层**，切法由本轮唯一的硬性外部约束决定 ——
`pico-cli shell input tap` 对空间容器**一个事件都送不到**（`device-pipeline.md` §5），
而文件选择器与书库页**全是点击交互**。因此：

```
纯 Kotlin 引擎层（无 Android、无 WorkManager、无 Compose）   ← 90% 的判定逻辑在这里，纯 JVM 单测
  FileSource / LocalFileSource（列目录、复制）
  BookRejection（拒收分类的单一来源）
  BookImporter（单文件五步）
  ImportQueue（批量、一坏不中断、逐项结果）
        ↑ 被下面两个薄壳消费，两个壳都不含判定
Android 壳：ImportWorker（CoroutineWorker，只做入参/出参搬运）   ← instrumented（work-testing）
Compose 壳：BookPickerSheet / LibraryScreen（只做渲染与回调）    ← 逻辑抽出后人工验视觉与点击
```

**这不是分层美观，是 M1 已经验证过一次的手法**：`AppNavigator` 从 composable 里抽出来的理由
是"composable 里的时序在纯 JVM 下没法断言"（见 `AppNavigator` 的类 KDoc）。M2 把同一手法用在
导入上，因为验收标准里"不中断"与"错误可见"两条**都是逻辑性质**，不该被绑死在无法自动点击的 UI 上。

**Tech Stack:** Kotlin 2.1.20 / AGP 8.13.2 / KSP 2.1.20-1.0.32（KSP1）/ Room 2.6.1 /
**WorkManager 2.10.x**（选型论证见下节）/ PICO Spatial SDK BOM 6.0.0（分叉版 Compose）/ JUnit 4

---

## Global Constraints

以下约束适用于**每一个** task，不再逐条重复。前六条继承 M1 计划，第 7 条起是 M2 新增或加强的。

1. **UI 只允许 SpatialUI（`com.pico.spatial.ui.*`）+ `PicoTheme`。禁止 `androidx.compose.material`、
   `material3`、`MaterialTheme`。** 违反即为任务失败。
   ⚠️ 但 **`androidx.compose.foundation.*` / `androidx.compose.ui.*` 的 import 是正常且必需的**
   ——分叉版沿用 androidx 包名。这条曾被误报为"Material 违规"，裁决见
   `persistence-and-build.md` §6.2。**实测口径**：只有 `ui` / `ui-graphics` / `ui-text` /
   `foundation` / `foundation-android` 五个构件被 exclude 到分叉版；
   `foundation-layout` / `ui-unit` / `ui-geometry` / `ui-util` 来自**官方 androidx 1.10.4**，
   照样允许（两侧包名不冲突）。
2. **五条 Compose exclude + `material` + `material3` 两条，每个 Android 模块各写一遍**
   （`configurations.all` 不跨工程；`exclude(group=)` 精确匹配）。新建的 `:source` 模块必须补齐全部七条。
3. `compileSdk` / `minSdk` / `targetSdk` = 35；`jvmTarget = "11"` + `JavaVersion.VERSION_11`；
   `ndk { abiFilters.add("arm64-v8a") }`。**不用 `jvmToolchain(11)`**（本机无 JDK 11，理由见
   `persistence-and-build.md` §5.2）。
4. **`Anchor(blockIndex, charOffset)` 是全应用唯一的位置坐标系。** 任何位置信息都不得引入第二种
   持久化表示（页码、像素偏移、`globalOffset`）。`globalOffset` 在**每一个** block 边界上都是多对一，
   **只能**用于百分比换算（`book-core-contracts.md` §1.1）。
5. **`bookId = contentHash`（流式 SHA-256）**，且有顺序约束 **H-4：`bookIdOf` 必须在体积守卫之后**。
   本轮的导入队列会反复触碰这条路径，见 Task 4 的 A7 断言。
6. 每个 task 以一次 commit 结束。**测试先行**：先写失败的测试，跑一次确认它失败，再写实现。
7. **变异对照三步，第三步不能省**（`verification-methodology.md` §1）：破坏实现 → 确认**恰好**是想验
   的那条测试变红 → **读失败消息**确认红的原因是想验的症状。**每一格必须记失败消息或其特征串，
   不许只写"变红了"。**
8. **相等/不等断言旁边必须有一个绝对期望值**（§2 第 7 条）。`assertEquals(a, b)` /
   `assertNotEquals` 只约束 a 与 b 的**关系**，对"两边同向一起错"零鉴别力。
   本轮的高危点是 `contentHash` 与占位封面配色 —— 两处都要钉绝对值。
9. **凡是行为可能带平台口径的地方，哨兵必须"双平台、同输入、同期望值"**（§2 第 8 条的可执行规则）。
   M2 的口径敏感点比 M1 多：**文件名排序（`lowercase()` / `Collator`）、扩展名大小写、
   路径规范化、数字与日期格式化**。落地形状用已有的共享源集 `book-core/src/crossPlatformTest/kotlin`
   （两侧 build 文件各加一个 `srcDir` 编译它），**不许复制成两份**。见 Task 6。
10. **在注释/文档里引用变异结果时，红集写成集合，不写排他量词**（"恰好只有那一条" / "唯一" /
    "零变红"）。排他量词的真值依赖测试集的**当前形状**，别人加一条测试就能让它静默变假
    （§4 第四种形态）。引用计数要写清"实测于哪个提交、什么口径"。
11. **变异实验在一次性 `git worktree` 里跑**（主树不动 ⇒ 没有需要还原的东西）；跨模块变异一律
    `--rerun-tasks`，并在**被变异模块自己的**测试任务上观测；脚本带 `--continue`；读 JUnit XML 前
    查 mtime 是本轮的；`:data` 变异要**比对 jar 的 mtime**（`persistence-and-build.md` §4.1）。
12. **设备安全（硬规则）：绝对不要唤醒或以任何方式操作用户的物理头显**（序列号形如
    `PB311XKGL4160087B` / `B3110`）。每条 `pico-cli` 命令必须显式带 `-d emulator-5554`
    （`ANDROID_SERIAL` 被 `pico-cli` **静默忽略**，但对 Gradle/AGP/ddmlib **生效**）。
    **不要删任何 AVD / bundle / 用户数据。**
13. **反复取设备数据用 `am instrument`，不要用 `connectedAndroidTest`** —— 后者收尾会卸载 APK，
    连带删掉 `/sdcard/Android/data/<pkg>/files/` 整个语料目录（Task 12 因此一次丢掉全部 10 个文件）。
14. 参考项目 `/Users/yuqiaozhu/Documents/GitHub/StoryPico`（同一作者、同一平台、BOM 0.13.3）。
    **遇到 SpatialUI 用法疑问优先照它，而不是猜 API。** 但它的 BOM 是 0.13.3、本项目是 6.0.0，
    组件是否同名同签名**属"待确认"**，核实办法见 Task 1 Step 4。

---

## 关于「书库管理（封面/分组/搜书）」的归属：**属 M2，不属 M5**

派发要求"从 spec 确认，不要自己假设"。逐条对照：

| 依据 | 原文 |
|---|---|
| spec §9 里程碑表 M2 | 「导入闭环：本地选择器 + WorkManager 队列 + **书库页**」 |
| spec §7.5 书库页 | 「`LazyVerticalGrid` **封面墙**，卡片显示**封面**/书名/作者/进度环。顶部：**搜书**、排序（最近阅读 / 导入时间 / 书名）、**分组筛选**、导入。空态给出直指导入的引导屏。解析中显示骨架 + 进度；失败显示错误态并可重试。」 |
| spec §9 里程碑表 M5 | 「**书内搜索** + 外观设置 + 滚动模式」 |
| spec §3.5 存储 | 「`book_groups` 与 `books` 为多对多（一本书可属多个分组），**支撑 v1 的书库分组筛选**」 |

⇒ **封面、分组、搜书三项都在 §7.5「书库页」的描述里，而 §9 把「书库页」放在 M2。**
M5 的"搜索"是**书内全文搜索**（§5 末「全文搜索：直接在块流上线性扫描」），与书库的"搜书"
（按书名/作者过滤书库列表）是**两件不同的事**，不要混。

**唯一的分期建议（不是改归属）**：Task 8（`book_groups` 多对多）是本轮**唯一**可以整块砍掉而
**不影响 M2 验收标准**的任务 —— 验收标准只讲导入。若排期紧张，砍它并在 spec 旁记一条墓碑，
但**不要**把它记成"本来就属 M5"。

---

## WorkManager 选型论证（本轮唯一需要论证而不是照抄 spec 的决定）

spec §6 写的是「用 **WorkManager** 执行队列：切后台、摘头显、网络抖动均不致整批失败，天然带重试」。
派发要求论证三件事。逐条。

### (1) "导入队列"真的需要跨进程持久化吗？——**不需要跨进程，但需要跨进程死亡**

先把两件事分开：

- **跨进程（multi-process）**：多个进程共用一个队列。本项目**不需要**，因此 **不引
  `androidx.work:work-multiprocess`**。
- **跨进程死亡（process-death）**：应用被系统杀掉后队列还能续上。**需要**，理由是真实场景：
  用户勾了 10 本、点导入、**摘下头显**。PICO OS 会在头显离头后回收前台进程，一个纯
  `CoroutineScope` 的队列此刻整批蒸发，重新戴上头显看到的是"什么都没导入，也没有错误"
  —— 那正好同时违反验收标准的**两半**（"不中断"与"错误可见"）。

⇒ 需求的实际形状是"**进程死亡后能续，且中途状态可见**"，比 spec 那句话弱一档，但仍然超出
`viewModelScope` 能给的。

### (2) 更轻的方案存在吗？——存在一个，但它更贵

**候选：自己建一张 `import_tasks` 表 + 进程启动时扫表续跑。**
它确实避免了一条新依赖，但要自己实现的东西是：入队去重（同一批点两次不能翻倍）、
串行约束（并发复制会打满 I/O）、失败重试与退避、以及"进程重启后谁负责续跑"的触发点
（`androidx.startup` 或 `Application.onCreate`）。**这四样正是 WorkManager 的全部内容**，
而它们每一样写错都是**静默的**。

而且 **M6 会把这条路径变成网络路径**（spec §6 SMB）。到那时还需要"仅在网络可用时执行"的约束
——WorkManager 的 `Constraints.Builder().setRequiredNetworkType(...)` 一行就有，自己写要接
`ConnectivityManager` 回调。**为一个已知会到来的需求预留能力，不是 YAGNI。**

⇒ **选 WorkManager。** 但同时接受它的**全部**代价，并用架构把代价关住：见 (4)。

### (3) 与 Room 2.6.1 / KSP1 的兼容性 —— ★ 这里有一条决定性的实测发现

背景约束（`persistence-and-build.md` §5.1）：**KSP 选 `2.1.20-1.0.32`（KSP1 系列）是为了保住
Room 2.6.1**，因为 `2.1.20-2.0.x` 默认启用 KSP2，而 Room 2.6.1 的 `room-compiler` 是针对
KSP1 API 构建的。也就是说 **Room 2.6.1 是不能被动升级的**。

而 **WorkManager 自己就用 Room 存它的 `androidx.work.workdb`** ⇒ `work-runtime` 带着一条
`androidx.room` 的传递依赖。Gradle 的默认冲突解决是**取高版本**，所以选错 WorkManager 版本
会**把 Room 顶上去**，连带把 KSP1 的前提打掉。

**实测（不是记忆）**：直接拉 Google Maven 的 POM（`https://dl.google.com/dl/android/maven2/`），
读 `<dependencies>` 段里的 `androidx.room` 那一条：

| `androidx.work:work-runtime` | 它要求的 Room | 与本项目 Room 2.6.1 的关系 |
|---|---|---|
| `2.9.1` | `androidx.room:room-ktx:2.5.0` | 低于 2.6.1 ⇒ Gradle 取 2.6.1，**无漂移**（但白低一档） |
| **`2.10.5`** | **`androidx.room:room-ktx:2.6.1`** | **恰好相等 ⇒ 零漂移**，且它自己就是按 2.6.1 构建的 |
| `2.11.2` | **`androidx.room:room-runtime:2.7.0`** | **高于 2.6.1 ⇒ Gradle 会把 Room 顶到 2.7.0**，KSP1 的前提被打掉 |

同批实测的其它数字（同样来自 POM，供 Task 1 核对解析结果）：
`work-runtime:2.10.5` 还带 `androidx.core:core:1.12.0`（项目已有 core-ktx 1.13.0，取高 ⇒ 无变化）、
`androidx.lifecycle:lifecycle-livedata:2.6.2` 与 `lifecycle-service:2.6.2`（项目已有
`lifecycle-runtime-compose:2.10.0`，取高 ⇒ 无变化）、`kotlinx-coroutines-android:1.7.3`
（项目显式声明 1.9.0，取高 ⇒ 无变化）、`androidx.tracing:tracing-ktx:1.2.0`、
`androidx.startup:startup-runtime:1.1.1`、`androidx.concurrent:concurrent-futures-ktx:1.1.0`、
`com.google.guava:listenablefuture:1.0`。
**没有任何 `androidx.compose.*`**，所以它不会与分叉版 Compose 打架。

`2.10.5` / `2.10.5` 的 `work-runtime-ktx` 与 `work-testing` 均实查存在（HTTP 200）。

> ⚠️ **两条口径声明**：
> (a) 上表是**读 POM 得到的声明值**，不是 `:app:dependencies` 的**解析结果**。
>     声明值只能证明"不会被顶上去"，不能证明"解析后确实是 2.6.1"——AGP 的 platform / BOM /
>     其它传递件仍可能插一脚。**Task 1 必须跑一次真实解析并比对**，这是本条从"论证"升级成
>     "事实"的唯一途径。
> (b) 本地 `~/.gradle/caches/modules-2/files-2.1/` 下**没有 `androidx.work` 目录**
>     （实查），所以这是一次**真实的新解析**，第一次构建会下载。离线环境下 Task 1 会失败，
>     这不是配置错误。

⇒ **版本裁决：`androidx.work:work-runtime-ktx:2.10.5`（KTX 变体，为了 `CoroutineWorker`）。
明确禁止 2.11+，理由是它会把 Room 顶到 2.7.0。** 这条禁令要写进
`gradle/libs.versions.toml` 旁边的注释，并写进 `persistence-and-build.md` §9 的检查清单
（"升 WorkManager ⇒ 先读它 POM 里的 `androidx.room` 那一条"）。

### (4) 代价，以及关住代价的架构约束

| 代价 | 关法 |
|---|---|
| 默认初始化是一个 `androidx.startup` 的 `InitializationProvider`（ContentProvider），**在 `Application.onCreate` 之前**跑，并当场开一个 Room 库 ⇒ 冷启动变慢 | 可测量项，Task 1 记基线；若超预算改用 `Configuration.Provider` + `WorkManager.initialize` 手动延迟初始化（**API 形状待确认**，见 Task 1） |
| `CoroutineWorker` 里的东西**无法纯 JVM 测** | **把判定全部搬出 Worker。** Worker 只允许做三件事：读 `inputData` → 调 `ImportQueue` → 写 `outputData`。目标行数 ≤ 40。Task 10 的验收信号之一就是这个行数上限 |
| WorkManager 的"天然带重试"会在整批失败时**重跑整批** ⇒ 可能产生重复导入 | **`ImportWorker` 永远返回 `Result.success()`，逐项失败写进 `outputData`。** 见 Task 10 的 W3 断言。这是本轮最容易写错、且写错后症状最难看出的一处 |
| 它与 `SpatialApplication`（`onCreate` 里 `launch(::mainApp)`）的交互未知 | Task 1 Step 5 在模拟器上验一次即可；ContentProvider 初始化早于 `onCreate`，机制上不该冲突，但**机制不等于实测** |

---

## File Structure

```
gradle/libs.versions.toml            + workManager 版本与"禁止 2.11+"的注释
settings.gradle.kts                  + include(":source")
app/build.gradle.kts                 + work-runtime-ktx / work-testing；七条 exclude 已在
data/build.gradle.kts                （不动 —— :data 禁止引入 Compose，也不该认识 WorkManager）

source/                              【新建】Android 库：FileSource 抽象（M6 会加 SmbFileSource）
  build.gradle.kts                    七条 exclude 全套
  src/main/kotlin/tech/illusion/inkspace/source/
    FileSource.kt                     list / open / copyTo 契约（M6 的 SMB 实现之）
    SourcePath.kt                     路径与面包屑的值类型
    LocalFileSource.kt                java.io.File 实现；排序与过滤都在这里
    FileNameOrder.kt                  文件名排序的**唯一**实现（口径敏感，见 Task 6）
    StorageAccess.kt                  MANAGE_EXTERNAL_STORAGE 的可授予性探测（唯一碰 Environment 的地方）
  src/test/kotlin/...                 TemporaryFolder 驱动的纯 JVM 单测

app/src/main/java/tech/illusion/inkspace/
  import/BookRejection.kt             ★ 拒收分类的**单一来源**（从 AppNavigator 抽出）
  import/ImportOutcome.kt             Imported / Skipped / Failed 三态 + ImportReport
  import/BookImporter.kt              单文件导入的五步（纯 Kotlin，注入式 seam）
  import/ImportQueue.kt               批量：一坏不中断、逐项结果、去重
  import/ImportWorker.kt              ★ CoroutineWorker 薄壳（≤ 40 行）
  import/ImportScheduler.kt           入队与唯一性（enqueueUniqueWork）
  ui/library/LibraryScreen.kt         书库页：封面墙 / 搜书 / 排序 / 空态 / 错误态 / 重试
  ui/library/LibraryViewModel.kt      书库状态（排序、搜索、分组筛选、删除确认）—— 纯逻辑
  ui/library/PlaceholderCover.kt      占位封面：首字 + 由书名哈希导出的配色（纯逻辑）
  ui/picker/BookPickerSheet.kt        选择器 UI（照 StoryPico MediaPickerSheet 的形态）
  ui/picker/PickerState.kt            面包屑 / 多选 / 分类 —— 纯逻辑，从 UI 抽出
  AppGraph.kt                         + importer / scheduler / bookRepository
  AppRoot.kt                          DevShelfScreen → LibraryScreen
  AppNavigator.kt                     whyItCannotBeOpened → 委托 BookRejection；open 失败语义决定
  ui/shelf/DevShelfScreen.kt          【删除】

data/src/main/kotlin/tech/illusion/inkspace/data/
  BookEntity.kt                       + sizeBytes / coverPath / addedFrom
  ImportFailureEntity.kt              【新建】失败项持久化（"错误可见"要活过离开书库页）
  BookGroupEntity.kt                  【新建，可延后】分组 + 交叉表
  BookDao.kt                          + 排序/搜索/删除/占用统计查询
  ImportFailureDao.kt                 【新建】
  BookRepository.kt                   【新建】书库读写 + 删除的三件事（副本/进度/失败项）
  InkSpaceDatabase.kt                 version 1 → 2 + Migration

book-core/src/crossPlatformTest/kotlin/tech/illusion/inkspace/book/
  FileNameOrderVectors.kt             【新建】双平台一致性向量（排序 / 大小写 / 格式化）
  FileNameOrderChecks.kt              【新建】断言体（JVM 与设备两侧共同编译）
```

**M2 相对 spec 的有意简化**（不是遗漏，执行者不要自行补齐）：

| spec 中的能力 | M2 状态 | 归属 |
|---|---|---|
| SMB / 局域网分类（`SmbFileSource`、smbj、凭据加密） | 不做。`FileSource` 接口为它留形状，左栏"局域网"分类**不出现** | M6 |
| MD / EPUB / PDF 解析器 | 不做。导入通道**遍历候选解析器**，但候选列表里只有 `TxtParser` 一个 | M4 |
| 解析产物（块流）落盘缓存、滑动窗口加载 | 不做。导入只跑 `parseMeta`，`parse` 仍在首次打开时跑 | M5 |
| 「解析中显示骨架 + 进度」里的**逐本进度百分比** | 只做"排队中 / 导入中 / 完成 / 失败"四态，不做单本字节级进度 | M5 |
| 局域网自动发现 | 明确不在 v1（spec §1） | — |

---

## 三分：哪些能纯 JVM 测、哪些要设备、哪些只能人工验

**这是本轮最重要的划分**，因为 `pico-cli shell input tap` 对空间容器一个事件都送不到，
而选择器与书库页全是点击交互。

| 能力 | 层级 | 判据 |
|---|---|---|
| 一坏不中断、逐项结果、失败分类、去重、复制/哈希顺序 | **纯 JVM** | 全在 `ImportQueue` / `BookImporter` / `BookRejection` 里，注入式 seam，无 Android |
| 目录列举、过滤、排序、面包屑推进/回退、多选集合语义 | **纯 JVM** | `LocalFileSource` + `PickerState`，`TemporaryFolder` 驱动 |
| 占位封面的首字与配色、书库排序键、搜书匹配、删除确认文案 | **纯 JVM** | 纯函数 |
| 文件名排序 / 扩展名大小写 / 数字格式化的**平台口径** | **双平台**（JVM + instrumented，共享向量源集） | 见 Task 6；一侧全绿不构成证据 |
| Room 的列映射、`@PrimaryKey REPLACE`、新 SQL 查询、v1→v2 迁移、外键级联 | **instrumented** | `@Entity` 到列的映射与 SQL 只在真实 SQLite 暴露（`persistence-and-build.md` §1.8） |
| WorkManager 的入队/唯一性/`Result` 语义/`outputData` | **instrumented** | `androidx.work:work-testing` 的 `WorkManagerTestInitHelper`（**API 形状待确认**，见 Task 10） |
| `MANAGE_EXTERNAL_STORAGE` 能否被授予、系统设置页能否跳转 | **instrumented + 人工** | 授予动作本身在系统设置里，只能人工点；"已授予后能否列到 `/sdcard/Download`"可 instrumented |
| Compose 层的**分派逻辑**（哪个分支组合了什么、按钮回调打到谁） | **instrumented** | `createComposeRule` + `performClick` 已在 PICO 模拟器上跑通（`AppRootWiringInstrumentedTest`）。⚠️ 它验的是**分派**，不是真机空间输入链路 |
| **射线真的点得到选择器的文件行 / 书库卡片 / 导入按钮** | **只能人工** | `input tap` 一个事件都送不到；两条替代路径见 `device-pipeline.md` §5（临时 `TEMP-SCREENSHOT-HOOK` 受控对照 / 用户手动在头显里点） |
| `BasicSheet` 的尺寸、圆角、`backgroundMaterial` 观感 | **只能人工** | `backgroundMaterial` 不走 Compose 绘制、由合成器按矩形边界渲染、**无 shape 参数** ⇒ 无可执行断言 |
| 封面墙滚动是否掉帧、导入 10 本的实际耗时 | **只能人工 / `pico-cli perf`** | spec §10 性能预算 |

**⇒ 硬性要求：任何一条"只能人工验"的能力，都必须先把它的可判定部分抽成纯逻辑并配单测。**
凡是无法这样切分的，在 KDoc 里明写「**哨兵状态：无**」，不要伪装成已有防线
（`verification-methodology.md` §4 规则 3）。

**另一条继承来的设备侧限制**：manifest 目前只有 `MAIN`/`LAUNCHER`，**没有进入阅读页的 intent 通道**
⇒ 测试内持屏截图在书架/书库可行，换到阅读页后 `createComposeRule` 的 `ComponentActivity` 面板
会从空间场景消失。M2 不修这个（加 intent 通道属独立决策），但写 instrumented 用例时要知道边界在哪。

---

## 任务依赖图与并行性

```
Task 1（依赖落地与前置证伪）  ← 必须最先，是全轮的 gate
   ├─► Task 2  :source / LocalFileSource        ┐
   ├─► Task 3  BookRejection 单一来源            │ 三条文件集不重叠，可并行派发
   └─► Task 7  Room 书库表 v2 + BookDao 查询     ┘
                 │
Task 2 + Task 3 ─┴─► Task 4  BookImporter（单文件五步）
                        └─► Task 5  ImportQueue（批量，验收标准所在）
Task 2 ─────────────► Task 6  平台口径哨兵（可与 4/5 并行）
Task 7 ─┬─► Task 8  book_groups（可延后/可砍）
        └─► Task 9  删除与占用统计
Task 5 + Task 7 ──► Task 10 ImportWorker + WorkManager 接线
Task 2 + Task 1 ──► Task 11 权限门与 BookPickerSheet
Task 7 + Task 9 ──► Task 12 LibraryScreen
Task 10+11+12 ───► Task 13 接线与哨兵迁移（AppRoot / AppGraph / AppNavigator）
Task 13 ─────────► Task 14 设备验收（10 本含坏文件）
```

**并行建议**（M1 的经验是并行派发能显著加速，但文件集必须不重叠）：
- 第一波：Task 2 ‖ Task 3 ‖ Task 7 —— 分别只碰 `source/`、`app/.../import/BookRejection*`、`data/`
- 第二波：Task 4 → Task 5（串行，同一批文件）‖ Task 6（只碰 `crossPlatformTest/`）‖ Task 8 ‖ Task 9
- 第三波：Task 10 ‖ Task 11 ‖ Task 12 —— 文件集不重叠（`import/`、`ui/picker/`、`ui/library/`）
- **Task 13 必须独占**：它同时改 `AppRoot.kt`、`AppGraph.kt`、`AppNavigator.kt` 与那 5 条 instrumented 哨兵。

---

## Task 1: 依赖落地与前置证伪（全轮 gate）

**依赖的既有契约**：`persistence-and-build.md` §5.1（KSP1 是为了保住 Room 2.6.1）、§6.1/§6.3
（分叉版替换表与 material exclude 的双向对照）、§7.3（构建侧的双向对照）；
`device-pipeline.md` §1.2（`-d emulator-5554` 必带）。

**Files:**
- Modify: `gradle/libs.versions.toml`
- Modify: `app/build.gradle.kts`
- Modify: `app/src/main/AndroidManifest.xml`
- Create: `docs/engineering/m2-preflight.md`（本任务的产出就是一份可核对的实测记录）

**目标**：在写任何一行导入逻辑之前，把四条**会让整轮方案作废**的前提各自证伪一次。
本任务**不实现任何业务逻辑**，产出是构建配置 + 一份带数字的实测记录。

- [ ] **Step 1: 声明 WorkManager，并把版本禁令写进注释**

`libs.versions.toml` 加 `workManager = "2.10.5"` 与两个 library 条目
（`work-runtime-ktx`、`work-testing`）。注释必须写清**为什么不能升到 2.11+**：

> `work-runtime` 自己用 Room 存 `androidx.work.workdb`，POM 里带一条 `androidx.room` 传递依赖。
> 实查（`https://dl.google.com/dl/android/maven2/androidx/work/work-runtime/<v>/…pom`）：
> 2.9.1 → `room-ktx:2.5.0`；**2.10.5 → `room-ktx:2.6.1`（恰好相等）**；
> **2.11.2 → `room-runtime:2.7.0`（会把 Room 顶上去，打掉 KSP1 的前提，见 `persistence-and-build.md` §5.1）**。
> 升级前先读那一条。

`app/build.gradle.kts` 加 `implementation(libs.work.runtime.ktx)` 与
`androidTestImplementation(libs.work.testing)`。

- [ ] **Step 2: ★ 验证解析结果，不是声明值**

```bash
./gradlew :app:dependencies --configuration debugRuntimeClasspath > /tmp/m2-deps.txt
grep -nE 'androidx\.room|androidx\.work|androidx\.sqlite' /tmp/m2-deps.txt
grep -c 'androidx.compose.material' /tmp/m2-deps.txt
```

**必须记录三个数**（不是"看起来没问题"）：
1. `androidx.room:room-runtime` / `room-ktx` 的**最终解析版本**。**期望 `2.6.1`。**
   若出现 `2.7.x` ⇒ **立即停止**，回到版本裁决。
2. `androidx.work:work-runtime`（`-ktx` 会拉它）的最终解析版本，期望 `2.10.5`。
3. `androidx.compose.material` 的命中数，**期望 `0`**（与 §6.3 的 0-vs-3 表一致）。

⚠️ **`grep` 陷阱**：本机 `grep` 可能是 `ugrep` 的别名，使计数不可靠
（`verification-methodology.md` §3）。**用 `grep -c` 之前先做一次阳性对照**
（喂一个必然命中的串，确认它真的报非 0），并且**变量加引号、不加 `-q`、`set -o pipefail`**。

- [ ] **Step 3: 构建侧双向对照（证明这条依赖真的在执行路径上）**

单向验证不算验证（§4.2 的"单向验证陷阱"）。做两次：

| 配置 | 期望 |
|---|---|
| 声明 `work-runtime-ktx:2.10.5` | `:app:dependencies` 里有 `androidx.work:work-runtime:2.10.5`；`room` 仍是 `2.6.1` |
| **临时**把版本改成 `2.11.2` | `room-runtime` 解析结果变成 **`2.7.0`** ⇒ 证明"取高版本"这条机制真的会咬人，禁令不是想出来的 |

改回 `2.10.5` 时**用精确反向编辑 + `git diff` 确认，禁止 `git checkout <file>`**
（§1 的执行细则：曾有实现者用 `git checkout` 把本任务未提交的编辑一起吞了，
而且**它会伪装成信号**）。

- [ ] **Step 4: 核实 SpatialUI 6.0.0 上选择器要用的组件是否存在（待确认项集中在这里）**

StoryPico 的 `MediaPickerSheet` 在 **BOM 0.13.3** 上用了这些符号（实读源码得到的清单）：

```
com.pico.spatial.ui.design.windows.BasicSheet
com.pico.spatial.ui.design.{Button, ButtonDefaults, HorizontalDivider, VerticalDivider,
                            Icon, IconButton, IconButtonDefaults, PicoTheme, Text,
                            ScrollIndicator, CircularProgressIndicator}
com.pico.spatial.ui.design.windows.AlertDialog
com.pico.spatial.ui.foundation.material.backgroundMaterial
com.pico.spatial.ui.platform.Material
com.pico.spatial.ui.foundation.hover.spatialHoverEffect
com.pico.spatial.ui.foundation.haptic.controllerHapticFeedback
```

**本项目是 BOM 6.0.0，以上每一个都属「待确认」。** 不要假设分叉版有官方 Material 的对应组件；
也不要假设 0.13.3 的签名在 6.0.0 上不变。**核实办法**（三步，与 §6.2 认定 `BasicText` 归属时用的
是同一套）：

```bash
# (a) 列包名：解开 design / foundation 的 classes.jar
find ~/.gradle/caches/modules-2/files-2.1/com.pico.spatial.ui -name '*.aar' -o -name '*.jar' | head
#     unzip -l <aar> | grep classes.jar ; unzip -p <aar> classes.jar > /tmp/d.jar ; unzip -l /tmp/d.jar
# (b) javap 确认签名
#     javap -classpath /tmp/d.jar com.pico.spatial.ui.design.windows.BasicSheetKt
# (c) 决定性证据：读 design-6.0.0-sources.jar 里对应的 .kt
```

**产出一张表**：每个符号 → 存在/不存在 → 若签名不同，差在哪。
**任何"不存在"的符号都必须在 Task 11 之前找到替代或降级方案，不许在 UI 代码里现编。**

- [ ] **Step 5: 证伪四条前提（这是本任务真正的价值）**

| # | 前提 | 怎么证伪 | 失败意味着什么 |
|---|---|---|---|
| P1 | **`MANAGE_EXTERNAL_STORAGE` 在 PICO OS 6 上能被授予，且 `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` 能跳转** | manifest 加 `<uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE" />`；装一次；`pico-cli shell -d emulator-5554 "appops get <pkg> MANAGE_EXTERNAL_STORAGE"`；再 `am start -a android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION -d package:<pkg>` 看是否有 Activity 接住；`dumpsys package <pkg> \| grep -i MANAGE_EXTERNAL` | **整个 M2 没有输入源。** 退路：只从 `getExternalFilesDir(null)` + `Environment.DIRECTORY_DOWNLOADS`（Scoped Storage 下 `Download` 目录对 `READ_MEDIA_*` 之外的文件不可读，需实测）导入，选择器"整机浏览"分类降级为不可用 |
| P2 | **WorkManager 在 `SpatialApplication` 下能正常初始化并执行一个 Worker** | 写一个 30 行的 `NoOpWorker`（**探针，验完删除，并 `grep -c` 确认删净**），入队，`pico-cli log -d emulator-5554 --pid <pid>` 看它跑完；顺带记冷启动耗时基线 | 需要改用 `Configuration.Provider` 手动初始化（**API 形状待确认**：2.10 的 `Configuration.Provider` 是接口 + `val workManagerConfiguration` 属性，需 javap 核实），或整体退回自建队列表 |
| P3 | **`getExternalFilesDir(null)` 之外的目录（如 `/sdcard/Download`）在 P1 授予后真的列得出来** | 探针里 `File("/sdcard/Download").listFiles()?.size`，打进 logcat | 同 P1 的退路 |
| P4 | **`createComposeRule` 在含 `BasicSheet`（对话框语义）的组合下仍可用** | 一条最小 instrumented 用例：组合一个 `BasicSheet` + 一个带文字的 `Text`，`onNodeWithText(...).assertExists()` | 选择器的**分派逻辑**也失去 instrumented 覆盖 ⇒ 必须把 `PickerState` 的纯逻辑覆盖率提到 100%，并把 UI 整体标为"只能人工" |

⚠️ **P2 的探针要用类型而不是方法调用**（§3.5 的教训：探针选错测不到任何东西）；
探针删除后**必须重新构建、重跑全部单测、重装验证无崩溃**（§5 的收尾纪律）。

- [ ] **Step 6: 验收信号**

- `./gradlew :app:assembleDebug` BUILD SUCCESSFUL
- Step 2 的三个数全部符合期望（room 2.6.1 / work 2.10.5 / material 0）
- Step 3 的双向对照两格都有实测记录（含 2.11.2 那格把 room 顶到 2.7.0 的输出）
- Step 4 的符号表填满，无"待确认"残留
- Step 5 的 P1–P4 各有一条带数字或带日志的结论；**任何一条为假都要在本文件里改方案，而不是往后拖**
- `docs/engineering/m2-preflight.md` 写成，每条结论都能指到一次测量

**已知风险**：
- P1 是**全轮最该被尽早证伪的一条**（见风险清单）。它为假时 M2 的形状要改，越晚发现越贵。
- 上架时 `MANAGE_EXTERNAL_STORAGE` 需填写用途说明（spec §6）；本轮只需能装，但要记一条待办。
- 冷启动被 WorkManager 的 ContentProvider 拖慢是**可能**而非必然，没有基线就没法判断，所以 P2 顺带记基线。

- [ ] **Step 7: Commit**

```
chore(build): 落地 WorkManager 2.10.5 并实测其 Room 传递依赖恰为 2.6.1
```

---

## Task 2: `:source` 模块与 `LocalFileSource`

**依赖的既有契约**：spec §3.2（模块划分里 `:source` 已列明）、spec §6（`FileSource` 接口原文）；
Global Constraint 2（七条 exclude）。

**Files:**
- Create: `settings.gradle.kts` 的 `include(":source")`
- Create: `source/build.gradle.kts`
- Create: `source/src/main/kotlin/tech/illusion/inkspace/source/{FileSource,SourcePath,LocalFileSource,StorageAccess}.kt`
- Create: `source/src/test/kotlin/tech/illusion/inkspace/source/LocalFileSourceTest.kt`
- **不创建** `FileNameOrder.kt` 的排序判据实现细节 —— 那是 Task 6 的主体，本任务只留一个
  `interface FileNameOrder`（或 `Comparator<SourceEntry>`）的注入口。

**Interfaces:**
- Produces:
  - `interface FileSource { suspend fun list(path: SourcePath): List<SourceEntry>; suspend fun open(path: SourcePath): InputStream }`
    —— **逐字照 spec §6**，另加一条 `suspend fun copyTo(path: SourcePath, dest: File): Long`
    （返回写入字节数）。加 `copyTo` 而不是让调用方拿 `open()` 自己拷，是因为 M6 的 SMB 实现
    可能有更高效的批量读，而"复制"是导入流水线的固定一步。
  - `class LocalFileSource(private val order: Comparator<SourceEntry>) : FileSource`
  - `object/class StorageAccess`：**唯一**碰 `Environment.isExternalStorageManager()` 的地方，
    背后是一个可注入的 `() -> Boolean`，好让上层纯 JVM 可测。

- [ ] **Step 1: 先写失败的测试（`TemporaryFolder` 驱动，纯 JVM）**

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| L1 | `listReturnsDirectoriesBeforeFilesAndBothSorted` | 造 `b.txt` / `A.txt` / `zdir/` / `Mdir/`，断言**结果的完整有序列表**恰为 `[Mdir, zdir, A.txt, b.txt]`（目录在前 + 各组内按序） | 去掉 `compareBy({ !it.isDirectory }, …)` 的第一个键 ⇒ 红，消息含实际序列 |
| L2 | `hiddenEntriesAreExcluded` | `.nomedia` / `.hidden/` 不出现；断言列表**长度与内容**都是绝对值 | 删掉 `!name.startsWith(".")` ⇒ 红 |
| L3 | `listOfANonExistentDirectoryIsEmptyNotAnException` | `listFiles()` 返回 null 时给空列表 | 把 `?: emptyList()` 改成 `!!` ⇒ 红（`NullPointerException`） |
| L4 | `copyToWritesEveryByteAndReturnsTheCount` | 造一个跨越缓冲区边界的文件（**200000 字节 = 3 次满 64KiB + 1 次 3392 字节短读**，与 `ContentHashTest` 同一形状，专钉缓冲区复用）；断言返回值 `== 200000L` **且**目标文件的 SHA-256 等于**外部计算的绝对期望值** | `write(buf)` 丢长度参数 ⇒ 目标哈希红（这正是 §2 第 7 条那个 CH1 变异的形状：**只钉"两边相等"的断言抓不到它**） |
| L5 | `copyToOverwritesAnExistingDestination` | 先写一个更长的旧文件，复制后长度**等于新内容长度**（不是"旧+新") | 用 append 模式打开 ⇒ 红 |
| L6 | `copyToLeavesNoPartialFileWhenTheSourceDisappearsMidway` | 注入一个读到一半抛 `IOException` 的流；断言目标文件**不存在** | 去掉 `runCatching { dest.delete() }` 的清理 ⇒ 红 |
| L7 | `storageAccessIsReportedByTheInjectedProbeAndNothingElse` | `StorageAccess(probe = { false }).granted() == false`，`{ true }` → true | 把实现改成硬编码 `true` ⇒ 红一条 |

⚠️ **L4 的期望哈希必须由外部工具算**（`python3 -c "import hashlib; …"`），
**不是"跑一遍看输出再写回去"**（`ContentHashTest` 的口径）。

- [ ] **Step 2: 实现**

要点：
- `SourceEntry(name, isDirectory, sizeBytes, lastModified, path: SourcePath)` —— **不要**把
  `java.io.File` 泄进接口，否则 M6 的 SMB 实现无处安放。
- `SourcePath` 用一个 `segments: List<String>` + `rootId: String` 表达，好让面包屑与 SMB 共用；
  `LocalFileSource` 内部再映射回 `File`。
- **路径穿越防护**：`SourcePath` 的 segment 里禁止 `..` 与路径分隔符，用 `require` 表达
  （§4 规则 3："护栏要可执行，只有散文的护栏不算护栏"）。配一条用例
  `aPathSegmentContainingDotDotIsRejected`。
- `copyTo` 写到 `dest.parentFile` 下的临时名再 `renameTo`，失败清理。
- **排序 `Comparator` 从构造器注入**，实现留给 Task 6 —— 本任务的测试用一个显式的、
  只按 `(isDirectory desc, name codepoint asc)` 的简单实现。

- [ ] **Step 3: 验收信号**

- `./gradlew :source:test` 全绿，条数与用例表逐条对应
- `./gradlew :source:dependencies --configuration debugRuntimeClasspath | grep -c 'androidx.compose'` → **0**
  （`:source` 与 `:data` 同一条硬约束：不引入 Compose；阳性对照见 Task 1 Step 2 的 grep 纪律）
- 七条 exclude 一条不少
- 每条用例都有对应的变异记录，**每格带失败消息**

**已知风险**：
- `copyTo` 的 TOCTOU：源文件在 `length()` 与读完之间被换大。与 `TxtParser` 的
  `MAX_FILE_SIZE_BYTES` 守卫同构的已知缺口（`book-core-contracts.md` §5.2 末），
  **不修，但要在 KDoc 里记一条**，并说明"若将来直接解析 SAF 流，守卫需改成边读边计数"。
- `Environment.isExternalStorageManager()` 只在 `minSdk >= 30` 有意义；本项目 `minSdk = 35`，
  所以 StoryPico 里那个 `Build.VERSION.SDK_INT >= R` 的分支**可以删掉** —— 但要在 KDoc 写明
  "删它的依据是 minSdk 35"，否则将来降 minSdk 会静默出错。

- [ ] **Step 4: Commit**

```
feat(source): FileSource 契约与 LocalFileSource，复制按字节数与哈希双钉
```

---

## Task 3: 拒收分类的**单一来源**（`BookRejection`）

**依赖的既有契约**：`book-core-contracts.md` §5.1（`sniff` 的调用方义务、两个投放点表、
"分类是可扩展的，不要记成恰好三类"）；`android-layout-and-reader-ui.md` §3.9 第 2/3 条
（分类**必须**在 `sniff` 之后、每个分支重新求值独立事实）；`BookParser.sniff` 的 KDoc
（`false` 不是错误，因为"M2 的导入通道要遍历候选解析器"）。

**Files:**
- Create: `app/src/main/java/tech/illusion/inkspace/import/BookRejection.kt`
- Modify: `app/src/main/java/tech/illusion/inkspace/AppNavigator.kt`（`whyItCannotBeOpened` 改为委托）
- Create: `app/src/test/java/tech/illusion/inkspace/import/BookRejectionTest.kt`
- Modify: `app/src/test/java/tech/illusion/inkspace/AppNavigatorTest.kt`（只加一条跨路径一致性用例）

**目标**：把 `AppNavigator.whyItCannotBeOpened` 的判据变成**导入路径与打开路径共用的一份**。

**为什么这是一个独立任务而不是 Task 4 的一个步骤**：`book-core-contracts.md` §5.1 明写
「放在之前 = 把 `sniff` 的前置条件复制一份出来，**两处判据会各自漂移**」。M2 天然要在导入侧
再做一次同样的分类 —— 如果两边各写一份，那就是**同一个已被修掉的 bug（`de389cd`）的第二次发生，
只是换了个位置**。所以先把它抽成单一来源，再让两条路径都用它。

- [ ] **Step 1: 先写失败的测试**

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| R1 | `aMissingFileIsClassifiedAsBookFileMissing` | 类**恰为** `BookFileMissingException`，且 `message` 逐字等于既有那句（"打不开这个文件——它可能已被移走或删除…"） | 把 `!file.isFile` 分支删掉 ⇒ 落到 `else` ⇒ 类变成 `UnsupportedBookFormatException` ⇒ 红，消息里是"内容不像文字" |
| R2 | `aZeroByteFileIsClassifiedAsEmptyBookFile` | 类恰为 `EmptyBookFileException`，`message` 逐字 | 把 `length() == 0L` 改成 `< 0` ⇒ 红 |
| R3 | `anythingElseIsClassifiedAsUnsupportedFormat` | 一个非空普通文件 → `UnsupportedBookFormatException` | 把 `else` 换成抛 `IllegalStateException` ⇒ 红 |
| R4 | `theSniffGateCannotTellTheseThreeApartHenceCallersClassify` | **迁移既有那条同名哨兵的语义**：三种输入 `TxtParser().sniff(...)` **全部返回 `false`**。这条是"闸门自己分不出来"的可执行文档 | 给 `sniff` 加任何一条能区分三者的返回值 ⇒ 红 |
| R5 | ★ `theImportPathAndTheOpenPathClassifyTheSameFileIdentically` | 对**同一组三个夹具**，`BookRejection.of(file)` 与 `AppNavigator` 那条路径给出的异常**类相同且 message 相同**。断言写成"两条路径的结果 == 一份**绝对**期望的 `(类名, message)` 三元组列表"，**不是**只断言"两者相等" | ⚠️ 这一条是 §2 第 7 条的正面应用：只写 `assertEquals(importResult, openResult)` 对"两边同向一起错"零鉴别力。变异：把 `BookRejection` 的 `else` 分支消息改一个字 ⇒ 必须红在**绝对期望**那一半上，而不是相等那一半 |
| R6 | `theClassifierIsNotAMirrorOfSniffAndReEvaluatesEachFact` | 传一个 `sniff` 会放行的正常文件给 `BookRejection.of(...)`（**故意反着用**），断言它给的是 `UnsupportedBookFormatException` 而**不是**崩溃或 null —— 钉住"每个分支都是关于这个文件独立为真的事实"这条性质，最坏退化是**不够具体**而不是**说错** | 把 `else` 改成 `error("sniff said false")` ⇒ 红 |

- [ ] **Step 2: 实现**

```
BookRejection.of(file: File): IOException      // 三分支，逐字搬既有实现
```

- 三个异常类**留在 `:app`，不要搬到 `:book-core`**。它们的 KDoc 已论证过这一点
  （"这不是解析器对格式的裁定，而是导航层对'我这次要打开的那个 `File` 还在不在'的裁定"）。
  导入通道也在 `:app`，所以这条论证不受影响。
- `AppNavigator.whyItCannotBeOpened` 改成 `= BookRejection.of(file)`，**保留原 KDoc 并加一行**
  指向 `BookRejection`。⚠️ 原 KDoc 里那句"**谁将来给 `sniff` 加第四个'非内容'的拒收原因，
  请同时在那条用例里补一行、在本函数里补一个分支**"必须**跟着搬**到 `BookRejection` 上
  —— 否则它会指向一个已经不做判定的函数（§4 的"第三种形态：改了 A，B 里的论证静默过期"）。
- **不要给它加第四个分支去覆盖 `BlankBookFileException`。** 那一类的判据在 `parse` **之后**
  （`blocks.isEmpty()`），本函数拿不到 `parse` 的产物。两个投放点的分工见 §5.1 的表。

- [ ] **Step 3: 重跑既有守卫类的**全部**变异对照**

⚠️ **这一步不许省。** `verification-methodology.md` §2 第 2 条的实例：新增全局守卫或前置拦截会
**静默夺走既有用例的鉴别力**（Task 5 那次两条用例从精确 1/14 掉到 0/18，而它们照样绿）。
本任务动的是 `AppNavigator.open` 路径上的一个函数，所以必须把 `AppNavigatorTest` 里
**所有**与拒收/分类相关的变异对照**整套重跑**，并比对红集与重构前是否一致。

红集若变小 ⇒ 说明抽取过程削弱了某条既有哨兵，**必须找出是哪一条并补回**。

- [ ] **Step 4: 验收信号**

- `./gradlew :app:test` 全绿；`AppNavigatorTest` 的基线条数**不减**
  （⚠️ **核实条数直数 `@Test`**：`grep -rnE "^[[:space:]]*@Test"`。Task 12 有过一个 patch
  **吞掉一个 `@Test`**、结果是"Starting 4 tests"而不是红 —— 测试可以静默消失）
- Step 3 的红集比对表写成，两侧一致
- R5 的双向对照记录（改 message 一个字 ⇒ 红在绝对期望那一半）

**已知风险**：
- 抽取本身是纯重构，但它**跨了 `AppNavigator` 的 private 边界**。若为了可测把
  `whyItCannotBeOpened` 从 `private` 提成 `internal`，会扩大表面积；建议
  **`BookRejection.of` 直接 public/internal，`AppNavigator` 那个 private 方法只做转发**，
  这样表面积没变。
- `BookRejection` 放在 `import` 包下、却被导航层用，命名上有点别扭。可接受：它是"拒收原因"的
  单一来源，两条路径共用。若嫌别扭放 `app/.../book/` 也行，**但不要放两份**。

- [ ] **Step 5: Commit**

```
refactor(app): 拒收分类抽成单一来源，导入与打开两条路径共用同一判据
```

---

## Task 4: `BookImporter` —— 单文件导入的五步顺序

**依赖的既有契约**：`android-layout-and-reader-ui.md` §3.9 第 1 条（四件事的顺序承重）；
`book-core-contracts.md` §5.2 第 3 条（**`parseMeta` 施加同一道 32MiB 守卫**，理由是"导入阶段就该
失败，而不是让书库里多出一张永远打不开的卡片"）、§2.1（`parseMeta` 的 charset **不得**持久化后
用于解码正文）；`File.contentHash()` 的 KDoc（**在体积守卫之后**调用）。

**Files:**
- Create: `app/src/main/java/tech/illusion/inkspace/import/{ImportOutcome,BookImporter}.kt`
- Create: `app/src/test/java/tech/illusion/inkspace/import/BookImporterTest.kt`
- Create: `app/src/test/java/tech/illusion/inkspace/import/FakeImportSeams.kt`

**Interfaces:**
- Consumes: `FileSource`（Task 2）、`BookRejection`（Task 3）、`BookParser`、`File.contentHash()`
- Produces:
  - `sealed interface ImportOutcome { data class Imported(...); data class Skipped(...); data class Failed(...) }`
  - `class BookImporter(source, parsers: List<BookParser>, destDirOf, hashOf, existingIds, clock)`
    - `suspend fun importOne(entry: SourceEntry): ImportOutcome`

### ★ 五步的顺序，以及它**为什么不是 spec §6 那个顺序**

spec §6 的流水线原文是：

```
勾选文件 → 导入队列 → 复制/下载到私有目录 → sniff 识别真实格式
        → parseMeta 提取元数据与封面 → 入库 → 书库卡片出现
```

**本计划有意改成**：

```
① 预判去重（名+大小+改时间，只看源，零 I/O 成本）
② 遍历候选解析器 sniff（只读源文件头 4096 字节）—— 全说不是 ⇒ BookRejection.of(source)
③ parseMeta（源文件，含 32MiB 守卫）—— 抛 BookTooLargeException 就在这里抛
④ 复制到私有目录
⑤ contentHash(副本) → 确认去重 → 入库；重复则删副本并 Skipped
```

**三条理由，每条都指得到一处既有契约：**

1. **不要为一个必然被拒的文件先付出复制成本。** 这与 H-4（`bookIdOf` 在体积守卫之后）
   是**同一条性质**，只是把"白算一次 SHA-256"换成"白复制 33 MiB"。spec 那个顺序会让
   `oversize.txt` 先落一份 33 MiB 副本再报错 —— 而 §5.2 第 3 条正是为了"导入阶段就该失败"
   才要求 `parseMeta` 施加守卫。**照 spec 写等于让那道守卫来不及生效。**
2. **本项目的 `FileSource` 读的是 `java.io.File`**（spec §6 自己写的
   `LocalFileSource`（`java.io.File` + `MANAGE_EXTERNAL_STORAGE`）），源文件**可以直接 sniff**。
   spec 那个顺序的隐含前提是"源不可寻址、必须先落地"——那是 **SAF `content://` 或 SMB** 的前提。
   ⇒ **M6 加 SMB 时这个顺序要重新裁决**（SMB 上"只读前 4096 字节"是一次网络往返，
   可能反而不如整体下载划算）。**把这条写进 `FileSource.copyTo` 的 KDoc**，别让 M6 的人
   以为顺序是随便定的。
3. **`bookIdOf` 必须在守卫之后**（H-4，哨兵 `anOversizedFileIsRejectedWithoutHashingIt`）。
   ⑤ 在 ③ 之后，这条性质被**结构性地继承**，不需要在导入侧再论证一遍。

⚠️ **一个必须显式接受的代价**：③ 在**源文件**上跑，⑤ 在**副本**上算哈希。
两者之间有 TOCTOU 窗口（源被换掉）。判据是"副本的哈希才是书的身份"，所以窗口的后果是
"导进来的是换后的内容、但已被换前的 meta 描述过" —— 影响限于书名/作者显示。
**在 KDoc 里如实记一条，不要假装没有。哨兵状态：无。**

- [ ] **Step 1: 先写失败的测试（全部纯 JVM，注入式 seam）**

夹具与 seam：`TemporaryFolder` 造源目录与目标目录；`parsers` 传假解析器列表；
`hashOf` 是一个**记录被哈希文件名**的探针（`hashedFiles: MutableList<String>`）；
`existingIds` 是一个可控的 `Set<String>`；`copyTo` 用真实的 `LocalFileSource`
（**不要**在这里也造假，否则 ④ 的顺序断言就空了）。

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| I1 | `aGoodFileIsCopiedHashedAndReturnedAsImported` | 结果类型 `Imported`；`bookId` 等于**外部算出的绝对 SHA-256**（不是"跑一遍抄回来"）；副本存在且长度等于源；`title` 等于 `parseMeta` 那份的 title | 把 `bookId` 改成源路径的哈希 ⇒ 红在绝对值上 |
| I2 | ★ `anOversizedFileIsRejectedWithoutBeingCopiedOrHashed` | `Failed(reason = BookTooLargeException)`；**`hashedFiles` 为空**；**目标目录里一个文件都没有** | (a) 把 ④ 挪到 ③ 之前 ⇒ 红在"目标目录为空"上，消息含 `oversize.txt`；(b) 把 ⑤ 挪到 ③ 之前 ⇒ 红在 `hashedFiles` 上（这是 H-4 在导入侧的复现） |
| I3 | `aBinaryRenamedToTxtIsRejectedAsUnsupportedFormatWithoutBeingCopied` | `Failed(reason = UnsupportedBookFormatException)`；目标目录为空；`reason.message` 逐字等于既有那句 | 把 ② 整个删掉 ⇒ 红（会一路 Imported 成"一本乱码书"） |
| I4 | `aZeroByteFileIsRejectedAsEmptyBookFile` | 类恰为 `EmptyBookFileException` | 把 ② 的 `false` 直接翻成 `UnsupportedBookFormatException`（即绕过 `BookRejection`）⇒ 红 |
| I5 | `aVanishedFileIsRejectedAsBookFileMissing` | 列目录后删掉再导 ⇒ `BookFileMissingException` | 同 I4 |
| I6 | ★ `theFourImportTimeRejectionClassesAreExactlyTheseFour` | 四个夹具 → **四个不同的类**，断言写成一份**绝对**的 `(fileName → 类名)` 映射：`missing.txt→BookFileMissing`、`empty.txt→EmptyBookFile`、`broken.bin.txt→UnsupportedBookFormat`、`oversize.txt→BookTooLarge` | 把分类塌成一类 ⇒ **红 3 条**（不是 1 条，多红是信息） |
| I7 | ★ `KNOWN LIMITATION - a whitespace only file imports successfully and only fails when opened` | 一个只含空白字符的 `.txt`：`sniff` 放行、`parseMeta` 不抛 ⇒ **结果是 `Imported`**；并断言**同一个文件**走 `AppNavigator.open` 那条路会得到 `BlankBookFileException`。**这条钉的是"现状"**：`BlankBookFileException` 的判据是 `parse().blocks.isEmpty()`，而导入只跑 `parseMeta` ⇒ **导入期检测不到它** | 谁将来在导入期加上 `parse` 让它变成 `Failed` ⇒ 这条会红。**那时请连注释一起改，别把断言调宽松**（同 §5.4 的提醒机制） |
| I8 | `aDuplicateIsSkippedAndItsCopyIsDeleted` | `existingIds` 含目标哈希 ⇒ `Skipped`；**目标目录里没有残留副本** | 去掉"重复则删副本" ⇒ 红在目标目录文件数上（这个泄漏是静默的：磁盘慢慢涨） |
| I9 | `theCheapPrecheckSkipsWithoutEvenOpeningTheFile` | 名+大小+改时间命中已知条目 ⇒ `Skipped`，且 `hashedFiles` 为空、目标目录为空 | 删掉 ① ⇒ 不再红（**这是预期**：① 只是省成本，不改结论）⇒ ⚠️ 所以这一条**只能**断"没付出成本"，不能断"结论不同"。**在 KDoc 里写明它守的是成本而非正确性** |
| I10 | `parserCandidatesAreTriedInOrderAndTheFirstMatchWins` | 两个假解析器，第一个 `sniff=false`、第二个 `true` ⇒ 用第二个的 `parseMeta`；断言"被调用的解析器序列"恰为 `[p1.sniff, p2.sniff, p2.parseMeta]` | 把遍历改成"只问第一个" ⇒ 红。**这条是给 M4 铺路**：现在候选列表只有 `TxtParser`，遍历逻辑此刻**是死代码**，所以必须有哨兵，否则 M4 加解析器时才发现写错 |
| I11 | `theCharsetFromParseMetaIsNotPersisted` | `Imported` 的数据里**没有** charset 字段；或若有，断言它为 null | 把 `meta.charset` 塞进去 ⇒ 红。依据 §2.1：那份 charset 只看了头部 4096 字节，存下来将来拿它解全书 = **整本乱码且不报错** |

- [ ] **Step 2: 实现**

要点：
- `importOne` 全程**不抛**，一律返回 `ImportOutcome`。⚠️ 但 `CancellationException` 必须原样重抛
  ——同 `AppNavigator.flushBestEffort` 的理由（把取消当普通失败吞掉会让协程在已取消状态下继续干活）。
  配一条用例 `cancellationIsNotSwallowedAsAFailure`。
- 目标文件名：**不要**用源文件名（会撞名）。用 `"<bookId>.txt"`？不行 —— bookId 在 ⑤ 才有。
  用"复制到临时名 → 算哈希 → `renameTo("<bookId>.<ext>")`"。这样目标目录天然去重（同内容同名）。
  配用例 `theCopyIsNamedByItsContentHash`。
- `destDirOf: () -> File` 注入，生产传 `context.filesDir.resolve("books")`
  （**私有目录，spec §3.5 与用户确认过的"原书复制进应用私有目录"**）。
  ⚠️ **不要用 `getExternalFilesDir`** —— 那是 `/sdcard/Android/data/<pkg>/files/`，M1 的推书目录，
  `adb`/用户都能改；而且 `connectedAndroidTest` 收尾会把它整个删掉（`device-pipeline.md` §3.4(b)）。
  书库的副本必须在 `filesDir`（内部存储）。**这一条要在 KDoc 里写出理由。**

- [ ] **Step 3: 验收信号**

- `./gradlew :app:test --rerun-tasks` 全绿；条数用 `grep -rnE "^[[:space:]]*@Test"` 复核
- I2 的两格变异各有失败消息记录
- I6 的"塌成一类 ⇒ 红 3 条"有实测红集（写成集合，**不写"恰好"**）
- I7 与 I10 的 KDoc 都写明"这条钉的是现状/死代码，将来变红时请连注释一起改"

**已知风险（按该被尽早发现排序）**：
1. **I7 的缺口是用户可见的**：书库里会出现一张"能列出、点开报错"的卡片。spec §5.2 第 3 条的
   原话是"书库里多一张永远打不开的卡片，比当场报错更糟" —— 也就是说**本轮明知违反了那句话的精神**。
   两个选项都要摆在文档里：(a) 接受（成本 0，症状是一张会报错的卡片，而错误文案是明确的）；
   (b) 导入期也跑 `parse`（能挡住，但把导入从"快路径"变成"慢路径"，10 本 × 秒级）。
   **本计划选 (a)**，理由是 (b) 与 spec §5 "`parseMeta` 快、`parse` 慢"的分工冲突，
   而 (a) 的症状有明确文案。**决定要写进 KDoc 与验收报告。**
2. TOCTOU（③ 看源、⑤ 哈希副本），见上。
3. `filesDir` 的容量：33 MiB 上限 × 若干本，内部存储可能吃紧。spec §3.5 要求"设置内显示总占用"
   —— 归 Task 9。

- [ ] **Step 4: Commit**

```
feat(app): 单文件导入的五步，拒收先于复制、哈希后于体积守卫
```

---

## Task 5: `ImportQueue` —— ★ 验收标准所在

**依赖的既有契约**：Task 4 的 `BookImporter`；spec §6（「**单个失败不中断整批**；结束后列出失败项
与原因，可单独重试」）、spec §8（「解析在隔离协程内执行并全程 try/catch：**一本坏书不得拖垮整个书库**」）。

**Files:**
- Create: `app/src/main/java/tech/illusion/inkspace/import/ImportQueue.kt`
- Create: `app/src/test/java/tech/illusion/inkspace/import/ImportQueueTest.kt`

**Interfaces:**
- Produces:
  - `class ImportQueue(importer: BookImporter, onProgress: (ImportProgress) -> Unit)`
    - `suspend fun run(entries: List<SourceEntry>): ImportReport`
  - `data class ImportReport(val outcomes: List<ImportOutcome>)` +
    `val imported/skipped/failed` 派生视图 + `val userVisibleFailures: List<Pair<String, String>>`
    （文件名 → **面向用户的中文一句话**）

### 验收标准「一次导入 10 本（含 1 本坏文件）不中断、错误可见」的可执行拆解

**夹具必须是 10 个真实规模的文件，不是 10 个小夹具。**
`verification-methodology.md` §2 第 8 条那条教训是硬的：小夹具会落进退化分支
（106 条 JVM 单测漏掉 U+3000，因为小夹具落在 `splitParagraphs` 的逐行回退分支里，两平台答案一样；
5.9MB 真实语料不会）。而验收标准本身就是"10 本"。

**建议的 10 本**（8 本直接复用 `docs/engineering/acceptance-corpus.md` §1 的语料，
2 本新造，理由见下）：

| # | 文件 | 期望结果 | 覆盖什么 |
|---|---|---|---|
| 0 | `novel-gbk.txt`（422,830 B，GBK） | `Imported` | 主力样本 + 非 UTF-8 编码 |
| 1 | `novel-utf8.txt`（622,214 B） | `Imported` | 与 #0 **解码后逐字节相同** ⇒ **`bookId` 必须不同**（内容哈希算的是字节） |
| 2 | `novel-utf8-bom.txt`（622,217 B） | `Imported` | BOM |
| 3 | **`broken.bin.txt`（65,536 B，NUL 密集）** | **`Failed(UnsupportedBookFormatException)`** | ★ **验收标准里那"1 本坏文件"** |
| 4 | `novel-inline-newline.txt`（614,287 B） | `Imported` | 段内 `\n` |
| 5 | `novel-with-toc.txt`（587,415 B） | `Imported` | 目录页 |
| 6 | `renamed.jpg.txt`（68,786 B，真 JPEG 改名） | **`Imported`** ⚠️ | ★ **KNOWN LIMITATION**：真 JPEG 头部 NUL 比例实测只有 **0.0249**，`sniff` 放行。这**不是**回归，是 §5.4 已裁定"只记录、不升级判据"的边界 |
| 7 | `novel-utf8.txt` 的**副本**（改名 `dup.txt`） | `Skipped` | 去重（同内容不同名 ⇒ 同 bookId） |
| 8 | 【新造】`empty.txt`（0 字节） | `Failed(EmptyBookFileException)` | 第二类错误 |
| 9 | 【新造】`blank.txt`（`printf '\n\n   \t\n\n'`，8 字节） | **`Imported`** ⚠️ | ★ I7 的那条 KNOWN LIMITATION 在批量层的复现。**语料清单里目前缺这个文件**（`acceptance-corpus.md` §1 已自己指出这一缺口） |

> ⚠️ **`oversize.txt`（34,603,008 B）刻意不进这 10 本**：它会让每一轮测试多读 33 MiB。
> 它的 `BookTooLargeException` 由 Task 4 的 I2 单独覆盖（注入一个小上限，
> 同 §5.2 第 4 条"上限参数化只为可测"的口径）。
> **但设备验收（Task 14）要单独推一次它**，因为"从点击到报错的延迟"是设备侧才定得了的项。

**注意这份夹具的一个刻意性质**：10 本里 **`Failed` 恰好 2 本、`Skipped` 1 本、`Imported` 7 本**，
而验收标准的措辞是"含 1 本坏文件"。**两者不冲突**：验收标准点名的坏文件是 #3；#8 是加固用的第二类。
若严格按验收标准只放 1 本坏文件，则 #8 移出、`Failed` 计数为 1。
**两种配置都要跑**，并在报告里分开记 —— 因为"只有 1 本失败"与"有 2 本失败"能区分出
"批处理在第一次失败后就停了"与"在最后一次失败后才停了"这两种不同的错法。

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| Q1 | ★ `tenEntriesWithOneRejectedYieldExactlyThisOutcomeVector` | `report.outcomes` 的**类型序列**恰为一份写死的 10 元列表（`[Imported, Imported, Imported, Failed, Imported, Imported, Imported, Skipped, Failed, Imported]`）。**同时**断 `imported.size == 7`、`failed.size == 2`、`skipped.size == 1` | ⚠️ **只断计数不够**：计数对"两处结果互换位置"零鉴别力。类型序列 + 计数两者都要 |
| Q2 | ★ `aRejectedEntryDoesNotStopTheOnesAfterIt` | 坏文件在**索引 3**（不是末尾，也不是首位）；断言索引 4..9 的结果**逐个**等于期望 | 把 per-item 的 `try/catch` 改成包住整个循环 ⇒ 红，消息里 `outcomes.size` 是 **4** 而不是 10 |
| Q3 | `theFirstFailureDoesNotShortCircuitEvenWhenItIsIndexZero` | 把坏文件挪到索引 0 再跑一遍 ⇒ 仍得 10 条结果 | 同 Q2，但这一格专防"用 `firstOrNull { it is Failed }?.let { return }`"这种写法 |
| Q4 | ★ `everyFailureCarriesAUserFacingChineseSentence` | `report.userVisibleFailures` 恰为一份写死的 `[(fileName, message)]` 列表；每条 message **逐字**等于对应异常类的 `message`；断言**没有**任何一条含 `"Exception"` / 类名 / 堆栈特征串 | 把 `reason.message` 换成 `reason.toString()` ⇒ 红（消息变成 `tech.illusion.inkspace.book.UnsupportedBookFormatException: …`）。**这一格就是"错误可见"的一半** |
| Q5 | `theReportIsCompleteEvenIfEveryEntryFails` | 10 个全坏 ⇒ 10 条 `Failed` | 把 `outcomes` 的收集改成只 `add` 成功项 ⇒ 红 |
| Q6 | `progressIsReportedOncePerEntryInOrder` | `onProgress` 被调 10 次（或 20 次：开始+结束，写死哪一种），且携带的索引序列恰为 `0..9` | 把回调挪出循环 ⇒ 红 |
| Q7 | `entriesAreProcessedSequentiallyNotConcurrently` | 探针记录"进入/离开"事件序列，断言恰为 `[in0,out0,in1,out1,…]` 且**没有**交错 | 换成 `map { async { … } }.awaitAll()` ⇒ 红。**为什么要串行**：并发复制会打满 I/O 且让进度显示无意义；spec §10 的"书库滚动不掉帧"也偏向串行 |
| Q8 | `cancellingTheQueueStopsItAndDoesNotMarkTheRestAsFailed` | 在第 3 项时取消 ⇒ 抛 `CancellationException`（不是返回一份"后 7 项全 Failed"的报告） | 把 `CancellationException` 也 catch 成 `Failed` ⇒ 红。同 `flushBestEffort` 的理由 |
| Q9 | `runningTheSameBatchTwiceImportsNothingTheSecondTime` | 第二遍 10 条里 7 条 `Skipped` | 去掉去重 ⇒ 红 |
| Q10 | ★ `twoFilesWithIdenticalDecodedTextButDifferentBytesGetDifferentBookIds` | #0（GBK）与 #1（UTF-8）**解码后逐字节相同**（语料表已实测：解码后 sha256 都是 `d64e0b117233c265`），但 `bookId` 是**字节**哈希 ⇒ 必须**不同**。断言两个 `bookId` 的**绝对期望值**（取自语料表的 `sha256[:16]`：`e79e7a3934625d7e` 与 `d64e0b117233c265`） | 把 `contentHash` 改成"解码后再哈希" ⇒ 红在绝对值上。⚠️ 只写 `assertNotEquals(id0, id1)` 抓不到"两边同向一起错"（§2 第 7 条） |

- [ ] **Step 2: 实现**

```kotlin
suspend fun run(entries: List<SourceEntry>): ImportReport {
    val outcomes = ArrayList<ImportOutcome>(entries.size)
    entries.forEachIndexed { i, e ->
        onProgress(ImportProgress(index = i, total = entries.size, name = e.name))
        outcomes += importer.importOne(e)   // importOne 自己不抛（除 CancellationException）
    }
    return ImportReport(outcomes)
}
```

**实现刻意极简，因为"不中断"这条性质的全部重量都在 `importOne` 不抛这一点上。**
⚠️ 所以 `ImportQueue` 里**不要**再套一层 `try/catch`：套了之后 Q2/Q5 就**同时**被两层守卫覆盖，
"哪一层在承重"变得不可分辨（`book-core-contracts.md` §8.8「别把冗余守卫写成'真正的防线'」）。
若确实想要双保险，**必须做单删/双删变异**并如实记录哪一层是等价冗余。

- [ ] **Step 3: 验收信号**

- `./gradlew :app:test --rerun-tasks` 全绿
- Q1/Q2/Q4/Q10 四格的失败消息各有记录
- 两种夹具配置（1 本坏 / 2 本坏）各跑一次，报告分开记
- **10 本夹具的真实字节数总和 ≈ 3.0 MB**（不含 `oversize`），单测耗时要记一个数；
  若超过 30s，把大语料换成 `@Ignore` 之外的机制（例如按环境变量开关），
  **但不要换成小夹具** —— 那正是 §2 第 8 条要防的

**已知风险**：
- 语料文件不在 git 里（`acceptance-corpus.md` 记的是它们的性质，不是文件本身）。
  **本任务必须先确认语料在哪、能不能被单测读到。** 若不在仓库里，方案是：
  (a) 把生成脚本提交进仓库（推荐，`acceptance-corpus.md` §4 提到有一份独立 Python 端口
  `inkport.py` 做复算，生成器应同源）；(b) 单测里现场生成等规模语料。
  **不要**把 3 MB 的二进制塞进 git 而不说明。
- Q7 的"串行"是一个**性能决定**，不是正确性决定。若设备实测 10 本串行导入超过用户耐受，
  再改成"有界并发（2~3）"并重跑 Q6/Q7 的变异 —— **改的时候要一起改 Q7 的期望，不要把断言删掉**。

- [ ] **Step 4: Commit**

```
feat(app): 批量导入一坏不中断，逐项结果与面向用户的失败原因
```

---

## Task 6: ★ 平台口径哨兵（文件名排序 / 大小写 / 格式化）

**依赖的既有契约**：`verification-methodology.md` §2 第 8 条的**可执行规则**
（「凡是行为可能带平台口径的地方——正则字符类、字符分类、locale 敏感的大小写与格式化、
浮点数格式化——**哨兵必须"双平台、同输入、同期望值"**。一侧全绿不构成证据」）；
既有共享源集 `book-core/src/crossPlatformTest/kotlin`（`PlatformWhitespaceVectors` /
`PlatformWhitespaceChecks` 的形状）与 `book-core/build.gradle.kts` 里那条
`kotlin.sourceSets["test"].kotlin.srcDir("src/crossPlatformTest/kotlin")`。

**Files:**
- Create: `book-core/src/crossPlatformTest/kotlin/tech/illusion/inkspace/book/FileNameOrderVectors.kt`
- Create: `book-core/src/crossPlatformTest/kotlin/tech/illusion/inkspace/book/FileNameOrderChecks.kt`
- Create: `book-core/src/test/kotlin/.../FileNameOrderJvmTest.kt`（薄壳）
- Create: `book-android/src/androidTest/kotlin/.../FileNameOrderInstrumentedTest.kt`（薄壳）
- Modify: `source/src/main/kotlin/tech/illusion/inkspace/source/FileNameOrder.kt`（实现搬到这里，
  但**判据本体**放 `:book-core` 好让共享源集能编译它 —— 见 Step 2 的位置裁决）

### 为什么这条对 M2 特别相关

M1 末尾那次分歧的形状是：**JDK 的 `\s` 是 ASCII 口径、Android（ICU）的 `\s` 匹配 Unicode 空白**
⇒ 同一份 5,934,305 字节语料，JVM 切 **39,466** 块、设备切 **39,467** 块（差异出在一行两个全角
空格 U+3000）。而 `Anchor` 按 `blockIndex` 存 ⇒ **块索引是平台相关的**。

M2 的口径敏感点比 M1 多，而且**都在用户直接看得见的地方**：

| 口径敏感点 | 为什么危险 | 出处 |
|---|---|---|
| `String.lowercase()` **不带 Locale** | 土耳其语 locale 下 `I` → `ı`（U+0131）而不是 `i`。Android 的默认 locale 跟设备设置走 ⇒ **同一份文件列表在不同头显上排序不同** | StoryPico 的 `listDir` 用的正是 `it.name.lowercase()` |
| `java.text.Collator` | Android 的 `Collator` 走 **ICU**，JVM 走 JDK 自己的实现 ⇒ 中文/日文排序几乎**必然**不同 | 是"按拼音排序"的自然选择，所以会有人去用 |
| `equals(other, ignoreCase = true)` | Kotlin 的 `ignoreCase` 走逐字符 `uppercaseChar`，**不依赖 locale** ⇒ 这一条大概是安全的，但**"大概"不算证据** | `DevShelfScreen` 的 `extension.equals("txt", ignoreCase = true)` |
| `String.format("%.1f")` / `SimpleDateFormat` | 不带 `Locale.ROOT` 时小数点可能是逗号、日期是本地格式 | `humanSize` 已用 `Locale.ROOT` ✓；StoryPico 的 `formatSize` / `formatDate` 用 `Locale.getDefault()` ✗ |

- [ ] **Step 1: 先写向量与断言体（共享源集，一份源码两侧编译）**

`FileNameOrderVectors.kt` 里放**纯数据**，`FileNameOrderChecks.kt` 里放断言体。
**照 `PlatformWhitespaceVectors` 的既有形状写，不要另创一套。**

必须包含的向量（每条都要能说出"哪个平台会先漂"）：

| 组 | 向量 | 期望（两侧同值） |
|---|---|---|
| V-CASE | `["Book.txt", "apple.txt", "Zebra.txt", "banana.txt"]` | 忽略大小写排序后**恰为** `[apple.txt, banana.txt, Book.txt, Zebra.txt]` |
| V-TURKISH | `["Iliad.txt", "ihsan.txt", "İstanbul.txt", "ısırgan.txt"]`（含 U+0130 / U+0131） | 一份**写死的**完整有序列表。⚠️ 这一组的期望值必须由 `lowercase(Locale.ROOT)` 的语义推出，**不能**由"在本机跑一遍"得出 |
| V-CJK | `["丁.txt", "一.txt", "阿.txt", "Z.txt"]` | 一份**写死的**列表。⚠️ 见 Step 2 的裁决：期望值按 **码位序**，**不是**拼音序 |
| V-FULLWIDTH | `["book.ＴＸＴ", "book.TXT", "book.txt", "book.tXt"]` | 扩展名匹配：**只有后三个**是 txt；`ＴＸＴ`（全角 U+FF34…）**不匹配** |
| V-DOTFILE | `[".txt", "a.b.txt", "noext", "trailing."]` | `extension` / `nameWithoutExtension` 的取值逐个写死 |
| V-SIZE | `[0L, 1023L, 1024L, 1048575L, 1048576L, 34603008L]` | `humanSize` 的输出逐个写死（含 `"33.0 MB"`），**locale 无关** |

- [ ] **Step 2: ★ 位置与判据的两个裁决（这一步是本任务真正的产出）**

**裁决 A：排序判据用 `lowercase(Locale.ROOT)` + 码位序，明确不用 `Collator`。**

理由是被本条规则**逼出来的**，不是审美：`Collator` 在两侧一定是 ICU vs JDK，
**"双平台同期望值"这条要求本身就把 `Collator` 排除了**。代价是中文按码位排（≈ Unicode 顺序，
不是拼音）——对"排序：书名"这一项，用户看到的是"一、丁、阿"这种顺序而不是拼音序。
**这个代价必须写进 KDoc 与 spec 旁的墓碑**，并注明：
若 M5 真要拼音序，正确做法是**自带一份拼音表**（应用自己的数据，两平台同结果），
而**不是**换成 `Collator`。

**裁决 B：判据实现放 `:book-core`（例如 `book/FileNameOrder.kt`），`:source` 只转发。**
理由：共享源集 `crossPlatformTest` 由 `:book-core` 的 `test` 与 `:book-android` 的 `androidTest`
**两侧编译**，它只能看见 `:book-core` 的 main。把实现放 `:source` 会让向量无法在设备侧编译
（`:book-android` 不依赖 `:source`）。⚠️ **不要**为此让 `:book-android` 去依赖 `:source`
——那会把依赖图弄成环状风险区。

- [ ] **Step 3: 两侧薄壳 + build 文件的 `srcDir`**

`:book-android/build.gradle.kts` 里那条同源的 `srcDir` **已经存在**（M1 Task 13 加的），
确认它把新文件也编进来了即可。若不是同一个目录，**改 build 文件，不要复制源码**
——「复制成两份不行：改了一侧、另一侧照旧全绿，正好是本条要防的那个形态」。

- [ ] **Step 4: 变异对照（形状与 M1 那次一样：红在不同向量上是设计意图）**

| # | 变异 | 期望红集 |
|---|---|---|
| X1 | `lowercase(Locale.ROOT)` → `lowercase()` | **JVM 侧可能全绿**（本机 locale 是 en/zh），**设备侧看设备 locale**。⚠️ 所以这一格**必须**在 `Locale.setDefault(Locale("tr"))` 的包裹下再跑一次，否则它是一格无鉴别力的对照。记两次结果 |
| X2 | 码位序 → `Collator.getInstance()` | 至少 V-CJK 那条向量在**某一侧**红。若两侧都绿 ⇒ **说明向量不够狠**，加一组更能分辨的（例如 `["zh.txt","中.txt","ä.txt","z.txt"]`） |
| X3 | `ignoreCase = true` → `lowercase() == "txt"` | V-TURKISH 组在 tr locale 下红 |
| X4 | `humanSize` 去掉 `Locale.ROOT` | V-SIZE 在 `Locale.setDefault(Locale.GERMANY)` 下红（小数点变逗号） |

⚠️ **X1/X3/X4 都需要"改 default locale"这个动作**，而它是**进程全局状态**。
两条纪律：(a) `@Before`/`@After` 严格恢复；(b) **不要**并行跑这些用例
（Gradle 默认单 fork 顺序跑，但若将来开 `maxParallelForks` 会互相污染 ⇒ 在 KDoc 里写一条警告）。

- [ ] **Step 5: 顺带补一类"口径快照"测试（与一致性哨兵分清）**

§2 第 8 条允许一类**期望值刻意相反**的测试：两侧各钉自己平台的语义
（例如 `Collator.getInstance(Locale.CHINESE).compare("中","阿")` 的符号）。
**它们不是一致性哨兵，是那份分歧本身的存档。**
⚠️ **两类必须在 KDoc 里分清**，否则后人会为了"让两边看起来一样"把口径快照删掉
（这条警告是 §2 第 8 条自己写的）。

- [ ] **Step 6: 验收信号**

- `./gradlew :book-core:test` 全绿
- 设备侧：`am instrument` 驱动已装的 test APK 跑 `FileNameOrderInstrumentedTest` 全绿
  （**不要**用 `connectedAndroidTest`，见 Global Constraint 13）
- **两侧断言的期望值逐条相同**（用 `diff` 比一次两侧的向量文件哈希，证明它们真的是同一份源码）
- X1–X4 四格各有红集与失败消息；X2 若两侧全绿则必须换向量并重跑

**已知风险**：
- 设备 locale 无法在 instrumented 里可靠地改（`Locale.setDefault` 只影响 JVM 层，
  某些 ICU 路径读的是系统配置）⇒ **X1/X3 在设备侧可能做不出对照**。
  这时按纪律**如实记"设备侧无对照"**，不要把 JVM 侧的红当成两侧都验过。
- V-CJK 的期望值一旦写死，将来"改成拼音序"就会红 —— **那是预期**，届时连注释一起改。

- [ ] **Step 7: Commit**

```
test(book-core): 文件名排序与格式化的双平台向量，排序判据裁定为码位序
```

---

## Task 7: Room 书库表 v2 + `BookDao` 的排序与搜索查询

**依赖的既有契约**：`persistence-and-build.md` §1.7（`BookDao.all()` 的排序契约与那处
**如实标注的鉴别力缺口**）、§1.8（Room 层的选择；**为什么必须有 instrumented 层**）、
§8 第 7 条（**`percent` 目前无任何读取路径** —— M2 一加百分比显示就要先确认那一行是不是当前
flush 周期的）、§9 的检查清单（「加了列/改了类型 ⇒ 必须动 `version` 与迁移」）；
`book-core-contracts.md` §2.1（**不得**缓存 `parseMeta` 的 charset）。

**Files:**
- Modify: `data/src/main/kotlin/tech/illusion/inkspace/data/BookEntity.kt`
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/ImportFailureEntity.kt`
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/ImportFailureDao.kt`
- Modify: `data/src/main/kotlin/tech/illusion/inkspace/data/BookDao.kt`
- Modify: `data/src/main/kotlin/tech/illusion/inkspace/data/InkSpaceDatabase.kt`（version 1 → 2 + Migration）
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/BookRepository.kt`
- Create/Modify: `data/src/androidTest/kotlin/.../{LibraryQueriesRoundTripTest,MigrationV1ToV2Test}.kt`
- Create: `data/src/test/kotlin/.../FakeBookDao.kt` + `BookRepositoryTest.kt`

### 新列与新表，以及每一条的判据

`BookEntity` 现有：`id`（内容哈希）/ `title` / `author` / `format` / `filePath` / `importedAt` / `lastReadAt`。

| 新增 | 类型 | 为什么 | 为什么**不是**别的形状 |
|---|---|---|---|
| `sizeBytes` | `Long` | spec §3.5「设置内显示总占用」；书库卡片也要显示 | 不用每次 `File.length()`：副本可能已被删，那时应显示"最后已知大小"而不是 0 |
| `coverPath` | `String?` | spec §7.5 封面墙。TXT 无封面 ⇒ 恒为 null，走占位封面 | 不存位图 blob（Room 里放大对象会拖垮查询） |
| `addedAtSourcePath` | `String?` | 失败项重试与"这本书从哪来"的展示 | — |
| **不加** `charset` | — | §2.1：`parseMeta` 那份只看了头部 4096 字节，存下来将来拿它解全书 = **整本乱码且不报错**。「当前 `BookEntity` 没有 charset 列，所以这条在结构上不可达——**但那是巧合，不是防线**」 | 真要缓存，必须缓存 `parse` 那一份，且与"用户手动切换编码"共用同一字段 ⇒ 属 M5 |
| **不加** `importError` | — | 失败项**没有 bookId**（哈希从未算出来）⇒ 无法放进以 `id` 为主键的 `books` | 见下 |

**新表 `import_failures`**：`sourcePath`（主键）/ `fileName` / `reason`（面向用户的中文一句话）/
`reasonClass`（类简名，便于统计与重试策略）/ `failedAt`。

**为什么失败项要持久化而不是只放在内存里**：验收标准是「**错误可见**」。
一份只活在 `ImportReport` 里的失败列表，用户离开书库页再回来就没了 ——
而 spec §7.5 明写「失败显示错误态并可重试」，重试需要 `sourcePath`。
⇒ **"错误可见"这条验收标准推出了一张表**，这不是过度设计。

- [ ] **Step 1: 先写失败的 instrumented 测试（真实 SQLite）**

**为什么这一层必须是 instrumented**（§1.8 逐字）：「`@Entity` 到列的映射、Float/Int/Long 的
类型转换、`@PrimaryKey` 的 REPLACE 冲突策略、KSP 生成的 `_Impl` 是否与 `@Database` 声明自洽，
**都只在真实运行时暴露**」。

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| T1 | `allBooksOrderReadFirstThenNewestImportWithNullsLast` | **迁移既有那条用例，不要重写**。⚠️ 连带迁移它的**夹具取值教训**：「读过的两本反而拥有**最大** `importedAt`」，这样任何只靠 `importedAt` 的排序从**第 0 位**就错 | 丢掉第二排序键 ⇒ 只影响并列组内部，而并列顺序在 SQL 里**未指定**。§1.7 已如实标注这处鉴别力缺口，**照原样保留标注，不要改写用例** |
| T2 | `booksSortedByTitleUsesTheAppSideComparatorNotSqlCollate` | 断言 DAO **不做**书名排序（返回未排序或按 rowid），书名排序由 Task 6 的 `FileNameOrder` 在应用侧做 | ⚠️ **裁决**：SQLite 的 `COLLATE NOCASE` 只对 ASCII 生效、`COLLATE LOCALIZED` 是 Android 特有且随 locale 变 ⇒ **两者都违反 Task 6 的双平台规则**。所以书名排序**必须**在应用侧。变异：改成 `ORDER BY title COLLATE LOCALIZED` ⇒ 这条红 |
| T3 | `sortByImportedAtAndByLastReadAtEachReturnTheirOwnOrder` | 三种排序（最近阅读/导入时间/书名）各一条断言，**都断完整有序 id 列表** | 把两个 `ORDER BY` 写反 ⇒ 各红一条 |
| T4 | `searchMatchesTitleAndAuthorCaseInsensitivelyForAscii` | `LIKE '%' || :q || '%'`（配 `COLLATE NOCASE`）能命中 title 与 author | ⚠️ **已知边界**：`NOCASE` 只对 ASCII 生效 ⇒ 中文无大小写问题、拉丁重音字母不归一。**加一条 KNOWN LIMITATION 用例钉住现状**（搜 `"cafe"` 匹配不到 `"café"`）。spec §5 末要求的"全半角/繁简归一"属**书内搜索**（M5），书库搜书不做 |
| T5 | `upsertingTheSameBookIdTwiceReplacesInsteadOfThrowing` | REPLACE 冲突策略 | 换 `ABORT` ⇒ `SQLiteConstraintException: UNIQUE constraint failed`（与 §1.8 的 I2 同形状） |
| T6 | `importFailuresAreKeyedBySourcePathAndReplaceOnRetry` | 同一 `sourcePath` 失败两次 ⇒ 表里**恰 1 行**，`failedAt` 是后一次 | 主键换成自增 ⇒ 红（2 行） |
| T7 | ★ `totalSizeOnDiskSumsEveryBook` | `SELECT SUM(sizeBytes)` 对空表返回 **0 而不是 null**；三本书返回三者之和的**绝对值** | 忘了 `IFNULL(...,0)` ⇒ 空表那条红（`NullPointerException` 或 `expected:<0> but was:<null>`）。⚠️ 这是 SQL 层最容易漏的一格 |
| T8 | ★ `theMigrationFromV1ToV2KeepsExistingBooksAndProgress` | 用 v1 schema 建库、插一本书 + 一条进度 → 迁移 → 断言书还在、**进度的 `blockIndex`/`charOffset` 逐字未变**、新列为默认值 | 把 Migration 改成 `DROP TABLE books` ⇒ 红。⚠️ 见 Step 2 的迁移裁决 |
| T9 | ★ `theProgressPercentReadByTheLibraryIsAFlowSoItUpdatesAfterTheFlushLands` | 见下方"进度环的时序风险"。断言：先 `record` 不 `flush` ⇒ Flow 发的仍是旧值；`flush` 之后 Flow **发一次新值** | 把 DAO 的返回类型从 `Flow<…>` 改成 `suspend fun` 一次性读 ⇒ 红（收不到第二次发射） |

### ⚠️ 进度环的时序风险（本任务最值得一读的一段）

`AppNavigator.back()` 的实现顺序是**先清状态、后 flush**（它的 KDoc 逐字写着"清状态是同步的，
用户点'书架'立刻就走；flush 在 `gate` 内继续"）。

⇒ **书库页在 `back()` 清状态的那一刻就重组了，而那一本的 flush 还没落盘。**
如果书库卡片的进度环是"进入书库时一次性 `suspend` 读 `progress.percent`"，
用户看到的是**上一次 flush 周期的旧百分比** —— 而 flush 周期是 **10 秒**。
症状：读了 5 分钟、退回书库，进度环显示的是 5 分钟前的位置。**看起来像"进度没保存"。**

**这正是 §8 第 7 条预警的那件事**：「`percent` 字段目前无任何读取路径……如果 M2 加了百分比显示
而有人直接读 `progress.percent`，要先确认那一行是不是当前 flush 周期的」。

⇒ **裁决：书库的进度必须是 `Flow`**（Room 2.6.1 的 `@Query` 支持返回 `Flow`，
由 `room-ktx` 提供 —— **API 形状待确认**，核实办法：`javap` 一下生成的 `_Impl` 看
`CoroutinesRoom.createFlow` 是否被调用；或直接看 `data/build/generated/ksp/**/BookDao_Impl.java`）。
T9 钉住它。**不要**改 `back()` 的顺序去凑这个 —— 那个顺序有自己的哨兵
（`leavingTheReaderThenOpeningAnotherBookFlushesFirst`）。

- [ ] **Step 2: 迁移的两条路，选一条并写清代价**

| 方案 | 做法 | 代价 |
|---|---|---|
| **A（推荐）** | `version = 2` + 手写 `Migration(1,2)`（`ALTER TABLE books ADD COLUMN …` ×3 + `CREATE TABLE import_failures …`）+ **打开 `exportSchema = true`** 并配 KSP 参数 `room.schemaLocation`，把 schema JSON 提交进仓库，用 `MigrationTestHelper` 写 T8 | ⚠️ **只打开 `exportSchema` 而不配 KSP 参数会复现 §1.8 记的那条持续警告** `Schema export directory was not provided`。且 schema JSON 要进 git |
| B | `fallbackToDestructiveMigration()` | 开发机上那本书的进度会被清掉。M2 前无外部用户，代价小；但 M3 加划线表时同样的问题会再来一次，且那时**用户数据是真的** |

**本计划选 A**，理由：`persistence-and-build.md` §9 的检查清单已经把
「加了列/改了类型 ⇒ 必须动 `version` 与迁移」写成硬项；而且 T8 是**唯一**能证明
"M1 存下来的进度在 M2 之后还在"的断言 —— 那正好是 M1 验收标准第 6 条的延续。

- [ ] **Step 3: `BookRepository` 与它的纯 JVM 单测**

`BookRepository` 只做"把 DAO 的原始行拼成书库页要的视图"，**不认识 Compose**，
所以用 `FakeBookDao` 就能纯 JVM 测：排序键选择、搜索过滤、`Imported`→`BookEntity` 的映射、
失败项与书籍的合并列表（书库页要同时显示成功卡片与错误卡片）。

⚠️ **`FakeBookDao` 是 REPLACE 的近似，不等价** —— §1.8 已实测：
`FakeProgressDao.byBook` 用 `writes.lastOrNull { … }` 不会抛约束错误，I2 证实两者不等价。
**所以 T5 那类冲突策略断言只能在 instrumented 层做，纯 JVM 层不许声称覆盖了它。**

- [ ] **Step 4: 验收信号**

- `./gradlew :data:assembleDebug` BUILD SUCCESSFUL，KSP 无新警告
  （若打开了 `exportSchema` 但忘了 `room.schemaLocation`，这里会有一条持续警告 ⇒ 视为失败）
- `./gradlew :data:test` 全绿；`:data` 的 instrumented 用 `am instrument` 跑全绿
- ⚠️ **`:data` 的变异实验要比对 jar 的 mtime**（§4.1：`:data` 的测试 classpath 取自 **jar**，
  而且是**两个不同的 Gradle 任务**；陈旧 jar 让变异检测不到，**不变就是假绿**）。
  加 `--rerun-tasks`，**不要**用 `-x` 排除 `bundleLib*ToJar*` 任务
- T7 / T8 / T9 三格各有失败消息记录
- `:data` 四条 classpath 的 `androidx.compose` 命中数仍为 **0**（§5.4）

**已知风险**：
- 打开 `exportSchema` 会在仓库里引入自动生成的 JSON。若 reviewer 不接受，退到方案 B 并
  **在 KDoc 与本文件里各留一条墓碑**，说明"M3 之前必须补迁移"。
- `import_failures` 以 `sourcePath` 为主键：同一个源路径下文件被换掉、再次失败 ⇒ 覆盖旧行。
  可接受（重试要的就是最新那次）。但**若用户从两个不同目录导入了同名文件**，两行互不干扰 ✓。
- T4 的 `NOCASE` 边界是**真实可见的**：英文书名搜 `"café"` 与 `"cafe"` 不互通。
  用 KNOWN LIMITATION 用例钉现状，**别偷偷加一个自制的归一化函数** —— 那会与 M5 的
  "全半角、大小写、繁简归一化"重复实现两份。

- [ ] **Step 5: Commit**

```
feat(data): 书库表升到 v2，失败项独立成表，进度按 Flow 暴露给书库
```

---

## Task 8: `book_groups` 多对多与分组筛选（**唯一可整块延后的任务**）

**依赖的既有契约**：spec §3.5（「`book_groups` 与 `books` 为**多对多**（一本书可属多个分组），
支撑 v1 的书库分组筛选」）、spec §7.5（顶部有"分组筛选"）；Task 7 的 v2 迁移。

**Files:**
- Create: `data/src/main/kotlin/tech/illusion/inkspace/data/{BookGroupEntity,BookGroupCrossRef,BookGroupDao}.kt`
- Modify: `InkSpaceDatabase.kt`（并进 Task 7 的 v2 迁移，**不要**再单独升一个版本）
- Create: `data/src/androidTest/kotlin/.../BookGroupRoundTripTest.kt`

**目标**：把 spec §3.5 的多对多落成表，并让书库页能按分组筛。

⚠️ **排期提示**：这是本轮**唯一**可以整块砍掉而不影响验收标准（"一次导入 10 本…"）的任务。
若砍，**必须在 spec §7.5 旁与本文件里各留一条墓碑**，写明"分组按 spec 属 M2，因排期后移，
不是归属变更"。**不要**把它记成"本来就属 M5"。

- [ ] **Step 1: 先写失败的 instrumented 测试**

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| G1 | `oneBookCanBelongToTwoGroupsAndBothQueriesSeeIt` | 交叉表两行 ⇒ 两个分组的查询各返回这本书；断言两次查询的**完整 id 列表** | 把交叉表主键写成只 `bookId` ⇒ 第二次插入 REPLACE 掉第一行 ⇒ 红（其中一个分组查不到）。**这一格就是"多对多"这条 spec 要求的可执行形式** |
| G2 | `deletingABookRemovesItsGroupMembershipsButNotTheGroups` | 删书后交叉表无该 bookId、`book_groups` 行数不变 | 去掉 `onDelete = CASCADE` ⇒ 交叉表留孤儿行 ⇒ 红。⚠️ **外键与级联只在真实 SQLite 生效**，且 Room 默认**不开** `PRAGMA foreign_keys` 之外的东西 —— 需确认 `@ForeignKey` 的 `onDelete` 真的被 KSP 生成进 DDL（**待确认**，核实办法：读 `data/build/generated/ksp/**/InkSpaceDatabase_Impl.java` 里的 `CREATE TABLE` 语句） |
| G3 | `deletingAGroupDoesNotDeleteItsBooks` | 反方向 | 把 `onDelete` 加到 group 那一侧的 books 外键上 ⇒ 红（书没了） |
| G4 | `theUngroupedFilterReturnsBooksWithNoCrossRefRow` | "未分组"是一个虚拟筛选项，用 `NOT EXISTS` 实现；断言完整 id 列表 | 改成 `LEFT JOIN … WHERE groupId IS NULL` 而忘了 `DISTINCT` ⇒ 多分组的书重复出现 ⇒ 红 |
| G5 | `groupNamesAreUniqueCaseSensitively` | 同名分组第二次插入被拒或被 REPLACE（写死哪一种） | ⚠️ **不要**用 `COLLATE NOCASE` 做唯一约束 —— 同 T2 的理由（ASCII-only + locale 相关） |

- [ ] **Step 2: 实现要点**

- 交叉表主键是 **`(bookId, groupId)` 复合主键**（G1 的承重点）。
- 两条 `@ForeignKey`：`books.id` 上 `onDelete = CASCADE`（书删了成员关系跟着走）、
  `book_groups.id` 上 `onDelete = CASCADE`（分组删了成员关系跟着走，但书不动）。
- **并进 Task 7 的同一次 v2 迁移**。两个任务各升一版会让迁移路径变成 1→2→3，
  而 v2 从未发过货 ⇒ 白多一条迁移。**若 Task 8 被砍，Task 7 的 v2 里也不要留空表。**

- [ ] **Step 3: 验收信号**

- instrumented 全绿（`am instrument`）
- G1/G2/G4 三格各有失败消息
- 读一次生成的 `InkSpaceDatabase_Impl.java`，**确认 DDL 里真的有 `ON DELETE CASCADE`**
  （这一条是"待确认"转成"已确认"的唯一途径）

**已知风险**：
- Room 的 `@ForeignKey` 需要 `PRAGMA foreign_keys = ON`；Room 默认会开，但**版本相关**，
  必须由 G2/G3 实测背书而不是相信文档。
- 分组的 UI（Task 12 顶栏的筛选器）在**只能人工验**那一栏。逻辑（筛选后的 id 列表）在
  `LibraryViewModel` 里纯 JVM 可测。

- [ ] **Step 4: Commit**

```
feat(data): book_groups 多对多与级联，未分组筛选用 NOT EXISTS
```

---

## Task 9: 删除书籍与占用统计

**依赖的既有契约**：spec §3.5（「删除书籍 = 删副本 + 删该书划线/书签/进度；提供单本删除与多选批删，
设置内显示总占用。**删除确认文案需说明「卸载应用会一并清除书库」**」）；
用户原话「原书复制进应用私有目录 我觉得没问题，**能支持删除就可以**」——
**这是用户明确点名的验收条件，不是可选项**。

**Files:**
- Modify: `data/src/main/kotlin/tech/illusion/inkspace/data/BookRepository.kt`
- Modify: `data/src/main/kotlin/tech/illusion/inkspace/data/{BookDao,ProgressDao}.kt`（加 delete）
- Create: `data/src/test/kotlin/.../BookDeletionTest.kt`（纯 JVM，假 DAO + `TemporaryFolder`）
- Create: `data/src/androidTest/kotlin/.../BookDeletionRoundTripTest.kt`

**Interfaces:**
- Produces: `suspend fun BookRepository.delete(bookIds: Set<String>): DeleteReport`
  （`DeleteReport(deletedRows, deletedFiles, missingFiles, freedBytes)`）

- [ ] **Step 1: 先写失败的测试**

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| D1 | ★ `deletingABookRemovesTheRowTheProgressAndTheCopy` | 三件事**逐个**断言：`books` 无该 id、`progress` 无该 bookId、副本文件 `exists() == false`；`freedBytes` 等于副本长度的**绝对值** | 三格单删变异：(a) 不删行 ⇒ 红 1；(b) 不删进度 ⇒ 红 1；(c) 不删文件 ⇒ 红 1。**三格必须各红一条，不许合并** —— 这样"哪一件漏了"可分辨 |
| D2 | `deletingABookWhoseCopyIsAlreadyGoneStillRemovesTheRow` | 先手动删副本 ⇒ 仍删行；`missingFiles` 含该文件名 | 把文件删除写成 `require(file.delete())` ⇒ 红（异常） |
| D3 | ★ `deletingOneOfTwoBooksLeavesTheOtherIntact` | 断言剩下那本的**行、进度、副本三者都在**，且它的 `blockIndex`/`charOffset` **逐字未变** | 把 `WHERE id IN (:ids)` 的 `IN` 写成无条件删 ⇒ 红。⚠️ 这是本轮最危险的一个写错方式（一次点击清空书库），必须有哨兵 |
| D4 | `batchDeleteIsAtomicPerBookNotPerBatch` | 三本里第二本的文件删除抛异常 ⇒ 第一、三本仍被完整删除，报告里第二本记为部分失败 | 用一个包住整批的 `try` ⇒ 红。**与 Task 5 的"一坏不中断"同形状** |
| D5 | `totalSizeOnDiskDropsByExactlyTheDeletedBytes` | 删除前后 `SUM(sizeBytes)` 的差**等于绝对值** | 忘了先读 `sizeBytes` 再删行 ⇒ 差值为 0 ⇒ 红 |
| D6 | `theConfirmationTextSaysUninstallingClearsTheLibrary` | 纯字符串常量断言：确认文案**包含**「卸载应用会一并清除书库」这一句 | 改掉文案 ⇒ 红。⚠️ 这是把 spec 的一句文案要求变成**可执行**断言的最便宜办法 —— 否则它只是散文 |
| D7 | `deletingABookAlsoClearsItsImportFailureRowIfAny` | 同一 `sourcePath` 的失败行被清 | 忘了 ⇒ 红 |

⚠️ **划线与书签表属 M3，本轮不建**（同 M1"不要预建"的口径）。
但 `delete` 的 KDoc 必须写一行：「M3 加 `highlights` / `bookmarks` 表时，**这里要补两条删除**，
并给 D1 加两格断言」——`verification-methodology.md` §4 规则 4 的墓碑纪律。

- [ ] **Step 2: 实现要点**

- 顺序：**先读 `sizeBytes` 与 `filePath` → 删文件 → 删进度 → 删失败行 → 删 books 行**。
  行最后删，是为了让"文件删失败"时仍有行可重试。配用例 `theRowSurvivesIfEverythingElseFailed`？
  ——⚠️ **不加**：那与 D2 的方向相反（D2 要求文件不在时行照删）。两者的分界是
  「文件**已经不在**」vs「文件**删不掉**（权限/占用）」。**只钉 D2 这一支，另一支如实标注"哨兵状态：无"。**
- 若 Task 8 落地：`books` 行删掉时交叉表由 CASCADE 清（G2 已钉），**不要在这里再手删一遍**
  ——那是等价冗余，且会掩盖 CASCADE 是否真的生效。

- [ ] **Step 3: 验收信号**

- `./gradlew :data:test` + instrumented 全绿；`:data` 变异记得比对 jar mtime
- D1 的三格单删变异各红一条（红集写成集合）
- D3 有失败消息记录（这是"一次点击清空书库"的唯一防线）

**已知风险**：
- `filesDir` 下的副本以 `<bookId>.<ext>` 命名 ⇒ **同内容的两条 books 行不可能存在**（主键就是哈希），
  所以"删一本会不会删掉另一本共享的副本"这个问题**结构上不存在**。
  ⚠️ 但**这是巧合的结论，依赖命名规则**；若将来改成按源文件名命名，它立刻成立。
  在 KDoc 里标出它依赖的那条路径事实（§4 的"第三种形态"）。
- "多选批删"的 UI 在**只能人工验**那一栏；选中集合的语义在 `LibraryViewModel` 里纯 JVM 可测。

- [ ] **Step 4: Commit**

```
feat(data): 删除书籍的三件事各自成断言，批删一坏不中断
```

---

## Task 10: `ImportWorker` 薄壳与 WorkManager 接线

**依赖的既有契约**：Task 1 的版本裁决与 P2 实测；Task 5 的 `ImportQueue`；
spec §6（「用 WorkManager 执行队列：切后台、摘头显、网络抖动均不致整批失败，天然带重试」）。

**Files:**
- Create: `app/src/main/java/tech/illusion/inkspace/import/{ImportWorker,ImportScheduler}.kt`
- Create: `app/src/androidTest/java/tech/illusion/inkspace/import/ImportWorkerInstrumentedTest.kt`

**目标**：把 `ImportQueue` 挂进 WorkManager，且**把判定一行都不放进 Worker**。

### ★ 本任务最容易写错、且写错后症状最难看出的一处：`Result` 语义

WorkManager 的重试机制是**整个 Worker** 级别的。若 Worker 在"有若干项失败"时返回
`Result.retry()` 或 `Result.failure()`，后果分别是：

- `retry()` ⇒ **整批重跑**。7 本已导入的书会再走一遍 —— 靠 Task 5 的去重挡住（`Skipped`），
  所以不会翻倍，但会白复制/白哈希一轮，而且**失败的那一本会永远重试下去**。
- `failure()` ⇒ 用户在系统层面看到"任务失败"，而实际上 7 本导入成功了。**验收标准的"不中断"
  在 UI 上被否定。**

⇒ **裁决：`ImportWorker` 永远返回 `Result.success()`，逐项失败写进 `outputData`。**
"重试"的语义归**用户**（书库页错误卡片上的"重试"按钮 = 重新入队一个只含那一项的 work），
不归 WorkManager。

- [ ] **Step 1: 先写失败的 instrumented 测试**

用 `androidx.work:work-testing` 的 `WorkManagerTestInitHelper` +
`TestListenableWorkerBuilder`。**⚠️ 这两个 API 的确切形状属"待确认"**
（2.10.x 的签名可能与旧文档不同）。**核实办法**：
`javap -classpath <work-testing-2.10.5 的 classes.jar> androidx.work.testing.WorkManagerTestInitHelper`
与 `androidx.work.testing.TestListenableWorkerBuilder`，把实际签名抄进本文件。
**不要照记忆写 API。**

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| W1 | `theWorkerRunsTheQueueAndReportsEveryOutcome` | 10 项输入 ⇒ `outputData` 里 `imported == 7`、`failed == 2`、`skipped == 1`（**绝对值**） | 把 `outputData` 忘了写 ⇒ 红（读到默认值 0） |
| W2 | ★ `theWorkerSucceedsEvenWhenSomeItemsFailed` | `WorkInfo.State == SUCCEEDED`，同时 `outputData.failed == 2` | 改成"有失败就 `Result.failure()`" ⇒ 红，消息 `expected:<SUCCEEDED> but was:<FAILED>`。**这一格就是"不中断"在 WorkManager 层的形式** |
| W3 | `theWorkerNeverAsksWorkManagerToRetry` | 断言 `WorkInfo.runAttemptCount == 1` | 改成 `Result.retry()` ⇒ 红（会 >1） |
| W4 | ★ `enqueuingTheSameBatchTwiceRunsItOnce` | `enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, …)`；连点两次导入 ⇒ 只有一个 `WorkInfo` | 改成 `REPLACE` ⇒ 红（第一批被取消）；改成不用 unique ⇒ 红（两个 WorkInfo）。⚠️ **`KEEP` 还是 `APPEND` 是一个真实的语义选择**：`KEEP` = "正在导入时再点导入按钮，第二次被忽略"；`APPEND` = "排在后面"。**选 `APPEND`**（用户勾了新的一批，忽略掉是说不出理由的），并让这条用例断 `APPEND` 的语义（两个 WorkInfo，顺序执行）。**这一格的期望值请在实现前定死，别边写边改** |
| W5 | `theWorkerBodyIsAThinShell` | 一条**结构性**断言：`ImportWorker.kt` 的非注释行数 ≤ 40（用测试读源文件，或改成 code review 检查项） | ⚠️ 这一条**不是**一条好的自动化断言（行数会因格式化漂移）。**建议改为验收信号里的人工检查项**，不要写成会误报的用例 |
| W6 | `theInputDataCarriesSourcePathsAndSurvivesSerialisation` | 10 条路径进 `Data`、出来逐字相同。⚠️ **`Data` 有 10KB 上限** ⇒ 若路径很长会截断/抛异常。用一条**长路径**夹具钉住边界 | 超限时静默丢项 ⇒ 红。**这是一个真实的坑**：`Data` 不是任意大的 |

- [ ] **Step 2: 实现要点**

```kotlin
class ImportWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val paths = inputData.getStringArray(KEY_PATHS) ?: return Result.success()
        val graph = AppGraph(applicationContext)          // ⚠️ 见下方的单例风险
        val report = graph.importQueue.run(paths.map { … })
        return Result.success(workDataOf(
            KEY_IMPORTED to report.imported.size,
            KEY_SKIPPED  to report.skipped.size,
            KEY_FAILED   to report.failed.size,
        ))
    }
}
```

⚠️ **`AppGraph` 的单例风险，必须处理。** `AppGraph` 的 KDoc 写着：
「`progressRepository` 会（被多构造一次）—— 而它持有那**一格**待写值……**两个 Repository 实例
意味着两格互不可见的待写值**，一个的 flush 不会落另一个的位置。因此调用方必须把本类当单例用」。
`ImportWorker` 在 **WorkManager 的线程池**里被实例化，`AppRoot` 的 `remember` 管不到它
⇒ **在 Worker 里 `AppGraph(applicationContext)` 会开出第二个 `ProgressRepository`。**

导入路径本身不 `record` 进度，所以**今天无害**；但这是一条会在 M3/M5 咬人的定时炸弹。
**两个选项：**
- (a) 把 `AppGraph` 改成进程级单例（`AppGraph.get(context)`，双检锁，同 `InkSpaceDatabase.get`）。
  **推荐** —— 它把"必须当单例用"这条散文约束变成结构约束。
- (b) 只在 Worker 里构造导入所需的那几件（`BookDao` / `TxtParser` / `LocalFileSource`），
  **不碰 `progressRepository`**。

**选 (a)，并加一条纯 JVM 用例** `theGraphIsTheSameInstanceForTheSameApplicationContext`：
断言两次 `AppGraph.get(ctx)` 返回**同一个** `progressRepository` 引用。
变异：去掉双检锁 ⇒ 红。**这条用例把 `AppGraph` KDoc 里那条"哨兵状态：无"的散文护栏补成可执行的。**

- [ ] **Step 3: 验收信号**

- instrumented 全绿（`am instrument`；**不要** `connectedAndroidTest`）
- W2/W4/W6 三格各有失败消息
- `ImportWorker.kt` 人工核对：`doWork` 里**没有任何** `if`/`when` 形式的业务判定
- Task 1 P2 的冷启动基线与本任务落地后的对比数字（WorkManager 的 ContentProvider 影响）
- `work-testing` 的两个 API 签名已由 `javap` 抄进本文件，无"待确认"残留

**已知风险**：
- `WorkManagerTestInitHelper` 用的是同步执行器，**不验真实调度**（约束、退避、进程死亡续跑
  全都测不到）。⇒ **"摘头显后队列续跑"这条只能人工验**（Task 14），
  instrumented 只覆盖 `Result` 语义与入队策略。**在 KDoc 里写清这条界线。**
- `Data` 的 10KB 上限（W6）。若 10 本的路径超限，改成把路径写进一张临时表、`inputData` 只带一个批次 id。
  **这条要在实现前用真实路径长度估一次**（`/sdcard/Download/...` 约 40 字节/条 ⇒ 10 条约 400 字节，
  安全；但"整机浏览"的深目录可能到 200 字节/条 ⇒ 仍安全。**估算写进 KDoc**）。

- [ ] **Step 4: Commit**

```
feat(app): 导入 Worker 只做搬运，逐项失败不换成整批重试
```

---

## Task 11: 权限门与文件选择器 `BookPickerSheet`

**依赖的既有契约**：spec §6「选择器形态」（「沿用 StoryPico `MediaPickerSheet` 的形态：
左侧分类栏 + 面包屑 + 文件列表 + 多选 + 底部确认；`BasicSheet` + `backgroundMaterial` +
`PicoTheme` + `spatialHoverEffect`」）、spec §6「权限」（「首次进入选择器时给出说明屏 +
直达设置按钮，返回时自动重检（同 StoryPico 的 `NoPermissionHint`）」）；
用户原话「**你可以看看我别的项目做的文件选择器**」+ 明确选了"系统文件选择器导入"；
`device-pipeline.md` §5（点击无法自动化）；`android-layout-and-reader-ui.md` §4
（`backgroundMaterial` 会破坏面板圆角 —— **见下方的冲突说明**）。

**Files:**
- Create: `app/src/main/java/tech/illusion/inkspace/ui/picker/PickerState.kt`（★ 纯逻辑）
- Create: `app/src/main/java/tech/illusion/inkspace/ui/picker/BookPickerSheet.kt`（UI 薄壳）
- Create: `app/src/test/java/tech/illusion/inkspace/ui/picker/PickerStateTest.kt`
- Create: `app/src/androidTest/java/tech/illusion/inkspace/ui/picker/BookPickerDispatchTest.kt`
- Modify: `app/src/main/AndroidManifest.xml`（`MANAGE_EXTERNAL_STORAGE`，Task 1 已加）

### 形态：照 StoryPico，但去掉三块

实读 `MediaPickerSheet.kt` 得到的形态（这是用户自己写的、他喜欢的交互形态，**照它**）：

```
BasicSheet(onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false))
  Box(720 x 480 dp).clip(RoundedCornerShape(16.dp)).backgroundMaterial(enable, Material.Regular)
    PicoTheme {
      if (!hasAccess) NoPermissionHint(onGoToSettings)      // ← 照抄这一块
      else Row {
        Column(200.dp)  左栏分类：CategoryItem × N + Spacer(weight 1f) + 底部分类
        VerticalDivider
        Column(weight 1f) {
          Row  面包屑（每段可点，点了 breadcrumb.take(index+1)）+ Select 按钮 + 关闭 IconButton
          HorizontalDivider
          Box(weight 1f) { LazyColumn { FileRow × N } ; ScrollIndicator(state) }
        }
      }
    }
```

**去掉三块**（M2 不做）：`CloudDriveContent`、`CloudAssetContent`、`AttributionsDialog`。
**局域网/SMB 分类不出现**（M6）。

**左栏分类（照 spec §6）**：`下载`（`Environment.DIRECTORY_DOWNLOADS`）/
`文档`（`DIRECTORY_DOCUMENTS`）/ `整机浏览`（`/sdcard`）—— 三项。
spec 还写了「分隔 / `局域网`」，M6 才加。

### ⚠️ 一处与既有工程结论的冲突，必须显式裁决

spec §6 与 StoryPico 都用 `backgroundMaterial`。而 `android-layout-and-reader-ui.md` §4 的
真机结论是：**`Modifier.backgroundMaterial()` 会破坏面板圆角** ——
「它不走 Compose 绘制……由合成器按该节点的**矩形边界**渲染、**没有 shape 参数**，
因而逃出窗口容器的圆角裁剪，把本该圆的下角盖成直角」。

**两者并不必然矛盾**，因为作用对象不同：
- 阅读页那次，`backgroundMaterial` 加在**窗口容器根面板内部**的 chrome 上 ⇒ 逃出容器的圆角裁剪。
- 选择器是一个 **`BasicSheet`（对话框）**，它是**另一个 surface**，而 StoryPico 自己在
  `backgroundMaterial` **之前**先 `.clip(RoundedCornerShape(16.dp))` ⇒ 自带圆角。

⇒ **裁决：照 StoryPico 写（`clip` 在 `backgroundMaterial` 之前），但把这一条列为
「只能人工验、且必须在 Task 14 截图核对」。** 若真机上 sheet 的四角变直角，
退路是去掉 `backgroundMaterial`、改用 `Modifier.background(<PicoTheme 的某个 token>)`
（Compose 绘制，会被正常裁圆）。
⚠️ **本节改动无可执行断言** —— 把 `backgroundMaterial()` 加上或去掉**不会让任何测试变红**。
**KDoc 里明写「哨兵状态：无」。**

- [ ] **Step 1: 先写 `PickerState` 的纯 JVM 测试（★ 本任务的重心）**

**为什么重心在这里**：`pico-cli shell input tap` 对空间容器一个事件都送不到 ⇒
"射线真的点得到文件行"只能人工验。所以**凡是能从 UI 里抽出来的判定，一条都不许留在 composable 里。**

`PickerState` 持有：`categories`、`selectedCategory`、`breadcrumb: List<BreadcrumbEntry>`、
`selection: LinkedHashSet<SourcePath>`、`maxCount`。它**不认识 Compose**。

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| P1 | `enteringADirectoryPushesABreadcrumbAndListsIt` | 面包屑**完整序列**恰为 `[下载, sub, subsub]`；`currentDir` 等于最后一项 | 用 `+` 换成 `set(last)` ⇒ 红 |
| P2 | ★ `tappingABreadcrumbSegmentTruncatesToThatSegmentInclusive` | 点索引 1 ⇒ 面包屑恰为 `[下载, sub]`（**含**被点那一项） | `take(index)` 而不是 `take(index + 1)` ⇒ 红（**这是 off-by-one 的经典位置**） |
| P3 | `switchingCategoryResetsTheBreadcrumbToThatCategoryRoot` | 面包屑恰为 `[文档]` | 忘了重置 ⇒ 红（面包屑串成两段） |
| P4 | ★ `theSelectionSurvivesNavigatingAcrossDirectoriesAndCategories` | 在 A 目录选 2 个、切到 B 目录再选 1 个 ⇒ `selection` 恰为那 3 条、**且顺序是勾选顺序** | 用 `HashSet` 而不是 `LinkedHashSet` ⇒ 顺序断言红。⚠️ 顺序承重的理由：导入顺序 = 勾选顺序，用户会以此判断"哪本先进来"（StoryPico 的注释也写了"LinkedHashSet 保留勾选顺序"） |
| P5 | `tappingASelectedFileAgainDeselectsIt` | 反选 | — |
| P6 | `theSelectionIsCappedAtMaxCountAndTheExtraTapIsIgnored` | `maxCount = 3`，点第 4 个 ⇒ `selection.size == 3` 且**内容是前三个**（不是"替换最后一个"） | 改成替换 ⇒ 红 |
| P7 | `directoriesCanNeverBeSelected` | 点目录只推面包屑、不进 selection | 去掉 `isDirectory` 分支 ⇒ 红 |
| P8 | ★ `onlyEntriesThatLookLikeBooksAreListedAndDirectoriesAlwaysAre` | 造 `a.txt` / `b.epub` / `c.jpg` / `d/`；**M2 的候选过滤只按扩展名白名单**（`txt` 目前唯一）⇒ 列出 `[d/, a.txt]`。断言完整列表 | 把白名单去掉 ⇒ 红。⚠️ **这里要写清与 `sniff` 的分工**（下方 Step 2） |
| P9 | `confirmingWithAnEmptySelectionIsANoOp` | `onConfirm` 不被调用 | 去掉守卫 ⇒ 红 |
| P10 | `theStateIsPurelyDataAndHasNoAndroidImports` | 结构性检查（人工或 lint）：`PickerState.kt` 不 import `android.*` / `androidx.compose.*` | — |

- [ ] **Step 2: 扩展名白名单 vs `sniff` 的分工（必须写下来，否则会各自漂移）**

`DevShelfScreen` 的 KDoc 已经把这条分工写过一次，M2 要**继承并加强**它：

> - **选择器的扩展名白名单只决定"列出哪些候选"**，图的是别让用户在一堆 `.apk`/`.zip` 里找书。
>   代价是"扩展名是错的真书"（`三国演义.dat`）**在选择器里看不见**。
> - **"这是不是一本书"的判定归 `sniff`**，它在 `BookImporter` 的第 ② 步跑（Task 4）。
>   所以反过来那一半 —— `.txt` 扩展名的**假**文本（改名的二进制）——**会**被挡住并给出分类错误。
> - ⚠️ **M2 相对 M1 的一处加强**：`DevShelfScreen` 那版是"筛完就直接开"，
>   M2 是"筛完 → 导入时逐个 `sniff`"，所以 `sniff` 的调用点从 1 个变成 2 个
>   （`BookImporter` 与 `AppNavigator.open`）。**两处都必须走 `BookRejection`**（Task 3 的 R5 钉住）。
> - **给用户一个出口**：白名单之外还提供一个「显示所有文件」开关（默认关）。
>   这样 `三国演义.dat` 可被看见并交给 `sniff` 判。配用例
>   `showingAllFilesListsEntriesOutsideTheWhitelist`。**这是对 M1 那条"只能先改名"代价的正面修补。**

- [ ] **Step 3: 权限门（照 StoryPico 的 `NoPermissionHint`）**

- `hasAccess = StorageAccess.granted()`（Task 2 的注入式探测）
- `DisposableEffect` + `LifecycleEventObserver`：`ON_RESUME` 时重检
  —— **这是 StoryPico 的做法，spec §6 明说"返回时自动重检（同 StoryPico 的 `NoPermissionHint`）"**
- 「说明屏 + 直达设置按钮」：`Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
  Uri.fromParts("package", packageName, null))`
- ⚠️ **`minSdk = 35`，所以 StoryPico 里那个 `Build.VERSION.SDK_INT >= R` 分支删掉**，
  但 KDoc 要写明"删它的依据是 minSdk 35"（同 Task 2 的口径）
- ⚠️ **`ON_RESUME` 重检有一个已知盲点**：选择器是 `BasicSheet`（对话框），
  用户跳去系统设置再回来时 Activity 会走 `ON_RESUME` ✓；但**若 PICO 的空间容器不走标准
  Activity 生命周期**（例如 sheet 在另一个 container 里），这条回调可能不触发。
  **属"待确认"，Task 14 人工验一次**：授予权限后回到应用，不重启进程，看列表是否出现。
  退路：在权限说明屏上加一个「我已授予，重新检查」按钮（**不依赖生命周期回调**）。
  **建议无论 `ON_RESUME` 是否可靠都把这个按钮加上** —— 它的成本是 5 行，而它把一个
  "待确认的平台行为"变成"用户可自救"。

- [ ] **Step 4: instrumented 只覆盖分派**

| # | 用例 | 断言 |
|---|---|---|
| PD1 | `theSheetShowsThePermissionHintWhenAccessIsDenied` | 注入 `granted = { false }` ⇒ `onNodeWithText(<说明屏标题>).assertExists()`，且**文件列表的标记不存在** |
| PD2 | `theSheetShowsTheBrowserWhenAccessIsGranted` | 反向 |
| PD3 | `tappingAFileRowInvokesTheStateAndTheConfirmButtonAppears` | `performTouchInput`/`performClick` ⇒ 确认按钮出现 |

⚠️ **这三条验的是分派逻辑，不是真机空间输入链路。**
**必须在 KDoc 里留下与 `tapZonesFireOnceOnEachSideAndNeverInTheMiddle` 同样的那句话**，
否则后来者会以为自动化覆盖了它（`android-layout-and-reader-ui.md` §5 明确要求这句话必须留下）。

⚠️ **PD1–PD3 依赖 Task 1 的 P4**（`createComposeRule` 在含 `BasicSheet` 的组合下可用）。
P4 为假 ⇒ 这三条做不出来，那时把 `PickerState` 的用例补到覆盖全部分支，并把 UI 整体标为"只能人工"。

- [ ] **Step 5: 验收信号**

- `./gradlew :app:test` 全绿；P1–P9 各有变异记录（P2/P4/P8 三格必须有失败消息）
- instrumented PD1–PD3 全绿或如实记"因 P4 不成立而不可做"
- Task 1 Step 4 的符号表里每个用到的 SpatialUI 符号都是"存在"
- **人工核对清单**（Task 14 执行）：sheet 尺寸/圆角/材质观感、射线能点到文件行与面包屑、
  hover 与触觉反馈是否跟手、长文件名是否截断得体

**已知风险**：
- `backgroundMaterial` 与圆角（见上方裁决）。**无可执行断言。**
- `/sdcard` 的"整机浏览"在 Scoped Storage 下即使有 `MANAGE_EXTERNAL_STORAGE` 也有若干目录不可读
  （`Android/data` 下的其它应用私有目录）。列不出来时**必须显示"此目录不可访问"而不是空目录**
  —— 空目录会让用户以为书不在那儿。配一条 `PickerState` 用例区分"空"与"不可读"
  （`LocalFileSource.list` 需要能区分 `listFiles() == null` 与 `isEmpty()`；
  Task 2 的 L3 目前把两者都映射成空列表 ⇒ **Task 2 要改成两态**，
  或在这里加一次 `canRead()` 判定。**这是一条 Task 2 与 Task 11 之间的接口调整，要在派发时说清**）。
- 选择器是本轮**唯一**完全依赖人工验收的 UI。若 Task 14 的人工核对发现交互不达标，
  修的成本很低（照 StoryPico 调），但**发现的成本很高**（要有人戴头显）。

- [ ] **Step 6: Commit**

```
feat(app): 文件选择器照 StoryPico 形态，面包屑与多选语义抽成纯逻辑
```

---

## Task 12: 书库页 `LibraryScreen`

**依赖的既有契约**：spec §7.5（书库页全文）、spec §7.1（「单个 `WindowContainer` 主窗口，
三页面在窗口内切换，不引入多窗口管理」）；Task 7 的 `BookRepository` 与 Flow 进度；
Task 9 的删除；`android-layout-and-reader-ui.md` §3.8 第 1 条（**必须自己画底色，
`fillMaxSize()` 承重；不要自己 `clip(RoundedCornerShape(r))`**）。

**Files:**
- Create: `app/src/main/java/tech/illusion/inkspace/ui/library/{LibraryViewModel,LibraryScreen,PlaceholderCover}.kt`
- Create: `app/src/test/java/tech/illusion/inkspace/ui/library/{LibraryViewModelTest,PlaceholderCoverTest}.kt`
- Create: `app/src/androidTest/java/tech/illusion/inkspace/ui/library/LibraryScreenDispatchTest.kt`

- [ ] **Step 1: `PlaceholderCover` 的纯逻辑测试（★ 一个绝对期望值的教科书案例）**

spec §6：「无封面的书生成占位封面（**书名首字 + 由书名哈希导出的配色**）」。

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| C1 | ★ `theInitialIsTheFirstCodePointNotTheFirstCharUnit` | 书名 `"𠀀某书"`（首字是**代理对**，U+20000）⇒ 首字是**那一个完整码位**，不是半个代理。断言 `initial == "𠀀"`（长度 2 的字符串，一个码位） | 用 `title[0]` ⇒ 红，得到一个孤立高位代理（**显示成豆腐块**）。⚠️ 这是 M2 里最容易写出的 Unicode bug |
| C2 | `theInitialSkipsLeadingWhitespaceAndPunctuation` | `"　《书名》"` ⇒ 首字是 `书` | 不跳 ⇒ 红 |
| C3 | ★ `theColourIsDerivedFromTheTitleAndIsStableAcrossRuns` | 对两个写死的书名，断言**颜色的绝对整数值**（例如 `0xFF7A5C3E`）。**同时**断"同名同色"（关系） | ⚠️ §2 第 7 条：`assertEquals(colorOf(a), colorOf(a))` 与 `assertNotEquals(colorOf(a), colorOf(b))` 对"哈希函数整体换掉"**零鉴别力**（两边同向一起变）。**必须钉绝对值。** 变异：把 `title.hashCode()` 换成 `title.length` ⇒ 红在绝对值上 |
| C4 | ★ `theColourDoesNotDependOnStringHashCodeAcrossPlatforms` | ⚠️ `String.hashCode()` 在 JVM 与 Android 上**都是 JLS 规定的公式**（`31 * h + c`）⇒ **理论上同值**。但"理论上"不算证据 ⇒ **把这一条向量放进 Task 6 的共享源集**，双平台同期望值 | 若某天不同 ⇒ 一侧红。**这是 Global Constraint 9 的直接应用** |
| C5 | `theColourIsAlwaysLegibleAgainstTheChosenForeground` | 从一张**写死的调色板**里取（不是任意 RGB），断言取出的每一个都在调色板里 | 改成 `Color(hash)` 任意色 ⇒ 红。⚠️ 理由：随机 RGB 会产出对比度不足的组合，而 VR 可读性是 spec §7.6 的验收项 |

- [ ] **Step 2: `LibraryViewModel` 的纯逻辑测试**

`LibraryViewModel` 持有：`sort`、`query`、`groupFilter`、`selection`（批删用）、
`books`（来自 Repository 的 Flow）、`failures`。**不认识 Compose 的绘制**，用假 Repository 测。

| # | 用例 | 具体断言 | 变异对照点 |
|---|---|---|---|
| V1 | `theThreeSortModesEachProduceTheirOwnOrder` | 三种排序各断**完整有序 id 列表**。⚠️ 书名排序用 Task 6 的 `FileNameOrder`（**不是** `sortedBy { it.title }`） | 把书名排序换成 `sortedBy { it.title }` ⇒ V-TURKISH/V-CJK 形状的书名会红 |
| V2 | `searchFiltersOnTitleAndAuthorAndIsClearedByAnEmptyQuery` | 断完整列表；空查询 ⇒ 全量 | 只搜 title ⇒ 红 |
| V3 | ★ `failedImportsAppearAsErrorCardsAlongsideTheBooks` | 列表里**同时**含 7 张书卡与 2 张错误卡；断言**错误卡的顺序在书卡之后**（或之前 —— 写死一种）、且每张错误卡携带那句中文 | 只返回书卡 ⇒ 红。**这一格是"错误可见"在 UI 状态层的形式** |
| V4 | `retryingAnErrorCardEnqueuesOnlyThatOneSourcePath` | 回调收到的路径列表**恰为一条** | 传整批 ⇒ 红 |
| V5 | `dismissingAnErrorCardRemovesItsRowAndDoesNotTouchAnyBook` | — | 写成删 books 行 ⇒ 红（**这是一个会丢书的写错方式**） |
| V6 | ★ `theEmptyStateIsShownOnlyWhenThereAreNeitherBooksNorFailures` | 三格：0 书 0 失败 ⇒ 空态；0 书 2 失败 ⇒ **不是**空态（要能看见错误）；3 书 0 失败 ⇒ 不是空态 | 判据写成 `books.isEmpty()` ⇒ 中间那格红。⚠️ **这是"错误可见"最容易被静默吃掉的地方**：全部导入失败时若显示空态引导屏，用户完全看不到错误 |
| V7 | `theProgressRingReflectsTheLatestFlushedPercent` | 假 Repository 的 Flow 先发 30%、后发 42% ⇒ 状态先后为两个值 | 换成一次性读 ⇒ 红（配 Task 7 的 T9） |
| V8 | `selectingBooksForBatchDeleteIsOrderedAndCappedAtNothing` | 批删无上限；选中集合顺序是点击顺序 | `HashSet` ⇒ 红 |
| V9 | `theDeleteConfirmationCountMatchesTheSelection` | 文案里的数字等于 `selection.size`，且含 Task 9 D6 那句「卸载应用会一并清除书库」 | 硬编码 1 ⇒ 红 |
| V10 | `importingStateIsShownPerEntryAsQueuedRunningDoneOrFailed` | 四态各一断言 | 合并成两态 ⇒ 红 |

- [ ] **Step 3: UI 实现要点（照 spec §7.5 + 继承 M1 的两条 UI 契约）**

- `LazyVerticalGrid`（`GridCells.Adaptive` 或固定列数 —— **列数是真机校准项**，
  同 `1080x640` 与 `BodyFontSize = 20.dp` 的性质：**校准项，不是禁改项**）
- **必须自己画底色，`fillMaxSize()` 承重**（§3.8 第 1 条）。
  ⚠️ 书架页目前是"整块灰、四角圆"，那是**没画背景、露出容器自己的 `Material.Regular`**
  （manifest 里 `pico.spatial.windowcontainer.materialbackground = 1`）。
  §3.8 说"书架页至今仍是这个样子，那里是自洽的，所以没动它" ——
  **M2 换成真书库页时要重新决定**：要么显式画一个 `LocalInkPaper` 的底色（与阅读页统一），
  要么显式接受容器材质。**无论选哪个都要在 KDoc 写明是"选的"而不是"没画"。**
- **不要自己 `clip(RoundedCornerShape(r))`** —— 圆角由容器给，且系统半径**不可获取**
  （`dumpsys` 里该窗口 `cornerRadius = -1.0`，`ContainerProperties` 未暴露），
  自己猜半径会在一台设备上看着对、在另一台上错。
- 卡片上所有可点元素挂 `spatialHoverEffect` + `controllerHapticFeedback`（spec §7.3）

- [ ] **Step 4: instrumented 只覆盖分派**

| # | 用例 | 断言 |
|---|---|---|
| LD1 | `theLibraryShowsACardPerBookRow` | 插 3 行 ⇒ 三个书名节点存在 |
| LD2 | `theEmptyStateGuidesToImport` | 0 行 ⇒ 空态文案存在 + 导入按钮存在 |
| LD3 | ★ `anErrorCardIsRenderedWithItsChineseReason` | 插 1 条失败行 ⇒ 那句中文**逐字**出现在屏幕上。**这是"错误可见"唯一的端到端断言** |
| LD4 | `tappingABookCardInvokesOpenWithThatBooksFile` | 探针记录被传的 `File` 路径 |

- [ ] **Step 5: 验收信号**

- `./gradlew :app:test` 全绿；C1/C3/V3/V6 四格各有失败消息
- instrumented LD1–LD4 全绿
- C4 的向量已进 Task 6 的共享源集并双平台同值
- **人工核对清单**（Task 14）：封面墙观感、占位封面配色是否协调、滚动是否掉帧、
  长书名截断、进度环可读性、批删确认弹窗

**已知风险**：
- **V6 是本任务最该被优先写的一条**。"全部导入失败 ⇒ 显示空态引导屏"是一个会**直接否定验收标准**
  的 bug，而它的症状（一个干净的空态页）看起来完全正常。
- 列数与卡片尺寸是真机校准项，模拟器给不出真实角分辨率（spec §7.6）。
- `LazyVerticalGrid` 在分叉版 foundation 里的存在性属"待确认"
  （它在 `androidx.compose.foundation.lazy.grid`，而 `foundation-android` 是分叉版
  ⇒ **必须核实**，办法同 Task 1 Step 4）。StoryPico 用过 `LazyVerticalGrid`（`AssetGrid`），
  但那是 BOM 0.13.3。

- [ ] **Step 6: Commit**

```
feat(app): 书库页封面墙与错误卡片，空态判据同时看书与失败项
```

---

## Task 13: 接线与哨兵迁移（★ 必须独占，不可并行）

**依赖的既有契约**：`persistence-and-build.md` §3.2（**换书之前必须先 `await flush()`**，
以及那条完整因果链）、§3.3（`AppNavigator` 抽出来的理由与 `gate`）；
`android-layout-and-reader-ui.md` §3.8（`AppRoot` / `DevShelfScreen` 的两条 UI 侧契约）、
§3.9 第 4 条（**`open` 失败会丢掉当前已打开的那本书**）；
`device-pipeline.md` §7（`AppRootWiringInstrumentedTest` 的 5 条及其变异记录）；
`AppGraph` 的 KDoc（必须当单例用）。

**Files:**
- Modify: `app/src/main/java/tech/illusion/inkspace/{AppRoot,AppGraph,AppNavigator}.kt`
- Delete: `app/src/main/java/tech/illusion/inkspace/ui/shelf/DevShelfScreen.kt`
- Modify: `app/src/androidTest/java/tech/illusion/inkspace/AppRootWiringInstrumentedTest.kt`
- Modify: `app/src/test/java/tech/illusion/inkspace/AppNavigatorTest.kt`

### ★ 5 条 instrumented 哨兵的迁移 —— 这是本任务存在的主要理由

`AppRootWiringInstrumentedTest` 有 **5 条**（⚠️ **核实条数请直数 `@Test`** ——
该类自己的 KDoc 就警告过"Task 12 自己的一个 patch 吞掉过一个 `@Test`"）。
它们全部通过 `onNodeWithText("书架（开发版）")` 与 `externalFile(...)`（往
`getExternalFilesDir` 丢文件）与 `DevShelfScreen` 耦合。

**⚠️ 这里有一个必须被识破的陷阱**：`DevShelfScreen` 删掉后，
`onNodeWithText("书架（开发版）").assertDoesNotExist()` 这类断言会**平凡地通过**
—— 那正是 `verification-methodology.md` §2 的"绿而空"形态。
**所以迁移不是改字符串，而是要重新建立鉴别力。**

| 哨兵 | 它守什么 | 迁移方案 | 迁移后必须重跑的变异 |
|---|---|---|---|
| `theFlushTimerSurvivesOneTransientDatabaseFailure` | 「一次瞬时数据库故障不得让定时落盘永久停摆」；`AppRoot` 那句 `runCatching` | **夹具换源**：不再往 `getExternalFilesDir` 丢文件，改成往 Room `books` 插一行（`filePath` 指向 `TemporaryFolder` 里的真文件）。断言本体（`upsert` 被**尝试了 2 次**）不变 | 删 `AppRoot` 那句 `runCatching` ⇒ 期望**恰红这一条**，消息 `IllegalStateException: transient database failure (test)`，栈经 `ProgressRepository.flush` → `ReaderViewModel.flush` → `AppRoot` 的 `LaunchedEffect` |
| `shelfAndReaderBranchesAreWiredToNavigatorState` | 分支接对 | ★ **必须引入一个不会平凡通过的标记**：给 `LibraryScreen` 的根节点加一个**稳定的 `testTag`**（例如 `"library-root"`），并在生产代码里用一个 `const` 定义、测试引用同一个 `const`。断言换成 `onNodeWithTag(LIBRARY_ROOT).assertExists()` + `onNodeWithText("‹ 书架").assertDoesNotExist()` | **新增一格变异：把两个分支的条件反过来**（`if (reader != null) LibraryScreen else ReaderScreen`）⇒ 必须红。**若这一格不红，说明迁移后的断言是空的**，重做 |
| `theBackPillCallsNavigatorBackRatherThanLocalState` | "‹ 书架"真的调到 `navigator.back()` | 断言换成"点击后 `LIBRARY_ROOT` 出现"，**并且**探针确认 `navigator.back()` 被调过一次 | 把 `onClick` 改成只改本地状态 ⇒ 必须红。**两半都要**：只断"回到了书库"抓不到"本地状态也能让它回去" |
| `leavingTheReaderPersistsThePendingAnchor` | 「离开阅读器确实落盘」（⚠️ 它**不**守 `flushScope` 的层级 —— 那一条 Task 12 已**否证**：把 `rememberCoroutineScope()` 挪进阅读器分支 ⇒ **五条全绿**，改成让假 DAO 真挂起 `delay(50)` **仍全绿**。**不要重新声称它守那个**） | 夹具换源（同上）；断言不变 | 删掉 `ReaderScreen` 的 `DisposableEffect` 落盘 ⇒ 期望红 |
| `leavingAndReopeningABookKeepsItsPosition` | M1 验收准则 6 的设备哨兵：走完"打开 A → 翻页 → 回书架 → 打开 B → 回书架 → 再打开 A"整条回路 | ★ **需要两本书**。夹具换源：插两行 `BookEntity` + 两个真文件。**点击目标从"文件名文本"变成"书库卡片"** ⇒ 需要卡片有稳定可寻址的节点（书名文本即可） | 删 `AppNavigator.back()` 里那次 flush ⇒ 期望红 |

**迁移纪律（硬性）**：
1. **先让 5 条在新书库页下全绿，再逐条重跑上表最后一列的变异，确认红集与迁移前一致。**
   红集若变小 ⇒ 迁移削弱了哨兵，**必须找出是哪一条并补回**（§2 第 2 条的形态）。
2. **`assertDoesNotExist` 类断言必须配一个对应的 `assertExists`**，否则删掉被测 UI 就平凡通过。
3. 条数用 `grep -rnE "^[[:space:]]*@Test"` 复核，**迁移后不得少于 5**
   （新增那两格变异对照可能带来第 6、7 条用例）。

### `open` 失败语义：一个必须做出的决定（不是必须做出的修复）

`AppNavigator.open` 的 KDoc 与 `android-layout-and-reader-ui.md` §3.9 第 4 条都写着：

> **⚠️ 打开失败会丢掉当前已打开的那本书（今天无害，M2 会变成回归）** ——
> 「M2 一加'阅读中直接跳到另一本'，它立刻变成一条真实的回归」

⚠️ **注意那是一个条件句。** 逐字读它的前提：**"一加'阅读中直接跳到另一本'"**。
而 spec §7.1 的页面结构是 `书库 ──打开──▶ 阅读 ──▶ 目录/书签/搜索/外观（窗口内浮层）`，
返回书库靠"‹ 书架" —— **M2 并不引入"阅读中直接跳到另一本"的入口**（那要等 M5 的搜索结果跳转、
或 M3 的书签跳转跨书）。⇒ **§3.9 第 4 条在 M2 里仍然走不到，它不是自动到期的。**

**但必须显式决定，并把决定钉住**，因为它现在离"可达"只差一个入口：

- [ ] **决定 A（本计划推荐）：M2 不加那个入口，因此不动 `AppState` 的形状。**
  代价：`AppState` 三字段互斥的限制留着。
  **落地要求**：加一条纯 JVM 用例 `thereIsNoPathThatCallsOpenWhileAReaderIsAlreadyOpen`
  —— 断言 `open` 在 `reader != null` 时…… ⚠️ **这条断不出来**（`open` 本身是 public 的，
  测试可以直接这么调）。**所以它只能是一条 KDoc 里的路径事实 + 「哨兵状态：无」**，
  外加一条**结构性检查**：`grep` 确认 `navigator.open(` 的调用点**只有一处**，且在
  `state.reader == null` 的分支里。**把这个 grep 写进验收信号，不要写成假用例。**
- 决定 B：现在就改 `AppState` 形状（加一个可与 `reader` 共存的 `transientError`），
  并给 `open` 失败时"保住旧书"配哨兵。成本更高，收益在 M3/M5 才兑现。

⚠️ **无论选哪个，`open` 第 ① 步那次预 flush 都不许删。** 它的 KDoc 写着
「**不要因此把它当冗余删掉**……这是已知会到来的场景，不是 YAGNI」，
哨兵是 `switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed`
（断言事件序列**恰好**是 `[flushed:A, created:B]`）。

### 其余接线

- [ ] `AppGraph` → `AppGraph.get(context)` 进程级单例（Task 10 Step 2 的裁决），
      加那条纯 JVM 用例 `theGraphIsTheSameInstanceForTheSameApplicationContext`
- [ ] `AppGraph` 新增：`bookRepository` / `bookImporter` / `importScheduler` / `localFileSource`
- [ ] `AppRoot`：`DevShelfScreen(...)` → `LibraryScreen(...)`；导入入口（打开 `BookPickerSheet`）
- [ ] `AppNavigator.open(file)` 的调用点从"文件列表项"变成"书库卡片" ⇒ 传
      `File(bookEntity.filePath)`。⚠️ **副本可能已被外部删除** ⇒ 走
      `BookFileMissingException`（Task 3 的 R1 已钉）。**这条路径在 M2 里从"罕见"变成"常见"**
      （用户可以在设置里删书、也可能被系统清理），所以要在 Task 14 人工验一次
- [ ] **`bookId` 的重算问题（一个可延后的性能项，但必须记下来）**：
      `BookEntity.id` 已经存了内容哈希，而 `AppNavigator.open` 的 `bookIdOf` 默认仍会
      **重算一次全量 SHA-256**。对一本 600 KB 的书是几毫秒，对 32 MiB 的书是可感知的。
      ⚠️ **本轮不改**，理由：改成"传已知 id"会让 `anOversizedFileIsRejectedWithoutHashingIt`
      与 `aBookWithinTheLimitIsHashedExactlyOnce` 两条哨兵的**被测对象改变**
      （H-4 的顺序性质要在两条路径上分别重新论证），而收益是纯性能。
      **要改就在 M5 单独做，并同时给"已知 id 路径哈希零次"配一条新哨兵。**
      **把这段话写进 `AppNavigator.open` 的 KDoc。**

- [ ] **验收信号**

- `./gradlew :app:test` 全绿；`:app` instrumented 用 `am instrument` 跑全绿
- 5 条哨兵的迁移前/迁移后**红集比对表**写成，两侧一致
- 新增的两格变异（分支反接、back 只改本地状态）各红且有失败消息
- `grep -rn 'navigator.open(' app/src/main` 的命中数 = **1**（决定 A 的结构性检查）
- `grep -rc 'DevShelfScreen' app/src` = **0**（占位页删净）
- `@Test` 计数 ≥ 迁移前

**已知风险（本任务是全轮风险最集中的一个）**：
1. **哨兵在迁移中静默变空**。这是本轮最可能发生的"绿而空"。上表最后一列的变异重跑是唯一防线。
2. `AppGraph` 改单例会改变 `AppRoot` 的 `remember` 语义。它现在是
   `remember(context.applicationContext) { AppGraph(...) }` ⇒ 改成 `AppGraph.get(...)` 后
   `remember` 只是缓存，**不再是唯一性的来源**。这是**加强**而非削弱，但 KDoc 里那段
   "因此调用方必须把本类当单例用"的论证要**改写**（不是删掉），说明约束现在由构造方式保证。
3. 删 `DevShelfScreen` 会丢掉它那条**已写下来的分工论证**
   （扩展名筛选 vs `sniff` 不看扩展名）。⚠️ **那段 KDoc 必须搬到 `PickerState`**（Task 11 Step 2
   已安排），否则是 §4"第三种形态：改了 A，B 里的论证静默过期"的又一次发生。

- [ ] **Commit**

```
refactor(app): 书库页替换开发占位，五条接线哨兵迁移并重跑变异
```

---

## Task 14: 设备验收 —— 一次导入 10 本（含 1 本坏文件）

**依赖的既有契约**：`device-pipeline.md` §1（安全约束）、§2（实测可用的命令行与**推书顺序**）、
§3（三处命令行更正，其中一处会**静默返回错结果**）、§5（不可自动化）；
`acceptance-corpus.md` §6（推书与核对步骤，以及"为什么这一节被重写过：原来的核对表**没法执行**"）。

**Files:**
- Create: `app/src/androidTest/java/tech/illusion/inkspace/ImportOnDeviceTest.kt`（结构性数字用它取）
- Create: `docs/engineering/m2-acceptance.md`（验收报告）

### 安全与命令行纪律（先读，违反即事故）

- **绝对不要唤醒或以任何方式操作用户的物理头显**（序列号形如 `PB311XKGL4160087B` / `B3110`）。
- **每条命令显式带 `-d emulator-5554`。** `ANDROID_SERIAL` 被 `pico-cli` **静默忽略**，
  但对 Gradle/AGP/ddmlib **生效** —— 两者口径不同，所以两边都要显式指定。
- **不要删任何 AVD / bundle / 用户数据。**
- `capture screenshot` 用 **`-o`**，不是 `--output`。
- ⚠️ **`log --filter <包名>` 不报错但返回整机日志** —— 最危险的一条。**用 `--pid <pid>`。**
- **`files rm` 不能删目录**，退回 `shell`。

### 推书顺序（顺序是承重的）

```bash
# ① 先装 APK（两个都装：app + androidTest），必须在 push 之前
pico-cli app install -d emulator-5554 app/build/outputs/apk/debug/app-debug.apk
pico-cli app install -d emulator-5554 app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# ② 再启动一次应用。app install 只建出 /sdcard/Android/data/<pkg>/，
#    files/ 要应用自己跑过一次才有；否则 push 会报 "1 file pushed… Push failed"（前半句会骗人）
pico-cli app start -d emulator-5554 tech.illusion.inkspace
# ③ 然后才推语料
pico-cli files push -d emulator-5554 <每个语料> /sdcard/Android/data/tech.illusion.inkspace/files/
# ④ 校验落位（每次取数前都做一遍）
pico-cli files ls -d emulator-5554 /sdcard/Android/data/tech.illusion.inkspace/files/
```

⚠️ **反复取数用 `am instrument`，不要用 `connectedAndroidTest`** —— 后者收尾会卸载 APK，
连带删掉 `/sdcard/Android/data/<pkg>/files/` 整个目录（**Task 12 因此一次丢掉全部 10 个语料文件，
而且当时没有任何报错**）。

```bash
pico-cli shell -d emulator-5554 "am instrument -w -r \
  -e class tech.illusion.inkspace.ImportOnDeviceTest \
  tech.illusion.inkspace.test/androidx.test.runner.AndroidJUnitRunner"
```

### ⚠️ 一处 M2 特有的路径冲突，必须在写测试前想清楚

**M2 的导入源是"用户在选择器里挑的目录"，而语料被推到 `getExternalFilesDir`。**
两者不是同一个地方，而且 `getExternalFilesDir` 恰好是 `connectedAndroidTest` 会清掉的那个。

**两条可行做法：**
- (a) **把语料推到 `/sdcard/Download/`**（真实的用户目录，选择器的"下载"分类直接指向它）。
  这样设备验收走的是**真实路径**。⚠️ 前提是 Task 1 的 **P1 + P3 都成立**
  （`MANAGE_EXTERNAL_STORAGE` 可授予且 `/sdcard/Download` 列得出来）。
  ⚠️ 权限授予**只能人工点**（系统设置），所以第一次跑之前需要人工介入一次。
- (b) 语料留在 `getExternalFilesDir`，instrumented 测试**绕过选择器**直接调 `ImportQueue`。
  这样结构性数字取得到，但"选择器 → 导入"这一段没走过。

⇒ **两条都做**：(b) 取结构性数字（可自动、可重复），(a) 做一次人工端到端。
**在验收报告里分开记，不要混成一条"通过"。**

- [ ] **Step 1: 自动可取的结构性数字（instrumented，(b) 路径）**

| # | 断言 | 期望 |
|---|---|---|
| A1 | `ImportQueue.run(10 项)` 的结果类型序列 | 与 Task 5 的 Q1 **逐条相同**。⚠️ **这一条是 JVM 与设备的一致性检查** —— 若两侧不同，说明有平台口径分歧（同 §2 第 8 条的形态），**必须查清再往下走** |
| A2 | 每本导入成功的书的 `bookId` | 与 `acceptance-corpus.md` §1 的 `sha256[:16]` 列**逐条相同**（`e79e7a3934625d7e` / `d64e0b117233c265` / `b5c238473b1a14d6` / `7e12911cb1ba55ee` / `7014dd33dc80e684` / `b4e9bdeac457a4b5`） |
| A3 | `broken.bin.txt` 的失败原因类名与 message | `UnsupportedBookFormatException` + 逐字那句中文 |
| A4 | 导入后 `SUM(sizeBytes)` | 等于那 7 本源文件字节数之和的**绝对值** |
| A5 | 10 本的总导入耗时 | 记一个数（无阈值，作为 M7 性能基线） |
| A6 | 文件名排序在设备上的结果 | 与 Task 6 的 JVM 期望**逐条相同** |
| A7 | 单独推 `oversize.txt`（34,603,008 B）并导入一次 | `BookTooLargeException`；**耗时应在毫秒级**（若是秒级，说明体积守卫之前做了哈希或复制 ⇒ H-4/Task 4 的顺序被改回去了。M1 实测同类路径是 **1 ms**） |
| A8 | ★ **stat 系 API 在未授权时到底说什么**：对 `/sdcard/Download` 下的**一个文件**与**一个目录**各测 `isFile()` / `length()` / `canRead()` / 真实读取，**授权前后各一遍**（共 16 格） | 逐格记下实测值，**不预设期望**。⚠️ 这一格是 `FileSource` KDoc 里那张 P3 表的复核：表里写的是「未授权时 `exists()` 与 `canRead()` **都返回 `true`**」，而复审提出 `canRead()` 对**文件**返回的是 `false`、返回 `true` 的是**目录**。Task 4 在 JVM 上用 POSIX 权限位测到的是「文件 `canRead()` = `false`、`isFile()` = `true`、`length()` = 真实值」（机制不同，不能当作反驳）。 **在这 16 格出来之前，`BookRejection.of` 的 `!isFile` / `length() == 0L` 两支在「没权限」输入上给的答案是否为真无法确定**；若 `isFile()` 说谎，「没权限」会被说成「格式不支持」或「0 字节」——原因是错的，不只是不够具体。哨兵侧已由 Task 4 的 `anUnreadableFileIsRejectedWithAClassifiedReasonNotARawIoError` 与 `aTrulyUnreadableFileIsAlsoRejectedBeforeSniffEverGetsToThrow` 保证**不论结论如何，`probeReadable` 都前置于 `BookRejection.of`**，所以结论落地时只需改那两条的绝对期望值，`BookImporter` 的生产代码不用动 |

⚠️ **A2 是"验证工具自己撒谎"的一道防线**：如果 `bookId` 与语料表不符，
可能是导入算的是**副本**的哈希而副本被改动过（例如复制时做了行尾转换）。

- [ ] **Step 2: 只能人工验的清单（(a) 路径 + 视觉）**

⚠️ **`pico-cli shell input tap` 对空间容器一个事件都送不到**（点击前后两张截图
**ImageChops 逐位相同**）⇒ 以下每一条都需要人在头显里点，或用临时
`TEMP-SCREENSHOT-HOOK` 做受控对照（对照做完**必须删钩子**、`grep -c` = 0、
**重新构建、重跑全部单测、重装验证无崩溃**）。

| # | 人工核对项 | 通过判据 |
|---|---|---|
| M1 | 首次进选择器出现权限说明屏，点"前往设置"能跳到系统页，授予后返回**不重启进程**即可看到文件列表 | 若 `ON_RESUME` 不触发，点"我已授予，重新检查"能生效（Task 11 Step 3 的兜底按钮） |
| M2 | 射线能点到左栏分类、面包屑每一段、文件行、确认按钮 | 每一处都有 hover 与触觉反馈 |
| M3 | 勾 10 本 → 确认 → 书库页出现"排队中/导入中"，逐本变成卡片 | 过程中界面不卡死 |
| M4 | ★ 导入结束后，**`broken.bin.txt` 的错误卡片可见，且文案是那句中文** | 这就是"错误可见" |
| M5 | ★ 导入过程中**摘下头显**（或 `pico-cli app stop` 模拟进程死亡），重新戴上/启动 ⇒ 队列续跑或已完成，**没有丢项也没有重复项** | 这是选 WorkManager 的**唯一**验收依据；`WorkManagerTestInitHelper` 测不到它 |
| M6 | 连点两次导入按钮 ⇒ 行为符合 Task 10 W4 定死的 `APPEND` 语义 | — |
| M7 | 选择器 sheet 的四角是圆的（`backgroundMaterial` 没有把它盖成直角） | 若是直角 ⇒ 走 Task 11 的退路 |
| M8 | 书库封面墙滚动不掉帧；占位封面配色协调、首字正确（含一本书名以 emoji 开头的） | 掉帧则 `pico-cli perf` |
| M9 | 删一本书 → 确认弹窗含「卸载应用会一并清除书库」→ 删完卡片消失、占用数下降 | — |
| M10 | 手动 `pico-cli shell rm` 掉一本书的副本，再点它 ⇒ 报「打不开这个文件——它可能已被移走或删除…」 | `BookFileMissingException` 在 M2 从罕见变常见 |
| M11 | 那本"只含空白字符"的书（`blank.txt`）能被导入成卡片，点开报「这个文件里没有可读的文字…」 | ★ 这是 Task 4 I7 那条 KNOWN LIMITATION 的**用户可见形态**。⚠️ `acceptance-corpus.md` §1 已指出语料里缺这个文件，本轮补上 |

- [ ] **Step 3: 验收报告**

`docs/engineering/m2-acceptance.md` 必须包含：
1. A1–A7 的实测数字（**不是"通过"，是数字**）
2. M1–M11 逐条的人工结论，**未做的如实写"未做"**
3. Task 1 的 P1–P4 结论的复核（环境可能已变）
4. 窗口/卡片尺寸与字号的**校准结论**（spec §7.6 要求真机定，这里记下来）
5. 一份**回归签名表**：照 `acceptance-corpus.md` §3 的形状，写"不符时先看这里"
6. 所有"哨兵状态：无"的地方汇总成一张表（本轮至少有：`backgroundMaterial` 的圆角、
   TOCTOU、`open` 失败保不保住旧书、"文件删不掉"那一支）

**已知风险**：
- M5（进程死亡续跑）**没有自动化替代**，而它是 WorkManager 选型的唯一验收依据。
  若做不了，**必须在报告里写"WorkManager 的核心收益未验证"**，不许含糊。
- 语料从 `getExternalFilesDir` 换到 `/sdcard/Download` 之后，`connectedAndroidTest` 不再会
  删掉它们（那个清理只针对应用私有目录）—— **这是换路径的一个额外好处**，但
  ⚠️ **仍然不要用 `connectedAndroidTest` 取数**，因为它还会卸载 APK。
- 模拟器可能挂死（`device-pipeline.md` §4 有根因与恢复步骤）。**恢复时不要删 AVD。**

- [ ] **Step 4: Commit**

```
docs(engineering): M2 设备验收报告，结构性数字与人工核对分开记
```

---

## 风险清单（按「应被尽早证伪」排序）

| # | 风险 | 为假的后果 | 最便宜的证伪手段 | 归属 |
|---|---|---|---|---|
| **1** | ★ **`MANAGE_EXTERNAL_STORAGE` 在 PICO OS 6 上拿不到，或 `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` 没有 Activity 接住** | **M2 没有输入源。** 选择器只能看 `getExternalFilesDir`，"导入容易"这条用户原始需求直接落空，整轮形状要改 | Task 1 P1：装一次 + 三条 `pico-cli shell` 命令（`appops get` / `am start` / `dumpsys package`）。**成本 < 10 分钟，影响面是全轮** | Task 1 |
| 2 | **WorkManager 在 `SpatialApplication` 下起不来**，或它的 Room 传递依赖把 Room 顶到 2.7.0 打掉 KSP1 | 要么退回自建队列表（Task 10 重写、Task 5 不受影响），要么被迫升 Room + 换 KSP2（连带 `:data` 全部重验） | Task 1 Step 2 的 `:app:dependencies` 实测（**声明值已证实 2.10.5 → room-ktx 2.6.1**，缺的是解析结果）+ P2 的 `NoOpWorker` 探针 | Task 1 |
| 3 | **哨兵在 `DevShelfScreen` → `LibraryScreen` 的迁移中静默变空** | 5 条守着"离开阅读器落盘""分支接对""定时 flush 不停摆"的哨兵变成装饰品，而 M1 验收标准第 6 条从此无人看管。**症状是全绿** | Task 13 的红集比对表 + 两格新增变异（分支反接、back 只改本地状态）。**若新变异不红，断言就是空的** | Task 13 |
| 4 | **「全部导入失败时显示空态引导屏」** | 直接否定"错误可见"，而症状是一个看起来完全正常的空态页 | Task 12 的 V6：三格断言（0书0失败 / 0书2失败 / 3书0失败） | Task 12 |
| 5 | **`ImportWorker` 在有失败项时返回 `retry()`/`failure()`** | "不中断"在 UI 与系统层面被否定；失败项永远重试 | Task 10 的 W2/W3 | Task 10 |
| 6 | **文件名排序/大小写的平台口径分歧** | 同一份文件列表在不同头显上顺序不同；`ignoreCase` 在 tr locale 下错判扩展名。M1 已经因 `\s` 栽过一次同形状的 | Task 6 的共享向量 + X1/X3 的 locale 变异 | Task 6 |
| 7 | **书库进度环显示的是上一个 flush 周期的旧百分比** | 用户读了 5 分钟退回书库，看到 5 分钟前的进度 ⇒ **看起来像"进度没保存"**，与 M1 验收标准正相反 | Task 7 的 T9 + Task 12 的 V7（Flow 而非一次性读） | Task 7 |
| 8 | **`SpatialUI 6.0.0` 缺 `BasicSheet` / `LazyVerticalGrid` / `ScrollIndicator` 中的某个** | 选择器或封面墙要换形态，而用户点名了 `MediaPickerSheet` 的形态 | Task 1 Step 4 的三步核实（解包 / `javap` / 读 sources.jar） | Task 1 |
| 9 | **`Data` 的 10KB 上限**在深目录下截断路径列表 | 静默丢项 —— 违反"不中断" | Task 10 的 W6（长路径夹具）+ 实现前用真实路径长度估一次 | Task 10 |
| 10 | **`AppGraph` 在 Worker 里被二次构造，开出第二个 `ProgressRepository`** | 今天无害（导入不 record），**M3/M5 会咬人**：两格互不可见的待写值 | Task 10 的 `theGraphIsTheSameInstanceForTheSameApplicationContext` | Task 10 |
| 11 | **"只含空白字符"的文件被导入成一张打不开的卡片** | 违反 spec §5.2 第 3 条那句"书库里多一张永远打不开的卡片，比当场报错更糟"的精神。**本计划明知并接受** | Task 4 的 I7（KNOWN LIMITATION）+ Task 14 的 M11 | Task 4 |
| 12 | **进程死亡后队列不续跑** | WorkManager 的**核心收益**未兑现，选型论据落空 | **只能人工**（Task 14 M5）。`WorkManagerTestInitHelper` 用同步执行器，测不到 | Task 14 |
| 13 | **`backgroundMaterial` 把选择器 sheet 的圆角盖成直角** | 观感缺陷。**无可执行断言** | Task 14 M7 截图 | Task 11 |
| 14 | **10 本真实语料让单测变慢到没人愿意跑** | 大家开始用小夹具 ⇒ 回到 §2 第 8 条那个坑 | Task 5 记耗时；超 30s 用环境变量开关，**不要换小夹具** | Task 5 |
| 15 | **`filesDir`（内部存储）装不下** | 导入到一半失败 | Task 9 的占用统计 + Task 14 记一次实际占用 | Task 9 |

**最该被尽早证伪的一条：第 1 条。**
理由是三项相乘：**影响面最大**（为假则整轮形状要改，而不是某个任务重写）、
**证伪最便宜**（装一次 APK + 三条 `pico-cli shell` 命令）、
**且它是唯一一条"越晚发现越贵"呈指数的**——Task 11 的选择器、Task 14 的端到端路径 (a)、
以及"导入容易"这条用户原始需求全部压在它上面。
第 2 条紧随其后，但它的证伪成本更低（读 POM 已完成一半），且为假时的退路是明确的。

---

## 与 M1 产出的兼容性检查清单（改动前逐条对照）

- [ ] `Anchor` 仍是唯一坐标系；没有把页码/`globalOffset` 存进任何新表
- [ ] `bookId` 仍是**文件内容**的流式 SHA-256；`bookIdOf` 仍在体积守卫之后
      （哨兵 `anOversizedFileIsRejectedWithoutHashingIt` 未被改名或削弱）
- [ ] 四类错误分类的**两个投放点**没被合并；`BlankBookFileException` 的判据仍在 `parse` 之后
- [ ] `sniff` 的判据**一个字没动**（`NUL_RATIO_THRESHOLD` 仍是 `0.3`）；
      四条 `KNOWN LIMITATION` 用例仍全绿（收紧到 `0.1` 会恰好打红其中两条 —— **那是提醒机制**）
- [ ] `ProgressRepository` 的两个竞态修复没被回退：快照读在 `withLock` 内、收尾清空是 `compareAndSet`、
      `record` 仍每次新分配 `Pending`
- [ ] "换书之前必须先 `await flush()`" 仍成立；`gate` 仍在；`back()` 仍 flush
- [ ] `:data` 与 `:source` 的四条 classpath 上 `androidx.compose` 命中数均为 **0**
- [ ] 七条 exclude（五 Compose + material + material3）在**每个** Android 模块各写一遍
- [ ] Room 解析版本仍是 **2.6.1**；KSP 仍是 `2.1.20-1.0.32`
- [ ] `@Test` 总数 ≥ M1 末态（口径：`grep -rnE "^[[:space:]]*@Test"`，
      并**去重 `:book-android` 的 debug/release 两个变体**）
- [ ] `docs/engineering/` 六份文档中**被本轮推翻或加强的条目**都已更新，且**留了墓碑**

---

## 后续里程碑（各自独立成计划，不在本文档内）

- **M3** 划线与书签：选区引擎 + 抗抖四件套 + 持久化 + 书签跳转。
  ⚠️ 加 `highlights` / `bookmarks` 表时，Task 9 的 `delete` 要补两条删除并给 D1 加两格断言。
- **M4** 格式扩展 MD → EPUB → PDF。⚠️ Task 4 的 I10（遍历候选解析器）此刻是死代码的哨兵，
  M4 会让它变成主路径；`book-core-contracts.md` §13 的十条检查清单是那时的入口。
- **M5** 书内搜索 + 外观设置 + 滚动模式。⚠️ 三件本轮明确推迟的事在这里：
  块流落盘缓存、`bookId` 的"已知 id 路径"优化、书名的拼音排序（**用自带拼音表，不用 `Collator`**）。
- **M6** SMB 局域网。⚠️ Task 4 的"五步顺序"在 SMB 上要**重新裁决**（"只读前 4096 字节"是一次网络往返）。
- **M7** 真机校准与打磨。⚠️ 本轮的校准项：书库列数与卡片尺寸、选择器 sheet 尺寸、
  `MAX_FILE_SIZE_BYTES = 32 MiB`（**估算，非实测**）。
