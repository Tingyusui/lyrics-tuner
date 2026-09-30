// ============================================
// 【Project.kt】数据模型：字帧 / 音符块 / 变调关键帧 + 纯函数
// "纯函数" = 输入相同输出必相同、不碰界面不碰音频 —— 这样能直接单测
// ============================================
package tuner.model

// 【借 Compose 的可变状态】—— 这是"改了数据界面立刻重画"的关键，
// 详见文件末尾【为什么数据模型要写成 Compose 状态】那段说明
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import kotlin.math.max
import kotlin.math.min

// ============================================
// 【简谱】下房子里装的数字（简谱用数字记谱：1=do 2=re 3=mi 4=fa 5=sol 6=la 7=si）
// -1 = 还没填（房子空着）/ 0 = 休止符（简谱里的 0）/ 1..7 = 音级
// 为什么用 Int 而不是 String：它本质是个有限的枚举值，用整数便于做"高低八度点"
// 和以后"从 MIDI 音高反推简谱"。
// ============================================
const val JIANPU_EMPTY = -1    // 未填
const val JIANPU_REST = 0      // 休止符

// 【高低八度点】简谱里在数字上方加点 = 高八度，下方加点 = 低八度（惯例最多两个点）
const val JIANPU_OCTAVE_MAX = 2   // 八度点最多 ±2 个（再多点房子就装不下了）

// 简谱值 → 显示文字（未填就是空串，房子保持空着）
fun jianpuLabel(value: Int): String = when {
    value < 0 -> ""
    value == JIANPU_REST -> "0"
    else -> value.toString()
}

// 【八度点文字化】给状态栏用："高八度点 1 个" / "低八度点 2 个" / "无"
fun jianpuOctaveLabel(octave: Int): String = when {
    octave > 0 -> "高八度点 $octave 个"
    octave < 0 -> "低八度点 ${-octave} 个"
    else -> "无八度点"
}

// ============================================
// 【调性 Key】用户要求："我应该能给整首歌曲定调性，比如 F 调，默认 C 调"
//
// 简谱是【首调记谱】："1" 永远是这首歌主音上的 do，所以换算绝对音高必须知道调性：
//   C 调：1=C4(60)  2=D4  3=E4 ...（和"固定调"一样）
//   F 调：1=F4(65)  2=G4  3=A4 ...（整体往上挪了 5 个半音）
// 所以调性 = "主音的半音数"（C=0, C#=1, D=2, ... B=11），换算时加上它即可。
// 12 个调全列出（用户举例 F/C#/Gb/A）：
// ============================================
// 调性：主音半音数 0~11（0 = C 调，默认）
const val KEY_C = 0
const val KEY_MAX = 11   // 最大 = B 调（12 个调一个八度）

// 调性 → 名字（状态栏/钢琴窗显示用；升降号用 # 和 b 两种写法都列出）
val KEY_NAMES = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")   // 升号写法
val KEY_NAMES_FLAT = listOf("C", "Db", "D", "Eb", "E", "F", "Gb", "G", "Ab", "A", "Bb", "B")   // 降号写法

// 调性 → 显示名（默认升号写法；Gb/Bb/Db/Eb/Ab 这几个"习惯用降号"的调用降号写法）
fun keyName(key: Int): String {
    val k = ((key % 12) + 12) % 12
    return if (k in setOf(1, 3, 6, 8, 10)) KEY_NAMES_FLAT[k] else KEY_NAMES[k]
}

