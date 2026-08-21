# InkSpace — PICO OS 6 空间阅读器 设计文档

- 日期：2026-08-19
- 状态：已与需求方逐段确认
- 目标平台：PICO OS 6，Spatial SDK（BOM 6.0.0）

## 1. 产品定义

InkSpace 是一个运行在 PICO 头显上的电子书阅读器。核心主张是：**在头显里真的能读完一本书**。
因此所有设计取舍都优先服务于长文阅读的舒适度与确定性，而非空间视觉效果的炫技。

### v1 范围

- 格式：TXT、Markdown、EPUB、PDF
- 标注：字符级划线高亮（4 色）、书签
- 阅读：翻页与滚动双模式、排版外观设置、书内全文搜索
- 书库：封面墙、搜书、排序、分组、进度、删除
- 导入：本地文件浏览器、局域网 SMB

### 明确不在 v1（v2 及以后）

| 项 | 原因 |
|---|---|
| MOBI / AZW3 | Kindle 私有格式，需自写 PalmDB/KF8 解析器；`BookParser` 接口已为其预留，加格式不动上层 |
| 划线附笔记 | 需求方明确不选 |
| 划线列表页（集中浏览全书划线） | 需求方明确不选。**书签仍有列表**——书签不能跳转就毫无意义，故书签列表属 v1 |
| 目录分离为独立副窗口 | 三份复杂度换低频功能，不值得 |
| 局域网自动发现（mDNS/NetBIOS） | 真实家庭网络成功率低，反而制造挫败感 |
| 选区放大镜 | 先验证「按词吸附 + 触觉」是否已足够 |
| 扫描版 PDF 的 OCR | 体量独立，应单独立项 |
| PDF 重排（reflow）阅读模式 | v1 只做原版位图 + 文本层 |
| 打包中文衬线体 | 包体 +5~8MB，等真机看过实际排版效果再决定 |

**带 DRM 的文件不支持**，检测到即给出明确提示，不做无意义的解析尝试。

## 2. 平台约束（已在本机核实，非推测）

- PICO Spatial SDK 提供分叉版 Compose：`com.pico.spatial.ui:ui / ui-text / ui-graphics` 替换 androidx 对应模块；
  `com.pico.spatial.ui.foundation:foundation-android` 替换 `androidx.compose.foundation`。
  项目需 `configurations.all { exclude(...) }` 排除 androidx 原版，参照 StoryPico 的 `app/build.gradle.kts`。
- 分叉版 foundation 中确认存在 `SelectionContainerKt`；SpatialUI 另提供 `TextSelectionAndToolbarProvider`
  （自定义选区色、手柄色、选中浮动工具栏）。**字符级文本选择是平台一等公民。**
- **UI 强制使用 SpatialUI（`com.pico.spatial.ui.*`）并包裹 `PicoTheme`；禁止 Material / Material3。**
- 参考项目：`/Users/yuqiaozhu/Documents/GitHub/StoryPico`（BOM 0.13.3）。本项目从 6.0.0 起步。

## 3. 架构

### 3.1 渲染路线（已在三方案中选定）

**自建排版引擎 + Compose 文本渲染。** 所有格式解析为统一块流，自行分页，正文用 `BasicText` 渲染。

放弃 WebView 路线的原因：WebView 以 `AndroidView` 嵌入会脱离 SpatialUI 的 hover / 射线交互 / 材质体系，
「交互自然」无法保证；且 TXT/PDF 仍需另一套引擎，等于维护两套划线定位与进度模型。
代价是 EPUB 的复杂 CSS 版式被简化——对小说与非虚构正文几乎无感，而真正需要精确版式的 PDF 走位图渲染，不受影响。

### 3.2 模块

```
:book-core      纯 Kotlin/JVM。文档模型、锚点、TXT/MD/EPUB 解析、全文搜索、分页算法纯逻辑
:book-android   Android 库。PDF 解析与渲染、Compose 文本测量实现
:source         Android 库。FileSource 抽象：本地存储 / SMB
:data           Android 库。Room 实体、DAO、仓库
:app            SpatialUI 界面、导航、依赖装配
```

