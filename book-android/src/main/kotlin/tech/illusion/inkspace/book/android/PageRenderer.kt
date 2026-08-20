package tech.illusion.inkspace.book.android

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import tech.illusion.inkspace.book.Block
import tech.illusion.inkspace.book.layout.LineBox
import tech.illusion.inkspace.book.layout.Page
import tech.illusion.inkspace.book.layout.Typography
import kotlin.math.abs

/**
 * 把一页的行框还原成可渲染的 [AnnotatedString]。
 *
 * 整页合成**单个** [AnnotatedString] 是刻意的：整页共享一个 `TextLayoutResult`，使 M3 的选区计算
 * 全部落在同一个坐标系里，无需跨 composable 拼接。
 *
 * 调用方必须把 [ComposeLineBreaker.textStyle] 的返回值原样用作 `BasicText(style = ...)`，
 * 否则断行与分页立刻分叉。
 *
 * ### 为什么这里不用 `ParagraphStyle`，而用 `"\n\n"` 连接块
 *
 * 块之间必须硬断行（块 b+1 的首字不得续在块 b 末行的尾巴上）。两种表达方式：给每个块套一层
 * `withStyle(ParagraphStyle(...))`，或把块文本用换行连起来。本实现选后者，理由：
 *
 * - `\n` 硬断行的语义是本任务**必须**验证的契约（见 [tech.illusion.inkspace.book.layout.LineBreaker]
 *   的三条 `\n` 口径），androidTest 已逐条实测；而"空 `ParagraphStyle` 区间是否一定产生段落边界、
 *   零长度区间是否会被合并掉"是额外的、未经验证的分叉版行为。少一个未验证假设。
 * - `ParagraphStyle` 需要 sp 单位的 `lineHeight`，而 [Typography] 全是 px；在这里再做一次 px→sp
 *   换算就等于把样式的真相源一分为二（另一半在 [ComposeLineBreaker.textStyle]），两边一旦漂移，
 *   症状就是"分页与渲染的断行不一致"这种最难查的偏差。
 *
 * 而且它还多解决一件事：`ParagraphStyle` **根本没有段间距字段**（实测解包 `ui-text-android:1.0.5`
 * 逐个 `javap`，只有 `textAlign` / `textDirection` / `lineHeight` / `textIndent` / `platformStyle` /
 * `lineHeightStyle` / `lineBreak` / `hyphens` / `textMotion`），而用换行可以把段间距画成一个真实的行。
 *
 * 代价（已知边界，见报告）：
 * - 渲染文本比"块文本的拼接"每个块间界**多两个 `\n` 字符**。渲染偏移 →
 *   [tech.illusion.inkspace.book.Anchor] 的映射因此不是简单相加，M3 做选区/划线时必须按下面
 *   「偏移映射」一节算。
 * - **段首缩进**表达不出来（理由见下面专门一节），段间距则只能表达"整整一个行高"这一档。
 *
 * ### ⚠️ 调用方契约：[Typography.paragraphSpacingPx] 必须等于 `lineHeightPx(typography)`
 *
 * 本实现把每个块边界画成**恰好一个空行**（块间用 `"\n\n"` 连接），而
 * [tech.illusion.inkspace.book.layout.Paginator] 按 [Typography.paragraphSpacingPx] 预留高度。
 * 两者只有在"段间距 == 一个行高"时才逐像素相等：
 *
 * - `spacing == lineHeightPx` ⇒ 预留 == 实绘（实测：900px 宽 / 24px 字 / 视口 600px、30 段落，
 *   9/9 页 `预留 == 实绘 == 572px`，含每页 4 段的多块页面）；
 * - `spacing < lineHeightPx`（含 `0f`）⇒ 实绘 **>** 预留 ⇒ **页底溢出**；
 * - `spacing > lineHeightPx` ⇒ 实绘 < 预留 ⇒ 白扔空白。
 *
 * **分页与渲染本身都不会因此报错**（页底静默溢出或白扔空白），所以这条约束**由本函数开头的
 * `require` 强制**：`paragraphSpacingPx` 与 `lineHeightPx(typography)` 相差 >= 0.5px 时**直接抛
 * `IllegalArgumentException`**，在开发期崩掉，而不是留到真机上表现为溢出。
 *
 * 取得自洽 [Typography] 的正确入口是 [ComposeLineBreaker.withBlankLineParagraphSpacing]。
 *
 * **不要指望"绕过 helper 会在 code review 里被看见"**——本文件早先的注释这么写过，那是错的：
 * [Typography] 是 `book-core` 里 4 个参数全公开、无默认值的普通 data class，绕过 helper 的自然写法
 * 不是 `copy(...)` 而是**直接调主构造函数**（`Typography(24f, 1.8f, 0f, "system")`），比走 helper 还
 * 少打字，而且 `0f` 恰好是仓库里所有现存字面量用的值。所以护栏必须是可执行的 `require`，不是注释。
 *
 * 三条哨兵：`renderedHeightEqualsPaginatorReservedHeight`（经 helper 对齐时逐像素相等，覆盖多块多页）、
 * `paragraphSpacingMustEqualLineHeightKnownLimitation`（偏离时预留 != 实绘，两个方向都测）、
 * `renderPageRejectsSpacingThatIsNotOneLineHeight`（`require` 真的挡住了直接构造那条路径）。
 *
 * ### ⚠️ 为什么**不用** `TextStyle.textIndent` 做段首缩进（两条独立理由，都已实测）
 *
 * 首行缩进看起来是更地道的中文排版做法，`TextStyle` 也确实有 `textIndent`，而且它在 `\n` 连接的整页上
 * 逐段生效。**但它不能用**，两条理由各自独立成立：
 *
 * 1. **粒度不匹配 ⇒ 分页与渲染系统性不一致。** 缩进的语义锚定在"每个硬断行段的首行"，而
 *    [ComposeLineBreaker.breakLines] 量的是**整块**、本函数量的是**页内片段**：跨页续排的片段在分页
 *    眼里是"续行、不缩进"，在渲染眼里却是"段首、要缩进"，断点整体前移、多挤出一行。
 *    实测 900px 宽 / 24px 字 / 视口 600px 的一段长文：**14 页里 12 页页底溢出**
 *    （分页 13 行 vs 渲染 14 行，渲染高 616px > 视口 600px）。只有块首那一页和有余量的末页是对的，
 *    而长章节里绝大多数页都是跨页续排。**参数写在共享 `textStyle` 上救不了这个问题**——
 *    共享的是参数，不一致的是测量对象。
 * 2. **它分不清"块边界的 `\n`"和"段内的 `\n`"。** 缩进按硬断行段生效，所以块内换行之后那一行**也会
 *    被缩进**（实测 480px 宽 / 48px 字：无缩进每行 10 字，加 2 字缩进后 `\n` 之后那一行同样只剩 8 字）。
 *    而 `Block.text` 的段内 `\n` 来自"用空行分段、但段落内部硬换行"的 TXT（见
 *    `TxtParser.splitParagraphs`），那是**软换行、不是新段落**，缩进它在视觉上就是错的。
 *    这条比第 1 条更根本：即使有人把粒度问题修好了，这条仍然成立。
 *
 * 要做首行缩进，得把片段再按硬断行切块、逐块套 `ParagraphStyle` 并按"是否紧跟 `\n`"决定缩进，
 * 同时先验证"空 `ParagraphStyle` 区间也产出一行"（孤立空行片段会退化成空区间）。那是一次真正的重构。
 *
 * ### 行尾 `\n` 会被去掉一个
 *
 * 每个块片段（segment）末尾若有一个 `\n`，这里会去掉它。这不是美化，是**保持行数一致**：
 * Android 的 `StaticLayout` 对以 `\n` 结尾的文本会多产出一个零长度末行，而 `Paginator` 明确跳过
 * 零长度行（见 `Paginator.paginate` 里 `if (end <= lineStart) continue`）。不去掉的话，
 * 每个"页面在块内换行处断开"的页面都会比分页时算的多绘一行，直接溢出页底。
 *
 * 去掉一个而不是全部：片段 `"甲\n\n"` 分页时是 2 行（`"甲\n"` 与 `"\n"`），去掉末尾一个得
 * `"甲\n"`，渲染仍是 2 行（"甲" + 一个空行），与分页一致；全部去掉就只剩 1 行，空行没了。
 *
 * 这一步与块间的 `"\n\n"` 连接符**都是承重的**，各有哨兵（实测红集合见报告 R2-4 的变异矩阵）：
 * 去掉去尾、或把连接符改回单个 `\n`、或整条删掉，都会打红
 * `renderedHeightEqualsPaginatorReservedHeight` 与 `renderedPageHasExactlyThePaginatedLineCount`。
 *
 * ### 偏移映射（给 M3 的选区/划线）
 *
 * 设本页的块片段依次为 `s0, s1, …`（已按上面规则去掉行尾 `\n`），则片段 `si` 的第一个字符在返回值
 * 中的偏移是 `Σ(j<i) (sj.length + 2)`——`+2` 是那个 `"\n\n"` 连接符。反向映射时注意两件事：
 * 连接符的两个字符在块里**都不存在**（它们是渲染层加的），而被去掉的那个行尾 `\n` 在块里**真实存在**、
 * 占一个锚点字符位却不在渲染文本里。
 *
 * ### [typography] 只被 `require` 使用，**不影响返回值**
 *
 * 本函数的输出只由 [page] 与 [blocks] 决定；[typography] 唯一的作用是那道前置检查。所以"用对齐过的
 * typography 去渲染一批由未对齐 typography 分出来的页"得到的字符串与未对齐时**完全相同**——
 * `paragraphSpacingMustEqualLineHeightKnownLimitation` 正是靠这一点在不触发 `require` 的前提下测量
 * "偏离约束会怎样"。
 *
 * 与"行的几何"有关的样式一律来自 [ComposeLineBreaker.textStyle]（调用方已经把它交给了 `BasicText`），
 * 本函数不在这里从 px 的 [Typography] 再算一份等价样式——那需要 `Density`，而且会把样式的真相源一分为二。
 *
 * ### 为什么是 [ComposeLineBreaker] 的扩展函数而不是顶层函数
 *
 * 上面那道 `require` 需要 [ComposeLineBreaker.lineHeightPx]，也就是**实测**行高而不是算术值：
 * 行高向上取整到整像素，两者会差零点几像素，让预留与实绘对不上。
 *
 * ⚠️ 这里早先写的是"差 0.6px 也会让预留与实绘对不上"。**那个 0.6 是 `48×1.8` 这一档排版参数
 * 的差值，不是普适下界**——`SPACING_TOLERANCE_PX` 的 KDoc 已经明确否认过把它当普适事实
 * （差值在 `[0, 1)` 上大致均匀，约半数参数低于 0.5px 的容差、会被这道 `require` **放行**）。
 * 所以本节的理由只到"实测 ≠ 算术"，别再从那个 0.6 往下推。
 *
 * 做成扩展函数而不是搬进类体，是为了不让 [ComposeLineBreaker] 的类体
 * 与公开表面积再长大一圈（它已经承载了样式/行高/缓存三件事）；调用点与成员方法完全一致：
 * `breaker.renderPage(page, blocks, typography)`。
 *
 * 早先这条理由写的是"保留本文件与 `segmentText` 的私有性"——[segmentText] 现在是 `internal`
 * （为了让那层 clamp 有可执行哨兵，见它的 KDoc），所以那半句已不成立，去掉了。
 *
 * ### ⚠️ [blocks] 必须是**产出 [page] 的那一份**
 *
 * `LineBox.blockIndex` 只在产出它的那份块流里有意义。喂另一份等长列表 ⇒ `getOrNull` 取到
 * **别的块的文本**；喂较短的列表 ⇒ 取到 `null`、那一段整体不画。两种后果都**不抛、不报错**，
 * 上面那道 `require` 只看 [typography]，管不到这件事。
 *
 * 下面「[typography] 只被 `require` 使用，不影响返回值」那一节说的是"输出只由 [page] 与
 * [blocks] 决定"——**那句话不含"[blocks] 可以随便换一份"的意思**，恰恰相反：它把 [blocks]
 * 列成了决定输出的两个输入之一。调用方侧的消除方式见 `ReaderViewModel.blocks` 的 KDoc
 * （`:app` 已改成由持有 `page` 的那个对象同时交出 `blocks`，不再有第二份可传）。
 */
