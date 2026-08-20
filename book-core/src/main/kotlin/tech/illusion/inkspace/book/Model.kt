package tech.illusion.inkspace.book

/** 所有格式解析后收敛到的统一块流单元。`text` 的长度即该块在锚点坐标系中占据的字符数。 */
sealed interface Block {
    val text: String
}

data class Paragraph(override val text: String) : Block
data class Heading(val level: Int, override val text: String) : Block
data class Quote(override val text: String) : Block
data class CodeBlock(override val text: String) : Block

/** 图片不占字符，但占据一个块索引，这样锚点在图片前后仍能稳定表达。 */
data class ImageBlock(val ref: String) : Block {
    override val text: String get() = ""
}

enum class BookFormat { TXT, MARKDOWN, EPUB, PDF }

data class Chapter(val title: String, val startBlock: Int)

data class BookMeta(
    val title: String,
    val author: String? = null,
    val format: BookFormat,
    val coverPath: String? = null,
    /**
     * 字符集**探测结果**的名字（`Charset.name()`），仅供展示与诊断。
     *
     * ### ⚠️ **不得**持久化后用于解码正文
     *
     * 这个值取决于**探测时看了多少字节**，因此同一本书在 [BookParser.parseMeta] 与
     * [BookParser.parse] 上可以不同：`TxtParser.parseMeta` 只喂头部 4096 字节，`parse` 喂全文，
     * 于是"头部纯 ASCII、中文只在正文里"的书前者给 `UTF-8`、后者给 `GB18030`。**以 `parse`
     * 那份为准**（它看到的信息更多）。
     *
     * 把 `parseMeta` 那份存下来、下次开书时拿它去 `String(bytes, charset)`，就是用一个"只看了
     * 开头"的猜测解全书：**整本乱码，而且不报错**。当前 `BookEntity` 没有 charset 列，所以这条
     * 在结构上不可达——**但那是巧合，不是防线**，M2 的书库表一旦想缓存编码就会踩上。
     *
     * 真要缓存，缓存的必须是 `parse` 那一份，并且和"用户手动切换编码"（spec 第 5 章的正解）
     * 走同一个字段。
     */
    val charset: String? = null,
)

data class ParsedBook(
    val meta: BookMeta,
    val chapters: List<Chapter>,
    val blocks: List<Block>,
)
