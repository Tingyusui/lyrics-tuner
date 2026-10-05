// 茶舍音游谱面数据（RhymeLyricsConfig）→ 导入结果。结构：Config { id, duration, chorus, lyrics:[RhymeLine], offset }，
// Line { text, start, theme:[RhymeAction] }，Action.Note { ch, end, scale: Byte } / Slur { …, scale: List<Byte> }。
// scale 编码：低音 1-7 → 15-21、中音 1-7 → 1-7、高音 1-7 → 8-14 —— 与本工程"简谱 + 八度点"是同一件事，直译即可。
package tuner.lyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull   // JsonNull 也能安全取值的扩展
import tuner.model.JIANPU_EMPTY

// 纯函数，可单测。
object RhymeLyricsParser {

    // JSON 文本 → ImportedLyrics。接受三种形态：单个谱面对象 / 谱面数组 / 包装对象里含谱面数组。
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
            // ★ end 是"该音结束时刻相对行起点的偏移"，不是累计时长（官方引擎 items = theme.map { lineStart + it.end }
            // 逐条核对过）。prevEndOffset = 上一个音的结束偏移，第一个音从行起点开始。
            // 实测验证：1201 第一行 start=22773、末音 end=4756 → 行尾 27529ms ≈ 27.53s，与 LRC 下一行 [00:27.34] 吻合。
            // ⚠️ 别改回"累积时长"——官方引擎代码 + 真实数据双重守着。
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

                // 按 scale 的形态分辨 Note / Slur：数字 = 单音符，数组 = 连音符。
                // 不依赖多态判别键（上游用 sealed interface + @SerialName，键名可能是 "type" 也可能是别的）。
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
                    // ★ 长音 ≠ 一字多音（用户指正）：[3,3] 这种音阶相同的中括号是"长音"（一个音拖长），按一个完整
                    // 单音处理（时长 = 整段、文本不加连字符）；老实现拆成 2 个字帧还补了 '-'，后面全错位。
                    // 真正的一字多音（[5,6,7] 音阶不同的）才拆帧 + 补连字符。
                    val distinct = scaleList.distinct()
                    if (distinct.size == 1 && scaleList.size > 1) {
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
                        // 一字多音：N 个音均分总时长（Slur 的语义；Note 时 N=1 即整段）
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
                        // ★ 文本里这个字只出现一次，必须在后面补上【连字符】：本工程的 parseLyrics 用连字符表示
                        // "一字多音"（给前一个字的 noteSlots +1）。不补的话 text 只有 8 个字却有 10 个槽，
                        // 第 3 个槽之后显示的字会全部错位一格。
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

    // 上游音阶编码 → (简谱数字, 八度点)：1..7 = 中音不加点、8..14 = 高音 +1、15..21 = 低音 -1；
    // 其它（0、负、>21）= 未定义音 → 简谱留空（-1），只保留时间。
    internal fun scaleToJianpu(scale: Int): Pair<Int, Int> = when (scale) {
        in 1..7 -> scale to 0
        in 8..14 -> (scale - 7) to 1
        in 15..21 -> (scale - 14) to -1
        else -> JIANPU_EMPTY to 0
    }

    // 在三种 JSON 形态里找出"谱面对象"（含 lyrics 数组的那个）。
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

// JsonElement 的安全取值小工具：直接写 `elem.jsonPrimitive.long` 在类型不符时会抛异常，
// 这里用 as? 一律返回 null —— 一个字段写错不会让整份谱面导入失败（能读多少读多少）。
private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
private fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
