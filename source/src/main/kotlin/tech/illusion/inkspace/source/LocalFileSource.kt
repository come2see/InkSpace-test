package tech.illusion.inkspace.source

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * `java.io.File` 上的 [FileSource]。排序与过滤都在这里，**判据不在**（见 [FileSource] 的 KDoc）。
 *
 * @param roots `rootId` → 本地目录。选择器左栏的每个分类各占一个 root（`下载` / `文档` /
 *   `整机浏览`），这样"这个 root 指向哪"是**接线期**的决定而不是散落在 UI 里的常量。
 * @param order [SourceEntry] 的最终顺序。M2 Task 6 会注入 `:book-core` 里那个判据；
 *   本模块自己的测试注入一个显式的 `(isDirectory desc, name 码位 asc)`。
 * @param openStream 打开读流的 seam。**存在的唯一理由是让 P3 那条哨兵可执行**：
 *   纯 JVM 下没法造出"文件在、`canRead()` 为真、读却抛 `EACCES`"这个 PICO OS 6 的真实状态，
 *   注入一个会抛 `FileNotFoundException` 的 opener 就能造出来。默认值是真实的
 *   [FileInputStream]，所以生产路径没有额外间接层。
 *
 * ### ⚠️ [copyTo] 的 TOCTOU（已知缺口，不修）
 * 源文件可能在 `length()` 与读完之间被换成更大的文件，于是 `MAX_FILE_SIZE_BYTES` 那道体积
 * 守卫就被绕过了。这与 `TxtParser` 的同一道守卫是**同构**的已知缺口
 * （`book-core-contracts.md` §5.2 末）。本轮不修，理由是导入的源是用户自己刚勾选的本地文件，
 * 攻击面等于"用户自己骗自己"。
 *
 * **但若将来改成直接解析 SAF / SMB 流**（不先复制落盘），守卫就必须改成**边读边计数**并在
 * 超限时中断——那时"先量一次再读"这个形状根本不成立，因为流没有可靠的 `length()`。
 */
