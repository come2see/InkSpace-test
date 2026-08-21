package tech.illusion.inkspace.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import tech.illusion.inkspace.book.Anchor

/**
 * 书库查询在**真实 Room/SQLite** 上的行为。
 *
 * 纯 JVM 的假 DAO 测不到这一层（`persistence-and-build.md` §1.8 逐字）：`@Entity` 到列的
 * 映射、Float/Int/Long 的类型转换、`@PrimaryKey` 的 REPLACE 冲突策略、KSP 生成的 `_Impl`
 * 是否与 `@Database` 声明自洽，**都只在真实运行时暴露**。本文件还额外压着两件只有真 SQL
 * 才有的事：`ORDER BY` 里 `NULL` 的位置、`LIKE` 的 ASCII-only 大小写边界。
 *
 * ⚠️ 第三件事（`SUM` 对空表返回 `NULL`）**本文件并没有真的压住** —— 实测见
 * [totalSizeOnDiskSumsEveryBook]。别把它算进覆盖面里。
 */
class LibraryQueriesRoundTripTest {

    private lateinit var db: InkSpaceDatabase

    @Before
    fun setUp() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, InkSpaceDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    /**
     * `all()` 的 `ORDER BY lastReadAt DESC, importedAt DESC` 的**实际**排序。
     *
     * ⚠️ **这条用例是从 `ProgressRoomRoundTripTest` 原样迁移过来的，没有重写。** 连它的
     * 夹具取值一起搬 —— 那个取值是承重的，见下面第二段。
     *
     * 单行的往返用例证明不了排序对不对——把整条 ORDER BY 换成 `importedAt ASC` 它照样全绿。
     * 书架（Task 11）依赖的是这里钉住的三件事：
     *
     * 1. 读过的书排在没读过的书前面 —— 即 SQLite 的 `DESC` 把 `NULL` 放在**最后**；
     * 2. 读过的书之间按 `lastReadAt` 倒序；
     * 3. 没读过的书之间按 `importedAt` 倒序（第二排序键真的生效）。
     *
     * 取值刻意让**读过的两本反而拥有最大的 `importedAt`**，这样任何只靠 `importedAt` 的排序
     * （无论升降）都会从**第 0 位**就出错，而不是只错在末尾两位——否则这条用例的鉴别余量薄到
     * 一个错排序也能蒙对开头。插入顺序也刻意让 `never-read-old` 先进表，使"丢掉第二排序键"
     * 时的并列不会碰巧按期望顺序出来。
     *
     * ⚠️ **一处如实标注的鉴别力缺口，照原样保留**（§1.7）：变异"丢掉第二排序键"只能影响
     * **并列组内部**，而并列顺序在 SQL 里是**未指定**的。实测 SQLite 按插入/rowid 顺序给出
     * `[never-read-old, never-read-new]` 于是转红 —— 这是"实测如此"，**不是标准保证**，
     * 换 SQLite 版本或加索引可能不再红。
     */
    @Test
    fun allBooksOrderReadFirstThenNewestImportWithNullsLast() = runBlocking {
        val dao = db.bookDao()
        dao.upsert(book(id = "never-read-old", importedAt = 100L, lastReadAt = null))
        dao.upsert(book(id = "read-recently", importedAt = 300L, lastReadAt = 5_000L))
        dao.upsert(book(id = "never-read-new", importedAt = 200L, lastReadAt = null))
        dao.upsert(book(id = "read-long-ago", importedAt = 400L, lastReadAt = 999L))

        assertEquals(
            listOf("read-recently", "read-long-ago", "never-read-new", "never-read-old"),
            dao.all().map { it.id },
        )
    }

    /**
     * ★ **DAO 不做书名排序**，书名排序是应用侧的事。
     *
     * 裁决与理由（两个 SQL 候选都被否）：`COLLATE NOCASE` 只对 **ASCII** 生效（中文书名之间
     * 等于没排），`COLLATE LOCALIZED` 是 **Android 特有**、纯 JVM 侧根本不存在这个 collation
     * 且随 locale 变 —— 两者都违反 Task 6 的双平台规则。
     *
     * 所以 [BookDao.libraryUnordered] **没有 `ORDER BY`**，返回 SQLite 自己的顺序。
     * 夹具刻意让 rowid 顺序与任何**字典序**都不同：按 `Zebra, apple, Mango` 插入。
     * 断言的是 rowid 顺序的**绝对**列表；一旦有人往这条查询里加
     * `ORDER BY title COLLATE …`，顺序就会变成 `Mango, Zebra, apple`（NOCASE）
     * 或 `apple, Mango, Zebra`（LOCALIZED），两者都对不上。
     */
    @Test
    fun booksSortedByTitleUsesTheAppSideComparatorNotSqlCollate() = runBlocking {
        val dao = db.bookDao()
        dao.upsert(book(id = "b1", title = "Zebra", importedAt = 100L, lastReadAt = null))
        dao.upsert(book(id = "b2", title = "apple", importedAt = 200L, lastReadAt = null))
        dao.upsert(book(id = "b3", title = "Mango", importedAt = 300L, lastReadAt = null))

        assertEquals(
            listOf("Zebra", "apple", "Mango"),
            dao.libraryUnordered().first().map { it.book.title },
        )
    }

