package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset

class TxtParserTest {

    @get:Rule val temp = TemporaryFolder()

    private val parser = TxtParser()

    private fun writeTxt(name: String, content: String, charset: Charset = Charsets.UTF_8): File =
        temp.newFile(name).apply { writeBytes(content.toByteArray(charset)) }

    @Test
    fun `parses paragraphs split by blank lines`() {
        val file = writeTxt("a.txt", "第一段\n\n第二段\n\n\n第三段\n")
        val book = parser.parse(file)
        assertEquals(3, book.blocks.size)
        assertEquals("第一段", book.blocks[0].text)
        assertEquals("第三段", book.blocks[2].text)
    }

    @Test
    fun `treats every non blank line as a paragraph when there are no blank lines`() {
        // 很多中文 TXT 每行就是一段，没有空行分隔
        val file = writeTxt("b.txt", "第一段\n第二段\n第三段\n")
        val book = parser.parse(file)
        assertEquals(3, book.blocks.size)
    }

    @Test
    fun `decodes GBK content correctly`() {
        val text = "第一章 风雪\n\n林冲提着花枪。"
        val file = writeTxt("gbk.txt", text, Charset.forName("GBK"))
        val book = parser.parse(file)
        assertEquals("第一章 风雪", book.blocks[0].text)
        assertEquals("林冲提着花枪。", book.blocks[1].text)
    }

    @Test
    fun `produces chapters from headings`() {
        val file = writeTxt("c.txt", "第一章 甲\n\n正文\n\n第二章 乙\n\n正文")
        val book = parser.parse(file)
        assertEquals(2, book.chapters.size)
        assertEquals(0, book.chapters[0].startBlock)
        assertEquals(2, book.chapters[1].startBlock)
    }

    @Test
    fun `meta title falls back to file name without extension`() {
        val file = writeTxt("水浒传.txt", "正文")
        assertEquals("水浒传", parser.parseMeta(file).title)
        assertEquals(BookFormat.TXT, parser.parseMeta(file).format)
    }

    @Test
    fun `meta records detected charset`() {
        val file = writeTxt("gbk2.txt", "第一章 风雪山神庙的故事", Charset.forName("GBK"))
        assertTrue(parser.parseMeta(file).charset!!.uppercase().startsWith("GB"))
    }

