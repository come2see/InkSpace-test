package tech.illusion.inkspace.ui.library

import tech.illusion.inkspace.data.BookEntity

/**
 * 占位封面：**一个字 + 一个配色索引**。
 *
 * ## 为什么需要它
 *
 * spec §7.5 要的是"`LazyVerticalGrid` 封面墙，卡片显示封面/书名/作者/进度环"，而
 * [BookEntity.coverPath] 对 TXT **恒为 `null`**（那个字段的 KDoc 逐字写着"TXT 无封面 ⇒ 恒为
 * `null`，走占位封面"）。所以整个 M2 里**没有一本书有封面**，封面墙的每一格都是占位封面 ——
 * 它不是兜底路径，它就是主路径。
 *
 * ## 为什么这是纯函数而不是 composable 里的两行
 *
 * `pico-cli shell input tap` 对空间容器一个事件都送不到（实测），所以书库页的交互只能人工验。
 * 能自动验的只剩"给定这本书，占位封面长什么样"—— 而下面这两个坑就藏在那里：
 *
 * 1. **[coverPaletteIndex] 会越界。** `String.hashCode()` 可以是负数，`% n` 在 Kotlin 里
 *    对负数返回**负余数**，于是 `palette[index]` 抛 `IndexOutOfBoundsException` ——
 *    一本书名恰好哈希成负数的书会让整个书库页崩掉。而 `abs()` 兜不住：
 *    `abs(Int.MIN_VALUE) == Int.MIN_VALUE`（补码溢出），所以"取绝对值再取模"仍然是负的。
 *    这不是理论值：`"polygenelubricants".hashCode()` **恰好等于** `Int.MIN_VALUE`
 *    （Java 规范里的 `String.hashCode` 是确定式，所以这个字面量在任何 JVM 上都成立）。
 *    由 [CoverPlaceholderTest.aTitleWhoseHashIsIntMinValueStillLandsInsideThePalette] 钉住。
 * 2. **[coverGlyph] 会切开代理对。** 书名首字是 emoji（或任何 BMP 外的字符）时，
 *    `title.first()` 拿到的是**半个代理对**，渲染成一个豆腐块。`codePointAt(0)` +
 *    `charCount` 才能取到完整的那个字。
 *
 * 两个都是"看得见但不报错"的缺陷，人工验收时很容易被当成字体问题放过去。
 *
 * ## 为什么这里只有**索引**，没有 `Color`
 *
 * 配色表在 [LibraryScreen] 那一侧（它要用 `androidx.compose.ui.graphics.Color`）。
 * 判定层只回答"第几号配色"，于是它对 Compose 零依赖、纯 JVM 可测，
 * 而且换配色不会让这些用例变红 —— 变红的应该只有"索引怎么算"改了的时候。
 */
data class CoverPlaceholder(
    /** 印在封面正中的那**一个**字（可能是两个 `Char`，见 [coverGlyph]）。 */
    val glyph: String,
    /** 配色表下标，保证落在 `0 until` [COVER_PALETTE_SIZE] 内。 */
    val paletteIndex: Int,
)

/**
 * 配色表的大小。**判定层与绘制层共用这一个常量**，所以 `palette[paletteIndex]` 不可能越界。
 *
 * ⚠️ 用例里**不许**拿这个常量去算期望值 —— 两边都引用同一个常量的断言鉴别力为零
 * （改常量取值时红集是空的）。所以 [CoverPlaceholderTest] 里的期望索引全是**字面量**。
 */
const val COVER_PALETTE_SIZE: Int = 6

/** 书名整个是空白时印在封面上的字。与 [UntitledBook]（"未命名"）不同：封面只放得下一个字。 */
const val UNTITLED_GLYPH: String = "书"

/**
 * 封面上那一个字。取 [displayTitle] 的**第一个码点**，不是第一个 `Char`。
 *
 * `title.first()` 在 BMP 外的字符上会取到半个代理对（渲染成豆腐块）。emoji 书名不是造出来的
 * 场景：用户从聊天软件里存下来的 txt 常常带 emoji 前缀。
 * 由 `theGlyphOfAnEmojiTitleIsTheWholeSurrogatePairNotHalfOfIt` 钉住。
 *
 * @param title 已经过 [displayTitle] 的显示名。全空白时回落到 [UNTITLED_GLYPH] ——
 *   这一支**可达**：[displayTitle] 保证非空，但本函数也被直接调用（测试、将来的分组头）。
 */
fun coverGlyph(title: String): String {
    val trimmed = title.trim()
    if (trimmed.isEmpty()) return UNTITLED_GLYPH
    val first = trimmed.codePointAt(0)
    return String(Character.toChars(first))
}

/**
 * 配色索引：从书名**稳定**映射到 `0 until` [COVER_PALETTE_SIZE]。
 *
 * "稳定"是这里唯一的产品要求 —— 同一本书每次进书库都该是同一个颜色，否则封面墙会在每次
 * 重组时换一遍色。`String.hashCode()` 由 Java 规范定死（`s[0]*31^(n-1) + …`），所以它跨进程、
 * 跨 JVM 实现都一样；`Object.hashCode()` 或 `System.identityHashCode` 就不行。
 *
 * ### `toLong()` 是承重的，不是保险
 *
 * `hashCode()` 可以是负数，而 Kotlin 的 `%` 对负数给**负余数** ⇒ 直接 `palette[…]` 会抛
 * `IndexOutOfBoundsException`。`abs()` 也不行：`abs(Int.MIN_VALUE) == Int.MIN_VALUE`。
 * 提到 `Long` 之后 `and 0xFFFFFFFFL` 得到的是无符号的那 32 位，非负，取模必然在界内。
 * 由 `aTitleWhoseHashIsIntMinValueStillLandsInsideThePalette` 钉住那个具体的字面量。
 *
 * @param title 显示名。**不是** [BookEntity.id] / [BookEntity.filePath] —— 那两个是内容哈希，
 *   用它们算颜色在功能上也"稳定"，但书名改了颜色不该跟着变，而**内容改了颜色应该变**吗？
 *   不应该：用户认的是书名。用书名还有一个副作用是好的 —— 同一本书的两个版本颜色相同。
 */
fun coverPaletteIndex(title: String): Int {
    val unsigned = title.trim().hashCode().toLong() and 0xFFFF_FFFFL
    return (unsigned % COVER_PALETTE_SIZE).toInt()
}

/** 一本书的占位封面。显示名走 [displayTitle]（**不是** `filePath`，那是哈希）。 */
fun coverPlaceholder(book: BookEntity): CoverPlaceholder {
    val title = displayTitle(book)
    return CoverPlaceholder(glyph = coverGlyph(title), paletteIndex = coverPaletteIndex(title))
}
