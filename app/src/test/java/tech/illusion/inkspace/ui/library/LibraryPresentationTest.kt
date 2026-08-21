package tech.illusion.inkspace.ui.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.illusion.inkspace.data.BookEntity
import tech.illusion.inkspace.data.ImportFailureEntity
import tech.illusion.inkspace.data.LibraryItem

/**
 * 书库页**纯 JVM 可测**的那一层：画哪一屏、书名怎么显示、百分比怎么换算。
 *
 * ⚠️ 本文件**不覆盖**"射线真的点得到卡片"与观感 —— 那两样只能人工验收
 * （`pico-cli shell input tap` 对空间容器一个事件都送不到，实测）。**哨兵状态：无。**
 * 分派逻辑（点某一行会调到谁）在 `LibraryDispatchInstrumentedTest`。
 */
class LibraryPresentationTest {

    // ── 空态 vs 有书 vs 有错误 ────────────────────────────────────────────────

    /**
     * ★ **审查风险第 4 条：空态不能吃掉错误。**
     *
     * 0 本书 + 2 条失败 ⇒ **必须**判成 `Content`（且 `allImportsFailed`），
     * 不能是 `Empty`。若判成 `Empty`，用户看到的是"还没有书，去导入一本吧" ——
     * 一个**看起来完全正常的空态页**，而"错误可见"这条验收标准被直接否定。
     *
     * 变异对照（实测）：把 [libraryScreenState] 的空态判据从 `items.isEmpty()` 改成
     * "书为空"（`items.filterIsInstance<LibraryItem.Book>().isEmpty()`，也就是那个
     * 最自然的错误写法）⇒ **本条红，且只有本条红**，失败消息逐字：
     *
     * ```
     * 0 本书 + 2 条失败必须判成 Content —— 判成 Empty 就是"一屏错误变成一个看起来正常的空态页"
     * expected:<...LibraryScreenState$Content> but was:<...LibraryScreenState$Empty>
     * ```
     *
     * 断的是**绝对**的类与两个**绝对**计数，不是"不等于 Empty"：后者对
     * "判成 Loading" 之类的第三种错法也是绿的。
     */
    @Test
    fun zeroBooksWithFailuresIsNotTheEmptyState() {
        val state = libraryScreenState(
            listOf(failureItem("/sdcard/a.epub", "a.epub"), failureItem("/sdcard/b.pdf", "b.pdf")),
        )
        assertEquals(
            "0 本书 + 2 条失败必须判成 Content —— 判成 Empty 就是\"一屏错误变成一个看起来正常的空态页\"",
            LibraryScreenState.Content::class.java,
            state::class.java,
        )
        val content = state as LibraryScreenState.Content
        assertEquals("两条失败都要在列表里", 2, content.failures.size)
        assertEquals("这一屏一本书都没有", 0, content.books.size)
        assertTrue("引导语必须说\"都失败了\"，不能说\"还没有书\"", content.allImportsFailed)
    }

    /** 真的什么都没有才是空态。 */
    @Test
    fun anEmptyListIsTheEmptyState() {
        assertEquals(LibraryScreenState.Empty, libraryScreenState(emptyList()))
    }

    /**
     * `null` = 还没收到 `Flow` 的第一次发射 ⇒ `Loading`，**不是** `Empty`。
     *
     * 折叠成 `Empty` 的后果不是崩，而是每次进书库都先闪一句"还没有书"再被真实列表替掉。
     */
    @Test
    fun nullMeansLoadingNotEmpty() {
        assertEquals(LibraryScreenState.Loading, libraryScreenState(null))
    }

    /**
     * 有书 + 有失败：两者**都要在**结果里，且 `allImportsFailed` 为 `false`
     * （引导语不该说"都失败了"——确实有导进来的）。
     */
    @Test
    fun booksAndFailuresBothSurviveThePartition() {
        val state = libraryScreenState(
            listOf(
                failureItem("/sdcard/broken.pdf", "broken.pdf"),
                bookItem("id-a", title = "甲", percent = 0.5f),
                bookItem("id-b", title = "乙", percent = null),
            ),
        ) as LibraryScreenState.Content

        assertEquals(listOf("broken.pdf"), state.failures.map { it.failure.fileName })
        assertEquals(listOf("甲", "乙"), state.books.map { it.book.title })
        assertFalse("有书导进来了，引导语不该说\"都失败了\"", state.allImportsFailed)
    }

    /** 只有书、没有失败 ⇒ `allImportsFailed` 为 `false`（否则那句引导语会无端出现）。 */
    @Test
    fun booksWithoutFailuresIsNotAnAllFailedImport() {
        val state = libraryScreenState(listOf(bookItem("id-a", "甲", null)))
            as LibraryScreenState.Content
        assertFalse(state.allImportsFailed)
    }

