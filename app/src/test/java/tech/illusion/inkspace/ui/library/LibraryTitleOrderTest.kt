package tech.illusion.inkspace.ui.library

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [LibraryTitleOrder] 的判据。
 *
 * **这些期望在纯 JVM 与真机上必须逐字相同** —— 这正是本项目否掉 `java.text.Collator` 的
 * 理由：它在 Android 上走 ICU、在桌面 JVM 上走 JDK 自己的实现，同一份输入两套期望，
 * 那就不再是一份契约。`lowercase(Locale.ROOT)` 与 `String.compareTo` 由
 * `java.lang.String` 规范死钉，所以本文件里的每一条都是**一份**期望。
 */
class LibraryTitleOrderTest {

    /**
     * ★ 中文按**码位**排，**不是拼音**。这是本档明知接受的代价，钉成可执行文档。
     *
     * `北`(U+5317) < `阿`(U+963F)，所以码位序给 `[北京, 阿里]`；
     * **拼音序恰好相反**（a < b ⇒ `[阿里, 北京]`）。
     *
     * ⚠️ 夹具刻意**不用** `一 / 丁 / 阿` 那组：那三个字的码位与笔画顺序碰巧一致，
     * 而它们的拼音序（a < d < y）与码位序也一致 ⇒ 那组样本对"码位还是拼音"**零鉴别力**。
     * `北京 / 阿里` 是本文件里唯一能把两者分开的样本，**别换掉它**。
     *
     * **谁将来把这一档改成拼音序（M5 的自带拼音表），本条会红 —— 那时请连这段注释一起改，
     * 不要把断言调宽松。** 换 `Collator` 不算修好：那只会把"顺序对读者没意义"换成
     * "顺序在两个平台上不一样"，后者更糟且测不出来。
     */
    @Test
    fun chineseTitlesSortByCodeUnitNotPinyin() {
        assertEquals(
            "码位序：北(U+5317) 在 阿(U+963F) 之前。拼音序会是相反的，那是 M5 的事",
            listOf("北京折叠", "阿里的传说"),
            listOf("阿里的传说", "北京折叠").sortedWith(LibraryTitleOrder),
        )
    }

    /**
     * ★ 只差大小写时顺序**必须确定**，不能落到 `sortedWith` 的稳定性上。
     *
     * 没有"折叠后相等则用原串再比一次"这一步，`"Anna"` 与 `"anna"` 的相对顺序取决于
     * DAO 返回的行序 ⇒ 取决于 SQLite 的 rowid（`libraryUnordered()` **故意没有
     * `ORDER BY`**），也就是"同一个库两次打开顺序可能不同"。
     *
     * 变异对照（实测）：把 tiebreak 那一行去掉（`folded` 直接返回）⇒ **本条红一格**，
     * 失败消息逐字：
     *
     * ```
     * 只差大小写时顺序必须确定，不能落到 sortedWith 的稳定性上
     * expected:<[Anna, anna, Bob]> but was:<[anna, Anna, Bob]>
     * ```
     *
     * 输入刻意把 `anna` 放在 `Anna` **前面**：同序时稳定排序会原样保留输入顺序，
     * 于是变异**必然**被抓到。反过来放就抓不到。
     */
    @Test
    fun caseOnlyDifferencesGetADeterministicTiebreak() {
        assertEquals(
            "只差大小写时顺序必须确定，不能落到 sortedWith 的稳定性上",
            listOf("Anna", "anna", "Bob"),
            listOf("anna", "Anna", "Bob").sortedWith(LibraryTitleOrder),
        )
    }

    /**
     * ★ 大小写**不参与主排序**：`"apple"` 必须排在 `"Banana"` **之前**。
     *
     * ### 变异对照（实测）：删掉 `lowercase(Locale.ROOT)`（裸 `a.compareTo(b)`）
     *
     * ⚠️ 初版这里写的是"**本条红一格**"，**实测是红 2 条** —— 红集含本条**与**
     * [caseOnlyDifferencesGetADeterministicTiebreak]（折叠没了，只差大小写那组的顺序
     * 也一起变）。数字写错的方向是"低估"，而低估会让人以为另一条是多余的。
     *
     * 本条的失败消息逐字：
     *
     * ```text
     * 大小写不参与主排序：所有大写字母的码位都小于所有小写字母
     * expected:<[apple, Banana, cherry]> but was:<[Banana, apple, cherry]>
     * ```
     *
     * 姊妹条那次的消息是 `expected:<[Anna, anna, Bob]> but was:<[Anna, Bob, anna]>`
     * —— 注意它与**只删 tiebreak** 那个变异的消息**不同**
     * （那次是 `but was:<[anna, Anna, Bob]>`）。两个变异打红同一条用例但症状可区分，
     * 所以"红了"之后还能读出红的是哪一件事。
     *
     * 这一条与上一条**互补，两条都要**：上一条钉 tiebreak 存在（只删 tiebreak ⇒ 只有它红），
     * 这一条钉折叠存在。只留任一条都会给另一半留一个全绿的缺口。
     */
    @Test
    fun caseIsFoldedBeforeComparing() {
        assertEquals(
            "大小写不参与主排序：所有大写字母的码位都小于所有小写字母",
            listOf("apple", "Banana", "cherry"),
            listOf("Banana", "apple", "cherry").sortedWith(LibraryTitleOrder),
        )
    }

    /** 数字与拉丁字母的码位都小于任何汉字，所以中英混排的书库里中文书整块沉底。 */
    @Test
    fun digitsAndLatinComeBeforeAnyHan() {
        assertEquals(
            listOf("1984", "Dune", "三体"),
            listOf("三体", "Dune", "1984").sortedWith(LibraryTitleOrder),
        )
    }

    /** 空书名不崩、排在最前（`displayTitle` 会把它替成兜底名，但排序拿到的是原值）。 */
    @Test
    fun anEmptyTitleSortsFirstWithoutThrowing() {
        assertEquals(
            listOf("", "甲"),
            listOf("甲", "").sortedWith(LibraryTitleOrder),
        )
    }
}
