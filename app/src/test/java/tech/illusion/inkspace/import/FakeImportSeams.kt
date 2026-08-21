package tech.illusion.inkspace.import

import tech.illusion.inkspace.book.BookFormat
import tech.illusion.inkspace.book.BookMeta
import tech.illusion.inkspace.book.BookParser
import tech.illusion.inkspace.book.ParsedBook
import tech.illusion.inkspace.source.FileSource
import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.source.SourcePath
import java.io.File
import java.io.InputStream

/**
 * [BookImporter] 的注入式 seam。**只造解析器与哈希这两个替身，`FileSource` 用真的**
 * （`LocalFileSource` + `TemporaryFolder`）——把 `copyTo` 也造假的话，"④ 排在 ③ 之后"
 * 这条顺序断言就没有可观测量了，因为"目标目录里有没有文件"这件事本身就是 `copyTo` 产生的。
 */

/**
 * 记录调用序列的假解析器。
 *
 * [log] 是**共享**的：多个 [RecordingParser] 写同一个列表，于是
 * `parserCandidatesAreTriedInOrderAndTheFirstMatchWins` 能断"被调用的序列恰为
 * `[p1.sniff, p2.sniff, p2.parseMeta]`"——只断"用了第二个的 meta"分不出"遍历"与
 * "先问第一个、失败就问第二个"之外的写法（比如"直接问最后一个"）。
 *
 * [parse] **故意抛**：导入路径一次都不该跑慢路径。这是那条 KNOWN LIMITATION
 * （`BlankBookFileException` 导入期检测不到）的**成因侧**哨兵——谁为了修那条边界而在导入期
 * 加上 `parse`，这里会立刻炸，而不是悄悄把 10 本书的导入变成 10 次全文解析。
 */
class RecordingParser(
    private val id: String,
    private val log: MutableList<String>,
    private val sniffResult: Boolean,
    private val metaOf: (File) -> BookMeta = {
        BookMeta(title = it.nameWithoutExtension, format = BookFormat.TXT)
    },
) : BookParser {

    override fun sniff(file: File): Boolean {
        log += "$id.sniff"
        return sniffResult
    }

    override fun parseMeta(file: File): BookMeta {
        log += "$id.parseMeta"
        return metaOf(file)
    }

    override fun parse(file: File): ParsedBook {
        log += "$id.parse"
        error("导入路径不得跑 parse（慢路径）。见 BookImporter 的 KNOWN LIMITATION 段")
    }
}

/**
 * `hashOf` 的探针：记录**每一次**被哈希的文件名，再委托给真实实现。
 *
 * [hashedFiles] 为空是 H-4（哈希在体积守卫之后）在导入侧唯一的可观测量——"超限文件被拒"
 * 这个结论本身对顺序零鉴别力，两种顺序都会得到 `Failed(BookTooLargeException)`。
 *
 * 记的是**名字**而不是次数：名字能同时钉住"算的是副本而不是源文件"
 * （副本在算哈希时还叫 `importing-…staged`）。源与副本内容相同 ⇒ 哈希也相同,
 * 所以只断哈希值对"算错了对象"零鉴别力。
 */
class HashProbe(private val delegate: (File) -> String) : (File) -> String {

    val hashedFiles = mutableListOf<String>()

    override fun invoke(file: File): String {
        hashedFiles += file.name
        return delegate(file)
    }
}

/**
 * **委托式**的 [FileSource] 探针：记录 `copyTo` / `probeReadable` 被调用的路径名，然后原样
 * 转给真实实现。**不是替身** —— 复制的真实语义（临时名、rename、字节数）全部保留。
 *
 * ### ★ 它存在的理由是一次实测：`finally` 的清理会**抹掉**顺序变异的证据
 *
 * "超限文件不得被复制"这条性质，原先只用「目标目录为空」来断。实测把 `parseMeta` 挪到
 * `copyTo` **之后**（也就是 spec §6 那个顺序）之后，那条断言**依然全绿**：副本确实被写出来了，
 * 但 `parseMeta` 抛异常后 `finally` 里的 `staged.delete()` 又把它删掉了，于是"目标目录为空"
 * 这个**末态**观测不到"中间发生过一次完整复制"。
 *
 * ⇒ 末态断言对这条顺序**零鉴别力**。真正的可观测量是"`copyTo` 有没有被调用过"，
 * 也就是 [copied]。这与 `hashOf` 探针（[HashProbe.hashedFiles]）是同一个形状：
 * **顺序断言要的是"这一步跑没跑"，不是"跑完之后盘上剩什么"。**
 */
class RecordingFileSource(private val delegate: FileSource) : FileSource {

    /** 每次 `copyTo` 的源路径名，按调用顺序。 */
    val copied = mutableListOf<String>()

    /** 每次 `probeReadable` 的源路径名，按调用顺序。 */
    val probed = mutableListOf<String>()

    override suspend fun list(path: SourcePath): List<SourceEntry> = delegate.list(path)

    override suspend fun open(path: SourcePath): InputStream = delegate.open(path)

    override suspend fun copyTo(path: SourcePath, dest: File): Long {
        copied += path.name
        return delegate.copyTo(path, dest)
    }

    override suspend fun probeReadable(path: SourcePath): Boolean {
        probed += path.name
        return delegate.probeReadable(path)
    }
}
