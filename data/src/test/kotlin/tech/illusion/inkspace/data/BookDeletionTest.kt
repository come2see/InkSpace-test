package tech.illusion.inkspace.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tech.illusion.inkspace.book.Anchor
import java.io.File

/**
 * [BookRepository.delete] 的四件事：**磁盘副本 / 进度行 / 失败行 / `books` 行**。
 *
 * ## 为什么用真文件（[TemporaryFolder]）而不是假文件系统
 *
 * 删除路径上唯一会咬人的分支是"文件在不在、删不删得掉"，而那正是 `java.io.File` 的行为。
 * 假一层文件系统等于把要测的那件事换成一份仿品。DAO 那一侧仍然是假的（见 [FakeBookDao] 的
 * KDoc：冲突策略与 SQL 顺序只在 instrumented 层可测），但**外键级联不在那份免责声明里**
 * —— 它不存在，实测见 [ProgressDao.deleteByBook] 的 KDoc。
 *
 * ## 三格单删变异必须**各红一条**（计划 D1 的硬要求）
 *
 * 所以 `deletingABookRemovesTheRowTheProgressAndTheCopy` 之外，另有三条各只看一件事的用例：
 * [aDeletedBookKeepsNoRow] / [aDeletedBookKeepsNoProgress] / [aDeletedBookKeepsNoCopy]。
 * 那条三合一的用例**对最里层没有鉴别力**（一格破坏会同时打红它的多条断言，看不出是哪一件
 * 漏了）—— 这是本项目实测出的那五条补充里的第一条，所以三个窄用例是必需的，不是冗余。
 */
class BookDeletionTest {

    @get:Rule val temp = TemporaryFolder()

    private val books = FakeBookDao()
    private val failures = FakeImportFailureDao()
    private val progressDao = FakeProgressDao()
    private val progress = ProgressRepository(progressDao)

    /** 生产取值就是 `File::delete`，所以默认不覆盖它。要测"删不掉"那一支时才换。 */
    private var deleter: (File) -> Boolean = { it.delete() }

    private val repo: BookRepository
        get() = BookRepository(
            bookDao = books,
            failureDao = failures,
            titleOrder = Comparator { a, b -> a.compareTo(b) },
            progress = progress,
            deleteFile = { deleter(it) },
        )

    // ── 单删：三格各自一条，见类 KDoc ────────────────────────────────────────────

    @Test
    fun aDeletedBookKeepsNoRow() = runTest {
        seed("a", bytes = 100)
        repo.delete(setOf("a"))
        // 只看这一件事。三合一的那条对最里层没有鉴别力，见类 KDoc。
        assertNull("books 行还在", books.byId("a"))
    }

    @Test
    fun aDeletedBookKeepsNoProgress() = runTest {
        seed("a", bytes = 100)
        progressDao.upsert(ProgressEntity("a", blockIndex = 7, charOffset = 3, percent = 0.5f, updatedAt = 1))
        repo.delete(setOf("a"))
        assertNull("progress 行还在 —— 没有外键级联，必须显式删", progressDao.byBook("a"))
    }

    @Test
    fun aDeletedBookKeepsNoCopy() = runTest {
        val file = seed("a", bytes = 100)
        assertTrue("夹具没建出副本，这条用例本身坏了", file.exists())
        repo.delete(setOf("a"))
        assertFalse("磁盘副本没删 —— 空间永远收不回", file.exists())
    }

    @Test
    fun deletingABookRemovesTheRowTheProgressAndTheCopy() = runTest {
        val file = seed("a", bytes = 4096)
        progressDao.upsert(ProgressEntity("a", 1, 2, 0.25f, 1))
        val report = repo.delete(setOf("a"))
        assertNull(books.byId("a"))
        assertNull(progressDao.byBook("a"))
        assertFalse(file.exists())
        // 绝对值：把 sizeBytes 换成 file.length()（此刻已是 0）或换成常量都会红。
        assertEquals(4096L, report.freedBytes)
        assertEquals(1, report.deletedRows)
        assertEquals(1, report.deletedFiles)
    }

    // ── 「已经不在」vs「删不掉」：两支处置相反 ──────────────────────────────────

    @Test
    fun aBookWhoseCopyIsAlreadyGoneStillLosesItsRow() = runTest {
        val file = seed("a", bytes = 100)
        assertTrue(file.delete()) // 用户自己清了 filesDir，或外部工具删了它
        val report = repo.delete(setOf("a"))
        assertNull("副本不在就不删行 ⇒ 这一行永远删不掉", books.byId("a"))
        assertEquals(listOf(file.name), report.missingFiles)
        // 真的删掉的副本是 0 个，但账面上那一行确实少了 100 —— 见 DeleteReport 的 KDoc。
        assertEquals(0, report.deletedFiles)
        assertEquals(1, report.deletedRows)
    }

