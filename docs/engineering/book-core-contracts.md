# `:book-core` 契约与边界

**读者**：要在 `:book-core` 上加解析器（M2 的 EPUB/PDF）、加划线/书签（M3）、或改分页算法的人。

**这份文档回答什么**：每个组件**保证什么、拒绝什么、阈值是多少、为什么是这个数**，以及**已知会误判/不支持的输入**。

**这份文档不回答什么**："我们是怎么发现这些的"。验证纪律、变异对照三步法、"绿而空"与"工具撒谎"的实例、
上游裁决被推翻的清单，全部在 **`verification-methodology.md`**；设备侧管线在 `device-pipeline.md`；
验收语料与预期结果表在 `acceptance-corpus.md`。本文只在需要交代"这个数字的证据强度"时交叉引用它们。

**引用约定**：源码用 `路径:行号` 引用，但**行号会随后续提交漂移，以符号名为准**。凡本文写"实测"的地方，
指 M0+M1 实施期的实际测量记录；凡写"未验证"的地方，是刻意标注，不要当成已验证。

---

## 0. 一句话总览

| 组件 | 保证 | 最容易被误以为存在的能力 |
| --- | --- | --- |
| `Anchor` | 全应用唯一的位置坐标系，与渲染方式无关 | ❌ `BookIndex.globalOffset` 可以用来判等/排序 |
| `BookIndex` | `globalOffset`/`anchorAt` 是 O(1)/O(log n)；`anchorAt` 是 `globalOffset` 的**右逆** | ❌ 双射；❌ `chapterIndexOf` 会校验章表有序 |
| `CharsetDetector` | GBK/GB18030、Big5、UTF-8（含 BOM）、**带 BOM 的** UTF-16LE/BE、ASCII（归一为 UTF-8） | ❌ 无 BOM 的 UTF-16；❌ 剥 BOM |
| `ChapterSplitter` | 输出按 `startBlock` **严格升序**；三道守卫对所有模式一视同仁 | ❌ 能看见不在段落首行的标题；❌ 能区分目录页与正文 |
| `TxtParser.sniff` | 挡住 NUL 密集的二进制 | ❌ 挡住 PDF/JPEG 等 ASCII 密集容器；❌ 判定文件"收不收"（大小策略不在 sniff） |
| `Paginator` | 返回列表非空；除两种退化情形外每页至少一行；病态数值全部兜底 | ❌ 单空页是一个合法位置；❌ 会校验 `LineBreaker` 的返回值 |

---

## 1. 不变量：`Anchor` 是全应用唯一的位置坐标系

`book-core/src/main/kotlin/tech/illusion/inkspace/book/Anchor.kt`

```kotlin
data class Anchor(val blockIndex: Int, val charOffset: Int) : Comparable<Anchor>
```

KDoc 原话：

> 它不绑定渲染方式，因此翻页/滚动切换、改字号、换字体都不会使其失效。
> **任何位置信息都不得以页码或像素偏移的形式持久化。**

### 1.1 为什么这条承重：`globalOffset` 在**每一个** block 边界上都是多对一

`BookIndex.globalOffset` 的 KDoc 原话（`BookIndex.kt`，`globalOffset`）：

> 把锚点折算成全书字符偏移。**仅用于百分比与进度条换算。**
>
> **禁止用于位置判等或排序。** 本函数是多对一的，且不限于零长度块——在**每一个块边界**上，
> 前块末尾与后块开头的返回值都相同。

反例（报告里的原始反例，可直接当回归用例）：

```
blocks = [Paragraph("abcde"), Paragraph("fgh")]
globalOffset(Anchor(0,5)) == globalOffset(Anchor(1,0)) == 5
Anchor(0,5) < Anchor(1,0)          ← 但它们是不同的位置
```

**这一条的历史很重要，因为它是本层"范围写窄了的论断"的典型**：Task 3 的原报告只说"零长度块使
`globalOffset` 成为多对一"。审查指出范围窄了——**没有任何图片的书一样会撞**，因为块边界本身就是撞点。
如果照原论断推理，会得出"没有图片的书可以放心用 `globalOffset` 判等"这个错误结论，后果是划线区间比较、
书签去重、搜索结果排序会把"段落 A 末尾"和"段落 B 开头"当成同一个位置。

> **给 M3（划线）的硬规则**：位置判等、排序、去重、区间比较**一律**用 `Anchor.compareTo`。
> `globalOffset` 只允许出现在"算百分比"的表达式里。

### 1.2 `anchorAt(0)` 的早返回修的是什么真实 bug

`BookIndex.anchorAt` 在二分**之前**有一行：

```kotlin
if (target == 0) return Anchor.START
```

修复前的实测行为（Task 3 修复轮 Important-1）：

| 输入 | 修复前 `anchorAt(0)` | 期望 |
| --- | --- | --- |
| `[ImageBlock("cover"), Paragraph("ab")]` | `Anchor(1, 0)` | `Anchor(0, 0)` |
| `[ImageBlock, ImageBlock]` | `Anchor(1, 0)`（**任何** offset 皆然） | `Anchor(0, 0)` |

机理：零长度块满足 `prefix[k] == prefix[k+1]`，而二分取的是"满足 `prefix[i] <= target` 的**最大**下标"，
零长度块在"取最大"的比较里永远输给后继块。

两个真实后果：

1. **EPUB 首块是封面图很常见**。此时 `Anchor.START`（默认初始阅读位置）与 `anchorAt(0)`（进度条拖到 0%）
   **不是同一个位置**，"回到开头"会永远跳过封面。这直接打破 `Anchor.START` 的不变量。
2. **全零长度块的书**（纯图册/漫画）：`anchorAt` 恒返回最后一块，而 `percent` 恒为 **0** ——
   **0% 却定位到书末**。

一行早返回同时修好两种情形（全零长块时 `totalChars == 0`，任何输入都被 `coerceIn` 到 0，正好命中该分支）。

**M2 必读的三条附注**：

- **中间位置的零长度块仍然不可达**：`[P("ab"), Img, Img, P("cd")]` 中块 1、2 没有任何 offset 能命中。
  这是刻意保留的取舍——`anchorAt` 的用途是"从百分比反查位置"，中间的图片本来就没有独立的百分比刻度。
- **右逆而非双射**：`globalOffset(anchorAt(x)) == x` 对 `x ∈ [0, totalChars]` 全部成立（审查验证），
  但它**不是左逆**。测试名已从 `anchorAt is the inverse of globalOffset` 更正为
  `anchorAt is a right inverse of globalOffset`。
- **别把右逆穷举测试当成这个 bug 的护栏**：移除早返回后，那条穷举测试**仍然 PASS**（deferred minor 记录在案）。
  真正锁住它的是两条专门用例（首块零长 / 全零长）。这是"绿而空"的一个实例，方法学见
  `verification-methodology.md` §2。

### 1.3 一行被删掉的死代码，以及它曾经被写成"保障"

`anchorAt` 里原有一行 `while (found < blocks.lastIndex && blocks[found].text.isEmpty()) found++`。
原报告把它描述成"消歧机制"——**归因是错的，它永不执行**：二分结束时 `found` 已是满足条件的最大下标，
若 `blocks[found]` 为空则 `found + 1` 也满足且更大，与最大性矛盾。审查给出证明，实现者用
**1364 种书形 × 全 g 范围**的新旧实现重放确认该循环一次都没执行过，随后删除。

> **为什么这条值得记**：它把一行死代码描述成了真实保障。后来者若按 Important-1 去动二分（例如改成
> "取第一个满足的下标"），会误以为那个 `while` 兜底，实际会静默改变所有零长度块的语义。

### 1.4 `chapterIndexOf` 的两个未防御前提（由调用方保证）

- **前提**：`chapters` 必须按 `startBlock` 升序。实现遇到第一个 `startBlock > anchor.blockIndex` 即停止扫描，
  乱序输入**静默**得到错误结果——实测 `[(0),(5),(2)]` 配 `blockIndex=3` 返回 0 而正确答案是 2。
  刻意不加 `require`：TOC 天然有序，把校验成本留给生产者好过每次调用付一遍 O(n)。
  **生产方的义务**：`ChapterSplitter.split` 的输出契约（见 §3.1）就是为了满足这一条。
- **语义盲区**：anchor 早于首章起点时同样返回 0，因此"位于封面/版权页等任何章节之前"与"位于第 0 章"
  **不可区分**（EPUB 有前置内容时会踩到）。需要区分的调用方自行判断
  `anchor.blockIndex < chapters.first().startBlock`。

---

## 2. 块流模型：M2 新解析器必须遵守的三条

`Model.kt`

1. **`Block.text` 的长度即该块在锚点坐标系中占据的字符数。** 这是 `BookIndex` 的前缀和赖以成立的定义。
2. **`ImageBlock` 不占字符，但占一个块索引**（`text` 恒为 `""`）。这样锚点在图片前后仍能稳定表达。
   代价见 §1.2 与 §8.4（零长度块产不出 `LineBox`）。
3. **`Paragraph.text` 可以含 `\n`。** 这是 M1 期间被实测推翻夹具期望后才发现的语义，此前无人注意：
   TXT 空行模式下段**内**的单换行**原样保留**，`"正文三\n正文四"` 是**一个** `Paragraph`。
   `\n` 计入 `text.length`、**占一个锚点字符位**。

> 第 3 条是本层最贵的两个 bug 的共同起点（§7）。任何新解析器若产出含 `\n` 的块，必须同时确认：
> (a) 章节切分只看首行（§3.4）；(b) 断行器把 `\n` 当硬断行（§9）。

### 2.1 `BookMeta.charset` 是展示用的，不得用来解码正文

`BookMeta.charset` 与 `BookParser.parseMeta` 的 KDoc 都写明：`parseMeta` 与 `parse` 返回的 charset
**允许不同**，因为前者只喂头部 4096 字节、后者喂全文。"头部纯 ASCII、中文只在正文里"的书前者给 `UTF-8`、
后者给 `GB18030`。**以 `parse` 那份为准**。

把 `parseMeta` 那份存下来、下次开书时拿它去 `String(bytes, charset)`，就是用一个"只看了开头"的猜测解全书：
**整本乱码，而且不报错**。

当前 `BookEntity` 没有 charset 列，所以这条在结构上不可达——**但那是巧合，不是防线**。M2 的书库表一旦想
缓存编码就会踩上。真要缓存，缓存的必须是 `parse` 那一份，并且和"用户手动切换编码"（spec 第 5 章的正解）
走同一个字段。

**这条契约的历史值得一提**：它此前**只写在 `TxtParserTest` 的一条用例注释里**，三处生产 KDoc 一字未提——
与 §7.1 那次"`sniff` 单方面撤销 `CharsetDetector` 的编码支持"是同一形状的隐患（契约只存在于一侧），
因此被补进了三处生产 KDoc。

---

## 3. `ChapterSplitter`：阈值、守卫、以及它永远看不见什么

`ChapterSplitter.kt`

### 3.1 输出契约

- 返回值按 `Chapter.startBlock` **严格升序**。这是 `BookIndex.chapterIndexOf` 的前置条件（§1.4）。
- 升序由**单趟顺序扫描**保证。KDoc 里明写："若将来改成'按模式分多趟扫描再拼接'，产出的 `startBlock`
  会乱序，静默破坏 `BookIndex.chapterIndexOf` 的前置条件。"
- 首个标题不在块 0 时补一条 `Chapter("第 1 节", startBlock = 0)`。守卫 `!= 0` 同时保证不会出现两个
  `startBlock == 0`（那会破坏"严格"升序）。
- 零命中时回退固定分节：产出 **`ceil(paragraphs.size / fallbackParagraphsPerSection)`** 条 `第 N 节`
  （默认 200 段一节）。

> ⚠️ **"目录塌成**一条** `第 1 节`"这个说法只在 `paragraphs.size <= 200` 时成立**，早先的 KDoc 与两条
> 用例注释都是这么写的，已更正。1824 段的书塌成的是 **10 条**，不是 1 条。**这正是小夹具从未暴露它的
> 原因**：所有相关用例都只有几段，恰好落在"1 条"那一档。真实症状是"目录变成一串无意义的 `第 N 节`"，
> 条数随书的段数走。

### 3.2 阈值与它们的来源（量出来的 vs 拍出来的）

