# InkSpace M1 验收语料与预期结果表

> 蒸馏自 `scratchpad/m1-corpus/CORPUS.md` 与 `scratchpad/m1-corpus/tools/`（**均不在 git 里**）。
> 本文里的**数字、字符串、表格是逐字保真搬入的** —— 它们无法重新推导，只能重新生成或重新测量。
>
> 相关文档：`docs/engineering/device-pipeline.md`（推书与设备命令）、
> `docs/engineering/verification-methodology.md`（这些数字是怎么被验证的）。

> ## ⚠️ 关于可复现性的一个缺口（如实记录）
>
> 语料的 8 个文件、以及生成/复算它们的 `tools/`（`inkport.py`、`selftest_port.py`、`prose.py`、
> `build_corpus.py`、`Probe.java`、`Decode.java`、`analyze_corpus.py`、`regression_signatures.py`）
> **都只存在于 scratchpad 里，不在仓库中**。原报告说"重放：`python3 tools/build_corpus.py` → seed 固定，
> 字节完全一致"，但**那个脚本本身会随工作区一起消失**。
>
> ⇒ **本文保存的是预期值与判据，不是语料的可复现性。** 若要保住可复现性，
> 必须在删除 scratchpad 之前把 `m1-corpus/tools/` 提交进仓库（8 个语料文件本身有 33MB 的 `oversize.txt`，
> 不适合入 git，但生成脚本适合）。这一决定超出蒸馏任务的授权范围，在此标出以供裁决。

---

## 0. 这组语料要覆盖什么

不是"随便找一本小说"。前 10 个任务已经把"什么形态会出问题"记录清楚了，这 8 个文件是**逐条对着已知边界**造的：

| 已知边界 | 出处 | 由哪个文件覆盖 |
|---|---|---|
| GBK/GB18030 探测 | `CharsetDetector` KDoc「能识别」 | `novel-gbk.txt` |
| UTF-8 探测（同内容对照） | 同上 | `novel-utf8.txt` |
| BOM 不得进正文首字符 | `TxtParser.parse` 的 `removePrefix("﻿")` 承重说明 | `novel-utf8-bom.txt` |
| 段内 `\n` → 全书目录塌陷（Critical-2） | `ChapterSplitter.firstLineOf` KDoc；Task 6 修复轮 2 | `novel-inline-newline.txt` |
| 目录页导致章节翻倍（**已裁定不修**） | Task 5 修复轮 1 D.1.1 | `novel-with-toc.txt` |
| `sniff` 判 NUL 密集二进制为非文本 | `looksLikeText` 判据 | `broken.bin.txt` |
| `sniff` 假阳性：ASCII 密集容器格式 | `looksLikeText` KDoc「已知局限」；Task 6 §7.1 | `renamed.jpg.txt` |
| 32MiB 大小守卫 + 可读中文消息 | `TxtParser.MAX_FILE_SIZE_BYTES` / `BookTooLargeException` | `oversize.txt` |
| `两` 作为章号数字（网文高频） | `ChapterSplitter.NUMERALS` KDoc | `novel-gbk.txt` 倒数第二章 |
| 句末守卫刻意放行 `？！……` | `SENTENCE_END_CHARS` KDoc | `novel-gbk.txt` 第二十/三十三/四十五章 |
| 括号后缀、顿号、全角冒号标题 | `SUFFIX_DELIMITERS` KDoc；Task 5 D.3 | `novel-gbk.txt` 第七/十/五十二章 |

**未覆盖（有意留白）**：Big5 繁体（`CharsetDetector` 支持但未造）、无 BOM UTF-16（有意不支持）、
裸序号标题 `一、` / `1.`（Task 5 D.2.1，未裁决）、`第壹章` / `第 一 章`（已裁定不修）、
英文长标题超 30 字（Task 5 D.2.3）、**卷标记 `第N集`（`8aa843f` 新增，构造语料里一个都没有——
真卷标记与"`第二集团军…` 这类正文被误切"两侧都没有）**。这些若要覆盖，建议单独一轮，
**不要混进主力样本影响章数的可预测性**。

> **为什么「第N集」这条留白值得单独点出来**：它是本语料集**建成之后**才加进 `ChapterSplitter` 的模式，
> 而且它带着一份**独享的 60 字额度**（见 `book-core-contracts.md` §3.2.1）。也就是说这 8 个文件既不能
> 证明卷标记识别在真机上有效，也不能预警它的误切窗口。支撑它的全部实测来自**另一份**真实中文网文
> 语料（43 条段首卷标记，识别 0 → 43，全书章数 371 → 414），那份语料**不在本仓库里**。要把它接进
> 验收，得先造样本。

---

## 1. 文件清单

| 文件 | 字节数 | 编码 | 字符数(解码后) | 块数 | 章数 | sha256[:16] |
|---|---:|---|---:|---:|---:|---|
| `novel-gbk.txt` | 422,830 | GBK（探测报 GB18030） | 223,446 | 1,927 | 63 | `e79e7a3934625d7e` |
| `novel-utf8.txt` | 622,214 | UTF-8 | 223,446 | 1,927 | 63 | `d64e0b117233c265` |
| `novel-utf8-bom.txt` | 622,217 | UTF-8 + BOM | 223,446 | 1,927 | 63 | `b5c238473b1a14d6` |
| `novel-inline-newline.txt` | 614,287 | UTF-8 | 220,623 | 1,824 | 62 | `7e12911cb1ba55ee` |
| `novel-with-toc.txt` | 587,415 | UTF-8 | 211,379 | 1,878 | **117** | `7014dd33dc80e684` |
| `broken.bin.txt` | 65,536 | —（二进制） | 65,536 | 608 | 4 | `a22d0e129ddcd9dc` |
| `renamed.jpg.txt` | 68,786 | —（真 JFIF JPEG 640×400） | 65,496 | 6 | 1 | `b4e9bdeac457a4b5` |
| `oversize.txt` | 34,603,008 | UTF-8（读不到） | — | — | — | `68b3783e50ff8afb` |

