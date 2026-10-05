// ============================================
// 【ModLoader.kt】银临茶舍 MOD（工作目录形态 / 部署形态）→ 加载结果
//
// 【用户需求】"我下了一个 mod 下来（文件夹 1201），直接加载 mod 吧，里面什么都有，
//   有动态歌词（rhyme.rachelres）的就直接预加载上去。"
// 【用户需求 2（2026-09-25）】"显然音频要 audio 啊，没有的话，你去找 base.rachel 的解析方法"
//
// 【MOD 是什么】（协议文档：rachel-ylcs/ylcs-kmp 的 ylcs-docs/docs/tool/mod.md）
//   · 工作目录形态 = 每首媒体一个以 ID 命名的目录，里面是若干 `.rachelres` 资源槽位；
//     `.rachelres` 只是槽位名，**内容仍是原始 JSON / 音频 / 图片字节**（不是加密容器）。
//   · 【部署形态】（1201 就是这种）= `base.rachel`（基础归档：config/audio/record/
//     background/lyrics 五项）+ 旁路的 `.rachelres`（rhyme/animation/video 等非基础资源）。
//     所以**没有 audio.rachelres 时要从 base.rachel（v5 归档）里把 audio 解出来**
//     （解析器见 RachelArchive.kt；本机实测 base.rachel 里第一个资源就是 audio 64MB）。
//
// 【资源槽位 → 本工程怎么用】
//   audio.rachelres          → ★ 原曲音频（用户点名要它；本工程"伴奏 + 琴声试听"）
//   accompaniment.rachelres  → 伴奏音频（audio 没有时退回用它）
//   config.rachelres         → MusicInfo JSON（id/name/singer/chorus 毫秒）→ 元信息
//   lyrics.rachelres         → LRC 逐行歌词 → 行级时间参考（逐句铺稿的数据源）
//   rhyme.rachelres          → 动态歌词/琴韵谱面（RhymeLyricsConfig）→ ★ 逐字时间 + 简谱，
//                              直接预加载成字帧（用户原话："直接预加载上去"）
//   record/background/animation/video.rachelres → 封面/背景/动画/视频，本工程不消费（报出来）
//
// 【纯函数】只读文件、解析、返回数据；不碰 TunerState（应用动作在 TunerState.openMod 里）。
// ============================================
package tuner.lyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File

// ============================================
// 【ModLoadResult】一个 MOD 工作目录的加载结果（全部字段可缺：能读多少读多少）
// ============================================
class ModLoadResult(
    val dir: File,                  // MOD 目录
    val id: String?,                // MusicInfo.id（应为目录名；以 config 内容为准）
    val name: String?,              // 歌名
    val singer: String?,            // 歌手
    val album: String?,             // 专辑
    val chorusMs: List<Long>,       // 副歌时间（毫秒；MusicInfo.chorus）
    val audioFile: File?,           // ★ 原曲音频（audio.rachelres）；null = 从 base.rachel 解出来（audioBytes）
    val audioBytes: ByteArray?,     // 从 base.rachel（v5 归档）解出的原曲音频字节
    val accompFile: File?,          // 伴奏轨（accompaniment.rachelres）——"纯人声 = 原曲 − 伴奏"要用
    val lyricsFile: File?,          // LRC 歌词（lyrics.rachelres）
    val rhymeFile: File?,           // 动态歌词/琴韵谱面（rhyme.rachelres）
    val skipped: List<String>,      // 检测到但本工程不消费的槽位（状态栏说明用）
    val audioFromArchive: Boolean,  // 音频是不是从 base.rachel 解出来的（状态栏说明用）
) {
    /** 有没有任何可加载的内容 */
    val isEmpty: Boolean get() = audioFile == null && audioBytes == null && lyricsFile == null && rhymeFile == null
}

// ============================================
// 【ModLoader】按槽位名扫描 MOD 工作目录（纯函数，可单测）
// ============================================
object ModLoader {

    // 【已知槽位】协议表格里的全部资源类型（扩展名都是 .rachelres）
    private val KNOWN = setOf(
        "config", "audio", "record", "background", "lyrics",
        "animation", "video", "rhyme", "accompaniment",
    )