fun ComposeLineBreaker.renderPage(
    page: Page,
    blocks: List<Block>,
    typography: Typography,
): AnnotatedString {
    // 硬失败，不是警告。违约的后果是页底静默溢出（实测直接构造 Typography(24f, 1.8f, 0f, "system")
    // 时每页都溢出，且不报任何错），所以必须在开发期就崩。
    // 溢出多少**随视口/字号/块长而变**，不要记成一个固定数：900×600 那一配置实测均匀 148px/页，
    // 复审在它自己的配置上量到 176px/页 与末页 132px。方向一致、数值不同——
    // 这里只给样本，不给区间（早先写过的 "130~180px" 是围着 3 个样本取整，没有推导依据）。
    val expected = lineHeightPx(typography)
    val actual = typography.paragraphSpacingPx
    require(abs(actual - expected) < SPACING_TOLERANCE_PX) {
        "paragraphSpacingPx 必须等于一个行高：实际 $actual，期望 $expected（相差 ${abs(actual - expected)}）。" +
            "renderPage 把每个块边界画成恰好一个空行，段间距偏小会让页底溢出、偏大会白扔空白，两者都不报错。" +
            "正确取值方式：ComposeLineBreaker.withBlankLineParagraphSpacing(typography)"
    }
    return buildAnnotatedString {
        val lines = page.lines
        var i = 0
        var firstSegment = true
        while (i < lines.size) {
            // 同一个块的**连续**行合并成一个片段。刻意不用 groupBy：groupBy 会把同一 blockIndex 的
            // 非连续行也并成一段，一旦出现（不该出现，但 LineBox 列表是外部数据）就会把中间那个块的
            // 文本整段吞掉，而不是暴露出来。
            val blockIndex = lines[i].blockIndex
            var j = i
            while (j + 1 < lines.size && lines[j + 1].blockIndex == blockIndex) j++

            val text = blocks.getOrNull(blockIndex)?.text
            if (text != null) {
                // 块边界画成**恰好一个空行**：`"\n\n"` 里第一个 `\n` 结束上一段的末行、第二个 `\n` 自成
                // 一个空行。这个空行就是段间距的实体，所以它要求
                // `paragraphSpacingPx == lineHeightPx`（见 KDoc「调用方契约」）。
                //
                // **页首不加**，与 `Paginator` 里 `if (current.isNotEmpty())` 才累加段间距一一对应：
                // 页首那一块在分页时没有被预留段间距，这里也就不能画。两边都是"块段数 - 1"份。
                if (!firstSegment) append("\n\n")
                firstSegment = false
                append(segmentText(text, lines[i], lines[j]))
            }
            i = j + 1
        }
    }
}