**前三个文件的解码结果逐字节相同**（JVM 解码后 sha256 一致：`d64e0b117233c265`）。
也就是说 GBK / UTF-8 / UTF-8+BOM 三份是同一部小说的三种落盘形式，**编码这一维是干净的对照实验**。

> ⚠️ **`4cd0021` 之后这份清单少一类样本：只含空白字符的 `.txt`。** 新的
> `BlankBookFileException`（"这个文件里没有可读的文字…"）是一条**用户可见**的错误文案，
> 而语料里没有能触发它的文件（上表 8 个文件一个都不是），所以它**在设备上从未被看见过**
> ——目前只有 `:app` 的 `aWhitespaceOnlyFileIsRejectedInsteadOfOpeningABlankPage` 覆盖。
> 补的成本极低：`printf '\n\n   \t\n\n' > blank.txt` 推上去即可（预期：书架能列出、点开报那句话、
> **不进阅读页**）。判据与类名见 `book-core-contracts.md` §5.1。

### `novel-gbk.txt` 的正文规模（主力验收样本）

- 结构：`楔子 风起于微末` + `第一章`…`第六十章` + `第两百三十五章 归途` + `后记 关于秋山镇` = **63 个标题**
- 每章正文字数：min **2,076** / max **4,992** / mean **3,476**（要求 2000~5000 ✓）
- 正文合计 **218,989 字**（要求 ≥ 200,000 ✓）
- 段落唯一率 **99.1%**（1,927 块 / 1,910 唯一）—— 不是重复同一段
- 中英混排与全/半角混用实测计数：拉丁词 1,616、半角数字 4,961、半角 `, ` 880、
  半角 `. ` / `! ` 884、全角 `？！……` 2,310

`novel-inline-newline.txt`（1,824 块 / 1,806 唯一，99.0%）与
`novel-with-toc.txt`（1,878 块 / 1,801 唯一，95.9%；差值正是被复制一遍的 58 条目录条目）
是另外两部独立生成的小说，正文分别 ≥ 20 万字。

---

## 2. 预期结果表（逐项核对用）

「块」= `ParsedBook.blocks` 索引；「章」= `ParsedBook.chapters`。`startBlock` 用 0 基。

### 2.1 `novel-gbk.txt` / `novel-utf8.txt` / `novel-utf8-bom.txt`（三者预期完全相同）

| 项 | 预期值 |
|---|---|
| `meta.charset` | `GB18030`（GBK 文件）/ `UTF-8`（另两个） |
| 分段模式 | 空行模式（`splitParagraphs` 走 `byBlankLine`） |
| 块数 | **1,927** |
| 章数 | **63** |
| 第 1 章 | `楔子 风起于微末` @ block 0 |
| 第 2 章 | `第一章 初雪` @ 34 |
| 第 3 章 | `第二章 旧信` @ 54 |
| 第 4 章 | `第三章 河湾` @ 78 |
| 第 5 章 | `第四章 归途` @ 106 |
| 倒数第 3 章 | `第六十章 终局` @ 1824 |
| 倒数第 2 章 | **`第两百三十五章 归途`** @ 1850 ← `两` 数字覆盖 |
| 最后 1 章 | `后记 关于秋山镇` @ 1886 |
| 目录里应当出现且**未**被句末守卫吃掉的标题 | `第七章、雪线`、`第十章 归途（上）`、`第二十章 谁在敲门？`、`第三十三章 快跑！`、`第四十五章 未完待续……`、`第五十二章：旧信` |
| 目录里**不得**出现 | 任何 `第 N 节` 条目（一条都没有） |
| 屏幕上 | 中文不乱码；GBK 版与 UTF-8 版逐字相同 |

> **`novel-utf8-bom.txt` 的核对要点（重要）**：BOM 是否被剥掉，**看不出章数差别**。
> 剥了 → 63 章、首条 `楔子 风起于微末`；没剥 → **也是 63 章**，但首条变成 `第 1 节`
> （楔子那条因 `^` 锚点失配而丢，同时触发序言 sentinel，一加一减刚好抵平）。
> **只有「目录第一条的标题」能区分**，必须读第一条标题，不能只数条数。
> （这同时说明：如果哪天有人删掉 `removePrefix`，**只断言章数的测试也接不住**。）

### 2.2 `novel-inline-newline.txt`（最重要的一条）

排版形态：段间空行，**标题与正文首行只隔一个单换行** —— 中文网络小说 TXT 的主流形态。

| 项 | 预期值 |
|---|---|
| `meta.charset` | `UTF-8` |
| 分段模式 | 空行模式 |
| 块数 | **1,824**，其中 **62 个块内部含 `\n`**（= 标题数，标题与正文首段同块） |
| 章数 | **62** |
| 前 5 章 | `楔子 半张车票` @0 · `第一章 初雪` @24 · `第二章 旧信` @43 · `第三章 河湾` @90 · `第四章 归途` @136 |
| 最后 1 章 | `后记 关于北窗巷` @1791 |
| 章节标题里 | **不得**带正文首行的任何字符（`firstLineOf` 的 `substringBefore('\n')` + `trim`） |
| 若 Critical-2 复发 | 章数会变成 **10**，标题全是 `第 1 节`…`第 10 节`（见 §3） |

