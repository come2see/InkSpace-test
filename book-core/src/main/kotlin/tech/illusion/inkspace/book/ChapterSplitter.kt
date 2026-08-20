package tech.illusion.inkspace.book

/**
 * TXT 没有结构化目录，只能靠标题正则切分。
 *
 * 关键约束：标题必须**独占一行、足够短、且不是一个句子**。否则正文里出现"第一章"字样就会被
 * 误判成章节，在长篇小说里这种误切会产生几百个假章节，目录直接不可用。三道守卫
 * （**起始锚定**、长度上限、[SENTENCE_END_CHARS]）见 [isHeading]，新增模式不得绕过。
 *
 * ⚠️ **"三道守卫对所有模式一视同仁"这句话已经不再完整**（早先这里就是这么写的）：起始锚定与
 * [SENTENCE_END_CHARS] 仍然一视同仁，**长度上限已按模式分化**——卷标记拿到了
 * [MAX_VOLUME_HEADING_LENGTH] 这份额外额度，其余模式仍是 [MAX_HEADING_LENGTH]。分化本身是
 * 一次有意的例外，代价与方向问题写在 [MAX_VOLUME_HEADING_LENGTH] 里，别把它当成惯例照抄。
 *
 * **起始锚定由两处冗余提供，别以为其中一处是装饰**：[HEADING_PATTERNS] 里的 `^`，以及
 * [isHeading] 用的 `Regex.matches()`（它本身就要求全串匹配）。实测：
 * - 三条模式的 `^` **全部**去掉 → 零测试变红（`matches` 还在锚）；
 * - `matches` 换成 `containsMatchIn` 而保留 `^` → 零测试变红（`^` 还在锚）；
 * - 两者**同时**失效 → `does not treat a short mid-paragraph mention of 第一章 as a heading`
 *   与 `anchor guard still holds for multi-line paragraphs` 立刻变红。
 *
 * 也就是说两者互为冗余，谁都不是"真正承重的那一个"。改动时不要因为"`^` 反正没用"就删掉它，
 * 也不要因为"`matches` 反正全串匹配"就换成 `containsMatchIn`——单看任一侧都会得出错误结论。
 *
 * **输出契约**：返回值按 [Chapter.startBlock] **严格升序**。[BookIndex.chapterIndexOf] 明确要求
 * 调用方保证章节有序且自身不做校验，本类是 `chapters` 的生产方之一，因此有序性由这里负责。
 */
object ChapterSplitter {

    private const val MAX_HEADING_LENGTH = 30

    /**
     * 卷标记（`第N集`）专属的长度上限，比 [MAX_HEADING_LENGTH] 宽一倍。
     *
     * ### 这条豁免的方向是逆的，先把这点说清楚
     *
     * 「集」是本次新加进编号模式的字符（见 [HEADING_PATTERNS] 里的卷标记那条），它**新引入**了
     * "`第二集团军…` 这类正文短句被误切成章节"的风险；而本常量恰好只作用在这条新模式上，
     * 也就是说**豁免放宽的正是最需要守卫的那个位置**。这不是一件自然的事，是一次交换：
     *
     * - 换来的：真实语料里 43 条位于 block 首行的卷标记，30 字上限会拒掉 3 条（实测长度 31/32/32），
     *   放宽后 43 条全部识别。按本项目已确立的严重度排序（见 [SENTENCE_END_CHARS] 里对 `两` 漏切的
     *   判断）**目录空洞比多一条假条目更糟**，所以方向上仍然接受。
     * - 付出的：`第[数字]+集` 这条模式的误切窗口从 30 字扩到 60 字。真实语料里**没有**该形状的
     *   正文，所以这份风险是**未测量**，不是零——由
     *   `KNOWN LIMITATION - body text starting with 第N集 is miscut as a volume heading` 钉住。
     *
     * ### 60 是判断值，不是测量值
     *
     * **实测只给出下界**：被拒的 3 条是 31/32 字，这只证明 30 不够，给不出上界。把上限设成 32 就是
     * 拿一个样本当普适下界——本项目在这个陷阱上栽过两次（`SPACING_TOLERANCE_PX` 的 0.6px、
     * `PageRenderer.kt` 里那处刚清理掉的），不再犯。
     *
     * 60 的理由是形状而非数字：卷标记常把**卷名与首章名连写**（真实语料里就有一条形如
     * `第四十七集<卷名>第三百二十三章<章名>` 的合法卷标记，「集」后连空格都没有），所以它的自然
     * 长度是"两个标题之和"，给它 `2 × MAX_HEADING_LENGTH` 的额度。这个 2 倍是判断，将来若有更长的
     * 真实样本出现，改的是这个判断，不是"再往上贴一格"。
     *
     * ### 一条**不能用**的收窄办法
     *
     * "要求「集」后必须跟分隔符"能把误切风险压回去，但上面那条无空格的合法卷标记会因此丢掉
     * （真实语料实测存在），那是真实漏切，不用这招。
     *
     * ### 豁免范围刻意压到「集」一个字符
     *
     * `卷`/`篇` 同样是卷级词，直觉上"该一起豁免"，但它们的额度**一字未动**：裁决只覆盖「集」，
     * 而放宽一条已在服役的模式需要它自己的实测支撑。将来若 `第N卷` 也观测到连写形态，把它从
     * 章标记那条挪到卷标记这条是一行改动——但要带着自己的测量来。
     */
    private const val MAX_VOLUME_HEADING_LENGTH = MAX_HEADING_LENGTH * 2