    /**
     * ★ 三档排序**各给出自己的顺序**，三条都断完整有序 id 列表。
     *
     * 夹具让"最近阅读"与"导入时间"两档的期望顺序**完全相反**，所以把两个 `ORDER BY` 写反
     * 会让两条断言同时从第 0 位就错。
     */
    @Test
    fun sortByImportedAtAndByLastReadAtEachReturnTheirOwnOrder() = runBlocking {
        val dao = db.bookDao()
        dao.upsert(book(id = "read-recently", importedAt = 100L, lastReadAt = 5_000L))
        dao.upsert(book(id = "never-read", importedAt = 300L, lastReadAt = null))
        dao.upsert(book(id = "read-long-ago", importedAt = 200L, lastReadAt = 999L))

        assertEquals(
            "最近阅读档",
            listOf("read-recently", "read-long-ago", "never-read"),
            dao.libraryByRecentlyRead().first().map { it.book.id },
        )
        assertEquals(
            "导入时间档",
            listOf("never-read", "read-long-ago", "read-recently"),
            dao.libraryByImportedAt().first().map { it.book.id },
        )
        // 书名档：SQL 不排（rowid 顺序），排序在应用侧。
        assertEquals(
            "书名档（DAO 侧不排序）",
            listOf("read-recently", "never-read", "read-long-ago"),
            dao.libraryUnordered().first().map { it.book.id },
        )
    }

    /** `LIKE '%' || :q || '%'` 同时命中书名与作者，且对 ASCII 大小写不敏感。 */
    @Test
    fun searchMatchesTitleAndAuthorCaseInsensitivelyForAscii() = runBlocking {
        val dao = db.bookDao()
        dao.upsert(book(id = "b1", title = "围城", author = "钱钟书", importedAt = 100L))
        dao.upsert(book(id = "b2", title = "Moby Dick", author = "Melville", importedAt = 200L))
        dao.upsert(book(id = "b3", title = "无关的书", author = null, importedAt = 300L))

        assertEquals(listOf("b1"), dao.searchLibrary("钱钟").first().map { it.book.id })
        assertEquals(listOf("b1"), dao.searchLibrary("围").first().map { it.book.id })
        // ASCII 大小写不敏感：查询串大写、库里是混合大小写，命中书名与作者各一次。
        assertEquals(listOf("b2"), dao.searchLibrary("MOBY").first().map { it.book.id })
        assertEquals(listOf("b2"), dao.searchLibrary("melVILLE").first().map { it.book.id })
        assertEquals(emptyList<String>(), dao.searchLibrary("zzz").first().map { it.book.id })
    }

    /**
     * ⚠️ **KNOWN LIMITATION —— 这条用例钉的是"现状"，不是"期望"。**
     *
     * SQLite 的 `LIKE` 只对 **ASCII** 做大小写折叠，**不做**重音归一。所以书库里搜
     * `"cafe"` **命中不到** `"café"`，反向也不通。用户可见，如实钉住。
     *
     * **不要**为了让这条变绿而在 DAO 里加一个自制的归一化函数：spec §5 末要求的
     * "全半角 / 大小写 / 繁简归一"是**书内搜索**（M5）的事，届时会有一份统一实现；
     * 现在加一份等于将来有两份，且两份必然漂移。书库搜书不做归一化。
     */
    @Test
    fun searchDoesNotNormalizeLatinAccents_KNOWN_LIMITATION() = runBlocking {
        val dao = db.bookDao()
        dao.upsert(book(id = "b1", title = "Café Society", importedAt = 100L))

        assertEquals(
            "现状：不做重音归一，'cafe' 搜不到 'Café'",
            emptyList<String>(),
            dao.searchLibrary("cafe").first().map { it.book.id },
        )
        // 阳性对照：同一条查询在**带重音**的搜索串上确实能命中，
        // 所以上面那个空结果不是"查询根本不工作"。
        assertEquals(listOf("b1"), dao.searchLibrary("café").first().map { it.book.id })
    }

