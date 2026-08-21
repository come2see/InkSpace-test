# M2 前置检查（Task 1 的 gate）

M2 计划把 Task 1 定为**全轮 gate**：四条前提各证伪一次，任一为假则整轮形状要改，
而不是某个任务重写。本文件记录那四条的实测结果与依赖解析的双向对照。

> **口径声明（重要）**：§4 的 P1–P3 是 Task 1 执行者在设备上的实测，本文件按其报告转录。
> 该 agent 三次因连接中断提前结束（都发生在正要输出长文档时），最后一轮汇报时**安全分类器
> 不可用**，因此协调者的独立抽查（`cmd package resolve-activity` 的正反对照）**尚未完成**。
> §2/§3/§5 有落盘证据（`libs.versions.toml` 的注释、`BasicSheetTestabilityInstrumentedTest`
> 的变异对照记录）可交叉核对；§4 目前只有单一来源。**按"已测但未独立复核"对待。**

## 1. 结论速查

| 前提 | 结论 | 它堵住的任务 |
|---|---|---|
| **P1** `MANAGE_EXTERNAL_STORAGE` 可达性 | **成立**，且**不需要人手点击** | Task 11 的形状 |
| **P2** WorkManager 在 `SpatialApplication` 下能起 | **成立** | Task 10 |
| **P3** `/sdcard/Download` 可列举 | **成立**，但方向是"**授权后**才可读" | Task 2 |
| **P4** `createComposeRule` 在 `BasicSheet` 下可用 | **成立**（带变异对照） | Task 11 的**测法** |

四条全过 ⇒ M2 按计划原形状推进。

## 2. 依赖解析实测（`work-runtime-ktx:2.10.5`）

`libs.versions.toml` 记的 POM 声明值是**声明**，不是解析结果。Task 1 跑了
`:app:dependencies`（**不加 `-q`**——那个开关会吞掉 `dependencies` 任务的输出）比对：

- **2.10.5 下 `:app:dependencies` 里 room 全部落在 2.6.1** ⇒ KSP1（`2.1.20-1.0.32`）的前提未被打掉。

这一步是把"论证"升级成"事实"的唯一途径。**升级 WorkManager 前先读它 POM 里的
`androidx.room` 那一条**，再跑一次本节的比对。

## 3. 双向对照（`2.11.2`）—— 机制是实跑咬人的

只验"选对的版本没事"是单向验证（本项目在 `-Xjdk-release=11` 的探针上栽过这个：
加开关编译失败就收工，其实去掉开关**依然**失败）。所以把会坏的那一格也跑了：

- **改成 2.11.2 后 `room-runtime`/`room-ktx` 立刻变成 2.7.0。**

⇒ "Gradle 默认取高版本会把 Room 顶上去"这条机制**不是 POM 上的推理**，是实测。
禁令（禁止 2.11+）已写进 `libs.versions.toml` 的 `[versions]` 注释。

## 4. P1–P3（设备实测，单一来源，见顶部口径声明）

### P1 —— 权限可达，且授予路径不需要触摸事件

这是四条里最要紧的一条：计划把它列为最该尽早证伪的，因为影响面最大（为假则整轮形状要改）、
证伪最便宜、且越晚发现越贵呈指数——Task 11 的选择器、Task 14 的端到端、以及用户原始需求里
"**导入容易**"那句全压在它上面。

- manifest 声明的 `MANAGE_EXTERNAL_STORAGE` 在 PICO OS 6 上**真能授予**。
- `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` **有 Activity 接住**：
  `com.android.settings.Settings$AppManageExternalStorageActivity`（`enabled=true exported=true`），
  `am start` 实跑起来，随后 trampoline 到 `com.android.settings/.spa.SpaActivity`。
- **阴性对照**：伪造一个 action 去 `resolve-activity`，报 `No activity found`
  ⇒ 上面那个"找到了"不是匹配器无条件返回的假绿。
- `appops set … allow` 之后，应用内 `Environment.isExternalStorageManager()`
  由 `false` 翻成 `true`。

**关键结论：没有卡在需要人手点击的系统对话框上。** 授予走 `appops`（即 Settings 那个开关
背后的同一步），无需触摸事件。这一点对本项目是硬约束级的好消息——
`pico-cli shell input tap` 对空间容器**一个事件都送不到**，若授予只能靠点开关，
P1 就会变成"无法在无人值守下判定"，Task 11 与 Task 14 的自动化验收都要重新设计。

> **✅ 真实用户操作路径已由用户人工验证通过（2026-08-21）。**
>
> 上面那条 `appops` 结论只覆盖了**无人值守通路**，也就是"设置里那个开关背后的那一步"。
> 它**没有**回答真正决定产品生死的问题：**用户自己在 PICO 系统设置页里能不能找到并点到
> 那个「所有文件访问权限」开关。** 这一条在本项目里是结构性不可自动化的
> （`input tap` 送不到空间容器，见 `device-pipeline.md`），所以它一直挂着
> "只能人工验 · 哨兵状态：无"。
>
> 用户在装有完整导入闭环的包上实测：**导入链路走通**（点导入 → 权限门 → 系统设置 →
> 授予 → 返回复检 → 浏览 → 单选 → 导入 → 书库出现新书 → 打开阅读）。
>
> **这条为什么值得单独记**：它是整个 M2 里唯一"若为假则整轮形状要改"的前提。
> 若那个设置页在头显里打不开或点不到，自建浏览器 + 全文件权限这条路就是死的，
> 得整体退回 SAF 系统选择器（用户最初选的其实是"系统文件选择器"，
> 后来改选了自建浏览器 + 全文件权限，那次改选把这条风险一并带了进来）。
>
> **仍然未验证的相邻项**：撤销权限后的表现（预期是已导入的书仍可读、导入不可用）；
> 以及 `ON_RESUME` 在 `BasicSheet` 弹层下是否触发（复检还有「我已授予，重新检查」
> 按钮这条兜底入口，所以即便 `ON_RESUME` 不触发也走得通——这正是当初留两个入口的理由）。

