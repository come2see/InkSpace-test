package tech.illusion.inkspace.source

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * [LocalFileSource] 的纯 JVM 用例（`TemporaryFolder` 驱动，不需要设备）。
 *
 * ★ 期望值口径（`verification-methodology.md` §2 第 7 条）：凡是能写绝对值的地方都写绝对值。
 * [copyToWritesEveryByteAndReturnsTheCount] 的哈希由**外部工具**算出
 * （`python3 -c "import hashlib; print(hashlib.sha256(b'InkSpace'*25000).hexdigest())"`），
 * **不是**"跑一遍看输出再写回去"——后者对"实现改坏了"零鉴别力。
 * 顺带的交叉验证：这个值与 `app/.../ContentHashTest` 里同一份 200000 字节载荷记下的值逐位相同，
 * 所以"我这次 python 调用是对的"本身也有独立佐证。
 */
class LocalFileSourceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private companion object {
        const val ROOT = "testRoot"

        /**
         * 本任务用的显式排序：目录在前，同组内按**名字的码位序**。
         *
         * 判据本体不在这里也不在 `:source` —— 那是 M2 Task 6 的产出，且按 Task 6 的裁决 B
         * 落在 `:book-core`（好让共享源集 `crossPlatformTest` 两侧都能编译它）。
         * ⚠️ 所以本文件的 [listReturnsDirectoriesBeforeFilesAndBothSorted] 钉的是
         * **"注入的 Comparator 被用上了"**，**不是**"排序判据对不对"。后者的双平台向量
         * （V-CASE / V-TURKISH / V-CJK …）是 Task 6 的。本用例的四个名字
         * （A.txt / b.txt / Mdir / zdir）在"码位序"与"lowercase 后码位序"下**结果相同**，
         * 因此它对那两种判据之间的差别**没有鉴别力**——这是分工，不是遗漏。
         */
        val TEST_ORDER: Comparator<SourceEntry> =
            compareBy({ !it.isDirectory }, { it.name })