### 2.3 `novel-with-toc.txt`（已裁定不修的边界，验收要确认"症状不更糟"）

| 项 | 预期值 |
|---|---|
| 块数 | **1,878**（block 0 = `目录`，block 1..58 = 58 条目录条目，其后是正文） |
| 章数 | **117** = 1 条序言 sentinel + 58 条目录条目 + 58 条正文标题 |
| 第 1 章 | `第 1 节` @0 ← sentinel，指向 `目录` 那一行 |
| 第 2..59 章 | `第一章 初雪` @1 … `第五十八章 谜面` @58 —— **全部指向目录页本身** |
| 第 60 章起 | `第一章 初雪` @59（真正的正文第一章）、`第二章 旧信` @99、`第三章 河湾` @132 … |
| 重复情况 | 58 个标题各出现恰好 2 次（实测确认） |
| **验收判据** | 症状必须是"目录条目翻倍、前半批跳到目录页，但**书能正常读完**"。若出现崩溃、跳转落空、翻页卡死，那是新问题，不是这条已知边界 |

### 2.4 `broken.bin.txt`（NUL 密集二进制）

| 项 | 预期值 |
|---|---|
| 首 4096 字节 NUL 比例 | **0.6257**（字节口径，无 UTF-16 BOM） |
| `sniff` 判定 | **false**（0.6257 ≥ 0.3 → 判为二进制）✓ 判据按设计工作 |
| 探测编码 | 探测器返回 `null` → 回落 `UTF-8`（实测，jar 2.4.0） |
| 分段模式 | 逐行模式 |
| 块数 / 章数 | 608 / **4**，标题 `第 1 节` @0、`第 2 节` @200、`第 3 节` @400、`第 4 节` @600 |

> ⚠️ **这一格的期望在 M1 期间被改过两次，务必看清现在处在哪个阶段。**
>
> **蒸馏时的状态（语料复算给出的）**：M1 实际路径**不经过 `sniff`** ——
> `DevShelfScreen` 的目录扫描按扩展名筛 `.txt` 后直接 `parse`，`AppNavigator.open` 里只有 `parse` **抛异常**
> 才写 `AppState.error`；而 `parse` 对这些字节**不会抛**。
> ⇒ 当时的预期屏幕行为是「**打开成功、显示一页乱码/空白，不报错、不崩溃**，
> **不会**出现『无法打开《broken.bin》：…』」。
>
> **随后的裁决**：把 `sniff` 接进 `open` 路径（约 3 行，加固 **H-3**），
> 于是 NUL 密集的二进制会变成干净的"格式不支持"而非一本乱码书。
> 加固轮变异 M4（删闸门）→ 唯一红的是 `aBinaryFileRenamedToTxtIsRejectedAsNotAText`。
> ⇒ **H-3 落地后，`broken.bin.txt` 应当被拒绝打开。**
>
> **仍然成立的已知边界**：`renamed.jpg.txt` 这类 **JPEG/PDF 仍会漏过**（NUL 0.0249 < 0.3）。
> 加固 M5 把阈值 0.3 收紧到 0.1 → **恰好红两条 KNOWN LIMITATION 用例**，
> 证明那两条宽松边界仍被测试看管着、没有被顺手"修掉"。

### 2.5 `renamed.jpg.txt`（真 JPEG 改名）

| 项 | 预期值 |
|---|---|
| 首 4096 字节 NUL 比例 | **0.0249** → `sniff` 返回 **true** = 复现 `looksLikeText` KDoc 记的**已知假阳性** |
| 探测编码 | `null` → 回落 `UTF-8` |
| 分段模式 | 空行模式 |
| 块数 / 章数 | 6 / **1**，标题 `第 1 节` @0 |
| 最大单块字符数 | **51,178** ← 顺带成了排版层的压力样本 |
| **预期屏幕行为** | 解析成**一堆乱码段落**、能打开、不崩溃。返回书架后仍能打开好书 |

> Task 6 §7.1 记「JPEG JFIF 头 NUL 比例 0.141」，本语料这张真 JPEG 实测 **0.0249**。
> 两者都 < 0.3，**假阳性结论一致**，但 **0.141 是那一个样本的属性、不是 JPEG 格式的属性**
> （取决于量化表/霍夫曼表/图像内容）。**若将来想调阈值来挡住 JPEG，不能拿 0.141 当边界 ——
> 真实 JPEG 可以低到 0.025。**

### 2.6 `oversize.txt`（33.0 MiB，超 32MiB 上限）

| 项 | 预期值 |
|---|---|
| 文件大小 | 34,603,008 字节 = 精确 33.0000 MiB > 33,554,432（32MiB）→ 守卫触发（`>` 而非 `>=`） |
| 抛出 | `BookTooLargeException` |
| **屏幕上的整句原文**（逐字核对） | `无法打开《oversize》：《oversize.txt》有 33.0 MB，超过 InkSpace 单本 32.0 MB 的上限，无法打开。请先把它拆成几个较小的文件再导入。` |
| 书名出现两次 | **是期望行为**，`openFailureMessage` 的 KDoc 明确写了"宁可重复" |
| 点击到报错之间的延迟 | **无可感延迟。**`bookIdOf`（SHA-256 全文流式读）在 `parser.parse` **之后**求值（加固 **H-4**），33 MiB 的文件**不会**被白哈希一遍——`parse` 开头那道大小守卫先抛。哨兵：`anOversizedFileIsRejectedWithoutHashingIt`（`AppNavigator.open` 的 KDoc 与 `AppNavigatorTest` 里那条顺序哨兵）。**若观察到长延迟，说明顺序被改回去了**（`bookIdOf(file) to parser.parse(file)` 就是反的写法，那是 H-4 之前的形态） |
| 之后 | 停在书架、`error` 文案常驻、**书架照常可用**，能接着打开好书 |

