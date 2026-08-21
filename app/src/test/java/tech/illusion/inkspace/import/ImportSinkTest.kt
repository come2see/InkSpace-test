package tech.illusion.inkspace.import

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.UnsupportedBookFormatException
import tech.illusion.inkspace.source.SourcePath
import tech.illusion.inkspace.ui.library.displayTitle
import java.io.File

/**
 * [ImportSink]：一次 [ImportOutcome] 怎么变成 Room 里的行。
 *
 * 这一层是 Task 13 接线里**唯一**含判定的部分（其余是 composable 的分派，那些归 instrumented）。
 * 每条用例对应 [ImportSink] KDoc 里的一条，见那里的论证。
 */
class ImportSinkTest {

    private val bookDao = FakeBookDao()
    private val failureDao = FakeImportFailureDao()
    private val sink = ImportSink(bookDao, failureDao)

    private val path = SourcePath("downloads", listOf("小说", "三国演义.txt"))

    private fun imported(
        bookId: String = "a".repeat(64),
        title: String = "三国演义",
    ) = ImportOutcome.Imported(
        sourcePath = path,
        fileName = "三国演义.txt",
        bookId = bookId,
        title = title,
        author = null,
        format = BookFormat.TXT,
        destFile = File("/data/data/tech.illusion.inkspace/files/books/$bookId.txt"),
        sizeBytes = 123_456L,
        importedAt = 1_700_000_000_000L,
    )

    private fun failed(reason: Throwable, at: Long = 42L) = ImportOutcome.Failed(
        sourcePath = path,
        fileName = "三国演义.txt",
        reason = reason,
        failedAt = at,
    )

    /**
     * 导进来的书变成**一行**，每个字段都钉绝对值。
     *
     * 为什么逐字段而不是"有一行"：这一步是九个字段的搬运，任何一个搬错都是静默的
     * （最典型的两个：`filePath` 存了源路径而不是副本、`lastReadAt` 填了 `importedAt`）。
     */
    @Test
    fun anImportedBookBecomesOneRowWithTheCopyPathAndNoReadTimestamp() = runTest {
        val outcome = imported()
        sink.record(outcome)

        assertEquals("恰好一行", 1, bookDao.upserts.size)
        val row = bookDao.upserts.single()
        assertEquals("主键是副本的内容哈希", outcome.bookId, row.id)
        assertEquals("书名来自 parseMeta（源文件名）", "三国演义", row.title)
        assertNull(row.author)
        assertEquals("format 存小写规范名", "txt", row.format)
        assertEquals(
            "filePath 必须是**副本**的绝对路径，不是源路径",
            outcome.destFile.absolutePath,
            row.filePath,
        )
        assertEquals(outcome.importedAt, row.importedAt)
        // ★ 刚导进来的书没读过。填 importedAt 会让它在"最近阅读"档冒充读过的书排到最前。
        assertNull("lastReadAt 必须是 null", row.lastReadAt)
        assertEquals("sizeBytes 取 copyTo 的实际写入字节数", 123_456L, row.sizeBytes)
        assertNull("TXT 无封面", row.coverPath)
        assertEquals("downloads://小说/三国演义.txt", row.addedAtSourcePath)
    }

    /**
     * ★ **`reasonClass` 是异常类的逐字简名，不是那三处夹具里的 `"UnsupportedFormat"`。**
     *
     * `reasonClass` 是"给统计与重试策略用（不上屏）"的字段，也就是**会被代码比较**的值。
     * `:data` 的三处夹具（`BookRepositoryTest` / `LibraryQueriesRoundTripTest` /
     * `MigrationV1ToV2Test`）里写的是 `"UnsupportedFormat"` —— 那不是任何异常类的真名。
     * 照夹具拼，重试策略就会去比一个**永远匹配不上**的值，而且没有任何东西会让它变红。
     *
     * 所以这条同时断**正确取值**与**那个假名不出现**：只断前者的话，
     * 有人把口径改成"去掉 Exception 后缀"之类还是能编出一个看起来合理的值。
     */
    @Test
    fun theRecordedReasonClassIsTheVerbatimExceptionSimpleNameNotTheFixtureString() = runTest {
        sink.record(failed(UnsupportedBookFormatException("三国演义.txt")))

        val row = failureDao.all().single()
        assertEquals("UnsupportedBookFormatException", row.reasonClass)
        assertNotEquals(
            "\"UnsupportedFormat\" 是 :data 三处夹具里的字符串，不是任何异常类的真名",
            "UnsupportedFormat",
            row.reasonClass,
        )
    }