class LocalFileSource(
    private val roots: Map<String, File>,
    private val order: Comparator<SourceEntry>,
    private val openStream: (File) -> InputStream = { FileInputStream(it) },
) : FileSource {

    /**
     * 列一层。
     *
     * 两条与"不存在"有关的决定：
     * - `listFiles()` 对"不存在的目录"和"不是目录"都返回 `null`。这里给**空列表**而不是抛异常
     *   —— 面包屑里的目录可能在用户浏览期间被删掉，那不是错误状态，是一个空目录。
     * - 隐藏项（`.` 开头）不出现。`.nomedia` / `.thumbnails` 之类对读者毫无意义，而
     *   Android 的外部存储里到处都是。
     */
    override suspend fun list(path: SourcePath): List<SourceEntry> {
        val dir = resolve(path)
        val children = dir.listFiles() ?: emptyList<File>().toTypedArray()
        return children
            .filter { !it.name.startsWith(".") }
            .map { child ->
                SourceEntry(
                    name = child.name,
                    isDirectory = child.isDirectory,
                    sizeBytes = if (child.isDirectory) 0L else child.length(),
                    lastModified = child.lastModified(),
                    path = path.child(child.name),
                )
            }
            .sortedWith(order)
    }

    override suspend fun open(path: SourcePath): InputStream = openStream(resolve(path))

    /**
     * 复制到 [dest]，返回写入的字节数。
     *
     * 形状是"先写同目录下的临时名，再 `renameTo`"。两个理由：
     * - **覆盖是原子的**：不会出现"旧文件已经被截断、新内容还没写完"的中间态。
     * - **失败不留半个文件**：任何异常都走 `runCatching { tmp.delete() }`，[dest] 从头到尾
     *   没被碰过。哨兵 `copyToLeavesNoPartialFileWhenTheSourceDisappearsMidway` 断的是
     *   **目标目录里一个文件都不剩**，而不只是 `!dest.exists()` ——后者对这个形状零鉴别力
     *   （dest 本来就一直不存在，清理写没写都绿）。
     */
    override suspend fun copyTo(path: SourcePath, dest: File): Long {
        val src = resolve(path)
        val parent = dest.parentFile ?: throw IOException("dest 没有父目录：$dest")
        parent.mkdirs()
        val tmp = File(parent, dest.name + ".inkspace-part")
        var written = 0L
        try {
            openStream(src).use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        // ★ 长度参数不能丢。buf 是复用的，`write(buf)` 会把上一轮的残留字节
                        // 一起写出去——最后那次短读尤其明显（200000 字节的用例里是 3392 vs 65536）。
                        // 这正是 ContentHashTest 里 `digest.update(buf)` 那个变异的同一形状，
                        // 而**只钉"两边相等"的断言抓不到它** ⇒ 哨兵钉的是外部算出的绝对哈希。
                        output.write(buf, 0, read)
                        written += read
                    }
                }
            }
            if (!tmp.renameTo(dest)) {
                // 同目录内的 rename 正常不会失败；失败时不要退化成"复制一遍"，那会丢掉原子性。
                throw IOException("renameTo 失败：$tmp -> $dest")
            }
        } catch (e: Throwable) {
            runCatching { tmp.delete() }
            throw e
        }
        return written
    }

    /**
     * ★ P3 哨兵所在。可读性**只**由一次真实读取尝试决定。
     *
     * 不用 `exists()` / `canRead()`：Task 1 在 PICO OS 6 上实测，未授予
     * `MANAGE_EXTERNAL_STORAGE` 时这两个方法对 `/sdcard/Download` 下的文件**都返回 `true`**，
     * 而 `readBytes()` 抛 `FileNotFoundException: EACCES`（`m2-preflight.md` §4 的表）。
     *
     * 读**一个字节**就够：`EACCES` 在 `FileInputStream` 构造期就抛，权限问题不需要读完整个文件。
     * 空文件读回 `-1` 而不抛 ⇒ 空文件是"可读"的（它确实读得动，只是没内容；
     * "空文件不能当书"是 Task 3 `BookRejection` 的判据，不是这里的）。
     */
    override suspend fun probeReadable(path: SourcePath): Boolean =
        try {
            openStream(resolve(path)).use { it.read() }
            true
        } catch (e: IOException) {
            false
        }

    /**
     * ★ 这个源**可以直接寻址**：把 [path] 映射成本地 `File`。
     *
     * ### 为什么它在 [LocalFileSource] 上而**不在** [FileSource] 上
     *
     * `BookParser.sniff` 与 `BookParser.parseMeta` 的签名都要 `java.io.File`，而 M2 的
     * `BookImporter` 有意把它们排在 [copyTo] **之前**（先判断、后复制，理由见 [copyTo] 的
     * KDoc "M6 墓碑"段）。那个顺序成立的**唯一**前提就是本方法存在。
     *
     * 把它放在契约上会让 M6 的 `SmbFileSource` 被迫实现一个它做不到的方法（SMB 的路径没有
     * `File` 能表达，见 [SourcePath] 的 KDoc），于是只能返回一个假的 `File` 或抛异常——
     * 前者会让 `sniff` 去读一个不存在的本地路径，后者把编译期的缺口推成运行期的崩溃。
     * 留在具体类上，M6 就必须在**编译期**面对"这个顺序在 SMB 上还成立吗"，那正是我们
     * 希望那时被追问的问题。
     *
     * 穿越防护已经在 [SourcePath] 的 `init` 里做完（`..` / 分隔符 / NUL 都进不来），
     * 所以本方法不做额外校验；未注册的 `rootId` 抛 `IllegalArgumentException`
     * （`BookImporter.importOne` 的兜底会把它记成一条失败，不会让整批崩掉）。
     *
     * ⚠️ 返回的 `File` **不代表文件存在、更不代表读得动**。可读性只能由 [probeReadable] 判定，
     * 见 [FileSource] KDoc 的 P3 段。
     */
    fun localFile(path: SourcePath): File = resolve(path)

    /**
     * [SourcePath] → [File]。穿越防护已经在 [SourcePath] 的 `init` 里做完了
     * （`..` / 分隔符 / NUL 都进不来），这里只需要认识 `rootId`。
     */
    private fun resolve(path: SourcePath): File {
        val root = roots[path.rootId]
            ?: throw IllegalArgumentException(
                "未知 rootId \"${path.rootId}\"；已注册：${roots.keys.sorted()}"
            )
        return path.segments.fold(root) { acc, segment -> File(acc, segment) }
    }

    private companion object {
        /** 64 KiB。与 `contentHash` 的流式循环同一档，好让两处的缓冲区边界用例共用同一个形状。 */
        const val COPY_BUFFER_BYTES = 64 * 1024
    }
}
