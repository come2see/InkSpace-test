package tech.illusion.inkspace.book

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.charset.Charset

class CharsetDetectorTest {

    private val sample = "第一章 风雪山神庙。林冲提着花枪，挑着酒葫芦，踏着那瑞雪，迎着北风，飞也似奔到草料场。"

    @Test
    fun `detects GBK encoded chinese text`() {
        val bytes = sample.toByteArray(Charset.forName("GBK"))
        val detected = CharsetDetector.detect(bytes)
        // GBK 与 GB18030 是同族，探测器可能返回任一个，两者都能正确解码 GBK 字节
        assertEquals(sample, String(bytes, detected))
    }

    @Test
    fun `detects UTF-8 encoded chinese text`() {
        val bytes = sample.toByteArray(Charsets.UTF_8)
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(bytes))
    }

    @Test
    fun `detects BOM-marked UTF-8 as UTF-8`() {
        // 注意：detect 只判编码，不剥 BOM。解码后首位仍是 U+FEFF，
        // 剥 BOM 由读取/解析层（TxtParser.parse 的 removePrefix）负责。
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val bytes = bom + sample.toByteArray(Charsets.UTF_8)
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(bytes))
    }

    @Test
    fun `detects UTF-16LE with BOM`() {
        // 真实世界的 UTF-16 文本文件都带 BOM（记事本、PowerShell 重定向等都会写），
        // 探测器也正是靠 BOM 认出 UTF-16 的，所以这里按真实文件形态构造输入。
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val bytes = bom + sample.toByteArray(Charsets.UTF_16LE)
        val detected = CharsetDetector.detect(bytes)
        assertEquals(Charsets.UTF_16LE, detected)
        // BOM 同样不剥，去掉首位 U+FEFF 后应逐字还原
        assertEquals(sample, String(bytes, detected).removePrefix("\uFEFF"))
    }

    @Test
    fun `falls back to UTF-8 for empty input`() {
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(ByteArray(0)))
    }

    @Test
    fun `falls back to UTF-8 for pure ascii`() {
        assertEquals(Charsets.UTF_8, CharsetDetector.detect("hello world".toByteArray()))
    }

    @Test
    fun `bomless UTF-16 falls back to UTF-8 rather than guessing`() {
        // 这是**有意的安全回落**，不是缺口。别改成「顺手支持一下无 BOM UTF-16」：
        // 1. 猜它需要基于字节分布的启发式，而该启发式与 GBK 真的会冲突——实测短 GBK 片段
        //    「山神庙记」按 UTF-16BE 解码「像正文」占比达 1.00，会被整段解成乱码。
        //    GBK 是中文 TXT 里最常见、最不能出错的编码，拿它换罕见格式，风险方向是反的。
        // 2. 无 BOM 的 UTF-16 文本文件在真实世界里近乎不存在——UTF-16 基本是 Windows
        //    生态的产物，而 Windows 上写 UTF-16 的工具都会写 BOM。下面这种字节序列是
        //    测试构造方式的产物，不是真实文件的形态。
        // 3. spec 第 5 章给的正解是让用户在阅读页手动切换编码、立即重排（M5 外观设置面板），
        //    而不是让探测器越猜越聪明。
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(sample.toByteArray(Charsets.UTF_16LE)))
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(sample.toByteArray(Charsets.UTF_16BE)))
    }

    @Test
    fun `does not mistake a short GBK snippet for UTF-16`() {
        // 上一条理由 1 的另一面：这段短到探测器给不出结论，回落必须是 UTF-8。
        // 将来若有人重新引入 UTF-16 猜测逻辑，这条会先炸。
        val bytes = "山神庙记".toByteArray(Charset.forName("GBK"))
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(bytes))
    }
}