| 常量 | 值 | 来源 | 量的时候看到了什么 |
| --- | --- | --- | --- |
| `MAX_HEADING_LENGTH` | `30` | **拍的**（简报原值，从未按语料重新标定） | 按中文标题定的。实测 `"Chapter 12: The Long and Winding Road Home Again"`（48 字符）被拦掉 → 整本英文/混排 TXT 退化成固定分节。中文书不受影响。**注意它已不再管所有模式**，见下一行。 |
| `MAX_VOLUME_HEADING_LENGTH` | `MAX_HEADING_LENGTH * 2` = `60` | **判断值，不是测量值** | 只作用在卷标记模式 `^第[数字]+集.*$` 上。实测**只给出下界**：真实语料里 43 条段首卷标记，30 字上限拒掉 3 条，实测长度 **31/32/32**——这只证明"30 不够"，**给不出上界**。设成 32 就是拿一个样本当普适下界（本项目在这个陷阱上栽过两次：`SPACING_TOLERANCE_PX` 的 `0.6px`、`PageRenderer` 里那处已清理的）。60 的理由是**形状**：卷标记常把卷名与首章名连写（语料里有一条形如 `第四十七集<卷名>第三百二十三章<章名>`），自然长度是"两个标题之和"，故给 `2 ×`。**这个 2 倍是判断**；将来出现更长的真实样本，改的是这个判断，不是"再往上贴一格"。 |
| `SENTENCE_END_CHARS` | `"。；;"` | **量出来的**，且比上游指示**窄** | 见 §3.3 的对照表 |
| `NUMERALS` 含 `两/兩` | — | 量出来的 | 加之前 `第两百三十五章 决战` 漏切（网文高频写法），实测该段被跳过 |
| `SUFFIX_DELIMITERS` 含左括号类 | — | 量出来的 | `楔子（上）`/`序章(一)`/`楔子[上]` 比 `楔子·雪夜` 更常见 |
| `fallbackParagraphsPerSection` | `200` | 拍的（默认参数） | 无标定记录 |

> **长度上限已不再是"一个常量管所有模式"。** 它随 `HeadingPattern.maxLength` **逐条携带**，
> 且施加位置**已移进匹配循环内部**。`HeadingPattern` 的 `maxLength` **刻意没有默认值**——
> 新增模式必须显式选一个额度，不能靠继承一个隐式默认悄悄拿到豁免。

#### 3.2.1 卷标记（`第N集`）的额外额度：一次**方向是逆的**豁免

这条豁免值得单独说，因为它违反直觉，而它的完整取舍此前只活在 `ChapterSplitter` 里
`MAX_VOLUME_HEADING_LENGTH` 那段 KDoc 上（`8aa843f`）。

- **方向是逆的。** 「集」是**新加进**编号模式的字符，它**新引入**了"`第二集团军…` 这类正文短句被误切
  成章节"的风险；而 `MAX_VOLUME_HEADING_LENGTH` 恰好**只**作用在这条新模式上——也就是说
  **豁免放宽的正是最需要守卫的那个位置**。这不是自然的事，是一次明知的交换。
- **换来的**：真实中文网文语料里 43 条位于段落首行的卷标记，识别数 **0 → 43**；全书章数 **371 → 414**。
- **付出的**：这条模式的误切窗口从 30 字扩到 60 字。语料里**没有**该形状的正文，所以这份风险是
  **未测量**，不是零。由 `KNOWN LIMITATION - body text starting with 第N集 is miscut as a volume heading`
  钉住（见 §3.7 第 5 条）。
- **方向上仍然接受**，依据是 §3.3 末尾那条严重度排序：**目录空洞比多一条假条目更糟**。
- **一条不能用的收窄办法**：「要求「集」后必须跟分隔符」能把误切风险压回去，但真实语料里实测存在
  一条**「集」后连空格都没有**的合法卷标记（就是上面那条 `第四十七集<卷名>第三百二十三章<章名>`），
  用了这招就是真实漏切。**不用这招**——写下来是为了让后来者不必再试一遍。
- **豁免范围刻意压到「集」一个字符。** `卷`/`篇` 同样是卷级词，直觉上"该一起豁免"，但它们的额度
  **一字未动**：裁决只覆盖「集」，放宽一条**已在服役**的模式需要它自己的实测支撑。将来若 `第N卷`
  也观测到连写形态，把它从章标记那条挪到卷标记这条是一行改动——**但要带着自己的测量来**。

### 3.3 `SENTENCE_END_CHARS` 为什么只收纯句末标点（曾经打算 X → 实测 Y → 改成 Z）

**曾经打算**：上游指示的集合是「`。！？…；` 及其半角 `.!?;`」。

**实测发现**：那四个字符在真实标题里出现，纳入会让这些章节**整章从目录消失**：

| 输入 | 性质 | 完整集合下 | 实际采用的集合下 |
| --- | --- | --- | --- |
| `第三章 谁在敲门？` | 真实标题（问句章名） | 变成正文，**该章从目录消失** | 被切 ✓ |
| `第五章 快跑！` | 真实标题 | 变成正文，**该章消失** | 被切 ✓ |
| `第一章 未完待续……` | 真实标题 | 变成正文，**该章消失** | 被切 ✓ |
| `Chapter 1.` | 真实英文标题 | 变成正文，**该章消失** | 被切 ✓ |

**而收窄不损失任何已证实的收益**：复审列的四个误切样本 + 报告里两个老边界，**全部以 `。` 结尾**
（`序言、后记都写好了。` / `前言：他这样说。` / `尾声、高潮、结局。` / `终章 已经不远了，他想。` /
`第三章 我还没写完呢。` / `第两三节课后。`）。两种集合在**每一个已证实的误切样本上拦截效果完全相同**。

**所以改成 Z**：`"。；;"`。取舍由两条用例钉住
（`keeps chapter titles ending with question or exclamation marks`、`keeps english headings ending with a period`），
改集合会立刻变红，不会静默生效。

> **本项目已确立的严重度排序（后续所有类似取舍都按它判）**：
> **目录空洞比多一条假条目更糟。** 首见于 Task 5 对 `两` 漏切的判断，此后被 §3.3、§7.2 两次复用。

### 3.4 起始锚定由**两处冗余**提供，谁都不是"真正承重的那一个"

`HEADING_PATTERNS` 里的 `^` 与 `isHeading` 用的 `Regex.matches()`（本身要求全串匹配）互为冗余。实测：

- 四条模式的 `^` **全部**去掉 → **零测试变红**（`matches` 还在锚）；
  （该实测是在只有三条模式时做的；`8aa843f` 加入卷标记后成了四条，冗余关系不变——`^` 与 `matches`
  仍然逐条互为冗余。`ChapterSplitter` 的类 KDoc 此处仍写着"三条"，那是过时的计数，不是别的模式。）
- `matches` 换成 `containsMatchIn` 而保留 `^` → **零测试变红**（`^` 还在锚）；
- 两者**同时**失效 → `does not treat a short mid-paragraph mention of 第一章 as a heading` 与
  `anchor guard still holds for multi-line paragraphs` 立刻变红。

> 改动时不要因为"`^` 反正没用"就删掉它，也不要因为"`matches` 反正全串匹配"就换成 `containsMatchIn`——
> **单看任一侧都会得出错误结论。**

**一处记录准确性的更正**（值得看，因为它说明标签比数据更容易错）：修复轮 2 把某个变异标注为
"`^` 锚点从编号模式移除"，但实际写进代码的替换是
`"""^第[…]+[章节回卷篇].*$"""` → `""".*第[…]+[章节回卷篇].*"""`——它同时去掉了 `^`、去掉了 `$`、
并**在模式前加了 `.*`**。真正让测试变红的是**加 `.*`**（在 `matches()` 下等价于放弃起始锚定），
不是去掉 `^`。按标签字面重跑（只删 `^`）确实零变红。数据是真的，**标签描述的机制错了**。

### 3.5 `isHeading` 的顺序约束（改动前必读）

守卫顺序是 **判空 → 句末标点 → （长度 `&&` 正则）**。

⚠️ 早先这里写的是"判空/长度 → 句末标点 → 正则"，把长度画成了一道**模式无关的前置闸**。
`8aa843f` 之后不再是那样：**长度上限按模式各自决定、施加位置在匹配循环内部**
（`HEADING_PATTERNS.any { line.length <= it.maxLength && it.regex.matches(line) }`）。
本节是"改动前必读"，所以这个顺序按最新形态写：

- **判空必须排在 `line.last()` 之前**。空段落与纯空白段（TXT 里都很常见）trim 后是空串，此时 `last()`
  抛 `NoSuchElementException`——**这是崩溃而非误判**。把判空移到句末守卫之后、或把守卫内联回调用处的循环，
  都会静默重新引入这个崩溃面。由 `handles empty and blank paragraphs without crashing` 钉住。
- **`line.length <= it.maxLength` 排在 `it.regex.matches(line)` 之前只是为了省求值**，`&&` 的短路顺序
  在**性能上**承重（本类对每个段落都会走一遍），在**结果上**不承重——反过来写结果一样。实测
  **0 条测试依赖该次序**。别把它记成正确性约束。
- **新增模式不得把守卫写进正则内部**——那样会给后来者留下绕过的口子。判空与句末两道守卫在模式匹配
  **之前**统一施加，对全部 `HEADING_PATTERNS` 等效生效；长度守卫则**刻意逐条**施加（见 §3.2.1）。

### 3.6 `firstLineOf`：入参"不含 `\n`" ≠ "保证单行"

`firstLineOf(raw) = raw.trim().substringBefore('\n').trim()`。两个实测细节：

- Java 正则的 `.` 还会跳过 `\r`、`\u0085`(NEL)、`\u2028`(LS)、`\u2029`(PS)，而 `firstLineOf` 只按 `'\n'` 切
  → 含这些字符的段落带着行终止符进 `isHeading` → **全部模式失配 → 漏切**。
- 反过来 `\u000B`(VT) 与 `\u000C`(FF) **不是** Java 的行终止符，`.` 会匹配它们 →
  **匹配成功、`Chapter.title` 里带上控制字符**。
- 附带实测：`\u0085` 连 `Character.isWhitespace` 都是 `false`，所以首尾的 NEL **连 `trim()` 都不认**。

经 `TxtParser` 这些情形不可达（`splitParagraphs` 归一 `\r\n`/`\r`，其余在中文 TXT 里近乎不存在），
但 `split` 是 public 且直接吃 `List<String>`，所以**别当成"入参一定干净"**。按裁决**只记录、不修**。

`trim` 是承重的：`substringBefore('\n')` 会留下标题后的尾随空格，不 trim 则 `Chapter.title` 带着看不见的
空格进目录（变异 S2 单独打红）。

### 3.7 已知边界清单（全部实测确认）

**结构性上界（不是可补的漏洞）**

1. **标题若不在段落首行，本类永远看不见它。** 实测 `上一章完\n第二章 乙` → **0 章**（连 sentinel 都没有，
   直接走固定分节回退）。修复前同样漏（整段失配），**不是回归**；但"只看首行"把这个盲区**固化**成了设计约束：
   将来在本类里加多少守卫或模式都不会覆盖它。**正解在分段阶段**（让 `TxtParser` 区分"段内硬折行"与
   "标题后换行"），不在这里。由 `KNOWN LIMITATION - a heading that is not on the first line is never seen` 钉住。

**误判（假阳性：多出假章节）**

2. **硬折行正文以标题模式开头会被误切。** 触发条件是"**首行**末字不在 `SENTENCE_END_CHARS` 里"，
   **不是**"句号落在下一行"——断在逗号处（`第一章讲的是风雪山神庙，\n的故事。`）一样误切，而断在逗号或
   无标点处比断在句号处常见得多。中英文模式都中招（实测英文首行 `"Chapter 1 was the best of"` 25 字命中）。
   由 `KNOWN LIMITATION - hard-wrapped body text starting with a heading pattern is miscut` 钉住。
3. **目录页导致章节翻倍**，且前半个目录全部指向目录页。实测
   `["第一章 初见","第二章 重逢","正文分隔","第一章 初见","内容","第二章 重逢","内容"]` →
   4 章：`0:第一章 初见, 1:第二章 重逢, 3:第一章 初见, 5:第二章 重逢`。**这是判断为最高频的真实失效模式**，
   而现有两道守卫（独占一行 + 长度上限）**在原理上就防不住它**——目录行本来就满足这两条。
   要处理需要额外信号（"连续 N 段都是标题"判为目录区、或标题间正文段数中位数异常）。
4. **短对话误切**：实测 `"第三章 我还没写完呢。"` 若不以句末标点结尾就会被切。现有防护的边界是
   "段首 + 短"，不是"真的是标题"。
5. **段首以 `第N集` 开头的正文会被误切成卷标记**，且误切窗口是 **60 字**而不是 30
   （`^第[数字]+集.*$` 独享 `MAX_VOLUME_HEADING_LENGTH`，见 §3.2.1）。典型形状是
   `第二集团军…` 这类。真实语料里**没有观测到**该形状的正文，所以这份风险是**未测量、不是零**——
   这也是它作为"已知边界"而不是"已知 bug"留着的理由。由
   `KNOWN LIMITATION - body text starting with 第N集 is miscut as a volume heading` 钉住。

**漏切（假阴性：目录空洞或整本退化）**

6. **繁体/大写数字**：`第壹章`/`第贰章` 全部漏切（实测整本 `n=1`）。
7. **手工空格分隔**：`第 一 章 初见` 漏切（`第` 后紧跟空格）。
8. **裸序号式标题完全不支持**：`一、初见`、`1. 开端`、`01 开端`、`(一)` 实测全部退化成固定分节。
   **退化不报错、不异常**，用户看不出是解析失败还是这本书本来就没目录。
9. **标题与副标题分行**：`第一章`（独占一段）+ 章名在下一段 → 章节位置对，但标题只剩 `第一章`，
   目录里一排"第一章 / 第二章"没有章名。
10. **`MAX_HEADING_LENGTH = 30` 对英文偏紧**（§3.2）。`Chapter One`（英文数字）与 `Chapter IV`（罗马数字）
   也不匹配。