解析与分页关在纯 JVM 模块内，是为了让最易错、最需要大量真实书籍回归的逻辑能跑本地单测。
依赖注入用手写 `AppGraph`，不引 Hilt，避免与分叉版 Compose 的注解处理器冲突。

### 3.3 文档模型

```kotlin
ParsedBook(
    meta:     BookMeta,        // 书名、作者、封面、语言、原始格式
    chapters: List<Chapter>,   // 阅读顺序；目录树存「章节号 + 块内偏移」
    blocks:   List<Block>,     // 全书扁平块流，即阅读顺序
)

sealed interface Block {
    Paragraph(text: String, style: ParaStyle)
    Heading(level: Int, text: String)
    Quote(text: String)
    CodeBlock(text: String)
    Image(ref: ResourceRef)
    PdfPage(pageIndex: Int, textRuns: List<TextRun>)
}
```

四种格式解析后结构一致。上层（分页、滚动、搜索、划线、进度）不需要知道原始格式。
新增格式 = 新增一个 `BookParser` 实现，上层零改动。

### 3.4 锚点：全应用唯一坐标系

```kotlin
data class Anchor(val blockIndex: Int, val charOffset: Int)
```

划线、书签、进度、搜索结果、目录跳转全部只认此类型。由此获得三项性质：

1. 翻页 ⇄ 滚动切换不丢位置（锚点不绑定渲染方式）
2. 改字号/字体不丢划线（重排只改页码与行框）
3. 划线可迁移：每条划线额外存 `选中原文 + 前后各 16 字上下文`。解析器升级导致块划分变动时，
   先按索引定位，失败则用上下文模糊匹配重定位；再失败则标记为「失效划线」呈现给用户，
   **绝不静默错位到别的句子上**。

### 3.5 存储

Room 表：`books`、`book_groups`、`progress`、`highlights`、`bookmarks`、`settings`、`smb_servers`。

- `book_groups` 与 `books` 为多对多（一本书可属多个分组），支撑 v1 的书库分组筛选
- `settings` 存全局排版默认值；每本书的排版覆盖以可空列存于 `books`，未设置即回落到全局默认
SMB 凭据存 `EncryptedSharedPreferences`，不明文入库。

解析产物（块流）不进数据库，以带索引的二进制缓存文件落盘，键为 `文件哈希 + 解析器版本`；
解析器升级则缓存自然失效重建。

原书文件在导入时复制进应用私有目录，避免外部文件被删改导致书库失效。
删除书籍 = 删副本 + 删该书划线/书签/进度；提供单本删除与多选批删，设置内显示总占用。

> **⚠️ 下面这条删除确认文案要求已被用户撤回（2026-08-21）。** 保留原文并在下方记录撤回，
> 因为"为什么不这么做"比一段干净的现状更有用（照 §7.2 的先例）。

**原要求（已撤回）**：删除确认文案需说明「卸载应用会一并清除书库」。

**撤回理由**：用户在真机上看到确认框之后判断这句话是**多余的噪音**。删**一本**书的时候提示
"卸载会清空**整个**书库"是不相干的恐吓 —— 用户此刻要判断的只是"这一本删不删"，而卸载整个应用
是另一件事、另一个时刻。那句话不帮任何决策，只让一个已经不可逆的操作显得更吓人。
**用户的决定优先于 spec。**

**更正后的文案**：书籍那一支只说四件事 —— 副本会删、阅读进度会丢、不可撤销、**设备上的原文件
不会被动**；失败记录那一支说清"不动原文件、修好可重新导入"。两支都**不再提卸载**。

原先钉那句话的两条断言（`theBookDeletionMessageCarriesTheUninstallWarning` 与
`theFailureMessageDoesNotCarryTheUninstallWarning`）**没有整条消失**：改成钉剩下的承重内容
（`theBookDeletionMessageStatesTheConsequences`、
`theBookDeletionMessagePromisesNotToTouchTheUsersOwnFile`），并新增一条负向哨兵
`neitherMessageMentionsUninstallingTheApp` 守住撤回本身 —— 否则"把那句话原样拼回去"红不了。

