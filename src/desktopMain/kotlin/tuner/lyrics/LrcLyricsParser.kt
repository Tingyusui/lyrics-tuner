// ============================================
// 【LrcLyricsParser.kt】通用 LRC 歌词解析（顺带支持，只为"省掉手抄歌词"）
//
// 【LRC 长什么样】
//   [ti:七夕] [ar:银临] [offset:0]
//   [00:16.618]万家穿针乞巧心系檀郎
//   [00:20.995][01:35.102]丝竹悠扬我对婵娟焚香     ← 一行多个时间标签（同一句重复唱）
//
// 【为什么 LRC 不能直接打轴】LRC 只有【行级】时间，没有逐字时间；
// 而本工程的字帧必须与歌词"逐字"对应（第 i 个槽显示第 i 个字，见 Project.kt 的模型约定）。
// 但行时间正是用户要的"大致句子时间参考"（2026-09-25 需求："到时候解析的是 lrc 文件，
// 这样就有大致句子时间参考了……这样就是逐句解析了"）：解析时把每行时间收集进
// lineStartsMs，应用后「捕捉字头」就能逐句铺稿 —— 每句铺在该句的行时间里。
// ============================================
package tuner.lyrics

// ============================================
// 【LrcLyricsParser】解析器（纯函数，可单测）
// ============================================
object LrcLyricsParser {

    // 【时间标签】[mm:ss.xx] / [mm:ss:xx] / [mm:ss.xxx] 三种写法都认（各家工具写法不一）
    private val TIME_TAG = Regex("""^\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")

    // 【元信息标签】[ti:…] [ar:…] [al:…] [by:…] [offset:…]
    private val META_TAG = Regex("""^\[(ti|ar|al|by|offset):(.*)]$""")

    // ============================================
    // 【parse】LRC 文本 → ImportedLyrics（text 有值、chars 全部没有时间）
    //
    // 【行级时间也存下来】用户需求（2026-09-25）："到时候解析的是 lrc 文件，
    //   这样就有大致句子时间参考了……这样就是逐句解析了"。
    //   每行内容的时间标签收集进 lineStartsMs（毫秒），与 text 的行一一对应；
    //   一行多个时间标签（同一句重复唱）→ 每个标签各展开成一行（行时间才对得上）。
    // ============================================
    fun parse(text: String): ImportedLyrics {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        var title: String? = null
        var artist: String? = null
        var offsetMs = 0L
        var timedLines = 0
        val outLines = ArrayList<String>()
        val outLineStarts = ArrayList<Long>()      // 与 outLines 一一对应的行起点（毫秒）

        for (raw in normalized.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty()) continue

            // ① 纯元信息行（整行就是一个标签）
            META_TAG.matchEntire(line)?.let { m ->
                when (m.groupValues[1]) {
                    "ti" -> title = m.groupValues[2].trim()
                    "ar" -> artist = m.groupValues[2].trim()
                    "offset" -> offsetMs = m.groupValues[2].trim().toLongOrNull() ?: 0L
                }
                return@let
            }
            if (META_TAG.matches(line)) continue

            // ② 逐个摘掉行首的时间标签（可能有好几个）
            var rest = line
            val startMsList = ArrayList<Long>()    // 这行内容的所有时间标签（按出现顺序）
            while (true) {
                val m = TIME_TAG.find(rest) ?: break
                if (m.range.first != 0) break          // 只吃开头的连续标签
                // [mm:ss.xx] → 毫秒：分/秒照算，第三段是百分之几秒（2 位）或千分之几秒（3 位）
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val fracRaw = m.groupValues[3]
                val ms = if (fracRaw.isEmpty()) 0L
                else fracRaw.padEnd(3, '0').toLong()        // "61" = 610ms、"618" = 618ms
                startMsList.add(min * 60_000L + sec * 1000L + ms)
                rest = rest.substring(m.range.last + 1)
            }
            if (startMsList.isEmpty()) continue        // 没有时间标签、也不是元信息 → 丢弃
            val content = rest.trim()
            if (content.isEmpty()) continue            // 纯时间行（间奏）不成为歌词
            // ★ 一行多个时间标签 = 同一句重复唱：每个标签展开成一行，行时间才一一对应
            for (t in startMsList) {
                outLines.add(content)
                outLineStarts.add(t)
            }
            timedLines++
        }

        if (outLines.isEmpty()) throw LyricsImportException("这个 LRC 里没有解析出歌词")
        val body = outLines.joinToString("\n")
        // chars 与文本逐字对应（都没有时间）
        val plain = LyricsImport.plainText(body)
        val src = buildString {
            append("LRC")
            if (!title.isNullOrEmpty()) append(" · $title")
            if (!artist.isNullOrEmpty()) append(" · $artist")
            append(" · $timedLines 行")
        }
        return ImportedLyrics(
            text = body,
            chars = plain.chars,
            source = src,
            title = title,
            artist = artist,
            offsetMs = offsetMs,
            lineStartsMs = outLineStarts,
            warning = "LRC 只有行级时间（$timedLines 行）：已作逐句时间参考，逐字微调仍需手动或「捕捉字头」",
        )
    }
}