    /**
     * `@PrimaryKey(id)` + `OnConflictStrategy.REPLACE`：重复导入同一本书（内容哈希相同）
     * 必须**覆盖**而不是抛 UNIQUE 约束错误。
     *
     * `bookId = contentHash`，所以"用户把同一个文件导入两次"、"同一本书在两个目录里各有一份"
     * 都会命中同一个 id —— 这是**常态路径**，不是边角。ABORT 会让第二次导入直接崩。
     */
    @Test
    fun upsertingTheSameBookIdTwiceReplacesInsteadOfThrowing() = runBlocking {
        val dao = db.bookDao()
        dao.upsert(book(id = "hash-abc", title = "旧标题", importedAt = 100L, sizeBytes = 111L))
        dao.upsert(book(id = "hash-abc", title = "新标题", importedAt = 200L, sizeBytes = 222L))

        val row = dao.byId("hash-abc")!!
        assertEquals("新标题", row.title)
        assertEquals(222L, row.sizeBytes)
        assertEquals(1, countRows("books"))
    }

    /**
     * `import_failures` 以 `sourcePath` 为主键：同一个源路径失败两次 ⇒ 表里**恰 1 行**，
     * 且 `failedAt` 是**后一次**。
     *
     * 反面（两个不同目录下的同名文件）也断一次：那是两行，互不干扰 —— 这正是不用 `fileName`
     * 当主键的原因。
     */
    @Test
    fun importFailuresAreKeyedBySourcePathAndReplaceOnRetry() = runBlocking {
        val dao = db.importFailureDao()
        dao.upsert(failure("/sdcard/A/x.epub", "x.epub", reason = "第一次", failedAt = 100L))
        dao.upsert(failure("/sdcard/A/x.epub", "x.epub", reason = "重试后仍失败", failedAt = 200L))

        assertEquals(1, countRows("import_failures"))
        assertEquals("重试后仍失败", dao.all().single().reason)
        assertEquals(200L, dao.all().single().failedAt)

        // 不同目录下的同名文件 = 两行。
        dao.upsert(failure("/sdcard/B/x.epub", "x.epub", reason = "另一份", failedAt = 300L))
        assertEquals(2, countRows("import_failures"))
        assertEquals(
            listOf("/sdcard/B/x.epub", "/sdcard/A/x.epub"),
            dao.all().map { it.sourcePath },
        )
    }

    /**
     * `SELECT IFNULL(SUM(sizeBytes), 0)`：空表 0，三本书是三者之**和**（绝对值）。
     *
     * ### ⚠️ 两条断言的鉴别力**不一样**，实测如此，别把它们当同一格
     *
     * - **三本书那条有鉴别力**：把 `SUM` 换成 `MAX` 就红（`expected:<1050610> but
     *   was:<1048576>`）。
     * - **空表那条在当前返回类型下没有鉴别力**：去掉 `IFNULL` 之后 instrumented **全绿**。
     *   原因是返回类型非空 `Long` ⇒ 生成码是 `_cursor.getLong(0)`，**无 null 检查**，
     *   而 `Cursor.getLong()` 对 NULL 列返回 0。详见 [BookDao.totalSizeOnDisk] 的 KDoc。
     *   这条断言**保留**，但它守的是"将来有人把返回类型改成 `Long?`"，不是守 SQL。
     *
     * 计划把"忘了 IFNULL ⇒ 空表那条红"写成 SQL 层最容易漏的一格 —— 那个预判**已被证伪**。
     */
    @Test
    fun totalSizeOnDiskSumsEveryBook() = runBlocking {
        val dao = db.bookDao()
        assertEquals("空表必须是 0 而不是 null", 0L, dao.totalSizeOnDisk())

        dao.upsert(book(id = "b1", importedAt = 100L, sizeBytes = 1_048_576L))
        dao.upsert(book(id = "b2", importedAt = 200L, sizeBytes = 2_000L))
        dao.upsert(book(id = "b3", importedAt = 300L, sizeBytes = 34L))

        assertEquals(1_050_610L, dao.totalSizeOnDisk())
    }