**已确认不是问题的（实测）**：全角冒号 `第一章：初见`、顿号 `第一章、初见`、标题前缩进空格、
正文引用 `如前文第三节所述。`、`第1024章`、`CHAPTER 27`。

**命名瑕疵（未修）**：有真实章节时 sentinel 标题是 `"第 1 节"`，目录会长成
`第 1 节 / 第一章 开始 / …`，与其余条目命名体系不一致，看起来像 bug。

### 3.8 取首行丢掉了哪些覆盖（"代价是真实的，不是零"）

这一节是 §7.2 那个修复的代价核算，单独列出来是因为**它的第一版论证是错的，错误论断留了墓碑**：

早期 KDoc 写着"修复前这种形态是被整段失配**顺带**挡住的，不是守卫在起作用"——**那句话是错的，实测推翻**：

- `SENTENCE_END_CHARS` 的**段级作用域是明写出来的设计**（Task 5 的 KDoc 原话是"候选**段**以这些字符结尾时
  一律不判为标题"）。对 `第一章讲的是风雪山神庙\n的故事，读起来很有意思。`（整段 24 字、末字 `。`），
  修复前**先短路在段级句末守卫上，三条正则根本没被求值**。整段失配确实也挡得住，但它是第二道、后执行的机制。
- 只有当整段末字**不**在集合里、整段又不超长时（如 `第一章讲的是风雪山神庙\n的故事很有意思`，19 字、末字 `思`），
  修复前才真的只剩整段失配挡着。
- **`MAX_HEADING_LENGTH` 的段级覆盖同样丢了**：`第一章 甲\n` + 500 字正文（整段 506 字），修复后按首行判定
  即切出 `第一章 甲`。这一例**是期望行为**，列出来只为把"丢了哪些"记全——修复轮 2 只提了句末守卫，不完整。
  由 `length guard no longer applies to the whole paragraph` 钉住。

---

## 4. `CharsetDetector`：能力清单与"为什么不猜"

`CharsetDetector.kt`（对 `juniversalchardet` 的薄封装 + 一条 ASCII 归一）

### 4.1 探测器实测返回值（判据的事实基础，不是推断）

| 输入 | `UniversalDetector.detectedCharset` 原始返回 | `detect()` 结果 |
| --- | --- | --- |
| 中文 GBK（85 字节）/ 加长版（850 字节） | `"GB18030"` | GB18030 |
| 同文本 UTF-8 / UTF-8+BOM | `"UTF-8"` | UTF-8 |
| 繁体 Big5 | `"BIG5"` | BIG5 |
| `"hello world"` 纯 ASCII（长英文段落同样） | **`"US-ASCII"`** | UTF-8（归一） |
| **无 BOM** 的 UTF-16LE / UTF-16BE | **`null`** | UTF-8（回落） |
| 带 BOM 的 UTF-16LE | `"UTF-16LE"` | UTF-16LE |
| 空数组 | `null` | UTF-8 |

- **ASCII 归一用 `Charset` 对象相等**而不是字符串比较，顺带覆盖 `"ASCII"`/`"ANSI_X3.4-1968"`/`"ISO646-US"`
  等别名。ASCII 是 UTF-8 的严格子集，逐字节解码结果相同，归一后下游只需处理一种"默认编码"。
- **Big5 是 juniversalchardet 白送的**，本类没有任何针对性代码。**改动探测链路（加编码白名单、加名称映射、
  换探测库）时务必确认它还在**，否则繁体书会整本乱码。由 `detects Big5 encoded traditional chinese text` 锁定。

### 4.2 无 BOM 的 UTF-16：曾经实现过，实测后**回退**

这是本层最完整的一条"曾经打算 X、实测发现 Y、所以改成 Z"。

**曾经打算（并且真的写了约 90 行）**：探测器返回 `null` 时补一层本地 UTF-16 嗅探——
(a) 要求字节数为 ≥4 的偶数且含 NUL；(b) 按 LE/BE 各严格解码一次（`CodingErrorAction.REPORT`），
算"像正文的字符"占比，分差 ≥ 0.20 且最高分 ≥ 0.95 时按得分判定；分差不足时看 NUL 落点奇偶（3:1 才下结论）。

**实测发现（三条，按分量排序）**：

1. **它会伤害主用例。** 去掉"必须含 NUL"那道门禁后，短 GBK 片段 `"山神庙记"`（8 字节）按 UTF-16BE 解码的
   "像正文"占比是 **1.00** → 只靠得分法会把它误判成 UTF-16BE，**整段乱码**。也就是说该启发式与 GBK 的
   字节分布**真的会冲突**，当时挡住它的只是一道**用同一批样本标定出来的**门禁。GBK 恰恰是本项目 TXT 场景里
   最常见、最不能出错的编码——**拿它的识别率去换一个罕见格式，风险方向是反的**。
2. **无 BOM 的 UTF-16 文本文件在真实世界里近乎不存在。** UTF-16 基本是 Windows 生态的产物，而 Windows 上写
   UTF-16 的工具（记事本、PowerShell 重定向等）都会写 BOM。简报那条用例之所以无 BOM，是因为它用
   `sample.toByteArray(Charsets.UTF_16LE)` 构造——**这是测试构造方式的产物，不是真实文件的形态**。
   原来的实现是在为一个测试的人工构造买单。
3. **spec 第 5 章给的正解是产品开关，不是更聪明的启发式**：探测不准时让用户在阅读页手动切换编码、立即重排
   （M5 外观设置面板）。

**所以改成 Z**：删掉嗅探器（净 -89 行），无 BOM 的 UTF-16 一律回落 UTF-8，并把三条理由同时写进 KDoc 与
`bomless UTF-16 falls back to UTF-8 rather than guessing` 的注释——将来的人会先撞到测试和注释。
**M1 阶段这类书读不了，属于有意分期，不是缺口。**

嗅探期间的两条实测数据仍有参考价值（说明"字节序判定"本身有多难）：

- 中文 UTF-16LE 样本 `nulEven=1, nulOdd=1`——**奇偶纯度假设被证伪**（`一` U+4E00 低字节 0x00 贡献偶数位 NUL，
  空格 U+0020 贡献奇数位）。
- 纯西文无 BOM UTF-16LE：`scoreLE=1.00, scoreBE=0.95`，**分差 0.05 不足以判定**（BE 把 `'C'`=`43 00`
  读成 U+4300，是已分配的汉字，照样"像正文"）。

### 4.3 不负责剥 BOM

`detect` 只返回 `Charset`。带 BOM 的 UTF-8 被识别为 UTF-8 后，`String(bytes, UTF_8)` 首位**仍会留下 U+FEFF**
（实测确认）。剥 BOM 是读取/解析层的责任，由 `TxtParser.parse` 的 `removePrefix("\uFEFF")` 接住。

**这个 `removePrefix` 是承重的**：删掉后两条 BOM 用例变红，且断言**落在 `chapters` 上**——因为 BOM 残留的
真实危害是首段变成 `"\uFEFF第一章 …"`、章节正则的 `^` 当场失配、**整本书的第一章从目录消失**。
断言钉的是后果而不是现象。

### 4.4 其它记录

- **性能**：全量扫描无上限，实测 1MB/5MB/20MB = **32/90/180 ms**，不构成性能问题；加截断是负收益（deferred）。
- **`detector.reset()` 是死代码**（局部变量随即丢弃），来自简报原文，无害保留（deferred）。

---

## 5. `TxtParser` 与 `sniff`：三条判据、三个不同的问题

`TxtParser.kt`

### 5.1 `BookParser.sniff` 的契约与**调用方义务**

`sniff` 只回答"这是不是本实现负责的格式"，**不回答"这本书收不收"**：

- **不看扩展名**——网络来源的文件扩展名经常是错的。
- **不看大小上限**——超限文件依然是文本。让 `sniff` 因为大小返回 `false`，用户会看到**假的失败原因**
  （"格式不支持"），而真正的原因是文件太大。收编策略由 `parseMeta`/`parse` 抛 `BookTooLargeException` 表达。
  由 `sniff still recognizes an oversized file as text` 钉住（变异 M15：给 sniff 加大小守卫 → 该用例变红）。
- **但它确实看一个大小：0 字节直接拒。** 两者不矛盾，判据不同：**上限**是收编策略（是文本、但这一版读不下），
  **0 字节**是"这里没有内容可读，连格式都无从谈起"。

> **调用方契约（硬性）**：**必须在 `parse` 之前调用 `sniff`；`false` 必须变成一个错误态，但不能是
> 单一的错误态**——`false` 要先经过一次**独立的成因分类**，再抛对应的异常（每个异常的 message
> 面向用户、可直接展示）。
>
> **为什么不能直接 `false ⇒ UnsupportedBookFormatException`**（这是 `de389cd` 修掉的 bug，不是
> 假想）：`sniff` 因**三个互不相关的成因**返回同一个 `false`——**不是常规文件** / **零字节** /
> **内容不像文本**。把这个 `Boolean` 直接映射成"格式不支持"，点开一本刚被删掉的书的用户会看到
> "内容不像文字"，即**说错**，而不只是不够具体。
>
> **分类必须发生在 `sniff` 之后，不是之前。** 放在之前 = 把 `sniff` 的前置条件复制一份出来，两处
> 判据会各自漂移；而且会打红 `AppNavigatorTest` 里 6 条**不落盘**的时序用例（那些用例用替身解析器
> 与只当"名字 + 身份"用的 `File`，前置闸会去摸磁盘）。现在的形态是 `AppNavigator.whyItCannotBeOpened`
> ——`sniff` 已经说了"不收"，它只回答"**为什么**不收"，每个分支都是关于这个文件**独立重新求值**
> 的事实，所以最坏的退化是新的拒收原因落到 `else` 上被说成"内容不像文字"（不够具体），说不出假话。
>
> **哨兵**：`the sniff gate cannot tell these three apart - hence open classifies first` —— 它断言
> 这三种输入 `sniff` 全都返回 `false`，也就是"闸门自己分不出来，所以 `open` 必须先分类"。
>
> **分类是可扩展的，不要把它记成"恰好三类"。** 当前 `whyItCannotBeOpened` 给出三类
> （`BookFileMissingException` / `EmptyBookFileException` / `UnsupportedBookFormatException`），
> 但这只是"今天已知的成因数"。谁给 `sniff` 加新的"非内容"拒收原因（不可读、权限不足……），要同时
> 在那条哨兵用例里补一行、在 `whyItCannotBeOpened` 里补一个分支。
>
> **⚠️ 而"错误分类"这个体系有两个投放点，别把它们混成一处：**
>
> | 投放点 | 类数 | 判据在哪 | 类 |
> | --- | --- | --- | --- |
> | `sniff` **之后** | 三类 | `whyItCannotBeOpened`（重新求值文件事实） | `BookFileMissingException` / `EmptyBookFileException` / `UnsupportedBookFormatException` |
> | `parse` **之后** | 一类 | `AppNavigator.open` 里 `if (book.blocks.isEmpty()) throw …` | `BlankBookFileException` |
>
> 第四类（`4cd0021` 加的）：**`BlankBookFileException`**，文案「这个文件里没有可读的文字，它可能
> 只包含空格和换行。」判据在 `open` 里 `parse` **之后**、`bookIdOf` **之前**。它回答的是**第三个
> 问题**——`sniff` 判"收不收"、`whyItCannotBeOpened` 判"拒收了该怎么说"，都不回答"解出来还剩不剩字"。
>
> - **为什么不复用 `EmptyBookFileException`**：那一类的文案会对一个 11 字节的文件声称"0 字节"，
>   那是**假话**；两者的判据也确实不同（一个问"文件有没有字节"，一个问"解出来有没有字"）。
> - **为什么在 `bookIdOf` 之前**：顺带继承"被拒收的文件不白算一次全量 SHA-256"这条性质（同 32MiB
>   守卫的理由，见 `android-layout-and-reader-ui.md` §3.9 第 1 条的四件事顺序），
>   于是哨兵能多断一条 `hashedFiles` 为空。
> - **为什么不放进 `sniff` / `looksLikeText`**：那是"扩展判据"，`looksLikeText` 已两次裁掉那个方向
>   （§5.4）；而且 `sniff` 只看前 4096 字节，"整份解出来还剩不剩内容"只有拿到 `parse` 的产物才知道。
>
> 触发它的**第一种**输入是只含空白字符的 `.txt`（换行 / 空格 / 制表符任意组合）——
> `TxtParser.splitParagraphs` 滤掉空白段落，于是解出 0 块 0 章。哨兵、症状与那条用例
> "先断言夹具前提"的写法见 `android-layout-and-reader-ui.md` §3.10。
>
> **这道闸顺带挡住的第二种输入：3 字节的纯 UTF-8 BOM 文件（`EF BB BF`）。**
> 它不是 0 字节、`looksLikeText` 走**字节**口径（不是 `FF FE`/`FE FF`，NUL 比例 0）⇒ `sniff` 放行；
> 而 `detect` 返回 `UTF-8`、解码后正好只剩一个 U+FEFF、被 `parse` 的 `removePrefix("﻿")` 剥掉
> ⇒ 文本为空 ⇒ **`blocks = 0`** ⇒ 被本闸拒收。
> **口径声明**：这一条由文档收口轮用 JVM 探针实测（`juniversalchardet 2.4.0`，与 `:book-core` 同一
> 依赖坐标；只跑探测/解码链，未跑 Gradle），**但仓库里没有对应用例**——
> 它是"这道闸顺带覆盖了什么"的记录，不是被钉住的契约。要钉就再加一条 `.txt` 只写 3 字节 BOM 的用例。
> ⚠️ 别把它与**裸 UTF-16 BOM**（2 字节 `FF FE`）搞混：那一支 `detect` 报 `windows-1252`，
> 解出 **1 块**乱码，**这道闸挡不住**（§5.7）。同样"只有一个 BOM"的文件，两种编码的结局相反。
>
> 因为 `parse` **不负责**判定格式，也**不保证**在非文本输入上抛异常：`String(bytes, UTF_8)` 把不可解码
> 字节换成 U+FFFD，而 **U+0000 在 Java 里不算空白字符**、活过 `trim`/`filter`，于是一个 NUL 密集的二进制
> 改名成 `.txt` 会被解析成**一本乱码书**（实测 **608 块 / 4 个"第 N 节"**），一路开到阅读页，**没有任何
> 错误信号**。spec 第 5 章要求解析失败必须分类，"格式不支持"这一类只能由 `sniff` 给出。
>
> 这条不是理论：M1 早期 `AppNavigator.open` 确实没调 `sniff`，验收标准里那条"坏文件显示错误提示"当时
> **不可达成**，是加固轮补上约 3 行才成立的。详见 `verification-methodology.md` §5 第 6 条。

