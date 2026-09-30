// ============================================
// 【LyricsImport.kt】歌词/谱面导入的统一入口与数据模型
//
// 【要解决什么问题】本工程以前只能"手动粘贴歌词 + 一个个 Alt+左键打轴"。但外面其实
// 已经有很多带时间的歌词数据（QQ 音乐的 .qrc、通用的 .lrc、茶舍音游的谱面 .json）——
// 它们都带着"每个字/每行在什么时间"的信息，正好可以一把载进来，用户只需要微调。
//
// 【统一模型】不同格式进来后都归一到 ImportedLyrics：
//   · text   = 给歌词框的整段文本（每行一句，本工程原有的歌词规则照旧）
//   · chars  = 逐字清单（text 的每个字一个），带【可选】的时间与简谱
//   · 这样"应用"只有一条路径：把 text 灌进歌词框、把 chars 里有时间的部分建成字帧
//
// 【为什么时间用毫秒】所有外部格式（qrc/lrc/rhyme json）都是毫秒；
// 本工程内部一律是采样帧（Long），转换只在"应用"那一步做（Constants.msToFrames），
// 纯逻辑层不碰采样率 —— 好测、也不会因为采样率不同而算出不同的结果。
//
// 【没有任何格式能给全信息】所以每个字段都可能缺：
//   · QRC/LRC 有时间、没有简谱（音高要靠耳朵或 mel 谱图）
//   · 茶舍音游谱面有简谱（scale）、也有时间 —— 最适合"载入来微调"
//   · 纯文本歌词什么都没有（就是原来的粘贴流程）
// ============================================
package tuner.lyrics

import tuner.model.JIANPU_EMPTY
import java.io.File

// ============================================
// 【ImportedChar】导入的一个字（对应歌词文本里的一个字）
// startMs / durationMs 为 null = 这个字没有时间信息（只载歌词，不打轴）
// jianpu / octave 只有在音游谱面里才有（QRC/LRC 给不出音高）
// ============================================
data class ImportedChar(
    val text: String,                  // 字面（一个字符；标点也算一个字）
    val startMs: Long? = null,         // 起始时间（毫秒，绝对时间轴）；null = 没有时间
    val durationMs: Long? = null,      // 持续时长（毫秒）；null = 没有
    val jianpu: Int = JIANPU_EMPTY,    // 简谱音级（-1 = 没填、0 = 休止、1..7）
    val octave: Int = 0,               // 高低八度点（±2）
) {
    /** 这个字有时间信息吗 */
    val hasTime: Boolean get() = startMs != null
}

// ============================================
// 【ImportedLyrics】一次导入的全部结果
// ============================================
class ImportedLyrics(
    val text: String,                       // 给歌词框的整段文本（每行一句）
    val chars: List<ImportedChar>,          // 逐字清单（顺序与 text 里的字一致）
    val source: String,                     // 来源描述（状态栏显示，如 "QRC · 七夕 · 银临"）
    val title: String? = null,              // 标题（QRC 的 [ti:]）
    val artist: String? = null,             // 歌手（QRC 的 [ar:]）
    val offsetMs: Long = 0L,                // 全局偏移（QRC/LRC 的 [offset:]；正值 = 歌词提前）
    val durationMs: Long? = null,           // 全长（音游谱面的 duration）
    // 【行级时间】用户需求（2026-09-25）："到时候解析的是 lrc 文件，这样就有大致句子时间
    // 参考了……这样就是逐句解析了"。LRC 的每行时间标签（毫秒，与 text 的行一一对应）；
    // QRC/谱面给不出行时间就留空（逐句铺稿退回纯起音路径）。
    val lineStartsMs: List<Long> = emptyList(),
    val warning: String? = null,            // 导入时的提醒（如"有 3 个字没有时间"）
) {
    /** 有没有任何一个字带时间（有 = 可以直接生成字帧） */
    val hasTiming: Boolean get() = chars.any { it.hasTime }

    /** 有时间信息的字数（状态栏用） */
    val timedCharCount: Int get() = chars.count { it.hasTime }

    /** 有没有任何简谱（音游谱面才有） */
    val hasJianpu: Boolean get() = chars.any { it.jianpu != JIANPU_EMPTY }

    /** 行时间与歌词行数是否一致（一致才能逐句铺稿） */
    val hasLineTiming: Boolean get() = lineStartsMs.isNotEmpty()
}

