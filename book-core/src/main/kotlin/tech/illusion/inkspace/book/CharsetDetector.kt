package tech.illusion.inkspace.book

import org.mozilla.universalchardet.UniversalDetector
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlin.math.abs

/**
 * 探测文本字节的字符集。探测不出结果时回落到 UTF-8。
 *
 * 三层策略：
 * 1. juniversalchardet 给出结论就采信（中文书最常见的 GB18030 / UTF-8 都走这条）。
 * 2. 它把纯 ASCII 报成 US-ASCII；ASCII 是 UTF-8 的严格子集，逐字节解码结果相同，
 *    统一归一成 UTF-8，下游只需处理一种「默认编码」。
 * 3. 它对 UTF-16 只认 BOM（实测无 BOM 的 UTF-16LE/BE 一律返回 null），
 *    所以无结论时再用 NUL 字节做一次 UTF-16 嗅探，见 [sniffBomlessUtf16]。
 */
object CharsetDetector {

    fun detect(bytes: ByteArray): Charset {
        if (bytes.isEmpty()) return Charsets.UTF_8

        val name = rawDetect(bytes)
        if (name.isNullOrBlank()) return sniffBomlessUtf16(bytes) ?: Charsets.UTF_8

        val charset = runCatching { Charset.forName(name) }.getOrNull() ?: return Charsets.UTF_8
        // 用 Charset 相等而不是字符串比较，顺带覆盖 "ASCII"/"ANSI_X3.4-1968" 等别名。
        return if (charset == StandardCharsets.US_ASCII) Charsets.UTF_8 else charset
    }

    private fun rawDetect(bytes: ByteArray): String? {
        val detector = UniversalDetector(null)
        detector.handleData(bytes, 0, bytes.size)
        detector.dataEnd()
        val name = detector.detectedCharset
        detector.reset()
        return name
    }

    /**
     * 无 BOM 的 UTF-16 嗅探，分两步：先判断「是不是 UTF-16」，再判断「哪个字节序」。
     *
     * 第一步用 NUL 字节：UTF-8 / GBK / GB18030 / Big5 的正文永远不含 NUL，而 UTF-16 文本
     * 只要出现任何 U+0000..U+00FF 的字符（换行、空格、数字、西文标点——真实书籍必然有）
     * 就会产生 NUL。注意 NUL 的下标奇偶**不能**用来区分字节序：LE 下 U+0020 的 NUL 落在
     * 奇数位，而 U+4E00（「一」）的 NUL 落在偶数位，两种情况在中文里都很常见。
     *
     * 第二步按两个字节序各解码一次，比较「解码结果有多像人类文本」（见 [plausibility]）。
     * 猜错字节序会把高低字节对调，得到的码位散落在未分配区、私用区、代理区，得分很低。
     *
     * 只有在最高分足够高、且两个字节序差距足够大时才下结论；否则返回 null 让上层回落
     * UTF-8——宁可漏报也不误报。
     */
    private fun sniffBomlessUtf16(bytes: ByteArray): Charset? {
        if (bytes.size < 4 || bytes.size % 2 != 0) return null
        if (bytes.none { it == ZERO }) return null

        val le = plausibility(bytes, Charsets.UTF_16LE)
        val be = plausibility(bytes, Charsets.UTF_16BE)
        if (maxOf(le, be) < MIN_PLAUSIBILITY) return null
        if (abs(le - be) >= MIN_MARGIN) return if (le > be) Charsets.UTF_16LE else Charsets.UTF_16BE
        return nulParityHint(bytes)
    }

    /**
     * 两个字节序都「像正文」时的兜底：看 NUL 落在奇数位还是偶数位。
     *
     * 纯西文的 UTF-16 正是这种情况（实测 LE 1.00 / BE 0.95，差距不足以判定），
     * 而它每个字符都产生一个 NUL：LE 全落奇数位，BE 全落偶数位，信号非常干净。
     * 中文正文里 U+xx00 类汉字（如「一」U+4E00）会在 LE 下贡献偶数位 NUL，所以这里
     * 要求一侧至少是另一侧的 3 倍才下结论——中文那条路本来就由得分判定，不靠这里。
     */
    private fun nulParityHint(bytes: ByteArray): Charset? {
        var nulAtEven = 0
        var nulAtOdd = 0
        for (i in bytes.indices) {
            if (bytes[i] == ZERO) {
                if (i % 2 == 0) nulAtEven++ else nulAtOdd++
            }
        }
        return when {
            nulAtOdd > 0 && nulAtOdd >= PARITY_RATIO * nulAtEven -> Charsets.UTF_16LE
            nulAtEven > 0 && nulAtEven >= PARITY_RATIO * nulAtOdd -> Charsets.UTF_16BE
            else -> null
        }
    }

    /** 按 [charset] 解码后，「像正文的字符」占比；解不出来记 0。 */
    private fun plausibility(bytes: ByteArray, charset: Charset): Double {
        val decoded = strictDecode(bytes, charset) ?: return 0.0
        if (decoded.isEmpty()) return 0.0
        return decoded.count { it.isPlausibleTextChar() }.toDouble() / decoded.length
    }

    /** 未分配码位、私用区、落单代理、以及 \t\n\r 之外的控制字符，都不该出现在正文里。 */
    private fun Char.isPlausibleTextChar(): Boolean {
        if (this == '\t' || this == '\n' || this == '\r') return true
        if (isSuspiciousControl()) return false
        if (!Character.isDefined(this)) return false
        return when (Character.getType(this)) {
            Character.PRIVATE_USE.toInt(),
            Character.SURROGATE.toInt(),
            Character.UNASSIGNED.toInt(),
            -> false
            else -> true
        }
    }

    /** 严格解码；遇到非法字节序列返回 null，而不是塞入 U+FFFD。 */
    private fun strictDecode(bytes: ByteArray, charset: Charset): String? {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }

    /** \t \n \r 之外的 C0/C1 控制字符——正文里不该出现，出现说明猜错了字节序或根本不是文本。 */
    private fun Char.isSuspiciousControl(): Boolean =
        this != '\t' && this != '\n' && this != '\r' &&
            (this < ' ' || this in '\u007F'..'\u009F')

    private const val ZERO: Byte = 0

    /** 胜出字节序至少要有这么高的「像正文」占比。 */
    private const val MIN_PLAUSIBILITY = 0.95

    /** 两个字节序的得分差距小于这个值就认为分不清，改看 NUL 落点。 */
    private const val MIN_MARGIN = 0.20

    /** NUL 奇偶兜底所需的悬殊倍数。 */
    private const val PARITY_RATIO = 3
}