    /** 上屏的是 `reason`（面向用户的中文），`reasonClass` 只进那个不上屏的字段。 */
    @Test
    fun theFailureRowCarriesTheUserFacingMessageSeparatelyFromTheClassName() = runTest {
        val cause = UnsupportedBookFormatException("三国演义.txt")
        sink.record(failed(cause, at = 99L))

        val row = failureDao.all().single()
        assertEquals("downloads://小说/三国演义.txt", row.sourcePath)
        assertEquals("三国演义.txt", row.fileName)
        assertEquals(cause.message, row.reason)
        assertTrue("reason 是给人读的中文，不该是类名", row.reason != row.reasonClass)
        assertEquals(99L, row.failedAt)
        assertTrue("失败项不进 books", bookDao.upserts.isEmpty())
    }

    /**
     * [ImportOutcome.Skipped] **一个字都不写**。
     *
     * 写进 `books` 会撞主键；写进 `import_failures` 会让"这本已经有了"变成一张要用户动手的
     * 错误卡 —— 而用户什么也不需要做。
     */
    @Test
    fun aSkippedFileWritesNothingAtAll() = runTest {
        sink.record(ImportOutcome.Skipped(path, "三国演义.txt", bookId = "b".repeat(64)))
        // 预判去重那一支（bookId 为 null）也一样。
        sink.record(ImportOutcome.Skipped(path, "三国演义.txt", bookId = null))

        assertTrue("不许写 books", bookDao.upserts.isEmpty())
        assertTrue("不许写 import_failures", failureDao.all().isEmpty())
        assertTrue("也不许去删别人的行", failureDao.deletes.isEmpty())
    }

    /**
     * ★ 同一个源路径先失败、后成功 ⇒ 那张错误卡必须消失。
     *
     * 不清的话，书库页上会同时出现"这本书"与"它导入失败了"，自相矛盾。
     *
     * ⚠️ 断言钉的是 **`deletes` 里有没有这一步**，不是"表里还剩什么" ——
     * 后者对"删除根本没被调用"零鉴别力：`upsert` 前那一行本来就可能不存在
     * （见 [theSuccessPathAlwaysClearsTheFailureRowEvenWhenThereWasNone]）。
     */
    @Test
    fun reimportingSuccessfullyClearsTheStaleFailureCard() = runTest {
        sink.record(failed(UnsupportedBookFormatException("三国演义.txt")))
        assertEquals("前置条件：错误卡在", 1, failureDao.all().size)

        sink.record(imported())

        assertTrue("成功之后那张错误卡不许还在", failureDao.all().isEmpty())
        assertEquals(listOf("downloads://小说/三国演义.txt"), failureDao.deletes)
    }

    /**
     * 从来没失败过时也照样发那次删除 —— 也就是说清理**不是**条件分支。
     *
     * 这条与上一条是一对：上一条证明"删了"，本条证明那次删除**无条件**发生。
     * 若写成 `if (failureDao.all().any { … }) delete(...)`，就多了一次读、一个可能读到旧值的
     * 窗口，而收益是零。
     */
    @Test
    fun theSuccessPathAlwaysClearsTheFailureRowEvenWhenThereWasNone() = runTest {
        sink.record(imported())
        assertEquals(listOf("downloads://小说/三国演义.txt"), failureDao.deletes)
    }

    /**
     * ★ 落库用的那个 key 必须让**文件名留在最后一段**，否则 `displayTitle` 的兜底会退化成
     * 整条路径。
     *
     * `displayTitle` 的兜底是 `substringAfterLast('/')` → `substringBeforeLast('.')`，
     * 而 `addedAtSourcePath` 正是它唯一的兜底来源（`filePath` 那一档**刻意不存在**，
     * 它就是哈希名本身）。所以编码换成 `|` 或 `#` 之类，书名兜底就会变成
     * "downloads://小说/三国演义"这种东西 —— 一个只在"书名恰好是空的"时才触发的静默缺陷。
     *
     * 断言写的是**绝对**的兜底结果，不是"包含文件名"。
     */
    @Test
    fun theSourcePathKeyKeepsTheFileNameLastSoDisplayTitleCanFallBackToIt() = runTest {
        // 书名为空串是可达的（`.txt` 这种文件名的 nameWithoutExtension 就是空串）。
        sink.record(imported(title = "   "))

        val row = bookDao.upserts.single()
        assertEquals("三国演义", displayTitle(row))
    }
}
