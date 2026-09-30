// ============================================
// 【QrcLyricsParser.kt】QRC 解密后的 XML → 统一的导入结果（逐字时间！）
//
// 【QRC 的 XML 长什么样】真实样例（1001.qrc《七夕》解密所得）：
//
//   <QrcInfos>
//   <QrcHeadInfo SaveTime="1646119517512" Version="100"/>
//   <LyricInfo LyricCount="1">
//   <Lyric_1 LyricType="1" LyricContent="[ti:七夕]
//   [ar:银临]
//   [offset:0]
//   [0,3320]七(0,474)夕(474,474) (948,474)-(1422,474) (1896,474)银(2370,474)临(2844,474)
//   [3320,3320]词(3320,553)：(3873,553)烟(4426,553)花(4979,553)瀑(5532,553)布(6085,553)
//   "/>
//   </LyricInfo>
//   </QrcInfos>
//
// 【两条要记住的格式事实】（都是从真实数据里核出来的，不是猜的）
//   ① 括号里的字时间是【绝对毫秒】（不是相对行起点）：第二行行起点 3320，
//      第一个字也是 3320；同一行内 3320 → 3873 → 4426 连续递增 —— 与行起点同基准。
//   ② 伴奏/过门/分隔符也占时间槽：上面 "夕(474,474)" 后面那个"空格"和 "-" 都带时间。
//      它们是"这段时间没有唱词"，不是歌词，本解析器【跳过空白项】（否则歌词文本里混进空格，
//      而本工程的 parseLyrics 会把空白当分隔符丢掉 → 字帧与字数错位）。
//
// 【时间单位】解析结果一律是毫秒（ImportedChar.startMs）；转采样帧由应用层做。
// ============================================
package tuner.lyrics

// ============================================
// 【QrcLyricsParser】解析器（纯函数：文本进、数据结构出，可单测）
// ============================================
object QrcLyricsParser {

    // 【LyricContent 属性】内容里可能有转义的双引号（&quot;），所以用非贪婪匹配到 `"/>` 结尾
    private val CONTENT_ATTR = Regex("""LyricContent\s*=\s*"([\s\S]*?)"\s*/>""")

    // 【元信息行】形如 [ti:七夕] / [ar:银临] / [offset:0]
    private val META_LINE = Regex("""^\[(ti|ar|al|by|offset|length|sign|total):(.*)]$""")

    // 【逐字行】形如 [0,3320]七(0,474)夕(474,474)…
    private val LYRIC_LINE = Regex("""^\[(\d+),(\d+)](.*)$""")

    // 【连字符类字符】（本工程的"一字多音"标记）—— QRC 里它们只是普通分隔符，必须换掉，见 parse()
    private const val HYPHEN_LIKE = "-—～~"

    // 【行内的一个字项】一个字符 + (起点ms,时长ms)
    private val CHAR_ITEM = Regex("""(.)\((\d+),(\d+)\)""")

