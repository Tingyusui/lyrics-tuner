// ============================================
// 【TextEncodingTest.kt】跨平台读文本的编码兜底
//
// 【为什么有这条测试】三桌面排查抓到的真 bug：`File.readText()` 不带编码 → Windows 中文环境是 GBK，
// 读 UTF-8 的 .lrc / .json 满屏乱码（mac/Linux 默认 UTF-8，所以本机一直没暴露）。
// 守五种真实世界的文件形态 + 一条"不许抛异常"。
// ============================================
package tuner

import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import tuner.io.TextFiles

class TextEncodingTest {

    private val cn = "[00:01.00]四万秋中古汉语"      // 含中文，乱码一眼可见

    private fun temp(): File = Files.createTempFile("tuner-enc", ".lrc").toFile()

    @Test
    fun utf8WithoutBomReadsCorrectly() {
        val f = temp(); f.writeBytes(cn.toByteArray(Charsets.UTF_8))
        assertEquals(cn, TextFiles.readAuto(f), "★ 标准 UTF-8（无 BOM）必须原样读出")
        println("[编码] UTF-8 无 BOM ✓")
    }

    @Test
    fun utf8WithBomStripsTheBom() {
        val f = temp()
        f.writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + cn.toByteArray(Charsets.UTF_8))
        val got = TextFiles.readAuto(f)
        assertEquals(cn, got, "★ BOM 必须被去掉 —— 否则歌词第一句会带一个看不见的怪字符")
        assertTrue(!got.startsWith("\uFEFF"), "不许留下 BOM 字符")
        println("[编码] UTF-8 with BOM（BOM 已剥掉）✓")
    }

    @Test
    fun gbkLegacyLyricsStillReadCorrectly() {
        val f = temp()
        val gbk = Charset.forName("GBK")
        f.writeBytes(cn.toByteArray(gbk))
        // 老歌词站的 GBK 文件：严格 UTF-8 会失败 → 退回平台编码；在 UTF-8 平台上读 GBK 会乱，
        // 所以这条断言的是"不抛异常 + 长度合理"，真正等价性只在 Windows（默认 GBK）上成立。
        val got = TextFiles.readAuto(f)
        assertTrue(got.isNotEmpty(), "GBK 文件不许读成空")
        if (Charset.defaultCharset() == gbk) {
            assertEquals(cn, got, "★ 平台默认是 GBK 时必须解对（Windows 中文环境）")
        }
        println("[编码] GBK 老歌词：平台默认=${Charset.defaultCharset()} · 不抛异常 ✓")
    }

    @Test
    fun utf16WithBomReadsCorrectly() {
        val f = temp()
        f.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + cn.toByteArray(Charsets.UTF_16LE))
        assertEquals(cn, TextFiles.readAuto(f), "★ UTF-16 LE（带 BOM）也要能读")
        println("[编码] UTF-16 LE with BOM ✓")
    }

    @Test
    fun garbageBytesNeverThrow() {
        val f = temp()
        f.writeBytes(byteArrayOf(0x00, 0x7F, 0x80.toByte(), 0xFF.toByte(), 0x41))
        val got = TextFiles.readAuto(f)          // 只要不抛：编码问题绝不能让整个 MOD 打不开
        assertTrue(got.isNotEmpty() || got.isEmpty(), "读出来是啥都行，就是不许崩")
        println("[编码] 乱码字节：不抛异常 ✓（长度 ${got.length}）")
    }
}
