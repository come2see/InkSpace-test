package tech.illusion.inkspace.book

/**
 * 本项目正则里**唯一允许**的"空白"码位集合。凡是要在正则里表达"空白"，一律用
 * [REGEX_WHITESPACE_CLASS] 拼进 `[...]`，**不得**再写 `\s`。
 *
 * ## 为什么不能用 `\s`：它是平台相关的
 *
 * `\s` 在 JDK 与 Android 上是**两套语义**。JDK 的 `java.util.regex` 里 `\s` 恒等于
 * `[ \t\n\x0B\f\r]`（纯 ASCII，除非开 `UNICODE_CHARACTER_CLASS`）；Android 的正则由 ICU
 * 承担，`\s` 按 Unicode 口径展开，`\p{Z}` 全部命中——**U+3000 全角空格在设备上算空白、在
 * JVM 上不算**。
 *
 * 这不是纸面推演。Task 12 在同一个 HEAD、同一份真实中文网文语料（`real1`，5,934,305 字节
 * GBK）上双平台取数，[TxtParser] 当时的段落切分正则是 `\n\s*\n`：
 *
 * | 平台 | block 数 | totalChars |
 * |---|---|---|
 * | JVM 21.0.8 | 39,466 | 2,850,296 |
 * | Android（emulator-5554） | 39,467 | 2,850,292 |
 *
 * 差异只在第 353 章（107 → 108 块），其余 413 章逐项相同：JVM 上的一个 45 字块在设备上裂成
 * 17 + 24，差的 4 个字符正好闭合。那个块的第 17–20 位是 LF、U+3000、U+3000、LF——**一行只有
 * 两个全角空格**。设备把它当空行，JVM 不当。
 *
 * 后果比"少一块"严重得多：[Anchor] 按 `blockIndex` 存，所以**块索引是平台相关的**，而
 * `:book-core` 里那批断言段数与块索引的 JVM 单测，证明的只是 JVM 上的行为，对生产平台
 * 并不权威。这是"绿而空"的一个新形态：两套测试各自全绿，但它们同意的坐标系不是同一个。
 *
 * ## 收了哪些
 *
 * - **ASCII 空白** U+0009 TAB、U+000A LF、U+000B VT、U+000C FF、U+000D CR、U+0020 SPACE。
 *   这正是 JDK 的 `\s`，所以 JVM 侧的既有行为**逐字不变**。
 * - **能真正渲染成一段横向空白、且可断行的分隔符**：U+1680 OGHAM SPACE MARK、
 *   U+2000–U+2006、U+2008–U+200A、U+205F MEDIUM MATHEMATICAL SPACE、
 *   **U+3000 IDEOGRAPHIC SPACE**。
 *
 * 判据是 `Character.isWhitespace(c) == true`（JDK 自己对"可断行空白"的口径）**再减去**下面
 * 两组。U+3000 是这条修复的全部动机：中文网文里"一行只有全角空格"就是视觉空行，把它当段落
 * 分隔是更正确的语义，所以对齐到**设备当时的行为**、而不是 JVM 的。
 *
 * ## 故意不收哪些（这一段是决定，不是遗漏）
 *
 * - **U+00A0 NO-BREAK SPACE、U+2007 FIGURE SPACE、U+202F NARROW NO-BREAK SPACE**——三个
 *   **不换行**空格。它们的语义恰恰是"不要在这里断"，把它们当**段落**边界是可能的最强一种断，
 *   方向正好相反。`Character.isWhitespace` 对这三个（且只对这三个 `Zs`）返回 `false`，JDK
 *   自己就拒绝把它们叫作可断行空白。
 *   ⚠️ Android 的 `\s` **命中**它们（`\p{Z}`），所以这里是**刻意收窄设备行为**。验收语料
 *   实测 0 次出现（`real1` 的空白码位普查只有四种：U+0009 一次、U+000A、U+0020、U+3000），
 *   故对已存进度无影响。
 * - **U+2028 LINE SEPARATOR、U+2029 PARAGRAPH SEPARATOR**（`Zl`/`Zp`）——它们是行**终止符**，
 *   不是填充物。整条管线只把 CRLF/CR 归一成 LF，别处（`split('\n')`、
 *   `ChapterSplitter.firstLineOf`）都不把它们当换行。只把它们塞进"填充物"字符类会得到半套
 *   支持："LF + LS + LF"会切，而"文字 + LS + LS + 文字"不会切。**一致地不支持**比不一致地
 *   半支持好推理。真有语料需要时，应当去改归一化那一步，而不是往这个集合里加。
 *   ⚠️ Android 的 `\s` 命中它们，这里同样是刻意收窄。
 * - **U+001C–U+001F**（INFORMATION SEPARATOR FOUR..ONE）——`Character.isWhitespace` 出于历史
 *   原因认它们，但它们是控制码、不渲染成空白。Android 的 `\s` **不**命中它们（既非
 *   `\p{Z}` 也不在 `\t\n\f\r` 里），收进来反而会**新造**一处平台分歧。
 * - **U+200B ZERO WIDTH SPACE、U+FEFF**——零宽，两个平台的 `\s` 都不命中；U+FEFF 另有 BOM
 *   的剥离路径（只在文件头，见 [TxtParser.parse]）。
 * - **U+0085 NEL**——它是行终止符而不是填充物，理由同 U+2028/U+2029。
 *   ⚠️ 这里原本写的是"两个平台的 `\s` 都不命中"，**实测推翻了**：Android 的 `\s` **命中**
 *   U+0085（ICU 的 `\s` 是 `[\t\n\x0B\f\r\x{85}\p{Z}]`，NEL 单独列在里面），JVM 不命中。
 *   所以这里同样是刻意收窄设备行为。
 * - **U+0000 NUL——绝对不能收。** [BookParser.sniff]、[looksLikeText]、`:app` 的
 *   `AppNavigator.open` 三处 KDoc 都靠"NUL 活过 `trim`/`filter`、所以 `parse` 在二进制输入上
 *   抛不出来"这条链子论证 `sniff` 的必要性。谁要顺手"把控制字符补齐"，会静默拆掉那条论证。
 *
 * ## 为什么写成数字码位、而不是字面字符
 *
 * 字面空白在源码里**不可见**：编辑器的"去尾空格"、格式化工具、复制粘贴任何一步都能静默改掉
 * 它，而症状是块索引悄悄漂移。数字码位在 diff 里看得见、也评审得动。
 *
 * 另一方面，拼出来的 [REGEX_WHITESPACE_CLASS] 里放的是**字面字符**，而不是 `\x0B` / `\uXXXX`
 * 这类**正则层**转义。这也是刻意的：正则层转义要靠两个引擎各自的解析器，而"两个引擎对同一段
 * 语法的理解一致"正是本文件要消除的那类假设。字面字符没有解析空间。集合里不含
 * `-`、`]`、`^`、`\`，所以可以直接嵌进 `[...]`，顺序也无所谓。
 *
 * ## 双平台哨兵
 *
 * 上面每一条"Android 的 `\s` 命中 / 不命中"都是**实测**的，不是从 ICU 文档推的。守它的是同
 * 一份向量 `PlatformWhitespaceVectors` 被两侧各断一次：`book-core/src/test` 的
 * `PlatformWhitespaceContractTest`（纯 JVM）与 `book-android/src/androidTest` 的
 * `PlatformWhitespaceInstrumentedTest`（设备）。**同输入、同期望值。** 任一平台漂移就有一侧
 * 变红；把本集合改回 `\s`，JVM 侧立刻红（变异对照记在那两个类的 KDoc 里）。
 */