`UnsupportedBookFormatException` 与 `BookTooLargeException` 都继承 `IOException`（上层"文件打不开"的路径
能自然接住），且都自带面向用户的中文 message。两者是 spec 要求的分类里**两个不同的类**，消息刻意说不同的事。
`sniff` 自己返回 `Boolean` 而不抛异常，是因为 **M2 的导入通道要遍历候选解析器**，那里 `false` 不是错误；
只有"所有解析器都说不是"才是错误。

### 5.2 大小守卫：`MAX_FILE_SIZE_BYTES = 32 MiB`

```kotlin
const val MAX_FILE_SIZE_BYTES: Long = 32L * 1024 * 1024
```

**为什么需要上限**：`parse` 一次性 `readBytes()` 读完整本书。这是**有意的**——`ParsedBook` 本身就持有
`blocks: List<Block>`，全书文本无论如何都常驻内存；在"块流落盘 + 滑动窗口加载"那套缓存架构（spec 第 5 章，
排期 M5）出现之前，分块**读取**买不到任何东西，只会徒增复杂度。

但一次性读的峰值内存约为文件大小的 **3 倍**：原始 `ByteArray` + 解码后 `String` + 切好的 `blocks`
（Kotlin `String.split` 产出的子串**不共享**底层数组）。Android 单应用堆上限远低于设备物理内存，
**没有守卫就是直接 OOM 崩溃**。

**为什么是 32 MiB**：UTF-8 中文约 3 字节/字，32 MiB ≈ 1060 万字（约 10 部三国演义），真实电子书远在其下；
按 3 倍峰值算约 96 MB，仍在常见堆上限内。

> ⚠️ **这个数字是估算，不是实测**（3× 峰值同样是估算）。KDoc 已标注 M7 真机阶段用实际堆上限与大文件解析的
> 内存采样重新标定。**不要把它当成量出来的阈值。**

四条实现约束，逐条有用例：

1. **守卫必须在 `readBytes()` 之前执行**，否则内存已经吃下去了，抛异常也救不回来（全类只有一条 `readBytes` 路径）。
2. **`>` 而不是 `>=`**：恰好等于上限的书应当放行。由 `parse accepts a file exactly at the size limit` 钉住
   （变异 M13 → 变红）。
3. **`parseMeta` 施加同一道守卫**：如果 `parse` 会拒收这本书，导入阶段就该失败，而不是让书库里多出一张
   **永远打不开的卡片**。由 `parseMeta rejects the same oversized file as parse` 钉住。
4. **上限参数化只为可测**（真造 32 MB 文件跑测试既慢又没必要）。生产代码一律用无参构造，默认值本身由
   `default file size limit is 32 MiB` 单独钉住，避免"有个可注入口子"演变成"默认值被人顺手改了也没人发现"。

**"守卫有没有架空既有用例"的双向自查结论**（方法学见 `verification-methodology.md` §2）：
删守卫 → 只有 3 条守卫用例变红，其余 15 条一条不动；把**生产默认值**改成 `0L`（守卫对一切文件触发）→
**所有用默认构造的内容类用例全红**、6 条注入小上限的守卫用例全绿。前者证明守卫没接管别的判定，
后者证明守卫**在执行路径上、不是死代码**，且可注入参数与生产默认值互相隔离。

**已知缺口**：守卫用 `file.length()`，存在 **TOCTOU** 与非常规文件缺口——检查与 `readBytes()` 之间文件被换大、
或 `length()` 返回 0 的伪文件（管道、部分 `content://` 落地文件）会放行。若将来直接解析 SAF 流，
守卫需改成边读边计数。

### 5.3 `looksLikeText`：一个阈值、两种"什么算一个 NUL"的口径

```kotlin
private const val NUL_RATIO_THRESHOLD = 0.3f
```

- **判据是 `ratio < THRESHOLD ⇒ 文本`**，所以**恰好等于 0.3 判为二进制**。早先 KDoc 写的是"超过这个比例即
  判为二进制"，与代码差一个边界，已更正为"达到"。（同文件对大小守卫的 `>` vs `>=` 是逐字交代过的，这里不该更松。）
- **阈值 `0.3` 是拍的**（来自简报原文），**没有任何报告重新标定过它**。边界本身**没有专门用例**——
  阈值是启发式的，恰好落在 0.3 的真实文件没有意义，不为它造一条。方向由
  `looksLikeText rejects empty input` 顺带钉住（`NaN < 0.3f` 为 false ⇒ 空输入判二进制）。
- **两种口径**：
  - 文件头以 `FF FE` / `FE FF` 开头（UTF-16 BOM）→ 按 **16 位码元**统计，只有 `0x0000` 码元才算；
  - 其余情况 → 按**字节**统计。
  两种口径**共用同一个阈值**。理由与实测见 §7.1。
- **`b0`/`b1` 两个条件都要判**，且刻意**不叫 `hi`/`lo`**：哪个字节是高位取决于字节序。只判 `b0` 会退化成
  "半个字节序"的判据——BE 的 ASCII 文本（`b0` 恒为 `0x00`）会被整段算成 NUL 而被拒（变异 R3 实测只打红 BE 用例，
  正是这个命名误导查出来的）。而"两个字节都为 0"这个条件本身与字节序无关，故 LE/BE 共用此分支。
- **`units == 0 → true`**（只有 BOM、没有正文）：**就这几个字节而言字节构成无可指责**，放行。
  **与 `sniff` 对 0 字节文件返回 `false` 不矛盾**：`sniff` 问"这个文件值得往下走吗"，`looksLikeText` 问
  "这段字节像文本吗"。所以 2 字节的纯 BOM 文件过得了 `sniff` 的门（`length() != 0`）再被放行；
  0 字节文件在 `sniff` 就被拦下，`looksLikeText` 那条 `head.isEmpty() → false` 因此**不可达**（仍自有用例）。
  ⚠️ **早先这里（以及源码注释里）写的是"一个合法的空 UTF-16 文本文件"，那句话对下游不成立，`4cd0021`
  已改。** 放行没错，但它解不成空文本：`detect` 报 `windows-1252` ⇒ 一本 **1 块**的乱码书。见 §5.7。
- ⚠️ **"`units == 0 → true` 改成 `return false` 无任何用例变红（deferred minor）"这句话是错的，本轮
  按源码判读推翻。** `looksLikeText accepts a file that is nothing but a UTF-16 BOM` 的三条断言
  （`utf16LeBom`、`utf16BeBom`、`utf16LeBom + 0x41`）**全都**落在 `units == 0` 这一支上
  ——2 字节 / 3 字节输入的 `units` 分别是 0 和 `(3-2)/2 = 0`——改成 `return false` 它必红；
  `4cd0021` 新增的 `KNOWN LIMITATION - a bare UTF-16 BOM becomes a one block mojibake book`
  第一条断言（`parser.sniff(file)` 为真）也会跟着红。**所以那一行是有哨兵的**，别当 deferred minor。
  > **这条错在哪值得单记**：那条测试写于 `b0ce010`（当时 BOM 码元分支还不存在，它走的是**字节**口径），
  > 而 `bd45f96` 加进码元分支时，它**静默变成了这一行的哨兵**；两者在 `bd45f96` 就已共存，
  > 也就是说"零变红"在记下的当时**已经**是假的。这是"测试可以静默**获得**覆盖"这一形态，
  > 与 `verification-methodology.md` §4「测过，但前提变了」同族，见那一节。
  > 判读依据是当前源码的代码路径，**本轮没有重跑这次变异**（合并前不动源码、不跑 Gradle）。
- **`readBytesUpTo` 而不是单次 `read(buf)`**：单次 `read` 允许短读，缓冲区尾部残留的填充 0 会被当成 NUL
  **既进分子又留在分母（双重放大）**，可能把正常文本误判成二进制。
  **诚实记录**：把 `copyOf(read)` 改回 `buf`（复原短读 bug）**无任何用例变红**——本地常规文件上 `read(4096)`
  稳定返回 4096，该分支不可达。截断**为什么必要**现在有测试（`looksLikeText judges only the bytes actually read`），
  截断**动作本身**仍只有代码审阅背书。

### 5.4 两条 **KNOWN LIMITATION**（假阳性方向）：它们是故意的，不是待修的 bug

> 本小节只管**假阳性**（判据太宽）这一族的两条。`4cd0021` 之后 `TxtParserTest` 里还有另外两条
> `KNOWN LIMITATION`，管的是"判据与探测器不对齐"与"放行后下游解出乱码"，见 **§5.7**。
> 数"一共几条 KNOWN LIMITATION"的时候别只看这里。

`sniff` 的假阳性由两条命名以 `KNOWN LIMITATION -` 开头的用例**看管着**：

| 用例 | 位置 | 钉住什么 |
| --- | --- | --- |
| `KNOWN LIMITATION - sniff mistakes ASCII-dense binaries like PDF and JPEG for text` | `book-core/src/test/kotlin/.../TxtParserTest.kt:329` | 判据层的假阳性现状 |
| `KNOWN LIMITATION - an ASCII dense binary renamed to txt still opens as a book` | `app/src/test/java/tech/illusion/inkspace/AppNavigatorTest.kt:445` | 同一现状走完整 `AppNavigator.open` 路径 |

**它们断言的是"现状为宽松"，所以把判据收紧会让它们变红**——实测：把 `NUL_RATIO_THRESHOLD` 从 `0.3` 收紧到
`0.1`，**恰好红这两条**；给 `sniff` 加一条 `%PDF` 魔数拦截（变异 R9），也是它们变红。

> **这是有意的提醒机制，不是回归**。谁将来要升级判据，请**连注释一起改**，别把断言调宽松。

**为什么刻意不升级判据**（理由被替换过一次，看清是哪一版）：

- ❌ **过期的理由**（别再照它推理）：早先 KDoc 写"M1 的实际调用路径按扩展名筛 `.txt` 后直接 `parse`，
  **根本不经过 sniff**；真正依赖 sniff 的是 M2 的导入通道"。前半句现在**不成立**——`AppNavigator.open`
  已在 `parse` 之前调 `sniff`。
- ✅ **现行的理由（正面的那一条）**：加强判据的收益是挡住 PDF/JPEG 改名这种边角输入，代价是拿
  "GBK/Big5 短片段被判成不可解码"这类**假阴性**去换（`CharsetDetector` 那条 UTF-16BE 得分 1.00 的实测就是同构的），
  而假阴性的后果是**正常的书打不开**，方向比假阳性更糟。这是本项目已两次裁掉的那类投机复杂度。

**另一处对称的假阳性：伪 BOM。** 二进制文件若恰好以 `FF FE` 开头就会走码元分支，NUL 只在奇数偏移出现的
**对抗性构造**能绕过统计。真实二进制的零填充是 2 字节对齐的，仍会被抓住（由
`sniff rejects binary that merely starts with a UTF-16 BOM` 钉住），但**这条判据防误选，不防伪造**。

### 5.5 ⚠️ 那两个 NUL 比例数字（0.000 / 0.141）**不可外推**

`TxtParserTest` 的 KDoc 里记着"PDF 头 NUL 比例 0.000、JPEG JFIF 头 0.141"。加固轮逐字节复算确认：
`pdfHead` **0/64 = 0.000**、`jpegHead` **9/64 = 0.1406**——**这是那两个夹具（各 64 字节文件头）的性质，
不是 PDF/JPEG 的性质**。真实完整 JPEG 上游实测 **0.0249**，因为 JFIF 头那 64 字节的 NUL 密度远高于后面
几十 KB 的熵编码数据，**截头会系统性高估**。

把 0.141 当成"JPEG 的 NUL 比例"会得出"阈值降到 0.1 就能挡住 JPEG"这个**错结论**（对夹具成立，对真 JPEG 不成立）。
§5.4 里"收紧到 0.1 恰好红两条"的实测正是这个错结论的演示：它挡住的是**夹具**。