// ============================================
// 【简谱 → 绝对音高（MIDI 音高）】—— 本工程唯一的"音高换算"入口
//
// 【乐理：简谱是首调（movable do），不是绝对音高】
//   简谱里的 1 2 3 4 5 6 7 是【音级/唱名】（do re mi fa sol la si），它只说明
//   "这个音在主音上方第几级"，**本身不含任何绝对音高信息**。
//   要让数字变成能发声的频率，必须再给两个信息：
//     ① 主音是谁（调性，key）—— 这就是"调性偏移"；
//     ② 它在哪个八度（简谱数字上下的点）。
//   所以：绝对音高 = 主音音高 + 该音级相对主音的半音数 + 12 × 八度点
//
// 【大调音阶的半音结构】（全全半全全全半，这是 1..7 半音数表的来源）
//   1→2 全音(2) 2→3 全音(2) 3→4 半音(1) 4→5 全音(2) 5→6 全音(2) 6→7 全音(2) 7→1 半音(1)
//   从主音累加：1=0  2=2  3=4  4=5  5=7  6=9  7=11（正好是一个大调音阶）
//
// 【同一个 1，不同调 = 不同音高】（换调性 = 全曲简谱同时移调）
//   C 调 1 = C4(60)   D 调 1 = D4(62)   F 调 1 = F4(65)
//   G 调 1 = G4(67)   A 调 1 = A4(69)   B 调 1 = B4(71)
//   C#/Db 调 1 = 61   Eb 调 1 = 63      Gb/F# 调 1 = 66   Ab 调 1 = 68   Bb 调 1 = 70
//
// 【"不带点的 1"落在哪个八度】本工程约定：主音取【中央 C 所在的那个八度（C4~B4，MIDI 60~71）】。
//   即：C 调 1=C4、A 调 1=A4 —— 不带点的音级永远落在这个中央八度里，跨调时位置可预期
//   （这正符合"简谱中音区 = 小字一组"的习惯）。要更低的八度就用低八度点（-12），更高用高八度点（+12）。
//
// 【0 = 休止符（不响）；-1 = 还没填（不响）】→ 返回 null，调用方跳过。
//
// 【为什么 key 故意不给默认值】这条是踩过坑的教训：
//   以前写成 `key: Int = KEY_C`，于是有两处调用（填简谱的试听、加八度点的试听）漏传了 key，
//   编译不报错、行为悄悄变成"按 C 调算" —— 用户一听就发现"非 C 调时试听音高不对"。
//   ★ 凡是"漏了它就会算错、但不会有任何报错"的参数，都不要给默认值：让编译器替我们查。
//
// 【为什么放在模型层（纯函数）】换算规则和"播放/界面"无关，放这里能直接单测；
// 播放触发（TunerState.driveSynth）、钢琴窗显示（PianoRollView）用的是同一个函数
// —— 所以"听到的"和"看到的"必然一致。
// ============================================
const val JIANPU_BASE_PITCH = 60   // 基准：C 调不带点的 1 = 中央 C（MIDI 60，科学音高记号 C4）

// 【音级 → 相对主音的半音数】大调音阶（全全半全全全半）累加出来的那张表
val JIANPU_SEMITONES = mapOf(1 to 0, 2 to 2, 3 to 4, 4 to 5, 5 to 7, 6 to 9, 7 to 11)

fun jianpuToMidiPitch(
    jianpu: Int,                              // 音级：1..7（0=休止符、-1=未填 → 返回 null）
    octave: Int,                              // 八度点：±1 = 高/低八度（每个点 ±12 半音）
    key: Int,                                 // ★ 调性（主音半音数 0..11）：漏传就会算错，所以不给默认值
    basePitch: Int = JIANPU_BASE_PITCH,        // 基准音高（默认中央 C；换基准才需要动它）
): Int? {
    val semi = JIANPU_SEMITONES[jianpu] ?: return null   // 0/-1/越界 = 不响（null）
    val keyShift = ((key % 12) + 12) % 12                // 调性主音的半音数（夹进 0~11，负数也安全）
    // 主音音高 + 音级半音数 + 八度点×12，最后夹进 MIDI 的 0~127
    return (basePitch + keyShift + semi + octave * 12).coerceIn(0, 127)
}

// 【MIDI 音高 → 名字】（钢琴窗行名：非 C 调也要显示绝对音高，如 F4 / G#4 / Bb4）
fun pitchName(pitch: Int): String {
    val p = pitch.coerceIn(0, 127)
    val name = KEY_NAMES_FLAT[p % 12]                    // 用降号写法（和习惯一致）
    val octave = (p / 12) - 1                            // MIDI 60 = C4（0 号 = C-1）
    return "$name$octave"
}

