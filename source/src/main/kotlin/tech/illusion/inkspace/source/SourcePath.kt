package tech.illusion.inkspace.source

/**
 * 数据源无关的路径：一个 [rootId] 加一串 [segments]。
 *
 * 为什么不是 `String` 也不是 `java.io.File`：
 * - `File` 会把"本地文件系统"泄进 [FileSource] 的契约，M6 的 `SmbFileSource` 就无处安放
 *   （SMB 的路径是 share + 相对路径，没有 `File` 能表达）。
 * - 单个 `String` 要靠分隔符约定，而分隔符本身是平台口径（`/` vs `\`）。拆成 [segments]
 *   之后**根本不存在分隔符**，于是也不存在"两个平台对同一个字符串解析出不同路径"这一族缺陷。
 *
 * [segments] 同时就是选择器的面包屑：第 n 层面包屑 = `segments.take(n)`。
 *
 * ### 路径穿越防护是构造期的 `require`，不是调用方的自觉
 * `verification-methodology.md` §4 规则 3：「护栏要可执行，只有散文的护栏不算护栏」。
 * 所以 `..` / `.` / 路径分隔符 / NUL 在**构造 [SourcePath] 的那一刻**就被拒，而不是等到
 * [LocalFileSource] 把它映射回 `File` 时才发现。差别在于：前者的异常指着造出坏路径的那行代码，
 * 后者指着一个离原因很远的 IO 失败。
 */
data class SourcePath(
    val rootId: String,
    val segments: List<String> = emptyList(),
) {
    init {
        require(rootId.isNotEmpty()) { "rootId 不能为空" }
        segments.forEachIndexed { index, segment ->
            require(segment.isNotEmpty()) {
                "路径 segment[$index] 为空：空 segment 在映射回 File 时会被静默吞掉"
            }
            require(segment != "." && segment != "..") {
                "路径 segment[$index] = \"$segment\"：禁止 . 与 ..（路径穿越）"
            }
            require(!segment.contains('/') && !segment.contains('\\')) {
                "路径 segment[$index] = \"$segment\" 含路径分隔符：" +
                    "segment 必须是单层名字，分隔由 segments 的结构表达"
            }
            require(!segment.contains('\u0000')) {
                "路径 segment[$index] 含 NUL：会被 native 层截断成另一条路径"
            }
        }
    }

    /** 面包屑里的显示名；根目录显示 [rootId]。 */
    val name: String get() = segments.lastOrNull() ?: rootId

    /** 下一层。名字的合法性由 `init` 的 `require` 复用检查，这里不重复写判据。 */
    fun child(name: String): SourcePath = copy(segments = segments + name)

    /** 上一层；已在根上则返回自身（面包屑点根目录不该抛异常）。 */
    fun parent(): SourcePath =
        if (segments.isEmpty()) this else copy(segments = segments.dropLast(1))
}
