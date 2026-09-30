// ============================================
// 【RhymeLyricsParser.kt】茶舍音游谱面数据（RhymeLyricsConfig）→ 导入结果
//
// 【数据结构】（来自 rachel-ylcs/ylcs-kmp：ylcs-app/mod/…/RhymeLyricsConfig.kt，"琴韵歌词"）
//
//   RhymeLyricsConfig { id, duration, chorus:[{start,end}], lyrics:[RhymeLine], offset }
//   RhymeLine        { text, start, theme:[RhymeAction] }
//   RhymeAction.Note { ch, end, scale: Byte }          ← 单音符
//   RhymeAction.Slur { ch, end, scale: List<Byte> }    ← 连音符（一字多音）
//
// 【scale 的编码】（上游注释原文）：
//     低音 1-7 → 15-21     中音 1-7 → 1-7     高音 1-7 → 8-14
//   ★ 这跟本工程的"简谱 + 高低八度点"是同一件事：中音 = 不带点，高音 = 高八度点，
//     低音 = 低八度点。所以映射是直译，一个字节就能还原出"数字 + 点"。
//
// 【时间语义（★ 2026-09-25 用官方源码 + 真实谱面双重确认）】
//   上游源码（ylcs-kmp 仓库，权威出处）：
//     ylcs-app/mod/src/commonMain/kotlin/love/yinlin/data/music/RhymeLyricsConfig.kt
//       RhymeAction.end   → "终止偏移（终止时间 = 当前句的终止时间 + 偏移）"，Int 毫秒
//       RhymeAction.scale → 低音 1-7 → 15-21 / 中音 1-7 → 1-7 / 高音 1-7 → 8-14
//       RhymeAction.Slur  → "每个音阶均分字符总时长"
//       RhymeLine.text    → "仅作显示"，可含空格符号；**逐字数据只能来自 theme 的 ch**
//       RhymeLine.start   → 行起始时间（Long 绝对毫秒）
//       RhymeLyricsConfig.offset → 偏移（默认 0，加到所有时间上）
//   官方播放引擎（同一仓库）：
//     ylcs-app/app/music/src/commonMain/kotlin/love/yinlin/media/lyrics/RhymeLyricsEngine.kt
//       val lineStart = rhymeLine.start + offset                    ← 偏移校准
//       items = theme.map { DynamicLineItem(it.ch, lineStart + it.end) }  ← ★ 音的终止时间 =
//           lineStart + end —— 也就是说 **end 是相对行起点的偏移**，不是"这个字唱多久"
//       val start = items.getOrNull(i - 1)?.end ?: line.position    ← ★ 上一个音的终止 =
//           下一个音的开始（第一个音从行起点开始）
//       text = theme.fastJoinToString { it.ch }                     ← 显示文本 = theme 拼接
//   本解析器与官方引擎逐条一致：第 i 个音 start = lineStart + end(i-1)、
//   end_abs = lineStart + end(i)；Slur 的 N 个音均分 [end(i-1), end(i)] 的时长。
//   实测验证：1201 第一行 start=22773、末音 end=4756 → 行尾 27529ms ≈ 27.53s，
//   与 LRC 下一行 [00:27.34] 吻合（0.19s 的出入是 LRC 行时间的取整）。
//   ⚠️ 别改回"累积时长"——官方引擎代码 + 真实数据双重守着。
//
// 【Slur = 一字多音 → 多个字帧】"啊"唱三个音：本工程的做法是生成 3 个时间槽、
//   每个槽都显示同一个字（由 Project.lyricCharIndexOfSlot 按 noteSlots 映射），
//   时间按 scale 个数均分。这样"槽 = 音"、"字 = 文本"两条线各归各位，与用户定的模型一致。
//
// 【JSON 解析】用 kotlinx-serialization 的 JsonElement 运行时 API（不需要编译器插件）；
//   并且【不依赖多态判别键】—— 上游用 sealed interface + @SerialName，
//   判别键名可能是 "type" 也可能是别的，这里改为按 scale 的形态判断：
//   数字 = Note、数组 = Slur。这样上游改判别键名也不会影响我们。
// ============================================
package tuner.lyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull   // JsonNull 也能安全取值的扩展
import tuner.model.JIANPU_EMPTY

