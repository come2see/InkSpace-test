package tech.illusion.inkspace.book

import java.io.File

/**
 * 段落分隔符：一个换行、任意多个空白、再一个换行。
 *
 * ⚠️ **这里以前写的是 `Regex("\n\\s*\n")`，那是个平台相关的写法，已修。** `\s` 在 JDK 上是
 * ASCII 口径、在 Android（ICU）上是 Unicode 口径，于是同一本书在两个平台上切出**不同的块数**，
 * 而 [Anchor] 按 `blockIndex` 存。完整的实测、取舍与"故意不收哪些码位"见
 * [REGEX_WHITESPACE_CODE_POINTS] 的 KDoc。**不要改回 `\s`**，也不要在本仓库任何正则里写 `\s`。
 */
private val BLANK_LINE_SEPARATOR = Regex("\n[" + REGEX_WHITESPACE_CLASS + "]*\n")

/**
 * 空行占比**达到**这个比例，就认为"空行是这本书的系统性段落分隔符"，走空行模式；否则空行只是
 * 偶发出现（章节间的分隔之类），退回逐行模式。口径是 `ratio >= THRESHOLD ⇒ 空行模式`，
 * 所以**恰好等于阈值走空行模式**（与同文件 [NUL_RATIO_THRESHOLD] 的 `<` 方向相反，两处各自
 * 逐字交代，别互相类推）。占比的算法见 [TxtParser.blankLineRatioOf]。
 *
 * ## 判别的量是"空行是不是一个系统性的分隔符"，不是"块里有几行"
 *
 * 这一条要先说清楚，因为最顺手的那个判据是**错的**：不能用"平均每块行数"之类的量。
 * 段间空行 + **段内硬换行**是一种合法排版（`real1` 就是那种，[ChapterSplitter] 的 Critical-2
 * 当初专门为它把章节判定改成"取段落首行"，见 `docs/engineering/book-core-contracts.md`），
 * 它的块天然就有很多行。"平均每块行数 > 3 就切换到逐行"会**打坏一个已经验证过的格式**。
 * 空行占比问的是另一个问题——"空行在这本书里承担分隔职责吗"——那个问题才是这里要判的。
 *
 * ## 实测（**测量值**，三个点，含出处指纹）
 *
 * 语料**不在仓库里**（有版权）。测试夹具是按形状自造的小样本，真实语料只留指纹：
 *
 * | 语料 | 指纹 / 结构 | 总行 | 空行 | 空行占比 |
 * |---|---|---|---|---|
 * | `real1`（已验证语料）| sha256 `e8d54bb1c5403c1bf9448f3fde0e953e06335837c5a96624b2049f12e7e7d0c5`，5,934,305 字节，GBK 无 BOM，纯 LF，空行模式 39,466 块 / 414 章 | 79,142 | 39,626 | **50.07%** |
 * | 《白夜行》| sha256 前缀 `019faa8b79c0f7e7`，645,244 字节，GBK 族无 BOM，CRLF ×7,875，段首「第N章」13 条 | 7,876 | 27 | **0.343%** |
 * | 《冬天里的春天》| sha256 前缀 `8ea239457b33600a`，1,544,707 字节，UTF-8 带 BOM（`efbbbf`），CRLF ×7,775，段首「第N章」36 条 | 7,776 | 145 | **1.865%** |
 *
 * 两本新语料解码都是**零替换字符**。它们也是本仓库第一次走到 **CRLF 归一**（`real1` 是纯 LF）
 * 与 **UTF-8 BOM 剥离**这两条路径的真实文件。
 *
 * ## 阈值 0.05 是**判断值，不是测量值**
 *
 * 实测只提供了 0.343% / 1.865% / 50.07% 这**三个点**，中间是一大片空白。5% 落在空白里，
 * **不是**从任何一个观测值推出来的，也刻意**不**贴着 1.865% 或 50% 中的任何一个——
 * 那正是本项目已经栽过两次的形状（`SPACING_TOLERANCE_PX` 的 0.6px、卷标记长度的 31/32，
 * 见 `docs/engineering/verification-methodology.md` 里"把一个样本当成普适下界"）。
 *
 * 5% 的来历是两侧各推一次、取一个两边对数距离大致相当的圆整数：
 *
 * - **系统性那一侧的下界**：空行真是段分隔符时，占比约为 `1 / (N + 1)`，`N` 是段内平均硬换行
 *   行数。占比要掉到 5% 以下，需要 `N >= 19`——平均 19 行才一段，不是一种真实排版。
 *   （`real1` 的 `N` 约等于 1，占比 50%；夹了硬换行的书大致落在 10–25% 那一档。）
 * - **偶发那一侧的上界**：空行只在章节间出现时，占比约为 `1 / 每章行数`。占比要涨到 5% 以上，
 *   需要每章只有 20 行。实测三本的每章行数是 606（《白夜行》）、216（《冬天里的春天》）、
 *   191（`real1`），也就是要一个 10 倍以上的异常短章才够。
 *
 * ## 代价（两个方向都有，都写出来）
 *
 * - **选高了**（比如 30%）会误伤"段间空行 + 段内硬换行"这种合法排版——它落在 10–25% 那一档，
 *   会被判成逐行模式，于是**段内的每个硬换行都变成一个段落边界**。这打坏的是
 *   Critical-2 已经验证过的那个格式，也就是 `real1`。
 * - **选低了**（比如 1%）会把"章节极短、每行一段"的书误判成系统性空行，于是**每一章塌成
 *   一个块**。这就是这次要修的那个方向的伤，只是程度轻一些（塌成"每章一块"而不是"全书 15 块"）。
 *
 * 两个方向都有钉子：`blank lines that are a systematic separator keep paragraph mode` 与
 * `blank lines that are merely incidental fall back to per line mode`，**互为反向对照**——
 * 谁把这个阈值往任一边挪到会翻转判定的位置，就有一边变红。变异对照记在那两条用例的 KDoc 里。
 */
