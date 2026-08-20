package tech.illusion.inkspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [contentHash] 就是 `bookId` 的**定义**，所以它必须自己有用例。
 *
 * `AppNavigatorTest` 把 `bookIdOf` 全换成了文件名（那些用例要的是时序，不是磁盘 IO），
 * 于是**没有任何一条会走到这里**。而它写错的后果是"每本书的进度都对不上"——`ProgressEntity`
 * 的主键就是 bookId，id 一变，上次读到哪就永久找不回来，而且**不报错**。
 *
 * 期望值是外部算的（`python3 -c "hashlib.sha256(...)"`），不是"跑一遍看它输出什么再写回去"——
 * 后者对"实现改坏了"零鉴别力。
 */
class ContentHashTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun fileWith(name: String, bytes: ByteArray): File =
        tmp.newFile(name).also { it.writeBytes(bytes) }

    /** 30 字节，一次 read 就读完。 */
    @Test
    fun aKnownFileHashesToItsKnownSha256() {
        val file = fileWith("h1.txt", "春江花月夜\n第一章 起\n".toByteArray())
        assertEquals(
            "SHA-256(文件字节) 必须逐位吻合外部算出的值",
            "4bb714b9084db94d149a29db17049303936234e02df5c326ff86511207edb2be",
            file.contentHash(),
        )
    }

    /**
     * 200000 字节 = 3 次满 64KiB + 1 次 3392 字节的短读。
     *
     * 这条专门钉住流式循环：缓冲区被复用，所以最后那次 `update` **必须只吃 3392 字节**。
     * `digest.update(buf)`（丢掉长度参数）在这里会把上一轮残留的 62144 字节一起算进去。
     */
    @Test
    fun aFileLargerThanTheBufferHashesTheSameAsOneShot() {
        val file = fileWith("big.txt", "InkSpace".repeat(25_000).toByteArray())
        assertEquals(
            "跨多次 read 的哈希必须与一次性算出的相同",
            "29f14957980e57a6528bdf1d89d2136874ff5780b7bd62c0622c4005cfa46f37",
            file.contentHash(),
        )
    }

    /** 空文件不是错误，它有一个确定的哈希（SHA-256 的空输入常量）。 */
    @Test
    fun anEmptyFileHashesToTheEmptySha256() {
        val file = fileWith("empty.txt", ByteArray(0))
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            file.contentHash(),
        )
    }

    /**
     * 身份只由**内容**决定：改名不改身份，重名不冒领身份。
     *
     * 这两条是 `bookId` 用内容哈希而不是路径的全部理由，所以必须同时钉住——只钉一条的话，
     * 一个"顺手把文件名也 update 进去"的改动只会打红其中一条。
     */
    @Test
    fun theIdFollowsContentNotTheFileName() {
        val bytes = "春江花月夜\n第一章 起\n".toByteArray()
        val a = fileWith("三国演义.txt", bytes)
        val b = tmp.newFolder("其它").resolve("水浒传.txt").also { it.writeBytes(bytes) }
        assertEquals("同内容不同文件名必须是同一本书", a.contentHash(), b.contentHash())

        val c = tmp.newFolder("换了内容").resolve("三国演义.txt")
            .also { it.writeBytes("另一本".toByteArray()) }
        assertNotEquals("同文件名不同内容必须是两本书", a.contentHash(), c.contentHash())
        assertEquals(
            "顺带钉住第二份内容的期望值，免得 assertNotEquals 因为两边都算错而假绿",
            "5e4adabf4a22f8c274e579863f0af193784eba9ea41891a1360b1de9a7f2794b",
            c.contentHash(),
        )
    }
}