**这两个数字不得用来调 `0.3` 阈值。**

### 5.6 `splitParagraphs` 的双模式判据（已知会选错）

有空行时按空行分段；整篇没有空行时（很多中文 TXT 是这样）退化为按行分段。判据是"空行模式切出的段数 > 1"，
即**只要全篇存在哪怕一个空行**就走空行模式。

两个方向的已知错判：

- **混排文本**：整篇每行一段、中间偶然夹了一个空行的 TXT → 被切成**两个巨型段落**而不是逐行段落。
- **同一判据的另一面**：全书只有一个自然段但硬换行的文本 → `byBlankLine.size == 1` → 回落按行模式 →
  **一段变 N 段**。

真实 TXT 里两种风格通常不混用，故先接受。**改进方向是比较两种模式的段数/段长分布，而不是看有没有空行。**

行尾归一：`\r\n` 与孤立 `\r` 都归一成**单个** `\n`。因此 `\r\n\r\n` 与 `\r\r` 是段分隔，
而**末尾单个 `\r\n` 是段内换行**——这条被 `normalizes CRLF and lone CR line endings` 显式钉住
（它同时断言"任何块里都不残留 `\r`"）。

### 5.7 另两条 **KNOWN LIMITATION**（`4cd0021` 新增）：把 §7.1 的两条边界变成可执行文档

这两条与 §5.4 那两条**不是一族**：§5.4 钉的是"判据太宽"（假阳性），这两条钉的是"判据与探测器
**不对齐**"和"放行之后下游解出来不是预期的东西"。

| 用例 | 钉住什么 |
| --- | --- |
| `KNOWN LIMITATION - sniff rejects BOM-marked UTF-32 that the detector decodes fine` | `sniff=false` 但 `detect=UTF-32LE`、`parse` 解得对；同时用最后两条断言钉住**无 BOM 那一支是对齐的**（`looksLikeText=false` + `detect=UTF-8`），防止有人照着"UTF-32 都能解"的错印象去改判据。数据与机制见 §7.1 |
| `KNOWN LIMITATION - a bare UTF-16 BOM becomes a one block mojibake book` | 2 字节的裸 `FF FE`：`sniff=true`（`units == 0` 那一支）、`detect=windows-1252`、`parse` 解出 **1 块**内容为 `ÿþ`（U+00FF U+00FE）的乱码书 |

**第二条的完整真相要一起记**（三步，缺一步就会得出错结论）：

1. `looksLikeText` 对 `units == 0` 返回 `true` —— 就那 2 个字节而言无可指责（§5.3）；
2. **但 juniversalchardet 要多于一个裸 BOM 才判得出 UTF-16**，实测 `detect(FF FE)` 返回
   `windows-1252` ⇒ `parse` 里那句 `removePrefix("﻿")` **从不生效**（它剥的是解码后的 U+FEFF，
   而这里两个 BOM 字节被当 latin-1 正文解成了两个字符）；
3. ⇒ 解出来是 **1 块**乱码，**所以 `AppNavigator` 那道 `blocks.isEmpty()` 新闸门也挡不住它**
   （块数是 1 而不是 0）。用户确实能打开它、看到一页乱码。

**对照记住"同样只有一个 BOM，两种编码结局相反"**：3 字节的纯 **UTF-8** BOM 文件 `detect` 报 `UTF-8`、
BOM 被剥掉 ⇒ **0 块** ⇒ 被 `BlankBookFileException` 挡住（§5.1）；2 字节的裸 **UTF-16** BOM
`detect` 报 `windows-1252` ⇒ **1 块**乱码 ⇒ 挡不住。差别不在"有没有 BOM"，而在**探测器认不认得**。

> **口径**：本节四个 `detect` 值（`windows-1252` / `UTF-32LE` / 无 BOM UTF-32 回落 / 纯 UTF-8 BOM）
> 都在文档收口轮用 JVM 探针独立复核过一遍（`juniversalchardet 2.4.0`，未跑 Gradle），与用例断言一致。

**两条都刻意不修**：改 UTF-32 那条要给 `hasUtf16Bom` 加 UTF-32 BOM 分支或按 32 位码元再数一遍，
而这一档编码本仓库连一个真实样本都没有；改裸 BOM 那条要动探测/解码链（例如"裸 BOM 直接当 UTF-16
处理"），风险大于收益。两条钉的都是**现状**：谁将来修好了，用例会变红——那时请连注释一起改，
不要把断言放宽（同 §5.4 的提醒机制）。

---

## 6. `humanSize` 与错误消息（小但用户可见）

- 1 MiB 以上用 MB 显示，以下直接报字节——小文件报 "0.0 MB" 对用户毫无信息量。
- `BookTooLargeException.message` **带文件名**，`UnsupportedBookFormatException.message` **刻意不带**：
  展示层 `openFailureMessage` 已经拼了"无法打开《书名》："的前缀。`fileName` 仍保留为字段，
  供 M2 的导入通道汇总"哪些文件被拒了"。
- 已知瑕疵（未修）：`1024*1024` 是 MiB 却显示为 "MB"；"字节"分支在生产默认值下不可达。

---

## 7. 两个跨模块"各自正确、合起来是错的" bug

这是本层最贵的知识。两个 bug 都是在**两套单模块测试全绿时**才被发现的——发现它们靠的是
"跨着两个模块的契约构造输入"，而不是各测一边。签名形状与其它实例见 `verification-methodology.md` §6。

### 7.1 `sniff` 的 NUL 比率判据拒掉了 `CharsetDetector` 明确支持的编码

**各自正确的两半**：

- `CharsetDetector` 按契约支持"带 BOM 的 UTF-16"，并有专门用例钉住；
- `looksLikeText` 按**字节**口径统计 NUL、阈值 0.3，对二进制是正确的判据。

**合起来的后果**：UTF-16 的每个 ASCII 字符自带一个 `0x00` 字节 →

| 输入 | 字节口径 NUL 比例 | `sniff` | 而 `detect`/`parse` |
| --- | --- | --- | --- |
| 带 BOM 的英文 UTF-16 | **0.497**（审查测；实现者用另一个夹具 `"Chapter 1\n\nOnce upon a time"` 测到 **0.482**） | **false** | `detect=UTF-16LE`，`parse` 产出**正确的 4 段 2 章** |
| 中文 UTF-16 夹半角标点/数字/英文 | **0.43** | **false** | 正常 |
| 只有 10 个字符的短中文 UTF-16LE | **0.20** | true（贴着阈值走） | 正常 |
| 长篇中文正文 | 0.02 量级 | true | 正常 |

于是上层报**"格式不支持"**——**静默撤销了另一个模块已用专门用例钉住的契约**。

**比最初披露的更广**：`sniff` 只看前 4096 字节 ≈ 2048 个 UTF-16 字符，所以**中文 UTF-16 小说只要开头有
英文书名页、译者说明、下载站 URL 或版权声明，整本书就会被拒**。M1 要打开的正是真实网络来源的小说。

**修法**：先查 BOM，有 UTF-16 BOM 时按 **16 位码元**统计 NUL（只有 `0x0000` 码元计入），阈值 `0.3f` **未动**。

**为什么开关是 BOM 而不是启发式**：`CharsetDetector` 恰好也只认带 BOM 的 UTF-16（§4.2）。两者用同一个开关，
`sniff` 放行的范围就与探测器**解得开**的范围**在 UTF-16 这一档上对齐**，不会各自漂移。
（⚠️ 早先这里与源码 KDoc 都写"**严格**对齐"，`4cd0021` 已按实测弱化：**UTF-32 是已知的不对齐方向**
——探测器认得、`sniff` 拒收。见下方那张两支表与 §5.7。）
这个对齐由两条 UTF-16 用例的**第二条断言**
（`assertEquals(false, looksLikeText(body))` —— **去掉 BOM 就该被拒**）钉住：`sniff` 不该比 `parse` 更宽容。

**二进制拒识没有被削弱——证据表**：

| 输入 | 实测比例 | 判定 | 钉住它的用例 |
| --- | --- | --- | --- |
| 人造二进制 `00 01 02 00 03 00 00 04` | 字节 0.375 | **false** | `sniff accepts decodable text and rejects binary` |
| `FF FE` + 对齐零填充 60 字节（伪 BOM） | 码元 0.500 | **false** | `sniff rejects binary that merely starts with a UTF-16 BOM` |
| 空文件 / 目录 | — | **false** | `sniff rejects empty files and directories` |
| 空字节数组 | — | **false** | `looksLikeText rejects empty input` |
| 真实二进制 `/bin/ls`、`/bin/cat`、`/usr/lib/dyld` | — | **false**（原样），**前置 `FF FE` 强制走码元分支后仍 false** | 复审实测 |
| **真 UTF-32LE 文件**（BOM `FF FE 00 00` 恰以 `FF FE` 开头 ⇒ 走码元分支） | — | **false**，中英文均 false | 复审实测。⚠️ **这一行不属于"拒识没被削弱"的证据**——它是一次**假阴性**，见下方 |
| 项目验收语料 `broken.bin.txt`（65,536 B） | 0.626 | **false**（0.626 ≥ 0.3） | 语料 agent 复算 |

**⚠️ 关于 UTF-32 那一行：早先这里的结论是"UTF-32 不被支持，且会被 `sniff` 正确拒掉（不是漏判成文本）"。
那句话对带 BOM 的那一支是错的，`4cd0021` 已更正**——它把一个真实的不对齐掩盖成了"正确拒收"。
实现者对**编译后的 `book-core`** 跑 JVM 探针，两支行为不同：

| 输入 | `sniff` | `CharsetDetector.detect` | `parse` 结果 | 是否对齐 |
| --- | --- | --- | --- | --- |
| `"AB".getBytes("UTF-32LE")`，**无 BOM**，8 字节 | `false` | **`UTF-8`**（⚠️ 见下方脚注：这是**回落**，不是识别） | `A` + 3 个 NUL + `B` + 3 个 NUL 的**乱码**（8 个码点） | **对齐**（两边都读不懂，`sniff` 的 `false` 与探测器的能力一致） |
| **带 BOM** `FF FE 00 00` + UTF-32LE 正文（12 字节） | `false` | **`UTF-32LE`** | 正确解出 `AB` | **不对齐**——`sniff` 拒掉了解析器读得懂的文件 |

> **脚注（文档收口轮用 JVM 探针复核，`juniversalchardet 2.4.0`）**：无 BOM 那一支
> `UniversalDetector.getDetectedCharset()` 返回的是 **`null`**，`UTF-8` 来自 `CharsetDetector`
> 自己那句 `if (name.isNullOrBlank()) return Charsets.UTF_8` 的**回落**。
> 用例里那句 `assertEquals("UTF-8", CharsetDetector.detect(bodyLe).name())` 因此是对的，
> 但别把它读成"探测器认出了 UTF-8"——**它什么都没认出来**。这个区别在 §4.2「为什么不猜」的
> 语境下是承重的：回落是设计，不是识别能力。
> （另：那 8 个码点里的 U+0000 **在 Java 里不算空白字符**、活过 `trim`，所以"解出来是乱码"里的
> 乱码是**真有内容**的乱码——同 §5.1 那条 NUL 密集二进制的机制。生产路径上它在 `sniff` 就被拒了，
> 走不到 `parse`。）

**机制**：`hasUtf16Bom` 只看前两个字节 `FF FE`，而 UTF-32LE 的 BOM 是 `FF FE 00 00`，于是 16 位码元
循环从 `00 00` 那**半个 BOM** 开始数，NUL 码元占比约 **0.6** ≥ 0.3 ⇒ 判二进制。
**后果**：用户看到的是一个**假理由**——"它看起来不是纯文本文件"，而这恰好是本节开头那个 bug
（"`sniff` 单方面撤销另一个模块的编码支持契约"）在 UTF-32 上**尚未修掉**的同形残留。

**判据一个字节没动**（`sniff` / `looksLikeText` / `NUL_RATIO_THRESHOLD` 在 `4cd0021` 里逐字未改）
——这一点要写明，因为"扩展判据"正是 `looksLikeText` 已两次拒绝过的方向（§5.4）。两支都由 §5.7 那条
`KNOWN LIMITATION` 用例钉住。

> ⚠️ **别把这两支并成一条。** 最终审查者曾把它们合并，声称"无 BOM 的 UTF-32 也是探测器正确返回
> `UTF-32LE` 且 `parse` 成功"；实现者的探针推翻了它（无 BOM 时 `detect` 回落 `UTF-8`、解出乱码）。
> 见 `verification-methodology.md` §5。

**"新分支有没有静默架空既有用例"的三条独立证据**（这是 Task 5 的教训被制度化后的必查项）：

1. 阈值抬到 1.1（原变异重跑）→ 既有 `sniff accepts decodable text and rejects binary` **仍然变红** ⇒ 鉴别力完好；
2. 切掉 BOM 分支 → 它**不受影响** ⇒ 它走字节分支，与新分支互不干涉；
3. **强制所有输入走码元分支** → 它**变红** ⇒ 反向确认字节分支对它是承重的（那 8 字节在码元口径下没有任何对齐的
   `0x0000`，会被误判成文本）。

