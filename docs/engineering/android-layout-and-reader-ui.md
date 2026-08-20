# Android 排版层与阅读页 UI 契约（`:book-android` + `:app`）

> **这份文档管什么。** 分叉版 Compose 在本项目里被实测出来的**平台行为**，以及
> `:book-android`（`ComposeLineBreaker` / `renderPage`）与 `:app` UI 层
> （`PageSurface` / `ReaderScreen` / `ReaderViewModel` / `AppRoot` / `AppNavigator`）
> 的**接口契约**：调用方必须做什么、做错了会怎样、以及**曾经打算怎么做、实测发现了什么、
> 所以改成了什么**。
>
> **行号会随后续提交漂移，一切引用以符号名为准。**
>
> **与姊妹文档的分工（先读它们，别在这里找重复内容）：**
>
> | 文档 | 它负责的 |
> | --- | --- |
> | `verification-methodology.md` | 验证纪律、"绿而空"、"工具撒谎"、假因果、**上游裁决被推翻的完整清单**。凡"我们是怎么发现的"都在那里 |
> | `book-core-contracts.md` | `:book-core` 的契约：`Anchor`、`Paginator`、`LineBreaker` 接口四条、`FakeLineBreaker`、`TxtParser` |
> | `device-pipeline.md` | 设备/模拟器管线、`pico-cli` 命令更正、**热区不可自动化的实测证据**、`backgroundMaterial` 的机制记录 |
> | `acceptance-corpus.md` | 8 个验收语料与预期结果表 |
>
> 本文档在与它们重叠处**只做交叉引用**，不复述。

---

## 1. 分叉版 Compose 的平台事实（每条都带实测数据）

这一节是"读代码推不出来、只能上设备量"的那一批。全部来自
`ComposeLineBreakerContractTest`（`:book-android` androidTest，16 条）与
`ReaderSurfaceInstrumentedTest` / `ReaderScreenRelayoutInstrumentedTest`（`:app` androidTest，5 + 1 条）
在 `PICO_6.0(AVD)` 上的实跑输出。

### 1.1 行高必须用**实测值**，不能算 —— 平台把行高向上量化到整像素

| 设定（`fontSizePx × lineSpacingMultiplier`） | 算术值 | **实测逐行间距** | 差 |
| --- | --- | --- | --- |
| 48 × 1.8 | 86.399994 | **87.0** | 0.60 |
| 33 × 1.5 | 49.5 | **50.0** | 0.50 |
| 24 × 1.8 | 43.2 | **44.0** | 0.80 |

**常量性成立**：33 行中英混排（中文夹 `English words`、数字 `2026`、半角标点 `(a, b; c)`、
ASCII 引号）在 `maxWidth = 460` 下断成 33 行，`getLineTop(i+1) - getLineTop(i)` 在**全部 32 个间隔**
上恒为 87.0。所以"用实测值"是安全的——但那个常量**不是**算术值。

**用算术值分页的后果，方向是错的那一边**：估得比实际小 ⇒ 每行少算 0.6px ⇒ 一页 12 行少算 7px ⇒
**页底溢出、末行被裁**。实测哨兵：`renderedPageHasExactlyThePaginatedLineCount` 里
`height = 173f` 那个 fixture ——按 86.4 算认为两行装得下（`172.8 <= 173`），实际渲染
`2 × 87 = 174 > 173`。变异 MUT-B（`lineHeightPx` 返回算术值）三重变红，其中就有这条。

**打破循环的写法**（`ComposeLineBreaker.kt`）：
`textStyle` 里写进 `lineHeight` 的是**算术值** `configuredLineHeightPx`（"我们要求平台做到的行高"），
`lineHeightPx()` 返回的是**探针实测值**（"平台实际做到的行高"）。**两者不可互换。**
探针是 `"字\n字"` 两行硬断行，按 `Typography` 缓存（`ConcurrentHashMap`，因为分页可能在后台协程、
而主线程同时在读 `textStyle`）；`lineHeightProbeAgreesWithWrappedText` 钉住"硬断行的行距 == 折行的行距"
（探针 50.0 == 折行 50.0）。

> **曾打算 X**：Task 7 交接清单的规避手法第 4 条要求 `lineHeightPx` 返回**设定的那个常量**，
> 理由是"实测行框会随内容变化"。
> **实测 Y**：钉住 `textStyle` 四个字段之后，行框**不随内容变化**（理由不成立）；而按它的**做法**
> 会让分页每行少算 0.6px。
> **改成 Z**：返回实测常量。这只改了 `:book-android`，`LineBreaker` 的契约（"同一 typography 下
> 必须是常量"）原样满足，没动 `:book-core`。
> 发现过程见 `verification-methodology.md` §5 第 2 条；`:book-core` 侧的口径见
> `book-core-contracts.md` §9。

### 1.2 `getLineEnd` 必须用**默认**重载（`visibleEnd = false`）

默认重载**包含行尾换行符**，正是 `LineBreaker` 契约要求的口径。

用 `visibleEnd = true` 会把 `\n` 从"上一行的末尾"挪到"下一行的开头"。**症状极其温和**：
不产生缝隙、不报错、`LineBox` 的铺满不变式**照样成立**，只表现为持久化锚点整体漂移一个字符。

变异 MUT-A（改成 `visibleEnd = true`）实测红集合（16 条用例那一轮共 6 条），四条最能说明口径：

| 输入 | 默认重载 | `visibleEnd = true` |
| --- | --- | --- |
| `"字"×10 + "\n"`（宽=恰好 10 字） | `[11, 11]` | `[10, 11]` |
| `"甲\n\n乙"` | `[2, 3, 4]` | `[1, 2, 4]` |
| `"甲乙\n"` | `[3, 3]` | `[2, 3]` |

注意 `[11, 11]` 里第一个 11 是口径 (a)（`\n` 留在满行末尾、不占宽度），第二个是口径 (c)
（以 `\n` 结尾多一个零长度行）——**两条口径在同一条 fixture 上同时生效**，第一版把预期写成 `[11]`
是读错了，平台没问题。

### 1.3 `\n` 在真实 `TextMeasurer` 里是**硬换行** —— 对 Android 侧的含义

三条 `\n` 口径与 `FakeLineBreaker` 逐位相同的验证表在 `book-core-contracts.md` §9，**不在这里重复**。
Android 侧只需记住由它派生的三件事：

1. **`renderPage` 用 `"\n\n"` 连接块是可行的**，块 b+1 的首字绝不会续在块 b 末行尾巴上——
   这就是"块间必须硬断行"的实现手段（§2）。
2. **断行策略只在两个 `\n` 之间生效**，所以"单独量一块"与"在整页里量同一块"本来就等价，
   **不依赖贪心断行**。（这一点推翻了实现者自己写过的一条因果，见 §7 的 MUT-E。）
3. **片段末尾那个 `\n` 必须去掉一个**，否则渲染多一行（§2 末）。

### 1.4 `textStyle` 显式钉住的四个字段，哪些是承重的

`ComposeLineBreaker.textStyle()` 显式给出四个字段。判定**全部来自 androidTest 上的变异对照**
（把该字段改坏，看是否恰有用例变红），不是从文档推的：

| 字段 | 判定 | 实测 |
| --- | --- | --- |
| `lineHeight`（常量） | **承重** | Compose 默认让行框由字体度量推导，行高会随字体回退变化 ⇒ "算的是常量、渲染的是变量" |
| `lineHeightStyle.trim = Trim.None` | **承重** | 删掉（退回默认 `Trim.Both`）实测把**首行**行距变成 69.0px 而其余行仍 87.0px，`lineHeightIsConstantAcrossFontFallback` 立刻变红（MUT-C） |
| `platformStyle = PlatformTextStyle(includeFontPadding = false)` | **实测冗余、无哨兵** | 删掉 16 条全绿（MUT-D）。`Trim.None` 已把每行撑成设定行高，字体 padding 不再影响行框。**不要把它当成行高常量性的防线** |
| `lineBreak = LineBreak.Simple` | **三种改法结论各不相同，别当成一条** | 见下 |

`lineBreak` 的三种改法：

- **改成 `LineBreak.Paragraph`（HighQuality/Strict）→ 唯一打红 `renderedLinesMatchTheLineBoxSlices`**（MUT-E1）。
  该 fixture 含拉丁文与数字；实测同一段拉丁文在 460px 宽下 `Simple` 给 `[20, 40, 58, 78, …]`、
  `Paragraph` 给 `[16, 31, 50, 67, …]`。
  ⚠️ **这一条在前三轮曾被记成"实测冗余"**——那是当时 fixture 全是纯中文、走不到差异；
  fixture 补上段内 `\n` 与拉丁文之后它才变红，判定从"走不到"升级为"承重"。
- **改成 `LineBreak.Heading`（Balanced/Loose）实测仍然全绿**（MUT-E3，17/17）。
  **这不是"没触发差异"**：`Heading` 的断点确实与 `Simple` 不同（w=320 实测
  `Simple […, 30, 33, 39, 46, …]` vs `Heading […, 27, 33, 39, 44, …]`），只是那处差异碰巧不被
  任何用例抓住。**所以"改成别的策略都会被抓住"是假的**，别据此以为这行有全面护栏。
- **整条删掉仍然全绿**（MUT-E2）。归因在源码层面验实：分叉版 `ParagraphStyle.kt:470` 写着
  `if (style.lineBreak == LineBreak.Unspecified) LineBreak.Simple else style.lineBreak`，
  设备探针也印证（在三种策略断点互不相同的 fixture 上，`Unspecified` 的 ends 与 `Simple` 逐位相同）。
  **"显式写出来"这个动作本身仍无哨兵**；写出来是为了把策略钉死，免得分叉版将来改默认值——
  那会是一次静默的全书重排。

顺带记一条**策略名的标注曾经标反**：分叉版 `LineBreak.android.kt:142` 是
`Paragraph = HighQuality/Strict`，`Balanced` 属于 `Heading`(:119)。承重的那一半曾被标成 balanced，
而真正 `Balanced` 的那个策略恰恰全绿。

`MUT-E1` 变红的**真实机制**（早先的解释归因偏了）：不是"块间用 `"\n\n"` 隔开所以分块测量与整页测量
等价"，而是**一页只装某个块的一个片段**——HighQuality 是**段落全局**的优化，把片段单独重排的结果
与在整块里排出来的那几行不同，于是逐行文本对不上。而 `renderedHeightEqualsPaginatorReservedHeight`
这类**按页测量**的用例抓不到它，也不是因为 `"\n\n"`，只是因为**行数恰好没变**
（三种策略在两个 fixture 上 lineCount 分别为 23/23/23 与 27/27/27）。**行数一样、字不一样，
只有逐行文本对照看得见。**

### 1.5 其他平台事实（散落但都咬过人）

| 事实 | 实测 / 出处 |
| --- | --- |
| **`ParagraphStyle` 根本没有段间距字段** | 解包 `ui-text-android:1.0.5` 逐个 `javap`：只有 `textAlign` / `textDirection` / `lineHeight` / `textIndent` / `platformStyle` / `lineHeightStyle` / `lineBreak` / `hyphens` / `textMotion` |
| **`ParagraphStyle.lineHeight` 要 sp**，而 `Typography` 全是 px | 在渲染层再做一次 px→sp 换算 = 把样式的真相源一分为二，这是"不用 `ParagraphStyle`"的第二条理由 |
| **Compose 对负/NaN 行高抛异常** | `IllegalStateException: lineHeight can't be negative (-21.599998)` / `(-24.0)`。因此 `safeFontSizePx` 与 `configuredLineHeightPx` 两处兜底**各自承重**（MUT-I / MUT-J，是同一条用例 `degenerateTypographyDoesNotCrash` 的**不同循环迭代**，不是两条用例） |
| **`Constraints` 宽度是位打包的**，过大会抛 | 删掉 `safeMaxWidth` 的 clamp ⇒ `IllegalArgumentException: maxWidth must be >= than minWidth`（MUT-K，承重）。上限取 `1 shl 16 = 65536px`，远超任何真实排版宽 |
| **`getLineLeft` 对所有行都返回 `0.0`** | 想验"有没有缩进"**不能读它**，会误判成"没缩进"。正确测法是**数字数**（480px 宽 / 48px 字：无缩进每行 10 字，加 96px 缩进后首行只剩 8 字） |
| **真实 Compose 的 `ends` 恒在界内、末行 end 恒等于 `text.length`** | `lastEndEqualsTextLengthAndAllEndsAreInBounds` 在 8 个 fixture × 4 个宽度（80/200/640/4000）上验过 |
| **`:app` 的 `configurations.all` exclude 掉 `androidx.compose.ui:ui` / `ui-text` / `foundation` 之后，`createComposeRule()` 仍然正常工作** | 同名包由 PICO 分叉版（`com.pico.spatial.ui:ui-android` 等）提供，已在 PICO 模拟器上实跑通过。**这一条曾被当成"instrumented 测不了"的未知风险，实际不是**（依赖细节属构建层，见 `app/build.gradle.kts` 的行内注释） |
| **instrumented 环境下 `PageSurface` 容器实测 2560×1440 px** | density 2.625 时 `padX = 48dp.roundToPx() = 126` ⇒ 正文可用宽 **2308px**；2.7 → 130 ⇒ 2300；3.0 → 144 ⇒ 2272。写夹具时**不要按估算算可用宽**（§6） |