## 4. 排版与选区引擎

### 4.1 分页

```
Paginator(blocks, viewport, typography) → List<Page>
Page = List<LineBox>,  LineBox(blockIndex, startChar, endChar)
```

- 分页只在**章粒度**进行，进入某章才分该章的页，并预分下一章
- 结果按 `(bookId, 章号, 排版参数哈希, 视口哈希)` 做内存 LRU + 磁盘缓存
- **不做全局绝对页码**（需全书分页）。界面显示「第 12 章 3/14 · 全书 41%」，
  百分比按字符数计算，瞬时可得且改字号不变

滚动模式不经过分页引擎，直接以 `LazyColumn` 消费块流、块级懒加载。
两种模式共享同一份块流与同一个 `Anchor`，故切换无缝。

### 4.2 渲染

一页正文合成**单个** `AnnotatedString`，交给一个 `BasicText`（段落间距用 `ParagraphStyle`）。
整页共享一个 `TextLayoutResult`，选区计算全在单一坐标系内。

页面含图片时，图片将页面切分为若干文本段，每段一个 `BasicText` 并注册到 `SelectionCoordinator`
（维护「文本段 → `LayoutCoordinates` + `TextLayoutResult`」的映射，供跨段命中测试）。
绝大多数页面仅一段，走快路径。

划线渲染为叠加在该 `AnnotatedString` 上的 `SpanStyle(background = 半透明色)`，无额外绘制层。

### 4.3 选区

不使用 `SelectionContainer`——它只提供复制、不暴露选区偏移量，而持久化划线需要精确 `Anchor`。
基于 `TextLayoutResult` 自建：

```kotlin
interface SelectableSurface {
    fun anchorAt(point: Offset): Anchor?
    fun rectsForRange(a: Anchor, b: Anchor): List<Rect>
    fun wordBoundaryAt(a: Anchor): AnchorRange
}
```

两个实现：`ComposeTextSurface`（`getOffsetForPosition` / `getPathForRange`）与
`PdfTextSurface`（PDF 文本层字符矩形命中测试）。**PDF 与其余格式共用同一套选区交互代码。**

### 4.4 抗抖（字符级选择路线的成败关键）

1. **长按 300ms 才进入选区模式** —— 与翻页/滚动手势彻底分离
2. **指针位置一阶低通滤波（EMA）** —— 射线高频抖动在命中测试前即被滤除
3. **拖动时按词边界吸附** —— `BreakIterator` 词迭代器（中文按词、英文按单词）；松手后可微调至字符级
4. **每跨越一个词边界给一次轻触觉反馈** —— VR 中触觉比视觉更能建立「选到哪了」的确定感

手柄命中热区 ≥ 56dp（远大于视觉尺寸）。选中后弹出 SpatialUI 浮动工具栏：
`高亮 · 换色 · 删除 · 复制 · 在本书中搜索`。

放大镜不做，作为真机验证不达标时的 v2 兜底项。

## 5. 格式解析

```kotlin
interface BookParser {
    fun sniff(file: File): Boolean       // 看文件头，不信扩展名
    fun parseMeta(file: File): BookMeta  // 快，导入时跑，供书库卡片
    fun parse(file: File): ParsedBook    // 慢，首次打开时跑，结果落盘缓存
}
```

`sniff` 不信扩展名：局域网拉取的文件扩展名经常错误。

### TXT

- **字符集探测优先级最高**：中文 TXT 大量为 GBK/GB18030。用 `juniversalchardet` 探测；
  探测不准时允许用户在阅读页手动切换编码并立即重排
- 章节按正则切分（`第[一二三四…\d]+[章节回卷]`、`Chapter\s+\d+`），切不出则按固定字数分节
- **大文件**：解析时切块并写入带索引的缓存文件，运行时仅保留当前章前后的块，滑动窗口加载

### Markdown