> **这一行早先写的是反的**（"会有可感延迟：`bookIdOf` 在 `parse` 之前"），并在表格下方用一条注
> 说"裁决可能已经把它消掉了"。表格才是验收执行者逐行读的东西，所以现在直接写末态：顺序是
> `sniff`（只读 4096 字节）→ `parse`（含 32MiB 守卫）→ `bookIdOf`（全量 SHA-256）。
> 哨兵用**调用计数**而不是耗时来断言这件事，所以它不需要造 33MiB 文件也能红。

---

## 3. 回归签名表（"不符时先看这里"）

只给"应该是什么"不足以判断"不符意味着什么"。下面是每条守卫**坏掉时**的实测特征：

| 守卫 | 通过时 | 坏掉时（实测复算） |
|---|---|---|
| `CharsetDetector` 认出 GBK | `novel-gbk.txt` → 63 章、首条 `楔子 风起于微末` | 按 UTF-8 解码 → 全篇 U+FFFD → 标题全失配 → **10 章、全是 `第 1 节`…`第 10 节`**，屏幕全是 `�` |
| `parse` 剥 BOM | `novel-utf8-bom.txt` 首条 `楔子 风起于微末` | 首条变 `第 1 节`（**章数仍是 63，不变**） |
| `firstLineOf` 取首行（Critical-2） | `novel-inline-newline.txt` → 62 章 | 整段匹配 → 零命中 → 固定分节回退 → **10 章 `第 1 节`…`第 10 节`** |
| `ChapterSplitter` 升序契约 | 所有文件 `startBlock` 严格升序 | 目录跳转错位 / `BookIndex.chapterIndexOf` 结果错乱 |
| 句末标点守卫作用域 | `第二十章 谁在敲门？` 等 6 条特殊标题**在**目录里 | 若集合被收进 `？！`，这几章从目录消失（目录空洞） |
| 大小守卫在 `readBytes()` 之前 | `oversize.txt` 报错，应用存活 | OOM 崩溃 |
| 解析隔离（`runCatching`） | 坏书只影响自己 | 应用崩溃 / 书架不可用 |

> ### ⚠️ 关于"塌成一条"这个说法（**已更正**，但旧材料里还在，会导致误判为第三个 bug）
>
> `ChapterSplitter.firstLineOf` 与 `ChapterSplitterTest` 的 KDoc 曾写
> 「目录塌成**一条** `第 1 节` 固定分节回退」。**对全长小说这个描述不准，源码里已经改掉了**——
> 现在两处 KDoc 写的都是 **`ceil(段数 / 200)` 条**，并有一条测试
> `the default fallback section size is 200 paragraphs` 把默认值 200 钉住。
> （交叉参照：`book-core-contracts.md` §3.1 也标了"已更正"。）
>
> 回退实际产出 **`ceil(blocks / 200)`** 条（`fallbackParagraphsPerSection` 默认 200）。
> `novel-inline-newline.txt` 有 1,824 块 → **10 条** `第 1 节`…`第 10 节`。
> **"一条"只在全书块数 ≤ 200 时成立** —— 单元测试的 fixture 都只有几段，
> **所以那里确实是一条，也正是小夹具从未暴露它的原因**。
>
> **验收时若照旧材料去找"一条"，看到 10 条不是第三种独立故障**，就是本表上面那行写的
> `firstLineOf` 守卫坏掉的正常症状。

---

## 4. 复算依据与工具（`inkport.py` 的作用）

预期值不是从代码"读出来"的，也不是心算的。复算工具 **`tools/inkport.py`** 是按下列源码与 KDoc
**重写的一份 Python 版判定链**，**不调用项目代码** —— 即 `splitParagraphs` / `firstLineOf` / `isHeading` /
`split` / `looksLikeText` / `humanSize` 的独立移植。§2 的全部预期值由它算出。

**为什么值得做两套独立实现**：Kotlin 实现与 Python 端口是两条独立写出来的判定链，
**两套同时以同一种方式出错的概率远低于任何一套单独出错**。
所以"端口算出 63 章"与"Kotlin 算出 63 章"相互印证；两者不一致时至少有一处是错的，而且能定位到规则粒度。