---

## 2. `textIndent` 那次失败的完整解剖（本层最贵的一条知识）

**这是"参数共享无法弥合粒度不匹配"的教科书实例。**

### 2.1 曾打算 X

上游裁决：**"缩进写在分页与渲染共享的 `textStyle` 上 ⇒ 两边自动一致 ⇒ 零新增不一致风险。"**
首行缩进是更地道的中文排版做法，`TextStyle` 也确实有 `textIndent`，而且它在 `\n` 连接的整页上
**逐段生效**（这条现象是真的，已复现）。

### 2.2 实测 Y：生产尺度下 14 页里 12 页溢出

加上 `textIndent` 后既有 11 条用例**当场红 2 条**：

```
renderedPageHasExactlyThePaginatedLineCount FAILED
  viewport=180.0x173.0 page=1 渲染行数与分页行数不一致；rendered=句一 expected:<1> but was:<2>
renderedLinesMatchTheLineBoxSlices          FAILED
  expected:<3> but was:<4>
```

按生产量级（正文区 900px 宽 / 字号 24px / 行距 1.8 ⇒ 行高 44px / 视口高 600px）拿一整段长文实测：

```
lineHeightPx=44.0 pages=14
page0  startChar=0     分页 13 行  渲染 13 行  渲染高 572  视口 600  溢出=false   ← 块首，两边一致
page1  startChar=477   分页 13 行  渲染 14 行  渲染高 616  视口 600  溢出=true
page2  startChar=955   分页 13 行  渲染 14 行  渲染高 616  视口 600  溢出=true
…（page1…page12 全部如此）…
page13 startChar=6218  分页  5 行  渲染  5 行  渲染高 220  视口 600  溢出=false   ← 末页有余量
不一致页数 = 12 / 14
```

**机理（这是要带走的那句话）**：缩进的语义锚定在"每个硬断行段的首行"，而两边**测量对象的粒度不同**——

- `ComposeLineBreaker.breakLines` 量的是**整块**：缩进只落在块的第 0 行，块内后续折行是续行、不缩进；
- `renderPage` 量的是**页内片段**：跨页续排的片段在渲染眼里是段首，**又被缩进一次**。

于是"分页认为是续行（能放 N 字）"的那一行，渲染按缩进排（只能放 N−2 字），断点整体前移、多挤出一行
⇒ 页底溢出。**只有块首那一页和有余量的末页是对的，而长章节里绝大多数页都是跨页续排 ⇒ 这是常规路径，
不是边缘情形。**

> **一个配套的 fixture 教训**：第一次用 40 段重复文本试的时候只有 2 页、末页有余量，
> **测不出问题**（不一致页数 = 0/2）。是把 fixture 加长到 14 页、让中间页排满之后才暴露。
> **fixture 不够满，溢出断言就走不到。**

### 2.3 第二条**独立成立**的理由：它分不清"块边界的 `\n`"和"段内的 `\n`"

缩进按硬断行段生效，所以**块内换行之后那一行也会被缩进**（实测 480px 宽 / 48px 字：无缩进每行 10 字，
加 2 字缩进后 `\n` 之后那一行同样只剩 8 字）。而 `Block.text` 的段内 `\n` 来自"用空行分段、但段落内部
硬换行"的 TXT（`TxtParser.splitParagraphs`），那是**软换行、不是新段落**，缩进它在视觉上就是错的。

**这条比第 1 条更根本：即使有人把粒度问题修好了，这条仍然成立。**

### 2.4 改成 Z：`"\n\n"` 连接块 + 把耦合写进名字的 helper + 可执行的 `require`

上游原本**排除**过的 `"\n\n"` 方案实测**可行**：900px / 24px / 30 段落，
**9/9 页逐像素相等**（预留 == 实绘 == 572px，含每页 4 段的多块页面），且**没有跨页续排问题**
——它只涉及块边界，而块边界是 `renderPage` 精确知道的。

- `renderPage` 把每个块边界画成**恰好一个空行**：`"\n\n"` 里第一个 `\n` 结束上一段末行、
  第二个 `\n` 自成一个空行。**那个空行就是段间距的实体。**
- **页首不加**，与 `Paginator` 里 `if (current.isNotEmpty())` 才累加段间距一一对应：
  两边都是"块段数 − 1"份。
- 于是产生一条隐式耦合：`paragraphSpacingPx` 必须**恰好等于一个行高**。
  偏小（含 `0f`）⇒ 实绘 > 预留 ⇒ **页底溢出**；偏大 ⇒ 白扔空白。**两者本身都不报错。**

**耦合被写进了函数名**：`ComposeLineBreaker.withBlankLineParagraphSpacing(typography)` ——
`typography.copy(paragraphSpacingPx = lineHeightPx(typography))`。它**依赖实测行高**，所以换字号/行距/字体后
**必须重新调用**，不能缓存一份 `Typography` 再改字号。哨兵：`blankLineParagraphSpacingEqualsMeasuredLineHeight`
（这是它**唯一**的独立哨兵，见 §7 关于 MUT-O/P 的连带检出说明）。

**`require` 才是护栏，helper 不是。** helper 早先的 KDoc 声称"想绕过它就必须自己写
`copy(paragraphSpacingPx = …)`，那是一个能被 code review 看见的动作"——**那句是错的**：
`Typography` 是 `book-core` 里 4 个参数全公开、无默认值的普通 data class，绕过 helper 的自然写法
不是 `copy` 而是**直接调主构造函数**，比走 helper 还少打字：

```kotlin
// ⚠️ 反例：不报错，每页页底静默溢出（900×600 那一配置实测 7/7 页各溢出 148px）
val typography = Typography(24f, 1.8f, 0f, "system")
```

而 `0f` 恰恰是最有吸引力的字面量——它是**仓库里所有现存 `Typography(...)` 字面量用的值**，
连 helper 自己 KDoc 的示例都写着它。所以护栏必须可执行：

```kotlin
require(abs(actual - expected) < SPACING_TOLERANCE_PX)   // SPACING_TOLERANCE_PX = 0.5f
```

它**承重的是"整体性误用"**：`paragraphSpacingPx` 停在 `0f` 时差一整个行高（实测 44~87px），
0.5px 的容差以巨大余量抓得住。哨兵 MUT-Q（整条删掉）、MUT-R（容差放宽到 100px）各自唯一打红
`renderPageRejectsSpacingThatIsNotOneLineHeight`。

**溢出多少随视口/字号/块长而变，不要记成一个固定数**：900×600 那一配置实测均匀 148px/页，
复审在它自己的配置上量到 176px/页 与末页 132px。方向一致、数值不同——早先写过的 "130~180px" 是
围着 3 个样本取整、没有推导依据。

### 2.5 ⚠️ `SPACING_TOLERANCE_PX` 的强度：**那个 0.6px 是被否认的数字，不要拿它当下界**

**必须记住这一条**，因为它已经被写错过四次（同一文件里的一族措辞，`de389cd` 清掉的是**第四处**）。

曾写过："最小的真实错配是算术值 vs 实测值，实测差 0.6px，大于容差，所以任何错配都会被拦下。"
**那是把一个巧合当成了普适事实。** 行高是**向上取整到整像素**的，所以"算术值 vs 实测值"的差在
`[0, 1)` 上大致均匀分布，**约半数排版参数低于 0.5、会被放行**：

```
48 × 1.8  → 算术 86.4  / 实测 87.0 / 差 0.60 → 拦下（这就是那个巧合）
48 × 1.81 → 算术 86.88 / 实测 87.0 / 差 0.12 → **放行**
40 × 1.52 → 差 0.20                          → **放行**
```

放行的后果是每个块边界差零点几像素，视觉上可忽略，因此**接受**。
所以正确说法是"**绕过 helper** 会在开发期崩"，**不是**"任何违约都会崩"。

两个配套细节：

- **为什么不收紧到 0.05**：今天并没有浮点噪声要吸收——helper 是同一个 `Float` 原样 `copy`，
  正确路径上 `abs(actual - expected)` 恒为 `0.0f`。收紧只会打红测试里那个故意的 `+0.4f` 探针。
  这 0.5px 是**留给将来**的（`Typography` 经持久化往返或 dp↔px 换算传进来时会出现今天不存在的尾差）
  ——**是前瞻余量，不是对当前事实的断言**。
- **测试里那个 `-0.6f` 对应的是 `48×1.8`**（用例默认值，实测 87.0 / 算术 86.4）。
  `24×1.8` 是另一档（44.0 / 43.2，差 **0.80**），不要混。

### 2.6 `renderPage` 为什么是 `ComposeLineBreaker` 的**扩展函数**

那道 `require` 需要 `lineHeightPx()`，也就是**实测**行高而不是算术值（§1.1）。所以它必须能拿到一个
`ComposeLineBreaker` 接收者。做成扩展函数而不是搬进类体，是为了**不让 `ComposeLineBreaker` 的类体
与公开表面积再长大一圈**（它已承载样式 / 行高 / 缓存三件事）；调用点与成员方法完全一致：
`breaker.renderPage(page, blocks, typography)`。

⚠️ 早先这条理由写的是"为了保留本文件与 `segmentText` 的私有性"——`segmentText` 现在是 `internal`
（为了给那层 clamp 补可执行哨兵），**那半句已不成立、已去掉**。

### 2.7 由 `"\n\n"` 派生的三条已知边界（M3 做划线/选区必读）

> **选区几何本身已经实测，见 §9**（`getOffsetForPosition` / `getPathForRange`，21 条 instrumented）。
> 本节三条是"注入分隔符带来的偏移账"，§9 是"两个 API 在这个偏移账上的实际行为"，**成对读**。

1. **偏移映射不是简单相加。** 设本页块片段依次为 `s0, s1, …`（已按下面第 3 条去掉行尾 `\n`），
   则 `si` 的第一个字符在返回值中的偏移是 `Σ(j<i) (sj.length + 2)` ——`+2` 是那个 `"\n\n"` 连接符。
   反向映射注意两件事：连接符的两个字符在块里**都不存在**（渲染层加的），而被去掉的那个行尾 `\n`
   在块里**真实存在**、占一个锚点字符位却不在渲染文本里。
2. **段首缩进表达不出来**（§2.2–2.3），段间距只能表达"整整一个行高"这一档。
   真要做首行缩进，得把片段再按硬断行切块、逐块套 `ParagraphStyle` 并按"是否紧跟 `\n`"决定缩进，
   同时先验证"空 `ParagraphStyle` 区间也产出一行"（孤立空行片段会退化成空区间）。**那是一次真正的重构。**
3. **每个片段末尾若有一个 `\n`，`renderPage` 去掉它** ——这不是美化，是**保持行数一致**：
   `StaticLayout` 对以 `\n` 结尾的文本会多产出一个零长度末行，而 `Paginator` 明确跳过零长度行
   （`if (end <= lineStart) continue`）。
   **去掉一个而不是全部**：片段 `"甲\n\n"` 分页时是 2 行（`"甲\n"` 与 `"\n"`），去掉末尾一个得 `"甲\n"`，
   渲染仍是 2 行（"甲" + 一个空行），与分页一致；全部去掉只剩 1 行、空行没了。
   这一步与 `"\n\n"` 连接符**都是承重的**（MUT-F / MUT-G1 / MUT-G2，见 §7）。