`org.commonmark:commonmark`（纯 Java，Apache 2.0）解析为 AST 后映射到块流。
标题层级即目录。启用表格、删除线扩展。图片按相对路径从同目录解析。

### EPUB

不使用现成库（`epublib` 已停止维护），自行实现四步：

1. `ZipFile` 打开 → 读 `META-INF/container.xml` 定位 OPF
2. OPF 中取元数据、manifest、spine（阅读顺序）
3. 按 spine 顺序用 **jsoup** 解析 XHTML → 块流
   （`<p>`→Paragraph、`<h1-6>`→Heading、`<blockquote>`→Quote、`<img>`→Image）
4. 目录取 EPUB3 `nav.xhtml`，回退 EPUB2 `toc.ncx`

CSS 仅提取居中、加粗、斜体、代码等少量语义，其余丢弃。
检测到 `META-INF/encryption.xml` 判定为 DRM，直接给出明确提示。

### PDF（双轨）

| 用途 | 方案 |
|---|---|
| 页面渲染 | 系统 `android.graphics.pdf.PdfRenderer`，按需渲染为位图并缓存，零依赖 |
| 文本层 | `com.tom-roush:pdfbox-android`（Apache 2.0），自定义 `PDFTextStripper` 抓取每个字形矩形 → `TextRun` |

位图保证与原版一致的视觉，不可见文本层支撑选择、划线、搜索（由 `PdfTextSurface` 消费）。

三项必须前置说明：

- **扫描版 PDF 无文本层**。检测到整页无文本时明确提示「此页为扫描图像，暂不支持划线与搜索」
- **PDF 不参与排版设置**。其设置面板仅显示缩放、主题、亮度，不呈现无效开关
- **pdfbox-android 含字体资源约 10MB**，显著增加安装包体积（已知情接受）

### 解析失败分类

失败必须分类，不得一律「打开失败」：
`格式不支持` / `DRM 保护` / `文件损坏` / `需要密码` / `编码无法识别`。
书库卡片显示错误态并可重试，文案须带下一步动作（DRM → 「请使用无 DRM 版本」；加密 PDF → 弹出密码输入）。

### 全文搜索

直接在块流上线性扫描，不建 FTS 表（块流已缓存于盘，再建索引是双份存储与双份失效逻辑）。
80 万字线性扫描在几十毫秒量级。需做全半角、大小写、繁简归一化。

## 6. 导入

```kotlin
interface FileSource {
    suspend fun list(path: SourcePath): List<SourceEntry>
    suspend fun open(path: SourcePath): InputStream
}
```

`LocalFileSource`（`java.io.File` + `MANAGE_EXTERNAL_STORAGE`）与 `SmbFileSource`（smbj）实现之。
选择器界面不感知数据源类型——面包屑、多选、文件行、导入按钮为同一套代码。

### 选择器形态

沿用 StoryPico `MediaPickerSheet` 的形态：左侧分类栏 + 面包屑 + 文件列表 + 多选 + 底部确认；
`BasicSheet` + `backgroundMaterial` + `PicoTheme` + `spatialHoverEffect`。

左栏分类：`下载` / `文档` / `整机浏览` / 分隔 / `局域网`（已保存的 SMB 服务器、+ 添加服务器）。
进入局域网服务器后的浏览体验与本地目录完全一致。

### SMB

- 库选用 **`com.hierynomus:smbj`**（Apache 2.0，活跃维护，支持 SMB2/3）。
  不选 jcifs-ng 因其为 LGPL，对闭源分发不友好
- **不支持 SMB1**。连接失败时提示「服务器仅支持 SMB1 协议，请在 NAS 设置中启用 SMB2 以上」，
  而非丢出连接超时
- **不做自动发现**（见 v2 清单）。v1 为手动填地址 + 记住服务器 + 一键重连
- 支持匿名/访客登录；凭据存 `EncryptedSharedPreferences`

### 导入流水线

```
勾选文件 → 导入队列 → 复制/下载到私有目录 → sniff 识别真实格式
        → parseMeta 提取元数据与封面 → 入库 → 书库卡片出现
```