    @Test
    fun aCopyThatCannotBeDeletedKeepsItsRowSoTheUserCanRetry() = runTest {
        val file = seed("a", bytes = 100)
        deleter = { false } // 权限 / 被占用
        val report = repo.delete(setOf("a"))
        assertEquals("行被删了 ⇒ 副本成了没有入口的垃圾", seededBook("a"), books.byId("a"))
        assertEquals(listOf(file.name), report.unremovableFiles)
        assertEquals(0, report.deletedRows)
        assertEquals(0L, report.freedBytes)
    }

    @Test
    fun aCopyWhoseDeletionThrowsIsTreatedAsUnremovableNotAsMissing() = runTest {
        seed("a", bytes = 100)
        deleter = { throw SecurityException("boom") }
        val report = repo.delete(setOf("a"))
        assertEquals(0, report.deletedRows)
        assertEquals(emptyList<String>(), report.missingFiles)
        assertEquals(1, report.unremovableFiles.size)
    }

    // ── 批删 ────────────────────────────────────────────────────────────────────

    @Test
    fun deletingOneOfTwoBooksLeavesTheOtherIntact() = runTest {
        val kept = seed("keep", bytes = 11)
        seed("drop", bytes = 22)
        progressDao.upsert(ProgressEntity("keep", blockIndex = 9, charOffset = 41, percent = 0.7f, updatedAt = 5))
        progressDao.upsert(ProgressEntity("drop", blockIndex = 1, charOffset = 1, percent = 0.1f, updatedAt = 5))

        repo.delete(setOf("drop"))

        // ★ 这三条是"一次点击清空书库"的唯一防线。
        assertEquals(seededBook("keep"), books.byId("keep"))
        assertTrue("留下那本的副本被删了", kept.exists())
        val keptProgress = progressDao.byBook("keep")
        // 逐字未变：blockIndex / charOffset 两个分量都钉住绝对值。
        assertEquals(9, keptProgress?.blockIndex)
        assertEquals(41, keptProgress?.charOffset)
    }

    @Test
    fun oneUnremovableCopyDoesNotStopTheRestOfTheBatch() = runTest {
        val one = seed("one", bytes = 10)
        val two = seed("two", bytes = 20)
        val three = seed("three", bytes = 30)
        deleter = { f -> if (f == two) throw SecurityException("boom") else f.delete() }

        val report = repo.delete(linkedSetOf("one", "two", "three"))

        assertFalse("第一本没被删 ⇒ 一个坏文件停掉了整批", one.exists())
        assertFalse("第三本没被删 ⇒ 一个坏文件停掉了整批", three.exists())
        assertNull(books.byId("one"))
        assertNull(books.byId("three"))
        // 第二本记为部分失败：行还在、文件还在。
        assertEquals(seededBook("two"), books.byId("two"))
        assertTrue(two.exists())
        assertEquals(2, report.deletedRows)
        assertEquals(listOf(two.name), report.unremovableFiles)
        assertEquals(10L + 30L, report.freedBytes)
    }

    @Test
    fun deletingNothingTouchesNothing() = runTest {
        val file = seed("a", bytes = 100)
        val report = repo.delete(emptySet())
        assertEquals(DeleteReport(), report)
        assertTrue(file.exists())
        assertEquals(seededBook("a"), books.byId("a"))
    }

    @Test
    fun deletingAnIdThatIsNotInTheLibraryIsANoOpNotACrash() = runTest {
        seed("a", bytes = 100)
        val report = repo.delete(setOf("ghost"))
        assertEquals(DeleteReport(), report)
        assertEquals(seededBook("a"), books.byId("a"))
    }

    // ── 占用统计 ────────────────────────────────────────────────────────────────

    @Test
    fun freedBytesEqualsTheDropInTotalSizeOnDisk() = runTest {
        seed("a", bytes = 1_000)
        seed("b", bytes = 2_500)
        val before = repo.totalSizeOnDisk()
        val report = repo.delete(setOf("b"))
        val after = repo.totalSizeOnDisk()
        assertEquals(3_500L, before)
        assertEquals(1_000L, after)
        assertEquals(before - after, report.freedBytes)
        assertEquals(2_500L, report.freedBytes)
    }

    @Test
    fun freedBytesCountsTheLedgerNotTheDiskWhenTheCopyWasAlreadyGone() = runTest {
        val file = seed("a", bytes = 777)
        assertTrue(file.delete())
        val report = repo.delete(setOf("a"))
        // 磁盘上一个字节都没释放（文件早就不在了），账面上少了 777。
        assertEquals(777L, report.freedBytes)
        assertEquals(0, report.deletedFiles)
        assertEquals(0L, repo.totalSizeOnDisk())
    }