    @Test
    fun `sniff accepts decodable text and rejects binary`() {
        assertTrue(parser.sniff(writeTxt("t.txt", "普通文本内容")))

        val binary = temp.newFile("x.txt")
        binary.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x00, 0x03, 0x00, 0x00, 0x04))
        assertEquals(false, parser.sniff(binary))
    }

    @Test
    fun `trims trailing whitespace and drops blank paragraphs`() {
        val file = writeTxt("d.txt", "  第一段  \n\n   \n\n第二段\n")
        val book = parser.parse(file)
        assertEquals(2, book.blocks.size)
        assertEquals("第一段", book.blocks[0].text)
    }

    /**
     * [TxtParser.parse] 自己拼了一份 [BookMeta]，与 [TxtParser.parseMeta] 的那份是两处独立代码。
     * 上面几条只钉住了 parseMeta 的那份，parse 的这份若无人看管会静默走偏（书库卡片对得上、
     * 打开后书名却带着 `.txt`）。
     *
     * 顺带说明一处**有意的不一致**：parseMeta 只从头部 4096 字节探测编码，parse 从全文探测。
     * 头部纯 ASCII、正文才出现中文的书，两者给出的 `charset` 可以不同（前者 UTF-8，后者 GBK）。
     * 以 parse 的结果为准——它看到的信息更多；parseMeta 的值只用于书库卡片展示。
     */
    @Test
    fun `parse fills meta from the file name and the detected charset`() {
        val file = writeTxt("三国演义.txt", "第一章 风雪山神庙的故事", Charset.forName("GBK"))
        val meta = parser.parse(file).meta

        assertEquals("三国演义", meta.title)
        assertEquals(BookFormat.TXT, meta.format)
        assertTrue(meta.charset, meta.charset!!.uppercase().startsWith("GB"))
    }

    /**
     * 空文件：`sniff` 已经会拒掉它（`file.length() == 0L`），所以正常导入流程走不到这里。
     * 但 parse 仍须是全函数——空块流会一路流到 `BookIndex`、翻页器、目录，任何一处
     * 拿 `blocks[0]` 都会崩。这里钉住"空进空出、不抛异常"。
     */
    @Test
    fun `parses an empty file into an empty book`() {
        val file = writeTxt("empty.txt", "")
        val book = parser.parse(file)

        assertEquals(0, book.blocks.size)
        assertEquals(0, book.chapters.size)
    }

    // ---- BOM ----------------------------------------------------------------

    /**
     * `CharsetDetector.detect` 只判编码、**不剥 BOM**（其 KDoc 与
     * `CharsetDetectorTest.detects BOM-marked UTF-8 as UTF-8` 已钉住这一点）。
     * 剥 BOM 的责任落在 [TxtParser.parse] 的 `removePrefix("﻿")` 上——它是承重的，
     * 不是装饰。删掉它，带 BOM 的书首段会变成 "﻿第一段"：肉眼看不出差别，但
     * 章节正则的 `^` 锚点会当场失配（"﻿第一章 甲" 不匹配 `^第[...]+[章节回卷篇]`），
     * 整本书的第一章从目录里消失。下面第二条断言就是为这个后果准备的。
     */
    @Test
    fun `strips the UTF-8 BOM so the first heading still parses`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val file = temp.newFile("bom-utf8.txt")
        file.writeBytes(bom + "第一章 甲\n\n正文".toByteArray(Charsets.UTF_8))

        val book = parser.parse(file)
        assertEquals("第一章 甲", book.blocks[0].text)
        assertEquals(1, book.chapters.size)
        assertEquals(0, book.chapters[0].startBlock)
    }

    /** UTF-16LE 同理：`String(bytes, UTF_16LE)` 也会留下 U+FEFF，靠同一行 removePrefix 接住。 */
    @Test
    fun `strips the UTF-16LE BOM so the first heading still parses`() {
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val file = temp.newFile("bom-utf16.txt")
        file.writeBytes(bom + "第一章 甲\n\n正文".toByteArray(Charsets.UTF_16LE))

        val book = parser.parse(file)
        assertEquals("第一章 甲", book.blocks[0].text)
        assertEquals(1, book.chapters.size)
    }

    // ---- 文件大小守卫 --------------------------------------------------------

    /**
     * 生产默认值必须钉住。下面几条守卫用例都注入了极小的上限（否则得造 32MB 文件），
     * 这种可注入性一旦无人看管，就可能有人顺手把默认值也改小/改大而无测试察觉。
     */
    @Test
    fun `default file size limit is 32 MiB`() {
        assertEquals(32L * 1024 * 1024, TxtParser.MAX_FILE_SIZE_BYTES)
    }

    @Test
    fun `parse rejects a file over the size limit with a readable message`() {
        // 用 1MiB 上限 + 3MiB 文件，让消息走到「MB」这一档；字节档由下面的边界用例覆盖。
        val file = temp.newFile("巨著.txt")
        file.writeBytes(ByteArray(3 * 1024 * 1024) { 'a'.code.toByte() })

        val small = TxtParser(maxFileSizeBytes = 1L * 1024 * 1024)
        val e = assertThrows(BookTooLargeException::class.java) { small.parse(file) }

        assertEquals(3L * 1024 * 1024, e.actualBytes)
        assertEquals(1L * 1024 * 1024, e.limitBytes)
        val message = e.message!!
        // 面向用户：必须说清是哪本书、多大、上限多少
        assertTrue(message, message.contains("巨著.txt"))
        assertTrue(message, message.contains("3.0 MB"))
        assertTrue(message, message.contains("1.0 MB"))
    }

    /** 边界：等于上限必须放行（`>` 而不是 `>=`），否则恰好卡线的书会被莫名其妙拒收。 */
    @Test
    fun `parse accepts a file exactly at the size limit`() {
        val file = writeTxt("edge.txt", "第一段\n\n第二段\n")
        val exact = TxtParser(maxFileSizeBytes = file.length())

        val book = exact.parse(file)
        assertEquals(2, book.blocks.size)
    }

    /** 比上限多一个字节就必须拒收，且消息在「字节」这一档也要带上真实数字。 */
    @Test
    fun `parse rejects a file one byte over the size limit`() {
        val file = writeTxt("edge2.txt", "第一段\n\n第二段\n")
        val tight = TxtParser(maxFileSizeBytes = file.length() - 1)

        val e = assertThrows(BookTooLargeException::class.java) { tight.parse(file) }
        assertTrue(e.message, e.message!!.contains("${file.length()} 字节"))
        assertTrue(e.message, e.message!!.contains("${file.length() - 1} 字节"))
    }

    /**
     * parseMeta 是导入时的快路径，本身只读 4096 字节、不会 OOM。但如果 parse 会拒收这本书，
     * parseMeta 就不该假装它没问题——否则书库里会多出一张永远打不开的卡片，用户要到点开
     * 那一刻才吃到报错。失败要发生在导入这一步。
     */
    @Test
    fun `parseMeta rejects the same oversized file as parse`() {
        val file = writeTxt("oversize.txt", "第一段\n\n第二段\n")
        val tight = TxtParser(maxFileSizeBytes = file.length() - 1)

        assertThrows(BookTooLargeException::class.java) { tight.parseMeta(file) }
    }

    /**
     * sniff 回答的是「这是不是 TXT」，不是「这本书收不收」。超限文件依然是文本：
     * 让 sniff 返回 false 会使它落到"格式不支持"的分支，用户看到的错因就成了假的。
     * 真正的拒收与可读理由由 parseMeta/parse 给出。
     */
    @Test
    fun `sniff still recognizes an oversized file as text`() {
        val file = writeTxt("oversize2.txt", "普通文本内容")
        val tight = TxtParser(maxFileSizeBytes = 1L)

        assertTrue(tight.sniff(file))
    }
}