- 用 **WorkManager** 执行队列：切后台、摘头显、网络抖动均不致整批失败，天然带重试
- **单个失败不中断整批**；结束后列出失败项与原因，可单独重试
- **去重**：先以 `文件名 + 大小 + 修改时间` 预判，复制完成后计算内容哈希确认；
  已存在则提示并跳过，不产生重复条目
- 无封面的书生成占位封面（书名首字 + 由书名哈希导出的配色）

### 权限

`MANAGE_EXTERNAL_STORAGE` 需跳系统设置手动授予。首次进入选择器时给出说明屏 + 直达设置按钮，
返回时自动重检（同 StoryPico 的 `NoPermissionHint`）。上架时需填写该权限的用途说明。

## 7. 界面与交互

### 7.1 结构

单个 `WindowContainer` 主窗口，三页面在窗口内切换，不引入多窗口管理：

```
书库 ──打开──▶ 阅读 ──▶ 目录 / 书签 / 搜索 / 外观（窗口内浮层）
  ▲              │
  └────返回──────┘
```

目录为左侧滑出的抽屉浮层。

### 7.2 阅读页视觉：纸质静默

```
   ░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░       ← 磨砂工具栏，闲置 3s 淡出
   ░ ‹ 书名                目录 书签 搜 Aa ░
   ╭───────────────────────────────────────╮
   │    正文。实心纸质，不透明，无边框，     │
   │    大留白，两端对齐。                  │
   │    ▓▓▓▓▓▓▓▓ 这句是高亮 ▓▓▓▓▓▓▓         │
   ╰───────────────────────────────────────╯
   ░ ●───────────────────  12章 3/14 · 41% ░
```

> **⚠️ 本节的"一静一动"已被真机反馈推翻（2026-08-20）。** 保留原文并在下方记录更正，
> 因为"为什么不这么做"比一段干净的现状更有用。

**原设计（已撤回）**：正文区不透明、无材质、无动效、无边框；所有 chrome 使用 SpatialUI 磨砂材质悬浮。
射线离开面板 3 秒后 chrome 整体淡出，射线回归即淡入。正文区刻意不使用 `backgroundMaterial`。

**更正后的设计**：**整块面板统一一个颜色**（`LocalInkPaper.background`），顶栏与底栏都不使用磨砂材质。

撤回的两条理由都是真机实测得出的：

1. **`Modifier.backgroundMaterial()` 会破坏面板圆角。** 它不走 Compose 绘制——SDK 在 `placeWithLayer`
   中设 `SpatialGraphicsLayerScope.backgroundMaterial`，由合成器按该节点的**矩形边界**渲染、**没有 shape 参数**，
   因而逃出窗口容器的圆角裁剪，把本该圆的下角盖成直角。普通 `Modifier.background(...)` 是 Compose 绘制，会被容器正常裁圆。
2. **三段配色在真机上明显割裂**：正文米色、顶栏与底栏两段灰（顶栏灰其实是"未画背景、露出容器自身 `Material.Regular`"，
   底栏灰才是显式的 `backgroundMaterial`）。用户直接要求整页统一一色。

**圆角不由应用自己画**：容器已提供，且系统半径不可获取（`dumpsys` 里该窗口 `cornerRadius = -1.0`，
`ContainerProperties` 未暴露），自己猜一个半径会在一台设备上看着对、在另一台上错。

**已知未验证**：`PaperSepia` / `PaperNight` 两套纸主题无真机截图；深色纸上跟随 `PicoTheme` 的"‹ 书架"药丸
最可能还需再调一次。本节改动**无可执行断言**——把 `backgroundMaterial()` 改回去不会让任何测试变红。

### 7.3 手势

| 动作 | 翻页模式 | 滚动模式 |
|---|---|---|
| 点击页面左/右 1/4 热区 | 上一页 / 下一页 | — |
| 摇杆 左/右 | 上一页 / 下一页 | — |
| 摇杆 上/下 | — | 滚动 |
| 拖动正文 | — | 滚动 |
| 长按 300ms | 进入选区模式 | 进入选区模式 |
| 点击已有高亮 | 换色 / 删除 / 复制 | 同左 |