    // ── 失败行 ──────────────────────────────────────────────────────────────────

    @Test
    fun deletingABookAlsoClearsTheImportFailureRowForTheSameSourcePath() = runTest {
        seed("a", bytes = 100, sourcePath = "/sdcard/Download/book.txt")
        failures.upsert(
            ImportFailureEntity(
                sourcePath = "/sdcard/Download/book.txt",
                fileName = "book.txt",
                reason = "坏了",
                reasonClass = "X",
                failedAt = 1,
            ),
        )
        repo.delete(setOf("a"))
        assertEquals(emptyList<ImportFailureEntity>(), failures.all())
    }

    @Test
    fun deletingABookDoesNotClearSomeoneElsesFailureRow() = runTest {
        seed("a", bytes = 100, sourcePath = "/sdcard/Download/mine.txt")
        failures.upsert(
            ImportFailureEntity(
                sourcePath = "/sdcard/Download/other.txt",
                fileName = "other.txt",
                reason = "坏了",
                reasonClass = "X",
                failedAt = 1,
            ),
        )
        repo.delete(setOf("a"))
        assertEquals(listOf("other.txt"), failures.all().map { it.fileName })
    }

    @Test
    fun removingAFailureCardTouchesNoFile() = runTest {
        // 失败项的 sourcePath 指向**用户自己的原文件** —— 移除错误卡不许动它。
        val userFile = temp.newFile("users-own-book.txt").also { it.writeText("x") }
        failures.upsert(
            ImportFailureEntity(
                sourcePath = userFile.absolutePath,
                fileName = userFile.name,
                reason = "坏了",
                reasonClass = "X",
                failedAt = 1,
            ),
        )
        repo.clearFailure(userFile.absolutePath)
        assertEquals(emptyList<ImportFailureEntity>(), failures.all())
        assertTrue("移除错误卡把用户的原文件删了", userFile.exists())
    }

    // ── 那一格待写值 ────────────────────────────────────────────────────────────

    @Test
    fun deletingABookDropsItsPendingProgressSoTheNextFlushWritesNothing() = runTest {
        seed("a", bytes = 100)
        // 模拟"back() 那次 flush 因数据库故障失败 ⇒ 待写值保留"（契约第 4 条）。
        progress.record("a", Anchor(5, 12), 0.4f)

        repo.delete(setOf("a"))
        progress.flush()

        assertNull("进度被写回一本已经不存在的书", progressDao.byBook("a"))
        assertEquals(emptyList<ProgressEntity>(), progressDao.writes)
    }

    @Test
    fun deletingOneBookDoesNotDropAnotherBooksPendingProgress() = runTest {
        seed("reading", bytes = 100)
        seed("deleted", bytes = 100)
        progress.record("reading", Anchor(3, 9), 0.6f)

        repo.delete(setOf("deleted"))
        progress.flush()

        val kept = progressDao.byBook("reading")
        assertEquals(3, kept?.blockIndex)
        assertEquals(9, kept?.charOffset)
    }

    @Test
    fun reimportingADeletedBookStartsFromTheBeginning() = runTest {
        // bookId 是内容哈希 ⇒ 重新导入同一个文件是**同一个 id**。进度行没删干净就会"复活"。
        seed("hash", bytes = 100)
        progressDao.upsert(ProgressEntity("hash", blockIndex = 42, charOffset = 7, percent = 0.9f, updatedAt = 1))
        repo.delete(setOf("hash"))

        // 重新导入
        books.upsert(seededBook("hash"))
        assertNull("重新导入之后进度复活到删除前的位置", progressDao.byBook("hash"))
    }

    // ── 夹具 ────────────────────────────────────────────────────────────────────

    private val seeded = mutableMapOf<String, BookEntity>()

    private fun seededBook(id: String): BookEntity = seeded.getValue(id)

    /** 建一条 `books` 行 + 一个真实副本，副本按生产规则命名（`<bookId>.txt`）。 */
    private suspend fun seed(id: String, bytes: Int, sourcePath: String? = null): File {
        val copy = File(temp.root, "$id.txt")
        copy.writeBytes(ByteArray(bytes))
        val row = BookEntity(
            id = id,
            title = "书 $id",
            author = null,
            format = "txt",
            filePath = copy.absolutePath,
            importedAt = 1,
            lastReadAt = null,
            sizeBytes = bytes.toLong(),
            addedAtSourcePath = sourcePath,
        )
        seeded[id] = row
        books.upsert(row)
        return copy
    }
}
