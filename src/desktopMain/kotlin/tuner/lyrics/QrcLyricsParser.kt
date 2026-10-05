// QRC 解密后的 XML → 统一的导入结果（逐字时间；单位毫秒，转采样帧由应用层做）。
// 两条从真实数据核出来的格式事实：① 括号里的字时间是【绝对毫秒】不是相对行起点（行起点 3320，第一个字也是 3320）；
// ② 伴奏/过门也占时间槽（空格与 "-" 都带时间），必须跳过 —— 否则文本混进空格，而 parseLyrics 会把空白当分隔符
// 丢掉 → 字帧与字数错位。
package tuner.lyrics

// 纯函数（文本进、数据结构出，可单测）。
object QrcLyricsParser {

    // LyricContent 内容里可能有转义的双引号（&quot;），所以用非贪婪匹配到 `"/>` 结尾
    private val CONTENT_ATTR = Regex("""LyricContent\s*=\s*"([\s\S]*?)"\s*/>""")

    // 元信息行：形如 [ti:七夕] / [ar:银临] / [offset:0]
    private val META_LINE = Regex("""^\[(ti|ar|al|by|offset|length|sign|total):(.*)]$""")

    // 逐字行：形如 [0,3320]七(0,474)夕(474,474)…
    private val LYRIC_LINE = Regex("""^\[(\d+),(\d+)](.*)$""")

    private const val HYPHEN_LIKE = "-—～~"   // 本工程的"一字多音"标记；QRC 里它们只是普通分隔符，必须换掉（见 parse）

    // 行内的一个字项：一个字符 + (起点ms,时长ms)
    private val CHAR_ITEM = Regex("""(.)\((\d+),(\d+)\)""")

    // XML → ImportedLyrics。解析不出 LyricContent（或它空着）时抛 LyricsImportException。
    fun parse(xml: String): ImportedLyrics {
        // 整段歌词都在 LyricContent 这一个属性里，用换行分行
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

            // ① 元信息行
            META_LINE.matchEntire(line)?.let { m ->
                when (m.groupValues[1]) {
                    "ti" -> title = m.groupValues[2].trim()
                    "ar" -> artist = m.groupValues[2].trim()
                    // offset 正值 = 歌词整体【提前】（LRC 系惯例）；应用层按"时间 - offset"处理
                    "offset" -> offsetMs = m.groupValues[2].trim().toLongOrNull() ?: 0L
                }
                return@let
            }
            if (META_LINE.matches(line)) continue

            // ② 逐字行
            val lm = LYRIC_LINE.matchEntire(line) ?: continue      // 既不是元信息也不是逐字行 → 跳过
            val lineText = StringBuilder()
            val lineChars = ArrayList<ImportedChar>()
            for (item in CHAR_ITEM.findAll(lm.groupValues[3])) {
                val ch = item.groupValues[1]
                if (ch.isBlank()) { skippedBlank++; continue }   // 过门/伴奏占的时间槽，不是歌词字
                if (ch == "\n" || ch == "\r") continue
                val startMs = item.groupValues[2].toLongOrNull() ?: continue
                val durMs = item.groupValues[3].toLongOrNull() ?: 0L
                // ★ 连字符类字符必须换成间隔号"·"：本工程把 `- — ～ ~` 当"一字多音"的连字符，
                // 而 QRC 里它们只是普通字符（如开头的"七夕 - 银临"）。原样带进来的话前一个字白多占一个槽，
                // 槽数与 QRC 的时间项个数对不上 → 后面文字全体错位。换掉后时间槽照旧保留、字面更像分隔符。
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

        // text 是给歌词框的原文；chars 与它逐字对应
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

    // XML 实体反转义。⚠️ `&amp;` 必须【最后】替换，否则 "&amp;lt;" 会被解两次成 "<"；数字实体也一起处理。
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