### 2.8 `segmentText` 的两次 `coerceIn` 是**别处论证的唯一落点**（成对读）

依赖方向是单向的：

- `ComposeLineBreaker.breakLines` 刻意**不 clamp** 平台返回的 `ends`（clamp 会把"平台给了越界值"
  这种真问题压成"内容被静默丢一段"），它的 KDoc 把"越界不会导致崩溃"这件事**外包给** `segmentText`；
- `Paginator` 也不校验，会把越界 `end` 原样封进 `LineBox`（`PaginatorTest` 的
  `a line breaker that returns out of bounds ends produces out of bounds line boxes` 钉住，纯 JVM）；
- 于是越界值一路走到 `segmentText` 的 `substring`，**只有这里挡得住**。

⚠️ **那层 clamp 早先自称"没有哨兵、删掉 16 条全绿、防的是将来"** ——它字面上邀请后来者删掉那几行，
而上游那条论证正压在它身上。按字面提示删掉的症状是阅读页 `StringIndexOutOfBoundsException`，
**而两种写法测试都全绿**。加固轮补上了纯 JVM 哨兵：`segmentText` 从 `private` 改成 `internal`
（`renderPage` 需要真实 `TextMeasurer + Density`，纯 JVM 构造不出来），新建
`:book-android/src/test`（**该模块此前完全没有 JVM 单测源集**，这正是"红集合恰好是空的"的结构性成因），
`PageRendererSegmentTest` 5 条覆盖越界 end / 负 start / 逆序区间，**且断结果是确定值**，不是"只要不抛就行"。

**仍如实记着的部分**：真实链路上越界不会发生，所以那 16 条 androidTest 确实抓不到它。
这层 clamp 防的是"某个 `LineBox` 来源不再守契约"，而那个来源现在包括**测试替身**与 M2 的新格式。

**不变式两端的证据强度不同，别记成一样**：不越界那端现在有哨兵；而"`ends` 末尾补 `text.length`"
那端**仍然没有哨兵**（MUT-H 删掉它 16 条全绿；`lastEndEqualsTextLengthAndAllEndsAreInBounds`
验的是**平台行为**，不是那行代码）。

### 2.9 `textStyle` 的 `copy` 白名单

**只有不改变字形推进宽度（advance）的字段可以 `copy`**，实际上就是颜色一类：
`color`、`background`、`textDecoration`、`shadow`。生产里唯一在用的是
`breaker.textStyle(typography).copy(color = paper.ink)`。

**以下字段一律不许 `copy`，改了就等于改了断行、当前分页立即失效、必须重新分页**：
`fontSize`、`lineHeight`、`lineHeightStyle`、`platformStyle`、`lineBreak`，
**以及 `fontWeight` 与 `fontFamily`** ——后两个特别容易被误认为"只是外观"，它们换的是字形，
每个字的推进宽度随之变化，与改 `fontSize` 同类。

**`textIndent` 比上面更危险**：它不只是"改了要重新分页"，而是**加上它就系统性不一致、重新分页也救不回来**（§2.2）。

**换字体的正确路径当前不存在。** `ComposeLineBreaker` **从不设置 `fontFamily`**，实际字体完全由
`measurer` 的默认 `FontFamily.Resolver` 决定（生产即 `LocalFontFamilyResolver`）；
`Typography.fontFamilyId` **只是分页缓存与行高缓存的 key**，本类不解析它。
所以调用方**不能**靠 `copy(fontFamily = …)` 换字体（那会让渲染与分页分叉）。真要支持，
得由 `ComposeLineBreaker` 接收一个 `FontFamily` 并同时写进 `textStyle` 与缓存 key，
届时 `fontFamilyId` 才会从"标签"变成"真正的选择器"。

---

## 3. `:app` UI 层的接口设计判据与契约

### 3.1 判据（本层最可迁移的一条）

> **判据是「错误能否在编译期或构造上被排除」，而不是「文档写清楚了没有」。**

这条是加固轮 H-1 的选型依据，也已由本仓库两次独立裁定支撑：
**"仅靠散文的护栏不算护栏"**（`Typography` 的 helper 因此被要求改成可执行 `require`，见 §2.4）。

配套的第二条：**如果确实无法用可执行断言表达，就如实接受并在 KDoc 标注「哨兵状态：无」，
不要伪装成已有防线。**（`flushScope` 的作用域层级、`PageSurface` 的派生形态都是这一类。）

### 3.2 H-1：删掉 `ReaderScreen` 的 `blocks` 参数（**这是设计论证，不是缺陷修复**）

**问题形状**：`ReaderScreen` 曾有一个 `blocks: List<Block>` 参数（`AppRoot` 从 `OpenBook.book.blocks`
传入），而页面来自 `vm` 私有的 `parsed.blocks`。`LineBox.blockIndex` **只在产出它的那份块流里有意义**，
两份不一致时 `renderPage` 会**静默取到别的块的文本**（长度够时）或整段不画（取到 `null` 时）——
不抛、不报错，那道 `require` 只管段间距。两份列表之间**没有任何类型层面的绑定**。

**修法**：删参数，改由 `ReaderViewModel` 暴露 `val blocks: List<Block> get() = parsed.blocks`。
于是 `state.page` 与 `vm.blocks` 必然出自同一个 `parsed`，`ReaderScreen` **手里没有第二份可传**。

**变异对照只能是编译期的**（它要守的东西现在没有运行时表示）：在 `AppRoot` 里加回
`blocks = emptyList()` ⇒ `e: AppRoot.kt: No parameter with name 'blocks' found.`

⚠️ **如实定性：这消除的是潜在隐患，不是在修一个活 bug。** 审查已核实生产路径本来就是自洽的——
`AppNavigator.open` 构造的是 `OpenBook(id, book, readerFactory(book, id))`，
`reader.book` 与 vm 内部的 `parsed` **本来就是同一个对象**。所以不要把它写成"修好了一个错误渲染"。

**为什么没选更强的"把 `Page` 与 blocks 捆成一个新类型"**：捆类型才是最强形态，但要真正消除错误，
那个类型必须**只能由 `Paginator.paginate` 构造**——也就是改 `book-core` 的分页 API 返回值。
而 `Paginator` 的 12 条用例、`renderPage` 的 16 条 androidTest 全压在现签名上，其中 androidTest
当轮**跑不了**。为一个已被更小改动消除的错误去动一条无法验证的路，方向不对。

### 3.3 残余表面积与**推迟的**消除路径（连同它的前置条件）

`PageSurface(page, blocks, …)` 仍是两个独立参数。它**刻意不认识 `ReaderViewModel`**
（instrumented 用例要能手工喂页面），而生产里唯一调用方是 `ReaderScreen`，那里两个实参都取自
同一个 `vm`。**这一层是"单调用方 + 就近取值"，不是类型级消除。**

**更省的消除路径（审查提出，已论证可行）**：`page` 在 `PageSurface` 里只用于两处
（空检查、`breaker.renderPage(page, blocks, typography)`），`blocks` 只用于后者。所以可以把
`renderPage` **上提到 `ReaderScreen`**（它已持有 `state.page`、`vm.blocks`、`breaker`、`aligned`），
`PageSurface` 改收单个 `text: AnnotatedString?` ——可错配的那一对就从签名里彻底消失。

**这不违反** `PageSurface` 的"测量与渲染必须在同一个 composable"不变量：那条论证针对的是
`padX` / `textWidthPx` 必须同源（§3.5），而 `renderPage` **不接受宽度参数**。

**裁决：推迟。前置条件是那 16 条 instrumented 先绿过一次。** 理由：它会改到
`ReaderSurfaceInstrumentedTest` 的组合处，而签名变更背后必须有真实的红/绿信号。
—— **这是一条待办，前置条件不满足不要动手。**

### 3.4 `flushScope`：必填参数只能防"忘了传"，**防不住"传错层"**

签名里 `flushScope: CoroutineScope` **没有默认值**，所以"忘了接线"是编译错误。
**但真正的失败模式不是忘了传，是传错了层，而那一路是静默的。**

- **判据是「在哪一层 `remember`」**，不是"是不是 `rememberCoroutineScope()`"：
  在 `AppRoot`（阅读器分支之外、始终留在组合中）取的生命周期是够的；在阅读器分支内部取的就不够。
- **填错的后果没有任何信号**：`launch(start = CoroutineStart.UNDISPATCHED)` 在**已取消**的作用域上
  **一行都不执行**（不是"延迟执行"、不是抛异常），连日志都没有。
- **这条护栏是散文，没有可执行断言**，且这是**明知接受**的：作用域生命周期在这个边界上无法用断言
  表达（`onDispose` 运行时作用域可能刚好还没被取消，检查会漏；已取消时检查本身也在一个不执行的
  协程体内）。**真正的保障是主机制**（`AppNavigator.back()` 的 flush + `gate` 串行化，它有哨兵）。
- **★ 设备侧也试过，同样做不出来（Task 12 实测，这条是否证，不是"还没试"）。**
  `AppRootWiringInstrumentedTest` 起初就是冲着这条写的。变异：把 `rememberCoroutineScope()` 从
  `AppRoot` 顶层挪进阅读器分支内部（`Column` 之前）。结果 **五条全绿，未红**，两种假 DAO 都是：
  - DAO 一路不挂起时，`CoroutineStart.UNDISPATCHED` 让整个 `flush` 在 `onDispose` 内**同步跑完**，
    作用域有没有被取消根本没机会生效；
  - 把 DAO 改成写入前 `delay(50)` **真挂起**一次之后，**仍然全绿**——挂起点之后的恢复跑在了作用域
    取消生效之前。

  ⇒ **"`flushScope` 位置无可执行断言"这条判定在 instrumented 侧也没被绕过去。**
  这加强了上面那条"散文护栏、明知接受"，而不是削弱它：现在它是**两个层级都试过**之后的结论。
  那条测试已改名为 `leavingTheReaderPersistsThePendingAnchor`（它真正守的是"离开阅读器确实落盘"），
  否证过程写进了它的 KDoc。谁要再试，**请先让它在那个变异下变红，再改名字。**

**`UNDISPATCHED` 为什么承重**：它让协程体在 `onDispose` 内**同步**执行到第一个真正的挂起点，
于是 `ProgressRepository.flush` 在锁内取待写值快照这一步发生在 `onDispose` 返回**之前**
（已核对 kotlinx 1.9.0 源码：`withLock` 是 `suspend inline`，`lock` 在未占用时走 `tryLock` 快路径、
不挂起）。**残余窗口**：此刻恰有另一次 flush 持锁时 `withLock` 会真的挂起，快照晚于 `onDispose` 返回，
新书的 record 若抢在前面，上一本的位置仍会丢。

**离开阅读器为什么必须显式 flush**：阅读器与书架是**同一个 Activity 里的 Compose 分支切换**，
返回书架**不触发 `ON_PAUSE`**，而定时 flush 的 `LaunchedEffect` 会随阅读器一起被取消。
（`ProgressRepository` 待写值只有一格、不按 bookId 分桶 ⇒ 随后打开另一本书的 record 会把上一本冲掉。
仓库层契约由另一份文档负责，这里只记 UI 侧的义务。）

**定时 flush 归 `AppRoot`，且循环体必须 `runCatching`**：`flush` 按契约故意不吞异常，裸写
`while (true) { delay(10_000); vm.flush() }` 会因**一次**瞬时数据库故障让循环**永久停摆**并向上传播，
此后"待写值保留、下一次 flush 仍能落盘"这条性质就**没有"下一次"可依**。
`ReaderScreen` 早先自带一份 15s 定时器，那是越界且会与 `AppRoot` 那份**同时跑两份**，已删除。

### 3.5 `PageSurface`：整数 px 全程，以及 `pageTextArea` 唯一承重的性质

