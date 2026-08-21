package tech.illusion.inkspace.ui.picker

import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.ui.library.LibraryTitleOrder

/**
 * 选择器列表的顺序：**目录在前，然后按名字**。
 *
 * `LocalFileSource` 的 `order` 参数**没有默认值**（同 `BookRepository.titleOrder`：
 * 漏注入是编译错误，不是静默的错顺序），所以接线期必须给一个。
 *
 * ## 名字那一维直接复用 [LibraryTitleOrder]，这是有意的
 *
 * `FileSource` 的 KDoc 里那块"墓碑"把排序判据定成 `lowercase(Locale.ROOT)` + 码位序，
 * 并说"M2 Task 6 会把判据落在 `:book-core`"。**Task 6 没有发生**（MVP 直接跳到 Task 11–13），
 * 于是本仓库里符合那个墓碑的判据只有一份：`:app` 的 [LibraryTitleOrder]。
 * 在这里再写一份 `lowercase(Locale.ROOT).compareTo(...)` 就是 §4「两处判据各自漂移」的形状。
 *
 * ⇒ 复用它。代价与它完全相同（中文是码位序不是拼音序，见它的 KDoc），而好处是
 * "书库的书名顺序"与"选择器的文件名顺序"**逐字节一致** —— 用户在选择器里看到的顺序，
 * 导进来之后在书库"按书名"档里还是那个顺序。
 *
 * ⚠️ 将来真做 Task 6（判据搬到 `:book-core`）时，**两处都要改**：这里与 [LibraryTitleOrder]。
 * 那时正确的做法是让两者都委托到 `:book-core` 的那一份，而不是让本文件自己长出一套。
 *
 * ## 为什么"目录在前"是排序的一部分而不是 UI 的两个列表
 *
 * `FileSource.list` 的契约是"返回的顺序是最终顺序（实现已排好），调用方不要再排一次"。
 * 把目录/文件分成两段渲染就等于在 UI 侧又排了一次，那条契约立刻失效。
 */
val SourceEntryOrder: Comparator<SourceEntry> =
    // isDirectory 降序 ⇒ true(1) 在 false(0) 前面。写成 compareByDescending 而不是
    // `compareBy { !it.isDirectory }`：后者读起来是双重否定，改错的概率更高。
    compareByDescending<SourceEntry> { it.isDirectory }
        .thenComparing({ it.name }, LibraryTitleOrder)