    // ── 书名与作者的回退 ─────────────────────────────────────────────────────

    @Test
    fun aNormalTitleIsShownVerbatim() {
        assertEquals("三国演义", displayTitle(book("id", title = "三国演义")))
    }

    /**
     * ★ **十六进制书名那条缺口的正向哨兵。**
     *
     * 副本按内容哈希定名 ⇒ [BookEntity.filePath] 的文件名是一串十六进制。
     * 书名为空时**绝对不能**回落到它 —— 那等于把刚修掉的 bug 换个触发条件请回来。
     * 顺序是 `title` → `addedAtSourcePath` 的文件名 → [UntitledBook]。
     *
     * ### ⚠️ 本条守的是**顺序**，不是"filePath 那一档存不存在"。初版声称已被实测推翻
     *
     * 初版 KDoc 写的是「在兜底链里插一档 `filePath` ⇒ **本条红一格**」。**错的。**
     * 本条的夹具里 `addedAtSourcePath` 是**有值**的，所以 `fromSource` 非空、
     * 追加在**末尾**的那一档根本走不到 ⇒ 那个变异对本条**零鉴别力**。
     *
     * 两次变异，两个真实红集（实测；每次都核过 gradle 退出码、XML mtime、跑满 82 条、
     * 变异确实还在文件里）：
     *
     * - **在 `addedAtSourcePath` 之后追加 `filePath` 一档** ⇒ 红集含
     *   `aBlankTitleWithNoSourcePathFallsBackToUntitled`（**不含本条**）。
     * - **把 `filePath` 那一档放到 `addedAtSourcePath` 之前** ⇒ 红集含本条、
     *   `aSourcePathWithoutAnExtensionStillYieldsItsFileName`、
     *   `aBlankTitleWithNoSourcePathFallsBackToUntitled`。本条的失败消息逐字：
     *
     * ```text
     * 兜底绝不能回落到 filePath —— 那是内容哈希
     * expected:<三国演义> but was:<3a5f0c1e9b7d4a628f31c05e7a94d6b28e1f4c0d9a35b7e6f2814c9d0b3a5e7f>
     * ```
     *
     * ⇒ **本条与 `aBlankTitleWithNoSourcePathFallsBackToUntitled` 是两半，缺一不可**：
     * 那一条守"filePath 一档存不存在"，本条守"它有没有插到源路径前面"。
     *
     * `filePath` 里放的那串假哈希是**承重夹具**：没有它，回落过去也可能碰巧得到一个像样的
     * 名字，失败消息就读不出"漏的是哈希"。
     */
    @Test
    fun aBlankTitleFallsBackToTheSourceNameNeverToTheHashedCopy() {
        val hashed = "3a5f0c1e9b7d4a628f31c05e7a94d6b28e1f4c0d9a35b7e6f2814c9d0b3a5e7f"
        assertEquals(
            "兜底绝不能回落到 filePath —— 那是内容哈希",
            "三国演义",
            displayTitle(
                book(
                    id = hashed,
                    title = "   ",
                    filePath = "/data/user/0/tech.illusion.inkspace/files/$hashed.txt",
                    addedAtSourcePath = "/sdcard/Download/三国演义.txt",
                ),
            ),
        )
    }

    /**
     * 两档都给不出名字 ⇒ [UntitledBook]。**仍然不碰 `filePath`。**
     *
     * ★ **这条才是"filePath 那一档不许存在"的哨兵**（见
     * [aBlankTitleFallsBackToTheSourceNameNeverToTheHashedCopy] 里那段更正）。
     *
     * 变异对照（实测）：在兜底链**末尾**追加 `filePath` 一档
     * （`fromSource.ifEmpty { book.filePath.substringAfterLast('/').substringBeforeLast('.') }`）
     * ⇒ 红集含本条，失败消息逐字：
     *
     * ```text
     * expected:<未命名> but was:<beefcafe0011223344556677889900aabbccddeeff00112233445566778899aa>
     * ```
     *
     * `filePath` 里那串假哈希同样是承重夹具：它让失败消息**自己说出**漏的是什么。
     */
    @Test
    fun aBlankTitleWithNoSourcePathFallsBackToUntitled() {
        val hashed = "beefcafe0011223344556677889900aabbccddeeff00112233445566778899aa"
        assertEquals(
            UntitledBook,
            displayTitle(
                book(
                    id = hashed,
                    title = "",
                    filePath = "/data/files/$hashed.txt",
                    addedAtSourcePath = null,
                ),
            ),
        )
    }