### P2 —— WorkManager 在 `SpatialApplication` 下正常

- 真跑完一个 `CoroutineWorker`（探针打出 `P2_OK`），从 `onCreate` 起算约 **230ms**。
- `no_backup/androidx.work.workdb` 实际落盘 **106KB** + WAL + SHM ⇒ 不是"看起来起来了"。
- 冷启动 `Displayed`：带 WorkManager **802/837/873ms**，去掉依赖的对照 **969/905/816ms**。

**两组完全重叠。** 所以结论必须写成"**开销低于本机噪声（±80ms），测不出来**"，
而**不是**"零开销"——后者是这份数据支撑不了的普遍化断言。
（本项目已有 11 条上游裁决因为把"某次测量"说成"普适事实"而被推翻，
见 `verification-methodology.md` §5。）

### P3 —— 可列举，但方向是"授权后才可读"，且有两个 API 会骗人

双向对照的设计要点：**先 push 一个 43 字节的探针文件到 `/sdcard/Download`**，
排除"目录本来就是空的"这个假绿——否则"未授权时列出 0 个文件"和"授权后列出 0 个文件"
无法区分，而两者的含义完全不同。

| | `listFiles()` | `readBytes()` | `exists()` | `canRead()` |
|---|---|---|---|---|
| **未授权** | `0` | 抛 `FileNotFoundException: EACCES` | **`true`** | **`true`** |
| **已授权** | `1` | `43 bytes` | `true` | `true` |

**★ 给 Task 2 的硬约束**：`exists()` 与 `canRead()` 在未授权时**都返回 `true`，而读会抛
`EACCES`**。所以 `LocalFileSource` **不许**用这两个方法作可读性判据——那会让"权限没给"
表现成"文件在、能读"，直到真正读取时才炸，而且炸在离原因很远的地方。
可读性只能由**真实读取尝试**或 `Environment.isExternalStorageManager()` 来判定。

这条属于本项目反复出现的那一族：**API 不报错，但返回的答案是错的**
（同族已记 9 例，见 `verification-methodology.md` §3）。

## 5. P4 —— `createComposeRule` 在 `BasicSheet` 下可用

哨兵：`app/src/androidTest/java/tech/illusion/inkspace/platform/BasicSheetTestabilityInstrumentedTest.kt`
（**保留为回归护栏，不是一次性探针**）。

**为什么这条不自明**：`BasicSheet`（6.0.0 实读 `Sheets.kt`）内部走 Compose 的对话框/弹层路径
（参数里有 `androidx.compose.ui.window.DialogProperties`），弹层内容**不在主 composition 的
节点树里**，而在一个独立的 window/子组合中；`onNodeWithText` 默认只查 merged 语义树那一棵。
若 SpatialUI 的弹层落在 test rule 看不见的地方，**Task 11 的选择器就整体失去 instrumented 覆盖**。

断言分两级，必须分得清：先 `assertExists`（节点在语义树里），再 `assertIsDisplayed`
（真的量到非零尺寸）。只过第一级说明"能查到但没布局"，那是另一回事。

**变异对照**：把断言串换成一个**没有渲染**的串 ⇒ 恰好这一条变红，失败消息
`could not find any node that satisfies: (Text + InputText + EditableText contains …)`
⇒ 匹配器确实遍历了 `BasicSheet` 内部那棵真实语义树，绿不是假阳性。

另有基线对照组 `textWithoutSheetIsVisibleToComposeRule`（不套 `BasicSheet`），
证明 `rule + PicoTheme + SpatialUI Text` 这条基线本身是通的——否则 P4 变红时
分不清是"弹层查不到"还是"这套组合根本跑不起来"。

## 6. 源集根目录（一条被排除的疑虑）

协调者曾担心新建的 `app/src/androidTest/**java**/…` 落在不被编译的路径上
（`:book-android` 的 androidTest 在 `kotlin/` 下），那会表现为"**测试静默不存在**"
而不是失败——本项目有过一次同形状的先例（一个 patch 吞掉 `@Test`，
结果是 `Starting 4 tests` 少一条而非变红）。

**核实结论：疑虑不成立。** `:app` 的 androidTest 源集根**就是** `java/`，
既有的 `AppRootWiringInstrumentedTest`、`ReaderSurfaceInstrumentedTest`、
`ReaderScreenRelayoutInstrumentedTest` 全在其下，新文件路径正确。

记下来的理由：**"不成立的怀疑"也值得留档**，否则下一个人会再花一次时间怀疑同一件事。

## 7. 待办

- [ ] 协调者对 P1 的独立抽查（`cmd package resolve-activity` 正反对照）—— 因安全分类器
      不可用而未完成。补做时注意 `device list` **不接受** `-d`（见 `device-pipeline.md` §1.2）。
- [ ] P3 的 `exists()`/`canRead()` 骗人这条，应在 Task 2 里变成一条**可执行哨兵**
      （现在只是本文件里的一条约束）。
