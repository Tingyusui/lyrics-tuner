// 数据模型：字帧 / 变调关键帧 / 简谱换算 + 纯函数（不碰界面与音频，可直接单测）。
package tuner.model

// 借 Compose 快照状态：字段必须用 mutableStateOf / mutableStateListOf，否则改了数据界面不重画（见 TunerProject）。
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import kotlin.math.max
import kotlin.math.min

// 简谱数字：-1 = 未填（房子空着）/ 0 = 休止符 / 1..7 = 音级。
const val JIANPU_EMPTY = -1    // 未填
const val JIANPU_REST = 0      // 休止符

// 八度点最多 ±2 个：再多点房子就装不下了。
const val JIANPU_OCTAVE_MAX = 2

// 简谱值 → 显示文字（未填 = 空串，房子保持空着）。
fun jianpuLabel(value: Int): String = when {
    value < 0 -> ""
    value == JIANPU_REST -> "0"
    else -> value.toString()
}

// 八度点 → 状态栏文字："高八度点 1 个" / "低八度点 2 个" / "无"。
fun jianpuOctaveLabel(octave: Int): String = when {
    octave > 0 -> "高八度点 $octave 个"
    octave < 0 -> "低八度点 ${-octave} 个"
    else -> "无八度点"
}

// 调性 = 主音的半音数 0~11（0 = C 调，默认）。
const val KEY_C = 0
const val KEY_MAX = 11

// 调性名：升降号两种写法都列出（钢琴窗/状态栏按习惯挑，见 keyName）。
val KEY_NAMES = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")   // 升号写法
val KEY_NAMES_FLAT = listOf("C", "Db", "D", "Eb", "E", "F", "Gb", "G", "Ab", "A", "Bb", "B")   // 降号写法

// Gb/Bb/Db/Eb/Ab 这几个习惯用降号写法，其余用升号。
fun keyName(key: Int): String {
    val k = ((key % 12) + 12) % 12
    return if (k in setOf(1, 3, 6, 8, 10)) KEY_NAMES_FLAT[k] else KEY_NAMES[k]
}

// 简谱是首调：1..7 只是音级，绝对音高 = 主音 + 音级半音数 + 12×八度点；"不带点的 1"落中央八度（C 调 1 = C4 = 60）。
const val JIANPU_BASE_PITCH = 60

// 大调音阶（全全半全全全半）从主音累加出来的音级→半音数表。
val JIANPU_SEMITONES = mapOf(1 to 0, 2 to 2, 3 to 4, 4 to 5, 5 to 7, 6 to 9, 7 to 11)

// ★ key 故意不给默认值：漏传不会报错，只会静默按 C 调算错（试听音高不对）。凡"漏了就静默算错"的参数都别给默认值。
fun jianpuToMidiPitch(
    jianpu: Int,                              // 音级：1..7（0=休止符、-1=未填 → 返回 null）
    octave: Int,                              // 八度点：±1 = 高/低八度（每个点 ±12 半音）
    key: Int,                                 // ★ 调性（主音半音数 0..11）：漏传就会算错，所以不给默认值
    basePitch: Int = JIANPU_BASE_PITCH,        // 基准音高（默认中央 C；换基准才需要动它）
): Int? {
    val semi = JIANPU_SEMITONES[jianpu] ?: return null   // 0/-1/越界 = 不响（null）
    val keyShift = ((key % 12) + 12) % 12                // 调性主音的半音数（夹进 0~11，负数也安全）
    return (basePitch + keyShift + semi + octave * 12).coerceIn(0, 127)
}

// MIDI 音高 → 名字（钢琴窗行名永远显示绝对音高，非 C 调也不显示简谱）。
fun pitchName(pitch: Int): String {
    val p = pitch.coerceIn(0, 127)
    val name = KEY_NAMES_FLAT[p % 12]                    // 用降号写法（和习惯一致）
    val octave = (p / 12) - 1                            // MIDI 60 = C4（0 号 = C-1）
    return "$name$octave"
}

// 歌词里的一个字。noteSlots = 这个字占几个音符槽（连字符会 +1，属【歌词】不属字帧）。
data class LyricChar(
    val text: String,       // 字面（如「啊」）
    val noteSlots: Int = 1, // 这个字占几个音符槽（连字符会 +1）
)

// 字帧 = 打在音频上的一个时间槽。★ 没有 text 字段：显示什么字由 TunerProject.lyricTextAt(下标) 实时取，
// 这样改歌词永远不用迁移/重排字帧，也就不会丢用户调好的时间。
class CharFrame(                            // 字帧 = 一个时间槽（文字由歌词按下标实时贴上来）
    startFrame: Long,                        // 构造参数：起始帧；-1 = 还没钉到时间轴上
    endFrame: Long,                          // 构造参数：结束帧
    transposeCache: Int = 0,                 // 构造参数：变调缓存初值
    jianpu: Int = JIANPU_EMPTY,              // 构造参数：简谱初值（-1 = 还没填）
    jianpuOctave: Int = 0,                   // 构造参数：高低八度点初值（0 = 不加点）
) {
    var startFrame by mutableStateOf(startFrame)           // 起始帧（-1 = 未打轴）
    var endFrame by mutableStateOf(endFrame)               // 结束帧
    var transposeCache by mutableStateOf(transposeCache)   // 变调缓存（显示用，不改播放）
    var jianpu by mutableStateOf(jianpu)                   // 简谱数字（装在下房子里；-1 = 还没填）
    var jianpuOctave by mutableStateOf(jianpuOctave)       // 高低八度点（+1 = 上面一个点）

    val isPlaced: Boolean get() = startFrame >= 0L   // 是否已打轴：startFrame >= 0 才算钉到时间轴上了
}

