package tech.illusion.inkspace.book

import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * 所有格式的统一解析契约。新增格式 = 新增一个实现，上层零改动。
 */
interface BookParser {
    /**
     * 依据文件头内容判断能否解析，**不看扩展名**——网络来源的文件扩展名经常是错的。
     *
     * 只回答"这是不是本实现负责的格式"，**不回答"这本书收不收"**。体积过大之类的
     * 收编策略由 [parseMeta] / [parse] 用 [BookTooLargeException] 表达，理由见
     * `TxtParser.sniff` 的说明：让 sniff 因为大小返回 false，用户会看到假的失败原因
     * （"格式不支持"），而真正的原因是文件太大。
     *
     * ### ⚠️ 调用方契约：**必须在 [parse] 之前调用它，并把 `false` 变成一个错误态**
     *
     * [parse] **不负责**判定格式，也不保证在非文本输入上抛异常：`TxtParser.parse` 会把不可解码
     * 字节换成 U+FFFD，而 U+0000 **在 Kotlin 的 `trim()` 口径下**不算空白字符、活过
     * `trim`/`filter`（这句话只在这个口径下成立，理由与反例见 `TxtParser.splitParagraphs`
     * 的 KDoc），于是一个 NUL 密集的二进制改名成 `.txt` 会被解析成**一本乱码书**
     * （上游那**一个**样本实测 608 块 / 4 个"第 N 节"——那两个数是**那个样本**的性质，
     * 不是判据，别处不复算），一路开到阅读页，没有任何错误信号。所以"格式不支持"这个分类
     * 只能由本方法给出——spec 第 5 章要求解析失败必须分类，这就是其中一类。
     *
     * ⚠️ 但 `false` 本身**不等于"格式不支持"**：本方法的实现可以为别的原因返回 `false`
     * （`TxtParser.sniff` 的第一行就为"不是普通文件"和"零字节"各返回一次），而 `Boolean`
     * 携带不了"为什么"。要给用户分类的调用方必须自己把这些成因分开，见
     * `AppNavigator.whyItCannotBeOpened`。
     *
     * 拒收时抛 [UnsupportedBookFormatException]（消息面向用户，可直接展示）。
     * 生产实现见 `AppNavigator.open`；哨兵见 `:app` 的
     * `aBinaryFileRenamedToTxtIsRejectedAsNotAText`。
     */
    fun sniff(file: File): Boolean

    /**
     * 快路径：导入时调用，只取书库卡片需要的元数据。
     *
     * ⚠️ 返回的 [BookMeta.charset] **允许与 [parse] 那一份不同**：实现可以只探测文件头
     * （`TxtParser` 就只看 4096 字节），而 [parse] 看全文。以 [parse] 的为准，本方法这份
     * 只用于书库卡片展示，**不得**持久化后用于解码正文。完整论证见 `TxtParser.parseMeta`
     * 与 [BookMeta.charset]。
     *
     * @throws BookTooLargeException 实现拒收这本书时抛出。导入阶段就要失败——书库里
     *   多一张永远打不开的卡片，比当场报错更糟。
     */
    fun parseMeta(file: File): BookMeta

    /**
     * 慢路径：首次打开时调用，产出完整块流。
     *
     * @throws BookTooLargeException 实现拒收这本书时抛出。
     */
    fun parse(file: File): ParsedBook
}

/**
 * 书太大、超出解析器上限。
 *
 * 继承 [IOException]，这样上层已有的"文件打不开"处理路径能自然接住它；而独立的类型
 * 又让调用方可以单独识别，给出比通用 IO 错误更具体的提示。[message] 是面向用户的中文，
 * 可直接展示。
 */
class BookTooLargeException(
    /** 出问题的文件名（不含路径），用于用户可读的提示。 */
    val fileName: String,
    /** 文件实际字节数。 */
    val actualBytes: Long,
    /** 当前生效的上限字节数。 */
    val limitBytes: Long,
) : IOException(bookTooLargeMessage(fileName, actualBytes, limitBytes))

/**
 * [BookParser.sniff] 说"这不是我负责的格式"。
 *
 * 与 [BookTooLargeException] 一样继承 [IOException]（上层"文件打不开"的路径能自然接住）、
 * 一样自带面向用户的中文 [message]（可直接展示）。两者是 spec 第 5 章要求的"解析失败必须
 * 分类"里的**两个不同类**，消息刻意说不同的事：一个是"太大"，一个是"这不是文本文件"。
 *
 * 由 `BookParser.sniff` 的调用方抛出，而不是由 `sniff` 自己抛——`sniff` 的签名返回 `Boolean`，
 * 因为 M2 的导入通道要**遍历候选解析器**、逐个问"这是你的格式吗"，那里 `false` 不是错误。
 * 只有"所有解析器都说不是"才是错误，M1 里因为只有 `TxtParser` 一个实现，这两件事重合。
 *
 * [message] 里**刻意不带文件名**（[BookTooLargeException] 带）：展示层
 * `openFailureMessage` 已经拼了"无法打开《书名》："的前缀，而这句话本身没有"哪本书"之外的
 * 信息需要重复。[fileName] 仍然保留为字段，供 M2 的导入通道汇总"哪些文件被拒了"。
 */
class UnsupportedBookFormatException(
    /** 出问题的文件名（不含路径）。不进 [message]，理由见类 KDoc。 */
    val fileName: String,
) : IOException(
    "它看起来不是纯文本文件（内容不像文字）。InkSpace 现在只能打开 TXT，" +
        "请确认这个文件没有被改成 .txt，或先转换成纯文本再试。",
)

private fun bookTooLargeMessage(fileName: String, actualBytes: Long, limitBytes: Long): String =
    "《$fileName》有 ${humanSize(actualBytes)}，超过 InkSpace 单本 ${humanSize(limitBytes)} 的上限，" +
        "无法打开。请先把它拆成几个较小的文件再导入。"

/** 1MB 以上用 MB 显示，以下直接报字节——小文件报 "0.0 MB" 对用户毫无信息量。 */
private fun humanSize(bytes: Long): String =
    if (bytes >= 1024L * 1024L) {
        String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    } else {
        "$bytes 字节"
    }