**调用方契约（`ComposeLineBreaker` 第 2 条）**：传给 `breakLines` 的 `maxWidthPx` 与传给 `BasicText`
的宽度约束**必须是同一个整数**。`safeMaxWidth` 对宽度做的是 `toInt()` **截断**，所以分页在 `floor(w)`
上断行；渲染若拿到未截断的 `w`，两边断点错位——**不溢出、不报错，但逐行文本与 `LineBox` 切片对不上，
锚点与选区随之错**。生产里 `onSizeChanged` 减掉 dp padding 后几乎必然是非整数，所以调用方应
**先取整再分叉**给两边。（`nonIntegerViewportWidthTruncatesConsistently` 钉住截断口径；
MUT-N「截断改四舍五入」唯一打红它。）

`PageSurface` 用**整数 px 全程**避开这件事，一步不经过 `Dp`：

1. `onSizeChanged` 给出的 `IntSize` 本身就是整数 px；
2. 内边距用 `Dp.roundToPx()` 换成 `Int`，不是 `toPx()` 的 `Float`；
3. `textWidthPx = size.width - 2 * padX` 因此是 `Int`，交给 `Paginator` 的是
   `Viewport(textWidthPx.toFloat(), …)` ——小整数在 `Float` 上精确可表示，所以那次 `toInt()` 截断
   是恒等变换；
4. 渲染侧直接把 `Constraints(maxWidth = textWidthPx)` 交给 `BasicText`，与断行器收到的整数**逐位相同**。

哨兵 `paginationWidthEqualsTheWidthBasicTextReceives` 在 density 2.625 上钉住，**分辨力到 1 个像素**
（变异 W1：渲染宽 −1px ⇒ `expected:<2308> but was:<2307>`）。

**`Modifier.width(dp)` 这条路没走，但"它会错"是未证实的说法。** 早先写的"px→dp→px 往返凑巧相等
而非保证相等"已被推翻：那条往返的误差约 `1e-4` px，远低于 `roundToPx` 的 0.5 取整阈值，
**它实际上也会给出同一个 Int**。不走它的真实理由只是"少一次不必要的单位换算"。

**`pageTextArea` 唯一承重的性质是「不给高度上限」，不是宽度收敛。**

> **曾写过 X**："不能用 `Modifier.padding(dp)`，它会在约束上再减一次 dp，又回到 px→dp→px 往返。"
> **实测 Y**：原地换成 `Modifier.padding(horizontal = …, vertical = …)`，density 2.625 上重跑得
> `w=1323 cw=1323 lines=16/16 rh=704 taps=1/1` ——**逐位相同**。原因是 `Modifier.padding` 内部做的
> 就是 `start.roundToPx() + end.roundToPx()`，与 `padX` 是**同一次 `roundToPx()`**，不存在任何往返。
> 变异 W2 独立复现：换成 `padding(dp)` ⇒ 全绿（含逐位比宽那条）。
> **所以 Z**：宽度收敛 `padding` 也做得到，`pageTextArea` 在这一点上不承重；**承重的只有
> "不给高度上限"** ——分页已保证一页装得下，渲染这边只要如实排出来；一旦溢出，那是分页与渲染分叉的
> 信号，**必须看得见**。`Modifier.padding(dp)` 会把 `maxHeight` 收成有界值，溢出被静默截断。
> 这条从推断升级为实测的实验是 **W4**：`padding(dp)` + 分页视口高 ×1.12（12% 溢出）⇒ **全绿**，
> 12% 的页底溢出**完全不被发现**；对照 D1（同样 12% 溢出但用 `pageTextArea`）⇒ **红**。

**`page` 为什么可空、以及那个"死锁"因果是假的。**
真实理由：**内边距的 px 值是两边共用的那个数** ——`textWidthPx = size.width - 2 * padX`，
而 `BasicText` 拿到的约束也必须是同一个 `textWidthPx`；测量在一个 composable、内边距在另一个
composable 里各写一份 dp 常量，就是同一个数被算两次。
❌ **假因果（曾被转述给用户）**："`page` 非空 + 只在有页面时组合 ⇒ 首帧没有容器 ⇒ 永远分不出页 ⇒
白屏死锁"。抽象上那是一个**条件句**：只要被测量的容器无条件组合、只有内容是条件的，就没有问题。
设备实测简报 Step 4 的确切形状（外层 `Box` 无条件 + `state.page?.let { PageSurface(...) }`）：
首帧即报出 `callbacks=2 w=1200 h=800 page-was-produced=true`。
**结论（`page: Page?` 该可空）仍成立，但不要把功劳记在防死锁上。**
（真正的"死锁形状"是变异 A1：只有 `page != null` 才报视口 ⇒ 5 条变红，含两条 `ComposeTimeoutException`。）

**存容器原始尺寸而不是缓存派生宽 —— 本形态哨兵状态：无。** 这段理由被改过三次，前两版都是假因果：

- ❌ **v1**："density 变化而容器像素尺寸不变时 `onSizeChanged` 不会重新触发。" ——**假，已独立复现证伪**：
  容器原始尺寸 2560×1440 一次未变，回调却随 `padX` 每次变化被重调（4 档实测
  `padX=126/derivedW=2308 → 130/2300 → 144/2272 → 126/2308`）。成因是那个 lambda 捕获了 `padX`，
  density 变化使 modifier 节点更新。
- ❌ **v2（照抄复审）**："真正的缺陷是**一帧偏斜**——`onSizeChanged` 跑在 layout 阶段、子节点测量之后，
  上报新面积那一帧 `BasicText` 还按上一次组合的宽测量。" ——**实现者复现不出来**：同一退回形态下
  instrumented 全绿，配对探针显示**任何一次派生之后的每一次测量都用的是新宽**
  （`derivedW=2308 → measure 2308, 2308` / `2300 → 2300, 2300` / `2272 → 2272, 2272`）。
  差异成因是**推断、未进一步实验**：instrumented 用例在 `breaker` 重建时把页面置回 null，
  那一帧正文根本没被组合，携带旧宽的那次测量不存在；跨 density 保留页面的调用方才会暴露它。
  §10.1 引用的 `REPORTLOG = [2308, 2300]` 与 "(B) 变红 2/2" **全部是复审的数据，不是实现者的**。
- ✅ **本形态保留的真实理由：构造性不变式，不是实测差异。** `padX` 与 `textWidthPx` 同属一次组合的
  产物，所以"分页器与 `BasicText` 拿到不同宽"**按构造不可能**发生，无论调用方拿它的页面怎么办。
  **哨兵状态：无** ——退回缓存形态全绿，本仓库**没有**任何用例能区分两种写法。**改这两行不要指望测试会响。**

（这三版并列的处置方式值得照抄，见 `verification-methodology.md` §4：**弱而真优于强而假**。）

**热区**：左右各 `TapZoneFraction = 0.25f` 宽的竖带，中间留给将来的划线/选区。
`pointerInput(Unit)` 的 key 能是 `Unit` 是因为 `onPrev`/`onNext` 经 `rememberUpdatedState` 读最新值
——它们是方法引用，每次重组都是新实例，直接当 key 会让手势检测每帧重启。
哨兵 `tapZonesFireOnceOnEachSideAndNeverInTheMiddle`（变异 E1：25% → 5% ⇒ 唯一变红）。

### 3.6 重排的触发路径：视口**与**排版都要能触发；以及**仍存在的一帧分叉**

`vm.onLayoutChanged` **不能**只挂在 `PageSurface` 的 `onTextAreaChanged` 上。那样接线时改字号只会让
`aligned` 与 `BasicText` 的样式立刻更新，而 `vm` 手里还是**旧分页**——而且 `renderPage` 的 `require`
**仍然通过**（`aligned` 自身是自洽的），于是**静默分叉**：按旧字号切出来的 `LineBox` 用新字号渲染，
页底溢出且逐行文本与切片错位。

正确形态：把最近一次视口存进 state，由 `LaunchedEffect(vm, paginator, aligned, area)` 统一驱动
——**视口变、排版变、断行器实例变**都会重新走一遍分页，位置由锚点保住。
哨兵 `changingTypographyRepaginatesThroughTheScreen`（变异 I1：退回"只挂在 `onTextAreaChanged` 上"
⇒ `字号翻倍后页数必须变多…：3 -> 3`）。

**断行器实例的生命周期也是承重的**：`remember(measurer, density) { ComposeLineBreaker(...) }`
——它内部按 `Typography` 缓存**实测**行高，靠"measurer / density 变化必然要求新建实例"保证缓存不过期。
少写一个 key 就等于让缓存跨 density 变化存活，行高静默用错。

**⚠️ 但仍有一帧分叉，这是设计使然，不是"没有分叉"。** 上面修掉的是**永久**分叉；修好之后仍剩**一帧**：
`LaunchedEffect` 跑在**组合之后**，所以改字号那一帧 `BasicText` 已用新样式渲染，而 `state.page`
还是按**旧** typography 分出来的页。后果与自愈：不崩（`renderPage` 的 `substring` 有 clamp，见 §2.8），
下一帧重排后自我纠正，视觉上是一帧的行数偏差。
要彻底消除，得把分页搬到**组合阶段**（在组合里同步算出当前 typography 对应的页面，而不是经由效应
回写 ViewModel），那会把分页耗时挪进组合、并要求 `ReaderViewModel` 交出"当前页由谁计算"的所有权。
**本轮不做。** M1 没有改字号入口、走不到，留作 M2。

### 3.7 `ReaderViewModel` 的线程约束：**主线程限定，本类不做任何同步**

`anchor` / `pages` / `chapterIndex` / `restored` 都是普通 `var`，没有 `@Volatile`、没有锁、没有并发容器。
当前接线下两个写入源（`LaunchedEffect { restore() }` 与布局回调驱动的 `onLayoutChanged`）**都在 Main 上**，
翻页回调来自手势，所以事实上是单线程的。

**把分页挪到后台协程（"换字号时不卡主线程"是很自然的动机）就会破坏这一点**：`Paginator.paginate`
本身是纯函数、可以换线程，**但跑完之后写回这四个字段必须回到 Main**。
同模块的 `ComposeLineBreaker` 为此专门用了 `ConcurrentHashMap` 并写进 KDoc；本类没有那层保护。
`state` 是 `MutableStateFlow`、它自己线程安全，**但那不覆盖上面四个字段** ——别被它误导。

### 3.8 `AppRoot` / `DevShelfScreen` 的两条 UI 侧契约

1. **阅读器分支的那个 `Column` 必须自己画底色，`fillMaxSize()` 承重。**
   顶栏那个 `Row` 早先**没有**画背景，露出的是**窗口容器自己的** `Material.Regular`
   （`AndroidManifest` 里 `pico.spatial.windowcontainer.materialbackground = 1`）——那就是真机截图里
   "顶栏是灰的"的成因：**不是我们画了灰色，而是我们什么都没画**。底色要铺满整块面板，
   容器的圆角裁剪才有东西可裁。**不要自己 `clip(RoundedCornerShape(r))`**（§4）。
   书架页至今仍是"整块灰、四角圆"的样子，那里是自洽的，所以没动它。
2. **`DevShelfScreen` 按扩展名筛 `.txt`，与 `BookParser.sniff` 明说"不看扩展名"是有意的分工，不是漏洞
   ——但分工必须写下来，否则会各自漂移。**
   本函数的筛选只决定"列出哪些候选"（目录里还有 Room 的 `.db` 之类），代价是"扩展名是错的真书"
   （`三国演义.dat`）在 M1 里**看不见**、只能先改名；"这是不是一本书"的判定归 `sniff`，
   它在 `AppNavigator.open` 里、`parse` 之前跑。
   （Task 6 就发生过 `sniff` 单方面撤销 `CharsetDetector` 编码支持的事故，形状同源。）

### 3.9 `AppNavigator`：导航层四条 UI 相关的契约

（落盘时序与仓库内部机制归持久化文档，这里只记导航/UI 侧的判断依据。）

1. **`open` 第 ② 步三件事的顺序承重：`sniff`（4096 字节）→ `parse`（含 32MiB 守卫）→ `bookIdOf`（全量 SHA-256）。**
   `sniff` 在 `parse` 之前，否则"这不是文本文件"根本没人报（`parse` 在非文本输入上**抛不出来**）；
   `bookIdOf` 在 `parse` 之后，否则一个 33MiB 的文件要白算一次全量哈希才报"文件太大"。