| 复算的规则 | 依据 |
|---|---|
| 探测 GBK 报 `GB18030`、ASCII 归一 UTF-8、不剥 BOM | `CharsetDetector.kt` KDoc「能识别」「不负责剥 BOM」 |
| BOM 由 `parse` 的 `removePrefix("﻿")` 剥 | `TxtParser.parse` 内联注释（"removePrefix 是承重的"） |
| 有空行→空行模式，判据是"空行模式段数 > 1" | `TxtParser.splitParagraphs` KDoc |
| `\r\n`/`\r` 归一成 `\n` | 同上，`normalized` 那两行 |
| 段落两端 `trim` 的口径 | Kotlin `String.trim()` 语义。**`inkport.JAVA_WS` 这一行的括号写错了**，见下方 §4.4 |
| 空行分隔的字符类 | **不再是 `\s`。** 该写法是平台相关的，已改成显式码位集合，见下方 §4.4 |
| 判定与标题都取**首行** | `ChapterSplitter.firstLineOf` KDoc（含"trim 是承重的"） |
| 三道守卫顺序：判空/长度 → 句末 → 正则 | `ChapterSplitter.isHeading` KDoc「顺序约束（改动前必读）」 |
| `MAX_HEADING_LENGTH = 30`、`SENTENCE_END_CHARS = 。；;` | 同文件常量与其 KDoc |
| `NUMERALS` 含 `两/兩` | `NUMERALS` KDoc |
| 无编号标题后缀必须由分隔符引出（含左括号） | `UNNUMBERED_WORDS` / `SUFFIX_DELIMITERS` KDoc |
| `matches()` = 全串匹配（Python `re.fullmatch`） | `ChapterSplitter` 类 KDoc「起始锚定由两处冗余提供」 |
| 首个标题不在 block 0 时补 `第 1 节` sentinel | `ChapterSplitter.split` 内联注释 |
| 零命中时按 200 段回退固定分节 | `split` 的 `fixedSections(paragraphs.size, fallbackParagraphsPerSection)`，默认 200 |
| NUL 比例阈值 0.3、UTF-16 BOM 走码元口径、否则字节口径 | `looksLikeText` KDoc 与实现 |
| `sniff` 只读 4096 字节、`readBytesUpTo` 截断 | `TxtParser.sniffBytes` / `readBytesUpTo` |
| 32MiB、`>` 而非 `>=`、守卫在 `readBytes()` 之前 | `MAX_FILE_SIZE_BYTES` KDoc、`requireWithinSizeLimit` |
| 报错文案与 `humanSize` 的 MB 分档 | `BookParser.kt` `bookTooLargeMessage` / `humanSize` |
| 前缀"无法打开《书名》："、书名重复是期望 | `AppNavigator.openFailureMessage` KDoc |
| 只有 `parse` 抛才显示错误 | `AppNavigator.open` 的 `runCatching { bookIdOf(file) to parser.parse(file) }`（H-3 之前） |
| 书架按扩展名筛 `.txt`、不走 `sniff` | `DevShelfScreen` 的目录扫描（那句 `extension.equals("txt", ignoreCase = true)`）——**H-3 之前**；行号引用已删，原写的 `:55-56` 现在指向的是函数签名 |

### 4.1 ★ 复算工具本身怎么被验证的 —— 44/44

**`tools/selftest_port.py`：把 `ChapterSplitterTest.kt` 与 `TxtParserTest.kt` 里的断言
逐条抄成 44 条断言喂给 Python 端口，全部通过（0 失败）。**
包含当时 `:book-core` 全部 `KNOWN LIMITATION` 用例（硬折行误切三形态、标题不在首行则永不可见、
长度守卫不再作用于整段）。端口若与已提交的 Kotlin 期望值不一致，这一步就会红。

> ⚠️ **"全部"是那一轮的全部，不是今天的全部。** `8aa843f` 之后 `ChapterSplitterTest` 多了一条
> `KNOWN LIMITATION - body text starting with 第N集 is miscut as a volume heading`，
> 而 **44 条自测里没有它**——Python 端口的 `isHeading` 也还没有卷标记模式与那份 60 字额度。
> 后果有界但真实：端口对**不含 `第N集` 的**语料仍然与 Kotlin 一致（§2 的章数因此照旧可信，
> 主力样本里没有卷标记），但**不能**再说"两套独立实现覆盖了全部已知边界"。
> 端口本身只存在于 scratchpad（见本文开头那条可复现性缺口），所以这条缺口**只能在重建端口时补**：
> 重建时请把卷标记那条模式与 `MAX_VOLUME_HEADING_LENGTH` 一并写进去，自测数会从 44 上去。
>
> **不在这 44 条里的 `KNOWN LIMITATION`（逐条列出，别再用"全部"这个词）：**
>
> | 用例 | 属于 | 语料覆盖 |
> | --- | --- | --- |
> | `KNOWN LIMITATION - body text starting with 第N集 is miscut as a volume heading` | `ChapterSplitter`（`8aa843f` 加） | 主力样本里没有卷标记，端口也没有这条模式 |
> | `KNOWN LIMITATION - sniff mistakes ASCII-dense binaries like PDF and JPEG for text` | `looksLikeText` | `renamed.jpg.txt`，§2.5 |
> | `KNOWN LIMITATION - sniff rejects BOM-marked UTF-32 that the detector decodes fine` | `sniff` ↔ `CharsetDetector` 不对齐（`4cd0021` 加） | **语料里没有 UTF-32 样本**；细节见 `book-core-contracts.md` §7.1 / §5.7 |
> | `KNOWN LIMITATION - a bare UTF-16 BOM becomes a one block mojibake book` | `looksLikeText` 的 `units == 0` + 解码链（`4cd0021` 加） | **语料里没有裸 BOM 样本**；同上 |
>
> 后两条也提示了一处**语料缺口**：`novel-utf8-bom.txt` 覆盖的是"带 BOM 且有正文"，
> 而"只有 BOM"与"UTF-32"这两种输入在本语料里**没有对应文件**，
> 它们目前只由 `:book-core` 的单测覆盖，设备侧从未走过。要不要补进语料留给 M2 的导入通道决定。

```
$ python3 tools/selftest_port.py
port self-test: 44 checks, 0 failures
```

这就是 §2 那些数字可以被当成"预期值"而不是"猜测"的原因：
**端口先用 Kotlin 单测的既有断言校准过，然后才拿去算生产尺度的语料。**

### 4.2 编码探测与解码不是靠猜的

`tools/Probe.java` / `tools/Decode.java` 直接加载**项目声明的同一个 jar**
（`com.github.albfernandez:juniversalchardet:2.4.0`，取自 `~/.gradle/caches`，**未跑 Gradle**、
不与并行任务抢构建锁），复刻 `CharsetDetector.detect` 与 `parse` 的解码步骤，
把解码后的 `String` 落盘成 UTF-8 交给 Python 端口分析。所以：