/**
 * `require` 的容差。
 *
 * **这道 `require` 的目的是拦住整体性误用——"调用方压根没走
 * [ComposeLineBreaker.withBlankLineParagraphSpacing]"**。那种失败的主要形态是 `paragraphSpacingPx`
 * 停在 `0f`（仓库里所有现存字面量用的值），差的是**一整个行高**（实测 44~87px），容差 0.5px 以
 * 巨大余量抓得住。它**不是**、也不打算是亚像素漂移的检测器。
 *
 * **不要把它读成"任何错配都会被拦下"。** 我最初在这里写过"最小的真实错配是算术值 vs 实测值，
 * 实测差 0.6px，大于容差"——**那是把一个巧合当成了普适事实**。行高是**向上取整到整像素**的，
 * 所以"算术值 vs 实测值"的差在 `[0, 1)` 上大致均匀分布，**约半数排版参数低于 0.5**，会被放行：
 *
 * ```
 * 48 × 1.8  → 算术 86.4  / 实测 87.0 / 差 0.60 → 拦下（这就是那个巧合）
 * 48 × 1.81 → 算术 86.88 / 实测 87.0 / 差 0.12 → **放行**
 * 40 × 1.52 → 差 0.20                          → **放行**
 * ```
 *
 * 放行的后果是每个块边界差零点几像素，视觉上可忽略，因此**接受**。
 *
 * 至于"为什么不收紧到 0.05"：**今天并没有浮点噪声要吸收**——
 * [ComposeLineBreaker.withBlankLineParagraphSpacing] 是
 * `typography.copy(paragraphSpacingPx = lineHeightPx(typography))`，同一个 `Float` 原样搬过去，
 * 所以正确路径上 `abs(actual - expected)` 恒为 `0.0f`；收紧到 0.05 只会打红测试里那个故意的
 * `+0.4f` 探针。这 0.5px 的余量是留给**将来**的：`Typography` 一旦经持久化往返（存成 double/字符串
 * 再读回）或 dp↔px 单位换算传进来，就会出现今天不存在的尾差。**这是前瞻余量，不是对当前事实的断言。**
 *
 * 容差两侧的行为由 `renderPageRejectsSpacingThatIsNotOneLineHeight` 钉住：`lineHeight - 0.6f` 拦下、
 * `lineHeight + 0.4f` 放行。那个 `-0.6f` 对应的是 **`48×1.8`**（用例里 `typography()` 的默认值，
 * 实测行高 87.0，算术值 86.4，差 0.60）——与上面代码块第一行是同一档。
 * `24×1.8` 是另一档（算术 43.2 / 实测 44.0 / 差 **0.80**），不要混。
 */