// ============================================
// 【RhymeLyricsParser】解析器（纯函数，可单测）
// ============================================
object RhymeLyricsParser {

    // ============================================
    // 【parse】JSON 文本 → ImportedLyrics
    // 接受三种形态：单个谱面对象 / 谱面数组 / 包装对象里含谱面数组
    // ============================================
    fun parse(text: String): ImportedLyrics {
        val root = try {
            Json.parseToJsonElement(text)
        } catch (e: Exception) {
            throw LyricsImportException("这不是合法的 JSON（音游谱面数据）：${e.message}", e)
        }
        val config = findConfig(root)
            ?: throw LyricsImportException("这个 JSON 里没有找到音游谱面（缺少 lyrics 字段）")

        val id = config["id"].str()
        val durationMs = config["duration"].long()
        val configOffset = config["offset"].int() ?: 0

        val lyricsArr = config["lyrics"].arr()
            ?: throw LyricsImportException("音游谱面里缺少 lyrics 数组")

        val chars = ArrayList<ImportedChar>()
        val textLines = ArrayList<String>()
        var lineCount = 0

        for (lineElem in lyricsArr) {
            val lineObj = lineElem.obj() ?: continue
            val lineStart = lineObj["start"].long() ?: 0L
            val themeArr = lineObj["theme"].arr() ?: continue      // 没有音符的行 = 纯显示行，跳过

            val lineText = StringBuilder()
            val lineChars = ArrayList<ImportedChar>()
            // 行内时间：end = 该音结束时刻相对行起点的偏移（★ 实测更正，见文件头）
            // cursor = 上一个音的结束偏移（第一个音从行起点开始）
            var prevEndOffset = 0L
            for (actionElem in themeArr) {
                val action = actionElem.obj() ?: continue
                val ch = action["ch"].str() ?: continue
                if (ch.isEmpty()) continue
                val endOffset = action["end"].long() ?: 0L   // 该音结束的行内偏移（毫秒）
                val startAbs = lineStart + prevEndOffset     // 这个音从上一个音结束处开始
                val endAbs = lineStart + endOffset
                val dur = (endAbs - startAbs).coerceAtLeast(1L)   // 时长（防御乱序/0：至少 1ms）
                val scale = action["scale"]

                // 【按 scale 的形态分辨 Note / Slur】数字 = 单音符；数组 = 连音符
                val scaleList: List<Int> = when (scale) {
                    is JsonArray -> scale.mapNotNull { it.int() }                  // Slur：连音阶组
                    is JsonPrimitive -> listOfNotNull(scale.int())                 // Note：单音阶
                    else -> emptyList()                                            // 没写 scale：只当时间槽
                }

                if (scaleList.isEmpty()) {
                    // 没有音高信息 → 只给一个字帧（简谱留空，等用户填）
                    lineChars.add(ImportedChar(text = ch, startMs = startAbs, durationMs = dur))
                    lineText.append(ch)
                    prevEndOffset = endOffset
                } else {
                    // ============================================================
                    // 【★ 长音 ≠ 一字多音】用户指正（2026-09-25）：
                    //   [3, 3] 这种中括号里**前后相同的音阶**表示"长音"（一个音拖长），
                    //   不算一字多音 —— 当**完整单音**处理：一个字帧、简谱 = 那个音、
                    //   时长 = 整段、文本不加连字符。
                    //   真正的一字多音（[5,6,7] 音阶不同的）才拆帧 + 补连字符。
                    //   （1201 谱面里"透"的 [3,3] 就是一个长音，老实现把它拆成 2 个字帧
                    //     还给歌词补了 '-' —— 一个字凭空多占一个槽，后面全错位。）
                    // ============================================================
                    val distinct = scaleList.distinct()
                    if (distinct.size == 1 && scaleList.size > 1) {
                        // 【长音】一个字帧吃下整段时长
                        val (jianpu, octave) = scaleToJianpu(distinct[0])
                        lineChars.add(
                            ImportedChar(
                                text = ch, startMs = startAbs, durationMs = dur,
                                jianpu = jianpu, octave = octave,
                            )
                        )
                        lineText.append(ch)
                        prevEndOffset = endOffset
                    } else {
                        // 【一字多音】N 个音均分总时长（Slur 的语义；Note 时 N=1 即整段）
                        val per = (dur / scaleList.size).coerceAtLeast(1L)
                        for ((i, sc) in scaleList.withIndex()) {
                            val (jianpu, octave) = scaleToJianpu(sc)
                            // 最后一个音吃掉余数，保证总时长严格等于 dur（不丢毫秒）
                            val d = if (i == scaleList.lastIndex) (startAbs + dur - (startAbs + per * i)).coerceAtLeast(1L) else per
                            lineChars.add(
                                ImportedChar(
                                    text = ch, startMs = startAbs + per * i, durationMs = d,
                                    jianpu = jianpu, octave = octave,
                                )
                            )
                        }
                        // 【文本里这个字只出现一次】槽数比字数多，靠 noteSlots 把多个槽映到同一个字。
                        // ★ 必须在文本里补上【连字符】：本工程的 parseLyrics 用连字符表示"一字多音"
                        //   （给前一个字的 noteSlots +1）。不补的话 text 只有 8 个字、却有 10 个槽，
                        //   第 3 个槽之后显示的字会全部错位一格。
                        lineText.append(ch)
                        repeat(scaleList.size - 1) { lineText.append('-') }
                        prevEndOffset = endOffset
                    }
                }
            }
            if (lineChars.isEmpty()) continue
            chars.addAll(lineChars)
            textLines.add(lineText.toString())
            lineCount++
        }

        if (chars.isEmpty()) throw LyricsImportException("音游谱面里没有可用的音符（解析出来是空的）")

        val src = buildString {
            append("茶舍音游谱面")
            if (!id.isNullOrEmpty()) append(" · $id")
            append(" · $lineCount 行 / ${chars.size} 个音")
            if (durationMs != null) append(" · 全长 ${durationMs / 1000}s")
        }
        return ImportedLyrics(
            text = textLines.joinToString("\n"),
            chars = chars,
            source = src,
            offsetMs = configOffset.toLong(),
            durationMs = durationMs,
        )
    }