private const val SYSTEMATIC_BLANK_LINE_RATIO = 0.05f

/**
 * 纯文本解析器：文件 → 字符集探测 → 解码 → 分段 → 章节切分 → [ParsedBook]。
 *
 * @param maxFileSizeBytes 单本上限，超过即拒收，见 [MAX_FILE_SIZE_BYTES]。
 *   **参数化只为可测**——真造一个 32MB 文件跑测试既慢又没必要。生产代码一律用
 *   无参构造，默认值本身由测试 `default file size limit is 32 MiB` 钉住，
 *   避免"有个可注入口子"演变成"默认值被人顺手改了也没人发现"。
 */
class TxtParser(
    private val maxFileSizeBytes: Long = MAX_FILE_SIZE_BYTES,
) : BookParser {

    companion object {
        /**
         * 单本 TXT 的体积上限（32MiB）。
         *
         * **为什么需要上限**：[parse] 一次性 `readBytes()` 读完整本书。这是有意的——
         * [ParsedBook] 本身就持有 `blocks: List<Block>`，全书文本无论如何都常驻内存，
         * 在"块流落盘 + 滑动窗口加载"那套缓存架构（spec 第 5 章，排期 M5）出现之前，
         * 分块**读取**买不到任何东西，只会徒增复杂度。
         *
         * 但一次性读的峰值内存约为文件大小的 **3 倍**：原始 `ByteArray` + 解码后的
         * `String` + 切好的 `blocks`（Kotlin `String.split` 产出的子串不共享底层数组）。
         * Android 单应用堆上限远低于设备物理内存，没有守卫就是直接 OOM 崩溃，
         * 所以这道闸必须在读之前关上。
         *
         * **为什么是 32MiB**：UTF-8 中文约 3 字节/字，32MiB ≈ 1060 万字（约 10 部
         * 三国演义），真实电子书远在其下；按 3 倍峰值算约 96MB，仍在常见堆上限内。
         *
         * **待校准**：这个数字来自估算，不是实测。M7 真机阶段应用实际堆上限与
         * 大文件解析的内存采样重新标定。
         */
        const val MAX_FILE_SIZE_BYTES: Long = 32L * 1024 * 1024
    }

    /** sniff 只读文件头这么多字节，避免为了识别而读完整本大文件。 */
    private val sniffBytes = 4096

    /**
     * 只看内容判断是不是纯文本。**不看大小上限**：超限文件依然是文本，让这里返回 false
     * 会把它推进"格式不支持"的分支，用户看到的失败原因就成了假的。拒收与可读理由
     * 由 [parseMeta] / [parse] 抛 [BookTooLargeException] 给出。
     *
     * ### 但它确实看一个大小：0 字节直接拒
     *
     * "不看大小"这句以前容易被读成"完全不碰 `length()`"，而下面第一行就有
     * `file.length() == 0L`。两者不矛盾，因为判据不同：**上限**是收编策略（是文本、但我们
     * 这一版读不下），**0 字节**是"这里没有内容可读"，连格式都无从谈起。由
     * `sniff rejects empty files and directories` 与 `sniff still recognizes an oversized
     * file as text` 分别钉住这两半。
     *
     * ⚠️ 与 [looksLikeText] 对"空"的口径**故意不一致**，别把两边对齐："只有一个 UTF-16 BOM"
     * 的 2 字节文件在 [looksLikeText] 里返回 `true`（它是一个合法的空 UTF-16 文本文件，
     * 字节构成上无可指责），而这里的 `length() == 0L` 拦的是**零字节**文件——两个判据问的是
     * 不同的问题：本函数问"这个文件值得往下走吗"，[looksLikeText] 问"这段字节像文本吗"。
     * 所以 2 字节 BOM 文件过得了本函数的门（`length() != 0`），再由 [looksLikeText] 放行；
     * 0 字节文件在本函数就被拦下，[looksLikeText] 那条 `head.isEmpty() → false` 因此不可达
     * （它仍然自有用例，理由见那里）。
     *
     * 判据本体见 [looksLikeText]。
     */
    override fun sniff(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        // 必须用 readBytesUpTo 而不是单次 read(buf)：单次 read 允许短读，缓冲区尾部
        // 残留的填充 0 会被 looksLikeText 当成 NUL 计入比例（既进分子又留在分母，
        // 双重放大），可能把正常文本误判成二进制。copyOf(read) 把两个问题一起解决。
        return looksLikeText(file.readBytesUpTo(sniffBytes))
    }

    /**
     * 只读文件头 4096 字节，自身不会 OOM；但仍然施加同一道大小守卫——如果 [parse]
     * 会拒收这本书，导入阶段就该失败，而不是让书库里多出一张永远打不开的卡片。
     *
     * ### ⚠️ 返回的 [BookMeta.charset] 可能与 [parse] 那份**不同**（有意的不一致）
     *
     * 本方法只把**头部 4096 字节**喂给 `CharsetDetector`，[parse] 喂**全文**。头部纯 ASCII、
     * 中文只出现在正文里的书，两者会给出不同答案（前者 `UTF-8`，后者 `GB18030`）。
     * **以 [parse] 的为准**——它看到的信息更多；本方法这份只用于书库卡片展示。
     *
     * 因此本方法返回的 charset **不得**被持久化后拿去解码正文：那等于用一个"只看了开头"的
     * 猜测去解全书，症状是整本乱码，而且**不报错**。当前 `BookEntity` 没有 charset 列，所以
     * 这条在结构上不可达——**但那是巧合，不是防线**，M2 的书库表一旦想缓存编码就会踩上。
     *
     * 这条契约此前**只写在 `TxtParserTest` 的一条用例注释里**（`parse fills meta from the file
     * name and the detected charset`），三处生产 KDoc 一字未提——与 Task 6 那次"`sniff` 单方面
     * 撤销 Task 4 的编码支持"是同一形状的隐患，故补进这里、[BookParser.parseMeta] 与
     * [BookMeta.charset]。
     *
     * @throws BookTooLargeException 文件超过 [maxFileSizeBytes]。
     */
    override fun parseMeta(file: File): BookMeta {
        requireWithinSizeLimit(file)
        val charset = CharsetDetector.detect(file.readBytesUpTo(sniffBytes))
        return BookMeta(
            title = file.nameWithoutExtension,
            format = BookFormat.TXT,
            charset = charset.name(),
        )
    }

    /**
     * 读全文 → 探测编码 → 解码 → 分段 → 切章。
     *
     * @throws BookTooLargeException 文件超过 [maxFileSizeBytes]。守卫必须在
     *   `readBytes()` **之前**执行，否则内存已经吃下去了，抛异常也救不回来。
     */
    override fun parse(file: File): ParsedBook {
        requireWithinSizeLimit(file)

        val bytes = file.readBytes()
        val charset = CharsetDetector.detect(bytes)
        // removePrefix 是承重的：CharsetDetector.detect 只判编码、不剥 BOM（见其 KDoc），
        // 带 BOM 的 UTF-8 / UTF-16 解码后首位必然仍是 U+FEFF。留着它，首段会变成
        // "﻿第一章 …"，章节正则的 ^ 锚点当场失配，整本书的第一章从目录消失。
        val text = String(bytes, charset).removePrefix("﻿")

        val paragraphs = splitParagraphs(text)
        val blocks: List<Block> = paragraphs.map { Paragraph(it) }
        // ChapterSplitter.split 保证按 startBlock 严格升序（其 KDoc 的输出契约），
        // 正是 BookIndex.chapterIndexOf 要求调用方保证的前置条件，因此这里直接透传，
        // 不排序、也不得重排。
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

    private fun requireWithinSizeLimit(file: File) {
        val size = file.length()
        // `>` 而不是 `>=`：恰好等于上限的书应当放行。
        if (size > maxFileSizeBytes) {
            throw BookTooLargeException(
                fileName = file.name,
                actualBytes = size,
                limitBytes = maxFileSizeBytes,
            )
        }
    }

    /**
     * 按**空行占比**在两种分段模式之间选：空行是系统性分隔符时按空行分段，空行只是偶发出现
     * （很多中文 TXT 每行就是一段、只在章节间留一个空行）时按行分段。判据与阈值见
     * [SYSTEMATIC_BLANK_LINE_RATIO]，占比的算法见 [blankLineRatioOf]。
     *
     * ### ⚠️ 这里以前的判据是"空行模式切出的段数 > 1"，那是个真缺陷，已修
     *
     * 旧判据等价于"全篇只要存在哪怕**一个**空行就走空行模式"。它在"每行一段 + 只有章节间
     * 有空行"这种主流中文 TXT 上选错，而且错得很厉害——实测两本真实小说（指纹见
     * [SYSTEMATIC_BLANK_LINE_RATIO]）：
     *
     * | 语料 | 总行 | 空行 | 空行占比 | 旧判据（空行模式）| 新判据（逐行模式）|
     * |---|---|---|---|---|---|
     * | 《白夜行》 | 7,876 | 27 | 0.343% | **15 块**，最大一块 51,575 字 | 7,849 块 |
     * | 《冬天里的春天》 | 7,776 | 145 | 1.865% | **74 块** | 7,631 块 |
     *
     * 后果**不是排版不好看**，是两条实际的伤：
     *
     * 1. `breakLines` 是**按整块测量**的（见 `docs/engineering/android-layout-and-reader-ui.md`，
     *    与 `textIndent` 那次"14 页里 12 页溢出"是同一机理）。让 `TextMeasurer` 去量一个
     *    5 万字的段落，在头显上很可能是可感卡顿甚至 ANR。
     * 2. 章节粒度塌掉。《白夜行》只切出 13 章；而**万一标题一个都没匹配上**，
     *    [ChapterSplitter] 的回退是 `ceil(块数 / 200)`——15 块 ⇒ **整本书一节**。
     *
     * ### ⚠️ "U+0000 不算空白字符"只在**这里用的这个 `trim()`** 下成立
     *
     * 好几处注释（[BookParser.sniff]、[looksLikeText]、`:app` 的 `AppNavigator.open`）都靠
     * "NUL 活过 `trim`/`filter`、所以 [parse] 在二进制输入上抛不出来"这条链子论证 `sniff` 的
     * 必要性。那条链子成立的**前提是本函数用的是 Kotlin 的 `String.trim()`**——它按
     * `Char.isWhitespace` 判定，而 `Character.isWhitespace('\u0000')` 是 `false`，于是 NUL
     * 留在段落里、段落非空、`filter { it.isNotEmpty() }` 放行。
     *
     * **Java 的 `String.trim()` 结论正好相反**：它剥掉所有 `<= U+0020` 的字符，NUL 在内。
     * 若哪天把这两行改成 Java 语义的 trim（或改用 `String.strip()`——那个按 Unicode 空白判定，
     * NUL 又不算了，与 Kotlin 一致），一段纯 NUL 会被 trim 成空串、被 filter 掉，于是纯 NUL
     * 文件的 `blocks` 变空——上面那条链子的措辞就要跟着改。**别把那句话当成普适的 Java 事实。**
     *
     * ### 两条空白口径，一条是平台相关的、另一条实测不是
     *
     * 本函数里有**两处**"什么算空白"的判断，来源不同，必须分开看：
     *
     * 1. **正则字符类**（[BLANK_LINE_SEPARATOR]）——曾经写作 `\s`，那是**平台相关**的：JDK 的
     *    `\s` 是 ASCII 口径，Android（ICU）的 `\s` 按 Unicode 展开。同一本 5.9MB 真实语料在
     *    两个平台上切出 39,466 与 39,467 块，差异源头是"一行只有全角空格"。已改成显式码位集合，
     *    见 [REGEX_WHITESPACE_CODE_POINTS]。
     * 2. **`trim()`**——它按 Kotlin 的 `Char.isWhitespace()` 判定，而那是
     *    `Character.isWhitespace(c) || Character.isSpaceChar(c)`（**注意有第二项**，所以
     *    U+00A0/U+2007/U+202F 这三个不换行空格在 `trim()` 眼里**是**空白，尽管
     *    `Character.isWhitespace` 对它们返回 `false`）。这一支走的是平台的 Unicode 字符数据，
     *    理论上两边同源。**Task 13 双平台实测确认它确实一致**（27 个候选码位逐个比对，JVM 21.0.8
     *    与 emulator-5554 全同），所以 `trim()` 这条路径不需要显式化。这是实测结论，不是假设；
     *    哨兵见 `PlatformWhitespaceVectors`。
     *
     * 两处口径**故意不完全相同**：正则类不收三个不换行空格（它们不该造成段落边界），而 `trim()`
     * 收（一段只有 NBSP 的内容确实没有可读文字）。合并成一套会破坏其中一半的语义。
     */
    private fun splitParagraphs(text: String): List<String> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val splitter =
            if (blankLineRatioOf(normalized) >= SYSTEMATIC_BLANK_LINE_RATIO) {
                normalized.split(BLANK_LINE_SEPARATOR)
            } else {
                normalized.split('\n')
            }
        return splitter.map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * 空行行数 ÷ 总行数。**"空行"的口径是 [REGEX_WHITESPACE_CHARS]**（与
     * [BLANK_LINE_SEPARATOR] 同源，见那个集合的 KDoc：统计与切分必须用同一套口径，
     * 否则会出现"统计说有系统性空行、切的时候一个都切不出来"）。
     *
     * ### 末尾的行终止符要先去掉，这一步是承重的
     *
     * `"甲\n乙\n"` 的 `split('\n')` 是 **4** 个元素，最后一个是空串——但那不是一个空行，
     * 那是最后一行的**终止符**。几乎每个规范的文本文件都以换行结尾，把这个假空行计进去
     * 会让占比按文件长度反比地虚高：`"甲\n乙\n"` 会算出 33%，直接被判成"空行是系统性分隔符"，
     * 而它一个空行都没有。这不是理论顾虑——既有用例
     * `treats every non blank line as a paragraph when there are no blank lines` 的夹具正是
     * `"第一段\n第二段\n第三段\n"`，`trimEnd('\n')` 少一步它就会退化成 **1 个巨块**。
     *
     * `trimEnd('\n')` 会把末尾连续的多个换行一起去掉，也就是文件末尾真正的空行也不计。
     * 这是可以接受的：它们不分隔任何两段正文，对"空行是不是分隔符"这个问题没有信息量。
     */
    private fun blankLineRatioOf(normalized: String): Float {
        val lines = normalized.trimEnd('\n').split('\n')
        val blank = lines.count { line -> line.all { it in REGEX_WHITESPACE_CHARS } }
        return blank.toFloat() / lines.size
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

/**
 * NUL 密度**达到**这个比例即判为二进制。字节口径与码元口径共用同一个阈值。
 *
 * 口径是 `ratio < THRESHOLD ⇒ 文本`，所以**恰好等于 0.3 判为二进制**。早先这行写的是
 * "超过这个比例即判为二进制"，那与代码差一个边界；同文件对大小守卫的 `>` vs `>=` 是逐字
 * 交代过的（"`>` 而不是 `>=`：恰好等于上限的书应当放行"），这里不该更松。
 * 由 `looksLikeText rejects empty input` 顺带钉住方向（`NaN < 0.3f` 为 false ⇒ 空输入判二进制），
 * 边界本身没有专门用例——阈值是启发式的，恰好落在 0.3 的真实文件没有意义，不为它造一条。
 */
private const val NUL_RATIO_THRESHOLD = 0.3f

/**
 * "这段文件头看起来像文本吗"——[TxtParser.sniff] 的判据本体，独立出来只为可测：
 * 短读截断语义、UTF-16 分支、以及下面明说的假阳性局限，都能直接喂字节数组验证，
 * 不必去构造真实文件（有些形态本地根本构造不出来）。
 *
 * **判据**：NUL 密度**达到** [NUL_RATIO_THRESHOLD] 即判为二进制（实现是
 * `ratio < THRESHOLD ⇒ 文本`，所以恰好等于阈值算二进制）。但"一个 NUL"的口径分两种：
 *
 * - **带 UTF-16 BOM（`FF FE` / `FE FF`）时按 16 位码元统计**，只有 `0x0000` 码元才算。
 *   UTF-16 的每个 ASCII 字符自带一个 `0x00` 字节，按字节统计会得到约 0.5 的比例，
 *   把完全合法的文本判成二进制。实测：带 BOM 的英文 UTF-16 字节口径比例 0.497，
 *   夹半角标点/数字/英文的短中文 UTF-16 高达 0.43——**中文书同样会踩**，只要开头有
 *   英文书名页、译者说明、下载站 URL 或版权声明（sniff 只看前 4096 字节 ≈ 2048 个
 *   UTF-16 字符），整本书就会被拒。而 `CharsetDetector` 明确支持带 BOM 的 UTF-16
 *   并能正确解码，`TxtParser.parse` 也能正确产出块流——不修就是 sniff 单方面撤销了
 *   Task 4 已用专门用例钉住的编码支持契约。
 *
 *   以 **BOM** 而不是启发式作为切换开关是有意的：`CharsetDetector` 恰好也只认带 BOM
 *   的 UTF-16（无 BOM 的一律回落 UTF-8，见其 KDoc 里那段"不猜"的论证）。两者用同一个
 *   开关，sniff 放行的范围就与探测器解得开的范围**在 UTF-16 这一档上对齐**，不会各自漂移。
 *
 *   ⚠️ **"对齐"只到 UTF-16 这一档，早先写的"严格对齐"已被实测推翻——UTF-32 是已知的
 *   不对齐方向（探测器认得、sniff 拒收）。** 合并前那轮对编译后的 `book-core` 跑 JVM 探针：
 *   `FF FE 00 00` + UTF-32LE 正文（12 字节）得到 `looksLikeText=false` / `sniff=false`，而
 *   `CharsetDetector.detect` 正确返回 `UTF-32LE`、`TxtParser.parse` 也解出了内容正确的一块。
 *   机制是 [hasUtf16Bom] 只看前两个字节 `FF FE`，而 UTF-32LE 的 BOM 是 `FF FE 00 00`，
 *   于是码元循环从 `00 00` 那半个 BOM 开始数，NUL 码元占比 0.6 ⇒ 判二进制。后果是 sniff
 *   拒掉了探测器读得懂的文件，而用户看到的理由是**假的**："它看起来不是纯文本文件"。
 *   由 `KNOWN LIMITATION - sniff rejects BOM-marked UTF-32 that the detector decodes fine`
 *   钉住。
 *
 *   **无 BOM 的 UTF-32 不算这一条**：实测 `"AB".getBytes("UTF-32LE")` 的 `detect` 回落
 *   `UTF-8`、解出来是 `A` + 三个 NUL 的乱码块，所以那里 sniff 的 `false` 与探测器的能力
 *   仍然一致。（上游复审把这两种情形并成了一条"探测器正确返回 UTF-32LE"，那对无 BOM
 *   的样本不成立，别照抄。）
 *
 *   **仍然不动判据。** 修它要么给 [hasUtf16Bom] 加 UTF-32 BOM 分支、要么按 32 位码元
 *   再数一遍，而这一档编码本仓库连一个真实样本都没有——与下面"仍然不加新判据"同一个理由：
 *   等 M2 的导入通道遇到真文件再谈。
 *
 * - **其余情况按字节统计**，与最初的判据一致。
 *
 * **已知局限（假阳性）**：本判据只能挡住 NUL 密集的二进制，挡不住 ASCII 密集的容器
 * 格式——实测 PDF 与 JPEG 的文件头都会被判成文本，改名成 `.txt` 就会被当书解析成一堆
 * 乱码段落。这是**当前已知且刻意保留**的状态，由 `book-core` 的
 * `KNOWN LIMITATION - sniff mistakes ASCII-dense binaries like PDF and JPEG for text`
 * 与 `:app` 的
 * `KNOWN LIMITATION - an ASCII dense binary renamed to txt still opens as a book`
 * 两条钉住（后者走完整的 `AppNavigator.open`）。
 *
 * ⚠️ **早先这里给出的理由已过期，别再照它推理。** 原文是"M1 的实际调用路径按扩展名筛 `.txt`
 * 后直接 `parse`，**根本不经过 sniff**；真正依赖 sniff 的是 M2 的导入通道"。前半句现在**不成立**：
 * `AppNavigator.open` 已在 `parse` 之前调 `sniff`（M1 里 NUL 密集的二进制改名成 `.txt` 会被当成
 * 一本乱码书正常打开——上游那**一个**样本实测 608 块 / 4 个"第 N 节"，那两个数是**那个样本**的
 * 性质、不是判据，别处不复算；机理是 `String(bytes, UTF_8)` 把不可解码字节换成 U+FFFD，而
 * **U+0000 在 Kotlin 的 `trim()` 口径下不算空白字符**（这句话只在这个口径下成立，见
 * `TxtParser.splitParagraphs` 的 KDoc），活过了 `trim` 与 `filter`，于是 `parse` 抛不出来）。
 *
 * **但结论不变：仍然不加"不可解码字节比例"之类的新判据。** 理由换成了正面的那一条——
 * 加强判据的收益是挡住 PDF/JPEG 改名这种边角输入，代价是拿"GBK/Big5 短片段被判成不可解码"
 * 这类假阴性去换（`CharsetDetector` 的 KDoc 里记着同构的实测：短 GBK 片段按 UTF-16BE 解码
 * "像正文"占比达 1.00），而假阴性的后果是**正常的书打不开**，方向比假阳性更糟。
 * 这是本项目已两次裁掉的那类投机复杂度，M2 的导入通道有真实场景时再谈。
 *
 * 另一处对称的假阳性：伪 BOM。二进制文件若恰好以 `FF FE` 开头就会走码元分支，NUL 只在
 * 奇数偏移出现的对抗性构造能绕过统计。真实二进制的零填充是对齐的，仍会被抓住
 * （由 `sniff rejects binary that merely starts with a UTF-16 BOM` 钉住），但这条不是
 * 密码学意义上的防线。
 */
internal fun looksLikeText(head: ByteArray): Boolean {
    if (head.isEmpty()) return false

    if (hasUtf16Bom(head)) {
        // BOM 之后的完整 16 位码元；奇数尾字节不足一个码元，忽略。
        val units = (head.size - 2) / 2
        // 只有 BOM、没有正文：字节构成上无可指责，放行。
        // 注意这与 `TxtParser.sniff` 对 0 字节文件返回 false **不矛盾**：两者判据不同
        // （那里问"这个文件值得往下走吗"，这里问"这段字节像文本吗"），完整交代见 sniff 的 KDoc。
        //
        // ⚠️ **早先这里写的是"一个合法的空 UTF-16 文本文件"，那句话对下游不成立，别照它推理。**
        // 本判据放行它没错（就这 2 个字节而言它确实像文本），但**下游解不成空文本**：
        // juniversalchardet 要多于一个裸 BOM 才判得出 UTF-16，实测 `FF FE` 两字节的
        // `CharsetDetector.detect` 返回 `windows-1252`，于是 `parse` 里那句 `removePrefix("﻿")`
        // 从不生效，解出来是一本 1 块的乱码书（内容是 U+00FF U+00FE 两个字符）。也就是说
        // 它既不是"空文本文件"，也不会被 `AppNavigator` 的 `blocks.isEmpty()` 闸门挡住。
        // 这条已知边界由 `KNOWN LIMITATION - a bare UTF-16 BOM becomes a one block mojibake
        // book` 钉住；修它要动探测/解码链，风险大于收益。
        if (units == 0) return true
        var nul = 0
        for (i in 0 until units) {
            // 刻意不叫 hi/lo：哪个字节是高位取决于字节序（LE 下 b0 是低位，BE 下 b0 是高位）。
            // 两个条件都要判——只判其中一个会退化成"半个字节序"的判据：只判 b0 时，
            // BE 的 ASCII 文本（b0 恒为 0x00）会被整段算成 NUL 而被拒。
            val b0 = head[2 + i * 2]
            val b1 = head[2 + i * 2 + 1]
            // 而"两个字节都为 0"这个条件本身与字节序无关：0x0000 码元在 LE 和 BE 下
            // 都是两个 0 字节，故 LE/BE 共用此分支，无需区分。
            if (b0 == 0.toByte() && b1 == 0.toByte()) nul++
        }
        return nul.toFloat() / units < NUL_RATIO_THRESHOLD
    }

    val nulRatio = head.count { it == 0.toByte() }.toFloat() / head.size
    return nulRatio < NUL_RATIO_THRESHOLD
}

private fun hasUtf16Bom(head: ByteArray): Boolean {
    if (head.size < 2) return false
    val b0 = head[0]
    val b1 = head[1]
    return (b0 == 0xFF.toByte() && b1 == 0xFE.toByte()) || // UTF-16LE
        (b0 == 0xFE.toByte() && b1 == 0xFF.toByte()) // UTF-16BE
}