2. **`sniff` 的 `false` 不能直接翻译成"格式不支持"** ——它有三个互不相关的成因（不是普通文件、
   零字节、内容不像文本），一个 `Boolean` 携带不了"为什么"。所以拒收之后过一次 `whyItCannotBeOpened`
   分出 `BookFileMissingException` / `EmptyBookFileException` / `UnsupportedBookFormatException`。
   **分类故意放在 `sniff` 之后而不是之前**（先写后撤）：放在之前就成了**复制 `sniff` 的前置条件**
   ——`sniff` 哪天改了第一行，那道前置闸就静默过期，**那正是本条要修的形状**；而且会让 `open` 在成功
   路径上也去碰文件系统，实测把 `AppNavigatorTest` 那 6 条刻意不碰磁盘的时序用例**全部打红**。
3. **每个分类分支都重新求值一个关于文件的独立事实**，成立才用，所以即使 `sniff` 判据将来改了，
   它也**说不出假话** ——最坏退化是某个新的"非内容"拒收原因落到 `else` 分支、被说成"内容不像文字"，
   即**不够具体**而不是**说错**。残余耦合只在 `else` 分支，**编译期排除不了**（要排除只能把 `sniff`
   改成三态返回，动 `book-core` 公开契约，不值），故用哨兵
   `the sniff gate cannot tell these three apart - hence open classifies first` 钉成可执行文档。
   **谁将来给 `sniff` 加第四个"非内容"拒收原因，请同时在那条用例里补一行、在这里补一个分支。**
4. **⚠️ `open` 失败会丢掉当前已打开的那本书（今天无害，M2 会变成回归）。**
   第 ② 步之前就已经把状态设成了 `AppState(opening = …)`，所以失败时落到的是 `AppState(error = …)`、
   `reader == null`——用户不是"留在刚才那本书上"，而是被送回书架。**今天走不到**：`open` 的唯一调用点
   在 `AppRoot` 的 `state.reader == null` 分支里，进来时 `reader` 本来就是 null。
   **但 M2 一加"阅读中直接跳到另一本"，它立刻变成一条真实的回归**——那正是 `open` 第 ① 步那次
   预 flush 预留的场景（`persistence-and-build.md` §3.2 的硬性调用规则），两处前瞻性注释必须一起读。
   **`4cd0021` 只把它记进 KDoc、不改**：`AppState` 的三个字段互斥，表达不了"停在阅读页上同时显示
   一条打开失败"，所以"保住旧书"要先动状态形状。谁将来加那个入口，请同时决定失败语义
   （保住 `reader`，还是明确接受退回书架）。**哨兵状态：无**（这是一条设计论证 + 前瞻记录）。

> **交叉参照**：`book-core-contracts.md` §5.1 曾把"`false` ⇒ 单一 `UnsupportedBookFormatException`"
> 写成硬性调用方契约——那正是 `de389cd` 修掉的 bug 的原样。**已更正**，两处现在说同一件事。
> 若你在别处（旧报告、旧 commit message）看到"直接抛 `UnsupportedBookFormatException`"的措辞，
> 以本节与 §5.1 为准。
>
> 另注：错误分类还有**第二个投放点**在 `parse` **之后**（`4cd0021` 落地）——"非零字节但只含空白"
> 的文件 `sniff` 会放行，却解成 0 块、开成一张无解释的白页；那一类的判据是
> `if (book.blocks.isEmpty()) throw BlankBookFileException(file.name)`，**不在 `sniff` 侧**。
> 于是上面第 ① 条的顺序变成**四件事**：`sniff` → `parse` → **空内容判据** → `bookIdOf`。
> 判据夹在 `parse` 与 `bookIdOf` 之间是有意的：这样它顺带继承"被拒收的文件不白算一次全量
> SHA-256"这条性质，哨兵因此能多断一条 `hashedFiles` 为空。类名、文案、以及"为什么不复用
> `EmptyBookFileException`"见 `book-core-contracts.md` §5.1 的两投放点表。

### 3.10 两条"内容退化"路径（`4cd0021`）：0 块的书，与全书都排不出内容

这两条形状相同、层次不同：一条在**导航层**被拦下，一条在**状态机**里必须活着走完。

**(a) 0 块的书不再进阅读页。** `TxtParser.splitParagraphs` 滤掉空白段落，于是只含空白字符的 `.txt`
（例如 `"\n\n   \t\n\n"`，8 字节）解出来是一本 **0 块 0 章**的书，此前一路开进阅读页：白页、
chrome 显示 `0/0 · 0%`、点击无反应、**没有任何解释**。判据与类名见 §3.9 的另注。

- 哨兵 **`aWhitespaceOnlyFileIsRejectedInsteadOfOpeningABlankPage`**（走 `realParserNavigator`
  + `tmp.newFile`）。它**先断言夹具前提**——`blank.length() > 0`、`TxtParser().sniff(blank) == true`
  ——也就是把"这个洞本身"写进用例：不是"空文件那道闸漏了"，而是**两个各自正确的判据合起来留了空隙**。
  这个写法值得抄：夹具前提一旦失效（比如将来 `sniff` 改得会拒收空白文件），用例会在**前提断言**上红，
  而不是在结论上静默变成一条重复的空文件用例。
- 变异对照：删掉 `open` 里 `if (book.blocks.isEmpty()) throw BlankBookFileException(file.name)`
  那一行 ⇒ **红 1 条**，消息 `只含空白的文件不得进入阅读页 expected null, but was:<OpenBook@…>`。
- 另一条 **`aBookWithNoBlocksProducesNoPageAndRecordsNothing`** 把 0 块书在 `ReaderViewModel` 里的
  退化行为钉成文档（`page = null`、翻页无动作、**不 record**）。它守的是"闸门在导航层，状态机的兜底
  不能因此腐烂"——那几个分支此前**完全没有"`blocks` 为空"这条进入方式的覆盖**（只有"章内没有可排
  文本"那条）。

**(b) 全书都排不出内容时，`relayout` 仍然要提交它解析到的那一章。** 空章的处理是"先往后找、找不到
再往前找"；两个方向都失败时早先是裸 `return`，于是 `chapterIndex` 与 `pages` 停在上一次的值上，而
`anchor` 已经指向新的 `idx` ——一份"上一章的页列表 + 这一章的锚点"的**错配**状态。
现在改成在该路径上提交 `chapterIndex = idx; pages = fresh; publish()`。

- 哨兵 **`aBookWhereNoChapterCanBeLaidOutStillCommitsTheChapterItResolvedTo`**；变异（换回裸 `return`）
  ⇒ **红 1 条**：`章号必须跟上本次解析到的那一章 expected:<[第二章]> but was:<[]>`。
- ⚠️ **真实症状比审查者描述的轻，结论不变。** 审查者说"下一次 `nextPage()` 会索引那个陈旧列表"，
  **实现者实测更正**：`isDegenerate` 已包含 `pages.isEmpty()`、`currentPageIndex` 对空列表返回 null，
  所以**不会越界崩溃**；而且"两个方向都失败"蕴含**全书没有一个可排文本的块**，因此 M1 里那份
  "上一章的页列表"只可能是**空列表**。**真实症状是"章号/百分比不更新、`publish` 从未发生"
  （UI 停在初始空状态）**——错配是真的，危害小于"索引陈旧列表"。**结论（该修）不变。**
  ⚠️ **`ReaderViewModel` 里那段注释目前还写着审查者的强版本**（"下一次 `nextPage` 会拿它去索引那个
  陈旧列表"）——本轮只动 `docs/`，没改源码。**以本节为准**；谁下次动那段代码，请把注释一并收口
  （这正是 `verification-methodology.md` §4 那条"注释里的因果断言"规则的适用场景：
  结论对、给出的机制过强）。
- **M1 不可达**（非空的书没有空章，见 (a) 的成因），M2 的 EPUB 会重新打开这个场景。
  保留它的理由与当初保留 `coerceAtLeast(0)` 同构：不可达不等于可以写错。
  提交是安全的：`fresh` 退化 ⇒ `currentPageIndex` 返回 null ⇒ `publish` 走"不归一化也不 record、
  只把 page 置空、章名与百分比按 `anchor` 更新"那一支。

---

## 4. 真机视觉反馈推翻的设计决定（保留被推翻的原文）

### 4.1 被推翻的原设计（原文）

> **一静一动**：正文区不透明、无材质、无动效、无边框；所有 chrome 使用 SpatialUI 磨砂材质悬浮。
> 射线离开面板 3 秒后 chrome 整体淡出，射线回归即淡入。
> 正文区**刻意不使用 `backgroundMaterial`**：透出的环境纹理会破坏长文阅读所需的稳定对比度。
>
> ——`docs/superpowers/specs/2026-08-19-inkspace-design.md` §7.2（原文；`0ce5166` 已就地并列更正）

### 4.2 真机上的两个症状与它们各自的根因

| 症状 | 根因 | 是"我们画错了"还是"我们没画"？ |
| --- | --- | --- |
| **底部两个圆角被裁成直角** | `ReaderChrome` 上的 `Modifier.backgroundMaterial()` | 画错了：那一层**逃出**了窗口容器的圆角裁剪 |
| **顶栏颜色不对（是灰的）** | `AppRoot` 阅读器分支的顶栏 `Row` **什么背景都没画**，露出容器自己的 `Material.Regular` | **没画** |

**`backgroundMaterial()` 破坏圆角的机制（实测，不是推测）**：它**不走 Compose 的绘制** ——
SDK（`foundation/material/BackgroundMaterial.kt`）在 `placeWithLayer` 里设
`SpatialGraphicsLayerScope.backgroundMaterial`，由**合成器**按该节点的**矩形边界**渲染一层材质，
**没有 shape 参数**，所以必然逃出容器的圆角裁剪。反过来 `Modifier.background(...)` 是普通 Compose 绘制，
**会**被容器裁圆。

**判别实验**（模拟器 `emulator-5554`，2160×1280 窗口）：把三段配色换成整块同色、**不加任何 clip**，
四角即全部变圆；下角轮廓（y=1506→1538 时左边界 357→393）与上角（y=712→740 时 387→357）**逐点镜像**。

### 4.3 更正后的设计

- **整块阅读面板统一一个颜色** `LocalInkPaper.background`（顶栏 + 正文 + 底栏），顶栏与底栏都不用磨砂材质。
  三段配色（顶栏磨砂灰 / 正文米色 / 底栏磨砂灰）在长文阅读里读作"面板被切成三块"，而不是"chrome 浮起"。
- **chrome 的文字色一并从 `PicoTheme` 的 label 色换成 `paper.ink`** ——`InkPaper` 的 `background` 与 `ink`
  是**成对设计**的，留着 label 色会在 `PaperNight` + 系统亮色主题下变成深字压深底。
- **不自己 `clip(RoundedCornerShape(r))`**：圆角由容器统一给，而系统半径**不可获取**
  （`dumpsys` 里该窗口 `SpaceWindowAttributes.cornerRadius = -1.0`，即"系统默认"；
  `ContainerProperties` 未暴露），硬编码一个 r 只会在系统改半径时留下一圈灰边。
- **仍然跟随系统 `PicoTheme` 的是控件与字体度量**：`Button`（"‹ 书架"药丸）保持原生观感，
  chrome 字号仍取 `PicoTheme.typography`。两套配色分开的原始理由依然成立——正文底色/墨色要能独立于
  系统主题切换（日/夜/护眼）。

**被推翻的那条决定没有静默删掉**，在四处 KDoc（`ReaderChrome` 为主记录、`PageSurface`、`InkPaper`、
`InkTheme`）与 spec §7.2 都标了"已被真机反馈推翻"。

**⚠️ 本节无可执行断言**：把 `backgroundMaterial()` 加回 chrome **不会让任何测试变红**
（视觉修复轮实测：全模块 130 条逻辑用例对"底栏用什么背景"完全不敏感）。
裁决是**接受"无哨兵"，不要求补像素级截图基线**（设备几何/主题一变就失效）；护栏是人工视觉核对 +
已归档参考截图 + 上述五处文字记录。机制层面的记录见 `device-pipeline.md` §5。

**⚠️⚠️ 而且"`backgroundMaterial()` 逃出容器圆角裁剪"这条**因果**本轮（Task 12）未能复验。**
不是没试，是**取不到证据**，原因要写清楚，别当成"已复验"：

- manifest 里只有 `MAIN` / `LAUNCHER`，**没有直接进入阅读页的 intent 通道**，所以起不了一个
  "开机即阅读页"的进程去截图；
