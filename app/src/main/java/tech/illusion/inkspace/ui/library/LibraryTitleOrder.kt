package tech.illusion.inkspace.ui.library

import java.util.Locale

/**
 * 书库"按书名"那一档的**唯一**比较器。装进 `BookRepository` 的 `titleOrder`
 * （那个参数**没有默认值**，见它的 KDoc —— 漏注入是编译错误，不是静默的错顺序）。
 *
 * ## 判据：`lowercase(Locale.ROOT)` + `String.compareTo`。**不用 `Collator`。**
 *
 * 这是裁决过的，不是省事：
 *
 * - `java.text.Collator` 在 **Android 上走 ICU**、在**桌面 JVM 上走 JDK 自己的实现**。
 *   两者对中文的排序几乎必然不同（ICU 的 zh 规则给拼音序，JDK 的
 *   `RuleBasedCollator` 默认给的是另一套）。
 * - 而本项目的规则是「凡平台口径敏感处，哨兵必须双平台同输入同期望」。`Collator` **本身
 *   就被这条规则否掉了** —— 不是"先用着，将来再验"，是那份哨兵**写不出来**：同一份输入在
 *   `:app` 的纯 JVM 单测与真机 instrumented 上要写两份不同的期望，那就不再是一份契约。
 * - `lowercase(Locale.ROOT)` 与 `String.compareTo` 都由 `java.lang.String` 规范死钉，
 *   两个平台逐字节相同。所以本比较器的哨兵可以是**一份**期望列表。
 *
 * `Locale.ROOT` 而不是 `Locale.getDefault()`：后者会带来土耳其语 `i`/`I` 那类
 * locale-sensitive 折叠，同一份书库在不同系统语言下顺序不同 —— 又一个"双平台同输入同期望"
 * 写不出来的形状。
 *
 * ## ⚠️ 代价：中文是**码位序**，不是拼音序。写出来而不是放过
 *
 * 中文书名之间比的是 UTF-16 码元值。于是：
 *
 * - `一`(U+4E00) < `丁`(U+4E01) < `阿`(U+963F) —— 看起来像"按笔画"，其实只是巧合，
 *   那三个字的码位刚好递增。
 * - `北京`(北 = U+5317) < `阿里`(阿 = U+963F)，而**拼音序恰好相反**（a < b）。
 *   这是本档最直观的代价，由 [LibraryTitleOrderTest] 的
 *   `chineseTitlesSortByCodeUnitNotPinyin` 用**绝对**期望列表钉住。
 *
 * 用户可见的症状：中文书库"按书名"排出来的顺序**对读者没有意义**（既不是拼音也不是笔画）。
 * MVP 接受这个代价 —— 默认档是"最近阅读"，书名档是次要入口。
 *
 * ### M5 要拼音序，正确做法是**自带拼音表**，不是换 `Collator`
 *
 * 换 `Collator` 只会把"顺序对读者没意义"换成"顺序在两个平台上不一样"，后者更糟且**测不出来**。
 * 拼音序必须来自一份**随 APK 走的**汉字→拼音映射（多音字取首选读音），这样它在纯 JVM 与真机
 * 上是同一份数据、同一份期望。那是一份资产 + 一份查表比较器，属 M5。
 * **谁将来动这里，请先确认新判据能写出一份双平台共用的期望列表。**
 *
 * ## 大小写只折叠、不丢失：`"A"` 与 `"a"` 的相对顺序是**确定的**
 *
 * 折叠后相等时用**原串**再比一次。没有这一步，`"A"`/`"a"` 的顺序取决于
 * `sortedWith` 的稳定性 ⇒ 取决于 DAO 返回的行序 ⇒ 取决于 SQLite 的 rowid，
 * 而 `libraryUnordered()` **故意没有 `ORDER BY`**。也就是"同一个库两次打开顺序不同"。
 * 由 `caseOnlyDifferencesGetADeterministicTiebreak` 钉住。
 *
 * ## ⚠️ 已知边界：这是 **UTF-16 码元序，不是码点序**
 *
 * 两者只在**辅助平面**（U+10000 以上，例如 CJK 扩展 B 区的生僻字）上不同：代理对的高位
 * 码元落在 U+D800..U+DBFF，于是那些字会排在 U+E000..U+FFFF 之间的字符**前面**，
 * 而按码点它们该排在后面。BMP 内的常用汉字与拉丁字母**完全不受影响**。
 * 只记录、不修：修它要自己写码点比较循环，而收益只作用在"书名里含生僻扩展汉字"这一格，
 * 而那一格本来就已经是"顺序对读者没意义"了（见上面的代价段）。
 */
val LibraryTitleOrder: Comparator<String> = Comparator { a, b ->
    val folded = a.lowercase(Locale.ROOT).compareTo(b.lowercase(Locale.ROOT))
    // 折叠后相等 ⇒ 用原串定序，否则顺序会漂到 SQLite 的 rowid 上去。见类 KDoc。
    if (folded != 0) folded else a.compareTo(b)
}
