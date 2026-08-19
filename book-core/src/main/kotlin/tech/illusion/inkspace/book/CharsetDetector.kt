package tech.illusion.inkspace.book

import org.mozilla.universalchardet.UniversalDetector
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * 探测文本字节的字符集。探测不出结果时回落到 UTF-8。
 *
 * **能识别**：
 * - GBK / GB18030（简体中文 TXT 里最常见，探测器统一报 `GB18030`，可正确解码 GBK 字节）
 * - Big5（台港繁体 TXT 的主流编码，探测器实测返回 `BIG5`）。这份能力由 juniversalchardet
 *   白送，本类没有任何针对性代码；改动探测链路（加编码白名单、加名称映射、换探测库）时
 *   务必确认它还在，否则繁体书会整本乱码。由测试
 *   `detects Big5 encoded traditional chinese text` 锁定。
 * - UTF-8（带不带 BOM 都能识别；注意本类**不剥** BOM，见下）
 * - 带 BOM 的 UTF-16LE / UTF-16BE
 * - 纯 ASCII —— 归一为 UTF-8。探测器实测返回 `US-ASCII`，而 ASCII 是 UTF-8 的严格子集，
 *   逐字节解码结果相同，归一后下游只需处理一种「默认编码」。
 *
 * **不能识别**：无 BOM 的 UTF-16。这是**有意不支持**，不是遗漏：
 * 1. 猜测无 BOM UTF-16 需要基于字节分布的启发式，而该启发式与 GBK 的字节分布真的会冲突
 *    （实测：短 GBK 片段「山神庙记」按 UTF-16BE 解码「像正文」占比达 1.00）。GBK 是本项目
 *    TXT 场景里最常见、最不能出错的编码，拿它的识别率去换一个罕见格式，风险方向是反的。
 * 2. 无 BOM 的 UTF-16 文本文件在真实世界里近乎不存在。UTF-16 基本是 Windows 生态的产物，
 *    而 Windows 上写 UTF-16 的工具（记事本、PowerShell 重定向等）都会写 BOM。
 * 3. spec 第 5 章已给出这类失败的正解：探测不准时让用户在阅读页手动切换编码、立即重排。
 *    兜底是一个用户可见的开关（M5 外观设置面板），而不是让探测器越猜越聪明。
 *
 * 因此无 BOM 的 UTF-16 会回落 UTF-8（见测试
 * `bomless UTF-16 falls back to UTF-8 rather than guessing`）。M1 阶段这类书读不了，
 * 属于有意分期。
 *
 * **不负责剥 BOM**：`detect` 只返回 [Charset]。带 BOM 的 UTF-8 被识别为 UTF-8 后，
 * `String(bytes, UTF_8)` 首位仍会留下 U+FEFF（实测确认）。剥 BOM 是读取/解析层的责任，
 * 由 `TxtParser.parse` 的 `removePrefix("\uFEFF")` 接住。
 */
object CharsetDetector {

    fun detect(bytes: ByteArray): Charset {
        if (bytes.isEmpty()) return Charsets.UTF_8

        val detector = UniversalDetector(null)
        detector.handleData(bytes, 0, bytes.size)
        detector.dataEnd()
        val name = detector.detectedCharset
        detector.reset()

        if (name.isNullOrBlank()) return Charsets.UTF_8

        val charset = runCatching { Charset.forName(name) }.getOrNull() ?: return Charsets.UTF_8
        // 用 Charset 对象相等而不是字符串比较，顺带覆盖 "ASCII"/"ANSI_X3.4-1968" 等别名。
        return if (charset == StandardCharsets.US_ASCII) Charsets.UTF_8 else charset
    }
}