**实现者的一句自我更正值得抄下来**：他给"`sniff` 不看文件大小"的理由是"看了会把真错因换成假的『格式不支持』"，
而这条理由**回过头正好套在 NUL 阈值上**——同一个 `sniff` 里，一处严守"不要制造假错因"，另一处却让判据制造了
完全同类的假错因。**他没有把自己的论证推到底。**

### 7.2 段内单个 `\n` 让全书目录塌陷（Critical-2）

**各自正确的两半**：

- `TxtParser` 的"空行模式下段内单换行**原样保留**"是刚被实测钉住的正确语义（§2 第 3 条）；
- `ChapterSplitter` 用 `^…$` + `Regex.matches` 全串匹配，对"标题独占一行"也是正确的判据。

**合起来的后果**：中文网络小说 TXT 的**主流排版**是"段间空行、标题与正文首行之间只隔单换行"。于是
"标题 + 正文首行"落进**同一个段落**，段内留着 `\n`。而 `HEADING_PATTERNS` 都以 `.*$` 收尾、正则的 `.` 默认
不跨 `\n` → 用整段去 `matches` 会**整段失配** → 零命中 → **全书目录退化成固定分节回退**
（实测三章全部从目录消失，输出 `[第 1 节]`）。

而 M1 验收标准第 2 条就是"目录切分合理"，要打开的正是这类文件。

**修法**：`split` 的扫描循环改用 `firstLineOf(raw)` 做判定，`Chapter.title` 也用**同一个值**
（结构上不可能漂移；变异 S3 证明这一点有测试守着）。**`isHeading` 的函数体一字未改**——三道守卫的顺序约束、
KDoc、钉子测试因此原样有效。**块结构一字不动**，排版层与"段内硬折行"的文件都不受影响，只修目录。

**三重守卫在收窄后逐条仍然拦得住**（推演 + 实测）：

| 守卫 | 多行形态 | 首行 | 为什么仍然拦住 | 实测 |
| --- | --- | --- | --- | --- |
| 起始锚定 | `他说第一章很好\n然后走了` | `他说第一章很好` | 首行不以 `第` 开头，四条模式全失配 | ✅ 1 章（sentinel） |
| 句末标点 | `第三章 我还没写完呢。\n作者留言。` | `第三章 我还没写完呢。` | 首行**末字**是 `。` | ✅ 1 章 |
| 长度上限 | 37 字首行 + `\n（此处省略两千字）` | 同左首行 | 首行本身 > 30 | ✅ 1 章 |

注意 **`^` 与 `matches` 是互为冗余的双重锚定**（§3.4）——描述"起始锚定"时不要说成"`^` 在拦"。

**代价是真实的，不是零**：三道守卫的作用域从"段"收窄到"首行"，丢掉的覆盖见 §3.8，新引入的误切面由
`KNOWN LIMITATION - hard-wrapped body text starting with a heading pattern is miscut` 钉住。
接受这个交换的依据是 §3.3 那条严重度排序：**修掉的是全书目录塌陷，代价是稀有前提下多几条假条目，方向有利。**

**"Task 5 的既有守卫有没有被取首行静默架空"——全套变异重跑结论：没有。** 每条守卫变异都仍能打红它原本的
既有用例（长度守卫 / 句末守卫 / 句末集合 / 起始锚定 / 括号分隔符 / 裸后缀 / 升序 / `两` / 判空崩溃面 / sentinel），
新增的多行用例只是**额外**跟着红，属于同一守卫的同族覆盖。特别地，`firstLineOf` 对空段落/纯空白段返回空串，
与改动前 `raw.trim()` 一致，所以 §3.5 那个**崩溃面仍然是承重的**（把判空移到 `last()` 之后，钉子测试照样红）。

---

## 8. 分页引擎：守卫、语义、以及两个方向相反的调用方陷阱

`layout/Paginator.kt`、`layout/Page.kt`、`layout/Typography.kt`

### 8.1 `paginate` 的保证

- 返回的列表**非空**；
- 除两种"排不出任何一行"的情形外，**每一页至少含一行**。**页面永不为空是防"翻页不前进"的核心**：
  只要每页吃掉至少一行，翻页就一定在前进。
- 空页只出现在两种情形，均返回 `listOf(Page(emptyList()))`：
  1. **内容退化**：范围内没有任何可排内容（空 `blocks`、空 `blockRange`、范围完全落在 `blocks.indices` 之外、
     或范围内全是零长度块）；
  2. **视口病态**：宽或高非有限、或 `<= 0`。
- 超出 `blocks.indices` 的下标被静默跳过（区间**先 clamp 再遍历**），方便调用方直接传"当前章 ± 1 章"的粗范围。

**关于"死循环"的准确说法**（早期注释的因果是错的）：本方法所有循环跑的都是**有限序列**（`blockRange` 与 `ends`），
没有 `while (advance)` 式的推进循环，**死循环在本实现里结构上不可能**。真正的风险是**零行页面导致 UI 层翻页
不前进**，那才是 `viewport too short for even one line still yields one line per page` 钉住的东西。

### 8.2 病态输入的三处兜底，与不兜底时的实测症状

| 兜底 | 不兜底时的实测症状 | 哨兵用例 |
| --- | --- | --- |
| `viewport.widthPx` / `heightPx` 非有限或 `<= 0` → 返回单空页 | `Viewport(0f, 40f)` + 65 字 → **17 页**垃圾（每行 1 字）；`heightPx = NaN` → 整章**静默塞进一页** | `degenerate viewport yields a single empty page` |
| `lineHeightPx` 非有限 → `1f`（`coerceAtLeast(1f)` 继续挡 `<= 0`） | `NaN` → 整章一页。**`coerceAtLeast` 对 NaN 无效**（`NaN < 1f` 为假，NaN 原样穿过）——这是初版兜底的真实缺口 | `non positive or non finite line height falls back to a positive floor` |
| `paragraphSpacingPx` 负/非有限 → `0f` | `-100f` → 5 段 1 行**全挤 1 页**（`used` 向下漂移，单页无界堆行）；`NaN` → 同样一页 | `negative or non finite paragraph spacing is treated as zero` |

设计判断（写进代码注释）：

- **在 `Paginator` 兜底，而不是"只写进契约"**——契约约束不了 Compose 首帧的 0 宽 measure，而
  **静默错误比崩溃更难查**。"不崩、不报错、结果全错"是最难查的一类失败。
- **病态视口返回单空页而不是"尽力排版"**：0 宽下按 1 字/行排完一章要产出十万级页面，全是首帧过后立刻被丢弃的
  垃圾，还要白付一遍 O(字符数)。
- **非有限值（含 `+Infinity`）一并拒绝**：它会让断行器里的 `maxWidthPx / fontSizePx` 溢出成 `Int.MAX_VALUE`
  （`FakeLineBreaker` 的折行循环会因 `pos + perLine` 翻负而失控）。
  **将来若要支持"无界高度"的滚动模式，应显式加参数，不要靠 `Infinity` 走进来。**
- **`fontSizePx` 没有兜底**，由 `LineBreaker` 实现方负责。
- **行为变更记录**：`heightPx <= 0` 以前走"每页强行放 1 行"，现在返回单空页。这换来了 §8.5 那个新陷阱。

### 8.3 `blockRange` 先 clamp 再遍历：纯性能修复，行为等价

```kotlin
val clamped = blockRange.first.coerceAtLeast(0)..blockRange.last.coerceAtMost(blocks.lastIndex)
```

理由：KDoc 明确鼓励调用方传"当前章 ± 1 章"的粗范围，逐个判 `!in blocks.indices` 的代价是 **O(range) 而不是
O(blocks)** —— 实测 `Int.MIN_VALUE..Int.MAX_VALUE` 要 **1.92 秒**，clamp 后 **0.001 秒**。
clamp 之后循环体里的旧判断成了**不可达死代码**，一并删掉（本项目在 §1.3 踩过"死代码被写成保障"的坑）。
空 `blocks` 时 `lastIndex` 为 -1，区间自然为空。

**行为等价、没有任何用例能区分它**（对应变异零变红），一致性由
`block range far outside blocks indices behaves like the clamped range` 钉住。

### 8.4 `Page` 的锚点语义：`endAnchor` 是**排他**的

- `startAnchor` **包含**：指向本页第一个字符。
- `endAnchor` **不包含**：指向本页最后一个字符的**后一位**。65 字一段分成 4+3 行两页时，
  第 0 页的 `endAnchor` 是 `Anchor(0, 40)` 而**不是** `Anchor(0, 39)`。
  （简报的用例名 `page anchors point at first and last character of the page` 有歧义，语义在 KDoc 里写清了。）

由此：

- **同一块内**：`pages[n].endAnchor == pages[n+1].startAnchor`。
- **跨块时两者不相等**：`endAnchor == Anchor(b, len_b)`，下一页 `startAnchor == Anchor(b+1, 0)`。
  两者 `globalOffset` **相同**，但 `Anchor.compareTo` 认为前者**严格小于**后者（§1.1）。
  由 `across a block boundary endAnchor is strictly before the next startAnchor` 钉住。

> **持久化必须存 `startAnchor`，不能存 `endAnchor`。** 在块边界上 `endAnchor < 下一页的 startAnchor`，
> 用它去 `pages.indexOfLast { it.startAnchor <= anchor }` 会定位到**上一页**，表现为"重开 App 退了一页"。

**零长度块的影响**：`ImageBlock` 产不出任何 `LineBox`，`startAnchor` 序列会整块跳过它。落在图片上的锚点因此
解析到**它前面那一页**——但**这只对块流中段的图片成立**。若图片是分页范围的第一个块（章首插图/EPUB 封面），
它前面没有任何页 → `indexOfLast` 返回 **-1**（见 §8.5）。M1 不渲染图片，先接受。

零长度块的跳过位置是承重的：`if (text.isEmpty()) continue` 挪到段间距之后（或删掉），每个零长度块都会**吃掉
一份段间距**，两段之间夹一张图就凭空多出一个空段的高度。由
`zero length block yields no line and no paragraph spacing` 钉住。

### 8.5 两个方向相反的调用方陷阱

| | 触发条件 | `indexOfLast { startAnchor <= anchor }` 的返回 | 兜法 |
| --- | --- | --- | --- |
| **陷阱 A** | 锚点**早于**第 0 页起点：按章分页（`paginate(blocks, 1..2, …)` 传入 `Anchor(0, …)`）、或**章首是零长度块** | **-1** | `.coerceAtLeast(0)` |
| **陷阱 B** | 视口病态或内容退化 ⇒ **单空页**，其 `startAnchor` 退化为 `Anchor.START` | **0（貌似合法）** | `coerceAtLeast(0)` **完全无效**，必须先识别单空页并跳过 |

**陷阱 B 的后果最严重**：任何已存锚点都满足 `Anchor.START <= anchor`，于是从这一页读回的锚点是 `Anchor(0, 0)`，
**一旦持久化，阅读位置就静默退回全书开头**。实测（章内分页 `blocks 5..9`，`heightPx = 0`）：
已存锚点 `Anchor(7, 20)` → `indexOfLast` 返回 **0 而非 -1**。而 Compose 首帧 measure 给出 0×0 视口，
走的就是这条路径。

**关于陷阱 A 的一条更正（重要）**：`Page` 的 KDoc 早先写着"这是 M1 的常规路径，不是边缘情形"——**那句是错的**。
两个触发点在 M1 生产路径上**都不可达**，依据是结构性的：

- 触发点 1 要求 `chapters[0].startBlock != 0`，而 `ChapterSplitter.split` 有显式守卫（§3.1），
  固定分节回退也从 0 起，因此 `TxtParser`（M1 里唯一的 `BookParser` 实现）产出的章表首项**恒为 0**；
- 触发点 2 要求 `ImageBlock`，而**生产代码从不构造它**。

当前覆盖这两条的用例用的是**人工夹具**。**兜底仍然必须留着**：`Page` 是 `book-core` 的公开类型，任何调用方
都可以传任意 `blockRange`；而 **M2 的 EPUB 会同时带来"封面/版权页在首章之前"与"章首插图"两种形态，那时它
就变成常规路径了**。缺了 `coerceAtLeast(0)` 的后果是 `IndexOutOfBounds` 崩在阅读页上。
（这条论断的完整推翻过程见 `verification-methodology.md` §5 第 4 条——它曾被协调者当作真实可达路径转述给实现者。）

### 8.6 "单空页不是一个位置"——规则与两种成因

判据：`pages.size == 1 && pages[0].lines.isEmpty()`。此时返回的列表**不代表任何位置**：
**不得据此持久化锚点、不得把它当作 page 0。** 这一条对两种成因都成立。

但**"接下来怎么办"必须分成因**，因为同一个判据命中两种情形：

| 成因 | 含义 | 正确处置 |
| --- | --- | --- |
| **视口瞬态**（成因 2） | Compose 首帧 0×0 之类。内容本身没问题 | **等真实视口到达后重新分页** |
| **内容退化**（成因 1） | 空 `blocks`、空 `blockRange`、范围落在 `indices` 之外、或范围内全是零长度块（例如**整章只有一张 `ImageBlock`**） | **重排多少次结果都一样**。按"空章"处理，例如直接跳到下一章。当成"视口没准备好"去等待会让调用方空转 |

