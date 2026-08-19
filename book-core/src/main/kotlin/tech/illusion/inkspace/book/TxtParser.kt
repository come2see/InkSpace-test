package tech.illusion.inkspace.book

import java.io.File

/**
 * 纯文本解析器：文件 → 字符集探测 → 解码 → 分段 → 章节切分 → [ParsedBook]。
 *
 * @param maxFileSizeBytes 单本上限，超过即拒收，见 [MAX_FILE_SIZE_BYTES]。
 *   **参数化只为可测**——真造一个 32MB 文件跑测试既慢又没必要。生产代码一律用
 *   无参构造，默认值本身由测试 `default file size limit is 32 MiB` 钉住，
 *   避免"有个可注入口子"演变成"默认值被人顺手改了也没人发现"。
 */
class TxtParser(
    private val maxFileSizeBytes: Long = MAX_FILE_SIZE_BYTES,
) : BookParser {

    companion object {
        /**
         * 单本 TXT 的体积上限（32MiB）。
         *
         * **为什么需要上限**：[parse] 一次性 `readBytes()` 读完整本书。这是有意的——
         * [ParsedBook] 本身就持有 `blocks: List<Block>`，全书文本无论如何都常驻内存，
         * 在"块流落盘 + 滑动窗口加载"那套缓存架构（spec 第 5 章，排期 M5）出现之前，
         * 分块**读取**买不到任何东西，只会徒增复杂度。
         *
         * 但一次性读的峰值内存约为文件大小的 **3 倍**：原始 `ByteArray` + 解码后的
         * `String` + 切好的 `blocks`（Kotlin `String.split` 产出的子串不共享底层数组）。
         * Android 单应用堆上限远低于设备物理内存，没有守卫就是直接 OOM 崩溃，
         * 所以这道闸必须在读之前关上。
         *
         * **为什么是 32MiB**：UTF-8 中文约 3 字节/字，32MiB ≈ 1060 万字（约 10 部
         * 三国演义），真实电子书远在其下；按 3 倍峰值算约 96MB，仍在常见堆上限内。
         *
         * **待校准**：这个数字来自估算，不是实测。M7 真机阶段应用实际堆上限与
         * 大文件解析的内存采样重新标定。
         */
        const val MAX_FILE_SIZE_BYTES: Long = 32L * 1024 * 1024
    }

    /** sniff 只读文件头这么多字节，避免为了识别而读完整本大文件。 */
    private val sniffBytes = 4096

    /**
     * 只看内容判断是不是纯文本。**不看大小**：超限文件依然是文本，让这里返回 false
     * 会把它推进"格式不支持"的分支，用户看到的失败原因就成了假的。拒收与可读理由
     * 由 [parseMeta] / [parse] 抛 [BookTooLargeException] 给出。
     */
    override fun sniff(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        // 必须用 readBytesUpTo 而不是单次 read(buf)：单次 read 允许短读，缓冲区尾部
        // 残留的填充 0 会被下面当成 NUL 计入比例，可能把正常文本误判成二进制。
        val head = file.readBytesUpTo(sniffBytes)
        if (head.isEmpty()) return false
        // NUL 字节密集出现是二进制的强信号；UTF-16 文本也含 NUL，故按比例而非有无判断
        val nulRatio = head.count { it == 0.toByte() }.toFloat() / head.size
        return nulRatio < 0.3f
    }

    /**
     * 只读文件头 4096 字节，自身不会 OOM；但仍然施加同一道大小守卫——如果 [parse]
     * 会拒收这本书，导入阶段就该失败，而不是让书库里多出一张永远打不开的卡片。
     *
     * @throws BookTooLargeException 文件超过 [maxFileSizeBytes]。
     */
    override fun parseMeta(file: File): BookMeta {
        requireWithinSizeLimit(file)
        val charset = CharsetDetector.detect(file.readBytesUpTo(sniffBytes))
        return BookMeta(
            title = file.nameWithoutExtension,
            format = BookFormat.TXT,
            charset = charset.name(),
        )
    }

    /**
     * 读全文 → 探测编码 → 解码 → 分段 → 切章。
     *
     * @throws BookTooLargeException 文件超过 [maxFileSizeBytes]。守卫必须在
     *   `readBytes()` **之前**执行，否则内存已经吃下去了，抛异常也救不回来。
     */
    override fun parse(file: File): ParsedBook {
        requireWithinSizeLimit(file)

        val bytes = file.readBytes()
        val charset = CharsetDetector.detect(bytes)
        // removePrefix 是承重的：CharsetDetector.detect 只判编码、不剥 BOM（见其 KDoc），
        // 带 BOM 的 UTF-8 / UTF-16 解码后首位必然仍是 U+FEFF。留着它，首段会变成
        // "﻿第一章 …"，章节正则的 ^ 锚点当场失配，整本书的第一章从目录消失。
        val text = String(bytes, charset).removePrefix("﻿")

        val paragraphs = splitParagraphs(text)
        val blocks: List<Block> = paragraphs.map { Paragraph(it) }
        // ChapterSplitter.split 保证按 startBlock 严格升序（其 KDoc 的输出契约），
        // 正是 BookIndex.chapterIndexOf 要求调用方保证的前置条件，因此这里直接透传，
        // 不排序、也不得重排。
        val chapters = ChapterSplitter.split(paragraphs)

        return ParsedBook(
            meta = BookMeta(
                title = file.nameWithoutExtension,
                format = BookFormat.TXT,
                charset = charset.name(),
            ),
            chapters = chapters,
            blocks = blocks,
        )
    }

    private fun requireWithinSizeLimit(file: File) {
        val size = file.length()
        // `>` 而不是 `>=`：恰好等于上限的书应当放行。
        if (size > maxFileSizeBytes) {
            throw BookTooLargeException(
                fileName = file.name,
                actualBytes = size,
                limitBytes = maxFileSizeBytes,
            )
        }
    }

    /**
     * 有空行时按空行分段；整篇没有空行时（很多中文 TXT 是这样）退化为按行分段。
     *
     * 判据是"空行模式切出的段数 > 1"，即**只要全篇存在哪怕一个空行**就走空行模式。
     * 这在混排文本上会选错：整篇每行一段、但中间偶然夹了一个空行的 TXT，会被切成
     * 两个巨型段落而不是逐行段落。真实 TXT 里两种风格通常不混用，故先接受这个取舍；
     * 若要改进，应改成比较两种模式的段数/段长分布，而不是看有没有空行。
     */
    private fun splitParagraphs(text: String): List<String> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val byBlankLine = normalized.split(Regex("\n\\s*\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (byBlankLine.size > 1) return byBlankLine

        return normalized.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun File.readBytesUpTo(max: Int): ByteArray = inputStream().use { input ->
        val size = minOf(max.toLong(), length()).toInt()
        val buf = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buf, read, size - read)
            if (n <= 0) break
            read += n
        }
        if (read == size) buf else buf.copyOf(read)
    }
}
