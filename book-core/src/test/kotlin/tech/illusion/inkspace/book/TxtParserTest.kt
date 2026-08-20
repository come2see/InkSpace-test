package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException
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

    // ---- sniff 的 UTF-16 侧 ---------------------------------------------------

    private val utf16LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
    private val utf16BeBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte())

    /**
     * UTF-16 的每个 ASCII 字符自带一个 `0x00` 字节，**按字节统计**这段英文的 NUL 比例是
     * 0.482——远超 0.3 阈值，会被判成二进制。而 `CharsetDetector` 明确支持带 BOM 的
     * UTF-16 且能正确解码：sniff 若拒收，就是单方面撤销了 Task 4 用
     * `detects UTF-16LE with BOM` 钉住的编码支持契约，上层会给出假的"格式不支持"。
     *
     * 第二条断言钉住"**BOM 才是开关**"：同样的字节去掉 BOM 就该被拒。这与
     * `CharsetDetector` 只认带 BOM 的 UTF-16（无 BOM 一律回落 UTF-8，见其 KDoc 里
     * 那段"不猜"的论证）严格对齐——sniff 放行的范围不该超出探测器解得开的范围。
     */
    @Test
    fun `sniff accepts BOM-marked UTF-16LE text even when it is pure ASCII`() {
        val body = "Chapter 1\n\nOnce upon a time".toByteArray(Charsets.UTF_16LE)

        assertTrue(looksLikeText(utf16LeBom + body))
        assertEquals(false, looksLikeText(body))
    }

    /** UTF-16BE 同理：`0x0000` 码元在两种字节序下都是两个 0 字节，故共用同一分支。 */
    @Test
    fun `sniff accepts BOM-marked UTF-16BE text even when it is pure ASCII`() {
        val body = "Chapter 1\n\nOnce upon a time".toByteArray(Charsets.UTF_16BE)

        assertTrue(looksLikeText(utf16BeBom + body))
        assertEquals(false, looksLikeText(body))
    }

    /**
     * **中文书同样会踩这个坑**，这不是"西文书"的边角问题：sniff 只看前 4096 字节
     * （≈2048 个 UTF-16 字符），一本中文 UTF-16 小说只要开头有英文书名、下载站 URL、
     * 译者说明或版权声明，头部就是 ASCII 密集的——这段实测按字节统计比例 0.406，
     * 整本书会被拒。
     *
     * 走完整的 `sniff(file)` 而不是只调 [looksLikeText]，并且同时断言 `parse` 能正确
     * 产出块流与章节：矛盾的要害正在这里——parse 一直是对的，只有 sniff 在说它不是书。
     */
    @Test
    fun `sniff accepts a chinese UTF-16 book whose head is ASCII heavy`() {
        val text = "The Water Margin\nhttp://www.example-download.com/book/12345\n\n" +
            "第一章 风雪山神庙\n\n林冲提着花枪。"
        val file = temp.newFile("utf16-cn.txt")
        file.writeBytes(utf16LeBom + text.toByteArray(Charsets.UTF_16LE))

        assertTrue(parser.sniff(file))

        // parse 侧本来就是对的，这几条断言是为了让"sniff 与 parse 自相矛盾"这件事
        // 一旦复发就立刻可见。
        //
        // 注意书名与 URL 之间只有**单个**换行，空行模式下它们属于同一段，所以正文首段
        // 是这两行的合并体、第一章落在块 1（不是块 2）。ChapterSplitter 会为首章之前的
        // 内容补一个 "第 1 节"，因此目录共两条。
        val book = parser.parse(file)
        assertEquals(3, book.blocks.size)
        assertEquals("The Water Margin\nhttp://www.example-download.com/book/12345", book.blocks[0].text)
        assertEquals("第一章 风雪山神庙", book.blocks[1].text)
        assertEquals(listOf(0, 1), book.chapters.map { it.startBlock })
        assertEquals("第一章 风雪山神庙", book.chapters[1].title)
    }

    /**
     * 码元口径不能变成"以 `FF FE` 开头就免检"。真实二进制的零填充是按 2 字节对齐的，
     * 因此 `0x0000` 码元统计照样抓得住（这段实测码元比例 0.5）。
     *
     * 能力边界说清楚：NUL 只出现在**奇数偏移**的对抗性构造能绕过码元统计。这条判据
     * 是防误选、不是防伪造。
     */
    @Test
    fun `sniff rejects binary that merely starts with a UTF-16 BOM`() {
        val padded = ByteArray(60) { i -> if (i % 4 < 2) 0 else (i % 4).toByte() }

        assertEquals(false, looksLikeText(utf16LeBom + padded))
    }

    /**
     * **已知局限，不是期望行为。** NUL 密度判据只挡得住 NUL 密集的二进制，挡不住
     * PDF/JPEG 这类 ASCII 密集的容器格式。改名成 `.txt` 的 PDF/JPEG 会被判定成书，
     * 然后解析成一堆乱码段落。
     *
     * ⚠️ **下面这两个比例是本文件这两个夹具的性质，不可外推、不得用来调 0.3 这个阈值。**
     * 本轮逐字节复算：`pdfHead` 是 **0/64 = 0.000**，`jpegHead` 是 **9/64 = 0.1406**
     * （Task 6 报告里记的 0.141 就是它，四舍五入）。而**真实完整 JPEG 的比例低得多**——
     * 上游实测 **0.0249**：JFIF 头那 64 字节里的 NUL 密度远高于后面几十 KB 的熵编码数据，
     * 截取头部会系统性高估。把 0.141 当成"JPEG 的 NUL 比例"去推导阈值，会得出
     * "阈值降到 0.1 就能挡住 JPEG"这种错结论（对本夹具成立，对真 JPEG 不成立）。
     *
     * 本轮**刻意不升级判据**：M1 的实际调用路径按扩展名筛 `.txt` 后直接 `parse`，
     * 根本不经过 sniff；真正依赖 sniff 挡住误选文件的是 M2 的导入通道，届时才有真实
     * 场景来检验"不可解码字节比例"这类更强的判据。现在加一个未经真实场景检验的判据，
     * 属于本项目已经两次裁掉的那类投机复杂度。
     *
     * 因此这条用例钉住的是**现状**：将来谁升级判据，这里会变红——那时请连同这段注释
     * 一起改，而不是把断言调宽松。
     */
    @Test
    fun `KNOWN LIMITATION - sniff mistakes ASCII-dense binaries like PDF and JPEG for text`() {
        val pdfHead = ("%PDF-1.7\n%âãÏÓ\n1 0 obj\n" +
            "<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
            .toByteArray(Charsets.ISO_8859_1)
        val jpegHead = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
            0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x48,
            0x00, 0x48, 0x00, 0x00, 0xFF.toByte(), 0xDB.toByte(), 0x00, 0x43,
            0x00, 0x08, 0x06, 0x06, 0x07, 0x06, 0x05, 0x08,
            0x07, 0x07, 0x07, 0x09, 0x09, 0x08, 0x0A, 0x0C,
            0x14, 0x0D, 0x0C, 0x0B, 0x0B, 0x0C, 0x19, 0x12,
            0x13, 0x0F, 0x14, 0x1D, 0x1A, 0x1F, 0x1E, 0x1D,
            0x1A, 0x1C, 0x1C, 0x20, 0x24, 0x2E, 0x27, 0x20,
        )

        assertTrue("PDF 头当前会被误判为文本", looksLikeText(pdfHead))
        assertTrue("JPEG 头当前会被误判为文本", looksLikeText(jpegHead))
    }

    /**
     * 短读语义。`readBytesUpTo` 在读到的字节少于缓冲区时做 `copyOf(read)` 截断，
     * 因为尾部残留的填充 `0` 会**既进分子又留在分母**，双重放大 NUL 比例，
     * 把正常文本判成二进制。这里直接喂两个数组把这个语义钉在判据层：
     * 截断后的真实内容是文本，未截断的零填充版本不是。
     *
     * （`readBytesUpTo` 自身的短读分支在本地常规文件上不可达——`read(4096)` 稳定
     * 返回 4096——所以只能在这一层验证语义，不能端到端验证。）
     */
    @Test
    fun `looksLikeText judges only the bytes actually read`() {
        val real = "普通文本内容".toByteArray(Charsets.UTF_8)

        assertTrue(looksLikeText(real))
        assertEquals(false, looksLikeText(real.copyOf(4096)))
    }

    /**
     * 只有 BOM、没有正文的 2 字节文件，就这几个字节而言字节构成无可指责，本判据放行。
     * 这个分支**可达**：`FF FE` 两字节文件的 `length() != 0`，过得了 `sniff` 的空文件门。
     *
     * ⚠️ **别把"放行"读成"它是一个合法的空 UTF-16 文本文件"**（[looksLikeText] 的 KDoc 里
     * 早先就是这么写的，已改）。下游解不成空文本，见下一条
     * `KNOWN LIMITATION - a bare UTF-16 BOM becomes a one block mojibake book`。
     */
    @Test
    fun `looksLikeText accepts a file that is nothing but a UTF-16 BOM`() {
        assertTrue(looksLikeText(utf16LeBom))
        assertTrue(looksLikeText(utf16BeBom))
        // 奇数尾字节凑不满一个码元，被忽略，同样只剩"只有 BOM"的情形。
        assertTrue(looksLikeText(utf16LeBom + byteArrayOf(0x41)))
    }

    /**
     * **已知局限，不是期望行为。** 上一条放行的那 2 个字节，到了解码链上并不是"空文本"：
     * juniversalchardet 需要多于一个裸 BOM 才判得出 UTF-16，于是 `detect` 报
     * `windows-1252`，`parse` 里的 `removePrefix("﻿")` 从不生效，两个 BOM 字节被当正文
     * 解成 `U+00FF U+00FE`——一本 **1 块**的乱码书。
     *
     * 它也**不会**被 `AppNavigator` 那道 `blocks.isEmpty()` 闸门挡住（块数是 1 而不是 0），
     * 所以用户确实能打开它、看到一页乱码。合并前那轮**刻意不修**：修它要动探测/解码链
     * （例如"裸 BOM 直接当 UTF-16 处理"），风险大于收益，而这类文件在真实语料里没有出现过。
     *
     * 这条钉住的是**现状**：谁将来修好了它，这里会变红——那时请连同这段注释一起改，
     * 而不是把断言放宽。
     */
    @Test
    fun `KNOWN LIMITATION - a bare UTF-16 BOM becomes a one block mojibake book`() {
        val file = temp.newFile("just-a-bom.txt")
        file.writeBytes(utf16LeBom)

        assertTrue("这个文件当前过得了 sniff", parser.sniff(file))
        assertEquals("windows-1252", CharsetDetector.detect(utf16LeBom).name())

        val book = parser.parse(file)
        assertEquals("不是空书，而是一本 1 块的乱码书", 1, book.blocks.size)
        assertEquals("ÿþ", book.blocks[0].text)
    }

    /**
     * **已知局限，不是期望行为：sniff 与探测器在 UTF-32 这一档上不对齐。**
     *
     * [looksLikeText] 的 KDoc 早先声称"sniff 放行的范围与探测器解得开的范围**严格对齐**"。
     * 带 BOM 的 UTF-32 是反例：`CharsetDetector` 认得它、`parse` 解得对，而 sniff 拒收，
     * 于是 `AppNavigator` 给用户的理由是**假的**（"它看起来不是纯文本文件"）。
     *
     * 机制：`hasUtf16Bom` 只看前两个字节 `FF FE`，而 UTF-32LE 的 BOM 是 `FF FE 00 00`，
     * 码元循环因此从 `00 00` 那半个 BOM 开始数，NUL 码元占比 0.6 ⇒ 判二进制。
     *
     * **无 BOM** 的 UTF-32 不属于这条：那时 `detect` 回落 `UTF-8`、解出来本来就是乱码，
     * sniff 的 `false` 与探测器的能力一致。最后两个断言把这个区别一起钉住，避免有人
     * 照着"UTF-32 都能解"的错印象去改判据。
     */
    @Test
    fun `KNOWN LIMITATION - sniff rejects BOM-marked UTF-32 that the detector decodes fine`() {
        val utf32LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00)
        val bodyLe = "AB".toByteArray(Charset.forName("UTF-32LE"))
        val file = temp.newFile("utf32.txt").apply { writeBytes(utf32LeBom + bodyLe) }

        assertEquals("sniff 当前拒收它", false, parser.sniff(file))
        // 但探测器认得、parse 解得对——这就是不对齐。
        assertEquals("UTF-32LE", CharsetDetector.detect(utf32LeBom + bodyLe).name())
        assertEquals("AB", parser.parse(file).blocks.single().text)

        // 对照：无 BOM 的 UTF-32 两边都读不懂，那里是"对齐"的。
        assertEquals(false, looksLikeText(bodyLe))
        assertEquals("UTF-8", CharsetDetector.detect(bodyLe).name())
    }

    /**
     * 空输入判 false。`sniff` 自己会先挡掉空文件，所以这条在当前调用链上不可达——但
     * [looksLikeText] 是 `internal` 的独立判据，比例式 `0 / 0` 会算出 `NaN`，而
     * `NaN < 0.3f` 是 `false`……**恰好**得到正确答案。靠巧合成立的行为必须钉住，
     * 否则将来把判据换成 `>=` 方向就会静默变成"空文件是文本"。
     */
    @Test
    fun `looksLikeText rejects empty input`() {
        assertEquals(false, looksLikeText(ByteArray(0)))
    }

    /**
     * `sniff` 的两道前置门：空文件与非常规文件（目录）都不是书。此前零覆盖——
     * 变异对照里删掉这一整行没有任何用例变红。
     */
    @Test
    fun `sniff rejects empty files and directories`() {
        assertEquals(false, parser.sniff(temp.newFile("empty-sniff.txt")))
        assertEquals(false, parser.sniff(temp.newFolder("a-folder")))
    }

    // ---- 换行与缺失文件 -------------------------------------------------------

    /**
     * `splitParagraphs` 第一行专门做 `\r\n` / `\r` 归一，而 Windows 换行是中文网络小说
     * TXT 的主流形态，此前没有一条用例走这条路径。归一若失效，段落尾部会挂着 `\r`：
     * 排版上看不出来，但章节正则 `.*$` 之后的 `matches` 仍能过，`Chapter.title` 里
     * 却带着控制字符，目录显示会出问题。
     */
    @Test
    fun `normalizes CRLF and lone CR line endings`() {
        // `\r\n\r\n` 与 `\r\r` 都是段分隔；末尾的单个 `\r\n` 是**段内**换行。
        val file = writeTxt("crlf.txt", "第一章 甲\r\n\r\n正文一\r\r正文二\r\n\r\n正文三\r\n正文四")

        val book = parser.parse(file)
        assertEquals(
            listOf("第一章 甲", "正文一", "正文二", "正文三\n正文四"),
            book.blocks.map { it.text },
        )
        // 归一必须彻底：任何块里残留 `\r` 都会变成排版看不见、字符数却算进锚点的脏字符。
        assertEquals(false, book.blocks.any { it.text.contains('\r') })
        assertEquals("第一章 甲", book.chapters[0].title)
    }

    /**
     * **M1 验收护栏（"目录切分合理"）。** 中文网络小说 TXT 里非常主流的一种形态：
     * 段间空行、标题与正文首行只隔单换行。空行模式会把"标题 + 正文首行"归成同一段，
     * 段内留着 `\n`；而章节正则以 `.*$` 收尾、`.` 不跨 `\n`——整段失配，全书一章都切不出来，
     * 目录退化成 `ceil(段数 / 200)` 条 `第 N 节` 的固定分节。
     *
     * ⚠️ 这里早先写的是"塌成**一条** `第 1 节`"——**只在 ≤200 段的书上成立**（本文件夹具都是
     * 几段），1824 段的真实小说会得到 10 条。公式与默认值分别由 `ChapterSplitter` 的 KDoc 与
     * `the default fallback section size is 200 paragraphs` 负责。
     *
     * 这条走完整的 `parse`，钉住分段与切章两侧合起来的结果。
     */
    @Test
    fun `splits chapters when a heading shares its paragraph with the first body line`() {
        val file = writeTxt("inline-heading.txt", "第一章 甲\n林冲提着花枪。\n\n第二章 乙\n鲁智深倒拔垂杨柳。")

        val book = parser.parse(file)

        // 块结构不变：标题与正文首行仍是同一个块（本轮刻意不改 splitParagraphs）。
        assertEquals(2, book.blocks.size)
        assertEquals("第一章 甲\n林冲提着花枪。", book.blocks[0].text)
        // 目录必须切出两章，且落在正确的块上。
        assertEquals(listOf(0, 1), book.chapters.map { it.startBlock })
        assertEquals(listOf("第一章 甲", "第二章 乙"), book.chapters.map { it.title })
    }

    /**
     * 文件不存在时 `length()` 返回 0，大小守卫（`>` 上限）放行，随后 `readBytes()` 抛
     * `FileNotFoundException`。这是正确行为，但守卫就在它前面一句——将来谁把守卫改成
     * "顺手校验文件可读性"，就会把"文件找不到"错报成"书太大"。这条用例守的是这个。
     */
    @Test
    fun `parse throws FileNotFoundException for a missing file rather than BookTooLargeException`() {
        val missing = File(temp.root, "not-there.txt")

        assertThrows(FileNotFoundException::class.java) { parser.parse(missing) }
    }
}
