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
    val charset: String? = null,
)

data class ParsedBook(
    val meta: BookMeta,
    val chapters: List<Chapter>,
    val blocks: List<Block>,
)
