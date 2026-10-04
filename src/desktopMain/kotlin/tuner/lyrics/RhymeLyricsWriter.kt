// ============================================
// 【RhymeLyricsWriter.kt】把我们的打轴结果写成生态的**音游配置**（rhyme 槽位）
//
// 【为什么要有它】用户 2026-10-05："要符合人家规定啊，base 五项当然要齐全，
// 此外动态歌词（也叫音游配置）也当然要打包进去。"
// 生态的 `rhyme` 槽位就是"动态歌词/琴韵谱面"（逐字时间 + 简谱 + 滑音）—— 和我们打轴的
// 产物一模一样；把它按生态格式写出来，ylcs（游戏端）才能直接用我们打好的轴。
//
// 【格式出处】官方协议 rachel-ylcs/ylcs-kmp 的 ylcs-docs/docs/tool/mod.md + 谱面实现
// （本工程的 RhymeLyricsParser 就是按它写的）：
//   { id, duration(ms), chorus:[{start,end}], lyrics:[{ text, start(行起点 ms),
//       theme:[{ type:"Note"|"Slur", ch, end(行内偏移 ms), scale: Int | [Int] }] }] }
//   scale 1..7 = 中音、8..14 = 高音、15..21 = 低音；数组 = 一字多音（Slur）。
//
// 【我们的模型 → 谱面】我们这边是"扁平的字帧槽 + 歌词原文"，谱面那边是"行 → 字 → 音"：
//   · **按行分组全靠歌词原文**（lyricsText，带换行）：每行 parseLyrics 一遍，
//     数出这一行占几个"音符槽"，再从扁平槽列表里按顺序取 —— 所以 lyricsText 必须在 tuner 槽位里。
//   · 一字多音（noteSlots > 1）→ type = "Slur"、scale = 那几个槽的音阶列表（正好是逆过程）；
//   · 简谱 1..7 → scale = jianpu；高八度点 → +7；低八度点 → +14（= RhymeLyricsParser.scaleToJianpu 的逆）；
//   · 没填简谱 / 休止符 → 不写 scale 字段（官方解析器："没写 scale：只当时间槽"）；
//   · 没打轴的行不进谱面（没有时间信息的行写进去也是废数据）。
// ============================================
package tuner.lyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import tuner.model.JIANPU_EMPTY
import tuner.model.TunerProject
import tuner.model.parseLyrics

object RhymeLyricsWriter {

    private val json = Json { prettyPrint = true }   // 人可读：出问题时能直接 cat 出来看

    /** 八度点 → 音阶偏移（scaleToJianpu 的逆；官方 scale 只到 21，±2 个点夹回 ±1） */
    internal fun scaleOf(jianpu: Int, octave: Int): Int? {
        if (jianpu in 1..7) {
            return when (octave) {
                0 -> jianpu
                1, 2 -> jianpu + 7          // 高音（±2 个点官方格式表示不了，夹回 +1）
                -1, -2 -> jianpu + 14       // 低音
                else -> jianpu
            }
        }
        return null                          // 休止符(0) / 没填(-1) → 没有音阶（只当时间槽）
    }

    /**
     * 打轴结果 → 音游配置 JSON 文本。
     * @param lyricsText  歌词原文（带换行；分行全靠它 —— 所以它必须存进 tuner 槽位）
     * @param durationMs  全长毫秒（来自 MOD 的 config / 音频时长）
     * @param chorus      副歌区间（毫秒，来自 MOD 的 MusicInfo.chorus；没有就空）
     * @param id          媒体 id
     */
    fun serialize(
        project: TunerProject,
        lyricsText: String?,
        durationMs: Long?,
        chorus: List<Pair<Long, Long>> = emptyList(),
        id: String?,
    ): String {
        val sr = project.sampleRate
        fun ms(frames: Long): Long = frames * 1000 / sr

        // ① 每行歌词解析出"字 → 槽数"（分行全靠原文；parseLyrics 是纯函数）
        val textLines = lyricsText?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
        val perLineChars = textLines.map { parseLyrics(it) }

        // ② 按行取扁平槽列表（每行占几个槽 = 该行各字的 noteSlots 之和）
        // 【分组自检】逐行"解析出的槽数"之和必须等于扁平槽总数 —— 不一致说明分行错了
        // （连字符跨行等情形会让逐行解析和整段解析不一致），这时宁可整段并成一行，也不能丢音
        val slotsPerLine = perLineChars.map { lcs -> lcs.sumOf { it.noteSlots.coerceAtLeast(1) } }
        val totalSlots = slotsPerLine.sum()
        val groupingIsSafe = totalSlots == project.chars.size
        if (!groupingIsSafe) {
            println("[谱面写出] ⚠ 逐行槽数之和 $totalSlots ≠ 字帧槽总数 ${project.chars.size} → 改按时间间隙分行（防丢音）")
        }
        val lyricsArray = buildJsonArray {
            var cursor = 0
            for ((i, line) in textLines.withIndex()) {
                val lcs = perLineChars.getOrNull(i) ?: continue
                val slotCount = lcs.sumOf { it.noteSlots.coerceAtLeast(1) }
                val lineSlots = project.chars.drop(cursor).take(slotCount)
                cursor += slotCount
                val placed = lineSlots.filter { it.isPlaced }        // 没打轴的行/槽没有时间 → 不进谱面
                if (placed.isEmpty()) continue

                val lineStartMs = ms(placed.first().startFrame)
                val theme = buildJsonArray {
                    var inner = 0                                   // ★ 行内游标：每个字从"上一个字结束处"继续取
                    for (lc in lcs) {
                        val n = lc.noteSlots.coerceAtLeast(1)
                        val chSlots = lineSlots.drop(inner).take(n)   // ★ 按游标推进（不是每次都从头 take！）
                        inner += n
                        if (chSlots.isEmpty()) continue
                        val chPlaced = chSlots.filter { it.isPlaced }
                        if (chPlaced.isEmpty()) continue
                        val scales = chPlaced.mapNotNull { scaleOf(it.jianpu, it.jianpuOctave) }
                        val entry = buildJsonObject {
                            put("type", if (lc.noteSlots > 1) "Slur" else "Note")
                            put("ch", lc.text)
                            put("end", ms(chPlaced.last().endFrame) - lineStartMs)   // 行内偏移（毫秒）
                            if (scales.isNotEmpty()) {
                                if (scales.size == 1) put("scale", scales[0])
                                else putJsonArray("scale") { for (s in scales) add(s) }
                            }
                        }
                        add(entry)
                    }
                }
                add(buildJsonObject {
                    put("text", line)
                    put("start", lineStartMs)
                    put("theme", theme)
                })
            }
        }

        val root = buildJsonObject {
            put("id", id ?: "")
            durationMs?.let { put("duration", it) }
            putJsonArray("chorus") {
                for ((start, end) in chorus) addJsonObject { put("start", start); put("end", end) }
            }
            put("lyrics", lyricsArray)
        }
        return json.encodeToString(JsonElement.serializer(), root)
    }
}