    /**
     * 句末标点守卫：候选**首行**以这些字符结尾时一律不判为标题。
     *
     * **作用域已从"段"收窄到"首行"，这行字以前写的是"候选段"。** 段级作用域曾是本守卫刻意
     * 设计的一部分（它顺带挡住了"首行像标题、句号落在后面某行"的硬折行正文），修 Critical-2
     * （全书目录塌陷）时随 [firstLineOf] 一并收窄。丢掉的那块覆盖是真实的、不是零，完整论证与
     * 实测反证见 [firstLineOf] 的 KDoc，现存形态由
     * `KNOWN LIMITATION - hard-wrapped body text starting with a heading pattern is miscut` 钉住。
     *
     * 集合刻意**只收纯句末标点**。`！？…` 与半角 `.` 被排除，因为它们在真实标题里出现：
     * `第三章 谁在敲门？`、`第五章 快跑！`、`第一章 未完待续……`、`Chapter 1.` 都是常见写法，
     * 纳入会让这些章节整章从目录消失。按本项目已确立的严重度排序（见 Task 5 对 `两` 漏切的
     * 判断），**目录空洞比多一条假条目更糟**。而目前全部已知误切样本都以 `。` 结尾，收窄后
     * 拦截率不变。取舍由 ChapterSplitterTest 中
     * `keeps chapter titles ending with question or exclamation marks` 与
     * `keeps english headings ending with a period` 两条用例钉住。
     */
    private const val SENTENCE_END_CHARS = "。；;"

    /**
     * 无编号标题词表，长词在前（`序章` 必须排在 `序` 之前，否则可读性差，虽然回溯后结果相同）。
     * 这些词都可能作为普通词出现在正文里，所以下面第三条模式要求"整段就是该词"或
     * "该词 + 可选编号 + **显式分隔符** + 短后缀"，不允许裸后缀——`^序言.*$` 会把
     * "序言正文"、"序言里写道，……" 一类正文误切成章节。
     */
    private const val UNNUMBERED_WORDS =
        "番外篇|番外|楔子|引子|序章|序言|序|前言|后记|後記|尾声|尾聲|终章|終章"

    /** 编号标题里允许出现的数字字符。`两/兩` 覆盖网文高频的"第两百三十五章"；繁体形随 Big5 语料一并支持。 */
    private const val NUMERALS = "0-9零一二三四五六七八九十百千万两兩"

    /**
     * 无编号标题的后缀分隔符。含空白、间隔号、中英文冒号顿号句点、连接号，以及**左括号**
     * （`楔子（上）`、`序章(一)`、`楔子[上]` 是比 `楔子·雪夜` 更常见的写法）。右括号无需单列，
     * 由左括号引出后缀即可。
     *
     * ⚠️ **"空白"这一段以前写的是 `\s`，那是平台相关的写法，已修。** JDK 的 `\s` 是 ASCII
     * 口径、Android（ICU）的按 Unicode 展开，于是 `楔子<NBSP>上` 这类标题**在设备上是章节、在
     * JVM 上不是**。现在统一用 [REGEX_WHITESPACE_CLASS]。原先另有一个字面的全角空格
     * `　`，它已被那个集合收编，所以从这里删掉了——**不是漏了**。
     * 完整取舍见 [REGEX_WHITESPACE_CODE_POINTS] 的 KDoc。
     */
    private val SUFFIX_DELIMITERS = REGEX_WHITESPACE_CLASS + """·:：、．.\-—－（(\[〔【"""

