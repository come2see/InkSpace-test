package tech.illusion.inkspace.ui.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.illusion.inkspace.data.BookEntity

/**
 * 占位封面的取字与配色。
 *
 * TXT 没有封面（`BookEntity.coverPath` 恒为 `null`），所以**封面墙的每一格都走这条路** ——
 * 它不是兜底，是主路径。而它的两个坑（负哈希越界、切开代理对）都是"看得见但不报错"的，
 * 人工验收时会被当成字体问题放过去。
 */
class CoverPlaceholderTest {

    // ── 配色索引 ────────────────────────────────────────────────────────────────

    /**
     * ★ **`"polygenelubricants".hashCode()` 恰好等于 `Int.MIN_VALUE`。**
     *
     * 这不是随手挑的字符串：`String.hashCode` 由 Java 规范定死（`s[0]*31^(n-1) + …`），
     * 所以这个等式在任何 JVM 上都成立，本地实测也确认了。
     *
     * 它钉住的是"`abs()` 兜不住"这件事：`abs(Int.MIN_VALUE) == Int.MIN_VALUE`（补码溢出），
     * 于是 `abs(h) % 6` 仍然是**负数**，`palette[负数]` 抛 `IndexOutOfBoundsException` ——
     * 整个书库页崩掉，只因为某本书的书名恰好哈希成这个值。
     *
     * 变异对照：把 `toLong() and 0xFFFF_FFFFL` 换成 `kotlin.math.abs(...)` ⇒ 本条红，
     * 失败消息 `索引越界：-2`（`Int.MIN_VALUE % 6 == -2`）。
     */
    @Test
    fun aTitleWhoseHashIsIntMinValueStillLandsInsideThePalette() {
        assertEquals(
            "夹具前提变了：这个字符串的 hashCode 必须恰好是 Int.MIN_VALUE",
            Int.MIN_VALUE,
            "polygenelubricants".hashCode(),
        )
        val index = coverPaletteIndex("polygenelubricants")
        assertTrue("索引越界：$index", index in 0..5)
    }

    /**
     * 另一个负哈希（不是 `MIN_VALUE`，走的是普通负数那一支）。
     *
     * 与上一条**不能合并**：`MIN_VALUE` 那一条对"普通负数"没有鉴别力（一个只兜住
     * `MIN_VALUE` 的实现能让它绿），反过来也一样。
     *
     * ## ⚠️ 夹具是选过的，别随手换书名
     *
     * 第一版夹具写的是 `"z".repeat(28)`，它的 `hashCode()` 是 `-331029120` —— **确实是负数**，
     * 但 `-331029120 % 6 == 0`，于是"裸取模"这个变异在它身上**恰好落在界内**，本条
     * 静默变成一条零鉴别力的用例（实测：加上裸取模变异后红集只有 `MIN_VALUE` 那一条）。
     *
     * 这与本项目记过的 `0.29f * 100 恰好舍入成 29.0f` 是同一种形状：**光"钉住一个负数"不够，
     * 那个负数的余数还必须非零。** 现在的夹具余数是 `-4`，所以裸取模会让本条红在
     * `索引越界：-4` 上。两个前提断言把这件事显式化了。
     */
    @Test
    fun anOrdinaryNegativeHashAlsoLandsInsideThePalette() {
        val title = "百年孤独马尔克斯"
        assertEquals("夹具前提变了：这个书名的 hashCode 必须恰好是这个负数", -62391766, title.hashCode())
        assertEquals(
            "夹具前提变了：余数必须**非零**，否则裸取模那个变异抓不到（见本用例 KDoc）",
            -4,
            title.hashCode() % 6,
        )
        val index = coverPaletteIndex(title)
        assertTrue("索引越界：$index", index in 0..5)
    }

    /**
     * 配色**稳定**：同一个书名每次都是同一格。否则封面墙每次重组换一遍色。
     *
     * 期望值是**字面量**，不是 `coverPaletteIndex(...)` 再算一遍 —— 那样两边引用同一个
     * 表达式，鉴别力为零。这几个绝对值由本地实测取得（`"三体".hashCode() == 639594`，
     * `639594 % 6 == 0`）。
     */
    @Test
    fun theSameTitleAlwaysGetsTheSameColour() {
        assertEquals(0, coverPaletteIndex("三体"))
        assertEquals(4, coverPaletteIndex("红楼梦"))
        assertEquals(0, coverPaletteIndex("Dune"))
    }

