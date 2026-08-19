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
     */
    fun sniff(file: File): Boolean

    /**
     * 快路径：导入时调用，只取书库卡片需要的元数据。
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