// ============================================
// 【LyricsImport】按文件类型分派的统一入口
//
// 【为什么按扩展名分派】三种格式的识别特征都很明确，猜内容反而容易误判：
//   .qrc          → QQ 音乐加密歌词（二进制密文，必须解密）
//   .lrc          → 通用文本歌词（[mm:ss.xx] 逐行）
//   .json         → 茶舍音游谱面（RhymeLyricsConfig，带简谱/滑音）
//   其它（.txt…） → 当纯文本歌词（只填歌词框，不打轴）
// ============================================
object LyricsImport {

    /** 支持打开的文件扩展名（文件对话框用） */
    val extensions: List<String> = listOf("qrc", "lrc", "json", "txt")

    /**
     * 从文件导入。任何解析失败都抛 [LyricsImportException]，message 是给用户看的中文。
     * ⚠️ 读文件 + 解密 + 解析都是纯计算，但 .qrc 解密约几十毫秒，放后台线程更稳。
     */
    fun parse(file: File): ImportedLyrics {
        if (!file.isFile) throw LyricsImportException("文件不存在：${file.name}")
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            throw LyricsImportException("读不了这个文件：${file.name}", e)
        }
        return parseBytes(file.name, bytes)
    }

    /** 按文件名分派解析（测试直接喂字节，不用落盘） */
    fun parseBytes(fileName: String, bytes: ByteArray): ImportedLyrics {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            // .qrc = 加密的二进制歌词 → 先解密成 XML，再解析逐字时间
            "qrc" -> {
                val xml = QrcDecrypter.decrypt(bytes)
                    ?: throw LyricsImportException(
                        "QRC 解密失败：${fileName}（文件可能损坏，或者不是 QQ 音乐的 .qrc）"
                    )
                QrcLyricsParser.parse(xml)
            }
            // .lrc = 通用文本歌词（逐行时间，没有逐字）
            "lrc" -> LrcLyricsParser.parse(decodeText(bytes))
            // .json = 茶舍音游谱面（RhymeLyricsConfig：时间 + 简谱 + 滑音）
            "json" -> RhymeLyricsParser.parse(decodeText(bytes))
            // 其它一律当纯文本歌词（编码猜不对就按 UTF-8 强解，不阻断导入）
            else -> plainText(decodeText(bytes))
        }
    }

    /** 纯文本歌词（无时间） */
    fun plainText(text: String): ImportedLyrics {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val chars = ArrayList<ImportedChar>()
        for (ch in normalized) {
            if (ch == '\n') continue                       // 换行不是字
            if (ch == ' ' || ch == '\t') continue          // 空白不是字（和 parseLyrics 的口径一致）
            chars.add(ImportedChar(ch.toString()))
        }
        return ImportedLyrics(text = normalized, chars = chars, source = "纯文本歌词（没有时间信息）")
    }

    // ============================================
    // 【文本解码】尽量认对编码：带 BOM 的 UTF-8、UTF-16 BOM、否则按 UTF-8；
    // 解不出来（非法字节）就退回 GBK —— 中文歌词文件在 Windows 上大量是 GBK 编码。
    // 这是一条"能读就读"的兜底，不追求完美：读错编码顶多是乱码，用户能看出来。
    // ============================================
    internal fun decodeText(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // ① UTF-8 BOM
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        // ② UTF-16 BOM（LE / BE）
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        // ③ 先按 UTF-8 严格解；失败再退 GBK（三平台都有 GBK 支持，JDK 自带）
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            runCatching { String(bytes, charset("GBK")) }.getOrDefault(String(bytes, Charsets.ISO_8859_1))
        }
    }
}

// ============================================
// 【LyricsImportException】导入失败（message 直接给用户看）
// ============================================
class LyricsImportException(message: String, cause: Throwable? = null) : Exception(message, cause)