    /**
     * 不同书名尽量落到不同格。这条不是"哈希必须完美"（6 格装不下所有书名），
     * 它钉的是"索引真的用了书名" —— 一个 `return 0` 的实现会让它红。
     */
    @Test
    fun differentTitlesDoNotAllCollapseIntoOneColour() {
        val titles = listOf("三体", "红楼梦", "Dune", "百年孤独", "活着", "围城", "白夜行", "解忧杂货店")
        val used = titles.map { coverPaletteIndex(it) }.toSet()
        assertTrue("8 个书名只用到 ${used.size} 种配色：$used", used.size >= 3)
    }

    /** 前后空白不该改变配色 —— `displayTitle` 已经 trim 过，但本函数也被直接调用。 */
    @Test
    fun surroundingWhitespaceDoesNotChangeTheColour() {
        assertEquals(coverPaletteIndex("三体"), coverPaletteIndex("  三体\n"))
    }

    /**
     * 配色表的长度必须等于索引的取值范围，否则 `palette[index]` 会越界。
     *
     * 两边的期望值都是**字面量 6**，不是 `COVER_PALETTE_SIZE` —— 拿常量去比常量的断言
     * 在"改常量取值"这个变异下红集是空的。
     */
    @Test
    fun theCoverPaletteHasExactlyAsManyColoursAsTheIndexRange() {
        assertEquals(6, COVER_PALETTE_SIZE)
        assertEquals(6, coverPaletteSizeForTest)
    }

    // ── 封面上那个字 ────────────────────────────────────────────────────────────

    @Test
    fun theGlyphIsTheFirstCharacterOfTheTitle() {
        assertEquals("三", coverGlyph("三体"))
        assertEquals("D", coverGlyph("Dune"))
    }

    /**
     * ★ **emoji 书名：字形必须是整个代理对，不是它的前一半。**
     *
     * `"📚书单".first()` 拿到的是 `\uD83D`（高位代理），单独渲染是一个豆腐块。
     * 用户从聊天软件里存下来的 txt 常常带 emoji 前缀，所以这不是造出来的场景。
     *
     * 变异对照：把 `codePointAt(0)` 换成 `first().toString()` ⇒ 本条红，
     * 失败消息里期望 `📚`（2 个 char）而实际是一个孤立代理。
     */
    @Test
    fun theGlyphOfAnEmojiTitleIsTheWholeSurrogatePairNotHalfOfIt() {
        val glyph = coverGlyph("📚书单")
        assertEquals("📚", glyph)
        assertEquals("孤立代理：拿到的是半个字符", 2, glyph.length)
    }

    @Test
    fun aTitleThatIsAllWhitespaceFallsBackToASingleGlyph() {
        assertEquals(UNTITLED_GLYPH, coverGlyph("   \n\t "))
        assertEquals(UNTITLED_GLYPH, coverGlyph(""))
    }

    @Test
    fun leadingWhitespaceIsNotTheGlyph() {
        assertEquals("围", coverGlyph("  围城"))
    }

    // ── 整合：一本书的占位封面 ──────────────────────────────────────────────────

    /**
     * 显示名走 [displayTitle]，所以**空书名回落到源文件名**，而**绝对不是** `filePath`
     * （那是 64 位十六进制的内容哈希）。字形是 `n` 而不是 `3`，就是这条的证据。
     */
    @Test
    fun aBookWithABlankTitleTakesItsGlyphFromTheSourceNameNotTheHashedCopy() {
        val book = BookEntity(
            id = "3a5f00",
            title = "   ",
            author = null,
            format = "txt",
            filePath = "/data/user/0/app/files/books/3a5f00.txt",
            importedAt = 1,
            lastReadAt = null,
            addedAtSourcePath = "/sdcard/Download/novel.txt",
        )
        assertEquals("n", coverPlaceholder(book).glyph)
    }

    @Test
    fun aBookCoverUsesItsDisplayTitleForBothGlyphAndColour() {
        val book = BookEntity(
            id = "x",
            title = "三体",
            author = "刘慈欣",
            format = "txt",
            filePath = "/files/books/x.txt",
            importedAt = 1,
            lastReadAt = null,
        )
        assertEquals(CoverPlaceholder(glyph = "三", paletteIndex = 0), coverPlaceholder(book))
    }
}
