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
    fun `strips UTF-8 BOM aware content correctly`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val bytes = bom + sample.toByteArray(Charsets.UTF_8)
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(bytes))
    }

    @Test
    fun `detects UTF-16LE`() {
        val bytes = sample.toByteArray(Charsets.UTF_16LE)
        assertEquals(sample, String(bytes, CharsetDetector.detect(bytes)))
    }

    @Test
    fun `falls back to UTF-8 for empty input`() {
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(ByteArray(0)))
    }

    @Test
    fun `falls back to UTF-8 for pure ascii`() {
        assertEquals(Charsets.UTF_8, CharsetDetector.detect("hello world".toByteArray()))
    }

    // --- 以下覆盖 juniversalchardet 无结论、由本地 UTF-16 嗅探接手的分支 ---

    @Test
    fun `detects UTF-16BE without BOM`() {
        val bytes = sample.toByteArray(Charsets.UTF_16BE)
        assertEquals(sample, String(bytes, CharsetDetector.detect(bytes)))
    }

    @Test
    fun `detects bomless UTF-16LE for ascii-only text`() {
        // 纯西文时 LE/BE 两种解码都「像正文」，靠 NUL 落点的奇偶兜底区分
        val text = "Chapter One\nIt was a bright cold day in April.\n"
        val bytes = text.toByteArray(Charsets.UTF_16LE)
        assertEquals(text, String(bytes, CharsetDetector.detect(bytes)))
    }

    @Test
    fun `does not mistake a short GBK snippet for UTF-16`() {
        // 这段太短，juniversalchardet 给不出结论；若嗅探只看「解码是否像正文」，
        // 它会被误判成 UTF-16BE。不含 NUL 字节这一条是防线所在。
        val bytes = "山神庙记".toByteArray(Charset.forName("GBK"))
        assertEquals(Charsets.UTF_8, CharsetDetector.detect(bytes))
    }
}