// ============================================
// 【LyricChar】歌词里的"一个字"（解析结果）
//
// 【为什么要和字帧分开】用户把模型讲得很清楚（原话）：
//   "字帧是字帧！文字和字帧不绑定，你只需要保证实时渲染字帧上的文字就好了！"
// 所以：
//   · 字帧 = 打在音频上的【时间槽】（起点/终点/简谱/音符）
//   · 文字 = 歌词文本解析出来的【一串字】，按序号贴到字帧上【实时渲染】
// 两边各管各的：改歌词不动任何时间；删字帧只是"少了一个时间槽"，
// 后面的时间槽下标前移，贴上去的字自然就跟着换 —— 这才是"整体向前移位"。
//
// noteSlots = 这个字要唱几个音（默认 1 个 = 这个字本身；每多一个连字符就 +1，
//             所以 "啊——" = 1 + 2 = 3 个音）；它属于【歌词】，
//             不属于字帧，所以改歌词时槽数自动跟着变，不用迁移任何数据。
// ============================================
data class LyricChar(
    val text: String,       // 字面（如「啊」）
    val noteSlots: Int = 1, // 这个字占几个音符槽（连字符会 +1）
)

// ============================================
// 【CharFrame】字帧：打在音频上的一个【时间槽】
// startFrame  = 起始帧；-1 表示"还没打轴"（正常创建出来就是已打轴的）
// endFrame    = 结束帧
// jianpu      = 下房子里的简谱数字（-1 未填 / 0 休止符 / 1..7）—— ★这就是这个槽的音高
// jianpuOctave= 高低八度点（±2）
// transposeCache = 变调关键帧轨算出的半音数（显示缓存，不改播放）
//
// ⚠️ 这里【没有 text 字段】—— 字帧上显示什么字，由 TunerProject.lyricTextAt(下标) 实时算。
//    这样"改歌词"永远不需要迁移/重排字帧数据，也就不会丢用户调好的时间。
// ============================================
class CharFrame(                            // 字帧 = 一个时间槽（文字由歌词按下标实时贴上来）
    startFrame: Long,                        // 构造参数：起始帧；-1 = 还没钉到时间轴上
    endFrame: Long,                          // 构造参数：结束帧
    transposeCache: Int = 0,                 // 构造参数：变调缓存初值
    jianpu: Int = JIANPU_EMPTY,              // 构造参数：简谱初值（-1 = 还没填）
    jianpuOctave: Int = 0,                   // 构造参数：高低八度点初值（0 = 不加点）
) {
    // 【可观察属性】每个字段都是 Compose 状态：
    // 拖字帧改 startFrame、按数字键改 jianpu …… 界面都会立刻重画
    var startFrame by mutableStateOf(startFrame)           // 起始帧（-1 = 未打轴）
    var endFrame by mutableStateOf(endFrame)               // 结束帧
    var transposeCache by mutableStateOf(transposeCache)   // 变调缓存（显示用，不改播放）
    var jianpu by mutableStateOf(jianpu)                   // 简谱数字（装在下房子里；-1 = 还没填）
    var jianpuOctave by mutableStateOf(jianpuOctave)       // 高低八度点（+1 = 上面一个点）

    // 【是否已打轴】startFrame >= 0 才算落在时间轴上了
    val isPlaced: Boolean get() = startFrame >= 0L   // 是否已打轴：startFrame >= 0 才算钉到时间轴上了
}

// ============================================
// 【PitchKeyframe】升降调关键帧（手稿"升降调关键帧"）
// frame    = 生效位置（从这一帧起，变调 = semitone，直到下一个关键帧）
// semitone = 半音数（正=升调，负=降调，夹在 ±12）
// ============================================
class PitchKeyframe(   // 变调关键帧：从 frame 这一帧起，变调 = semitone，直到下一个关键帧
    frame: Long,       // 构造参数：生效位置
    semitone: Int,     // 构造参数：半音数
) {
    var frame by mutableStateOf(frame)         // 生效位置（可观察）
    var semitone by mutableStateOf(semitone)   // 半音数（+/- 键改它，阶梯曲线立刻变）
}

