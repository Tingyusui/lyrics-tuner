// ============================================
// 【TextFiles.kt】读文本文件的**跨平台**编码兜底
//
// 【为什么需要它（三桌面兼容排查 2026-10-05 抓到的真 bug）】
//   工程里有三处 `File.readText()`（读 MOD 里的 config/谱面 JSON、.lrc 歌词）——
//   那个 API **不指定编码**，用的是 `Charset.defaultCharset()`：
//     · macOS / Linux（本机）默认 UTF-8 → 一直没暴露问题；
//     · **Windows 中文环境的默认是 GBK** → 读一个 UTF-8 的 .lrc / .json 就是满屏乱码 ✗
//   而歌词/谱面文件在真实世界里有三种常见编码：**UTF-8（无 BOM）**、**UTF-8 with BOM**（记事本另存）、
//   **UTF-16 LE/BE with BOM**（一些老工具），以及国内老歌词站的 **GBK**。所以不能只挑一种。
//
// 【策略：严格 UTF-8 → 失败再退回平台编码】
//   ① 有 BOM 就按 BOM 说的编码解（并且**去掉 BOM**，否则第一行会多一个不可见字符，
//      歌词第一句就会带上怪字符 —— 这是最常见的"导入歌词第一行坏了"的原因）；
//   ② 没 BOM 先按 **UTF-8 严格模式**解（非法字节直接报错，而不是悄悄替换成 U+FFFD）；
//   ③ 严格 UTF-8 失败 → 说明不是 UTF-8，退回**平台默认编码**（Windows 上是 GBK，正好救回老歌词）。
//   全程不抛异常：读文件失败/编码都不认时，退化成"能读多少读多少"，绝不因为编码问题让整个 MOD 打不开。
// ============================================
package tuner.io

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object TextFiles {

    /** 读文本文件（自动识别编码与 BOM；永不抛异常） */
    fun readAuto(file: File): String = runCatching { decodeAuto(file.readBytes()) }
        .getOrElse { String(file.readBytes(), Charset.defaultCharset()) }

    /** 字节 → 文本（自动识别编码与 BOM；永不抛异常） */
    fun decodeAuto(bytes: ByteArray): String = runCatching {
        // ① BOM 优先
        bomCharset(bytes)?.let { (cs, skip) ->
            return@runCatching String(bytes, skip, bytes.size - skip, cs)
        }
        // ② 严格 UTF-8
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrElse {
        // ③ 退回平台默认（Windows 中文 = GBK，救回老歌词）
        String(bytes, Charset.defaultCharset())
    }

    /** 认 BOM：返回（编码, 跳过字节数）；没有 BOM 返回 null */
    private fun bomCharset(b: ByteArray): Pair<Charset, Int>? = when {
        b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte() ->
            Charsets.UTF_8 to 3
        b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte() ->
            Charsets.UTF_16LE to 2
        b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte() ->
            Charsets.UTF_16BE to 2
        else -> null
    }
}