- "GBK 文件探测成 `GB18030`" 是**实测**，不是从 KDoc 推的；
- 段落/章节的复算跑在**与设备逐字符相同**的文本上，排除了 Python 与 Java 解码器差异。

### 4.3 为什么章数可以被精确预言

`prose.py` 的 `safe_paragraph()` 保证**没有一个正文段落的首行**会被 `isHeading` 接受。
这就是章数能被精确预言的原因，也是这组语料比"随便找一本小说"更适合做验收基线的地方。
`build_corpus.py` 内置两道硬断言：正文 ≥ 20 万字；`novel-gbk.txt` 全部字符可 GBK 编码。

### 4.4 ★ 撤回：`\s` **不是** ASCII 口径 —— 那是一处平台分歧，不是一条复算依据

上面那张表原先有一行写着「空行分隔正则 `\n\s*\n` 中 `\s` 是 **ASCII 口径**（Java 正则默认非
Unicode）」。**那句话对 JVM 与 Python 端口成立，对生产平台不成立，作为"复算依据"已撤回。**

`\s` 在两个平台上是两套语义：JDK 的 `java.util.regex` 里它恒等于 `[ \t\n\x0B\f\r]`；Android 的
正则由 ICU 承担，`\s` 展开成 `[\t\n\x0B\f\r\x{85}\p{Z}]`，**U+3000 全角空格在设备上算空白**。

Task 12 在同一个 HEAD、同一份真实中文网文语料（`real1`，5,934,305 字节 GBK；不在本语料目录里，
见文首那条可复现性缺口）上双平台取数：

| 平台 | block 数 | totalChars | 章数 |
|---|---|---|---|
| JVM 21.0.8 | 39,466 | 2,850,296 | 414 |
| Android（emulator-5554，SDK 36） | **39,467** | **2,850,292** | 414 |

差异只在**章节列表下标 353**（1-based 第 354 条）一处：107 → 108 块，其余 413 章逐项相同。
JVM 上的一个 45 字块在设备上裂成 17 + 24，差的 4 个字符正好闭合。**该块第 17–20 位是
LF、U+3000、U+3000、LF——一行只有两个全角空格。** 设备把它当空行，JVM 不当。做过两次独立复现
（Gradle 与 `am instrument` 各一次）。

> ⚠️ 派发里把它写作"第 353 章"。**353 是 0-based 下标**；按 1-based 数是第 354 条。两个数指的
> 是同一章，别在核对时错开一格。

后果不止"少一块"：`Anchor` 按 `blockIndex` 存，所以**块索引是平台相关的**，于是 `:book-core` 里
所有断言段数/块索引的 JVM 单测**对设备行为不是权威的**。

**已修（`54bca03`）。** 裁决是把 `\s` 换成显式码位集合并**对齐到设备当时的行为**：中文网文里
"一行只有全角空格"就是视觉空行，把它当段落分隔更正确，且设备行为零变化、已存进度不失效。
修完后 **两平台一致，期望值统一为 39,467 块 / 414 章 / 2,850,292 字**（JVM 侧实测确认）。
收了哪些码位、故意不收哪些（尤其三个不换行空格 U+00A0/U+2007/U+202F）、为什么，逐条写在
`book-core` 的 `REGEX_WHITESPACE_CODE_POINTS` 的 KDoc 里。守它的是一对**同输入同期望**的双平台
哨兵（`PlatformWhitespaceContractTest` / `PlatformWhitespaceInstrumentedTest`，共用
`book-core/src/crossPlatformTest` 下的同一份向量）。

**同类风险已扫查完**（全仓库只有 6 处正则，2 处在 `settings.gradle.kts`）：`ChapterSplitter` 的
`SUFFIX_DELIMITERS` 含 `\s`、英文标题模式含 `\s` 与 `\d`，两处一并修好。`\d` 在设备上等于
`\p{Nd}`（实测命中全角数字 U+FF11 与阿拉伯-印度数字），这里刻意只收 ASCII。`\w`/`\b` 同样分歧
（设备上汉字算词字符），但本仓库没有用到。

**另一处也要更正：`inkport.JAVA_WS` 那个括号。** 表里原写「`inkport.JAVA_WS` 显式列出（排除
U+00A0/2007/202F）」。Kotlin 的 `Char.isWhitespace()` 实现是
`Character.isWhitespace(c) || Character.isSpaceChar(c)`——**有第二项**，所以那三个不换行空格在
`trim()` 眼里**是**空白，会被剥掉；端口按 `Character.isWhitespace` 单项建的 `JAVA_WS` 排除了
它们，是**错的**。影响有界：`real1` 与本语料里那三个码位出现 0 次（`real1` 的空白码位普查只有
U+0009 一次、U+000A、U+0020、U+3000 四种），所以 §2 的预期值不受影响。重建端口时请一并修。

**`trim()` 这条路径本身实测两平台一致**：24 个候选码位的 `Char.isWhitespace()` 与 `trim()` 结果
在 JVM 21.0.8 与 emulator-5554 上逐个相同。这是实测结论，不是"同源所以应该一致"的推断——
双平台哨兵里那条 `trimSemanticsAgreeWithTheSharedVectors` 就是它。

---

## 5. 静态不可判定：只能在设备上定的项