单凭判据分不开两种成因。需要区分时调用方自己判断更省事：检查 `blockRange` 内是否存在 `text.isNotEmpty()` 的块
（没有 ⇒ 成因 1），或用一个已知有效的视口重排一次看结果是否变化。

**空页的锚点仍退化为 `Anchor.START` 而不是 `blockRange` 的起点**（要修需要把 `blockRange` 传进 `Page`，
属于接口变更，未做）。

### 8.7 `Paginator` **不校验** `LineBreaker` 的返回值（这是刻意的）

依赖但不校验的三条（每页每行加一次校验的成本不值）：

- `ends` 最后一项必须是 `text.length`。返回更小的值 ⇒ 该块尾部字符被**静默丢掉**。
- `ends` 元素必须落在 `0..text.length`。越界 ⇒ 产出 `endChar > text.length` 的 `LineBox`，
  **在渲染层 `substring` 时才崩**。
- 非严格递增是**允许**的（块以 `\n` 结尾时末尾多一个零长度行），分页器用 `end <= lineStart` 跳过。

**越界值的 clamp 落点是明确划分过的**：`Paginator` **故意不 clamp**，让越界值真的到达渲染层，由
`:book-android` 的 `segmentText` 两次 `coerceIn` 兜住——那层 clamp 是**唯一**落点。这个分工两端各有一个纯 JVM
哨兵：`:book-core` 的 `a line breaker that returns out of bounds ends produces out of bounds line boxes`
（钉透传性；在 `Paginator` 里"顺手"加 `coerceAtMost` 会让它变红）与 `:book-android` 的 `PageRendererSegmentTest`
（钉 clamp 结果是**确定值**，不是"只要不抛就行"）。
**如实记着的弱点**：真实链路上越界不发生（真实 Compose 的 `ends` 恒在界内），所以这层 clamp 防的是
"某个 `LineBox` 来源不再守契约"，而那个来源现在包括测试替身与 **M2 的新格式**。

### 8.8 两处等价冗余：谁都不是"真正承重的那一个"

`flush()` 里的 `if (current.isNotEmpty())` 与行循环里的 `current.isNotEmpty() &&`。实测：
**单删任何一处，全部用例绿、行为不变**；只有**两处同时**删掉才会产出空页面，此时
`viewport too short for even one line still yields one line per page` 变红——**它是这条不变式唯一的哨兵**。

> ⚠️ 早先的注释写着"空页永不产出的真正防线就在这个 `if`"，另一处写着"这半个条件并不是那道防线"。
> 两句合起来会让人放心删掉后者——**那个措辞过强、与同一份实测矛盾，已按实测统一**。改动任一处都必须重跑那条用例。

同类的第三处：段间距的"放不下先换页"预判与直接 `used += spacing` **行为完全等价**（若只累加，紧接着的行循环
会因 `used + lineHeight > heightPx` 换页，`flush` 把这份段间距一起丢弃）。保留它只为表达"段间距不跨页"的意图。
**真正承重的是外层 `if (current.isNotEmpty())`**（页首不累加段间距，否则每页都被凭空吃掉一份段间距、分页位置随之偏移）。

裁决：**这三处等价冗余保留、不删**（审查倾向删掉但明确"保留不算错，前提是注释必须留"）。理由是不值得为
"无行为变化的 churn" 付风险。代价：三个无哨兵站点继续存在，但都有注释说明。

### 8.9 `Typography` 用 px 而不是 sp/dp

`:book-core` 是纯 JVM 模块，**不得依赖 Android 的 `Density`**，dp→px 的换算由调用方（`:book-android`）
在注入前完成。

`fontFamilyId` 只是一个标识串，本模块不解析它——但**它必须参与分页缓存的 key**，否则换字体后行宽变了、
旧页面却还留在缓存里。

---

## 9. 注入式 `LineBreaker` 抽象为什么值得（以及它的代价）

`layout/LineBreaker.kt`；测试替身 `src/test/.../layout/FakeLineBreaker.kt`

**收益**：分页算法只依赖这个接口，与 Compose 完全解耦，因此能在**纯 JVM** 下用定宽 `FakeLineBreaker`
（每字符宽度恒为 `fontSizePx`）做**确定性**回归——不需要设备、不需要 Compose。规模证据：
21 条 `PaginatorTest` 用例 + 一个 40 组视口的铺满不变式扫描，100 万字 → 25000 页 / **17 ms**。

**这个设计被实测验证过，不是纸面主张**：spec 第 11 节的**头号风险**是"Fake 与真实 `TextMeasurer` 的 `\n`
口径不一致"。Task 8 在真断行器上实测三条口径与 `FakeLineBreaker` 输出**逐位相同**：

| 输入 | 真实 `TextLayoutResult` | `FakeLineBreaker`（perLine=10） |
| --- | --- | --- |
| `"字"×10 + "\n"` | `[11, 11]` | 相同 |
| `"甲\n\n乙"` | `[2, 3, 4]` | 相同 |
| `"甲乙\n"` | `[3, 3]` | 相同 |

⇒ **该头号风险被证伪，"用 Fake 断行器做确定性测试"这个设计站得住。**

**代价（同样是实测记录，不要美化）**：`FakeLineBreaker` 最初**忽略 `\n`**（只按 `maxWidth / fontSize` 等分），
而真实 `TextMeasurer` 视 `\n` 为**硬断行**。那样的替身会让测试**验证一个真实实现并不遵守的契约**，
而偏差只会在设备上暴露。修法是三件一起做：(a) `LineBreaker` KDoc 写明 `\n` 强制断行；(b) `FakeLineBreaker`
实现之；(c) 补含段内 `\n` 的分页用例。发现过程见 `verification-methodology.md` §5 第 1 条。

**因此 `\n` 契约是承重的，不是可选的严格化**（KDoc 原话如此）：`Block.text` 允许含 `\n`（§2 第 3 条），
那个 `\n` 计入 `text.length`、占一个锚点字符位，Compose 一定在那里硬断行。

`LineBreaker` 契约四条（实现方必须满足）：

1. 最后一个元素恒为 `text.length`；空串返回 `listOf(0)`。
2. **`\n` 强制断行。** 换行符**计入它所结束的那一行**的区间（与 `TextLayoutResult.getLineEnd(i)` 含行尾
   分隔符的口径一致），但**不占宽度**——所以"恰好填满一行的内容 + `\n`"是**一行**，不是内容一行、
   换行符再单独一行。连续 `\n` 各自产出一行（空行也占一个行高）。
3. 返回值**非严格递增**：`text` 以 `\n` 结尾时末尾多一个零长度行（Compose 对 `"ab\n"` 同样给出 2 行、末行空）。
   调用方必须跳过 `end <= 上一行 end` 的元素。
4. 所有元素落在 `0..text.length` 内（**不校验**，见 §8.7）。

**给 M2/M3 的两条附注**：

- **`lineHeightPx` 必须真的是常量**（`Paginator` 全程只调一次，把返回值当每一行的固定高度）。
  ⚠️ **`FakeLineBreaker` 的 `fontSizePx * lineSpacingMultiplier` 只是替身的算法**：真实平台把行高**向上量化
  到整像素**（`48×1.8 = 86.4 → 87.0`），按算术值算会让分页每行少算 0.6 px 并在特定视口下裁掉末行。
  详见 `verification-methodology.md` §5 第 2 条。
- **`FakeLineBreaker` 只认 `\n`。** TXT 路径安全（`splitParagraphs` 已归一 `\r\n`/`\r` 且逐段 `trim`，
  所以 M1 的块既不含 `\r` 也不以 `\n` 起止），但 **Markdown/EPUB 解析器接进来时要复查这条前提**。
- **`FakeLineBreaker` 的已知局限**：`maxWidthPx` 非有限时 `perLine` 溢出成 `Int.MAX_VALUE`、`pos + perLine`
  翻负、折行循环失控。本类不自己防这一手——`Paginator` 已在入口拒绝非有限/非正视口（§8.2），
  经由 `paginate` 走不到；**直接单测 `breakLines` 时请传有限正宽**。

---

## 10. 变异对照矩阵（只保留有测量记录的条目）

**读法**：这些是"破坏哪一行 → 哪个测试变红"的实测落点，用途是**改动前知道该重跑哪条用例**。
方法学（三步法、为什么第三步不能省）见 `verification-methodology.md` §1。

> ⚠️ **表里出现的"恰好"、"唯一"、"零变红"这类排他量词，真值依赖测量当时的测试集形状**，
> 而那是别人会改的东西：加一条新测试就可能让某一格从"恰好两条"变成三条、从"零变红"变成"一条"，
> **而没有任何机制会让这张表变红**。本轮就查出一格是这么坏掉的（下面 `units == 0` 那一行）。
> 引用本表时把它当"至少这些会红"读，不要当"只有这些会红"读；规则见
> `verification-methodology.md` §4「测过，但前提变了」与其可执行规则第 5 条。

### 10.1 `TxtParser` / `looksLikeText`

| 变异 | 变红的用例 |
| --- | --- |
| 空行模式改成要求两个空行 | `parses paragraphs split by blank lines` |
| 砍掉按行分段的回退 | `treats every non blank line as a paragraph when there are no blank lines` |
| 按行分段不过滤空串 | 同上 + `parses an empty file into an empty book`（同一个 `filter`，不可分） |
| 分段只 `trimEnd` | `trims trailing whitespace and drops blank paragraphs` |
| `parse` 忽略探测结果、写死 UTF-8 | `strips the UTF-16LE BOM…` + `decodes GBK content correctly`（同一句，不可分） |
| 删掉 `removePrefix` 剥 BOM | 两条 BOM 用例（断言落在 `chapters` 上） |
| 章节列表**倒序** | `produces chapters from headings`（这是章节升序透传的唯一单点钉子） |
| 章节列表**清空** | 上条 + 两条 BOM 用例（它们也断言 `chapters`，是有意的） |
| `parseMeta` 标题带扩展名 / 写死 charset | `meta title falls back to file name without extension` / `meta records detected charset` |
| `parse` 自己那份 meta 同上两处 | `parse fills meta from the file name and the detected charset` |
| `sniff` 一律返回 true | `sniff accepts decodable text and rejects binary` |
| `sniff` 也执行大小守卫 | `sniff still recognizes an oversized file as text` |
| `sniff` 不再检查 `isFile` / 空文件 | `sniff rejects empty files and directories`（⚠️ **只删 `length()==0L` 半边零变红**——空文件被 `looksLikeText` 的空数组守卫兜住，空文件门**非独立承重**） |
| 生产默认上限 32→16 MiB | `default file size limit is 32 MiB` |
| 删 `parse` / `parseMeta` 里的守卫 | 各自的守卫用例（共 3 条 / 1 条） |
| 守卫用 `>=` 而不是 `>` | `parse accepts a file exactly at the size limit` |
| 异常消息丢掉体积数字 / `humanSize` 的 MB 档抬到 1 GiB | 两条超限用例 / `parse rejects a file over the size limit with a readable message` |
| 删 CRLF 归一 / 只归一 `\r\n` 漏掉孤立 `\r` | `normalizes CRLF and lone CR line endings` |
| 守卫顺手校验可读性（错抛 `BookTooLargeException`） | `parse throws FileNotFoundException for a missing file rather than BookTooLargeException` |
| 删掉 BOM 码元分支 | 三条 UTF-16 用例 |
| BOM 分支一律放行 / 只判 `b0` / 只认 LE | 伪 BOM 用例 / BE 用例 / BE 用例 |
| 所有输入都走码元分支 | 两条 UTF-16 用例 + `sniff accepts decodable text and rejects binary` |
| 阈值抬到 1.1 | 5 条（含 `looksLikeText judges only the bytes actually read`） |
| **阈值收紧到 0.1** | **恰好两条 `KNOWN LIMITATION`**（§5.4；注意 §5.5 的读法警告） |
| 加 `%PDF` 魔数拦截 | `KNOWN LIMITATION - sniff mistakes ASCII-dense binaries…` |
| `looksLikeText` 对空数组返回 true | `looksLikeText rejects empty input` |
| **`readBytesUpTo` 不再截断** | **零变红**（如实记录，§5.3） |
| **`units == 0` 改成 return false** | ~~零变红（deferred minor）~~ **这格是错的**：`looksLikeText accepts a file that is nothing but a UTF-16 BOM`（三条断言全落在这一支）必红，`KNOWN LIMITATION - a bare UTF-16 BOM becomes a one block mojibake book` 的 `sniff` 断言也红。判读依据是源码代码路径，本轮未重跑；成因见 §5.3 那条 ⚠️ |

### 10.2 `ChapterSplitter`