    /**
     * 一条标题模式 + **它自己的**长度上限。
     *
     * 长度上限曾是单个 [MAX_HEADING_LENGTH] 管所有模式；卷标记需要额外额度
     * （见 [MAX_VOLUME_HEADING_LENGTH]）后改成随模式携带。[maxLength] **刻意没有默认值**：
     * 有默认值的话，将来新增一条模式会静默继承某个额度，而"这条模式该给多少字"正是最容易
     * 想漏、且漏了以后没有任何症状（要么静默漏切、要么静默误切）的那个决定。
     */
    private class HeadingPattern(val regex: Regex, val maxLength: Int)

    private val HEADING_PATTERNS = listOf(
        // 编号标题：第X章/节/回/卷/篇
        HeadingPattern(Regex("""^第[$NUMERALS]+[章节回卷篇].*$"""), MAX_HEADING_LENGTH),
        // 卷标记：第X集。**单列一条不是为了好看，是因为它的长度额度不同**——合进上面那个字符类
        // 就意味着把豁免顺手发给章/节/回/卷/篇，那五个并没有裁决支撑。见 MAX_VOLUME_HEADING_LENGTH。
        HeadingPattern(Regex("""^第[$NUMERALS]+集.*$"""), MAX_VOLUME_HEADING_LENGTH),
        // 英文编号标题。**两处 shorthand 都不能用**：`\s` 与 `\d` 在 JDK 上是 ASCII 口径、
        // 在 Android（ICU）上按 Unicode 展开——`\d` 在设备上等于 `\p{Nd}`，会命中全角数字
        // `Chapter １` 与阿拉伯-印度数字，JVM 上不会。数字这里**刻意只收 ASCII**，与
        // [NUMERALS]（它也不含全角数字）保持同一个立场；要放宽应当两处一起改并补语料。
        HeadingPattern(
            Regex("""^chapter[$REGEX_WHITESPACE_CLASS]+[0-9]+.*$""", RegexOption.IGNORE_CASE),
            MAX_HEADING_LENGTH,
        ),
        // 无编号标题：楔子/序章/番外/后记 一类。后缀必须由分隔符引出，见 UNNUMBERED_WORDS 说明。
        HeadingPattern(
            Regex("""^(?:$UNNUMBERED_WORDS)(?:[$NUMERALS]+)?(?:[$SUFFIX_DELIMITERS]+.*)?$"""),
            MAX_HEADING_LENGTH,
        ),
    )

    fun split(paragraphs: List<String>, fallbackParagraphsPerSection: Int = 200): List<Chapter> {
        if (paragraphs.isEmpty()) return emptyList()

        // 单趟顺序扫描是升序契约的基础：index 严格递增且互不重复。
        // 若将来改成"按模式分多趟扫描再拼接"，产出的 startBlock 会乱序，
        // 静默破坏 BookIndex.chapterIndexOf 的前置条件。
        val found = mutableListOf<Chapter>()
        paragraphs.forEachIndexed { index, raw ->
            // 判定与标题文本都取**首行**，见 [firstLineOf]。两者用同一个值，不会各自漂移。
            val line = firstLineOf(raw)
            if (isHeading(line)) {
                found += Chapter(title = line, startBlock = index)
            }
        }

        if (found.isEmpty()) return fixedSections(paragraphs.size, fallbackParagraphsPerSection)

        // 首个标题之前的内容（序言等）必须归属某个章节，否则跳转到书首会落空。
        // 守卫 `!= 0` 同时保证不会出现两个 startBlock == 0 的条目（那会破坏"严格"升序）。
        if (found.first().startBlock != 0) {
            found.add(0, Chapter(title = "第 1 节", startBlock = 0))
        }
        return found
    }

