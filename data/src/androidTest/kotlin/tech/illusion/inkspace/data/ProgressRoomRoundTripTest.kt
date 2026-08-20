package tech.illusion.inkspace.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test

/**
 * 进度行在**真实 Room/SQLite** 上的往返。
 *
 * 纯 JVM 的假 DAO 测不到这一层：`@Entity` 到列的映射、Float/Int/Long 的类型转换、
 * `@PrimaryKey` 的 REPLACE 冲突策略、KSP 生成的 `_Impl` 是否与 `@Database` 声明自洽，
 * 都只在真实运行时暴露。而 M1 的验收标准"退出重进位置不丢"正好压在这一层上。
 */
class ProgressRoomRoundTripTest {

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

    /** 两个分量原样回来，不是"看着差不多"。 */
    @Test
    fun progressRowRoundTripsThroughRealRoom() = runBlocking {
        val dao = db.progressDao()
        dao.upsert(
            ProgressEntity(
                bookId = "hash-abc",
                blockIndex = 137,
                charOffset = 42,
                percent = 0.375f,
                updatedAt = 1_700_000_000_123L,
            ),
        )

        val row = dao.byBook("hash-abc")
        assertNotNull("进度行没读回来", row)
        row!!
        assertEquals(137, row.blockIndex)
        assertEquals(42, row.charOffset)
        assertEquals(0.375f, row.percent, 0f)
        assertEquals(1_700_000_000_123L, row.updatedAt)
    }

    /**
     * `@PrimaryKey(bookId)` + `OnConflictStrategy.REPLACE`：同一本书反复存进度必须**覆盖**
     * 而不是堆行，也不能抛 UNIQUE 约束错误。一次阅读会话里 flush 会跑很多次，这条不成立
     * 就是"读一本书攒出几百行进度"或"第二次 flush 直接崩"。
     */
    @Test
    fun repeatedUpsertsReplaceTheSameRowInsteadOfAccumulating() = runBlocking {
        val dao = db.progressDao()
        dao.upsert(ProgressEntity("hash-abc", 1, 0, 0.01f, 1L))
        dao.upsert(ProgressEntity("hash-abc", 2, 5, 0.02f, 2L))
        dao.upsert(ProgressEntity("hash-abc", 3, 9, 0.03f, 3L))
        dao.upsert(ProgressEntity("hash-xyz", 8, 8, 0.5f, 4L))

        val row = dao.byBook("hash-abc")!!
        assertEquals(3, row.blockIndex)
        assertEquals(9, row.charOffset)
        assertEquals(2, countRows("progress"))
    }

    /**
     * M1 的验收路径本身：`record` → `flush` → （重开 App 相当于新建仓库）→ `load`
     * 拿回**完全相等的 Anchor**。
     */
    @Test
    fun recordThenFlushThenLoadFromAFreshRepositoryReturnsTheSameAnchor() = runBlocking {
        val anchor = tech.illusion.inkspace.book.Anchor(137, 42)

        ProgressRepository(db.progressDao()).apply {
            record("hash-abc", anchor, 0.375f)
            flush()
        }

        // 新仓库实例 = 进程重启后的状态：内存里的 pending 已不存在，只能靠数据库。
        assertEquals(anchor, ProgressRepository(db.progressDao()).load("hash-abc"))
    }

    /** books 表也在同一个 schema 里，一起验一次，确认 @Database 的 entities 都建成了。 */
    @Test
    fun bookRowRoundTripsThroughRealRoom() = runBlocking {
        val dao = db.bookDao()
        dao.upsert(
            BookEntity(
                id = "hash-abc",
                title = "围城",
                author = null,
                format = "txt",
                filePath = "/sdcard/Books/weicheng.txt",
                importedAt = 10L,
                lastReadAt = null,
            ),
        )

        val row = dao.byId("hash-abc")!!
        assertEquals("围城", row.title)
        assertEquals(null, row.author)
        assertEquals(null, row.lastReadAt)
        assertEquals(listOf("hash-abc"), dao.all().map { it.id })
    }

    /**
     * `all()` 的 `ORDER BY lastReadAt DESC, importedAt DESC` 的**实际**排序。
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

    private fun book(id: String, importedAt: Long, lastReadAt: Long?) = BookEntity(
        id = id,
        title = id,
        author = null,
        format = "txt",
        filePath = "/sdcard/Books/$id.txt",
        importedAt = importedAt,
        lastReadAt = lastReadAt,
    )

    private fun countRows(table: String): Int =
        db.query("SELECT COUNT(*) FROM $table", null).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }
}