    /**
     * `addedAtSourcePath` 指向一个**没有扩展名**的文件时也要给出整个文件名，
     * 而不是被 `substringBeforeLast('.')` 吃掉。
     *
     * `substringBeforeLast` 在找不到分隔符时返回**整个串**，所以这一条是钉住那个行为
     * ——它是 Kotlin 标准库的语义，但本函数的正确性依赖它。
     */
    @Test
    fun aSourcePathWithoutAnExtensionStillYieldsItsFileName() {
        assertEquals(
            "红楼梦",
            displayTitle(book("id", title = "", addedAtSourcePath = "/sdcard/Books/红楼梦")),
        )
    }

    @Test
    fun blankAuthorsAreTheSameAsNoAuthor() {
        assertNull(authorLabel(null))
        assertNull(authorLabel(""))
        assertNull(authorLabel("   "))
        assertEquals("罗贯中", authorLabel("  罗贯中 "))
    }

    // ── 百分比换算与显示格式 ─────────────────────────────────────────────────

    /**
     * `null` 与 `0f` **不是同一件事**：`null` = 从未记录过进度（这一格不画），
     * `0f` = 记录过、停在开头。SQL 侧刻意没写 `IFNULL(percent, 0)` 就是为了保住这个区分
     * （`LibraryRow` 的 KDoc），展示层把它抹掉等于白留。
     */
    @Test
    fun neverReadShowsNothingWhileZeroPercentShowsZero() {
        assertNull("从未记录过进度 ⇒ 这一格不画", progressLabel(null))
        assertEquals("记录过、停在开头 ⇒ 要画 0%", "0%", progressLabel(0f))
    }

    /**
     * ★ 显示的整数百分比是**最接近**的那个，不是向下取整。
     *
     * ### ⚠️ 这条用例的第一版声称是**错的**，实测推翻。写在这里而不是删掉
     *
     * 初版的夹具是 `0.29f`，理由写成「`0.29f` 的实际值是 `0.28999999165534973`，
     * `* 100 = 28.999999…`，`floor` 得 **28**」——**那是在 `Double` 上算的**。
     * 表达式 `clamped * 100` 里 `clamped` 是 `Float`，乘法在 **Float** 上做，
     * 而 Float 在 29 附近的间距是 2^-19 ≈ 1.9e-6、误差只有 8.3e-7（不到半格），
     * 于是积**恰好舍入成 `29.0f`**。实测（逐值打印）：
     *
     * ```text
     * 0.29  float=0.28999999165534973  *100=29.0                trunc=29  round=29
     * 0.30  float=0.30000001192092896  *100=30.000001907348633  trunc=30  round=30
     * 0.42  float=0.41999998688697815  *100=42.0                trunc=42  round=42
     * ```
     *
     * 三个夹具对"截断还是四舍五入"**全都零鉴别力**。变异对照证实了这一点：把
     * `roundToInt()` 换成 `toInt()` ⇒ **红 0 条**（gradle 退出码 0、7 份 XML 全是本轮的、
     * 82 条跑满、变异确实还在文件里 —— 四项都核过，所以是真绿而不是编译失败）。
     * 这正是本项目那条规则的实例：**测试全绿 ≠ 它守的东西非空**。
     *
     * ### 有鉴别力的夹具是 `0.567f`
     *
     * `0.567f * 100 = 56.69999694824219` —— 离整数够远，截断给 56、四舍五入给 57。
     * 断的是**绝对值** `"57%"`。`0.30f` / `0.42f` 留着，但它们的身份是**回归网**
     * （防"函数被改成恒返回某个串"），**不是**这条判据的哨兵。别把它们当鉴别力。
     *
     * 变异对照（实测，重跑后）：`roundToInt()` → `toInt()` ⇒ 红集 =
     * `{theWholePercentIsTheNearestNotTheFloor}`，失败消息逐字见下面那句断言消息。
     */
    @Test
    fun theWholePercentIsTheNearestNotTheFloor() {
        assertEquals(
            "0.567f * 100 = 56.69999694824219，截断会少报一格",
            "57%",
            progressLabel(0.567f),
        )
        // 回归网，不是鉴别力：这两个值对"截断 vs 四舍五入"是绿的（积恰好落在整数上）。
        assertEquals("30%", progressLabel(0.30f))
        assertEquals("42%", progressLabel(0.42f))
    }