| 项 | 为什么定不了 | 建议怎么定 |
|---|---|---|
| ~~Android 上 `Charset.forName("GB18030")` 是否可用~~ **已判定（Task 12，设备实测）：可用。** | 曾经"没有设备证据"。现在有了：`novel-gbk.txt` 在 emulator-5554 上解出 **0 个 U+FFFD**，与 `novel-utf8.txt` 逐字相同 | 已完成，不必再验；这一行留着是为了记住它曾经是"静态不可判定" |
| `broken.bin.txt` / `renamed.jpg.txt` 的**精确**块数与字符数 | 依赖 Android UTF-8 解码器对非法序列发多少个 U+FFFD（"maximal subpart"策略的实现细节）。**章数（4 / 1）与"能打开不崩溃"这两条结论是稳的**；608 / 6 块与 65,536 / 65,496 字符不保证 | 只核对章数与不崩溃，块数当参考 |
| ↑ **Task 12 实测：预测确实不符，而这一行早已声明"不保证"，所以不是回归。** `renamed.jpg` 的 maxBlockChars 实测 **51,216**（文档预测 51,178）、U+FFFD **28,396**；**章数 1 ✓**。`broken.bin.txt` 在 H-3 之后已被拒（`sniff=false` → `UnsupportedBookFormatException`），所以它那一列现在不可达 | 保持这个 framing：这一行的判据是"章数 + 不崩溃"，块数与字符数**从来不是**验收项 | — |
| 翻页流畅度、`renamed.jpg.txt` 那个单块（预测 51,178 字符，**实测 51,216**）的排版耗时 | 纯性能，与解析规则无关 | 主观 + `pico-cli log` 看有无 ANR |
| `oversize.txt` 从点击到报错的延迟 | SHA-256 读 33 MiB 的实际 I/O 速度（且 H-4 后哈希已移到守卫之后） | **Task 12 实测：1 ms。** 即 H-4"哈希移到守卫之后"没有被改回去——若哈希仍在守卫之前，这里必然是秒级 |
| 退出重进的位置恢复（M1 核心项） | 与语料无关，取决于 `ProgressRepository` / `Anchor` | 单独验 |
| `novel-inline-newline.txt` 里 62 个含内部 `\n` 的块怎么渲染 | Task 6 已知边界：块内 `\n` 计入 `text.length`、**占一个锚点字符位**。排版层如何呈现它未在 KDoc 中约定 | 看标题与正文首行是否挤在一行/是否多出空隙；无论如何**不应**影响目录与百分比单调性 |
| 翻页热区能否点到 | `pico-cli shell input tap` 对空间容器**一个事件都送不到** | 只能人工点，或加临时钩子。见 `device-pipeline.md` §5 |

---

## 6. 推书与核对步骤

### 6.0 ★ 为什么这一节被重写过：原来的核对表**没法执行**

原先的核对顺序写的是「`novel-gbk` —— 不乱码 + **63 章** + 首条 `楔子 风起于微末` + 倒数第二条
`第两百三十五章 归途`」这种形状。**M1 没有目录页 UI，章数与章节标题在屏幕上根本看不到。**
Task 12 实测确认屏幕上只有：

| 位置 | 屏幕上真的能看到 | 看不到 |
|---|---|---|
| 书架 | **文件名**（`nameWithoutExtension`），以及打开失败时的错误文案 | 章数、书名元数据、封面 |
| 阅读页 chrome | `chapterTitle`（**当前**章的标题）、`p/总 · x%` | 章列表、章数、任意"第 N 条标题" |

也就是说"63 章"、"首条标题"、"倒数第二条标题"这三样**不是**人眼可核对项。照原文执行只会得到
一个无法证伪的"看起来对"。

**改法：把结构性数字交给设备侧 instrumented 测量，把屏幕上真能看见的东西留给人眼。**
两半都要，缺一半就退回不可证伪。

### 6.1 推书（顺序是承重的）

> 注：下面的循环里多了一个 **`blank.txt`**（8 字节，只有空格与换行）。它是 `4cd0021` 引入
> `BlankBookFileException` 之后补的**第 9 个**文件，本文别处说的"8 个文件"指的是原始那一批，
> 数不上它。它的判据在 §6.3 第 8 行。

```bash
CORPUS=<语料目录>
PKG=tech.illusion.inkspace
DEST=/sdcard/Android/data/$PKG/files/

# ① 先装 APK。**必须在 push 之前**，见 device-pipeline.md §3.4(b)。
pico-cli app install -d emulator-5554 app/build/outputs/apk/debug/app-debug.apk

# ② 再**启动一次**应用。app install 只建出 /sdcard/Android/data/$PKG/，
#    files/ 要应用自己跑过一次才有；否则 push 会报 "1 file pushed… Push failed"。
pico-cli app start -d emulator-5554 $PKG

# ③ 然后才推。先只推 3 本好书，确认主链路
for f in novel-gbk.txt novel-utf8.txt novel-utf8-bom.txt; do
  pico-cli files push -d emulator-5554 "$CORPUS/$f" "$DEST"
done
# 再推边界样本
for f in novel-inline-newline.txt novel-with-toc.txt broken.bin.txt renamed.jpg.txt blank.txt; do
  pico-cli files push -d emulator-5554 "$CORPUS/$f" "$DEST"
done
# 最后推大文件（33MB，push 本身要点时间）
pico-cli files push -d emulator-5554 "$CORPUS/oversize.txt" "$DEST"

# ④ 校验落位（**每次取数前都做一遍**，理由见下面那条警告）
pico-cli files ls -d emulator-5554 "$DEST"
```

> ⚠️ **`connectedAndroidTest` 收尾会卸载 APK，连带删掉整个 `$DEST` 目录。** Task 12 因此丢过
> 一次全部 10 个文件。要在设备上**反复**取数，就不要走 Gradle 的 `connectedAndroidTest`，改用
> `am instrument` 直接驱动已装好的 test APK。完整命令见 `device-pipeline.md` §2。

### 6.2 结构性数字：设备侧 instrumented 测量（不是人眼核对）