internal val REGEX_WHITESPACE_CODE_POINTS: IntArray = intArrayOf(
    // ASCII：TAB LF VT FF CR SPACE（= JDK 的 \s）
    0x0009, 0x000A, 0x000B, 0x000C, 0x000D, 0x0020,
    // OGHAM SPACE MARK
    0x1680,
    // EN QUAD .. SIX-PER-EM SPACE（U+2007 FIGURE SPACE 刻意跳过，它不换行）
    0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006,
    // PUNCTUATION SPACE / THIN SPACE / HAIR SPACE
    0x2008, 0x2009, 0x200A,
    // MEDIUM MATHEMATICAL SPACE
    0x205F,
    // IDEOGRAPHIC SPACE ← 这条修复的全部动机
    0x3000,
)

/**
 * [REGEX_WHITESPACE_CODE_POINTS] 拼成的字符类内容，直接嵌进 `[...]` 用。完整取舍见
 * [REGEX_WHITESPACE_CODE_POINTS] 的 KDoc。
 */
internal val REGEX_WHITESPACE_CLASS: String =
    REGEX_WHITESPACE_CODE_POINTS.joinToString("") { it.toChar().toString() }

/**
 * 同一批码位的**集合**形态，供"这一行是不是空行"这类逐字符判断使用
 * （[TxtParser] 的空行占比统计走的就是它）。
 *
 * ## 为什么要有第二种形态
 *
 * 判"一行是不是空行"用不着正则：`line.all { it in REGEX_WHITESPACE_CHARS }` 是纯集合成员
 * 判断，**完全不经过正则引擎**，于是连"两个引擎对同一段字符类语法的理解是否一致"这个假设都
 * 不需要——而那正是 [REGEX_WHITESPACE_CODE_POINTS] 的 KDoc 里要消除的那类假设。
 *
 * ## 它与 [REGEX_WHITESPACE_CLASS] **不会漂移**
 *
 * 两者都由 [REGEX_WHITESPACE_CODE_POINTS] 派生，改那一个数组两边同时变。这是承重的：
 * [TxtParser] 用本集合数**空行占比**、再用 [REGEX_WHITESPACE_CLASS] 拼的正则去**切**，
 * 两处口径若不一致，就会出现"统计说这本书有系统性空行、切的时候却一个都切不出来"这种
 * 自相矛盾的状态。所以**不要**把其中一边换成 `Char.isWhitespace()`——那是
 * `trim()` 的口径，故意比这个集合宽（收三个不换行空格），见 [TxtParser] 的 KDoc。
 */
internal val REGEX_WHITESPACE_CHARS: Set<Char> =
    REGEX_WHITESPACE_CODE_POINTS.map { it.toChar() }.toSet()
