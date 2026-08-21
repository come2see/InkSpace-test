package tech.illusion.inkspace.ui.library

import tech.illusion.inkspace.data.LibraryItem

/**
 * 用户想从书库里去掉的那一项。
 *
 * ## 两支的**后果不同**，所以必须是两个类型而不是一个 id 字符串
 *
 * | | 删的是什么 | 会不会动用户的原文件 |
 * | --- | --- | --- |
 * | [Book] | `books` 行 + 进度 + **应用私有目录里的副本** | 不会（原文件从来没被动过） |
 * | [Failure] | `import_failures` 里的**一行记录** | **绝对不会** —— `sourcePath` 指向用户自己的书 |
 *
 * 用一个 `String` 表示"要删的东西"就等于让接线层去记住哪个字符串该走哪条路，而走错的那一支
 * （把 `sourcePath` 当 bookId、或把失败项接到删文件的路径上）后果是**替用户删掉他自己的书**。
 * 密封类让走错在编译期就不可表达。
 */
sealed interface DeleteTarget {

    /** 展示在确认框标题里的名字。 */
    val displayName: String

    /** 一本已导入的书。[bookId] 是内容哈希，也是副本的文件名。 */
    data class Book(val bookId: String, override val displayName: String) : DeleteTarget

    /**
     * 一条导入失败记录。
     *
     * **这一支本身就是在补一个缺陷**：Task 12 之前错误卡一旦出现就一直挂在书库顶上，
     * 用户没有任何办法清掉它（没有重试按钮、也没有移除入口）。用户原话里"也没有删除"
     * 这句话对错误卡同样成立。
     */
    data class Failure(val sourcePath: String, override val displayName: String) : DeleteTarget
}

/** 从书库列表的一项算出它的删除目标。显示名走 [displayTitle] —— **不是** `filePath`（那是哈希）。 */
fun deleteTargetOf(item: LibraryItem): DeleteTarget = when (item) {
    is LibraryItem.Book -> DeleteTarget.Book(item.book.id, displayTitle(item.book))
    is LibraryItem.Failure -> DeleteTarget.Failure(
        sourcePath = item.failure.sourcePath,
        displayName = item.failure.fileName,
    )
}

/**
 * ★ 二次确认的状态机。**一格，装着"正在问的是哪一项"。**
 *
 * ## 为什么这不是 composable 里的一个 `Boolean`
 *
 * 自然的写法是 `var confirming by remember { mutableStateOf(false) }` 加一个"当前卡片"。
 * 那样有两个坑，而两个都**只能人工验**（射线点击测不到），所以判定必须搬到这里来：
 *
 * 1. **确认框必须记住"问的是哪一本"，不能在确认那一刻再去看列表。**
 *    书库列表是 `BookRepository.library()` 的 `Flow`，它会在**任何**一次 `books`/`progress`
 *    表变动时重发（`libraryByRecentlyRead` JOIN 了 `progress`，所以一次 10 秒的定时 flush
 *    就够）。若确认框只记住下标或"当前高亮项"，一次重排就会让"是的，删掉"落到**另一本书**
 *    上 —— 一个不可逆操作删错了对象，而没有任何报错。所以 [pending] 装的是**值**
 *    （[DeleteTarget]，含 id 与当时的名字），列表怎么重排都无关。
 *    由 `theConfirmationRemembersTheTargetItWasOpenedWith` 钉住。
 * 2. **确认按钮不许生效两次。** 空间容器里的射线点击落两下不是稀奇事，而
 *    `AlertDialog` 走的是独立 window（`BasicAlertDialog` → `SpatialDialogDelegate`，
 *    已在 sources jar 里核实），关闭动画期间第二下能不能进来**没有在真机上验过**。
 *    [confirmed] 因此是"取出并清空"：应用了它给出的新状态之后再确认一次拿到的是 `null`。
 *    由 `confirmingTwiceYieldsTheTargetOnlyOnce` 钉住。
 *    ⚠️ 这条守卫的**必要性**（真机上到底会不会落两下）**哨兵状态：无** —— 它是构造上的
 *    廉价保险，不是对一次实测症状的修复。如实记，不要说成"实测会双击"。
 *
 * ## 形状照 `PickerState`：**不可变值 + `state = state.xxx()`**
 *
 * 于是它对 Compose 零依赖（可观察性由调用方的 `mutableStateOf(DeleteFlow())` 提供），
 * 纯 JVM 下就能把上面两条性质断言出来。
 */
data class DeleteFlow(val pending: DeleteTarget? = null) {