// ============================================
// 【为什么数据模型要写成 Compose 状态】—— 踩过的真坑，务必别改回去
//
// 用户实测报障："右键删除要等我播放再刷新 UI"、"按数字键输简谱没反应"。
// 根因：`project` 虽然用 mutableStateOf 包着，但它【里面的东西】以前是普通的
// MutableList / 普通 var。Compose 只能观察到"快照状态"的读写；往普通列表里
// add/remove、给普通 var 赋值，它完全不知道 —— 于是数据变了，界面不重画。
// 播放时之所以"看起来正常"，是因为播放线 position 每 16ms 变一次，
// 绘制块被反复重跑，顺手读到了新数据（搭了播放线的便车）。
//
// 所以：凡是"改了要立刻看见"的字段，一律用 mutableStateOf / mutableStateListOf。
// 这条规矩对【暂停状态】尤其重要 —— 打轴的大部分时间是不播放的。
// ============================================

// ============================================
// 【TunerProject】整个工程的数据：所有字帧 + 所有关键帧 + 选中项
// 用普通 class（里面是 SnapshotStateList，data class 的 equals 对它意义不大）
// ============================================
class TunerProject(   // 整个工程的数据：所有字帧 + 所有关键帧 + 选中项
    val sampleRate: Int,          // 采样率（40kHz），时间换算都靠它
    val totalFrames: Long,        // 全曲总帧数
) {
    // 【可观察列表】mutableStateListOf = 加/删/清空都会通知界面重画
    // （注意：list[i].startFrame = xxx 这种改元素字段的操作，靠的是
    //   CharFrame 自己的可观察属性，两者配合才完整）
    val chars = mutableStateListOf<CharFrame>()              // 所有字帧（时间槽，按时间从前到后）
    val keyframes = mutableStateListOf<PitchKeyframe>()      // 所有变调关键帧（按 frame 排序）
    // 【歌词的字】= 歌词文本解析出来的字序列（live：文本框一变就重解析）
    // 它和 chars 是两条独立的线：chars 管时间、lyricChars 管文字，靠【下标】对起来
    // （用户原话："字帧是字帧！文字和字帧不绑定，你只需要保证实时渲染字帧上的文字就好了"）
    val lyricChars = mutableStateListOf<LyricChar>()

    // 【选中项】Int? = 可空整数：null 表示没选中
    // 选中项也必须是可观察的：选中高亮、状态栏"选中了哪个字"都要立刻变
    var selectedChar by mutableStateOf<Int?>(null)       // 选中的字帧下标
    var selectedKeyframe by mutableStateOf<Int?>(null)   // 选中的关键帧下标

    // ============================================
    // 【调性】用户要求："我应该能给整首歌曲定调性，比如 F 调，默认 C 调"
    // 简谱是首调记谱："1" = 这首歌主音上的 do，所以换算绝对音高必须知道调性。
    // key = 主音的半音数（C=0 默认，C#=1，D=2 ... F=5，Gb=6 ... B=11）
    // ★ 也是可观察状态：改调性 → 简谱换算出的音高/钢琴窗的显示全部立刻变。
    // ============================================
    var key by mutableStateOf(KEY_C)   // 全曲调性（主音半音数 0~11；默认 C 调）

    // ============================================
    // 【字帧上显示什么字】—— 按下标实时取，不存储、不迁移
    // 第 i 个字帧 = 歌词里的第 i 个【音符槽】；多出来的槽取到空串（界面上画个占位符）。
    // 这就是用户说的"文字和字帧不绑定，只要保证实时渲染"：
    //   · 改歌词 → 时间槽一个都不动，只是显示的字跟着变
    //   · 删字帧 → 后面的槽下标前移，贴上去的字自然跟着换（"整体向前移位"）
    //
    // 【一字多音：槽 → 字 不是恒等映射！】
    // 连字符（"啊——"）或音游谱面的"滑音"（Slur）表示一个字唱多个音，
    // 于是【槽数 > 字数】：一个字要占连续的 N 个槽（N = LyricChar.noteSlots）。
    // 所以按下标取字必须过一层映射（lyricCharIndexAt），否则第 2 个音会显示成下一个字。
    // 普通歌词（每字 1 槽）时这个映射就是恒等，行为与以前完全一样。
    // ============================================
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

    /** 歌词一共需要几个音符槽（= 每个字占的槽数之和）—— 和 frameCount 比较才能算出"还有几个音没打轴" */
    val totalNoteSlots: Int get() = lyricChars.sumOf { it.noteSlots.coerceAtLeast(1) }

    // 【已打轴的字帧个数】（正常就等于 chars.size；留着当鲁棒性检查用）
    val placedCount: Int get() = chars.count { it.isPlaced }

    // 【前一个字帧的终点】给"不许越过邻居"的夹取用；没有前一个 = 0（曲首）
    fun prevEndBefore(index: Int): Long =   // 第 index 个字帧"能放的最早时间"（= 前一个的终点）
        chars.getOrNull(index - 1)?.takeIf { it.isPlaced }?.endFrame ?: 0L

    // 【后一个字帧的起点】没有后一个 = 曲尾
    fun nextStartAfter(index: Int): Long =   // 第 index 个字帧"能放的最晚时间"（= 后一个的起点）
        chars.getOrNull(index + 1)?.takeIf { it.isPlaced }?.startFrame ?: totalFrames
}