    // ============================================
    // 【parse】XML → ImportedLyrics
    // 解析不出 LyricContent（或它空着）时抛 LyricsImportException，message 给用户看。
    // ============================================
    fun parse(xml: String): ImportedLyrics {
        // ① 取出 LyricContent 属性值（整段歌词都在这一个属性里，用换行分行）
        val raw = CONTENT_ATTR.find(xml)?.groupValues?.get(1)
            ?: throw LyricsImportException("这个 QRC 里没有找到歌词内容（可能不是歌词文件）")
        val content = unescapeXml(raw).replace("\r\n", "\n").replace('\r', '\n')

        var title: String? = null
        var artist: String? = null
        var offsetMs = 0L
        val chars = ArrayList<ImportedChar>()
        val textLines = ArrayList<String>()
        var skippedBlank = 0        // 被跳过的空白时间槽（伴奏/过门）
        var lineCount = 0

        for (rawLine in content.split('\n')) {
            val line = rawLine.trim('\n', '\r', ' ', '\uFEFF')   // 去行首尾空白（BOM 也顺手去掉）
            if (line.isEmpty()) continue

            // ② 元信息行
            META_LINE.matchEntire(line)?.let { m ->
                when (m.groupValues[1]) {
                    "ti" -> title = m.groupValues[2].trim()
                    "ar" -> artist = m.groupValues[2].trim()
                    // 【offset 的语义】正值 = 歌词整体【提前】（LRC 系惯例）；应用层按"时间 - offset"处理
                    "offset" -> offsetMs = m.groupValues[2].trim().toLongOrNull() ?: 0L
                }
                return@let
            }
            if (META_LINE.matches(line)) continue

            // ③ 逐字行
            val lm = LYRIC_LINE.matchEntire(line) ?: continue      // 既不是元信息也不是逐字行 → 跳过
            val lineText = StringBuilder()
            val lineChars = ArrayList<ImportedChar>()
            for (item in CHAR_ITEM.findAll(lm.groupValues[3])) {
                val ch = item.groupValues[1]
                // 【跳过空白项】它们是"过门/伴奏"占的时间槽，不是歌词字
                if (ch.isBlank()) { skippedBlank++; continue }
                // 行内换行符之类也不可能出现在这里，防御一下
                if (ch == "\n" || ch == "\r") continue
                val startMs = item.groupValues[2].toLongOrNull() ?: continue
                val durMs = item.groupValues[3].toLongOrNull() ?: 0L
                // 【连字符类字符要换成间隔号】★ 一个很容易踩的坑：
                //   本工程把 `- — ～ ~` 当"一字多音"的连字符（parseLyrics 的规则，会给前一个字 +1 槽）。
                //   而 QRC 里它们只是普通字符（如开头的"七夕 - 银临"）。
                //   原样带进来的话：前一个字会白多占一个槽 → 槽数与 QRC 的时间项个数对不上 → 后面文字全体错位。
                //   换成"·"（间隔号）：时间槽照旧保留、字面也更像分隔符，且不再有连字符语义。
                val safe = if (ch.length == 1 && ch[0] in HYPHEN_LIKE) "·" else ch
                lineChars.add(ImportedChar(text = safe, startMs = startMs, durationMs = durMs))
                lineText.append(safe)
            }
            if (lineChars.isEmpty()) continue                       // 整行都是空白/过门 → 不成为一行歌词
            chars.addAll(lineChars)
            textLines.add(lineText.toString())
            lineCount++
        }

        if (chars.isEmpty()) throw LyricsImportException("这个 QRC 里没有可用的歌词（解析出来是空的）")

        // ④ 组装结果（text 是给歌词框的原文；chars 与它逐字对应）
        val text = textLines.joinToString("\n")
        val src = buildString {
            append("QRC")
            if (!title.isNullOrEmpty()) append(" · ${title}")
            if (!artist.isNullOrEmpty()) append(" · ${artist}")
            append(" · ${lineCount} 行 / ${chars.size} 字")
            if (skippedBlank > 0) append("（跳过 $skippedBlank 个过门空槽）")
        }
        return ImportedLyrics(
            text = text,
            chars = chars,
            source = src,
            title = title,
            artist = artist,
            offsetMs = offsetMs,
        )
    }

    // ============================================
    // 【unescapeXml】XML 实体反转义
    // ⚠️ `&amp;` 必须【最后】替换：否则 "&amp;lt;" 会被先解成 "&lt;" 再解成 "<"（双重反转义）。
    // 另外 QQ 音乐偶尔用数字实体（&#10; / &#x2F;），也一起处理。
    // ============================================
    internal fun unescapeXml(s: String): String {
        if (!s.contains('&')) return s
        val numeric = Regex("""&#(x?)([0-9A-Fa-f]+);""")
        val step1 = numeric.replace(s) { m ->
            val code = if (m.groupValues[1].isEmpty()) m.groupValues[2].toInt()
                       else m.groupValues[2].toInt(16)
            if (code in 1..0x10FFFF) String(Character.toChars(code)) else m.value
        }
        return step1
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")     // 最后（见上）
    }
}