    /**
     * ★ **只有真读完才显示 100%。**
     *
     * `roundToInt` 会把 `0.995f` 及以上都进到 100，于是没读完的书显示"100%"，
     * 而"读完了"是用户据此做决定的信息（要不要删、要不要接着读）。
     *
     * 变异对照（实测）：删掉 `.coerceAtMost(99)` ⇒ **本条红一格**，失败消息逐字：
     *
     * ```
     * 没读完就不许显示 100% expected:<99%> but was:<100%>
     * ```
     *
     * 反向那一半（`1f` 必须真的是 `"100%"`）同格断言：没有它，把整个函数改成恒返回
     * `"99%"` 也能绿。
     */
    @Test
    fun almostFinishedNeverClaimsOneHundredPercent() {
        assertEquals("没读完就不许显示 100%", "99%", progressLabel(0.995f))
        assertEquals("没读完就不许显示 100%", "99%", progressLabel(0.999f))
        assertEquals("真读完了才是 100%", "100%", progressLabel(1f))
    }

    /** 越界值先夹住：上游算错一次不该在界面上显示 "-3%" 或 "137%"。 */
    @Test
    fun outOfRangeValuesAreClamped() {
        assertEquals("0%", progressLabel(-0.3f))
        assertEquals("100%", progressLabel(1.37f))
    }

    // ---- 进度条与文本必须同源 ----

    /**
     * ★ **进度条的长度由文本上那个整数决定，不是由 `percent` 决定。**
     *
     * 卡片上同时有一条细条和一句百分比，它们说的是同一件事。分开算就会漂移，而最刺眼的漂移
     * 正好在 100% 那个边界：[progressLabel] 把 `< 1f` 一律封顶 99（见
     * [almostFinishedNeverClaimsOneHundredPercent]），若条子直接吃 `percent`，`0.999f` 会画出
     * 一条**满**的条子配一句"99%" —— 一个没有任何报错的自相矛盾。
     *
     * 期望值是**字面量 `0.99f`**，不是 `whole / 100f` —— 两边引用同一个表达式的断言鉴别力为零。
     *
     * 变异对照（实测）：把 `fraction = whole / 100f` 换成 `fraction = clamped` ⇒ 本条红，
     * 失败消息逐字见下面那句断言消息。
     */
    @Test
    fun theBarIsDrivenByTheSameWholeNumberTheLabelShows() {
        val almost = progressDisplay(0.999f)!!
        assertEquals("99%", almost.label)
        assertEquals("条子满了而文本说 99% —— 两者必须同源", 0.99f, almost.fraction, 0f)

        // 另一格：四舍五入那一支上两者也要一致（0.567f ⇒ 57% ⇒ 0.57f，不是 0.567f）。
        val rounded = progressDisplay(0.567f)!!
        assertEquals("57%", rounded.label)
        assertEquals(0.57f, rounded.fraction, 0f)
    }

    /** 真读完了：条子满、文本 100%。 */
    @Test
    fun aFinishedBookHasBothAFullBarAndAHundredPercent() {
        val done = progressDisplay(1f)!!
        assertEquals("100%", done.label)
        assertEquals(1f, done.fraction, 0f)
    }

    /**
     * `null` = 从未记录过进度 ⇒ **整格不画**（条子和文本都没有），与 `0f` 是两件事。
     *
     * 这条与 [neverReadShowsNothingWhileZeroPercentShowsZero] 是同一条性质在
     * [progressDisplay] 上的复述 —— 保留是因为 `LibraryScreen` 现在判的是
     * `progressDisplay(...) != null`，而那条老用例只覆盖 [progressLabel]。
     */
    @Test
    fun aBookThatWasNeverReadHasNoProgressDisplayAtAll() {
        assertNull(progressDisplay(null))
        val atStart = progressDisplay(0f)!!
        assertEquals("0%", atStart.label)
        assertEquals(0f, atStart.fraction, 0f)
    }

    /** 条子的填充比例永远在 `0f..1f`：越界的 `percent` 不该画出一条越界的条子。 */
    @Test
    fun theBarFractionIsAlwaysWithinZeroToOne() {
        assertEquals(0f, progressDisplay(-0.3f)!!.fraction, 0f)
        assertEquals(1f, progressDisplay(1.37f)!!.fraction, 0f)
    }

    // ---- 夹具 ----

    private fun book(
        id: String,
        title: String,
        filePath: String = "/data/files/$id.txt",
        addedAtSourcePath: String? = null,
    ) = BookEntity(
        id = id,
        title = title,
        author = null,
        format = "txt",
        filePath = filePath,
        importedAt = 1L,
        lastReadAt = null,
        addedAtSourcePath = addedAtSourcePath,
    )

    private fun bookItem(id: String, title: String, percent: Float?) =
        LibraryItem.Book(book(id, title), percent)

    private fun failureItem(sourcePath: String, fileName: String) = LibraryItem.Failure(
        ImportFailureEntity(
            sourcePath = sourcePath,
            fileName = fileName,
            reason = "不是支持的格式",
            reasonClass = "UnsupportedBookFormatException",
            failedAt = 10L,
        ),
    )
}