所有可点元素挂 `spatialHoverEffect`，配 SpatialUI 原生触觉与音效反馈。

### 7.4 排版设置

字号 / 行距 / 段间距 / 页边距 / 字体 / 主题（纸白 · 米黄 · 夜间）/ 翻页-滚动切换。
全局默认 + 每本书可覆盖。**PDF 打开时该面板仅显示缩放、主题、亮度。**

字体 v1 使用系统字体（包体零增长）。中文衬线体打包（+5~8MB）待真机查看实际排版效果后再决定。

### 7.5 书库页

`LazyVerticalGrid` 封面墙，卡片显示封面/书名/作者/进度环。
顶部：搜书、排序（最近阅读 / 导入时间 / 书名）、分组筛选、导入。
空态给出直指导入的引导屏。解析中显示骨架 + 进度；失败显示错误态并可重试。

### 7.6 VR 可读性

默认面板尺寸与默认字号按「1.2m 观看距离下正文字高约 0.6° 视角」设定初值，
**必须在真机上校准**（模拟器给不出真实角分辨率与舒适度）。此为 M7 的明确验收项。

## 8. 稳健性

- 解析在隔离协程内执行并全程 try/catch：**一本坏书不得拖垮整个书库**
- 阅读进度定时 flush + 生命周期 `onPause` 强制 flush，避免摘下头显断电丢进度

## 9. 里程碑

| | 内容 | 验收方式 |
|---|---|---|
| M0 | 项目骨架：`pico-cli project create`、BOM 6.0.0、`WindowContainer`、`PicoTheme`、五模块划分 | 装到模拟器能启动 |
| M1 | **阅读闭环（仅 TXT）**：解析 → 块流 → 分页 → 翻页 → 进度保存恢复 | 推入真实中文小说，能读完整本；退出重进位置不丢 |
| M2 | 导入闭环：本地选择器 + WorkManager 队列 + 书库页 | 一次导入 10 本（含 1 本坏文件）不中断、错误可见 |
| M3 | 划线与书签：选区引擎 + 抗抖四件套 + 持久化 + 书签跳转 | **真机**连续划 20 条不误触、不错位 |
| M4 | 格式扩展：MD → EPUB → PDF | 每格式各 5 本真实样本回归 |
| M5 | 书内搜索 + 外观设置 + 滚动模式 | 切模式位置不丢；改字号划线不错位 |
| M6 | SMB 局域网 | 真实 NAS 上浏览并导入 |
| M7 | 真机校准与打磨 | 见性能预算 |

M1 刻意只做 TXT：它打通「块流 + 锚点 + 分页 + 渲染」主干，是最该被尽早证伪的部分。

## 10. 验证策略

- **纯 JVM 单测**（`:book-core` 存在的意义）：编码探测、章节切分、EPUB 解析、锚点数学、
  分页算法、搜索归一化。配真实书籍样本语料库做回归
- **真机/模拟器验证**：每里程碑用 `pico-cli` 安装、截图、查 logcat。
  划线手感与可读性**只认真机结论**
- **性能预算**：翻页 < 100ms、面板稳定 72fps、1MB TXT 解析 < 1s、书库滚动不掉帧。
  超预算用 `pico-cli perf` 定位

## 11. 已知风险（按应被证伪的先后排序）

1. **分叉版 Compose 的 `TextLayoutResult` / `getPathForRange` 是否与官方行为一致** ——
   整个选区引擎的地基。须在 M1 阶段验证，不可拖至 M3
2. **PdfBox-Android 对中文 PDF 的文本提取质量** —— 决定 PDF 能否划线。M4 前用真实中文 PDF 单独验证
3. **字符级选区在真机射线下的真实手感** —— 抗抖四件套是否足够只有真机能判定；不足则补放大镜
4. **smbj 对具体 NAS 型号的兼容性** —— 至 M6 才暴露，但影响面限于导入通道，不波及主干