    /**
     * ★★ **这是本文件最值得一读的一条。** 书库的进度必须是 `Flow`，一次性读会显示
     * **上一个 flush 周期**的旧百分比。
     *
     * `AppNavigator.back()` 的实现顺序是**先清状态、后 flush**（KDoc 逐字："清状态是同步的，
     * 用户点'书架'立刻就走；flush 在 `gate` 内继续"）。⇒ 书库页在清状态那一刻就重组了，
     * 而那一本的 flush **还没落盘**。flush 周期是 10 秒，所以症状是"读了 5 分钟退回书库，
     * 进度环显示 5 分钟前的位置"，**看起来像进度没保存** —— 与 M1 验收标准正相反。
     *
     * 本用例把那个时序**逐字复现**：
     * 1. 旧值 0.30 已落盘；开始收集，第一次发射必须是 0.30；
     * 2. `record(0.42)` 但**不 flush** —— 这就是 `back()` 清状态的那一刻。Flow 必须仍是
     *    0.30（若这里变成 0.42，说明有人从内存待写值读，那是另一个 bug）；
     * 3. `flush()` 落盘 ⇒ Flow **必须再发一次**，且是 0.42。
     *
     * 断言写的是**绝对值列表** `[0.30, 0.42]`，不是"第二个比第一个大"——只钉相对关系零鉴别力。
     *
     * 机制（已在生成码里核实，不是推测）：`BookDao_Impl` 里这条查询编译成
     * `CoroutinesRoom.createFlow(__db, false, new String[] {"books", "progress"}, …)`
     * —— 观察表**含 `progress`**，所以 `progressDao().upsert` 落盘会触发重发。
     *
     * **不要**改 `back()` 的顺序去凑这个：那个顺序有自己的哨兵
     * （`leavingTheReaderThenOpeningAnotherBookFlushesFirst`）。
     */
    @Test
    fun theProgressPercentReadByTheLibraryIsAFlowSoItUpdatesAfterTheFlushLands() = runBlocking {
        db.bookDao().upsert(book(id = "solo", importedAt = 100L, lastReadAt = 5_000L))
        val progress = ProgressRepository(db.progressDao())
        progress.record("solo", Anchor(3, 0), 0.30f)
        progress.flush()

        // titleOrder 没有默认值（Task 12 删掉了：有默认值意味着接线时漏掉它不会编译失败）。
        // 本用例走 RECENTLY_READ 档，**根本不该**咨询这个比较器 —— 所以给一个会炸的绊线，
        // 而不是一个 no-op：写成 `Comparator { _, _ -> 0 }` 的话，哪天有人把这条用例改到
        // TITLE 档、顺序全乱，它照样全绿。生产取值是 :app 的 LibraryTitleOrder
        // （:data 不认识 :app，所以这里不能直接用它 —— 那正是"应用侧注入"的意思）。
        val repo = BookRepository(
            db.bookDao(),
            db.importFailureDao(),
            titleOrder = Comparator { _, _ -> error("本用例不走书名排序档") },
        )
        val seen = mutableListOf<Float?>()
        val job = launch(Dispatchers.IO) {
            repo.library().collect { items ->
                seen += (items.single() as LibraryItem.Book).percent
            }
        }
        try {
            awaitSize(seen, 1)
            assertEquals("第一次发射应是已落盘的旧值", listOf(0.30f), seen.toList())

            // 2. record 但不 flush —— AppNavigator.back() 清状态的那一刻。
            progress.record("solo", Anchor(9, 7), 0.42f)
            delay(SETTLE_MS)
            assertEquals(
                "record 未 flush 就改变了发射，说明读的是内存待写值而不是库里的行",
                listOf(0.30f),
                seen.toList(),
            )

            // 3. flush 落盘 ⇒ 必须再发一次新值。
            progress.flush()
            awaitSize(seen, 2)
            assertEquals(listOf(0.30f, 0.42f), seen.toList())
        } finally {
            job.cancel()
        }
    }

    /** 从未 flush 过的书，`percent` 是 `null`（不画进度环），不是被 `IFNULL` 压成的 0f。 */
    @Test
    fun aBookWithNoProgressRowComesBackWithNullPercent() = runBlocking {
        db.bookDao().upsert(book(id = "solo", importedAt = 100L, lastReadAt = null))
        assertNull(db.bookDao().libraryByRecentlyRead().first().single().percent)
    }

    // ---- 夹具 ----

    private suspend fun awaitSize(seen: List<*>, n: Int) = withTimeout(AWAIT_MS) {
        while (seen.size < n) delay(20)
    }

    private fun book(
        id: String,
        importedAt: Long,
        title: String = id,
        author: String? = null,
        lastReadAt: Long? = null,
        sizeBytes: Long = 0L,
    ) = BookEntity(
        id = id,
        title = title,
        author = author,
        format = "txt",
        filePath = "/sdcard/Books/$id.txt",
        importedAt = importedAt,
        lastReadAt = lastReadAt,
        sizeBytes = sizeBytes,
    )

    private fun failure(sourcePath: String, fileName: String, reason: String, failedAt: Long) =
        ImportFailureEntity(
            sourcePath = sourcePath,
            fileName = fileName,
            reason = reason,
            reasonClass = "UnsupportedFormat",
            failedAt = failedAt,
        )

    private fun countRows(table: String): Int =
        db.query("SELECT COUNT(*) FROM $table", null).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }

    private companion object {
        /** 等"不该发生的事"确实没发生，要给足时间；短了这条断言会变成假绿。 */
        const val SETTLE_MS = 600L
        const val AWAIT_MS = 5_000L
    }
}