    /** 扫描一个目录 → ModLoadResult；目录里既没有 .rachelres 也没有 base.rachel 时抛中文异常 */
    fun load(dir: File): ModLoadResult {
        if (!dir.isDirectory) throw LyricsImportException("这不是一个文件夹：${dir.name}")
        val slots = dir.listFiles { f -> f.isFile && f.extension == "rachelres" }
            ?.sortedBy { it.name } ?: emptyList()
        val baseArchive = File(dir, "base.rachel")
        if (slots.isEmpty() && !baseArchive.isFile) {
            throw LyricsImportException("这个文件夹里没有 .rachelres 资源也没有 base.rachel（MOD 要解包后的工作目录形态）：${dir.name}")
        }

        var id: String? = null
        var name: String? = null
        var singer: String? = null
        var album: String? = null
        var chorus = emptyList<Long>()
        var audio: File? = null          // audio 优先（原曲）
        var accompaniment: File? = null  // 伴奏（audio 没有时退回）
        var lyrics: File? = null
        var rhyme: File? = null
        val skipped = ArrayList<String>()

        for (f in slots) {
            val slot = f.nameWithoutExtension
            when (slot) {
                // 【config】MusicInfo JSON（UTF-8）：id/name/singer/album/chorus
                "config" -> {
                    val root = runCatching { Json.parseToJsonElement(tuner.io.TextFiles.readAuto(f)) }.getOrNull()
                    if (root is JsonObject) {
                        fun str(k: String) = (root[k] as? kotlinx.serialization.json.JsonPrimitive)?.content
                        id = str("id"); name = str("name"); singer = str("singer"); album = str("album")
                        chorus = (root["chorus"] as? JsonArray)
                            ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() }
                            ?: emptyList()
                    }
                }
                // 【audio = 原曲】用户点名"显然音频要 audio"；accompaniment = 伴奏（退回用）
                "audio" -> audio = f
                "accompaniment" -> accompaniment = f
                // 【lyrics】LRC 文本（行级时间参考）
                "lyrics" -> lyrics = f
                // 【rhyme】动态歌词/琴韵谱面（逐字时间 + 简谱 → 直接预加载字帧）
                "rhyme" -> rhyme = f
                else -> if (slot in KNOWN) skipped.add(slot)   // record/background/animation/video：不消费
            }
        }

        // ============================================================
        // 【音频三级回退】用户点名："显然音频要 audio 啊，没有的话，你去找 base.rachel"：
        //   ① audio.rachelres（原曲旁路文件）
        //   ② base.rachel（部署形态：原曲装在 v5 归档里）→ 用 RachelArchive 解出 audio 槽位
        //   ③ accompaniment.rachelres（伴奏）—— ★ 伴奏不是原曲的替代品，是最后的退路：
        //     有 base.rachel 就该用原曲（1201 就是这种：有 accompaniment.rachelres 也有
        //     base.rachel，但 base.rachel 里装着 64MB 的原曲 —— 用户要听的是原曲）。
        // ============================================================
        var audioBytes: ByteArray? = null
        var audioFromArchive = false
        if (audio == null && baseArchive.isFile) {
            // 原曲不在旁路文件里 → 从 base.rachel 归档解出 audio 槽位
            val media = RachelArchive.read(baseArchive).firstOrNull()
            audioBytes = media?.slots?.get("audio")
            audioFromArchive = audioBytes != null
        }
        val chosenAudio = audio ?: if (audioBytes == null) accompaniment else null

        if (chosenAudio == null && audioBytes == null && lyrics == null && rhyme == null) {
            throw LyricsImportException(
                "MOD 里没有可加载的内容（需要 audio/accompaniment、lyrics 或 rhyme 至少一项）：${dir.name}"
            )
        }
        return ModLoadResult(
            dir, id, name, singer, album, chorus,
            audioFile = chosenAudio,
            audioBytes = audioBytes,
            accompFile = accompaniment,          // 伴奏轨留给"纯人声 = 原曲 − 伴奏"
            lyricsFile = lyrics,
            rhymeFile = rhyme,
            skipped = skipped,
            audioFromArchive = audioFromArchive,
        )
    }
}