// 变调关键帧：从 frame 这一帧起，变调 = semitone，直到下一个关键帧（keyframes 必须按 frame 升序）。
class PitchKeyframe(   // 变调关键帧：从 frame 这一帧起，变调 = semitone，直到下一个关键帧
    frame: Long,       // 构造参数：生效位置
    semitone: Int,     // 构造参数：半音数
) {
    var frame by mutableStateOf(frame)         // 生效位置（可观察）
    var semitone by mutableStateOf(semitone)   // 半音数（+/- 键改它，阶梯曲线立刻变）
}

// 整个工程的数据：所有字帧 + 所有关键帧 + 选中项。
// 用普通 class 而不是 data class：字段是 SnapshotStateList，equals 对它意义不大。
class TunerProject(   // 整个工程的数据：所有字帧 + 所有关键帧 + 选中项
    val sampleRate: Int,          // 采样率（40kHz），时间换算都靠它
    val totalFrames: Long,        // 全曲总帧数
) {
    // chars 管时间、lyricChars 管文字，靠【下标】对起来，两边各改各的互不迁移。
    val chars = mutableStateListOf<CharFrame>()              // 所有字帧（时间槽，按时间从前到后）
    val keyframes = mutableStateListOf<PitchKeyframe>()      // 所有变调关键帧（按 frame 排序）
    val lyricChars = mutableStateListOf<LyricChar>()         // 歌词解析出来的字（文本框一变就重解析）

    // 选中项也是可观察的：选中高亮与状态栏要立刻变。
    var selectedChar by mutableStateOf<Int?>(null)       // 选中的字帧下标
    var selectedKeyframe by mutableStateOf<Int?>(null)   // 选中的关键帧下标

    // 可观察：改调性 → 换算出的音高与钢琴窗显示全部立刻变。
    var key by mutableStateOf(KEY_C)   // 全曲调性（主音半音数 0~11；默认 C 调）

    // 第 i 个槽显示歌词里的第几个字。★ 一字多音时槽数 > 字数，不是恒等映射：
    // 必须过这层映射，否则连字符的第二个音会显示成下一个字（普通歌词下它就是恒等）。
    fun lyricCharIndexAt(slotIndex: Int): Int {   // 第 slotIndex 个【槽】属于歌词里的第几个字（-1 = 没有对应的字）
        if (slotIndex < 0) return -1
        var cursor = 0                                     // 已经数过多少个槽
        for ((i, lc) in lyricChars.withIndex()) {
            val n = lc.noteSlots.coerceAtLeast(1)          // 这个字占几个槽（至少 1）
            if (slotIndex < cursor + n) return i           // 落在它管的区间里
            cursor += n
        }
        return -1                                          // 槽比"音符槽总数"还多 → 没有字
    }

    fun lyricTextAt(index: Int): String =                  // 第 index 个槽该显示的字
        lyricCharIndexAt(index).let { if (it >= 0) lyricChars[it].text else "" }

    fun lyricSlotsAt(index: Int): Int = lyricChars.getOrNull(index)?.noteSlots ?: 1   // 这个字占几个音符槽（连字符）
    val lyricCount: Int get() = lyricChars.size     // 歌词一共几个字
    val frameCount: Int get() = chars.size          // 已经打了几个时间槽

    /** 歌词一共需要几个音符槽 —— 和 frameCount 比较才能算出"还有几个音没打轴" */
    val totalNoteSlots: Int get() = lyricChars.sumOf { it.noteSlots.coerceAtLeast(1) }

    val placedCount: Int get() = chars.count { it.isPlaced }   // 已打轴的字帧个数

    fun prevEndBefore(index: Int): Long =   // 第 index 个字帧"能放的最早时间"（= 前一个的终点；没有前一个 = 曲首 0）
        chars.getOrNull(index - 1)?.takeIf { it.isPlaced }?.endFrame ?: 0L

    fun nextStartAfter(index: Int): Long =   // 第 index 个字帧"能放的最晚时间"（= 后一个的起点；没有后一个 = 曲尾）
        chars.getOrNull(index + 1)?.takeIf { it.isPlaced }?.startFrame ?: totalFrames
}