- `pico-cli shell input tap` 对空间容器**一个事件都送不到**（`device-pipeline.md` §5），
  所以也没法从书架点进去；
- 测试内持屏截图这条路**在书架上可行**，但一旦切到阅读页，`createComposeRule` 那个
  `ComponentActivity` 的面板就**从空间场景里消失**了，截到的不是它。

⇒ **"整块面板同一色"这个决定仍然建立在一条未复验的因果上。** 目前只有一条**旁证**：生产书架面板
用的是普通 `Modifier.background()`，实测截图**四角全圆**——与"Compose 绘制会被容器裁圆、而合成器
材质层不会"这个机制**一致**，但它证的是前半句，没有直接证到后半句（材质层逃出裁剪）。
要真正复验，需要一个能把阅读页面板送进空间场景的入口（加一个临时 intent 通道，或在头显里人工点进去）。

---

## 5. UI 验收里不可自动化的部分（对本层的含义）

**翻页热区无法用命令行自动点击** ——`pico-cli shell input tap` 对空间容器**一个事件都送不到**
（点击前后两张截图 ImageChops 逐位相同）。设备侧证据与两条可行替代路径（临时 `TEMP-SCREENSHOT-HOOK`
受控对照 / 用户手动在头显里点）见 `device-pipeline.md` §5。

**对 UI 层的含义（这一句必须留下，否则后来者会以为自动化覆盖了它）**：

> `tapZonesFireOnceOnEachSideAndNeverInTheMiddle` 用的是 Compose 测试框架的 `performTouchInput`,
> 它验的是**热区分派逻辑**（左 25% → prev、右 25% → next、中间不响应），
> **不是**真机空间输入链路。真机上"射线点击左侧真的翻页"这件事**只能人工验收**。

同一类"只能在设备上定"的还有：`PaperSepia` / `PaperNight` 两套纸主题**至今无真机截图**
（深色纸上跟随 `PicoTheme` 的"‹ 书架"药丸最可能还需再调一次）；窗口默认尺寸 `1080x640` 与正文字号
`BodyFontSize = 20.dp` 是**校准项、不是禁改项**（spec §7.6 要求真机定，校准结论要写进验收报告）。

---

## 6. 夹具设计规则（本层特有）

两条"绿而空"实例的**数值细节**已在 `verification-methodology.md` §2 第 6、7 条完整记录
（旧夹具 `lines == segments == 11` 让 `2*segments-1` 蒙混过关；只钉相对关系的断言对同向偏移零鉴别力）。
**不在这里重复。** 这里只留由它们提炼出的、写本层夹具时可直接执行的规则：

1. **不要按估算挑夹具尺寸，去查实测的可用宽。** 第一版夹具按"约 1048px 宽、36 字占 2 行"估算，
   而设备实测正文可用宽是 **2308px**（density 2.625 那一档，见 §1.5），36px 字号下**一行放得下 64 字**
   ⇒ 每一块恰好 1 行 ⇒ 断言的两项数值重合。
2. **让长块在任何现实可用宽下都必然折行。** 现夹具长块 240 字 × 36px = **8640px** 的推进宽度，
   任何 ≤ 8640px 的可用宽都会折行，所以 `lines.size` 必然大于 `segments`。短块 30 字保证同一页里
   还混有单行块、段数不退化到 1。
3. **把夹具的数值性质写成用例内的守卫，而不是靠注释。** 现有两句：
   `assertTrue(segments >= 2)` 与 `assertTrue(page.lines.size > segments)` ——设备几何变了就会响，
   而不是静默退化成恒真断言。
4. **fixture 必须"排满"，否则溢出断言走不到**（§2.2 的 40 段 → 2 页那次；以及 D1 变异第一版选 ×1.3
   把整本书排进 1 页，打红的是夹具守卫而不是高度断言）。
5. **性质型断言要把"确实走到了那条路径"也写成断言**：`paginationInvariantsHoldWithTheRealBreaker`
   里的 `assertEquals(18, checkedConfigs)` / `sawMultiBlockPage` / `sawSplitBlock` 就是这个形状。
6. **逐行文本对照必须排在行数断言之前。** 否则行数断言先抛，而它与
   `renderedPageHasExactlyThePaginatedLineCount` 重复 ⇒ 这条用例真正独有的逐行对照**仍然没被走到**
   （这是"修补绿而空的过程中又发现一层"的实例）。配套自检：必须真的比对过 >= 2 条"以 `\n` 结尾的行"。

---

## 7. 变异对照矩阵（只保留真正做过、有测量证据的条目）

### 7.1 `:book-android` androidTest（`ComposeLineBreakerContractTest`，最终一轮 19 变异 × 16 用例，`PICO_6.0(AVD)` 实跑）

| # | 变异 | 红集合 | 判定 |
| --- | --- | --- | --- |
| MUT-A | `getLineEnd(i)` → `getLineEnd(i, visibleEnd = true)` | 6 条，含 `renderedLinesMatchTheLineBoxSlices` 的**逐行文本**断言（`expected:<\n[山重水复疑无]>`） | 承重 |
| MUT-B | `lineHeightPx` 返回算术值 | 5 条，含 `渲染高度 174 超过视口高度`（`viewport=180.0x173.0`）、`87.0` vs `86.399994`、`50.0` vs `49.5` | 承重 |
| MUT-C | 删掉 `lineHeightStyle`（退回 `Trim.Both`） | 4 条，含 `deltas=[69.0, 87.0, 87.0, …]`（**首行**变矮）、`渲染高度 585 > 视口 520` | 承重 |
| MUT-D | 删掉 `platformStyle(includeFontPadding = false)` | **全绿 16/16** | **实测冗余、无哨兵** |
| MUT-E1 | `LineBreak.Simple` → `Paragraph` | **唯一** `renderedLinesMatchTheLineBoxSlices` | 承重（前三轮为绿，新 fixture 后变红） |
| MUT-E2 | 整条 `lineBreak` 删掉 | **全绿 16/16** | 分叉版默认恰好是 `Simple`；"显式写出来"本身无哨兵 |
| MUT-E3 | `Simple` → `Heading` | **全绿 17/17**（复审跑，未复跑） | 断点确实不同，只是差异不被任何用例抓住 |
| MUT-F | 不去掉片段末尾的一个 `\n` | 3 条（`rendered="路。\n"` 那页 1 行变 2 行） | 承重 |
| MUT-G1 | 整条去掉块间连接符 | 3 条（`rendered="块。单"` 那页 2 行变 1 行，两块并进同一行） | 承重 |
| MUT-G2 | `"\n\n"` 退回单个 `\n` | 3 条 | 承重 |
| MUT-H | 删掉 `ends` 末尾补 `text.length` | **全绿 16/16** | 实测冗余、**无哨兵** |
| MUT-I | 删 `safeFontSizePx` 兜底 | `degenerateTypographyDoesNotCrash`：`lineHeight can't be negative (-21.599998)` | 承重 |
| MUT-J | 只删 `lineSpacingMultiplier` 兜底 | 同上用例：`(-24.0)` | 承重（与 MUT-I 是**同一条用例的不同迭代**） |
| MUT-K | 删 `safeMaxWidth` 的宽度 clamp | 同上用例：`maxWidth must be >= than minWidth` | 承重 |
| MUT-L | 删 `renderPage` 的区间 `coerceIn` | **全绿 16/16** | 见 §2.8：**已由 `PageRendererSegmentTest` 补齐纯 JVM 哨兵** |
| MUT-N | `safeMaxWidth` 截断改四舍五入 | **唯一** `nonIntegerViewportWidthTruncatesConsistently` | 承重 |
| MUT-O | helper 变空操作 | 7 条 | 见下方耦合说明 |
| MUT-P | helper 用算术行高 | 7 条 | 同上（`MUT-P` 同时是"为什么要求相等而不是不超过"的证据） |
| MUT-Q | 整条删掉 `require` | **唯一** `renderPageRejectsSpacingThatIsNotOneLineHeight` | 承重 |
| MUT-R | 容差放宽到 100px | **唯一** 同上 | 承重 |

**一条必须如实说明的耦合**：MUT-O/P 各打红 7 条，比加 `require` 之前多 4~5 条。多出来的那几条
**不是**因为它们独立验证了 helper，而是因为它们现在都要
`breaker.renderPage(..., breaker.withBlankLineParagraphSpacing(ty))`，helper 一坏 `require` 就抛。
这是**快速失败带来的连带检出**，是好事，但**别读成"这些用例覆盖了 helper"**——
helper 的独立哨兵只有 `blankLineParagraphSpacingEqualsMeasuredLineHeight` 一条。

### 7.2 `:book-android` JVM 单测（`PageRendererSegmentTest`，加固轮，无设备）

| # | 变异 | 红集合 | 失败形态 |
| --- | --- | --- | --- |
| M1 | 删 `segmentText` 的 `end` clamp | 3 条 | `StringIndexOutOfBoundsException`（**不是**断言不等） |
| M2 | 删 `segmentText` 的 `start` clamp | 2 条 | `Range [-7, 2) out of bounds` / `Cannot coerce value to an empty range: maximum 4 is less than minimum 99` |
| M3 | 在 `Paginator` 里"顺手"加 `end.coerceAtMost(text.length)` | 1 条（`:book-core` 的透传性用例） | `expected:<LineBox(0,0,99)> but was:<LineBox(0,0,8)>` |

> 一条台账不精确值得记：矩阵原文称 M1 三条红全是 `Range [0, 99) out of bounds for length 4`，
> **第三条实际是 `Range [3, 1)`**。类别与症状对，逐字消息不统一。

### 7.3 `:app` instrumented（新夹具，`PICO_6.0(AVD)` 实跑）

| # | 变异 | 红集合（含实测失败消息） |
| --- | --- | --- |
| I1 | `ReaderScreen` 退回"只挂在 `onTextAreaChanged` 上" | **恰好** `changingTypographyRepaginates…`：`字号翻倍后页数必须变多…：3 -> 3` |
| W1 | 渲染宽 −1px | **恰好** (B)：`expected:<2308> but was:<2307>` ← **1 像素**分辨力 |
| W2 | `pageTextArea` → `Modifier.padding(dp)` | **无（全绿）** ← 独立复现"dp 往返"论证是假的 |
| W3 | 渲染宽 −200px | **(B)(C)(D) 三条**：`2308→2108`；`expected:<20> but was:<23>`；`渲染高 1334 不得超过视口高 1230` |
| W4 | `padding(dp)` **+** 分页视口高 ×1.12 | **无（全绿）** ← 12% 溢出被 `padding` 的高度上限完全吃掉 |
| A1 | 只有 `page != null` 才报视口（真正的死锁形状） | 5 条：(A) `至少要报出一次可用区…`、(B)/(D) `ComposeTimeoutException`、(C) `分页必须已经产出并交回一页…`、I1 那条 |
| E1 | 热区 25% → 5% | **恰好** (E)：`左侧 10% 应触发一次上一页 expected:<1> but was:<0>` |
| C1 | 公式去掉 `(segments - 1)` | **恰好** (C)：`expected:<15> but was:<20>` |
| C2 | 公式改成 `+ segments`（差一） | **恰好** (C)：`expected:<21> but was:<20>` |
| C3 | 公式改成 `2 * segments - 1` | **恰好** (C)：`expected:<11> but was:<20>` |
| D1 | 分页视口高 ×1.12 | **恰好** (D)：`渲染高 1334 不得超过视口高 1230` |
| PX | 退回"缓存派生宽"形态 | **无效实验**：写下的 patch 只是把同一个值重新包了一层（`IntSize(it.width, it.height)`），语义完全相同，跑与不跑都不提供信息；那一轮实际卡住未复跑。**"一帧偏斜"这个机制实现者没有独立复现** |

> 报告里同一处既写"`ReaderSurfaceInstrumentedTest`（5 条）+ relayout（1 条）= 6 条 instrumented"
> 又在矩阵里写"7 条全绿"。**条数以源码为准（5 + 1 = 6）**，矩阵里的"7 条全绿"按"全绿"读。

### 7.4 `:app` JVM 单测（`AppNavigatorTest` / `ContentHashTest`，25 条基线）

