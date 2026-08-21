# InkSpace

**一个 PICO OS 6 空间电子书阅读器。** 戴上头显，把一块悬浮的"纸"放在舒服的距离上读书；书从你自己的设备导入，进度自动记住，全程离线。

*A spatial ebook reader for PICO OS 6, built with the PICO Spatial SDK. Fully offline — no accounts, no network permission, no telemetry.*

---

## 当前状态

这个项目正在按里程碑推进，下面是**已验证**与**在做**的分界，不是路线图愿望：

| 里程碑 | 内容 | 状态 |
|---|---|---|
| **M0** | 项目骨架、`WindowContainer`、`PicoTheme`、多模块划分 | ✅ 完成 |
| **M1** | **阅读闭环（TXT）**：解析 → 分章 → 分页 → 翻页 → 进度保存恢复 | ✅ 完成，模拟器实机验证 |
| **M2** | 导入闭环：文件选择器 + 书库页 | 🚧 进行中 |
| M3 | 划线与书签（字符级选区） | 地基已探明 |
| M4 | 格式扩展：MD → EPUB → PDF | 计划中 |
| M5 | 书内搜索 + 阅读外观 + 滚动模式 | 计划中 |
| M6 | 局域网导入（SMB） | 计划中 |
| M7 | 真机校准与打磨 | 计划中 |

**测试基线**：JVM 单测 **211** 条、instrumented **70** 条，全绿。

**真实语料验证**：一份 5.9 MB 的 GBK 中文网文（无 BOM、纯 LF、39,467 个段落块）→ 字符集探测选中 GB18030、**零替换字符**、切出 414 章、纯 JVM 解析约 200 ms。

---

## 模块划分

| 模块 | 性质 | 职责 |
|---|---|---|
| `:book-core` | **纯 Kotlin JVM** | 字符集探测、章节切分、块流文档模型、`Anchor` 锚点数学、分页算法 |
| `:book-android` | Android 库 | 在分叉版 Compose 上做真实断行与整页渲染 |
| `:data` | Android 库 | Room 书库与进度持久化 |
| `:source` | Android 库 | 文件来源抽象（本地；M6 接 SMB） |
| `:app` | 应用 | SpatialUI 界面、导航、导入通道 |

`:book-core` 之所以是纯 JVM，是为了让排版与解析的算法能在**没有设备**的情况下确定性地测——分页引擎的断行器是注入式的，测试里用定宽假实现。

---

## 构建与运行

```bash
# 需要 Android SDK（在 local.properties 里写 sdk.dir）
./gradlew test              # 纯 JVM 单测
./gradlew assembleDebug     # 打 debug APK
```

**目标设备**：PICO OS 6（Android 16 / API 36），`arm64-v8a`。

**工具链**：Kotlin 2.1.20 · AGP 8.13.2 · KSP `2.1.20-1.0.32`（KSP1，为了保住 Room 2.6.1）· compileSdk/minSdk/targetSdk 35 · jvmTarget 11。

界面**只用 SpatialUI**（`com.pico.spatial.ui.*`）包在 `PicoTheme` 里；`androidx.compose.material` / `material3` 被构建期护栏禁止。

---

## 工程文档

`docs/engineering/` 下有七份文档，记的不是"代码怎么组织"，而是**实测出来的边界与踩过的坑**。如果你要在这个代码库上改东西，它们比读代码省时间：

| 文档 | 内容 |
|---|---|
| [`verification-methodology.md`](docs/engineering/verification-methodology.md) | 变异对照纪律、"测试全绿但守的东西是空的"八例、"验证工具自己撒谎"九例、承重注释里的假因果 |
| [`book-core-contracts.md`](docs/engineering/book-core-contracts.md) | `Anchor` 不变量、四个解析组件的阈值来源与已知边界、两个跨模块 bug 的解剖 |
| [`android-layout-and-reader-ui.md`](docs/engineering/android-layout-and-reader-ui.md) | 分叉版 Compose 的平台事实（行高量化、`getLineLeft` 恒 0）、缩进那次 12/14 页溢出的机理 |
| [`persistence-and-build.md`](docs/engineering/persistence-and-build.md) | 进度按 `Anchor` 两分量持久化、`flush()` 两个竞态与隔离矩阵、依赖版本矩阵 |
| [`device-pipeline.md`](docs/engineering/device-pipeline.md) | 设备命令的三处更正（其中一处会静默返回错结果）、模拟器挂死恢复 |
| [`acceptance-corpus.md`](docs/engineering/acceptance-corpus.md) | 验收语料的指纹、预期结果表、回归签名表 |
| [`m2-preflight.md`](docs/engineering/m2-preflight.md) | M2 开工前四条前提的证伪记录 |

设计文档与实现计划在 [`docs/superpowers/`](docs/superpowers/)。

**一条读文档的提示**：这些文档里凡是写"实测"的地方都附了数字与失败消息；凡是**判断**而非测量的地方也标了出来。已被推翻的结论没有删除，而是保留原文加更正——因为"为什么不这么做"比一段干净的现状有用。

---

## 隐私

**不收集任何数据。不申请网络权限**（清单里没有 `INTERNET`），因此在技术上无法把任何东西传出设备。仅申请一项权限：所有文件访问，用于让你从存储里挑选电子书。

完整说明：[隐私政策](PRIVACY_POLICY_zh.md) · [网页版](https://illusion-openlab.github.io/InkSpace/legal/privacy-policy.html)

---

## 许可

[MIT](LICENSE) © 2026 深圳市科斯莫西科技有限公司 (Shenzhen Kosmosi Technology Co., Ltd.)