// ============================================
// 【顺序不变式】—— 用户要求："全部字帧一定是任何时候都是按时序从前到后依次
// 对应歌词的一段前缀的"（原话）
//
// 这条不变式有三层意思，缺一不可：
//   ① 已打轴的字帧必须正好是歌词的【一段前缀】（前面不能有"没打轴"的洞）
//   ② 时间必须【从前到后】（后一个的起点不许早于前一个的终点）
//   ③ 没打轴的字帧一律 startFrame = -1（"还没钉到时间轴上"的唯一表示）
//
// 为什么要有它：打轴本质是"把歌词按顺序钉到音频上"。一旦允许乱序（比如第 5 个字
// 比第 4 个字还早），播放线扫过时的音符触发顺序、概览、导出就全乱了；
// 用户也没法用"下一个待打轴的字"这种顺手的操作。
//
// 这三个纯函数就是不变式的"执行者 + 检查员"：
//   orderViolation() = 检查员（返回 null = 满足；否则返回中文原因，测试直接断言 null）
//
// 维护不变式的做法（见 TunerState）：
//   · 放置按序夹取、拖动/微调夹在邻居之间（不越界就不需要"改后缀"）
//   · 删除只删那一个，后面的字帧【整体前移】、时间不动（用户明确要求）
//   · 改歌词时"时间是资产、文字跟着歌词走"：已打轴的时间保留，文字按新歌词重排
// ============================================
fun orderViolation(chars: List<CharFrame>): String? {   // 检查顺序不变式；null = 满足，否则返回中文原因
    var seenUnplaced = false   // 是否已经遇见过"没打轴"的字帧
    var prevEnd = -1L          // 上一个已打轴字帧的终点
    for ((i, ch) in chars.withIndex()) {
        if (!ch.isPlaced) {   // 没打轴的字帧
            seenUnplaced = true
            // ③ 没打轴必须两端都是 -1（不允许"半打轴"：起点有值但终点没有）
            if (ch.startFrame != -1L || ch.endFrame != -1L) {
                return "第 ${i + 1} 个字帧没打轴，但时间不是 -1（${ch.startFrame}~${ch.endFrame}）"
            }
            continue
        }
        // ① 打轴的必须都在前面（前缀）：前面出现过没打轴的，这里就不该再出现打轴的
        if (seenUnplaced) {
            return "第 ${i + 1} 个字帧已打轴，但它前面还有没打轴的（必须是从前到后的一段前缀）"
        }
        // ② 时间必须递增：起点不许早于上一个的终点（相等 = 首尾相接，允许）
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

// ============================================
// 【parseLyrics】歌词文本 → 字帧列表（纯函数，可单测）
// 规则（手稿"连字符—一字多音"）：
//   ① 按行拆，去掉空行和纯空白行
//   ② 每行逐字生成一个字帧，startFrame = -1（未打轴）
//   ③ 字后面紧跟连字符（- — ～ ~）时：连字符不单独成帧，
//      而是给前一个字的音符槽 +1（"啊——" → 「啊」1 个字帧、2 个音符槽）
// ============================================
fun parseLyrics(text: String): List<LyricChar> {   // 歌词文本 → 字序列（纯函数，可单测）
    val result = mutableListOf<LyricChar>()   // 结果列表（保持歌词顺序）
    // ① 按行拆：\n 是换行符；isBlank() 过滤空行
    for (line in text.split("\n")) {   // 按行拆；\n 是换行符
        if (line.isBlank()) continue   // 空行/纯空白行跳过
        var lastIndex = -1                            // 上一个字在结果里的下标（连字符要给它加槽）
        for (ch in line) {   // 一行里逐字处理
            when {   // 按字符类型分三种情况
                // ② 空白字符（空格/Tab）当作字与字的分隔，直接跳过
                ch.isWhitespace() -> continue   // 空格/Tab 当分隔符，直接跳过
                // ③ 连字符：给上一个字的音符槽 +1（一字多音），自己不产生新字
                ch == '-' || ch == '—' || ch == '～' || ch == '~' -> {   // 连字符（四种写法都认）
                    if (lastIndex >= 0) {   // 只有前面确实有字才加槽
                        val prev = result[lastIndex]
                        // 【注意】槽数是【歌词】的属性，不是字帧的属性：
                        // 所以这里只改 LyricChar.noteSlots，字帧那边一个字节都不用动
                        // 每个连字符 = 多唱一个音 → 槽数 +1（默认 1 槽 = 这个字本身）
                        result[lastIndex] = prev.copy(noteSlots = prev.noteSlots + 1)
                    }
                    // 行首连字符没意义 → 丢弃
                }
                // ④ 普通字符：就是一个字（默认占 1 个音符槽）
                else -> {   // 普通字符：生成一个字
                    result.add(LyricChar(text = ch.toString()))   // 加进结果（保持歌词顺序）
                    lastIndex = result.size - 1                   // 记住它（后面跟连字符要加槽）
                }
            }
        }
    }
    return result   // 返回全部字
}

// ============================================
// 【effectiveTransposeAt】某时刻的变调半音数（纯函数，可单测）
// 规则：取 frame 之前（含）最近的关键帧的 semitone；没有关键帧 = 0
// keyframes 必须已按 frame 升序（TunerState 里维护）
// ============================================
fun effectiveTransposeAt(keyframes: List<PitchKeyframe>, frame: Long): Int {   // 某时刻的变调半音数（纯函数）：取 frame 之前（含）最近的关键帧值
    var result = 0                                    // 默认 0（不升不降）
    for (kf in keyframes) {   // 列表已按帧升序，遇到更晚的就停
        if (kf.frame <= frame) result = kf.semitone   // 只要关键帧在这帧之前，就刷新
        else break                                    // 列表有序，遇到更晚的停
    }
    return result   // 没有关键帧 = 0（不升不降）
}

// ============================================
// 【formatTime】帧 → "m:ss.mmm" 显示字符串（纯函数，可单测）
// 例：180.28s、40kHz → "3:00.280"
// ============================================
fun formatTime(frames: Long, sampleRate: Int): String {   // 帧 → "m:ss.mmm" 显示字符串（纯函数）
    val totalMs = frames * 1000 / sampleRate          // 帧转毫秒（整数除法，够显示精度）
    val minutes = totalMs / 60_000                    // 分钟
    val seconds = (totalMs % 60_000) / 1000           // 秒
    val millis = totalMs % 1000                       // 毫秒
    // %d 是整数占位，%03d = 补足 3 位（如 7 → 007）
    return "%d:%02d.%03d".format(minutes, seconds, millis)   // 例：180.28s、40kHz → "3:00.279"
}

// ============================================
// 【clampCharFrame】把字帧夹回合法范围（纯函数，可单测）
// end <= start 时强制至少 1 帧长；两端不许超出 [0, totalFrames]
// ============================================
fun clampCharFrame(frame: CharFrame, totalFrames: Long) {   // 把字帧夹回合法范围（纯函数）
    frame.startFrame = frame.startFrame.coerceIn(0L, totalFrames)   // 起点夹进 [0, 总帧数]
    frame.endFrame = frame.endFrame.coerceIn(0L, totalFrames)   // 终点同样夹
    if (frame.endFrame <= frame.startFrame) {   // 终点早于起点（或相等）= 非法
        frame.endFrame = min(totalFrames, frame.startFrame + 1)   // 强制撑到至少 1 帧长
    }
}