    /**
     * 用户在某张卡的 `…` 菜单里点了「删除」。
     *
     * 已经有一个确认框在问的时候**覆盖**它而不是忽略：这只可能发生在两个菜单同时开着
     * （空间容器里可能），而"最后点的那个"就是用户当前的意图。忽略反而会让第二次点击看起来
     * 没反应。
     */
    fun asked(target: DeleteTarget): DeleteFlow = DeleteFlow(target)

    /** 用户点了「取消」，或点了确认框外面。 */
    fun dismissed(): DeleteFlow = DeleteFlow(null)

    /**
     * 用户点了「删除」。**取出并清空**。
     *
     * @return `(下一个状态, 要删的那一项)`。第二个分量为 `null` 时调用方什么都不该做。
     */
    fun confirmed(): Pair<DeleteFlow, DeleteTarget?> = DeleteFlow(null) to pending
}

/**
 * 确认框的字面量。集中一处，理由同 [LibraryText]（散在 composable 里会被用例复制一份，
 * 复制之后两边各自漂移）。
 */
object DeleteText {

    const val TITLE_BOOK = "删除这本书？"
    const val TITLE_FAILURE = "移除这条记录？"
    const val CONFIRM = "删除"
    const val CANCEL = "取消"

    /**
     * ★ 书籍那一支的核心承诺：**不动用户的原文件**。
     *
     * 这一句与 [SOURCE_UNTOUCHED] 说的是同一件事，但**两支各有一个常量**：书籍那一支删的是
     * 副本（"原文件不会被动"是在"副本会删"的对比里成立的），失败那一支根本没有副本可删。
     * 合成一个常量会让两支的语义被迫对齐，而它们本来不该对齐。
     * 由 `theBookDeletionMessagePromisesNotToTouchTheUsersOwnFile` 钉住。
     */
    const val ORIGINAL_UNTOUCHED = "你设备上的原文件不会被动。"

    /** 失败卡那一支的核心承诺：**不动用户的原文件**。 */
    const val SOURCE_UNTOUCHED = "你的原文件不会被删除。"
}

/**
 * 确认框正文。**两支的话不一样，而且不许互换。**
 *
 * - [DeleteTarget.Book]：说清四件事 —— 副本会删、进度会丢、不可撤销、原文件不动。
 * - [DeleteTarget.Failure]：**必须说明原文件不会被删**。这一支若沿用书籍那句话，用户读到的是
 *   "这本书的文件会从 InkSpace 里删掉"，而失败项的 `sourcePath` 指向的是**他自己的书** ——
 *   他会以为点下去就丢文件，于是永远不敢清掉那张卡，缺陷照旧。
 *   由 `theFailureMessagePromisesNotToTouchTheUsersOwnFile` 钉住。
 *
 * ## ⚠️ 撤回记录：曾经拼在书籍那一支尾巴上的「卸载应用会一并清除书库。」
 *
 * spec §3.5 原先**逐字要求**那一句，代码里也曾有 `DeleteText.UNINSTALL_WARNING` 常量与
 * `theBookDeletionMessageCarriesTheUninstallWarning` /
 * `theFailureMessageDoesNotCarryTheUninstallWarning` 两条断言钉着它。
 *
 * **用户在真机上看到确认框之后要求删掉它**，理由是：删**一本**书的时候提示"卸载会清空**整个**
 * 书库"是不相干的恐吓 —— 用户此刻要判断的是"这一本删不删"，而卸载整个应用是另一件事、
 * 另一个时刻。那句话只增加噪音，不帮任何决策。**用户的决定优先于 spec。**
 * 撤回同时记进了 spec §3.5（保留原文 + 下方注明撤回，照 §7.2 的先例）。
 *
 * 那两条断言**没有整条消失**：确认文案剩下的承重内容（书名、"不可撤销"、"原文件不会被动"）
 * 改由 `theBookDeletionMessageStatesTheConsequences` 与
 * `theBookDeletionMessagePromisesNotToTouchTheUsersOwnFile` 钉住。
 */
fun deleteConfirmMessage(target: DeleteTarget): String = when (target) {
    is DeleteTarget.Book ->
        // ⚠️ 面向用户的文案里**不要写 Markdown 记号**：Text 会把 ** 原样画出来。
        "《${target.displayName}》会从书库里移除，导入时复制的副本和阅读进度都会删掉，" +
            "而且不可撤销。${DeleteText.ORIGINAL_UNTOUCHED}"

    is DeleteTarget.Failure ->
        "「${target.displayName}」这条导入失败记录会从书库里移除。" +
            "${DeleteText.SOURCE_UNTOUCHED}修好文件之后可以重新导入。"
}

/** 确认框标题。 */
fun deleteConfirmTitle(target: DeleteTarget): String = when (target) {
    is DeleteTarget.Book -> DeleteText.TITLE_BOOK
    is DeleteTarget.Failure -> DeleteText.TITLE_FAILURE
}