        /** 200000 字节 = 3 次满 64KiB + 1 次 3392 字节短读，专钉缓冲区复用。 */
        const val PAYLOAD_UNIT = "InkSpace"
        const val PAYLOAD_REPEATS = 25_000
        const val PAYLOAD_BYTES = 200_000L
        const val PAYLOAD_SHA256 =
            "29f14957980e57a6528bdf1d89d2136874ff5780b7bd62c0622c4005cfa46f37"
    }

    private fun source(
        openStream: ((File) -> InputStream)? = null,
        order: Comparator<SourceEntry> = TEST_ORDER,
    ): LocalFileSource = if (openStream == null) {
        LocalFileSource(roots = mapOf(ROOT to tmp.root), order = order)
    } else {
        LocalFileSource(roots = mapOf(ROOT to tmp.root), order = order, openStream = openStream)
    }

    private fun rootPath() = SourcePath(ROOT)

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------------- list

    /** L1：目录在前 + 各组内有序。断言**完整有序列表**，不是"包含某几项"。 */
    @Test
    fun listReturnsDirectoriesBeforeFilesAndBothSorted() = runTest {
        tmp.newFile("b.txt")
        tmp.newFile("A.txt")
        tmp.newFolder("zdir")
        tmp.newFolder("Mdir")

        val names = source().list(rootPath()).map { it.name }

        assertEquals(
            "目录必须整体排在文件前面，同组内按注入的 Comparator（此处为码位序）",
            listOf("Mdir", "zdir", "A.txt", "b.txt"),
            names,
        )
    }

    /** L2：隐藏项不出现。长度与内容都断绝对值，否则"多列了一项"可能溜过去。 */
    @Test
    fun hiddenEntriesAreExcluded() = runTest {
        tmp.newFile("visible.txt")
        tmp.newFile(".nomedia")
        tmp.newFolder(".hidden")

        val entries = source().list(rootPath())

        assertEquals("隐藏项被过滤后应当只剩一项", 1, entries.size)
        assertEquals(listOf("visible.txt"), entries.map { it.name })
    }

    /** L3：`listFiles()` 返回 null（目录不存在 / 不是目录）时给空列表，不抛异常。 */
    @Test
    fun listOfANonExistentDirectoryIsEmptyNotAnException() = runTest {
        val fs = source()

        assertEquals(
            "不存在的目录是一个空目录，不是错误状态（浏览期间被删掉很正常）",
            emptyList<SourceEntry>(),
            fs.list(rootPath().child("nope")),
        )

        tmp.newFile("aFile.txt")
        assertEquals(
            "把一个文件当目录列，同样给空列表——listFiles() 对这两种情形都返回 null",
            emptyList<SourceEntry>(),
            fs.list(rootPath().child("aFile.txt")),
        )
    }

    /** [SourceEntry] 的字段是真实值，不是占位。 */
    @Test
    fun listReportsSizeAndDirectoryFlagPerEntry() = runTest {
        tmp.newFile("payload.txt").writeText("0123456789")
        tmp.newFolder("dir")

        val byName = source().list(rootPath()).associateBy { it.name }

        assertEquals(10L, byName.getValue("payload.txt").sizeBytes)
        assertFalse(byName.getValue("payload.txt").isDirectory)
        assertEquals("目录的 sizeBytes 固定 0（File.length() 对目录无意义）", 0L, byName.getValue("dir").sizeBytes)
        assertTrue(byName.getValue("dir").isDirectory)
        assertEquals(
            "每一项自带自己的 SourcePath，调用方不该再拼一次",
            SourcePath(ROOT, listOf("payload.txt")),
            byName.getValue("payload.txt").path,
        )
    }

    // ---------------------------------------------------------------- copyTo

    /**
     * L4：每一个字节都写出去，返回值是字节数。
     *
     * 变异形状：`output.write(buf, 0, read)` → `output.write(buf)`。缓冲区是复用的，
     * 最后那次短读会把上一轮残留的 62144 字节一起写出去 ⇒ 目标变成 262144 字节、哈希变成
     * `2aa6a483a6f859d2f70ebe74b356de64335c6070c24338f70bbe1e1f2a619076`。
     * 注意**返回值 `written` 依然是 200000**（它累加的是 `read`），所以
     * "只钉返回值 == 源文件长度"这种相对断言**抓不到**它 —— 必须同时钉外部算出的哈希。
     */
    @Test
    fun copyToWritesEveryByteAndReturnsTheCount() = runTest {
        val src = tmp.newFile("big.txt")
        src.writeBytes(PAYLOAD_UNIT.repeat(PAYLOAD_REPEATS).toByteArray())
        val dest = File(tmp.newFolder("dst"), "copied.txt")

        val written = source().copyTo(rootPath().child("big.txt"), dest)

        assertEquals("返回值必须是实际写入的字节数", PAYLOAD_BYTES, written)
        assertEquals("目标文件长度", PAYLOAD_BYTES, dest.length())
        assertEquals(
            "目标文件的 SHA-256 必须逐位吻合外部（python3 hashlib）算出的值",
            PAYLOAD_SHA256,
            sha256(dest),
        )
    }

    /** L5：覆盖，不是追加。旧文件更长，所以"旧+新"和"新"长度不同。 */
    @Test
    fun copyToOverwritesAnExistingDestination() = runTest {
        val src = tmp.newFile("short.txt")
        src.writeText("new")
        val dstDir = tmp.newFolder("dst")
        val dest = File(dstDir, "target.txt").also { it.writeText("OLD-CONTENT-THAT-IS-LONGER") }

        val written = source().copyTo(rootPath().child("short.txt"), dest)

        assertEquals(3L, written)
        assertEquals("长度必须等于新内容的长度，不是旧+新", 3L, dest.length())
        assertEquals("new", dest.readText())
    }

    /**
     * L6：读到一半炸掉 ⇒ **目标目录里一个文件都不剩**。
     *
     * ⚠️ 断言口径与计划里写的不同，这是有意的。计划的 L6 只要求"断言目标文件不存在"，但实现
     * 是"写临时名 → renameTo"（计划 Step 2 自己要求的形状）⇒ `dest` 从头到尾就没存在过，
     * `!dest.exists()` 在**去掉清理之后依然绿**，那一格是零鉴别力的。真正的残留物是那个
     * `.inkspace-part` 临时文件，所以这里断的是整个目标目录为空。
     */
    @Test
    fun copyToLeavesNoPartialFileWhenTheSourceDisappearsMidway() = runTest {
        tmp.newFile("vanishing.txt").writeText("some bytes that will not all arrive")
        val dstDir = tmp.newFolder("dst")
        val dest = File(dstDir, "target.txt")
        val fs = source(openStream = { ExplodingInputStream(bytesBeforeBoom = 7) })

        try {
            fs.copyTo(rootPath().child("vanishing.txt"), dest)
            fail("源流中途抛 IOException 时 copyTo 必须把异常传出去，而不是当作复制成功")
        } catch (expected: IOException) {
            assertEquals("source vanished mid-read", expected.message)
        }

        assertFalse("目标文件不该出现", dest.exists())
        assertEquals(
            "目标目录里不许剩任何残留（含 .inkspace-part 临时文件）",
            emptyList<String>(),
            dstDir.listFiles().orEmpty().map { it.name }.sorted(),
        )
    }

    // ------------------------------------------------- P3：可读性判据

    /**
     * ★ P3 哨兵（`m2-preflight.md` §4 与 §7 的待办变成可执行的那一条）。
     *
     * Task 1 在 PICO OS 6 上实测：未授予 `MANAGE_EXTERNAL_STORAGE` 时，`/sdcard/Download`
     * 下的文件 `exists()` 与 `canRead()` **都返回 `true`**，而 `readBytes()` 抛
     * `FileNotFoundException: EACCES`。
     *
     * 纯 JVM 下造不出那个真实的权限状态，所以这里用注入的 opener 造出**同一形状**：
     * 文件真的在盘上（下面两条前置断言把这件事钉住：`exists()` 与 `canRead()` 都是 `true`），
     * 但打开读流抛 `EACCES`。
     *
     * ⇒ 若实现把可读性判成 `file.exists() && file.canRead()`，这里会返回 `true`，用例变红。
     * 这就是"不许用 exists()/canRead() 作可读性判据"这条约束的可执行形式。
     */
    @Test
    fun readabilityIsDecidedByARealReadAttemptNotByExistsOrCanRead() = runTest {
        val file = tmp.newFile("locked.txt").also { it.writeText("43 bytes worth of probe payload") }

        // 前置条件，同时也是这条哨兵存在的理由：两个"会骗人"的 API 在这里都说"能读"。
        assertTrue("前置：文件真的在盘上，exists() 为 true", file.exists())
        assertTrue("前置：canRead() 也为 true —— 它正是那个会骗人的判据", file.canRead())

        val fs = source(openStream = { throw FileNotFoundException("$it: EACCES (Permission denied)") })

        assertFalse(
            "读会抛 EACCES ⇒ 必须报不可读。若实现用的是 exists()/canRead()，这里会是 true",
            fs.probeReadable(rootPath().child("locked.txt")),
        )
    }

    /**
     * 阳性对照：真实 opener 下，读得动的文件必须报可读。
     * 少了这一格，上一条可以被一个"永远返回 false"的实现骗过去。
     */
    @Test
    fun aReadableFileIsReportedReadableByTheRealOpener() = runTest {
        tmp.newFile("ok.txt").writeText("readable")
        tmp.newFile("empty.txt")
        val fs = source()

        assertTrue(fs.probeReadable(rootPath().child("ok.txt")))
        assertTrue(
            "空文件读回 -1 而不抛 ⇒ 它是可读的。「空文件不能当书」是 Task 3 的判据，不是这里的",
            fs.probeReadable(rootPath().child("empty.txt")),
        )
        assertFalse("不存在的文件不可读", fs.probeReadable(rootPath().child("missing.txt")))
    }

    /**
     * ★ P3 的结构侧护栏：`canRead(` 在 `:source` 的 main 源码里出现 **0 次**。
     *
     * 为什么还要这一条（行为哨兵已经有了）：一个"顺手加个快速路径"的改动可以写成
     * `if (!file.canRead()) return false` **再**做真实读取——行为哨兵会被它的 `false` 分支
     * 打红（好），但反过来 `if (file.canRead()) return true` 那种写法在注入 opener 的用例里
     * 也许绕得过去。判据只有一条且没有正当例外时，"这个 API 一次都不许出现"是最便宜的钉法。
     *
     * ⚠️ **只钉 `canRead`，不钉 `exists`**：`exists()` 在 `copyTo` 的清理路径与
     * `L6`/`L5` 的语义里有正当用途，一刀切会变成一条需要白名单的规则，而白名单本身会腐烂。
     *
     * ⚠️ 注释先被剥掉再搜，否则解释"为什么不许用 canRead"的那段 KDoc 会自己把这条打红。
     * ⚠️ 找不到源码目录时**必须失败**，不许静默通过——"测试静默不存在"是本项目有过先例的
     * 失败形状（`m2-preflight.md` §6）。
     */
    @Test
    fun canReadIsNotCalledAnywhereInTheModuleCode() {
        val mainSources = locateMainSourceDir()
        val files = mainSources.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("main 源码目录里应当有 .kt 文件：$mainSources", files.isNotEmpty())

        val offenders = files.filter { stripComments(it.readText()).contains("canRead") }

        assertEquals(
            "canRead() 在未授权时返回 true 而读会抛 EACCES（m2-preflight.md §4），" +
                "所以它在 :source 里没有任何正当用途。命中文件（已剥注释）：" +
                offenders.map { it.name },
            emptyList<String>(),
            offenders.map { it.name },
        )
    }

    private fun locateMainSourceDir(): File {
        val candidates = listOf(
            File("src/main/kotlin"),          // Gradle 的 Test 任务默认工作目录 = 模块目录
            File("source/src/main/kotlin"),   // 从仓库根跑（某些 IDE 配置）
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: throw AssertionError(
                "定位不到 :source 的 main 源码目录。工作目录=${File(".").absolutePath}；" +
                    "试过 ${candidates.map { it.path }}。请修这个路径，不要删这条用例。"
            )
    }

    // 够用的注释剥离：本模块的源码里没有内含行注释或块注释起始符的字符串字面量。
    // （这段刻意用行注释而不是 KDoc：Kotlin 的块注释**会嵌套**，KDoc 里写一个块注释起始符
    //   就会开一个没有配对结束符的内层注释，整个文件从那里开始语法错。本轮实际撞过一次。）
    private fun stripComments(text: String): String =
        text
            .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
            .replace(Regex("""//[^\n]*"""), " ")

    // ------------------------------------------------- SourcePath 护栏

    /** 路径穿越在**构造期**就被拒，不是等到映射回 File 才发现。 */
    @Test
    fun aPathSegmentContainingDotDotIsRejected() {
        val rejected = listOf("..", ".", "a/b", "a\\b", "", "a\u0000b")
        for (segment in rejected) {
            try {
                SourcePath(ROOT, listOf("ok", segment))
                fail("segment \"$segment\" 必须被拒，但 SourcePath 构造成功了")
            } catch (expected: IllegalArgumentException) {
                // 期望路径
            }
        }

        // 阳性对照：正常名字（含空格、中文、点）必须能构造，否则上面的全绿可能只是"什么都拒"。
        val ok = SourcePath(ROOT, listOf("我的 书", "三国演义.v2.txt"))
        assertEquals(listOf("我的 书", "三国演义.v2.txt"), ok.segments)
        assertEquals("三国演义.v2.txt", ok.name)
        assertEquals(SourcePath(ROOT, listOf("我的 书")), ok.parent())
        assertEquals(SourcePath(ROOT), ok.parent().parent())
        assertEquals("在根上再取 parent 返回自身，面包屑点根目录不该抛异常", SourcePath(ROOT), ok.parent().parent().parent())
    }

    /** 未注册的 rootId 是接线错误，要立刻炸并说出注册了哪些。 */
    @Test
    fun anUnknownRootIdFailsLoudly() = runTest {
        try {
            source().list(SourcePath("notRegistered"))
            fail("未知 rootId 必须抛异常")
        } catch (expected: IllegalArgumentException) {
            assertTrue(
                "消息里要带上已注册的 root，否则接线错误很难查。实际消息：${expected.message}",
                expected.message!!.contains("notRegistered") &&
                    expected.message!!.contains(ROOT),
            )
        }
    }

    // ------------------------------------------------- StorageAccess

    /** L7：[StorageAccess] 只转发注入的探针，自己不作任何判断、也不缓存。 */
    @Test
    fun storageAccessIsReportedByTheInjectedProbeAndNothingElse() {
        assertFalse("探针说 false，granted() 就必须是 false（硬编码 true 会打红这一行）", StorageAccess(probe = { false }).granted())
        assertTrue("探针说 true，granted() 就必须是 true（硬编码 false 会打红这一行）", StorageAccess(probe = { true }).granted())

        var calls = 0
        val flipping = StorageAccess(probe = { calls++; calls % 2 == 1 })
        assertTrue("第一次问：true", flipping.granted())
        assertFalse("第二次问：false —— 说明每次都真的问了探针，没有缓存第一次的答案", flipping.granted())
        assertEquals(2, calls)
    }

    /** 读若干字节后抛 [IOException]，模拟"源在复制途中消失"。 */
    private class ExplodingInputStream(private val bytesBeforeBoom: Int) : InputStream() {
        private val prefix = ByteArrayInputStream(ByteArray(bytesBeforeBoom) { 'x'.code.toByte() })
        private var delivered = 0

        override fun read(): Int = throw UnsupportedOperationException("用不到单字节读")

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (delivered >= bytesBeforeBoom) throw IOException("source vanished mid-read")
            val n = prefix.read(b, off, len)
            delivered += n
            return n
        }
    }
}