`novel-*` 的块数 / 章数 / 首末标题这些，用一条**临时** instrumented 测试对着 `$DEST` 里的真实
文件跑真实 `TxtParser`，把结果 `println` 出来再从 logcat 取。形状（Task 12 用过的那条）：

```kotlin
@RunWith(AndroidJUnit4::class)
class CorpusOnDeviceTest {
    @Test fun measure() {
        val dir = File("/sdcard/Android/data/tech.illusion.inkspace/files")
        for (f in dir.listFiles()!!.sortedBy { it.name }) {
            val r = runCatching { TxtParser().parse(f) }
            println("CORPUS ${f.name} " + r.fold(
                { "blocks=${it.blocks.size} chapters=${it.chapters.size}" +
                  " first=${it.chapters.first().title}" +
                  " maxBlockChars=${it.blocks.maxOf { b -> b.text.length }}" +
                  " fffd=${it.blocks.sumOf { b -> b.text.count { c -> c == '\uFFFD' } }}" },
                { "threw=${it::class.simpleName}: ${it.message}" }))
        }
    }
}
```

驱动与取数（**不要**用 `connectedAndroidTest`，见上面那条警告）：

```bash
pico-cli shell -d emulator-5554 "am instrument -w -r \
  -e class tech.illusion.inkspace.CorpusOnDeviceTest \
  tech.illusion.inkspace.test/androidx.test.runner.AndroidJUnitRunner"
pico-cli log -d emulator-5554 --tag System.out -n 0 | grep CORPUS
```

**通过判据 = 逐项等于 §2 的预期表**，其中"不保证"的那几项（`broken.bin` / `renamed.jpg` 的块数
与字符数）按 §5 只核对章数。这条测试**是临时件，用完删**——它读的是设备上的绝对路径，进不了
提交的测试套。

> **Task 12 的实测结果：8 个语料 × 60 项断言全中。** 逐项包括：`blank.txt` 抛
> `BlankBookFileException`；`broken.bin.txt` 在 H-3 之后被 `sniff` 拒（`UnsupportedBookFormatException`）；
> `oversize.txt` 在 **1 ms** 内抛 `BookTooLargeException`；`novel-gbk` 的 U+FFFD 为 **0**
> （GB18030 在 Android 上可用，§5 那条"静态不可判定"由此判定）。两处与预测不符的项见 §5 那两行，
> 文档早已声明"不保证"，**保持那个 framing**。

### 6.3 屏幕上真能看见的：人眼核对

按下面的顺序点（书架显示的是 `nameWithoutExtension`，按名称排序）：

| # | 打开 | 通过长什么样 | 失败长什么样 |
|---|---|---|---|
| 1 | `novel-gbk` | 第一屏是通顺中文；chrome 里 `chapterTitle` 非空、`1/总 · 0%` | 满屏 `�`（GB18030 回落 UTF-8）；或 chapterTitle 空 |
| 2 | `novel-utf8` | 第一屏与第 1 步**逐字相同**（编码探测对照） | 两者不同 ⇒ 探测或解码链有问题 |
| 3 | `novel-utf8-bom` | 第一屏与第 2 步逐字相同，且**首字不是不可见方块**（BOM 未剥会让首段变成 `﻿…`） | 首字异常 |
| 4 | `novel-inline-newline` | chapterTitle 是**真标题**，不是 `第 N 节` | 出现 `第 N 节` ⇒ Critical-2 护栏破了 |
| 5 | `novel-with-toc` | 能打开、能一直翻到书尾 | 中途卡住或崩 |
| 6 | `broken.bin` | 书架上出现"无法打开《broken.bin》：…"（H-3 之后应被拒） | 打开成乱码书 ⇒ H-3 被改回了 |
| 7 | `renamed.jpg` | **先往下滚书架**——10 本书时它落在 `LazyColumn` 的折叠线以下，**不是被过滤**。打开后是乱码段落、不崩溃（**JPEG 漏过是已知边界**） | 崩溃 |
| 8 | `blank` | "无法打开《blank》：这个文件里没有可读的文字，它可能只包含空格和换行。"（**逐字核对**） | 别的文案，或打开成空书 |
| 9 | `oversize` | **逐字核对 §2.6 那句中文**；之后书架仍可用 | 卡住 / ANR / 书架失效 |
| 10 | 回到 `novel-gbk` | 翻若干页 → 回书架 → 打开别的书 → 回书架 → 再打开它，`p/总` 回到离开时那一页 | 回到第 1 页 ⇒ 进度链断 |

第 8 条那句文案 **Task 12 是它第一次在设备上出现**（`BlankBookFileException` 由 `4cd0021` 引入）。
第 10 条已有设备哨兵：`AppRootWiringInstrumentedTest.leavingAndReopeningABookKeepsItsPosition`
（真实 `TxtParser` + 真实 `ProgressRepository` + 真实书架点击），所以人眼这一步是**冗余确认**、
不是唯一防线。

> **每条验收项都要有"通过什么样"和"失败长什么样"两面**（裁决原文），
> 否则像"62 章"这种结论**不可证伪**。上表的第 4 列与 §3 就是那另一面。

### 6.4 Task 12 的 instrumented 全量结果

**32/32 全绿**（`:book-android` 16 · `:app` 11 · `:data` 5）。Task 13 加了 5 条双平台哨兵后是
**37**（`:book-android` 21）。

> **核实条数请直数 `@Test`**（`grep -rnE "^[[:space:]]*@Test"`），别加 XML 目录里的 `tests=`：
> `:book-android:test` 之类的 JVM 任务跑 debug + release **两个变体**，把所有 XML 加起来会得到
> 虚高值。这条陷阱在 `verification-methodology.md` 里有专门一节。