> **"25 条"是 `09917c3` 那一轮的基线，不是末态。所有 `x/25` 都要按当时那 25 条读。**
>
> **分母是 `:app` 的整个 JVM 单测套件，不是标题里那两个类。** 实测拆分：`09917c3` 时
> `AppNavigatorTest` **6** + `ContentHashTest` **4** + `ReaderViewModelTest` **15** = **25**。
> 标题只点名前两个类，是因为**变异只打在它们守的代码上**；`ReaderViewModelTest` 那 15 条
> 在本矩阵里全程是"从不变红的那一坨"——**它们在分母里，只是不在任何红集合里**。
> 别把它当成"矩阵外的 15 条"另算一遍。
>
> 同一口径下的时间轴（实测）：`bd45f96` = 10 + 4 + 15 = **29**；
> `40325d2` = 13 + 4 + 15 = **32**；**`4cd0021`（末态）= 14 + 4 + 17 = 35**
> （`AppNavigatorTest` +1 = 空白文件哨兵，`ReaderViewModelTest` +2 = §3.10 那两条）。
> 增量到 `40325d2` 为止全在 `AppNavigatorTest`（`de389cd` 的 `sniff` 三成因分类 +3）。
> 完整四模块计数表见 `persistence-and-build.md` §7.4。

| # | 变异 | 红集合 | 失败消息（首行） |
| --- | --- | --- | --- |
| M1 | 删 `open()` 里换书前的 flush | 1/25：T2 | `expected:<[flushed:A, created:B]> but was:<[created:B]>` |
| M2 | 那次 flush 挪到 `readerFactory` 之后 | 1/25：T2 | `… but was:<[created:B, flushed:A]>` |
| M3 | 去掉 `gate`（`withLock` → `run`） | 1/25：T3 | `返回书架时那次 flush 必须挡住下一本书的 ViewModel …` |
| M4 | 去掉解析隔离（`runCatching` → `Result.success`） | 2/25：T4、T5 | 异常逃出 = "崩"的等价物 |
| M5 | 错误提示丢掉 `cause.message` | 2/25：T4、T5 | `expected:<无法打开《A》：[磁盘炸了]> but was:<…[IOException]>` |
| M6 | `back()` 不清 `reader` | 1/25：T1 | `返回之后应当回到书架 expected null, but was:<…OpenBook@…>` |
| MX | 删 `back()` 里的 flush | 2/25：T3 + **T6** | T6 是**不依赖夹具 delay** 的顺序型主哨兵 |
| CH1 | `digest.update(buf, 0, n)` → `update(buf)` | 3/25 | `expected:<4bb714b9…> but was:<a908cd5a…>` |
| CH2 | 把文件名也 `update` 进去 | 4/25 | `同内容不同文件名必须是同一本书 expected:<28c9100f…>` |
| M12 | `AppRoot` 里加回 `blocks =` 实参 | **编译失败** | `No parameter with name 'blocks' found.` |

**M1/M2 只打红 T2、M3 只打红 T3** ⇒ "换书前 flush"与"导航串行化"是两条**互相独立**的保障，各有哨兵。
**夹具承重性也实测过**：把假 DAO 的 `upsertDelayMillis` 从 50 改成 0 后，M3 **全绿**（delay 对 T3 承重），
而 M1 **仍红 T2**（delay 对 T2 不承重）——那个字段的作用是"把并发窗口撑开到虚拟时间里可观测"，
**不是**"让顺序断言普遍有鉴别力"。

---

## 8. 当前未验证项（**这一节最容易过期，改动前先重读**）

### 8.1 instrumented 套件本轮全部未跑（无设备）

以下**都还是推断，不是验证**：

| 套件 | 条数 | 状态 |
| --- | --- | --- |
| `ComposeLineBreakerContractTest`（`:book-android` androidTest） | **16** —— 这就是各处所说的"`PageRenderer` 的 16 条 androidTest"，**没有另一套独立的 PageRenderer instrumented 套件**；其中 5 条直接验 `renderPage`（`renderedPageHasExactlyThePaginatedLineCount` / `renderedLinesMatchTheLineBoxSlices` / `renderedHeightEqualsPaginatorReservedHeight` / `paragraphSpacingMustEqualLineHeightKnownLimitation` / `renderPageRejectsSpacingThatIsNotOneLineHeight`），另 1 条（`blankLineParagraphSpacingEqualsMeasuredLineHeight`）验 helper | 未跑 |
| `ReaderSurfaceInstrumentedTest`（`:app`） | 5 | 未跑 |
| `ReaderScreenRelayoutInstrumentedTest`（`:app`） | 1 | 未跑 |

加固轮改到它们的两处：H-1 改了 `ReaderScreen` 的签名（instrumented 实参已同步、**编译通过**），
H-2 把 `segmentText` 从 `private` 改成 `internal`（不影响调用点）。
**验收轮的第一件事必须是跑这三套，在任何后续签名变更之前**（§3.3 那条待办的前置条件就是它）。

### 8.2 H-1 只有编译期验证；H-2 有纯 JVM 哨兵

- **H-1**：唯一合适的对照形式就是编译期的（M12），因为它要守的东西**没有运行时表示**。
- **H-2**：上游台账把 H-1/H-2 一并记成"只有编译期验证"，**这半句对 H-2 不准确** ——
  `PageRendererSegmentTest`（5 条纯 JVM）已实跑并绿，M1/M2/M3 三格变异对照都读过失败消息。
  H-2 缺的只是 androidTest 那一侧的重跑。

### 8.3 两条待补的 instrumented 哨兵 —— **已补（Task 12），第 (c) 条被否证**

**已实现为 `app/src/androidTest/.../AppRootWiringInstrumentedTest.kt`（5 条，设备上全绿）。**
第 1 条与第 2 条的 (a)(b) 都做成了并各有变异对照（删 `runCatching` ⇒ 恰好 1 条红；
"‹ 书架"不调 `navigator.back()` ⇒ 3 条红，均 `ComposeTimeoutException`）。
**第 2 条的 (c) —— `flushScope` 取自哪一层 —— 试了，做不出来**：变异下五条全绿，连"写入前真挂起"
的假 DAO 也不红。详见 §3.4 里那条否证记录。这正是下面原文要求的"试不出来就如实记为仍无哨兵"。
另外顺带补了第 5 条 `leavingAndReopeningABookKeepsItsPosition`（M1 验收准则 6 的设备哨兵，
走真实 `TxtParser` + 真实 `ProgressRepository` + 真实书架点击）。

以下保留原计划描述，作为"当时怎么设计的"记录：

1. **定时落盘的 `runCatching` 哨兵（约 15 行）—— 目前唯一"静默且可测"的缺口。**
   假 DAO 让**第一次** `upsert` 抛异常、之后正常；组合 `AppRoot`（或复制那段 `LaunchedEffect` 的循环形状）
   后 `mainClock.advanceTimeBy(25_000)`，断言 `upsert` 被**尝试了 2 次**。
   有 `runCatching` → 2 次；删掉 → 第一次异常终止整个 `LaunchedEffect`，只有 1 次 → 变红。
2. **`AppRoot` 接线哨兵（约 25 行）** ——关掉"`AppNavigator` 测得再好、调用它的那几行写错就全绿"这个缺口。
   至少覆盖：(a) `state.reader == null` 时组合书架、非空时组合阅读器；(b) 点"‹ 书架"真的调到了
   `navigator.back()`；(c) `flushScope` 取自 `AppRoot` 层——可用"离开阅读器后 `onDispose` 那次 flush
   是否真的执行"间接观测（把 `rememberCoroutineScope()` 挪进阅读器分支内部即应变红）。
   **第 (c) 条是 §3.4 判定"无可执行断言"的那条，instrumented 侧可能有办法，值得试；
   试不出来就如实记为仍无哨兵。**

### 8.4 其余未验证 / 未校准

- **`AppRoot` / `DevShelfScreen` 本身没有任何可执行断言**（纯 JVM 下测不了 composable，本仓库无 Robolectric）：
  定时 flush 的 10s 周期与它的 `runCatching`、`ON_PAUSE` 观察者的注册/注销、`flushScope` 的 remember 层级、
  书架目录扫描与刷新按钮，**全部只有代码路径检查**。当轮**没有写恒绿的装饰用例去假装覆盖它们**。
- **视觉：无可执行断言**（§4.3）。`PaperSepia` / `PaperNight` 无真机截图。
- **`ReaderScreen` 那"一帧分叉"**（§3.6）：M1 没有改字号入口、走不到，留作 M2。
- **`PageSurface` 存容器原始尺寸这一形态：哨兵状态明确为无**（§3.5）。
- **`UnsupportedBookFormatException` 的文案没在真机上看过折行/截断**（`DevShelfScreen` 的错误行是单个 `Text`）。
- **书架用 `LazyColumn`，所以"某本书不在屏幕上"不等于"它被过滤掉了"。** Task 12 实测：推 10 本
  语料时 `renamed.jpg` 落在折叠线**以下**，第一屏看不到它——那是需要往下滚，**不是**扩展名筛选或
  `sniff` 把它挡了。核对语料时若发现少了一本，先滚到底再判断。
- **窗口默认尺寸 `1080x640`、正文字号 `20.dp`、定时 flush 周期 10s** 均为待校准项（§5）。
- **真机（唤醒态）instrumented 验证仍待一次运行**；另记录 13 次会话中出现 **1 次 `AppNotIdleException` flake**
  ——(E) 是唯一依赖 Espresso idling 的断言。
- **§9 的选区几何：路径画进 composable 那一步没测。** §9.5 验的是 `TextLayoutResult` **自己**坐标系内
  的一致性（路径 bounds == `getLineTop`/`getLineBottom`/`getBoundingBox`）；把 `Path` 画到屏幕上时仍要按
  `BasicText` 在父布局里的位置平移，**那一步本轮没有任何断言**。
- **§9 只在 `emulator-5554` 上跑过，没有真机。** 且本轮**只跑了 `:book-android` 的 instrumented 套件**
  （42 条全绿）；`:app`（11 条）与 `:data`（5 条）本轮**未跑**——它们与 §9 的改动不同模块、不受影响，
  但这不等于「跑过了」。
- **`getPathForRange` 的行尾延伸在 RTL 上没有单独测。** §9.3 记了 RTL 的 `getOffsetForPosition` 不单调，
  但「延伸矩形在 RTL 行上延到哪一侧」没有断言（只记了每行轮廓数 1~5）。

---

## 9. 选区几何：`getOffsetForPosition` / `getPathForRange` 的实测契约（M3 划线的地基）

spec §11 头号风险的**另一半**。M1 验的是"排版度量"那半（`getLineEnd` 5 处、`getLineTop` 8 处，
`ComposeLineBreakerContractTest`）；这一节是"选区几何"那半——在本节写下之前，
`getPathForRange` 与 `getOffsetForPosition` 在全仓库**一次都没出现过**。

哨兵：`:book-android/src/androidTest` 的 `SelectionGeometryContractTest`，**21 条**，
`emulator-5554`（`PICO_6.0(AVD)`）实跑全绿。排版参数：字号 48px / 行距 1.8 / **实测行高 87.0px** /
正文宽 320px。

### 9.1 ⚠️ 夹具必须穿过 `renderPage`，而且必须含跨块页

**不要在裸字符串上验这两个 API**——那是 §2 那次失败的同一个错误：测的粒度不是生产的粒度。
`renderPage` 注入的 `"\n\n"` 使渲染偏移**不等于**源文本偏移，而选区偏移是**渲染偏移**。

`assertFixtureShape` 强制三件事：≥3 页、有**跨块页**、有**块中间开始的续排页**。
变异对照 MUT-S4（夹具退化成一个裸长块）打红 **10 条**，消息是
`夹具没有跨块页，注入的 \n\n 等于没测`。**这条自检是可执行的，不是注释。**

### 9.2 ⚠️ 注入的 `"\n\n"` 不能用 `text.indexOf("\n\n")` 找

**块文本自己就可能含 `"\n\n"`**（"用空行分段、段内硬换行"的 TXT 里，一个块内部完全可以有空行），
而在渲染文本里**注入的分隔符与块内空行长得一模一样**。