private const val SPACING_TOLERANCE_PX = 0.5f

/**
 * 取块文本上 `[first.startChar, last.endChar)` 的片段，并去掉末尾的一个 `\n`（理由见 [renderPage]）。
 *
 * `internal` 而不是 `private`：这层 clamp 是别处论证的落点（见下），必须有可执行哨兵，而
 * [renderPage] 需要一个真实的 [ComposeLineBreaker] 接收者（`TextMeasurer` + `Density`），
 * 纯 JVM 单测里构造不出来。把判据本体开放到模块内，就能像 `book-core` 的
 * `looksLikeText` 那样直接喂参数验证。哨兵：`PageRendererSegmentTest`（`:book-android` 的
 * **JVM 单测**，不需要设备）。
 *
 * ### ⚠️ 这层 clamp 是 [ComposeLineBreaker.breakLines] "不 clamp"那条论证的**唯一**落点
 *
 * 依赖方向是单向的、必须成对读：
 *
 * - [ComposeLineBreaker.breakLines] 刻意**不** clamp 断行器返回的 `ends`，它的 KDoc 明确把
 *   "越界不会导致崩溃"这件事**外包给本函数**（"渲染层 renderPage 自己做了安全 substring"）。
 * - [tech.illusion.inkspace.book.layout.Paginator] 也不校验，会把越界的 `end` 原样封进
 *   `LineBox`（由 `PaginatorTest` 的
 *   `a line breaker that returns out of bounds ends produces out of bounds line boxes` 钉住，
 *   纯 JVM）。
 * - 于是越界值一路走到这里的 `substring`，**只有这里挡得住**。删掉本函数的两个 `coerceIn`
 *   等于让那条论证静默失效，阅读页 `StringIndexOutOfBoundsException`。
 *
 * **早先这里写着"这层 clamp 没有哨兵：删掉它 androidTest 16 条全绿"，那句话是本轮补哨兵的
 * 直接动机**——它字面上邀请后来者删掉这几行（"防的是将来"），而上游那条论证正压在它身上。
 * 现在有哨兵了：`PageRendererSegmentTest` 里越界/负值两个方向各一条，删掉任一个 `coerceIn`
 * 即变红（实测红集合三条，失败消息是 `StringIndexOutOfBoundsException`，不是断言不等）。
 *
 * 仍然如实记着的部分：**真实链路上越界不会发生**（真实 Compose 的 `ends` 恒在界内，
 * `lastEndEqualsTextLengthAndAllEndsAreInBounds` 在 8 个 fixture × 4 个宽度上验过），
 * 所以 androidTest 那 16 条确实抓不到它。这层 clamp 防的是"某个 `LineBox` 来源不再守契约"，
 * 而那个来源现在包括**测试替身**与 M2 的新格式。
 */
internal fun segmentText(text: String, first: LineBox, last: LineBox): String {
    val start = first.startChar.coerceIn(0, text.length)
    val end = last.endChar.coerceIn(start, text.length)
    return text.substring(start, end).removeSuffix("\n")
}