    /**
     * 取段落的**首行**（两端 trim）。判定与 [Chapter.title] 都用它。
     *
     * **为什么必须取首行**：`TxtParser` 的空行模式按空行分段，因此"段间空行、标题与正文
     * 首行只隔单换行"这种中文网络小说 TXT 的主流形态，会让"标题 + 正文首行"落进**同一个
     * 段落**，段内留着 `\n`。而 [HEADING_PATTERNS] 都以 `.*$` 收尾，正则的 `.` 默认不跨
     * `\n`，用整段去 `matches` 会**整段失配**——后果不是少切一两章，而是全书一章都切不出来，
     * 目录退化成 [fixedSections] 的固定分节。
     *
     * ⚠️ **"塌成**一条** `第 1 节`"这个说法只在 `paragraphs.size <= 200` 时成立，早先这里
     * （以及两条用例的 KDoc）就是这么写的，已更正。** 回退产出的是
     * `ceil(paragraphs.size / fallbackParagraphsPerSection)` 条 `第 N 节`——1824 段的书是
     * **10 条**，不是 1 条。**这正是小夹具从未暴露它的原因**：所有相关用例都只有几段，
     * 恰好落在"1 条"那一档，于是"目录塌成一条"读起来像是判据，实际只是夹具规模的产物。
     * 真实症状是"目录变成一串无意义的 `第 N 节`"，条数随书的段数走。
     *
     * 由 `treats the first line of a paragraph as the heading` 与 TxtParserTest 的
     * `splits chapters when a heading shares its paragraph with the first body line` 钉住。
     *
     * 修在这里而不是改分段逻辑，是刻意的：块结构一字不动，排版层与"段内硬折行"的文件
     * 都不受影响，只修目录。
     *
     * **结构性上界（必读）**：标题若**不在段落首行**，本类永远看不见它——`上一章完\n第二章 乙`
     * 实测切出 0 章。修复前同样漏（整段失配），不是回归，但"只看首行"把这个盲区**固化**成了
     * 设计约束：将来在本类里加多少守卫或模式都不会覆盖它。正解在**分段阶段**（让 `TxtParser`
     * 区分"段内硬折行"与"标题后换行"），不在这里。
     *
     * **trim 是承重的**：`substringBefore('\n')` 会留下标题后的尾随空格，不 trim 则
     * `Chapter.title` 带着看不见的空格进目录。由上述第一条用例的第二段（标题后有尾随空格）
     * 钉住。
     *
     * **代价：三道守卫的作用域从"段"收窄到"首行"，丢掉了一块真实覆盖。** 这一段的早期版本写着
     * "修复前是被整段失配顺带挡住的，不是守卫在起作用"——**那句话是错的**，实测推翻，别照着它推理：
     *
     * - [SENTENCE_END_CHARS] 的段级作用域曾是**设计出来的**，不是 bug 副作用：该守卫的 KDoc
     *   原话是"候选**段**以这些字符结尾时一律不判为标题"（那行已随本次收窄改为"候选首行"）。
     *   [isHeading] 当时的守卫顺序是 判空/长度 → 句末 → 正则（长度上限按模式分化后，现在的顺序是
     *   判空 → 句末 → 长度+正则；这段论证的结论不受影响，24 字两种顺序下都过不了句末那道），
     *   所以对 `第一章讲的是风雪山神庙\n的故事，读起来很有意思。`（整段 24 字、末字 `。`）
     *   修复前**先短路在段级句末守卫上，正则根本没被求值**。整段失配也确实挡得住它，但那是
     *   第二道、后执行的机制。
     * - 只有当整段末字**不**在 [SENTENCE_END_CHARS] 里、整段又不超长时（如
     *   `第一章讲的是风雪山神庙\n的故事很有意思`，19 字、末字 `思`），修复前才真的只剩整段失配挡着。
     * - [MAX_HEADING_LENGTH] 的段级覆盖同样丢了：`第一章 甲\n` + 500 字正文，整段 506 字，
     *   修复后按首行判定即切出 `第一章 甲`。这一例是**期望行为**，但它说明丢的不止句末守卫一处。
     *
     * 误切的真实条件是"**首行**末字不在 [SENTENCE_END_CHARS] 里"，而不是"句号落在下一行"——
     * 硬折行断在逗号处（`第一章讲的是风雪山神庙，\n的故事。`）一样误切，而断在逗号或无标点处
     * 比断在句号处常见得多。中英文模式都中招。全部形态见
     * `KNOWN LIMITATION - hard-wrapped body text starting with a heading pattern is miscut`。
     *
     * 为什么仍然接受这个交换：按本项目已确立的严重度排序（见 [SENTENCE_END_CHARS] 里对 `两`
     * 漏切的判断），**目录空洞比多一条假条目更糟**。被修掉的是全书目录塌陷，代价是"首行恰好
     * 以标题模式开头"这个稀有前提下多几条假条目。方向有利，但代价是真实的，不是零。
     */
    private fun firstLineOf(raw: String): String = raw.trim().substringBefore('\n').trim()