// 顺序不变式（用户定死）：① 已打轴的必须是歌词的一段【前缀】② 时间递增（后一个起点不早于前一个终点）
// ③ 没打轴的一律两端都是 -1。破坏它则音符触发顺序、概览、导出全乱。返回 null = 满足，否则中文原因。
fun orderViolation(chars: List<CharFrame>): String? {   // 检查顺序不变式；null = 满足，否则返回中文原因
    var seenUnplaced = false   // 是否已经遇见过"没打轴"的字帧
    var prevEnd = -1L          // 上一个已打轴字帧的终点
    for ((i, ch) in chars.withIndex()) {
        if (!ch.isPlaced) {   // 没打轴的字帧
            seenUnplaced = true
            if (ch.startFrame != -1L || ch.endFrame != -1L) {
                return "第 ${i + 1} 个字帧没打轴，但时间不是 -1（${ch.startFrame}~${ch.endFrame}）"
            }
            continue
        }
        if (seenUnplaced) {
            return "第 ${i + 1} 个字帧已打轴，但它前面还有没打轴的（必须是从前到后的一段前缀）"
        }
        // 起点等于上一个终点（首尾相接）允许，早于才违规。
        if (ch.startFrame < prevEnd) {
            return "第 ${i + 1} 个字帧起点 ${ch.startFrame} 早于上一个的终点 $prevEnd（时间必须从前到后）"
        }
        if (ch.endFrame <= ch.startFrame) {
            return "第 ${i + 1} 个字帧长度非法（${ch.startFrame}~${ch.endFrame}）"
        }
        prevEnd = ch.endFrame
    }
    return null   // 全部满足
}

// 歌词文本 → 字序列：按行拆、跳空行；字符后紧跟连字符（- — ～ ~）时连字符不单独成字，
// 而是给前一个字的音符槽 +1（"啊——" → 「啊」占 3 个槽）；行首连字符无意义，丢弃。
fun parseLyrics(text: String): List<LyricChar> {   // 歌词文本 → 字序列（纯函数，可单测）
    val result = mutableListOf<LyricChar>()   // 结果列表（保持歌词顺序）
    for (line in text.split("\n")) {   // 按行拆；\n 是换行符
        if (line.isBlank()) continue   // 空行/纯空白行跳过
        var lastIndex = -1                            // 上一个字在结果里的下标（连字符要给它加槽）
        for (ch in line) {   // 一行里逐字处理
            when {   // 按字符类型分三种情况
                ch.isWhitespace() -> continue   // 空格/Tab 当分隔符，直接跳过
                ch == '-' || ch == '—' || ch == '～' || ch == '~' -> {   // 连字符（四种写法都认）
                    if (lastIndex >= 0) {   // 只有前面确实有字才加槽
                        val prev = result[lastIndex]
                        result[lastIndex] = prev.copy(noteSlots = prev.noteSlots + 1)
                    }
                }
                else -> {   // 普通字符：生成一个字
                    result.add(LyricChar(text = ch.toString()))   // 加进结果（保持歌词顺序）
                    lastIndex = result.size - 1                   // 记住它（后面跟连字符要加槽）
                }
            }
        }
    }
    return result   // 返回全部字
}

// 某时刻的变调半音数：取 frame 之前（含）最近的关键帧值，没有关键帧 = 0。
fun effectiveTransposeAt(keyframes: List<PitchKeyframe>, frame: Long): Int {   // 某时刻的变调半音数（纯函数）：取 frame 之前（含）最近的关键帧值
    var result = 0                                    // 默认 0（不升不降）
    for (kf in keyframes) {   // 列表已按帧升序，遇到更晚的就停
        if (kf.frame <= frame) result = kf.semitone   // 只要关键帧在这帧之前，就刷新
        else break                                    // 列表有序，遇到更晚的停
    }
    return result   // 没有关键帧 = 0（不升不降）
}

// 帧 → "m:ss.mmm" 显示字符串。
fun formatTime(frames: Long, sampleRate: Int): String {   // 帧 → "m:ss.mmm" 显示字符串（纯函数）
    val totalMs = frames * 1000 / sampleRate          // 帧转毫秒（整数除法，够显示精度）
    val minutes = totalMs / 60_000                    // 分钟
    val seconds = (totalMs % 60_000) / 1000           // 秒
    val millis = totalMs % 1000                       // 毫秒
    return "%d:%02d.%03d".format(minutes, seconds, millis)   // 例：180.28s、40kHz → "3:00.279"
}

// 把字帧夹回 [0, totalFrames]；end <= start 时强制撑到至少 1 帧长。
fun clampCharFrame(frame: CharFrame, totalFrames: Long) {   // 把字帧夹回合法范围（纯函数）
    frame.startFrame = frame.startFrame.coerceIn(0L, totalFrames)   // 起点夹进 [0, 总帧数]
    frame.endFrame = frame.endFrame.coerceIn(0L, totalFrames)   // 终点同样夹
    if (frame.endFrame <= frame.startFrame) {   // 终点早于起点（或相等）= 非法
        frame.endFrame = min(totalFrames, frame.startFrame + 1)   // 强制撑到至少 1 帧长
    }
}