| 变异 | 变红的用例 |
| --- | --- |
| 去掉长度上限**这道守卫本身**（`any {}` 里只留 `regex.matches`，全部模式都不再限长） | `does not treat a long paragraph starting with 第一章 as a heading`（该次实测在长度还是单常量、模式还只有三条时做的；四条模式下重跑可能不止这一条，**未复测**） |
| 把卷标记的额度收回 30（`MAX_VOLUME_HEADING_LENGTH` → `MAX_HEADING_LENGTH`，其他模式不变） | **2 红**：`KNOWN LIMITATION - body text starting with 第N集 is miscut as a volume heading` / `volume headings get a longer length allowance than chapter headings` |
| 删掉卷标记模式整条（`HEADING_PATTERNS` 从四条回到三条） | **3 红**：上面两条 + `splits on 第N集 volume headings` |
| 去掉句末标点守卫 | `does not treat a sentence ending paragraph as a heading` |
| 句末集合加进 `！？…` / 加进半角 `.` | `keeps chapter titles ending with question or exclamation marks` / `keeps english headings ending with a period` |
| 数字集去掉 `两/兩` | `splits on 两 as a chapter numeral` |
| 分隔符集合去掉左括号类 | `splits on unnumbered headings with bracket suffixes` |
| **无编号词**那条模式（`UNNUMBERED_WORDS`，`HEADING_PATTERNS` 的第四条）允许**裸后缀** | `does not treat body text containing 序言 as a heading` |
| 判空排到 `last()` 之后（崩溃面复原） | `handles empty and blank paragraphs without crashing` |
| sentinel 不插入 / 插到中间 | `first chapter starts at block zero even if heading appears later` / `chapters are strictly ascending by startBlock` |
| 整体逆序 | `chapters are strictly ascending by startBlock` + 另 11 条（含 `TxtParserTest` 两条） |
| `fixedSections` 无视入参 | `falls back to fixed size sections when no headings found` |
| **只把 `matches` 换成 `containsMatchIn`（保留 `^`）** | **零变红** |
| **只去掉全部模式的 `^`（保留 `matches`）** | **零变红**（实测时是三条模式；`8aa843f` 后为四条，逐条冗余关系不变） |
| 起始锚定真正失效（模式前加 `.*`） | `anchor guard still holds for multi-line paragraphs` + `does not treat a short mid-paragraph mention of 第一章 as a heading` |
| 取整段而不是首行（= Critical-2 修复前） | `treats the first line of a paragraph as the heading` + 两条 `KNOWN LIMITATION`/长度用例 + `TxtParserTest` 的 `splits chapters when a heading shares its paragraph with the first body line` |
| 首行不 `trim` | `treats the first line of a paragraph as the heading` |
| title 用整段、判定用首行（两者漂移） | 同"取整段"那一组 |
| 取**末行**而不是首行 | 上述 + `KNOWN LIMITATION - a heading that is not on the first line is never seen` |
| 让多行段落绕过 `isHeading` | **恰好**三条守卫保持性用例（证明它们独立、非冗余） |

### 10.3 `Paginator`

| 变异 | 变红的用例（编号见下） |
| --- | --- |
| 页容量判据 `>` → `>=` | T2, T5, T9, T10 |
| 删掉零长度行跳过（`end <= lineStart` → `end < lineStart`） | **T11 唯一** |
| 删掉零长度块跳过 | **T12 唯一** |
| 段间距在页首也累加 | **T12 唯一** |
| 整段段间距逻辑删掉 | **T4 唯一** |
| 遍历 `blocks.indices` 而不是 `blockRange` | **T6 唯一** |
| `pages.isEmpty()` 兜底空页删掉 | **T7 唯一** |
| 每个块都强制换页 | T3, T4, T12 |
| `LineBox.blockIndex` 恒为 0 | T3, T6, T12 |
| 行循环里不推进 `lineStart` | T2, T5, T9, T10, T11 + G2（`startAnchor` 非严格递增） |
| `LineBox` 起点 off-by-one | T1, T2, T3, T5, T9, T10, T11, T12 + G2（缝隙/重叠） |
| `endAnchor` 用 `startChar` / `startAnchor` 用 `endChar` | T5, T9, T11 / T5, T9 |
| Fake 换回忽略 `\n` 的版本 | T9, T10 |
| Fake 丢弃空硬行 / 让 `\n` 不计入行区间 | **T10 唯一** / T9, T10, T11 |
| **只删行循环的 `current.isNotEmpty() &&`** | **零变红**（等价冗余） |
| **只删 `flush()` 里的判空** | **零变红**（等价冗余） |
| **两处同时删** | **T8 唯一** |
| **段间距去掉"放不下先换页"预判** | **零变红**（等价） |
| **`blockRange` clamp 还原（改回循环内判断）** | **零变红**（纯性能，1.92 s vs 0.001 s） |
| 在 `Paginator` 里"顺手" `end.coerceAtMost(text.length)` | `a line breaker that returns out of bounds ends…`（`expected:<LineBox(0,0,99)> but was:<LineBox(0,0,8)>`） |

T1 `single short paragraph…`、T2 `paragraph longer than one page…`、T3 `multiple paragraphs pack…`、
T4 `paragraph spacing consumes…`、T5 `page anchors…`、T6 `pagination is restricted…`、T7 `empty block list…`、
T8 `viewport too short…`、T9 `intra-block newline…`、T10 `blank intra-block line…`、
T11 `trailing hard break…`、T12 `zero length block…`、G2 `line boxes tile every block exactly across many viewports`。

**T1 是纯 smoke test**：现有变异集里没有任何一个只打红它（它的检出力被 T2 完全吞掉）。保留，
但**不要当成承重护栏**。（注意：早先说成"T1 的断言是 T2 的真子集"，不准确——两者输入不同，
T1 唯一覆盖"整个块比一行还短、`ends` 只有一个元素"这条路径。）

**G2 那个性质测试的历史值得记（它自己是最贵的"绿而空"实例之一）**：它有四条不变式
（无空页 / `startAnchor` 严格递增 / 每块 `LineBox` 精确铺满无缝无叠 / 无零长度行），
其中**两条曾经是死断言**——fixture 的最小高度是 `11f` 而空页只在"装不下一个行高"（需 `< 10`）时产生，
且没有块以 `\n` 结尾。补 `6f` 高度与一个以 `\n` 结尾的块之后，四条不变式**各由一个变异单独触发、
断言信息可区分**。

> ⚠️ **一处已被推翻的中间结论，别照抄**：修复轮 2 的散文（以及 `progress.md` 的对应条目）写着
> "四条不变式里有**三条**是死的"。修复轮 3 独立复现推翻了它：**死的是两条**
> （无空页、无零长度行）；`startAnchor` 严格递增在轮 1 就已经是活断言，且触发它的视口组合是 `15.0×11.0`，
> 与"装不下一个行高"毫无关系。误判机制是：把 `6f` 插在高度列表**最前面**，JUnit 首个断言即停，
> 于是"首个失败组合带 x6.0"被读成了"`6f` 解锁了这条断言"。`6f` 已移到列表末尾。
> **矩阵是数据，散文是解释；写解释前先回去读自己的数据。**

---

## 11. 阈值总表：量出来的 vs 拍出来的

| 常量 | 值 | 证据强度 | 复标定的触发条件 |
| --- | --- | --- | --- |
| `MAX_FILE_SIZE_BYTES` | 32 MiB | **估算**（3× 峰值同为估算） | M7 真机阶段，用实际堆上限 + 大文件解析内存采样 |
| `NUL_RATIO_THRESHOLD` | 0.3 | **拍的**（简报原值，无人重新标定；无边界用例） | 有真实误判语料时。**不要用 §5.5 那两个夹具数字去调它** |
| `MAX_HEADING_LENGTH` | 30 | **拍的**（按中文标题）。**已不再管所有模式**，见下一行 | 要支持英文/混排 TXT 时（实测 48 字英文标题被拦） |
| `MAX_VOLUME_HEADING_LENGTH` | 60 = `MAX_HEADING_LENGTH * 2` | **判断值**——本表里最新、也最容易被误读成"量出来的"的一条。实测**只给出下界**：3 条被 30 拒掉的真实卷标记长 **31/32/32**，这只证明"30 不够"，给不出上界。**不许拟合成上限**（设成 32 就是拿一个样本当普适下界，本项目已在 `SPACING_TOLERANCE_PX` 的 0.6px 上栽过）。`2 ×` 的依据是**形状**：卷标记常把卷名与首章名连写，自然长度是两个标题之和 | 出现更长的真实卷标记样本时——改的是"2 倍"这个判断，不是"往上贴一格"。完整取舍（含那条**不能用**的收窄办法）见 §3.2.1 |
| `SENTENCE_END_CHARS` | `。；;` | **量出来的**（§3.3 有正反对照） | 出现新的、不以 `。` 结尾的误切样本时 |
| `fallbackParagraphsPerSection` | 200 | 拍的 | — |
| `sniffBytes` | 4096 | 拍的（沿用常规做法） | 注意它是 §7.1 那个 bug 影响面被放大的原因（≈2048 个 UTF-16 字符） |
| 无 BOM UTF-16 嗅探的 0.95 / 0.20 / 3:1 | — | 曾经量过、**已随嗅探器一起删除** | 见 §4.2，不要重新引入 |
| `Paginator` 的 `1f` 行高地板 / `0f` 段间距地板 | — | 兜底值，各有哨兵用例 | — |

---

## 12. 已知矛盾与未验证项（不挑一个，两边都写出来）

1. **英文 UTF-16 的字节口径 NUL 比例：0.482 还是 0.497？** 实现者用夹具
   `"Chapter 1\n\nOnce upon a time"` 测到 **0.482**；审查用自己的夹具测到 **0.497**。
   两者是**不同夹具**，结论一致（都 > 0.3、都被拒），差异不影响任何判断。**别把其中一个当成"UTF-16 的比例"**
   ——同 §5.5 的教训。
2. **JPEG 的 NUL 比例：0.141 还是 0.0249？** 前者是 64 字节 JFIF 头夹具的性质，后者是真实完整 JPEG。
   两者都对，**外推方向不同会得出相反结论**（见 §5.5）。
3. **G2 死断言是两条还是三条？** 见 §10.3 的黄框。**以"两条"为准**，`progress.md` 与修复轮 2 报告的"三条"
   是已被推翻的中间结论。
4. **`readBytesUpTo` 的截断动作本身仍无端到端测试**（语义有测试，动作只有代码审阅背书）。
5. ~~**`units == 0 → true` 无哨兵**（改成 `false` 零变红）。~~ **已推翻**：它有哨兵（两条），
   见 §5.3 与 §10.1 那两处 ⚠️。保留原文作墓碑——这条正是"注释里的变异声称会因**新增/既有**
   测试而失效"的实例。
6. **`Paginator` 的 `LineBreaker` 越界契约在真断行器上未验证**——铺满不变式只在 Fake 上保证。
7. **32 MiB 与 3× 峰值均未实测。**
8. **无 BOM UTF-16、UTF-32、裸序号标题、繁体数字标题：M1 不支持，属于有意分期。**
   ⚠️ 但 UTF-32 的"不支持"要分两支读：**带 BOM 的那一支探测器其实认得、`parse` 也解得对，
   拒收发生在 `sniff`，用户看到的是假理由**；无 BOM 那一支两边都读不懂。见 §7.1 与 §5.7。

---

## 13. 给"要在 `:book-core` 加 EPUB/PDF 解析器的人"的检查清单

写完新 `BookParser` 实现后，逐条对照：

1. **块流**：`Block.text.length` 就是锚点字符数？`ImageBlock` 占索引不占字符？块内是否含 `\n`（若含，
   §2 第 3 条的两条下游后果都确认过）？
2. **章表**：输出按 `startBlock` **严格升序**？首项是 0（否则 §8.5 陷阱 A 在你的格式上就是**常规路径**，
   调用方必须 `coerceAtLeast(0)`）？
3. **`sniff`**：只看内容不看扩展名？不看大小上限（大小由 `parse`/`parseMeta` 抛 `BookTooLargeException`）？
   调用方会把 `false` 变成**多类**错误态（不是一类）——`false` 先经一次独立的成因分类再抛，
   分类发生在 `sniff` **之后**？你的格式若引入新的"非内容"拒收原因，`whyItCannotBeOpened` 里补了
   分支、哨兵用例里补了一行？（§5.1）
4. **大小守卫**：在**读文件之前**？`>` 而不是 `>=`？`parseMeta` 也施加？默认值有独立用例钉住？
5. **charset**：`parseMeta` 那份**没有**被持久化后用于解码正文（§2.1）？
6. **BOM**：解码后剥了 U+FEFF？（`CharsetDetector` 不剥。）
7. **零长度块**：如果你的格式会让**章首**是零长度块（EPUB 封面/章首插图 —— 这是**必然**的），
   §8.5 陷阱 A 与 §1.2 的 `anchorAt` 中段不可达都会在你身上生效，确认调用方已按 §8.5/§8.6 兜住。
8. **新增全局守卫时**：把**既有**的守卫类变异对照**全套重跑一遍**，不能只跑新用例的对照——
   一道排在前面的通用守卫会**静默削弱**所有依赖后置守卫的既有用例（§7.2 末尾与
   `verification-methodology.md` §2 都有实例）。
9. **别把冗余守卫写成"真正的防线"**：本层已有三处等价冗余（§8.8）和两处双重锚定（§3.4）。
   写 KDoc 前先做单删/双删变异。
10. **KNOWN LIMITATION 用例是提醒机制**：若你的改动让它们变红，说明你正在收紧一个刻意保留的边界——
    请连注释一起改，别把断言调宽松。