    /**
     * 判空与 [SENTENCE_END_CHARS] 在模式匹配**之前**统一施加，因此对所有 [HEADING_PATTERNS]
     * 等效生效；长度上限**已移进循环内部**，按 [HeadingPattern.maxLength] 逐条施加。
     *
     * **长度检查必须留在 `regex.matches` 之前**（`&&` 的短路顺序是承重的）：本类会对每个段落的
     * 首行求值，首行可以很长（真实语料实测最长 816 字），先按长度否掉能省下绝大多数正则求值。
     * 反过来把 `matches` 写在前面不会改变结果，只是把热路径变慢。
     *
     * **入参不含 `\n`**——[firstLineOf] 只保证这一点，**不是**"保证单行"。差别是实在的：
     * 正则的 `.` 还会跳过 `\r`、`\u0085`(NEL)、`\u2028`(LS)、`\u2029`(PS)，而
     * [firstLineOf] 只按 `'\n'` 切，因此含这些字符的段落会带着行终止符进到这里 → 全部模式
     * 失配 → 漏切。这五个码位**两个平台一致**。
     *
     * ⚠️ **但 `\u000B`(VT) 与 `\u000C`(FF) 是平台相关的，早先这里的措辞只对 JVM 成立，已更正。**
     * 原文写的是"VT 与 FF 不算 Java 的行终止符，`.` 会匹配它们，于是**匹配成功、[Chapter.title]
     * 里带上控制字符**"。Task 13 双平台实测：
     *
     * | 码位 | JVM 21.0.8 的 `.` | Android（emulator-5554，SDK 36）的 `.` |
     * |---|---|---|
     * | U+000B VT | 匹配 → 标题带控制字符 | **不匹配** → 整段失配、漏切 |
     * | U+000C FF | 匹配 → 标题带控制字符 | **不匹配** → 整段失配、漏切 |
     *
     * ICU 把 VT/FF 也算作行终止符，JDK 不算。也就是说**同一个含 VT 的段落在两个平台上是两种
     * 后果**，而生产平台是 Android 那一列。两条都由
     * `PlatformWhitespaceContractTest.theJdkDotMatchesVerticalTabAndFormFeedOnThisPlatform`
     * 与 `PlatformWhitespaceInstrumentedTest.theAndroidDotRejectsVerticalTabAndFormFeedOnThisPlatform`
     * 各自钉住（**期望值刻意相反**——它们是口径快照，不是一致性哨兵）。
     * 这不是待修缺陷：VT/FF 只能以**段内**字符的形式活到这里（`trim()` 认它们，两端会被剥掉），
     * 真实中文 TXT 里近乎不存在。如实记下来，别再把 JVM 那一列当成普适事实。
     *
     * 经 `TxtParser` 这些情形不可达（`splitParagraphs` 会把 `\r\n`/`\r` 归一成 `\n`，其余
     * 行终止符在中文 TXT 里近乎不存在），但 [split] 是 public 且直接吃 `List<String>`，
     * 所以这里如实写明，别当成"入参一定干净"。修复前同样漏切，不是取首行引入的回归。
     * 新增模式时不要把守卫写进正则内部——那样会给后来者留下绕过的口子。
     *
     * **顺序约束（改动前必读）**：判空必须排在 `line.last()` **之前**。调用方传入的是
     * `firstLineOf(raw)`，空段落和纯空白段（TXT 里都很常见）都会 trim 成空串，此时 `last()` 会抛
     * `NoSuchElementException` 而不是返回 false——这是崩溃而非误判。把判空移到句末标点守卫
     * 之后、或把守卫内联回调用处的循环，都会静默重新引入这个崩溃面。该约束由
     * ChapterSplitterTest 中 `handles empty and blank paragraphs without crashing` 钉住。
     */
    private fun isHeading(line: String): Boolean {
        if (line.isEmpty()) return false
        if (line.last() in SENTENCE_END_CHARS) return false
        return HEADING_PATTERNS.any { line.length <= it.maxLength && it.regex.matches(line) }
    }

    private fun fixedSections(total: Int, perSection: Int): List<Chapter> {
        val size = perSection.coerceAtLeast(1)
        return (0 until total step size).mapIndexed { i, start ->
            Chapter(title = "第 ${i + 1} 节", startBlock = start)
        }
    }
}