    // ============================================
    // 【scaleToJianpu】上游音阶编码 → (简谱数字, 八度点)
    //   1..7   = 中音 → 简谱 1..7、不加点
    //   8..14  = 高音 → 简谱 1..7、高八度点 +1
    //   15..21 = 低音 → 简谱 1..7、低八度点 -1
    //   其它（0、负、>21）= 没定义的音 → 简谱留空（-1），只保留时间
    // ============================================
    internal fun scaleToJianpu(scale: Int): Pair<Int, Int> = when (scale) {
        in 1..7 -> scale to 0
        in 8..14 -> (scale - 7) to 1
        in 15..21 -> (scale - 14) to -1
        else -> JIANPU_EMPTY to 0
    }

    // ============================================
    // 【findConfig】在三种 JSON 形态里找出"谱面对象"（含 lyrics 数组的那个）
    // ============================================
    private fun findConfig(root: JsonElement): JsonObject? {
        when (root) {
            is JsonObject -> {
                if (root["lyrics"] is JsonArray) return root                 // ① 直接就是谱面
                // ② 包装对象：在它的字段里找第一个像谱面的
                for ((_, v) in root) {
                    if (v is JsonObject && v["lyrics"] is JsonArray) return v
                    if (v is JsonArray) {
                        v.firstOrNull { it is JsonObject && (it)["lyrics"] is JsonArray }
                            ?.let { return it as JsonObject }
                    }
                }
                return null
            }
            is JsonArray -> {                                                // ③ 谱面数组：取第一个
                root.firstOrNull { it is JsonObject && (it)["lyrics"] is JsonArray }
                    ?.let { return it as JsonObject }
                return null
            }
            else -> return null
        }
    }
}

// ============================================
// 【JsonElement 的安全取值小工具】
// 直接写 `elem.jsonPrimitive.long` 在类型不符时会抛异常；这里用 as? 一律返回 null，
// 一个字段写错不会让整份谱面导入失败（能读多少读多少）。
// ============================================
private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
private fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