这不是洁癖，是实测的哨兵漏洞：本节用例的**第一版**按文本搜索找分隔符，MUT-S1
（`append("\n\n")` → `append("\n")`）**21 条全绿**——搜索退回去命中了块内那处空行，
注入分隔符等于没测。改成按 `renderPage` 的分段逻辑**结构性重算**（片段 `si` 首字偏移
`Σ(j<i)(sj.length + 2)`）之后 MUT-S1 才变红。

**这同时是 §9.7 那条给 M3 的结论的可执行证据：偏移 → `Anchor` 的反向映射必须走结构，不能走文本扫描。**

### 9.3 `getOffsetForPosition`：点 → 偏移

| 契约 | 实测 |
| --- | --- |
| **半字归属** | 以**字形中线**为界。离开中线 1px 就完全确定（48px 全角字上是 1/48 的分辨率）：中线左 1px → `off`，右 1px → `off + 1` |
| **中线上的平局** | **既不是恒定取下也不是恒定取上。** 规律：该行的 `max` 偏移胜出，其中 `max = getLineEnd(line)`（layout 末行）/ `getLineEnd(line) - 1`（其余行）；于是 `off + 1 == max` 时取上，否则取下。实测 down=119 / up=22。**M3 永远不要在中线上取点** |
| **软换行两侧** | **两侧返回不同的值，相差 1。** 第 N 行末尾右侧 → `getLineEnd(N) - 1`（该行最后一个**字符**）；第 N+1 行开头左侧 → `getLineStart(N+1)`（= `getLineEnd(N)`，行边界本身）。样本：`line=2 end=13 行N右侧=12 行N+1左侧=13 lineRight=288.0` |
| **注入空行上** | 任何 x（实测 0/1/40/160/319）都返回 `sep + 1`（分隔符的**第二个** `\n`），**不被吸附到相邻块** |
| **越界** | **钳制，不抛。** 纵向钳到首/末行、横向钳到该行两端，**两个维度各自独立**——"末行下方 x=10" 返回的是 `getLineStart(末行)`（实测 19），**不是** `text.length` |
| **零长末行** | 所有 x → `text.length`。可达路径：块文本以 `"\n\n"` 结尾（`renderPage` 去掉一个还剩一个） |
| **单调性** | LTR 纯中文上，1px 粒度沿行扫描**单调不减**，且返回值恒在该行 `[start, end]` 内 |
| **RTL / bidi** | **不单调**（样本扫描 `[0,1,2,2,3,5,8,6,10]`，8 之后回落到 6）。值仍在界内。v1 只做中文，**不解决、只记录**；M2/M3 一旦引入 RTL，任何"按 x 单调"的选区算法都会错 |

### 9.4 ★ `getPathForRange` 的**行尾延伸**（本节最重要的机制）

**"每行一个矩形"是错的。** 区间覆盖到某一行的 `end` 时，那一行会**额外**产出一个从
`getLineRight(line)` 延伸到**整个 layout 宽度**的矩形；而 `end` 落在行边界上时
`getLineForOffset(end)` 已经是**下一行**，于是路径还会多覆盖一行。

跨 `n+1` 行的区间产出 **`2n+1`** 个矩形。实测样本（page0、`range=[3,10)`、跨 line0..line2）：
轮廓长 `[366, 334, 814, 462, 174]`，换算宽度（`w = L/2 - 87`）`[96, 80, 320, 144, 0]`——
line0 正文 96 + line0 延伸 80（`lineRight` 240 → 宽 320）+ line1 正文 0（`\n` 无推进宽度）
+ line1 延伸 320 + line2 正文 144。

三处后果：

1. **单字区间在行末字上跨两行、占满宽**：`getPathForRange(12, 13)` 的 bounds
   `(0.0, 174.0, 320.0, 348.0)`，而 `getBoundingBox(12)` 是 `(240, 174, 288, 261)`。
   左边界被下一行的零宽矩形拉到 0。**这就是往返性质在行尾崩掉的直接原因**（§9.6）。
2. **区间跨过注入的 `"\n\n"` 时，那个空行被整宽刷掉**：实测空行带
   `(0.0, 87.5, 320.0, 173.5)`，layout 宽 320。⇒ **§9.7 的头号结论。**
3. 用 `getPathForRange` 量"某行的高亮宽度"时，若区间末端贴着行边界，量到的是 layout 宽，不是文字宽。

### 9.5 `getPathForRange` 的其余契约

| 契约 | 实测 |
| --- | --- |
| **坐标空间** | **与 `getLineTop` / `getLineBottom` 同一空间，纵向不需要再叠加任何偏移。** 取严格落在一行内部的区间（`[lineStart, lineEnd - 1)`）时 bounds 的 top/bottom 与两者逐值相等（容差 0.6px）。横向：非行末字的单字区间 bounds 与 `getBoundingBox` 逐值相等（容差 0.6px）。⚠️ 这是**在 `TextLayoutResult` 自己的坐标系内**；路径画进 composable 时仍要按 `BasicText` 在父布局里的位置平移，**那一步本尖刺没测** |
| **空区间**（`start == end`） | **空路径**（`isEmpty == true`，bounds 全零），**不是零宽矩形**。`MultiParagraph` 在 `start == end` 时直接 `return Path()`。所以不能靠 bounds 判断光标位置，要用 `getCursorRect` |
| **反向 / 越界区间** | **抛 `IllegalArgumentException`，不钳制。** 四种情形全抛：反向 `5..2`、`end` 越界、`start` 负、两端都越界。界内边界值 `0..0` / `0..len` / `len..len` 都不抛 |

**"钳制是谁的责任"这条项目约定的落点**（成对读 §2.8）：`getPathForRange` 站在**"不 clamp"**那一边
（与 `breakLines`、`Paginator` 同侧），而 `getOffsetForPosition` 站在**"钳制"**那一边。
所以**区间钳制必须由我们自己做**，和 `segmentText` 是同一个位置的责任。

⚠️ 顺带记一条上游文案 bug：消息写 `[0..25)` 而检查是 `end <= 25`，所以 `end == length` 合法却被
消息描述成越界。**这与官方 Compose 同源，不是分叉版引入的。**

### 9.6 ★ 往返性质：哪些位置成立、哪些不成立

整个选区引擎依赖 `getOffsetForPosition(getPathForRange(i, i+1) 的某点) == i`。**探点的选法决定成败。**

**用 bounds 中心**（派发原文的问法）——按位置类型的实测成立率：

| 位置类型 | 成立 |
| --- | --- |
| 行首 | **29 / 29** |
| 行内（非行末字，且中线不是平局点） | **90 / 112** |
| **行尾字** | **0 / 27** |
| **注入分隔符的两个 `\n`** | **0 / 4** |

两处失败各有独立根因，**不是同一件事**：

- **行尾字（结构性）**：bounds 因行尾延伸跨了两行、占满宽，中心点落到**下一行**。
  样本 `i=12 bounds=(0.0,174.0,320.0,348.0) -> 16`、`i=18 -> 22`。**换探点也救不回来**——
  bounds 里根本不含那个字的位置信息。
- **行内那 22 个（可规避）**：bounds 中心恰好落在字形中线上，撞上 §9.3 的平局。
  样本 `i=4 char='。' bounds=(192.0,0.0,240.0,87.0) -> 5`。

**用 bounds 左侧 25% 宽**（离开中线）——**148 / 148 全部成立**，覆盖行首、行内、块边界两侧；
行末字（24 个）与分隔符按上面第一条**必须单独处理**，不在此列。

哨兵是**两条**：`roundTripHoldsForEveryOffsetThatIsNotALineEndGlyph` 钉住可用形态，
`roundTripBreaksAtLineEndGlyphsAndInsideTheInjectedSeparator` 钉住失效集合**仍然裂着**——
哪天平台改了行为，后者会变红，那是好事。

### 9.7 给 M3 的结论：地基可用，但要自己补三层

**地基可用**：坐标空间与已验证的 `getLineTop` / `getLineEnd` / `getBoundingBox` 完全一致，
往返性质在正确探点下 148/148 成立。**但 M3 必须自己补三层，一层都不能省：**

1. **区间拆分层（最硬的一条）。** 高亮**会**把注入的空行整宽刷掉（§9.4 后果 2），
   而那一行在源文本里**根本不存在**。所以选区不能一次性调 `getPathForRange`，
   **必须按块拆成多段、逐段调、跳过注入分隔符**。
2. **偏移 → `Anchor` 的反向映射层。** 页内偏移是**页内局部的**、且**包含注入分隔符**。映射必须：
   扣掉每个块界的**两个**分隔符字符（它们在块里都不存在）；同时记住被 `renderPage` 去掉的那个
   行尾 `\n` 在块里**真实存在**、占一个锚点字符位却不在渲染文本里（§2.7 第 1、3 条）。
   **且必须走页/块结构，不能扫描渲染文本找 `"\n\n"`**（§9.2 实测：块内空行与注入分隔符不可区分）。
   本尖刺**不做**这一层，它是 M3 的实际工作。
3. **钳制层。** `getPathForRange` 越界即抛（§9.5），责任在调用方。
4. **取点规则（不是一层，但同样承重）**：永远不在字形中线上取点；行末字与分隔符位置不能用
   bounds 反推偏移。

### 9.8 分叉版与官方 Compose 是否一致：证据强度说明

**没有做与官方 Compose 二进制的直接 A/B**——本仓库 `configurations.all` 排除了官方
`androidx.compose.ui:ui-text`，而分叉版与它**同包名**，装不进同一个 APK。

实际做的两件事：

1. **源码层核对**（`ui-text-android-1.0.5-sources.jar`）：分叉版 `AndroidParagraph.getPathForRange`
   的全部实现就是 `layout.getSelectionPath(start, end, path)`；`getOffsetForPosition` 就是
   `layout.getLineForVertical(position.y.toInt())` + `layout.getOffsetForHorizontal(line, x)`。
   `MultiParagraph` / `TextLayoutResult` 两层是转发。**分叉版没有自己的几何逻辑。**
2. **同进程平台对照**（`theLineEndExtensionComesFromThePlatformNotFromTheFork`）：
   在裸 `android.text.StaticLayout` 上（完全不经过 Compose，行高 63 = 字体自然度量）
   跑同一批问题，**行尾延伸与「max 胜出」平局规律逐条复现**：`[0,6)` 的 bounds
   `RectF(0.0, 0.0, 320.0, 126.0)`——right = 320 = layout 宽，bottom = 126 = `lineBottom(1)`。

**所以这套行为源自平台 `android.text.Layout`，与"哪个 Compose"无关。**
这证明的是"行为源自平台"，**不是**"官方 Compose 实测一致"——两者强度不同，别记成一样。

### 9.9 变异对照矩阵（`SelectionGeometryContractTest`，21 条，`emulator-5554` 实跑）

| # | 变异 | 红集合 | 失败消息原文（摘） | 判定 |
| --- | --- | --- | --- | --- |
| MUT-S1 | `renderPage` 的 `append("\n\n")` → `append("\n")` | **2 条** | `结构算出的注入分隔符位置 5 上不是两个 \n：text='短句一行。\n很长的一段：…' expected:<\n[\n]> but was:<\n[很]>`；`注入分隔符上的 bounds-中心往返居然成立了 1 次` | 承重 |
| MUT-S2 | 整条删掉 `if (!firstSegment) append("\n\n")` | **2 条**（同上两条） | `expected:<[\n\n]> but was:<[很长]>`（两块直接相接） | 承重 |
| MUT-S3 | 删掉 `segmentText` 的 `removeSuffix("\n")` | **全绿 21/21** | — | **本节无哨兵**（本节按同一个 `segmentText` 结构性算偏移，两边一起变、自洽）。它的哨兵在 §7.1 的 **MUT-F**，不在这里 |
| MUT-S4 | 夹具退化成"一个裸长块"（= 在裸字符串上测的形态） | **10 条** | `夹具没有跨块页，注入的 \n\n 等于没测：[page0(… runs=1 …), …]`；`没有含注入分隔符的页面` | 承重（§9.1） |

**MUT-S1 的第一轮结果必须如实记着：按文本搜索分隔符的那一版，MUT-S1 是 21/21 全绿。**
红集合从空变成 2 条，靠的是把分隔符定位从"文本搜索"改成"结构重算"（§9.2）——
**这是本节唯一一次由变异对照直接改掉测试设计的地方。**
