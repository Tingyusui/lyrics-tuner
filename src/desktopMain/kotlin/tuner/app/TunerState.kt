// ============================================
// 【TunerState.kt】单一数据源：整个打轴器的"状态 + 命令"
// 单一数据源 = 界面只从这里读状态、只调这里的命令改状态；
// 状态变了界面自动重画（声明式），界面永远不自己存数据
// ============================================
package tuner.app

// 借 Compose 的可变状态：mutableStateOf 改了会自动重画界面
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

// 借 Rachel 的协程工具：Coroutines.io {} 把重活扔到 IO 线程池
// 借协程作用域 launch：Coroutines.io/main 是 suspend 函数，要在协程里调
// EmptyCoroutineContext 在 kotlin.coroutines（标准库），不在 kotlinx.coroutines
import love.yinlin.coroutines.Coroutines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.coroutines.EmptyCoroutineContext

// 借工程状态与模型
import tuner.Constants
import tuner.audio.AudioPlayer
import tuner.audio.AudioLoadException
import tuner.audio.LoadedAudio
import tuner.audio.NoteSynth
import tuner.audio.OnsetDetector
import tuner.audio.Onsets
import tuner.audio.Spectrogram
import tuner.audio.WaveformPeaks
import tuner.audio.VocalIsolator
import tuner.audio.loadAudio
import tuner.lyrics.RachelPackager   // .rachel 打包/解包（纯函数）
import tuner.lyrics.RachelSlots      // 槽位名（audio/accompaniment/tuner…）
import tuner.model.CharFrame
import tuner.model.JIANPU_EMPTY
import tuner.model.JIANPU_OCTAVE_MAX
import tuner.model.JIANPU_REST
import tuner.model.PitchKeyframe
import tuner.model.Timeline
import tuner.model.TunerFile        // 工程数据 JSON（编解码 + 与模型的转换）
import tuner.model.TunerFileDto
import tuner.model.TunerSettingsDto
import tuner.model.TunerProject
import tuner.model.clampCharFrame
import tuner.model.effectiveTransposeAt
import tuner.model.formatTime
import tuner.model.jianpuLabel
import tuner.model.jianpuOctaveLabel
import tuner.model.jianpuToMidiPitch
import java.io.File
import javax.sound.sampled.AudioFormat

import tuner.audio.PianoRenderer
import tuner.audio.WavWriter
import tuner.model.keyName
import tuner.model.parseLyrics
import tuner.model.pitchName

// ============================================
// 【TunerState】所有状态集中在这里（构造时传入 sampleRate/totalFrames 前
// 先建一个"空工程"，载入音频后重建）
// ============================================
class TunerState {

    // ============================================
    // 【状态区】mutableStateOf 包住的状态变了会自动重画对应界面
    // ============================================

    // 【音频】null = 还没载入（空态）
    var audio by mutableStateOf<LoadedAudio?>(null)   // null = 还没载入
        private set                                   // 外部只能读，改要走 openAudio
    // 【伴奏】MOD 加载时把伴奏轨也留着（accompaniment.rachelres）——
    // "纯人声 = 原曲 − 伴奏"要两条轨都在才能算；手动打开的音频没有伴奏（null）
    var accompAudio by mutableStateOf<LoadedAudio?>(null)   // 伴奏轨（MOD 加载时留下；手动打开 = null）
        private set
    var peaks by mutableStateOf<WaveformPeaks?>(null)   // 峰值金字塔（画波形的数据源）
        private set
    var player by mutableStateOf<AudioPlayer?>(null)   // 播放器（载入时创建）
        private set

    // 【工程】字帧 + 关键帧 + 选中项；载入音频后重建
    // （空工程的采样率用 Constants.DEFAULT_SAMPLE_RATE：还没载入音频时时间换算也要有个一致的基准）
    var project by mutableStateOf(TunerProject(sampleRate = Constants.DEFAULT_SAMPLE_RATE, totalFrames = 0L))   // 工程：字帧 + 关键帧 + 选中项（载入音频后重建）
        private set   // 外部只读，改动走本类的方法

    // 【视窗】所有轨道共用的取景框（播放线跨轨对齐的关键）
    var timeline = Timeline(totalFrames = 0L)   // 视窗：所有轨道共用（播放线跨轨对齐的关键）
        private set

    // 【播放状态】isPlaying 变了传输条的 ▶/⏸ 自动切换
    var isPlaying by mutableStateOf(false)   // 是否在播（变了传输条的 ▶/⏸ 自动切换）
        private set

    // 【倍速】0.5 / 0.75 / 1.0
    // @JvmName 加在 setter 上（委托属性本体不适用），避开和 fun setSpeed(F) 的 JVM 签名冲突
    var speed by mutableStateOf(1.0f)   // 倍速 0.5 / 0.75 / 1.0
        @JvmName("setSpeedProperty") private set

    // 【八度】钢琴卷帘当前显示的八度（C4 起），↑↓ 键换
    // @JvmName 加在 setter 上，避开和 fun setOctave(I) 的 JVM 签名冲突
    var octave by mutableStateOf(4)   // 钢琴卷帘当前显示的八度（C4 起）
        @JvmName("setOctaveProperty") private set

    // 【歌词原文】textbox 内容（生成字帧的来源）
    var lyricsText by mutableStateOf("")   // 歌词框内容（生成字帧的来源）

    // 【状态栏消息】载入结果/错误提示/提示语都写这里
    // internal set：内部协作者（PianoBaker）也要写状态栏；对外仍是只读
    var statusMessage by mutableStateOf("请打开音频文件（FLAC/WAV）")   // 状态栏消息（载入结果/错误/操作反馈都写这里）
        internal set

    // 【加载中】解码 300ms 期间给个提示（外部也能置位：打开文件对话框时）
    var isLoading by mutableStateOf(false)   // 解码中标志（状态栏尾部显示"处理中…"）

    // ============================================
    // 【.rachel 工程文件】用户要求（2026-10-05）：
    //   "做一下保存逻辑：……做功能打包导出成 *.rachel。然后所有之后的修改就在该 rachel 文件的基础上。
    //    …… mod 文件夹只能导入，第一次一定要导出成 rachel 文件后面才能面向 rachel 文件做保存。"
    //
    // 三个状态：
    //   · mediaSourceDir = 从哪个 MOD 目录导入的（**只读来源**，我们从不往里写）；
    //   · mediaFiles    = 打开 .rachel 时把媒体槽位落成的临时文件（重写时按需读，不占内存）；
    //   · currentArchive= 当前的 .rachel（**保存目标**；null = 还没导出过，"保存"要提示先导出）。
    // 打包/解包本体是纯函数（lyrics/RachelPackager.kt、model/TunerFile.kt），这里只做"应用动作"。
    // ============================================
    // 【为什么 setter 是 internal 而不是 private】自动保存**必须有保存目标才会动作**
    // （MOD 是只读来源，没有 .rachel 时按设计什么也不做）。所以"2 秒定时器到底会不会触发"
    // 这条测试必须先给出一个保存目标；Kotlin 的 internal 正好让同模块的测试能设、外部不能乱设。
    var currentArchive by mutableStateOf<File?>(null)   // 当前 .rachel（保存目标）
        internal set

    // ============================================
    // 【自动保存】用户 2026-10-05："暂时不要自动保存，或者你可以设计，但是默认关闭。"
    // → 做了，但**默认关**：开了之后"最后一次编辑 2 秒没再动"就自动 ⌘S 一次
    //（只在已经有工程文件时才有意义；没导出过时仍然靠关闭提示兜底）。
    // 为什么去抖：打轴时一秒能改十几次，每次都重写 120MB 的归档太浪费。
    // ============================================
    var autoSave by mutableStateOf(false)               // 自动保存开关（默认关）
        @JvmName("autoSaveProperty") private set        // 避开和下面 fun setAutoSave 的 JVM 签名冲突（同 octave 的做法）
    private var autoSaveTimer: java.util.Timer? = null

    fun setAutoSave(v: Boolean) {   // 界面开关调这里
        autoSave = v
        if (!v) autoSaveTimer?.cancel()
        // 【就地把话说清楚】用户 2026-10-05 追问"你自己能看到自动保存吗"——查下来一个真问题：
        // 打开开关但**还没有工程文件**时（没导出过 .rachel），自动保存按设计什么也不做，
        // 界面上却只写"2 秒后自动 ⌘S"，用户会以为它坏了 ✗ → 这里在打开的那一刻就说清前提。
        statusMessage = when {
            !v -> "自动保存：关"
            currentArchive == null -> "自动保存：开 —— 但还没有工程文件：先在左栏点「导出为 .rachel…」，之后编辑才会自动保存"
            else -> "自动保存：开（最后一次编辑 2 秒后自动 ⌘S）"
        }
    }

    /** 编辑后调度一次自动保存（markEdited 里调；只在有工程文件时） */
    private fun scheduleAutoSave() {
        autoSaveTimer?.cancel()
        val task = object : java.util.TimerTask() {
            override fun run() {
                CoroutineScope(EmptyCoroutineContext).launch {
                    Coroutines.main {   // 保存要回主线程（Compose 状态别在后台线程碰）
                        if (autoSave && archiveDirty) saveRachel()
                    }
                }
            }
        }
        autoSaveTimer = java.util.Timer().apply { schedule(task, 2000) }
    }
    var archiveDirty by mutableStateOf(false)           // 有没有未保存的改动（界面显示 ●）
        private set
    var songId by mutableStateOf<String?>(null)         // 媒体 id（MOD 目录名 / 归档 media id）
        private set
    var songName by mutableStateOf<String?>(null)       // 歌名（来自 MOD 的 config）
        private set
    // ============================================
    // 【界面回调】对话框属于界面层（Swing），而菜单栏/键盘只负责"动作 → 调用"。
    // TunerScreen 启动时把自己的对话框回调登记进来；这样：
    //   · 键盘（⇧⌘S 等）不依赖 Swing，测试里也能换成假回调；
    //   · 顶部菜单栏（Main.kt 里装的 JMenuBar）也能用同一套回调（菜单项 → 弹对话框）。
    // null = 界面还没挂上（菜单里点它会没反应 —— 但菜单只有在界面起来后才装）。
    // ============================================
    // ============================================
    // 【帮助页开关】用户 2026-10-04："给所有的操作逻辑做一个帮助页，当然也放在顶栏。
    // 那一堆文字就可以去掉了。"
    // 三个入口切同一个开关：顶栏菜单「帮助 → 使用帮助」/ F1 / 传输条上的「?」按钮。
    // ============================================
    var showHelp by mutableStateOf(false)
        private set

    fun toggleHelp() {
        showHelp = !showHelp
        if (showHelp) statusMessage = "使用帮助（F1 或 Esc 关闭）"
    }

    var exportDialog: (() -> Unit)? = null            // 导出为 .rachel…（⇧⌘S / 菜单"导出为"）
    var openAudioDialog: (() -> Unit)? = null         // 打开音频…（⌘O / 菜单）
    var openRachelDialog: (() -> Unit)? = null        // 打开 .rachel 工程…（菜单）
    var openModDialog: (() -> Unit)? = null           // 加载 MOD 文件夹…（菜单）
    var importLyricsDialog: (() -> Unit)? = null      // 导入歌词/谱面…（菜单）
    var exportWavDialog: (() -> Unit)? = null         // 导出 WAV…（菜单）
    private var mediaSourceDir: File? = null            // 只读的 MOD 来源目录
    private var mediaFiles: Map<String, File> = emptyMap()   // 已解出来的媒体槽位（打开 .rachel 后）

    // 【试听】MIDI 合成器（打不开会自动降级）
    val noteSynth = NoteSynth()   // MIDI 试听（打不开会自动降级，不影响其他功能）

    // ============================================
    // 【混音】用户要求："钢琴和字帧分别的音量调节，还能分开控制静音"
    // 两条独立的线：
    //   audioVolume / audioMuted = 字帧/伴奏（AudioPlayer 的输出线，走"缩放采样值"）
    //   pianoVolume  / pianoMuted  = 钢琴试听（NoteSynth 的 CC7/通道静音，走 MIDI 标准）
    // 【跨平台】两条线都刻意避开了系统混音器的 MASTER_GAIN：
    //   那个在 Windows/macOS/Linux 上支持参差不齐（有的直接抛异常）；
    //   "乘采样系数"和"MIDI 标准控制器"在哪都一样。
    // ============================================
    // @JvmName 加在 setter 上：避开和下面 fun setXxx() 的 JVM 签名冲突（同 TunerState 里 speed 的做法）
    var audioVolume by mutableStateOf(1.0f)   // 字帧/伴奏音量 0~1
        @JvmName("audioVolumeProperty") private set
    var audioMuted by mutableStateOf(false)   // 字帧/伴奏静音
        @JvmName("audioMutedProperty") private set
    var pianoVolume by mutableStateOf(1.0f)    // 钢琴试听音量 0~1（软合成本身电平低，默认别打折）
        @JvmName("pianoVolumeProperty") private set
    var pianoMuted by mutableStateOf(false)    // 钢琴试听静音（M）
        @JvmName("pianoMutedProperty") private set
    // 【M/S 的 S（Solo）】用户 2026-10-04："改成 M S 表示 Mute 和 Solo 吧，这个逻辑你要会写。"
    // 规则是纯函数（见 app/Mixer.kt）：Mute 优先于 Solo；Solo 非独占 —— 任一轨 solo 时，
    // **未 solo 的轨**静音。所以这里只存两个开关，真正"响不响"由 Mixer.isAudible 推出来。
    var pianoSolo by mutableStateOf(false)     // 钢琴 solo
        @JvmName("pianoSoloProperty") private set
    var audioSolo by mutableStateOf(false)     // 伴奏/字帧 solo
        @JvmName("audioSoloProperty") private set

    // 【设字帧/伴奏音量】同步给播放器（写线程每次写块都读最新值，实时生效）
    fun setAudioVolume(v: Float) {
        audioVolume = if (v.isNaN() || v.isInfinite()) audioVolume else v.coerceIn(0f, 1f)
        player?.setVolume(audioVolume)
        statusMessage = "伴奏音量 → ${"%d%%".format((audioVolume * 100).toInt())}${if (audioMuted) "（已静音）" else ""}"
    }

    // ============================================
    // 【M/S 的应用点 —— 只有这一处】界面上的 M/S 按钮只改开关，这里统一把
    // "开关组合 → 各条线实际响不响"推给引擎（规则本身在 app/Mixer.kt，纯函数、有真值表测试）。
    // 这样就不会出现"两个按钮各管各的、组合起来行为不对"的问题。
    // ============================================
    private fun applyMixer() {
        val midiOn = Mixer.isAudible(MixLine.PIANO, pianoMuted, pianoSolo, audioMuted, audioSolo)
        val audioOn = Mixer.isAudible(MixLine.AUDIO, pianoMuted, pianoSolo, audioMuted, audioSolo)
        noteSynth.setMuted(!midiOn)      // 实时兜底那条路（试听）
        player?.setPianoMuted(!midiOn)   // 烘焙进播放的钢琴轨
        player?.setMuted(!audioOn)       // 伴奏/字帧（照常写零数据，节拍不乱）
    }

    /** 现在这条线实际响不响（界面可以据此显示"被 solo 压住了"这类状态） */
    fun isLineAudible(line: MixLine): Boolean =
        Mixer.isAudible(line, pianoMuted, pianoSolo, audioMuted, audioSolo)

    /** 是否处于 Solo 模式（任一轨 solo） */
    val soloActive: Boolean get() = Mixer.soloActive(pianoSolo, audioSolo)

    // 【设字帧/伴奏静音】true = 静音（照常写零数据，节拍不乱）
    fun setAudioMuted(m: Boolean) {
        audioMuted = m
        applyMixer()
        statusMessage = if (m) "伴奏 M 已按下（字帧/伴奏不出声，播放/打轴照常）" else "伴奏 M 已抬起"
    }

    // 【设字帧/伴奏 Solo】S：solo 期间**其它**线静音（非独占：两条都 solo 就都响）
    fun setAudioSolo(v: Boolean) {
        audioSolo = v
        applyMixer()
        statusMessage = if (v) "伴奏 S 已按下（只听到伴奏；再点一次取消）" else "伴奏 S 已抬起"
    }

    // 【设钢琴音量】同步给合成器（CC7，实时生效）
    fun setPianoVolume(v: Float) {
        pianoVolume = if (v.isNaN() || v.isInfinite()) pianoVolume else v.coerceIn(0f, 1f)
        noteSynth.setVolume(pianoVolume)          // 实时兜底那条路（Gervill CC7）
        player?.setPianoVolume(pianoVolume)       // 烘焙轨这条路（混音时乘系数）—— 两条路音量一致
        statusMessage = "钢琴音量 → ${"%d%%".format((pianoVolume * 100).toInt())}${if (pianoMuted) "（已静音）" else ""}"
    }

    // 【设钢琴 Mute】true = 钢琴静音（试听/播放里的琴声都不响；字面 M）
    fun setPianoMuted(m: Boolean) {
        pianoMuted = m
        applyMixer()
        statusMessage = if (m) "钢琴 M 已按下（试听/播放的琴声不响）" else "钢琴 M 已抬起"
    }

    // 【设钢琴 Solo】S：solo 期间其它线静音（非独占）
    fun setPianoSolo(v: Boolean) {
        pianoSolo = v
        applyMixer()
        statusMessage = if (v) "钢琴 S 已按下（只听到琴声；再点一次取消）" else "钢琴 S 已抬起"
    }

    // ============================================
    // 【纯人声】用户需求（2026-09-25）："用原曲和伴奏做纯人声试试，这样听得清楚，
    //   mel 谱图也干净，不用特别卡阈值了。"
    //
    // 【audioMode】当前听哪条轨（也是谱图用哪条轨算的依据）：
    //   · "mix"      = 原曲（audio：MOD 的 audio 槽位 / 打开的音频文件）
    //   · "vocal"    = 纯人声（原曲 − 伴奏，VocalIsolator 提取）
    //   · "accomp"   = 纯伴奏（听清伴奏对时间用）
    // 【为什么谱图跟着 audioMode 走】人声轨上谱图最干净（伴奏的鼓点/和声全消掉了），
    //   阈值不用卡 80% 也能看清旋律 —— 这正是用户要的效果。
    // ============================================
    var audioMode by mutableStateOf("mix")   // 当前听哪条轨："mix"=原曲 / "vocal"=纯人声 / "accomp"=伴奏
        @JvmName("audioModeProperty") private set
    var vocalAudio by mutableStateOf<LoadedAudio?>(null)   // 纯人声（提取好后常驻，null = 还没提取）
        private set
    var vocalExtracting by mutableStateOf(false)   // 正在提取（几十~几百 ms，状态栏提示）
        private set

    // ============================================
    // 【各模式各自的波形峰值】★ 用户报障"音频波形显示要同步"的修复
    //
    // 【病根】以前切到「人声/伴奏」时，播放器换轨、谱图也换轨重算，
    // 唯独【波形】还是原曲的峰值金字塔 —— 耳朵听的是人声、眼睛看的是原曲，
    // 精校时对不上（人声里没有的鼓点还在波形上鼓着）。这些峰值其实早就建好了
    // （伴奏在 openMod 里建过、人声在 makeVocalIsolate 里建过），只是被丢掉，
    // 没存进状态。现在各存一份，applyAudioMode 换轨时连波形一起换 ——
    // 播放、谱图、波形三条线永远同一条轨。
    // ============================================
    private var mixPeaks: WaveformPeaks? = null        // 原曲的波形峰值（installAudio 时存）
    private var accompPeaks: WaveformPeaks? = null     // 伴奏的波形峰值（openMod 解出伴奏时存）
    private var vocalPeaks: WaveformPeaks? = null      // 纯人声的波形峰值（makeVocalIsolate 提取完存）

    /** 切换听哪条轨（mix/vocal/accomp）；切到 vocal 而还没提取时先提取 */
    fun setAudioMode(mode: String) {
        if (mode == audioMode) return
        if (mode == "vocal" && vocalAudio == null) {
            makeVocalIsolate()                   // 还没有人声就先提取
            return
        }
        audioMode = mode
        // 【切换】把对应的音频装进播放线（vocal/accomp 都是人声/伴奏的 LoadedAudio）
        applyAudioMode()
        statusMessage = when (mode) {
            "vocal" -> "切换到纯人声（原曲 − 伴奏）· 谱图用纯人声算，阈值不用卡高"
            "accomp" -> "切换到纯伴奏（听清伴奏对时间）"
            else -> "切换到原曲"
        }
    }

    /** 按当前 audioMode 把对应的音频装进播放线（不重建工程，只换音频源） */
    private fun applyAudioMode() {
        val target = when (audioMode) {
            "vocal" -> vocalAudio
            "accomp" -> accompAudio
            else -> audio
        } ?: return
        val wasPlaying = isPlaying
        val pos = position
        player?.close()
        player = AudioPlayer(target)
        player?.setVolume(audioVolume)
        player?.setMuted(audioMuted)
        // 播放位置保持（换轨不打断打轴位置）
        player?.seek(pos.coerceAtMost(target.frames - 1).coerceAtLeast(0L))
        position = pos
        if (wasPlaying) player?.play(pos)
        // ★【波形跟着换轨】播放、谱图、波形三条线必须同一条轨（用户报障"音频波形显示要同步"）。
        // 峰值都是提前建好缓存的（原曲在 installAudio、伴奏在 openMod、人声在 makeVocalIsolate），
        // 这里只是换引用，瞬间完成 —— 波形立刻画成当前正在听的那条轨。
        peaks = when (audioMode) {
            "vocal" -> vocalPeaks
            "accomp" -> accompPeaks
            else -> mixPeaks
        }
        piano.invalidate()   // 烘焙轨的混音源变了 → 重渲
    }

    // ============================================
    // 【提取纯人声】原曲 − 伴奏（VocalIsolator，采样对齐 + 增益匹配）
    // 后台算（48kHz 全曲几十~几百 ms），算完装状态 + 重算谱图。
    // 【需要什么】原曲（audio）和伴奏（accompAudio）都在 —— MOD 加载时两条都留着；
    //   手动打开单个音频文件时没有伴奏，给中文说明。
    // ============================================
    fun makeVocalIsolate() {
        val song = audio
        val accomp = accompAudio
        if (song == null || accomp == null) {
            statusMessage = "做纯人声需要原曲和伴奏两条轨（MOD 加载时两条都有；手动打开的音频没有伴奏）"
            return
        }
        if (song.format.sampleRate.toInt() != accomp.format.sampleRate.toInt()) {
            statusMessage = "原曲与伴奏的采样率不一致（${song.format.sampleRate.toInt()} vs ${accomp.format.sampleRate.toInt()} Hz），做不了纯人声"
            return
        }
        vocalExtracting = true
        statusMessage = "正在提取纯人声（原曲 − 伴奏，采样对齐中）…"
        CoroutineScope(EmptyCoroutineContext).launch {
            Coroutines.io {
                try {
                    val result = VocalIsolator.extract(song, accomp)
                    val vPeaks = WaveformPeaks.build(result.pcm, result.channels)   // 人声波形峰值：换轨时波形要跟着换（见 vocalPeaks 的说明）
                    val vocal = LoadedAudio(
                        file = song.file,                    // 来源仍是原曲文件（状态栏显示名用）
                        format = AudioFormat(
                            javax.sound.sampled.AudioFormat.Encoding.PCM_SIGNED,
                            song.format.sampleRate, 16, result.channels,
                            result.channels * 2, song.format.sampleRate, false,
                        ),
                        frames = result.pcm.size.toLong() / result.channels,
                        pcm = result.pcm,
                    )
                    Coroutines.main {
                        vocalAudio = vocal
                        vocalPeaks = vPeaks          // 人声波形峰值缓存起来（applyAudioMode 换轨时用）
                        audioMode = "vocal"
                        // 【状态栏先说成功，再做可能失败的后续】★ 踩过的坑：applyAudioMode/
                        // startSpectrogramBuild 在回填中途抛异常的话，排在后面的
                        // statusMessage 赋值根本不执行 → 状态栏永远停在"正在提取…"，
                        // 用户以为卡死（实测就是这样）。先说成功，后续失败再单独报。
                        statusMessage = "已提取纯人声（对齐偏移 ${result.offsetFrames} 帧、增益 ${"%.2f".format(result.gain)}）· " +
                            "谱图已切换为纯人声 · 播放/试听听到的是人声轨"
                        runCatching {
                            applyAudioMode()
                            // ★ 谱图用纯人声重算（伴奏消掉了，谱面干净，阈值不用卡高）
                            startSpectrogramBuild(vocal)
                        }.onFailure { e ->
                            statusMessage = "人声已提取，但切换/重算谱图失败：${e.message}"
                        }
                        // ★【完成信号放最后】vocalExtracting=false 是外部（状态栏/测试）判断
                        // "提取完成"的唯一信号 —— 必须等换播放器、换波形峰值、起谱图全部做完
                        // 再关。原来放在 audioMode 之前，观察者可能看到"已完成"但波形还没换
                        // （实测：端到端测试抓住过这个竞态 —— peaks 还是原曲的）。
                        vocalExtracting = false
                    }
                } catch (e: Exception) {
                    Coroutines.main {
                        vocalExtracting = false
                        statusMessage = "纯人声提取失败：${e.message}"
                    }
                }
            }
        }
    }

    // 【同步初始值】把音量/静音的初值发给合成器（两边口径一致；合成器可能打不开，忽略即可）
    init {
        runCatching {
            noteSynth.setVolume(pianoVolume)
            noteSynth.setMuted(pianoMuted)
        }
    }

    // ============================================
    // 【重画计数器 editRevision】—— "改了数据界面要立刻变"的第二道保险
    //
    // 【第一道（根因）】工程数据本身已经全是 Compose 可观察状态（见 Project.kt 末尾的说明）：
    // project.chars / keyframes 是 SnapshotStateList，CharFrame 的每个字段是 mutableStateOf。
    // 用户报的"右键删除要等我播放再刷新 UI"、"按数字键输简谱没反应"，根因就是
    // 这些以前是普通 MutableList / 普通 var —— 数据改了，界面收不到通知；
    // 一播放，播放线每 16ms 变一次，绘制块被反复重跑，才"顺手"把新数据画出来。
    //
    // 【第二道（这个计数器）】每次"改工程数据"都 +1，界面把它和视窗一起当 key 用：
    // key 一变 → 那段子树重建 → 绘制修饰符是新的 → 必然重画。
    // 为什么要多这一道：绘制层用 drawWithCache，"绘制期读到的状态变了要不要重算缓存"
    // 在不同 Compose 版本上并不一致（本工程实测踩过：暂停时滚轮平移视窗，值变了画面纹丝不动）。
    // 代价只是"编辑时重建一个画布"，换来的是不挑 Compose 版本、也不会再复发。
    // ============================================
    var editRevision by mutableStateOf(0)   // 工程数据版本号：每次编辑 +1（界面拿它当重画开关）
        private set

    // 所有"改工程数据"的命令末尾都要调它（改完敲一下铃，界面立刻刷新）
    // ============================================
    // 【重建时间轴视窗】打开音频、打开 .rachel 装工程都走这里（一处定义，避免两处漂移）
    // 初始视窗约 30 秒一屏（不是整曲一屏 —— 那样没东西可平移，而且字帧只有 2px 宽，字形看不清）
    // ============================================
    private fun rebuildTimeline(totalFrames: Long, sampleRate: Int) {
        timeline = Timeline(
            totalFrames = totalFrames,
            framesPerPixel = (sampleRate.toDouble() * Constants.INITIAL_VIEW_SECONDS) / Constants.INITIAL_TRACK_WIDTH,
            minFramesPerPixel = 1.0,
        )
    }

    private fun markEdited() {
        // 【未保存标记】改了工程内容 → 与当前 .rachel 不一致了（用户要求：之后所有修改都保存在
        // 那个 rachel 文件的基础上；界面要能看出"还没保存"）。currentArchive == null 表示
        // 还没导出过（MOD 目录只是只读来源），UI 会显示"未导出"。
        archiveDirty = true
        if (autoSave && currentArchive != null) scheduleAutoSave()   // 自动保存（默认关；开了才调度）
        editRevision++
        // 【按需诊断】设了环境变量 TUNER_DEBUG_DUMP=1 时，把"已打轴的字帧"真实数据打到控制台。
        // 为什么要这个开关：界面上的 chip 是"渲染出来的样子"，排查时不能拿它当数据源 ——
        // 得看真实数据（这次就是靠它区分"数据错"还是"显示错"的）。平时不开，不刷屏。
        if (debugDump) {
            println("[dump] rev=$editRevision 已打轴=" + project.placedCount + " " +
                project.chars.filter { it.isPlaced }
                    .mapIndexed { i, it -> "$i:${project.lyricTextAt(i)}@${it.startFrame}~${it.endFrame}" }
                    .joinToString(" "))
        }
    }

    // 【诊断开关】环境变量 TUNER_DEBUG_DUMP=1 时打开（见上面的 markEdited）
    private val debugDump: Boolean = System.getenv("TUNER_DEBUG_DUMP") != null

    // ============================================
    // 【打开音频】后台解码 → 建峰值金字塔 → 重建工程/视窗
    // Coroutines.io {} = 在 IO 线程池跑，不卡 UI；跑完自动回主线程改状态
    // ============================================
    fun openAudio(path: String) {   // 打开音频：后台解码 → 建峰值 → 重建工程/视窗
        isLoading = true   // 先亮"处理中"
        // 【阶段日志】"正在解码…"卡住时，看控制台就知道卡在哪一步了
        // （实测踩过：整个测试套跑下来偶发卡住，没有日志只能瞎猜）
        println("[openAudio] ① 开始载入 ${File(path).name}")
        statusMessage = "正在解码 ${File(path).name}…"   // 状态栏先显示正在解码的文件名（File.name 三平台都对，别手劈 "/" —— Windows 是 "\"）
        // 【协程】Coroutines.io/main 是 suspend 函数，必须包在 launch 里；
        // 这里用 kotlinx 的 CoroutineScope(EmptyCoroutineContext) 起独立协程
        CoroutineScope(EmptyCoroutineContext).launch {   // 起独立协程（Coroutines.io 是 suspend 函数，必须在协程里调）
            Coroutines.io {   // 解码扔到 IO 线程池，不卡 UI
            println("[openAudio] ② IO 线程开始解码")
            try {
                val loaded = loadAudio(java.io.File(path))       // 真解码（约 300ms）
                println("[openAudio] ③ 解码完成：${loaded.frames} 帧")
                val peakPyramid = WaveformPeaks.build(loaded.pcm, loaded.format.channels)   // 建峰值金字塔
                println("[openAudio] ④ 峰值金字塔完成")
                val loadedSampleRate = loaded.format.sampleRate.toInt()   // Float → Int（工程里时间换算用 Int）
                // 【回主线程改状态】Compose 状态要在主线程改（snapshot 线程安全，
                // 这里统一走主线程最稳）
                Coroutines.main {   // 回主线程改 Compose 状态（最稳）
                    installAudio(loaded, peakPyramid)   // 装状态（和"已解码好的音频"走同一段代码）
                    // 【把打开的这个音频记为媒体来源】否则从"普通音频文件"建的工程导出 .rachel 时
                    // 不带上音频，导出的文件以后打不开（实测撞到过：报"这个 .rachel 里没有音频"）。
                    // 记成 File 引用、不读进内存；导出/保存时按需读。
                    mediaSourceDir = null
                    mediaFiles = mapOf(RachelSlots.AUDIO to File(path))
                    currentArchive = null               // 还没导出 → 保存会提示先导出
                    songId = File(path).nameWithoutExtension
                    songName = null
                }
            } catch (e: AudioLoadException) {   // 业务异常（文件太长/格式不认）：提示语已经写好
                // 我们自己抛的"业务异常"（文件太长/格式不认）：提示语已经写好
                Coroutines.main {
                    isLoading = false
                    statusMessage = "载入失败：${e.message}"
                }
            } catch (e: Exception) {   // 其他异常：兜底提示，别让程序崩
                // 其他所有异常（磁盘坏了/权限等）：兜底提示，别让程序崩
                Coroutines.main {
                    isLoading = false
                    statusMessage = "载入失败：${e.message}"
                }
            }
            }
        }
    }   // ← openAudio 结束

    // ============================================
    // 【加载 MOD】用户需求（2026-09-25）："我下了一个 mod 下来（文件夹 1201），
    //   直接加载 mod 吧，里面什么都有，有动态歌词（rhyme.rachelres）的就直接预加载上去。"
    //
    // 【流程】（槽位语义见 ModLoader.kt）：
    //   ① accompaniment.rachelres（伴奏音频）→ 解码装状态（和打开音频同一条路径）
    //   ② lyrics.rachelres（LRC）→ 行级时间参考（逐句铺稿的数据源）
    //   ③ rhyme.rachelres（琴韵谱面）→ ★ 逐字时间 + 简谱 → **直接预加载成字帧**
    //      （用户原话："直接预加载上去"——不用再点「捕捉字头」，载入即得整轴初稿）
    //   ④ config.rachelres → 元信息（歌名/歌手/副歌时间，写进状态栏）
    //
    // 【为什么谱面在音频之后应用】谱面字帧的时间要按工程采样率换算、按总帧数夹取，
    //   所以必须先让音频就位（installAudio 重建工程）再应用谱面。
    // ============================================
    // ============================================
    // 【打开 .rachel】媒体（音频）从归档里解出来 → 走和打开音频同一条路（解码 → 重建工程 → 谱图），
    // 再用文件里的工程数据**替换**那份空工程（字帧/简谱/关键帧/调性/歌词全部还原）。
    // ============================================
    fun openRachel(path: String) {
        val file = File(path)
        isLoading = true
        statusMessage = "正在打开 ${file.name}…"
        CoroutineScope(EmptyCoroutineContext).launch {
            Coroutines.io {
                try {
                    val tempDir = File(System.getProperty("java.io.tmpdir"), "lyrics-tuner-open")
                    val opened = RachelPackager.open(file, tempDir)          // 纯函数：解析归档 + 媒体落临时文件
                    val audioFile = opened.mediaFiles[RachelSlots.AUDIO]
                        ?: opened.mediaFiles[RachelSlots.ACCOMPANIMENT]
                        ?: throw tuner.audio.AudioLoadException("这个 .rachel 里没有音频（audio/accompaniment 槽位都缺）")
                    val loaded = tuner.audio.loadAudio(audioFile)
                    val pyramid = WaveformPeaks.build(loaded.pcm, loaded.format.channels)
                    Coroutines.main {
                        installAudio(loaded, pyramid)                        // 先按音频建好工程/视窗/谱图
                        // 再用文件里的工程数据替换（顺序不能反：installAudio 会重建一份空工程）
                        installProject(TunerFile.toProject(opened.tuner), opened.tuner)
                        mediaSourceDir = null
                        mediaFiles = opened.mediaFiles
                        currentArchive = file
                        songId = opened.tuner.songId
                        songName = opened.tuner.songName
                        archiveDirty = false                                 // 刚打开 = 与文件一致
                        val slots = opened.mediaFiles.keys.joinToString("/")
                        statusMessage = "已打开 ${file.name} · ${loaded.frames / project.sampleRate} 秒 · " +
                            "${project.chars.size} 个字帧 · 调性 ${project.key} · 槽位 $slots"
                        // 【收尾】成功路径也显式把 isLoading 关掉（别依赖 installAudio 里那一下；
                        // 工程以前漏过这一步，状态栏会永远拖着"处理中"的尾巴）
                        isLoading = false
                    }
                } catch (e: Exception) {
                    Coroutines.main {
                        isLoading = false
                        statusMessage = "打开 .rachel 失败：${e.message}"
                    }
                }
            }
        }
    }

    // ============================================
    // 【装工程】把一份工程数据装进状态（打开 .rachel 用）：
    //   · project 整份替换；
    //   · 视窗按总帧数重建；歌词/调性/关键帧都在 project 里，一起生效；
    //   · 顺手恢复设置项（钢琴窗八度、谱图阈值）—— 它们是"希望下次打开还在"的编辑口径。
    // ============================================
    private fun installProject(p: TunerProject, dto: TunerFileDto) {
        project = p
        rebuildTimeline(p.totalFrames, p.sampleRate)
        octave = dto.settings.octave.coerceIn(0, 9)
        spectrogramThreshold = dto.settings.displayThreshold.coerceIn(0f, 1f)
        markEdited()
        piano.invalidate()
    }

    // ============================================
    // 【导出为 .rachel】第一次必须走这一步（MOD 目录只读，不能往里写）
    //   · 媒体槽位：来源是 MOD 目录就从目录读，来源是已打开的 .rachel 就按槽位重读；
    //   · 工程数据：当前 project + 设置 + 歌名信息；
    //   · 成功后 currentArchive 指向它 —— 之后 ⌘S 都是重写这个文件。
    // ============================================
    fun exportAsRachel(target: File): Boolean {
        return try {
            val dto = TunerFile.toDto(
                project = project,
                settings = TunerSettingsDto(octave = octave, displayThreshold = spectrogramThreshold),
                songId = songId ?: target.nameWithoutExtension,
                songName = songName,
            )
            // 官方约束：媒体 ID 只含字母/数字（跨平台路径最安全）—— 净化后再用
            val id = RachelPackager.sanitizeMediaId(songId ?: target.nameWithoutExtension)
            val dir = mediaSourceDir
            // 【归档级 info】官方 ModInfo 当前只有 author（默认"无名"），与每首 MusicInfo.author
            // 是不同层级 —— 写成规范形状，ylcs 那边解析才不犯嘀咕
            val archiveInfo = """{"author":"无名"}"""
            // 【自动备份】覆盖已有工程之前，先把上一版留成 .bak（滚动两代，见 app/Backup.kt）。
            // 失败不拦保存 —— 只在状态栏说一句，让用户知道这次没保住上一版。
            val backup = Backup.beforeOverwrite(target)
            if (dir != null) {
                // 从 MOD 目录打包（只读来源）；工程与歌词原文一起给（BASE 五项齐全 + rhyme 生成要用）
                RachelPackager.packFromDir(dir, id, dto, project, lyricsText, target)
            } else {
                RachelPackager.packFromProject(id, archiveInfo, mediaFiles, dto, project, lyricsText, target)
            }
            currentArchive = target
            archiveDirty = false
            statusMessage = buildString {
                append("已导出 ${target.name}（${target.length() / 1048576}MB）· 之后 ⌘/Ctrl+S 保存到它")
                when {
                    backup.made -> append("　（上一版已备份为 ${backup.path?.name}）")
                    backup.problem != null -> append("　⚠ 备份失败：${backup.problem}（本次保存不受影响）")
                }
            }
            true
        } catch (e: Exception) {
            statusMessage = "导出失败：${e.message}"
            false
        }
    }

    // ============================================
    // 【保存 ⌘/Ctrl+S】写回当前 .rachel
    // 【为什么没有当前文件时不"另存到 MOD 目录"】用户明确："mod 文件夹只能导入，第一次一定要导出成
    //   rachel 文件后面才能面向 rachel 文件做保存" —— 所以这里只提示，绝不乱写。
    // ============================================
    fun saveRachel(): Boolean {
        val target = currentArchive
        if (target == null) {
            statusMessage = "还没有工程文件：先从 MOD 导入，再「导出为 .rachel」，之后就能 ⌘/Ctrl+S 保存"
            return false
        }
        return exportAsRachel(target)
    }

    fun openMod(dirPath: String) {
        val dir = File(dirPath)
        isLoading = true
        statusMessage = "正在加载 MOD ${dir.name}…"
        CoroutineScope(EmptyCoroutineContext).launch {
            Coroutines.io {
                try {
                    val mod = tuner.lyrics.ModLoader.load(dir)     // ① 扫描槽位（纯解析）
                    // ② 解码音频：audio.rachelres（原曲，用户点名要它）→ base.rachel 归档里解出
                    //   → accompaniment.rachelres（伴奏退回）。解码约 300ms。
                    val loaded = when {
                        mod.audioFile != null -> loadAudio(mod.audioFile)
                        mod.audioBytes != null -> {
                            // 【从 base.rachel 解出的原曲字节】写进临时文件再解码：
                            // loadAudio 走 AudioSystem 的 SPI（按文件头认格式），要一个真实文件。
                            // 放在系统临时目录（java.io.tmpdir），加载完不影响 MOD 目录本身。
                            val tmp = java.io.File.createTempFile("tuner-mod-audio", ".flac")
                            tmp.deleteOnExit()
                            tmp.writeBytes(mod.audioBytes)
                            loadAudio(tmp)
                        }
                        else -> throw tuner.audio.AudioLoadException(
                            "MOD 里没有音频（audio/accompaniment.rachelres 与 base.rachel 都没有）：${dir.name}"
                        )
                    }
                    val peakPyramid = WaveformPeaks.build(loaded.pcm, loaded.format.channels)
                    // ②·五【伴奏轨也解码】accompaniment.rachelres 留着（"纯人声 = 原曲 − 伴奏"
                    //   要两条轨都在才能算；FlacLoader 已按位深兜底 24bit）。
                    //   ★ 解码失败【不拦整个 MOD 加载】：伴奏缺了只影响"纯人声/纯伴奏"，
                    //   主功能（原曲 + 谱面字帧）照常 —— jflac 对"连续解码不同采样率的流"
                    //   有死循环 bug（实测 1252：44.1kHz 伴奏 → 48kHz 原曲会卡死，已加看门狗
                    //   兜底），伴奏解不出来时降级并说明，别让用户白等。
                    val accompLoaded = mod.accompFile?.let {
                        runCatching { loadAudio(it) }.getOrNull()
                    }
                    val accompPyramid = accompLoaded?.let { WaveformPeaks.build(it.pcm, it.format.channels) }
                    val accompFailed = mod.accompFile != null && accompLoaded == null
                    // ③ LRC 行时间（纯文本解析，很快）
                    val lrcText = mod.lyricsFile?.let { tuner.io.TextFiles.readAuto(it) }
                    val imported = lrcText?.let {
                        runCatching { tuner.lyrics.LrcLyricsParser.parse(it) }.getOrNull()
                    }
                    // ④ 琴韵谱面（逐字时间 + 简谱）
                    val rhymeImported = mod.rhymeFile?.let {
                        runCatching { tuner.lyrics.RhymeLyricsParser.parse(tuner.io.TextFiles.readAuto(it)) }.getOrNull()
                    }
                    Coroutines.main {
                        // ⑤ 装音频（重建工程/视窗/谱图 —— 和打开音频同一条路径）；伴奏轨一起装
                        installAudio(loaded, peakPyramid)
                        if (accompLoaded != null && accompPyramid != null) {
                            accompAudio = accompLoaded
                            accompPeaks = accompPyramid   // 伴奏波形峰值缓存（切「伴奏」时波形跟着换）
                        } else {
                            accompAudio = null
                            accompPeaks = null
                        }
                        // ⑥ LRC 行时间参考（有谱面时行参考也照存：两者不冲突）
                        if (imported != null) {
                            applyLyrics(imported.text)
                            val offsetFrames = Constants.msToFrames(imported.offsetMs, project.sampleRate)
                            lyricLineStarts = imported.lineStartsMs.map {
                                (Constants.msToFrames(it, project.sampleRate) - offsetFrames).coerceAtLeast(0L)
                            }
                        }
                        // ⑦ ★ 琴韵谱面直接预加载成字帧（逐字时间 + 简谱 + 一字多音拆帧）
                        if (rhymeImported != null) {
                            applyImportedLyrics(rhymeImported)
                        } else if (imported != null) {
                            // 没有 rhyme：LRC 只有行级时间 → 提示用「捕捉字头」逐句铺稿
                            statusMessage = "已加载 MOD（${imported.source}）：LRC 只有行级时间，" +
                                "点「捕捉字头」可按行时间逐句铺稿"
                        }
                        // ⑧ 元信息（歌名/歌手/副歌 + 音频来源）写进状态栏收尾
                        val meta = buildString {
                            if (!mod.name.isNullOrEmpty()) append("《${mod.name}》")
                            if (!mod.singer.isNullOrEmpty()) append(" · ${mod.singer}")
                            if (mod.chorusMs.isNotEmpty()) append(" · 副歌 ${mod.chorusMs.size} 段")
                            // 音频来源要说明：原曲旁路文件 / 从 base.rachel 归档解出 / 伴奏
                            if (mod.audioFromArchive) append(" · 音频从 base.rachel 解出")
                            else if (mod.audioFile?.nameWithoutExtension == "accompaniment") append(" · 音频为伴奏（MOD 里没有原曲）")
                            // 伴奏轨解不出来（jflac 死循环 bug / 采样率不一致）→ 说明 + 纯人声不可用
                            if (accompFailed) append(" · ⚠ 伴奏轨解码失败（纯人声/纯伴奏不可用），主功能不受影响")
                        }
                        // 【记下只读来源】MOD 目录只导入、从不写入；此刻还没有工程文件（未导出）
                        mediaSourceDir = dir
                        mediaFiles = emptyMap()
                        currentArchive = null
                        songId = mod.id ?: dir.name
                        songName = mod.name
                        val fromRhyme = rhymeImported != null
                        if (fromRhyme) {
                            statusMessage = "已加载 MOD $meta → 谱面字帧已预加载（${project.frameCount} 个字帧）· 请核对"
                        }
                    }
                } catch (e: Exception) {
                    Coroutines.main {
                        isLoading = false
                        statusMessage = "MOD 加载失败：${e.message}"
                    }
                }
            }
        }
    }

    // ============================================
    // 【装入已解码的音频】音频 + 峰值金字塔 → 整个工程就位
    //
    // 为什么单独抽出来（而不是塞在 openAudio 的协程里）：
    //   ① "解码"和"装状态"是两件事：解码慢（要后台线程），装状态必须回主线程改 Compose 状态。
    //      分开写，两条路径都清楚；
    //   ② 以后做"音频缓存/批量导入/最近打开"时，可以直接复用这段装状态的代码；
    //   ③ 测试可以只解码一次、反复装状态（整套测试重复解码同一个 180 秒 FLAC，
    //      既慢又踩到过 jflac 在长命 JVM 里偶发卡住的问题）。
    // ⚠️ 必须在主线程调用（它会改 Compose 状态、还会开音频输出线）。
    // ============================================
    fun installAudio(loaded: LoadedAudio, peakPyramid: WaveformPeaks) {   // 把已解码的音频装进状态（主线程）
        val sr = loaded.format.sampleRate.toInt()   // 采样率（Float → Int，时间换算用）
        val discarded = project.chars.size          // 换音频会重建工程 → 记一下丢掉了多少个字帧，状态栏要说清楚
        player?.close()   // 先释放旧播放器（否则两个播放器同时响）
        audio = loaded   // 音频就位
        peaks = peakPyramid   // 峰值就位
        mixPeaks = peakPyramid   // 原曲峰值缓存（换轨再换回来时用，见 vocalPeaks 的说明）
        // 【换音频 = 人声/模式作废】纯人声是"这条音频 − 伴奏"算出来的，换了音频就不再成立；
        // 伴奏轨也清空（除非 openMod 紧接着重新装）。听歌模式回到原曲。
        vocalAudio = null
        vocalPeaks = null      // 旧的人声峰值跟着作废
        accompPeaks = null     // 旧的伴奏峰值跟着作废（openMod 会重新存）
        audioMode = "mix"
        player = AudioPlayer(loaded)   // 建播放器（开输出线）
        // 【同步】新播放器必须继承"当前的音量/静音"：不然换一次音频，静音/音量就全丢了
        // （用户要求"分开控制静音"—— 这个设置是跟着会话走的，不跟着音频走）
        player?.setVolume(audioVolume)
        player?.setMuted(audioMuted)
        // 重建工程与视窗（总帧数有了，字帧才能夹取）
        project = TunerProject(sr, loaded.frames)   // 按新音频重建工程（旧字帧全部作废）
        rebuildTimeline(loaded.frames, sr)   // 重建视窗（打开音频 / 打开 .rachel 共用这一处）
        isPlaying = false   // 载入后是暂停态
        markEdited()        // 换了一整个工程 → 通知界面重画
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
        startSpectrogramBuild(loaded)   // 旋律谱图：后台算一次（钢琴窗的衬底，见 Spectrogram.kt）
        println("[openAudio] ⑤ 装状态完成：${loaded.file.name} · ${player?.lineInfo}")
        // 【收尾】成功路径也必须把 isLoading 关掉！
        // 这里以前漏了，结果状态栏永远拖着"（处理中…）"尾巴
        isLoading = false   // 收尾：关掉"处理中"（漏了会永远显示处理中）
        // 状态栏文案：文件名 · 采样率 · 声道 · 时长（· 静音时钟）
        statusMessage = "已载入 ${loaded.file.name} · " +
            "$sr Hz · ${loaded.format.channels} 声道 · " +
            formatTime(loaded.frames, sr) +
            // 换音频/首次载入会把之前的字帧清空 —— 必须说清楚，否则用户只会看到"我打的轴不见了"
            (if (discarded > 0) " · 已清空平台上的 $discarded 个字帧（换音频=重新打轴）" else "") +
            // 没有真实输出线时提醒一句（功能不残，只是不出声）
            if (player?.silentMode == true) " · 静音时钟（本机无音频设备）" else ""
    }

    // ============================================
    // 【旋律谱图（mel 谱图）】用户要求："做音频的 mel 谱图解析，把钢琴窗半透明、谱图衬在下面，
    // 频域和时值都要对应"。
    //
    // 【为什么放后台算】FFT 是纯计算且不便宜（3 分钟音频约 0.5~1 秒），
    // 绝不能卡在 UI 线程；算完只是换一个引用（FloatArray），播放时零开销。
    // 【为什么用 token 而不是直接比较对象】换音频时旧任务可能还在跑，
    // 算完时会把"上一首歌的谱图"装上来。token 保证只有最新那次的结果生效。
    // ============================================
    var spectrogram by mutableStateOf<Spectrogram?>(null)   // null = 还没算好（或音频太短）
        private set
    var showSpectrogram by mutableStateOf(true)   // 谱图衬底开关（界面上一个 chip 切换）
        private set

    // ============================================
    // 【钢琴窗（以及八度点调节）允许的音高范围】★ 用户要求：
    //   "钢琴窗直接不要 mel 谱图之外的部分"、"调整八度的限制音符在钢琴窗之内，超出就提示警告"
    // 有谱图时 = 谱图覆盖的频段（100~2000Hz ≈ 音高 43~96 = G2~C7）；
    // 谱图还没算好（或音频太短做不了）时退回宽松默认（C2~B7），功能不会因为谱图缺席而残。
    // 这是"钢琴窗滚动夹取"与"八度点校验"共用的唯一口径。
    // ============================================
    val visiblePitchRange: IntRange
        get() = spectrogram?.pitchRange ?: Constants.DEFAULT_PITCH_RANGE
    // 【显示阈值（用户可调）】用户要求"阈值设高一点，或者创建一个能调阈值的滑块" —— 给了滑块。
    // 它只决定"哪些格子画出来"，改它只需要重建位图（几十毫秒），**不用重算 FFT**，
    // 所以拖动时能实时看到效果。默认值见 Spectrogram.DEFAULT_DISPLAY_THRESHOLD。
    // 【@JvmName 加在 setter 上】避开和下面 fun setSpectrogramThreshold() 的 JVM 签名冲突
    // （本工程 audioVolume / speed 等属性都是这个做法）
    var spectrogramThreshold by mutableStateOf(Spectrogram.DEFAULT_DISPLAY_THRESHOLD)
        @JvmName("spectrogramThresholdProperty")
        private set
    private var spectrogramToken = 0              // 计算任务的"代次"（换音频就 +1，旧的作废）
    var spectrogramLoading by mutableStateOf(false)   // 正在算（状态栏显示"分析中…"）
        private set

    // ============================================
    // 【逐句时间参考】用户需求（2026-09-25）："到时候解析的是 lrc 文件，
    //   这样就有大致句子时间参考了……这样就是逐句解析了"
    // LRC 有【行级】时间（每句在什么时间开唱），解析时存进来（换算成采样帧），
    // 「捕捉字头」有它就走"逐句铺稿"：每句的槽数 = 该句音槽数，句内铺在
    // [这行起点, 下一行起点) 里。空列表 = 没有 LRC 参考（走纯起音路径）。
    // ============================================
    var lyricLineStarts by mutableStateOf(emptyList<Long>())   // 每句歌词的起点（帧，与歌词行一一对应）
        private set

    /** 切换谱图衬底显示（钢琴窗下面那张"旋律热力图"） */
    fun toggleSpectrogram() {
        showSpectrogram = !showSpectrogram
        statusMessage = if (showSpectrogram) "已显示旋律谱图（钢琴窗衬底）" else "已隐藏旋律谱图"
        markEdited()   // 重画钢琴窗
    }

    // ============================================
    // 【调谱图显示阈值】滑块拖动时高频调用（一帧可能好几次）。
    // 所以这里只做"夹取 + 赋值"，不打印日志、不做重活：
    // 位图重建由 PianoRollView 的 LaunchedEffect(spectrogram, threshold) 自动触发（后台线程）。
    // ============================================
    fun setSpectrogramThreshold(v: Float) {
        if (v.isNaN() || v.isInfinite()) return
        val next = v.coerceIn(Spectrogram.MIN_DISPLAY_THRESHOLD, Spectrogram.MAX_DISPLAY_THRESHOLD)
        if (next == spectrogramThreshold) return          // 没变就别触发重建
        spectrogramThreshold = next
    }

    // ============================================================
    // 【需求 3：自动捕捉字头】用户要求："尝试开发歌曲中每个字头的自动捕捉……
    //   目标是根据音频信息解析出每个字什么时候开始发声"
    //
    // 两种用法（自动判断，见下）：
    //   · 【已有字帧】→ 吸附对齐：把每个字帧拉到 ±250ms 内最近的那个起音上。
    //     这是起音检测最准的用法（你已经知道大致在哪，只是手点偏了）。
    //   · 【没有字帧】→ 铺初稿：按歌词需要的槽数，从检出的起音里挑最强的那些，
    //     一个字一个槽地铺下去（长度接到下一个字，与手动建帧的规则一致）。
    //
    // 【为什么用"最强的 N 个"而不是"前 N 个"】起音会被鼓点/换气/和声触发，
    // 简单取前 N 个会把前奏里的伴奏起音当成第一个字的字头；按强度挑更能命中真正的人声起音。
    //
    // 状态栏一律写明"请核对" —— 自动结果只是初稿，这是这个功能该有的诚实姿态。
    // ============================================================
    fun autoCaptureCharStarts() {
        pushUndo("自动捕捉字头")
        val a = audio ?: run { statusMessage = "先打开音频，再自动捕捉字头"; return }
        val spec = spectrogram ?: run {
            statusMessage = if (spectrogramLoading) "谱图还在分析（几十~几百毫秒），稍等一下再点"
                            else "音频太短，做不了谱图分析，只能手动打轴"
            return
        }
        // ============================================================
        // 【用哪个阈值】起点是"当前的谱图阈值"（默认 80%，用户要求），
        // 但如果这个门限下检出的起音**不够铺满字**，就自动一档一档往下让（80→65→50→35→20→12）。
        // 为什么必须这样：真实歌曲的人声不一定能达到全曲峰值的 80%（伴奏/鼓点往往最响），
        // 门限太严会只检出零星几个起音 —— 实测用户点了之后只铺出 1 个字帧，就是这个原因。
        //
        // 【2026-09-24 新增"早期起音"判据】光"数量够"还不够：80% 阈值下检出的起音
        // 可能**全堆在副歌**（一分钟后），第一段主歌一个都没有 —— 用户报障：
        // "第一个字帧生成到了一分钟后！我点的是 20 秒！"。所以还要"早期就有起音"
        // 才停手：检出的第一个起音必须落在 earlyLimit（全曲前 25%，但不早于 30 秒）之内，
        // 否则继续降阈值，直到第一段主歌的起音浮出来（降到 12% 为止）。
        // ============================================================
        val slots = maxOf(project.totalNoteSlots, project.lyricCount, 1)
        // 【"早期"的界限】全曲前 25%，但不早于 30 秒（短歌的 25% 可能只有十来秒，还没进主歌）
        val earlyLimit = maxOf(Constants.msToFrames(30_000L, project.sampleRate), project.totalFrames / 4)
        var floor = spectrogramThreshold
        var onsets = OnsetDetector.detect(spec, project.sampleRate, energyFloor = floor)
        val ladder = listOf(0.65f, 0.50f, 0.35f, 0.20f, 0.12f).filter { it < floor }
        for (f in ladder) {
            // 数量够铺 + 早期就有起音，才允许停手；否则继续降（或换成检出更早/更多的结果）
            val enough = onsets.size >= slots
            val earlyOk = onsets.frames.isNotEmpty() && onsets.frames.first() <= earlyLimit
            if (enough && earlyOk) break
            val retry = OnsetDetector.detect(spec, project.sampleRate, energyFloor = f)
            if (retry.isEmpty()) continue
            // 换更好的：数量更多，或者"第一个起音更早"（第一段主歌浮出来了）
            val firstBefore = onsets.frames.firstOrNull() ?: Long.MAX_VALUE
            if (retry.size > onsets.size || retry.frames.first() < firstBefore) {
                onsets = retry
                floor = f
            }
        }
        if (onsets.isEmpty()) {
            statusMessage = "没检测到起音（阈值已从 ${(spectrogramThreshold * 100).toInt()}% 一路降到 12%）：" +
                "音频可能太轻或太吵，建议手动打轴"
            return
        }
        // ============================================================
        // 【播放条指定起点】用户先把播放条定位到"开唱处"（点波形）再点「捕捉字头」，
        // 是最明确的"人声从这里开始"的提示。播放条落在前半首（1 秒 ~ 55%）时启用：
        // 起音只取该位置（往前留 500ms 容差）之后的，直接解决
        // "我点的是 20 秒，字帧却铺到一分钟后"。
        // ============================================================
        val hintFrame = position
        if (hintFrame > Constants.msToFrames(1_000L, project.sampleRate) &&
            hintFrame < project.totalFrames * 55 / 100
        ) {
            val from = hintFrame - Constants.msToFrames(500L, project.sampleRate)
            val fromIdx = onsets.frames.indexOfFirst { it >= from }
            if (fromIdx > 0) {
                onsets = Onsets(
                    onsets.frames.copyOfRange(fromIdx, onsets.size),
                    onsets.strengths.copyOfRange(fromIdx, onsets.size),
                )
            }
        }
        // 【自动跳过前奏】找到"真正开唱"的位置：取"最长且最早"的连续起音段（见 AutoTune ①·六）。
        // ⚠️ 这里特意【不用】旧的"从前往后找连续点"：慢歌第一段主歌起音间隔可能 >4 秒，
        //    会被旧判据直接跳过 —— 用户报障"第一个字帧生成到了一分钟后"就是这个原因。
        //    新判据：段内起音个数最多（人声一个字一个起音），平手取最早（保证是第一段不是副歌）。
        var trimmed = AutoTune.trimToVocalStart(onsets, project.sampleRate)
        // 【保险】如果截取后剩得太少（不到需要槽数的一半），说明"跳前奏"跳过头了 → 干脆用全部起音
        if (trimmed.size < slots / 2) trimmed = onsets
        val skipped = onsets.size - trimmed.size

        // 【什么时候铺稿、什么时候对齐】以前的判断是"有没有字帧"，但用户的实际期望是：
        // 点「捕捉字头」= 给我一版能用的字帧。所以：
        //   · 没有字帧，或者字帧数**明显不够**（少于歌词需要的槽数）→ 铺稿（覆盖掉那半成品）
        //   · 字帧已经够数 → 只做吸附对齐（不动数量，只把位置修准）
        val incomplete = project.chars.size < slots
        if (incomplete) {
            // ---------- 模式 1：铺初稿 ----------
            val defaultLen = Constants.msToFrames(Constants.DEFAULT_CHAR_MS, project.sampleRate)
            // ============================================================
            // 【逐句铺稿】用户需求（2026-09-25）："到时候解析的是 lrc 文件，这样就有
            //   大致句子时间参考了……这样就是逐句解析了"
            // 有 LRC 行时间参考（lyricLineStarts 与歌词行数一致）时优先走这条：
            //   · 每句的槽数 = 该句的音槽数（与歌词逐字对应）；
            //   · 句的区间 = [这行起点, 下一行起点)；
            //   · 句内槽等距铺 + 吸附到最近的起音（微调）—— LRC 的行时间是大致参考，
            //     起音才是"字头"的准确位置，两个都用上。
            // 行数对不上（导入后改过歌词 / LRC 解析异常）→ 退回纯起音路径，并在状态栏说明。
            // ============================================================
            val slotsPerLine = lyricsText.split('\n').filter { it.isNotBlank() }
                .map { line -> parseLyrics(line).sumOf { it.noteSlots.coerceAtLeast(1) } }
            val linePath = lyricLineStarts.isNotEmpty() && lyricLineStarts.size == slotsPerLine.size
            val ranges = if (linePath) {
                // 逐句：每句的槽数 = 该句音槽数，句内铺在 [行起点, 下一行起点) 里
                AutoTune.distributeByLines(
                    lyricLineStarts, slotsPerLine, onsets, project.totalFrames,
                    defaultLineFrames = Constants.msToFrames(4_000L, project.sampleRate),
                ).takeIf { it.isNotEmpty() }
            } else {
                // 【按段分配名额】把"相邻起音间隔 > 4 秒"当作段落分界（间奏/换场）。
                // 用户的歌中间有 13 秒间奏、起音被切成两段，如果拿整首当一段按时间等宽划格，
                // 间奏也会分到名额（字帧铺到间奏上）、后半段反而被摊薄 —— 实测报障
                // "整首歌你只覆盖了前半段，后半段都没有"。按段分配后每一段都铺得到。
                AutoTune.distribute(
                    trimmed, slots, project.totalFrames, defaultLen,
                    maxGapFrames = Constants.msToFrames(4_000L, project.sampleRate),
                ).takeIf { it.isNotEmpty() }
            }
            if (ranges == null) {
                statusMessage = if (linePath) {
                    "LRC 行时间参考铺不出字帧（行时间全落在音频之外？），改用纯起音路径再试或手动打轴"
                } else "起音都落在音频之外，没法铺字帧"
                return
            }
            if (linePath) {
                // 【★ 逐句铺稿成功】写回字帧（同一条路径：夹取 + 不变式自查 + 重渲）
                project.chars.clear()
                for (r in ranges) {
                    val ch = CharFrame(r.first, r.last)
                    ch.transposeCache = effectiveTransposeAt(project.keyframes, r.first)
                    project.chars.add(ch)
                }
                project.selectedChar = 0
                checkOrder("autoCaptureCharStarts")
                markEdited()
                piano.invalidate()
                seek(ranges[0].first)
                statusMessage = buildString {
                    append("已按 LRC 行时间逐句铺了 ${ranges.size} 个字帧（${lyricLineStarts.size} 句）")
                    if (ranges.size < slots) append(" · ⚠ 还差 ${slots - ranges.size} 个音没铺，请手动补")
                    append(" · 第一个字在 ${formatTime(ranges[0].first, project.sampleRate)} · 请播放核对")
                }
                return
            }
            // 【★ 绝不静默毁掉已有的轴】新结果比现有的还少就不动它（宁可什么都不做，也不能让用户白打）
            if (project.chars.size > 0 && ranges.size < project.chars.size) {
                statusMessage = "起音只够铺 ${ranges.size} 个（阈值一路降到 ${"%.0f".format(floor * 100)}%），" +
                    "比现有的 ${project.chars.size} 个还少 —— 已取消，避免毁掉你已经打好的轴。" +
                    "可以把谱图阈值调低一点再试，或手动补"
                return
            }
            project.chars.clear()
            for (r in ranges) {
                val ch = CharFrame(r.first, r.last)
                ch.transposeCache = effectiveTransposeAt(project.keyframes, r.first)
                project.chars.add(ch)
            }
            project.selectedChar = 0
            checkOrder("autoCaptureCharStarts")
            markEdited()
            piano.invalidate()
            seek(ranges[0].first)
            statusMessage = buildString {
                append("已按音频起音铺了 ${ranges.size} 个字帧")
                append("（阈值 ${"%.0f".format(floor * 100)}% 下检出 ${onsets.size} 个起音")
                if (skipped > 0) append("，自动跳过了开头的 $skipped 个零散起音（前奏）")
                append("）")
                append(" · 第一个字在 ${formatTime(ranges[0].first, project.sampleRate)}")
                if (ranges.size < slots) append(" · ⚠ 还差 ${slots - ranges.size} 个字没铺（起音不够），请手动补")
                append(" · 请播放核对")
            }
        } else {
            // ---------- 模式 2：吸附对齐 ----------
            val window = Constants.msToFrames(250L, project.sampleRate)   // ±250ms 搜索窗
            var moved = 0
            var sumShift = 0L
            var maxShift = 0L
            for (i in project.chars.indices) {
                val ch = project.chars[i]
                if (!ch.isPlaced) continue
                val target = onsets.nearest(ch.startFrame, window) ?: continue
                val delta = target - ch.startFrame
                if (delta != 0L) {
                    moveChar(i, target)                    // 复用"整体移动"（自带按序夹取/重画/重渲）
                    moved++
                    val d = kotlin.math.abs(delta)
                    sumShift += d
                    if (d > maxShift) maxShift = d
                }
            }
            val msOf = { f: Long -> f * 1000 / project.sampleRate }
            statusMessage = if (moved > 0) {
                "已把 $moved 个字帧吸附到最近的起音（平均移动 ${msOf(sumShift / moved)}ms，最大 ${msOf(maxShift)}ms）· 请核对"
            } else {
                "所有字帧都已经在最近的起音上了（±250ms 内没有更合适的），共检出 ${onsets.size} 个起音"
            }
        }
    }

    // ============================================================
    // 【需求 4：按谱图自动填音高 + 自动识别一字多音】
    //   用户要求："根据 mel 谱图自动调整音高并自动为一字多音创建多字帧，
    //             如果歌词中没有 '-' 来作为一字多音的占位就自动给歌词加上"
    //
    // 【怎么判断"一字多音"】对每个已打轴的字帧，在它的时间区间里提取"主导音高段"
    // （见 AutoTune.dominantPitchSegments）。段数 = 这个字要唱几个音：
    //   · 1 段 → 普通字：填上简谱 + 八度点
    //   · ≥2 段 → 一字多音（滑音/转音）：拆成同样多的字帧，并在歌词文本里给这个字补 (段数-1) 个 '-'
    //   · 0 段 → 那个区间没有稳定音高（气声/休止）→ 保留原字帧、不填简谱
    //
    // 【为什么必须同时改歌词文本】本工程"文字按下标贴到槽上"，槽数必须等于"音符槽总数"；
    // 拆成 N 个槽就要求那个字占 N 个音符槽 —— 这正是连字符的语义（parseLyrics 会给前一个字 +1 槽）。
    // 所以文本里没有 '-' 也要补上，否则字与槽立刻错位。
    // ============================================================
    fun autoFillPitchFromSpectrogram() {
        pushUndo("自动填谱")
        val spec = spectrogram ?: run {
            statusMessage = "谱图还没算好，稍等一下再点「自动填谱」"
            return
        }
        if (project.chars.isEmpty()) {
            statusMessage = "还没有字帧：先打轴（或点「捕捉字头」自动铺一版），再自动填谱"
            return
        }
        val sr = project.sampleRate

        // ① 逐字提取主导音高段（空列表 = 那个区间没提取到稳定音高）
        val segsPerChar = ArrayList<List<PitchSegment>>(project.chars.size)
        var multiCount = 0
        var filledCount = 0
        for (ch in project.chars) {
            if (!ch.isPlaced) { segsPerChar.add(emptyList()); continue }
            // 【同样按当前谱图阈值】用户要求两个自动功能都用 80% 的口径
            val segs = AutoTune.dominantPitchSegments(
                spec, ch.startFrame, ch.endFrame, sr, minEnergy = spectrogramThreshold,
            )
            segsPerChar.add(segs)
            if (segs.size >= 2) multiCount++
            if (segs.isNotEmpty()) filledCount++
        }
        if (filledCount == 0) {
            statusMessage = "谱图里没提取到稳定音高（这段可能太轻/太吵），没有改动任何东西"
            return
        }

        // ② 重建歌词文本：按"每个字实际要唱几个音"补连字符（原有的连字符先去掉，重新按结果生成）
        val src = lyricsText
        val sb = StringBuilder(src.length + multiCount * 2)
        var wordIndex = 0
        for (c in src) {
            if (c == '\n' || c == '\r' || c.isWhitespace()) { sb.append(c); continue }
            // 原来手写的连字符会被丢弃 —— 它们本来就是"一字多音"的占位，现在按音频实测结果重新生成
            if (c == '-' || c == '—' || c == '～' || c == '~') continue
            sb.append(c)
            val segs = segsPerChar.getOrNull(wordIndex)
            val noteCount = when {
                segs == null -> 1                 // 这个字没有对应字帧（歌词比轴多）→ 保持 1 个槽
                segs.isEmpty() -> 1               // 没提取到音高 → 还是 1 个槽（保留原样）
                else -> segs.size
            }
            repeat((noteCount - 1).coerceAtLeast(0)) { sb.append('-') }
            wordIndex++
        }
        val newText = sb.toString()

        // ③ 先重建歌词（noteSlots 变成"每个字唱几个音"），再按段重建字帧
        applyLyrics(newText)
        val rebuilt = ArrayList<CharFrame>(project.chars.size)
        for ((i, segs) in segsPerChar.withIndex()) {
            if (segs.isEmpty()) {
                project.chars.getOrNull(i)?.let { rebuilt.add(it) }    // 没音高 → 原样保留（时间不动）
                continue
            }
            for (seg in segs) {
                val (jianpu, octave) = AutoTune.midiToJianpu(seg.pitch, project.key)
                val ch = CharFrame(startFrame = seg.startFrame, endFrame = seg.endFrame)
                ch.jianpu = jianpu
                ch.jianpuOctave = octave
                ch.transposeCache = effectiveTransposeAt(project.keyframes, seg.startFrame)
                clampCharFrame(ch, project.totalFrames)
                rebuilt.add(ch)
            }
        }
        val before = project.chars.size
        project.chars.clear()
        project.chars.addAll(rebuilt)
        project.selectedChar = if (rebuilt.isEmpty()) null else 0
        checkOrder("autoFillPitchFromSpectrogram")
        markEdited()
        piano.invalidate()

        // ============================================================
        // 【八度连续性检测】用户需求（2026-09-25）："加个连续性检测，如果出现一个音
        //   比前一个、后一个同时高出很多或低出很多，说明有可能八度不对需要调整。"
        // 填完谱顺手跑一遍（纯内存比较，零开销）：
        //   · 只**提示**不改数据 —— 八度对不对最终要靠耳朵，自动改反而危险；
        //   · 判据见 AutoTune.detectOctaveJumps：比左右邻居都高/低 ≥ 一个八度且同方向。
        // ============================================================
        val octavePitches = rebuilt.map { ch ->
            if (ch.jianpu == JIANPU_EMPTY) null
            else jianpuToMidiPitch(ch.jianpu, ch.jianpuOctave, project.key)?.toFloat()
        }
        val jumps = AutoTune.detectOctaveJumps(octavePitches)
        val jumpText = if (jumps.isEmpty()) "" else {
            val labels = jumps.take(5).joinToString("、") { i ->
                project.lyricTextAt(i).ifEmpty { "第${i + 1}个" }
            }
            " · ⚠ ${jumps.size} 个音比前后邻居同时高/低超过一个八度，疑似八度点标错（$labels${if (jumps.size > 5) "等" else ""}），建议核对"
        }

        statusMessage = "已按谱图填谱：$filledCount 个音高${if (multiCount > 0) "，其中 $multiCount 个字识别为一字多音（已拆成多字帧并给歌词补了 '-'）" else ""}" +
            " · 字帧 $before → ${rebuilt.size}$jumpText · 请核对（谱图音高在混响重的段落会飘）"
    }

    // ============================================================
    // 【音符结尾自动刷新】用户需求（2026-09-25）：
    //   "音符结尾控制也做成自动刷新的，像字帧填字那个逻辑一样 ——
    //    上一个如果这个音符不是最后一个，那么它结尾的位置就是下一个音符开始的位置；
    //    但如果 mel 谱图主频在这个音符开始后过一段时间、在下个音符开启之前断掉了，
    //    说明这个音的确提前结束了，就可以提前结束。"
    //
    // 【省性能怎么做（效果不变）】"每个字帧区间里旋律在哪、什么时候断"这件事，
    //   如果逐字帧去扫谱图，相邻帧的边界列会被重复扫几百遍；
    //   这里用 AutoTune.dominantPitchPerColumn **一次扫完整张谱图**（几十毫秒），
    //   之后 300 个字帧只是线性查表 —— 总成本 ≈ 一遍谱图扫描，比"逐帧扫描"便宜一个数量级。
    // ============================================================
    fun autoSnapNoteEnds() {
        pushUndo("自动对齐音尾")
        val spec = spectrogram ?: run {
            statusMessage = "谱图还没算好，稍等一下再点「结尾吸附」"
            return
        }
        val placed = project.chars.filter { it.isPlaced }
        if (placed.size <= 1) {
            statusMessage = "至少要有一个已打轴的字帧（且超过 1 个）才能刷新结尾"
            return
        }
        val sr = project.sampleRate
        // ① 一次全曲扫描：每列的旋律主频（NaN = 静音/气声）
        val colPitch = AutoTune.dominantPitchPerColumn(spec, spectrogramThreshold)
        // ② 默认：非最后一个 → 结尾 = 下一个音符的起点；mel 主频提前断了的 → 提前结束
        //    【minHold 120ms】咬字的头几列本来就不稳，一上来就判"断了"会把短字砍掉；
        //    【minSilence 80ms】只静几列可能是换气/谱图抖动，不算"音断了"。
        val newEnds = AutoTune.snapNoteEnds(
            starts = LongArray(project.chars.size) { project.chars[it].startFrame },
            ends = LongArray(project.chars.size) { project.chars[it].endFrame },
            colPitch = colPitch,
            spec = spec,
            minHoldFrames = Constants.msToFrames(120L, sr),
            minSilenceFrames = Constants.msToFrames(80L, sr),
        )
        // ③ 写回（只动已打轴的；顺序不变式必须守住）
        var moved = 0
        var sumShorten = 0L
        for (i in project.chars.indices) {
            if (!project.chars[i].isPlaced) continue
            val newEnd = newEnds[i].coerceAtLeast(project.chars[i].startFrame + 1)
            val nextStart = project.chars.getOrNull(i + 1)?.takeIf { it.isPlaced }?.startFrame
            val clamped = if (nextStart != null) newEnd.coerceAtMost(nextStart) else newEnd   // 不许顶进下一帧
            if (clamped != project.chars[i].endFrame) {
                sumShorten += kotlin.math.abs(clamped - project.chars[i].endFrame)
                project.chars[i].endFrame = clamped
                moved++
            }
        }
        checkOrder("autoSnapNoteEnds")
        markEdited()
        piano.invalidate()
        val msOf = { f: Long -> f * 1000 / sr }
        statusMessage = if (moved > 0) {
            "已刷新 $moved 个音符结尾（非最后一个 = 下一个音符的起点；mel 主频提前断了的按断点提前结束，共调整 ${msOf(sumShorten)}ms）· 请核对"
        } else {
            "所有音符结尾都已经是正确的（下一个音符的起点，或 mel 主频的断点），没有改动"
        }
    }

    // ============================================================
    // 【自动分析调性】用户需求（2026-09-24）："加一个自动分析调性的功能"
    //
    // 做法见 AutoTune.detectKey（Krumhansl-Schmuckler 音级轮廓相关）。
    // 这里只负责"套用 + 把话说清楚"：
    //   · 大小调都返回【主音】，保证本工程的"简谱 1 = 主音"成立；
    //   · 小调要额外提醒：本工程简谱按大调音阶换算，小调的 3/6/7 级会偏高半音，需手动调；
    //   · 置信度低（前两名咬得紧）时也要说，免得用户以为很准。
    // ============================================================
    fun autoDetectKey() {
        val spec = spectrogram ?: run {
            statusMessage = "谱图还没算好，稍等一下再点「测调性」"
            return
        }
        val floor = spectrogramThreshold
        val guess = AutoTune.detectKey(spec, energyFloor = floor) ?: run {
            statusMessage = "谱图里没有足够响的内容（当前阈值 ${(floor * 100).toInt()}%），测不出调性 —— " +
                "把谱图阈值调低一点再试"
            return
        }
        val oldKey = project.key
        project.key = guess.key                 // 可观察状态：钢琴窗/简谱换算立刻跟着变
        markEdited()
        piano.invalidate()
        val pct = (guess.confidence * 100).toInt()
        val mode = if (guess.isMinor) "小调" else "大调"
        statusMessage = buildString {
            append("测出调性：${keyName(guess.key)} $mode（阈值 ${(floor * 100).toInt()}%")
            append("，置信度 $pct%")
            if (oldKey != guess.key) append("，原为 ${keyName(oldKey)} 调")
            append("）")
            if (guess.isMinor) {
                append(" · 小调歌曲：本工程简谱按大调音阶换算，3/6/7 级可能需手动调整")
            } else {
                append(" · 简谱 1 = ${keyName(guess.key)}")
            }
            if (pct < 15) append(" · ⚠ 置信度偏低，可能有大调/关系小调之争，建议听一遍确认")
        }
    }

    // 【后台算谱图】载入音频时调；算完回主线程装状态
    private fun startSpectrogramBuild(loaded: LoadedAudio) {
        spectrogramToken++                     // 作废上一次还没算完的任务
        val token = spectrogramToken
        val sr = loaded.format.sampleRate.toInt()
        val pcm = loaded.pcm
        val channels = loaded.format.channels
        spectrogram = null
        spectrogramLoading = true
        println("[谱图] 开始分析（${pcm.size / channels} 帧 @ ${sr}Hz）")
        CoroutineScope(EmptyCoroutineContext).launch {
            Coroutines.io {
                val t0 = System.currentTimeMillis()
                val spec = runCatching { Spectrogram.build(pcm, channels, sr) }.getOrNull()
                val cost = System.currentTimeMillis() - t0
                println("[谱图] 分析完成：" +
                    (spec?.let { "${it.frameCount} 列 × ${it.binCount} 格" } ?: "音频太短，跳过") +
                    " · 耗时 ${cost}ms（并行度 = CPU 核数）")
                Coroutines.main {
                    if (token == spectrogramToken) {   // 还是最新那次才算数
                        spectrogram = spec
                        spectrogramLoading = false
                    }
                }
            }
        }
    }

    // ============================================
    // 【歌词框焦点提示】用户在歌词框里打字时，全局快捷键要让位（见 KeyBindings）。
    // 以前这里静悄悄的 —— 用户在歌词框打完字，回头按数字键/空格发现"没反应"，
    // 就会以为键盘坏了（用户原话："实测键盘输入无效"）。
    // 现在焦点一进歌词框就在状态栏说清楚，并告诉他怎么恢复。
    // ============================================
    fun onLyricsFocusChanged(focused: Boolean) {
        if (focused) statusMessage = "歌词框编辑中：全局快捷键暂时让位（点一下右边任意轨道即可恢复）"
    }

    // ============================================
    // 【解析歌词】歌词文本 → 字序列（用户原话："文字和字帧不绑定，只要保证实时渲染"）
    //
    // 这个命令【只动歌词，不动字帧】：
    //   · 字帧（时间槽）一个都不改 —— 时间是你对着音频一点点调出来的，凭什么因为改了两个错别字就丢
    //   · 文字按下标实时贴到字帧上：第 i 个字帧显示歌词里的第 i 个字（见 TunerProject.lyricTextAt）
    //   · 所以"改歌词"这件事根本不需要迁移/重排任何数据，也就不会出错
    // 文本框是【实时】调的（每敲一个字都重解析一次），所以你一边打字，
    // 波形上的字帧文字一边跟着变 —— 这就是"实时渲染"。
    // ============================================
    fun applyLyrics(text: String) {   // 歌词文本 → 字序列（字帧不动）
        // 【注意】applyLyrics 在"边打字边解析"时会被高频调用（每敲一个字一次）——
        // 那种情况**不该**记历史（否则打 20 个字就塞满 20 步撤销）。
        // 判据：文本没变就不记；变了才记（撤销栈里"改歌词"最多一步一次输入停顿）。
        if (text != lyricsText) pushUndo("改歌词")
        lyricsText = text                             // 记住原文（界面上文本框的初值）
        val chars = parseLyrics(text)                 // 解析（连字符规则在里面：连字符给前一个字 +1 个音符槽）
        project.lyricChars.clear()
        project.lyricChars.addAll(chars)
        // 状态栏说清楚"现在几个字、需要几个音、打了几个槽"，以及需要用户注意的情况。
        // 【为什么用"音符槽总数"而不是字数】一字多音（"啊——"/音游滑音）时一个字要占多个槽，
        // 拿字数和字帧数比会一直显示"还有 N 个字没打轴"（其实是槽数不够），越看越糊涂。
        val frames = project.frameCount
        val slots = project.totalNoteSlots
        statusMessage = buildString {
            append("歌词：${chars.size} 个字")
            if (slots != chars.size) append(" / $slots 个音")
            append(" · 已打轴 $frames 个字帧")
            when {
                chars.isEmpty() -> append("（把歌词粘进来，字帧上就会实时显示对应的字）")
                frames > slots -> append("（有 ${frames - slots} 个字帧没有对应的字，可以右键删掉）")
                frames < slots -> append("（还有 ${slots - frames} 个音没打轴，在波形上 Alt+左键继续点）")
            }
        }
        markEdited()   // 歌词变了 → 界面重画（字帧上的文字是实时取的，所以立刻跟着变）
    }

    // ============================================
    // 【导入歌词 / 谱面】—— 用户要求：直接打开 QRC 载入歌词、能载入茶舍音游数据来微调
    //
    // 支持的四种文件（按扩展名分派，见 lyrics/LyricsImport.kt）：
    //   .qrc  = QQ 音乐加密歌词（自带【逐字】时间，解开即可直接生成字帧）
    //   .json = 茶舍音游谱面 RhymeLyricsConfig（自带逐字时间 + 简谱 + 滑音，最适合载入来微调）
    //   .lrc  = 通用歌词（只有行级时间，本工程用不上 → 只载歌词文本）
    //   .txt… = 纯文本歌词
    //
    // 【为什么要"导入"而不是让人手抄】QRC / 音游谱面带着整个初稿的时间轴，
    // 一把载进来就只剩微调的工作量 —— 这正是打轴器最想要的外援。
    //
    // 【后台解析】QRC 要解密（真实样例约几十毫秒）+ 解析，放 IO 线程；装状态回主线程（Compose 规矩）。
    // ============================================
    fun openLyricsFile(path: String) {   // 导入歌词/谱面文件（按扩展名自动分派格式）
        isLoading = true
        statusMessage = "正在导入：${File(path).name}…"
        CoroutineScope(EmptyCoroutineContext).launch {
            Coroutines.io {
                val result = runCatching { tuner.lyrics.LyricsImport.parse(File(path)) }
                Coroutines.main {
                    isLoading = false
                    result.fold(
                        onSuccess = { applyImportedLyrics(it) },
                        onFailure = { statusMessage = "导入失败：${it.message}" },
                    )
                }
            }
        }
    }

    // ============================================
    // 【把导入结果装进工程】歌词文本 + （有条件地）重建字帧
    //
    // 【为什么"有条件"】本工程的文字与字帧是【按下标】对应的（用户定的模型）。
    // 只给一部分字建字帧会让后面所有字错位（第 2 个槽显示第 3 个字…），
    // 所以规则是：**只有"每个字都带时间"才建字帧**，否则只载歌词并在状态栏说明。
    // QRC 和音游谱面都是每个字带时间的 ✓；LRC 一个都没有 → 只载文本。
    //
    // 【导入是"重建"语义】导入的时间是一整套完整的初稿，覆盖之前手打的轴才合理
    // （状态栏会说清楚覆盖了多少个）。用户如果不想要，别按这个按钮就行 —— 不做二次确认弹窗，
    // 因为状态栏已经把影响写在明处，而且一切都是可重来的（重新 Alt+左键打轴）。
    // ============================================
    fun applyImportedLyrics(imported: tuner.lyrics.ImportedLyrics) {
        // ① 歌词文本先载入（"导入歌词"这件事本身与有没有音频无关）
        applyLyrics(imported.text)
        val lyricsInfo = "歌词 ${project.lyricCount} 字" +
            (if (project.totalNoteSlots != project.lyricCount) " / ${project.totalNoteSlots} 个音" else "")

        // ①·五【行级时间参考】LRC 带每句的行时间（用户 2026-09-25 需求：逐句解析）。
        // 存成采样帧（应用 [offset:] 之后与字帧同一时间轴）；谱面/QRC 没有行时间 → 清空。
        lyricLineStarts = if (imported.hasLineTiming) {
            val offsetFrames = Constants.msToFrames(imported.offsetMs, project.sampleRate)
            imported.lineStartsMs.map { (Constants.msToFrames(it, project.sampleRate) - offsetFrames).coerceAtLeast(0L) }
        } else emptyList()

        // ② 没有时间信息 → 只载歌词（LRC / 纯文本）
        if (!imported.hasTiming) {
            statusMessage = "已载入 $lyricsInfo（${imported.source}）" +
                (imported.warning?.let { " · $it" } ?: "")
            markEdited()
            return
        }
        // ③ 有时间的字不全 → 为了不错位，不建字帧（防御：正常格式不会这样）
        if (imported.timedCharCount != imported.chars.size) {
            statusMessage = "已载入 $lyricsInfo（${imported.source}）：只有 " +
                "${imported.timedCharCount}/${imported.chars.size} 个字带时间，为避免字帧与文字错位，本次没有建字帧"
            markEdited()
            return
        }
        // ④ 还没载入音频 → 时间轴长度是 0，建不了字帧（先载歌词，等有音频再导一次）
        if (project.totalFrames <= 0L) {
            statusMessage = "已载入 $lyricsInfo（${imported.source}）：音频还没载入，" +
                "等载入音频后再点一次这个按钮就能自动建好字帧"
            markEdited()
            return
        }

        // ⑤ 重建字帧
        val old = project.chars.size
        val built = buildCharFrames(imported)      // 时间换算 + 夹取 + 不重叠（见下）
        project.chars.clear()
        project.chars.addAll(built.frames)
        project.selectedChar = if (built.frames.isEmpty()) null else 0   // 顺手选中第一个，方便立刻试听
        checkOrder("applyImportedLyrics")           // 不变式自查
        markEdited()
        piano.invalidate()                          // 钢琴谱变了 → 重渲烘焙轨
        if (built.frames.isNotEmpty()) seek(built.frames[0].startFrame)   // 播放线放到第一个字帧
        statusMessage = buildString {
            append("已导入 ${imported.source} → 重建 ${built.frames.size} 个字帧")
            if (old > 0) append("（覆盖了原来的 $old 个）")
            val first = built.frames.firstOrNull()
            val last = built.frames.lastOrNull()
            if (first != null && last != null) {
                append(" · ${formatTime(first.startFrame, project.sampleRate)}")
                append("–${formatTime(last.endFrame, project.sampleRate)}")
            }
            if (built.droppedOverlap > 0) append(" · ${built.droppedOverlap} 个字因数据重叠/越界被跳过")
            if (imported.offsetMs != 0L) append(" · 已应用 [offset:${imported.offsetMs}]")
            append(" · 播放核对后可逐字微调")
        }
    }

    // ============================================
    // 【导入结果 → 字帧】把逐字毫秒时间换成采样帧，并保证不变式成立
    //
    // 三件必须做的事（每一件都对应一条不变式，顺序不能换）：
    //   ① 【offset】把全局偏移减掉（QRC/LRC 的 offset 正值 = 歌词提前）
    //   ② 【不重叠】起点夹到"前一个的终点"之后：源数据可能有重叠的滑音边界，
    //      硬塞会破坏"时间从前到后"（orderViolation 会红）
    //   ③ 【夹进曲子】起止都夹在 [0, totalFrames]，整段越界（超出音频末尾）的直接丢掉
    // ============================================
    private class BuiltFrames(val frames: List<CharFrame>, val droppedOverlap: Int)

    private fun buildCharFrames(imported: tuner.lyrics.ImportedLyrics): BuiltFrames {
        val sr = project.sampleRate
        val total = project.totalFrames
        val offsetFrames = Constants.msToFrames(imported.offsetMs, sr)   // 正值 = 歌词提前
        val out = ArrayList<CharFrame>(imported.chars.size)
        var prevEnd = 0L
        var dropped = 0
        for (c in imported.chars) {
            val ms = c.startMs ?: continue
            val rawStart = Constants.msToFrames(ms, sr) - offsetFrames
            val start = rawStart.coerceAtLeast(0L)
            if (start >= total) { dropped++; continue }                  // 超出音频末尾 → 丢掉
            val len = Constants.msToFrames(c.durationMs ?: 0L, sr).coerceAtLeast(1L)
            // ② 不重叠：被夹过 = 源数据在这里重叠了（记数报给用户）
            val s = start.coerceAtLeast(prevEnd)
            if (s != start) dropped++
            if (s >= total) { dropped++; continue }
            val e = (s + len).coerceAtMost(total)
            val ch = CharFrame(startFrame = s, endFrame = if (e > s) e else (s + 1).coerceAtMost(total))
            ch.jianpu = c.jianpu                                          // 音游谱面带来的简谱（QRC 是 -1 = 空）
            ch.jianpuOctave = c.octave                                    // 高低八度点
            ch.transposeCache = effectiveTransposeAt(project.keyframes, s)
            out.add(ch)
            prevEnd = ch.endFrame
        }
        return BuiltFrames(out, dropped)
    }

    // ============================================
    // 【不变式自查】每次改动字帧之后调一次；万一不成立就把原因写到状态栏
    // （宁可让用户看见"数据有问题"，也不要界面静静地乱掉）
    // ============================================
    private fun checkOrder(where: String) {
        val bad = tuner.model.orderViolation(project.chars) ?: return   // 满足就没事
        statusMessage = "⚠ 字帧顺序异常（$where）：$bad"
    }

    // ============================================
    // 【播放控制】
    // ============================================
    // 【播放/暂停】界面 ▶/⏸ 和空格键都走这里
    fun playPause() {   // 播放/暂停（▶ 按钮和空格都走这里）
        val p = player ?: return   // 没播放器就不动
        if (isPlaying) {   // 正在播 → 暂停
            p.pause()            // 正在播 → 暂停
            noteSynth.allOff()   // 别留挂音
            isPlaying = false
            // ============================================
            // 【暂停回位】用户要求："暂停后如果存在选中字帧，默认把播放条重置到选中字帧处"
            //
            // 为什么这么做：打轴的节奏通常是"选中一个字 → 播放听一遍 → 暂停 → 改它的边界/简谱"。
            // 如果暂停后播放线停在别处，用户每次都得再手动点回那个字帧，很烦。
            // 所以暂停时【只要选中的是一个真打了轴的字帧】，就把播放线拉回它的起点。
            //
            // 两个安全条件（不满足就什么也不做，保持原来的暂停位置）：
            //   ① 下标还在范围内（删过字帧之后选中的下标可能已经失效）
            //   ② 这个字帧真的打了轴（isPlaced）—— 没打轴的 startFrame 是 -1，跳过去会飞到曲首
            // ============================================
            val sel = project.selectedChar                                  // 当前选中的是第几个槽
            val ch = sel?.let { project.chars.getOrNull(it) }               // 取出来（越界就是 null，安全）
            if (ch != null && ch.isPlaced) {                                // 选中且真打了轴
                seek(ch.startFrame)                                         // 播放线拉回这个字帧的起点
                statusMessage = "已暂停 · 播放条回到选中的第 ${sel + 1} 个字帧 " +   // 回执：说清楚为什么播放线跑了
                    formatTime(ch.startFrame, project.sampleRate)
            }
        } else {   // 暂停中 → 播放
            // 从当前位置播（末尾则从头）
            val from = if (p.positionFrames >= audio?.frames ?: 0L) 0L else p.positionFrames   // 停在末尾就从头开始，否则从当前位置
            p.speed = speed   // 把当前倍速同步给播放器
            p.play(from)
            isPlaying = true
        }
    }

    fun seek(frame: Long) {   // 跳转播放位置（点波形/拖标尺/⏮⏭ 都走这里）
        val p = player
        if (p != null) {   // 有播放器：交给它，并把显示位置同步过来
            p.seek(frame)
            // 【立刻同步显示位置】不能等下一次 tick —— tick 以前只在播放中同步位置，
            // 结果"暂停时点波形定位"播放线根本不动，随后所有"以播放线为基准"的操作
            // 用的都是旧时间点，打轴会整段错位（集成测试抓到的问题）。
            // （现在单击就是定位、Alt+左键才建帧，这条更关键：点了没反应等于定位失败）
            position = p.positionFrames   // 立刻刷新播放线（不能等下一次 tick）
        } else {   // 没播放器：只夹一下显示位置
            position = frame.coerceIn(0L, project.totalFrames)
        }
        noteSynth.allOff()      // 跳转时先把挂着的音全停
    }

    // 【倍速】换速时重新锚定播放位置（不重播）
    // 【换倍速】0.5 / 0.75 / 1.0
    fun setSpeed(s: Float) {   // 换倍速（界面 chip 点击）
        val wasPlaying = isPlaying   // 记住原来在不在播
        speed = s                                   // 记住新倍速（界面 chip 高亮用）
        val p = player ?: return
        p.speed = s                                 // 播放器也换（不重播）
        if (wasPlaying) p.play(p.positionFrames)   // 从当前位置以新速度继续
    }

    // ============================================
    // 【60fps tick】UI 时钟：读播放位置推进播放线 + 驱动 MIDI 触发
    // TunerScreen 里 LaunchedEffect { while(true) { delay(16); tick() } }
    // ============================================
    fun tick() {   // UI 时钟：每 16ms 调一次（TunerScreen 里的循环）
        val p = player ?: return
        val a = audio ?: return
        // 【位置同步】无论是否在播都要同步：暂停时拖动/点波形定位也要让播放线跟着走
        // （以前这里包在 if (isPlaying) 里，导致暂停状态下定位不生效）
        // 【崩溃提示】CrashGuard 抓到的异常摘要显示到状态栏（每个 tick 检查一次）
        CrashGuard.lastCrash?.let { msg ->
            if (statusMessage != msg) statusMessage = "⚠ $msg"
        }
        position = p.positionFrames   // 【关键】无论是否在播都同步位置（暂停时 seek 也要让播放线跟过去）
        piano.onTick()                // 钢琴轨：编辑停下来 400ms 后自动离线重渲（去抖）
        if (isPlaying) {   // 在播才驱动 MIDI
            // 播放线扫过音符块 → MIDI 触发（含变调与延迟补偿）
            if (p.positionFrames >= a.frames) {   // 到曲尾了
                // 播到末尾：自动停 + 播放线回零（再按播放就是从头）
                isPlaying = false   // 自动停
                noteSynth.allOff()      // 别留挂音
                rewindIfAtEnd()         // 播放线回零（再按播放就是从头）
            } else {   // 正常播放：算该响的音
                driveSynth(p.positionFrames)   // 算出该响的音高交给 MIDI
            }
        }
    }

    // ============================================
    // 【播完回零】播到末尾自动停之后，"再按播放"应该从头开始，
    // 而不是停在末尾一动不动（playPause 里有"末尾则从头"的判断，
    // 但界面上的播放线还停在最后，看着像卡住 —— 这里把它拉回 0）
    // ============================================
    fun rewindIfAtEnd() {   // 播完后把播放线拉回开头
        val p = player ?: return
        val a = audio ?: return
        if (!isPlaying && p.positionFrames >= a.frames) {   // 暂停中且停在末尾
            seek(0L)                                        // 拉回开头
        }
    }

    // ============================================
    // ============================================
    // 【钢琴轨（离线渲染 / 烘轨）】—— 用户要求"播放条经过音符瞬间发声"
    //
    // 【为什么要有这一套】原来钢琴是实时 MIDI（Gervill 自己一条输出线），和伴奏不是同一条流，
    // 相对时序不可控 → "播放线扫到音符就响"做不到。现在把钢琴离线渲成 PCM 混进同一条流里，
    // 对齐误差变成 0 个采样（见 audio/PianoRenderer.kt 里的完整说明）。
    //
    // 【整台状态机在 PianoBaker.kt】"改谱 → 失效 → 去抖 400ms → 后台重渲 → 装轨"这套逻辑
    // 和字帧编辑没有任何共享状态，已抽成独立对象。本类是"单一数据源"的主人，
    // PianoBaker 是内部专职协作者 —— UI/测试仍然只跟 TunerState 说话
    // （下面的转发属性保证对外 API 一行没变）。
    // ============================================
    private val piano = PianoBaker(this)

    // 【钢琴轨状态】转发属性：读它 = 读 piano.state（mutableStateOf 的读订阅在组合里仍然生效，
    // 界面上的"钢琴轨 ✓/…/未渲染"指示灯照常跟随）。UI/测试继续用 state.pianoState 这个稳定名字。
    val pianoState: PianoState get() = piano.state
    // ============================================
    // 【轨道像素宽】视图跟随要用（把选中的字帧滚进可视区）
    // 由波形轨/钢琴窗在 onSizeChanged 时更新；没更新过就用初始值。
    // ============================================
    var trackWidthPx by mutableStateOf(Constants.INITIAL_TRACK_WIDTH.toFloat())

    // ============================================
    // 【把某一帧滚进可视区】用户按 ←/→ 或 Home/End 切换字帧时用。
    //
    // 【为什么不是 seek】上一轮用户明确要求"单单选中这个工作应该对播放条无影响" ——
    // 所以切换字帧时【不动播放线】，但视图要跟着滚过去，否则选中的字帧在屏幕外，等于没切换。
    // 规则：已经在可视区里就完全不动（避免小抖动）；在左边就让它落在左起 1/5 处，
    // 在右边就落在右起 1/5 处 —— 这样能顺便看到它的前后文。
    // ============================================
    fun ensureVisible(frame: Long) {
        val width = trackWidthPx.coerceAtLeast(1f)
        val start = timeline.startFrame
        val end = timeline.endFrame(width)
        if (frame in start..end) return                    // 已经看得见 → 不动
        val span = timeline.spanFrames(width)
        val target = frame - span / 5                      // 落在左边 1/5 处
        timeline.setStart(target.coerceAtLeast(0L), width)
    }

    /** 是否允许烘焙钢琴轨（关掉就一直走实时 MIDI —— 测试里用来单独验证兜底那条路） */
    var pianoBakeEnabled: Boolean
        get() = piano.bakeEnabled
        set(value) { piano.bakeEnabled = value }

    init {
        // 【开机自检】把"本机能不能离线烘轨"打到日志里。
        // 排查"钢琴轨怎么显示实时"时，第一眼就该看这一行：
        // 不可用通常是 JVM 少了 --add-exports=java.desktop/com.sun.media.sound=ALL-UNNAMED。
        println("[钢琴轨] 离线渲染可用 = ${PianoRenderer.available} · 方式 = ${PianoRenderer.mode()}" +
            // 【注释更新 2026-10-05】原来这里讲的是"进程内需要 --add-exports / 子 JVM 兜底"——
            // 钢琴换成纯 Kotlin 合成器（audio/PianoSynth.kt）之后这两条路都不存在了，别再印出来误导人。
            "（纯 Kotlin 合成器：不需要任何 JVM 参数、不拉子进程、无 JDK 内部 API）")
    }
    var position by mutableStateOf(0L)   // 当前播放位置（显示用；来源 = 播放器时钟）
        private set

    // ============================================
    // 【MIDI 驱动】把"当前时刻应该响的音"算出来给合成器
    // 每个已放置字帧的每个音符块：显示音高 = pitch + 变调（关键帧轨）
    // 提前触发量 = 合成器延迟（latencyMs 换算成帧）
    // ============================================
    private fun driveSynth(posFrames: Long) {   // 把"当前时刻应该响的音"算出来给 MIDI 合成器
        // ============================================
        // 【烘焙好了就别再实时触发】钢琴轨一旦渲好，声音已经和伴奏混在同一条流里了；
        // 这时如果还让 Gervill 实时发一遍，就会听到两遍（而且一遍是准的、一遍是偏的）。
        // 反过来：钢琴轨还没渲好（刚编辑完/渲染中）就走这条路兜底 —— 功能不残，只是同步差一点。
        // ============================================
        if (player?.hasPianoTrack == true) return
        val sr = project.sampleRate
        // 提前量：合成器有缓冲延迟，提前这么久触发，声音与播放线对齐
        val leadFrames = noteSynth.latencyMs * sr / 1000   // 延迟补偿：合成器有缓冲，提前这么久触发才对得上画面
        val notes = mutableListOf<Pair<Int, LongRange>>()   // 收集"该响的音"
        for (frame in project.chars) {   // 遍历所有时间槽
            if (!frame.isPlaced) continue   // 没打轴的跳过
            // 这个槽时刻的变调（关键帧轨）
            val transpose = effectiveTransposeAt(project.keyframes, frame.startFrame)

            // ============================================
            // 【简谱 = 这个槽的音高】（用户："钢琴窗上的 note 和字帧是绑定的"）
            // 1=do 2=re ... 7=si（按调性换算：F 调的 1 = F）；0=休止符（不响）；-1=没填（不响）
            // 八度点 ±12；变调关键轨照样作用。时值 = 整个槽 [startFrame, endFrame]。
            // 钢琴窗显示的就是这个音（描边块），所以"看到的"和"听到的"必然一致。
            // ============================================
            val jianpuPitch = jianpuToMidiPitch(frame.jianpu, frame.jianpuOctave, project.key)
            if (jianpuPitch != null) {
                val display = (jianpuPitch + transpose).coerceIn(0, 127)
                notes.add(display to (frame.startFrame..frame.endFrame))
            }
        }
        // 触发时把播放线"往前看"提前量（提前 noteOn，让声音对得上画面）
        noteSynth.update(posFrames + leadFrames, notes)   // 把播放线往前看 leadFrames 帧再触发
    }

    // ============================================
    // 【编辑守门人】没载入音频时，工程的时间轴是"零长度"的：
    //   totalFrames = 0 → timeline.frameAt() 会把【任何】点击都夹成第 0 帧
    //   → 每一次点击都"成功"地把字帧放到 0:00.000，还给出一句看着像成功的状态栏。
    // 【用户实测报障】"现在我在任何地方打的字帧全都出现在了最开头" —— 就是空态下点波形造成的。
    // 所以所有"要按时间落点"的命令进门先问一句有没有时间轴；
    // 返回 false 时提示语已经写好，调用方直接 return 就行。
    // ============================================
    private fun requireTimeline(): Boolean {
        if (project.totalFrames > 0L) return true   // 有时间轴：可以编辑
        statusMessage = if (isLoading) "音频还在解码，等状态栏出现「已载入」再打轴"
                        else "先打开音频文件（FLAC/WAV），再在波形上打轴"
        return false
    }

    // ============================================
    // 【字帧编辑】
    // ============================================

    // 【Alt+左键建字帧】在 frame 处【新建一个时间槽】—— 想建在哪就建在哪
    // 用户原话："我应该可以在任意位置创建字帧才对，我现在无法在字帧前面创建字帧"
    fun placeCharAt(frame: Long) {   // 在 frame 处【新建一个时间槽】（波形 Alt+左键）
        pushUndo("新建字帧")
        if (!requireTimeline()) return   // 没载入音频 → 不建（否则全都堆到 0:00.000）
        val sr = project.sampleRate
        val snap = Constants.msToFrames(Constants.SNAP_MS, sr)       // 吸附 10ms
        val defaultLen = Constants.msToFrames(Constants.DEFAULT_CHAR_MS, sr) // 默认 300ms
        val snapped = (frame / snap) * snap                           // 吸附到网格
        // ============================================
        // 【新模型】点击 = 在时间轴上【新增一个时间槽】（不是"给某个字打轴"）
        // 文字不在这里存：新槽的下标就是它的身份，界面渲染时按下标去歌词里取字。
        // 所以"歌词里还有没有字"跟能不能建槽【无关】—— 字用完了也能继续建槽（只是没字显示）。
        // ============================================
        // ============================================
        // 【按时间找插入位置】—— 这一步是"任意位置建槽"的关键
        //
        // 旧做法只会 add 到列表最后（时间最大），所以在最前面的字帧【之前】建槽根本做不到。
        // 现在：先扫一遍列表，找到第一个"起点比我要放的位置还晚"的槽，插到它前面。
        //   · 列表本身按时间排好序（不变式保证），所以"第一个更晚的"就是正确的缝
        //   · 一个都不晚 = 插到最后（跟旧行为一样，往后打轴不受影响）
        //
        // 【为什么用 startFrame 而不是 endFrame 比较】缝隙的左右边界由"前一个的终点"和
        // "后一个的起点"定义，用起点找缝最直观：找到右邻居，左邻居自然是它前面那个。
        // ============================================
        var insertIndex = project.chars.size                          // 默认插到最后
        for (i in project.chars.indices) {                            // 从头扫
            if (project.chars[i].startFrame > snapped) {              // 找到第一个比我晚的
                insertIndex = i                                       // 插到它前面
                break                                                 // 找到就走
            }
        }
        // ============================================
        // 【缝隙的左右边界】新槽只能待在"上一个的终点"和"下一个的起点"之间
        //   gapStart = 左边邻居的终点（没有左邻居 = 曲首 0）
        //   gapEnd   = 右边邻居的起点（没有右邻居 = 曲尾 totalFrames）
        // 注意 [gapStart, gapEnd] 是【闭区间】，且允许 gapStart == gapEnd（首尾相接）；
        // 真正要求的是"缝隙里至少塞得下 1 帧"，也就是 gapEnd - gapStart >= 1。
        // ============================================
        val gapStart = if (insertIndex == 0) 0L                                  // 曲首
                       else project.chars[insertIndex - 1].endFrame              // 左邻居的终点
        val gapEnd = if (insertIndex >= project.chars.size) project.totalFrames   // 曲尾
                     else project.chars[insertIndex].startFrame                   // 右邻居的起点
        // 【缝隙塞不下就拒绝】而不是硬塞 —— 硬塞会破坏"时间从前到后"的不变式
        // （鲁棒性测试抓过这个 bug：曲尾连放两个就乱序；现在是"夹在两个字帧中间放不下"）
        if (gapEnd - gapStart < 1L) {
            statusMessage = "这里放不下了：第 ${insertIndex} 和第 ${insertIndex + 1} 个字帧之间没有空隙，" +
                "先把它们之间挪开一点再打"
            return
        }
        // ============================================
        // 【夹取】起点夹在 [gapStart, gapEnd-1]（留 1 帧给长度），
        // 终点夹在 [start+1, gapEnd]（至少 1 帧长、不越右邻居的起点）
        // 被夹过 = 说明点的地方太靠边，状态栏要告诉用户"是贴过去的"，否则用户会以为点偏了。
        // ============================================
        val start = snapped.coerceIn(gapStart, gapEnd - 1L)           // 起点：不许越左邻居，也不许顶死右邻居
        // ============================================
        // 【默认长度】用户要求："如果不是最后一个字帧，音符长度默认拖到下一个字帧开始之前"
        //   · 有右邻居（在它前面/中间插入）→ 终点直接顶到右邻居的起点（gapEnd）：
        //     打轴时一个字通常就唱到下一个字开口，这样一建就是"正确的长度"，省一次拖拽
        //   · 最后一个字帧（后面没有邻居）→ 用 DEFAULT_CHAR_MS（300ms）：谁知道它唱多久，先给个能听的
        // ============================================
        val isLast = insertIndex >= project.chars.size
        val desiredEnd = if (isLast) (start + defaultLen).coerceAtMost(gapEnd) else gapEnd
        val ch = CharFrame(                                          // 建槽（只有时间，没有文字）
            startFrame = start,
            endFrame = desiredEnd.coerceIn(start + 1L, gapEnd),      // 终点：至少 1 帧、不越右邻居
        )
        clampCharFrame(ch, project.totalFrames)                      // 保险：长度至少 1 帧、不越曲尾
        ch.transposeCache = effectiveTransposeAt(project.keyframes, ch.startFrame)   // 这个时刻的变调（显示缓存）
        val pushed = start != snapped                                // 是不是被"按序"挪了位置
        val atEnd = insertIndex >= project.chars.size                // 是不是插在最末尾（"往后打轴"的常见情况）
        project.chars.add(insertIndex, ch)                           // ★ 按时间插进去（不再是只能追加）
        project.selectedChar = insertIndex                           // 放置顺带选中它
        // ============================================
        // 【状态栏回执】要说清楚三件事：
        //   ① 放到了第几个槽（时间序）② 对应歌词里的哪个字 ③ 时间范围
        // 【插在中间会"串字"】因为文字是按下标实时取的（用户定的模型：文字和字帧不绑定），
        // 在中间插一个槽 = 它后面的槽整体【下标 +1】= 后面显示的字整体往后串一位。
        // 这是模型的必然结果，不是 bug，所以状态栏必须明说，免得用户以为程序算错了。
        // ============================================
        val text = project.lyricTextAt(insertIndex)
        statusMessage = "已放置第 ${insertIndex + 1} 个字帧" +
            (if (text.isEmpty()) "（歌词里没有第 ${insertIndex + 1} 个字）" else "「$text」") +
            " ${formatTime(start, sr)}–${formatTime(ch.endFrame, sr)}" +
            (if (pushed) "（这里空间不够，贴着邻居放的）" else "") +
            (if (!atEnd) "（插在中间：它后面的字帧文字整体后移一位，时间是打在音频上不动的）" else "")
        checkOrder("placeCharAt")   // 收尾自查：不变式必须成立
        seek(start)     // 播放线移到这个槽的起点
        markEdited()    // 新建了槽 → 通知界面重画
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // 【选中字帧】
    // 【为什么要写状态栏】用户原话："选中字帧要有 ui 提示，不然我怎么知道我选没选中"。
    // 波形那边有高亮带 + 旗标（见 WaveformView），这里再补一条文字回执。
    fun selectChar(index: Int?) {   // 选中某个字帧（null = 取消选中）
        project.selectedChar = index?.takeIf { it in project.chars.indices }   // 下标合法才选中（takeIf = 条件成立才用这个值）
        project.selectedKeyframe = null   // 关键帧选中也作废
        // 状态栏回执：选中了哪个字、第几个、有没有打轴
        val idx = project.selectedChar
        statusMessage = if (idx == null) "已取消选中"   // 取消选中也给一句
        else {
            val ch = project.chars[idx]
            val where = if (ch.isPlaced) formatTime(ch.startFrame, project.sampleRate) else "未打轴"
            "✔ 选中第 ${idx + 1} 个字帧" + (if (project.lyricTextAt(idx).isEmpty()) "" else "「${project.lyricTextAt(idx)}」") +
                " · $where · 简谱${jianpuLabel(ch.jianpu).ifEmpty { "空" }}"
        }
        markEdited()   // 选中高亮（波形高亮带/旗标）要立刻出现
    }

    // 【删除字帧】（手稿"右键删除"）
    // 【注意】chars 是 SnapshotStateList，removeAt 之后界面【立刻】重画，
    // 不需要等播放（以前是普通 MutableList，删除后要等播放线把它"蹭"重画出来）
    // ============================================
    // 【撤销删除】用户 2026-10-05 报障："我发现缩放这个操作竟然能意外删除字帧"。
    // 触发条件已经修了（右键删除要过 CleanClickGuard 的"干净点击"判定，见 ui/CleanClickGuard.kt），
    // 但"删除不可逆"这件事本身就该有兜底：这里留一份"最近一次删除"的快照，⌘/Ctrl+Z 就能放回去。
    //
    // 【为什么敢原地放回】拿 editRevision 当凭据：删除本身会让版本号 +1，于是
    // "现在 == 删除后那一刻"就意味着**删除之后没有任何别的改动** —— 此时按下标插回原处，
    // 顺序不变式（时间递增、已打轴是前缀）必然仍然成立。
    // 中途改过别的东西就**拒绝撤销**并说清原因：宁可不撤销，也绝不把工程弄乱。
    // ============================================
    // ============================================
    // 【撤回 / 重做】用户 2026-10-04："做好撤回重做逻辑，要让用户能够用 Z 撤回
    // （mac 是 command，win 是 ctrl，懂我意思）"
    // 实现见 app/EditHistory.kt（快照栈）。这里只负责"拍照 / 放回"：
    //   pushUndo(label)  —— 每次**编辑之前**调（快照是"编辑前"的状态）
    //   undo() / redo()  —— 在两条栈之间搬，然后把快照放回工程
    // 老的 undoLastDelete/canUndoDelete 保留为同一套历史的入口（语义从"只撤删除"升级成"撤最近一步"）。
    // ============================================
    private val history = EditHistory()

    // ============================================
    // 【★ 必须深拷贝 ★】CharFrame / PitchKeyframe 的字段是 `var ... by mutableStateOf(...)`（**可变**），
    // 而且不是 data class（没有 copy()）。所以"把列表浅拷贝一份"根本没拍下快照 ——
    // 快照和工程指向同一批对象，之后任何原地修改都会把历史也改掉 ✗
    // （UndoRedoTest 第一版就是这么红的：撤回后简谱还是新值）。
    // 这里手写克隆：进出都克隆 —— 出（restore）也克隆，这样同一份快照可以被反复恢复
    // （撤→重做→再撤 时不能把栈里的快照写坏）。
    // ============================================
    private fun CharFrame.clone() = CharFrame(startFrame, endFrame, transposeCache, jianpu, jianpuOctave)
    private fun PitchKeyframe.clone() = PitchKeyframe(frame, semitone)

    /** 拍一张当前工程快照（深拷贝） */
    private fun snapshot(label: String) = ProjectSnapshot(
        label = label,
        chars = project.chars.map { it.clone() },
        keyframes = project.keyframes.map { it.clone() },
        selectedChar = project.selectedChar,
        selectedKeyframe = project.selectedKeyframe,
        key = project.key,
    )

    /** 【编辑前调】记一步历史（写清楚这一步在干什么，撤回时提示用） */
    private fun pushUndo(label: String) {
        history.record(snapshot(label))
    }

    /** 把快照放回工程（撤回与重做共用这一条路，保证两边行为一致） */
    private fun restore(snap: ProjectSnapshot) {
        project.chars.clear(); project.chars.addAll(snap.chars.map { it.clone() })          // 再克隆一份（见上面的说明）
        project.keyframes.clear(); project.keyframes.addAll(snap.keyframes.map { it.clone() })
        project.selectedChar = snap.selectedChar?.coerceIn(0, (snap.chars.size - 1).coerceAtLeast(0))
        project.selectedKeyframe = snap.selectedKeyframe?.coerceIn(0, (snap.keyframes.size - 1).coerceAtLeast(0))
        if (project.key != snap.key) project.key = snap.key
        refreshTransposes()      // 调性可能变了 → 重算移调
        editRevision++           // 算一次编辑（保存状态要变脏）
        checkOrder("restore")    // 收尾自查：不变式必须成立
    }

    // ============================================
    // 【撤回 / 重做】返回 true = 真的撤了（界面/测试据此给反馈）
    // ============================================
    // ============================================
    // 【自动找重复段（创新清单 1.2 后半）的接线】内核在 audio/RepeatFinder.kt（纯函数、已测）。
    // 这里只做两件事：拿当前音频的 PCM → findWithChroma（能量+chroma 两层投票）→ 状态栏给一条**建议**。
    // 【为什么按需算、不在载入时算】算一遍要扫全曲 PCM（3 分钟约几十 ms）；只有用户点了才需要，
    // 没必要让每次打开音频都付这个成本。
    // 【结果只是建议】采纳与否仍是"选中第一个字帧 + 播放条到位 + ⇧⌘D"那条人工路径。
    // ============================================

    fun suggestRepeat(): tuner.audio.RepeatFinder.Suggestion? {
        val a = audio
        if (a == null) {
            statusMessage = "自动检测重复段：先打开音频"
            return null
        }
        val sr = a.format.sampleRate.toInt()
        // 位移下限给 8 秒：太近的位移只说明"相邻句子节奏像"，不是"副歌又唱了一遍"
        val minCells = tuner.audio.RepeatFinder.framesToCells(8L * sr, sr)
        // ============================================
        // 【chroma 精度层（创新 1.2 后半）】有 PCM 就走 findWithChroma：
        //   能量管"哪里在唱"、chroma 管"唱的是不是同一段旋律" —— 两层投票，假阳性更少
        //   （节奏像但旋律不同的两段，包络高度相关、chroma 相关性低 → 不再误报）。
        //   比能量版慢一点（每格 12 个音级的内积），但仍是毫秒级（3 分钟曲子几十 ms），
        //   而且是"用户点了才算"（见上面的"为什么按需算"），不影响任何交互。
        // ============================================
        val sug = tuner.audio.RepeatFinder.findWithChroma(
            a.pcm, a.format.channels, sr, minLagCells = minCells,
        )
        statusMessage = if (sug != null && sug.isWorthShowing) {
            val fromSec = sug.lagSeconds(sr)                   // 位移 = 重复段相对前面的偏移（按采样率换算）
            "自动检测：内容像是每 ${"%.1f".format(fromSec)} 秒重复一次（置信度 ${"%.2f".format(sug.confidence)}）" +
                "　→ 选中第一遍的第一个字帧、把播放条放到 ${"%.1f".format(fromSec)} 秒处，按 ⇧⌘D 复制"
        } else {
            "自动检测：没找到明显的重复段（置信度不足）—— 副歌复制仍可手动用 ⇧⌘D"
        }
        println("[找重复] ${statusMessage}")
        return sug
    }

    // ============================================
    // 【谱面可玩性检查（创新清单 2.2）】把"导出→拿去游戏试→被拒→回来猜"变成"先离线查一遍"。
    // 规则与阈值都在 app/ChartCheck.kt（纯函数，可穷举测试）；这里只负责"跑一遍 + 说结果"。
    // 【重要】检查**只提示、绝不自动改工程** —— 打轴是人的判断。
    // ============================================
    var chartIssues by mutableStateOf<List<ChartIssue>>(emptyList())   // 最近一次检查结果（界面用）
        private set

    // ============================================
    // 【检查结果面板的开关（创新清单 2.2 的 UI 形态）】结果不只写在状态栏一句话里 ——
    // 打开一个可滚动的浮层（像帮助页那样），每条问题一行：点条目 = 跳到那个字帧直接去改。
    // 关闭方式：右上角「关闭」/ Esc。
    // ============================================
    var showChartCheck by mutableStateOf(false)
        private set

    fun toggleChartCheck() {
        showChartCheck = !showChartCheck
        if (showChartCheck) checkChart()   // 每次打开都现查一遍（编辑后结果必须新鲜）
    }

    /**
     * 【打开检查浮层（幂等）】菜单（⌘K 加速键）与键盘（⌘K）两条路**可能同时触发**
     * （菜单加速键在部分平台会拦键、部分平台两个都到）—— toggle 会变成"开了又关"，
     * 所以入口用幂等的 open：两次触发 = 还是开着。Esc / 关闭按钮才关。
     */
    fun openChartCheck() {
        checkChart()               // 现查一遍（结果永远新鲜）
        showChartCheck = true
    }

    fun checkChart(): List<ChartIssue> {
        val issues = ChartCheck.check(project.chars, project.keyframes, project.totalFrames, project.key)
        chartIssues = issues
        statusMessage = ChartCheck.summary(issues)
        issues.take(50).forEach { println("[谱面检查] ${if (it.fatal) "必改" else "建议"} · ${it.message}") }
        return issues
    }

    // ============================================
    // 【副歌复制（创新清单 1.2 的第一半）】用户痛点：副歌重复两三遍，每遍时间几乎一样，却只能重打一遍。
    // 【用法】选中第一遍副歌的**第一个字帧** → 把播放条放到第二遍的起点 → ⇧⌘D。
    // 【规则（好解释、也好测）】把"从选中字帧起、到播放条之前的**这一段已打轴字帧**"整体平移：
    //   平移量 = 播放条位置 − 这一段的第一个字帧起点（也就是"第一个字对齐到播放条"）；
    //   简谱与八度点照抄（副歌旋律一样）；原字帧一个都不动（这是复制，不是移动）。
    //   整个过程记一步撤回（⌘Z 能一键撤销整段复制 —— 这正是撤回栈的价值）。
    // 【为什么不做"自动找重复段"】自动检测要引入自相似 DSP，容易"帮你找错地方"；
    //   而"我知道第二遍从哪儿开始"这件事是确定的、收益却最大。自动检测以后单独加。
    // ============================================
    fun copySegmentToPlayhead(): Boolean {
        val sel = project.selectedChar
        if (sel == null || sel !in project.chars.indices) {
            statusMessage = "副歌复制：先选中**第一遍**副歌的第一个字帧（Tab 切换选中），再把播放条放到第二遍的起点"
            return false
        }
        val target = position
        // 从选中处往后，取"起点还在播放条之前"的那些字帧（= 第一遍这一段）
        val end = project.chars.indices
            .filter { it >= sel && project.chars[it].isPlaced && project.chars[it].startFrame < target }
            .lastOrNull()
        if (end == null) {
            statusMessage = "副歌复制：播放条要放在这段的**后面**（现在没取到任何已打轴的字帧）"
            return false
        }
        val plan = ChorusCopy.plan(project.chars, sel..end, target)
        if (plan.count == 0) {
            statusMessage = "副歌复制：这段里没有已打轴的字帧（未打轴的字帧没有时间可平移）"
            return false
        }
        pushUndo("副歌复制 ${plan.count} 个字")
        project.chars.addAll(plan.frames)
        val sorted = project.chars.sortedBy { it.startFrame }
        project.chars.clear(); project.chars.addAll(sorted)
        refreshTransposes()
        project.selectedChar = project.chars.indexOfFirst { it.startFrame >= target }
        editRevision++
        checkOrder("copySegmentToPlayhead")   // 收尾自查：不变式必须成立
        statusMessage = buildString {
            append("副歌复制：${plan.count} 个字已平移到播放条")
            append("（偏移 ${(plan.offsetMs / 1000).let { "%.2f".format(it) }} 秒）")
            if (plan.skippedUnplaced > 0) append("　跳过 ${plan.skippedUnplaced} 个未打轴的字")
            append("　⌘Z 可撤销")
        }
        return true
    }

    fun undo(): Boolean {
        if (!history.canUndo) {
            statusMessage = "没有可撤回的操作"
            return false
        }
        val target = history.undo(snapshot("重做").copy(label = "重做")) ?: return false
        restore(target)
        statusMessage = "已撤回：${target.label}（⇧Z 可以重做）"
        return true
    }

    fun redo(): Boolean {
        if (!history.canRedo) {
            statusMessage = "没有可重做的操作"
            return false
        }
        val target = history.redo(snapshot("撤回")) ?: return false
        restore(target)
        statusMessage = "已重做：${target.label}"
        return true
    }

    val canUndo: Boolean get() = history.canUndo
    val canRedo: Boolean get() = history.canRedo

    private var lastDeletedChar: Pair<Int, CharFrame>? = null             // （旧字段，保留给"删除"那条路用）
    private var lastDeletedKeyframe: Pair<Int, PitchKeyframe>? = null     // 最近删掉的关键帧
    // 删除**完成那一刻**的版本号（不是删除前！删除自己可能 bump 多次 —— 比如删关键帧要
    // refreshTransposes()，那里面也会 markEdited()。用"完成时的值"才不依赖这种细节）
    private var revisionAfterDelete: Int = -1

    /** 最近这次删除还能不能撤销（界面/测试看状态用） */
    // ============================================
    // 【旧 API → 新历史】原来这里是"只撤最近一次删除"的一次性快照（删除后又改过就撤不了）。
    // 现在升级成真正的历史栈（app/EditHistory.kt），这两个名字保留为**同一套历史**的入口：
    //   canUndoDelete → canUndo（还有没有可撤的步骤）
    //   undoLastDelete → undo（撤最近一步编辑）
    // 这样旧代码/旧测试不用改语义，用户拿到的却是"Z 一路撤回"的能力。
    // 旧的两个快照字段（lastDeletedChar/lastDeletedKeyframe）仍然在删除时记录，但只是
    // "给状态栏提示用"，不再决定能不能撤。
    // ============================================
    val canUndoDelete: Boolean get() = history.canUndo

    /** 【撤回最近一步编辑】（旧名 undoLastDelete：现在它的能力比"撤销删除"更广） */
    fun undoLastDelete(): Boolean = undo()

    fun deleteChar(index: Int) {   // 删除字帧（右键）
        pushUndo("删除字帧")
        if (index !in project.chars.indices) return    // 下标越界 = 什么都不做
        val gone = project.lyricTextAt(index)          // 这个槽当时贴的是哪个字（写状态栏用；删掉就不再有它了）
        val wasPlaced = project.chars[index].isPlaced  // 删的是不是"已经打了轴"的那个
        val placedBefore = project.placedCount         // 删之前打了多少个（写状态栏用）
        lastDeletedChar = index to project.chars[index]   // 【撤销用】存快照（原下标 + 对象本身）
        lastDeletedKeyframe = null                        // 撤销只针对"最近一次删除"
        project.chars.removeAt(index)                  // 只删它一个：后面的字帧自动"整体前移一位"
        // ============================================
        // 【删除语义】用户明确要求："你不能删除后面所有字帧，你得全部向前移位"
        //
        // 之前实现成"删中间一个已打轴的字帧 → 它后面的全部打回未打轴"，那是错的：
        //   后面的字帧【时间是打在音频上的】，跟前面少了一个字没有关系，凭什么丢？
        // 正确做法就是 removeAt 这一下：列表里后面的字帧整体前移一位（歌词顺序自动接上），
        // 但每个字帧自己的 startFrame/endFrame/简谱/音符【一个字节都不动】。
        // 删完之后顺序不变式照样成立：已打轴的仍是前面一段前缀，时间仍然递增。
        // ============================================
        project.selectedChar = null                    // 选中作废（下标都移位了）
        val kept = project.placedCount                 // 删之后还剩多少个已打轴
        statusMessage = "已删除字帧「$gone」（还剩 ${project.chars.size} 个）" +
            (if (wasPlaced) " · 后面的已打轴字帧整体前移（时间不变，仍打轴 $kept 个）" else "") +
            (if (wasPlaced && placedBefore == 1) " · 现在没有已打轴的字帧了" else "")
        checkOrder("deleteChar")   // 收尾自查：不变式必须成立
        markEdited()   // 【用户报障点】删除必须立刻重画，不能等播放
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
        revisionAfterDelete = editRevision   // 【撤销用】记下"删除完成时"的版本号（见 canUndoDelete）
    }

    // 【微调字帧】Ctrl+←/→ 键：deltaFrames 正 = 右移（开始+结束一起移，长度不变）
    // 步长由 KeyBindings 按 Constants（0.5ms 精调 / Shift+10ms 粗调）折算成帧传进来；长按靠 KeyEvent 重复
    fun nudgeChar(deltaFrames: Long) {   // 微调字帧（Ctrl+←→ 键）：deltaFrames 正 = 右移
        pushUndo(if (deltaFrames >= 0) "字帧右移" else "字帧左移")
        val idx = project.selectedChar ?: return       // 没选中就不动
        val ch = project.chars.getOrNull(idx) ?: return
        if (!ch.isPlaced) {   // 未打轴的字帧没有时间可微调
            statusMessage = "「${project.lyricTextAt(idx)}」还没打轴：先在波形上 Alt+左键点一下给它定位"
            return
        }
        val len = ch.endFrame - ch.startFrame           // 长度不变（微调 = 整体平移）
        // 【按序夹取】左不越过前一个的终点、右不越过后一个的起点（顶住了就原地不动）
        val lo = project.prevEndBefore(idx)
        val hi = project.nextStartAfter(idx) - len      // 起点最多到这里（终点才不越过下一个）
        if (hi < lo) {   // 空档比字帧还窄（正常不会发生：不变式保证它本来就放得下）→ 拒绝，别硬塞
            statusMessage = "第 ${idx + 1} 个字帧和邻居挨得太紧，挪不动（先把邻居拉开）"
            return
        }
        val target = (ch.startFrame + deltaFrames).coerceIn(lo, hi)
        val blocked = target == ch.startFrame && deltaFrames != 0L   // 顶住了邻居（要说一声）
        ch.startFrame = target
        ch.endFrame = target + len
        clampCharFrame(ch, project.totalFrames)        // 不许推出曲外
        ch.transposeCache = effectiveTransposeAt(project.keyframes, ch.startFrame)   // 变调可能变了，刷新缓存
        seek(ch.startFrame)                            // 播放线跟着字帧走（边听边调）
        statusMessage = "微调第 ${idx + 1} 个字帧" + (if (project.lyricTextAt(idx).isEmpty()) "" else "「${project.lyricTextAt(idx)}」") +
            " → ${formatTime(ch.startFrame, project.sampleRate)}" +
            (if (blocked) "（已经顶到相邻的字帧，顺序不能乱）" else "")   // 状态栏报新位置
        markEdited()   // 位置变了 → 立刻重画
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // 【改字帧边界】拖左右边缘（edge = "start"/"end"）
    fun resizeChar(index: Int, edge: String, frame: Long) {   // 改字帧边界（拖左右边缘）
        val ch = project.chars.getOrNull(index) ?: return
        if (!ch.isPlaced) return   // 没打轴的没有边界可拖（界面上也点不到它）
        val snap = Constants.msToFrames(Constants.SNAP_MS, project.sampleRate)
        val snapped = (frame / snap) * snap            // 拖到哪都先吸附到 10ms 网格
        // 【按序夹取】拖边界也不能越过邻居（否则时间就乱序了）
        //   拖左边界：最早只能到前一个的终点，最晚不能晚于自己的终点（长度至少 1 帧）
        //   拖右边界：最早不早于自己的起点，最晚不能晚过后一个的起点
        if (edge == "start") {
            val lo = project.prevEndBefore(index)                     // 前一个的终点
            ch.startFrame = snapped.coerceIn(lo, ch.endFrame - 1)     // 夹在 [前一个终点, 自己终点-1]
            ch.endFrame = ch.endFrame.coerceAtLeast(ch.startFrame + 1)   // 保险：长度至少 1 帧
        } else {
            val hi = project.nextStartAfter(index)                    // 后一个的起点
            ch.endFrame = snapped.coerceIn(ch.startFrame + 1, hi.coerceAtLeast(ch.startFrame + 1))
        }
        clampCharFrame(ch, project.totalFrames)        // 不许推出曲外
        ch.transposeCache = effectiveTransposeAt(project.keyframes, ch.startFrame)   // 起点变了，变调缓存要重算
        markEdited()   // 拖边界的过程中每一帧都要重画（拖动是"暂停状态"下的操作）
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // 【移字帧】拖动字帧中部
    fun moveChar(index: Int, frame: Long) {   // 整体移动字帧（拖中部）
        pushUndo("移动字帧")
        val ch = project.chars.getOrNull(index) ?: return
        if (!ch.isPlaced) return   // 没打轴的没有位置可移（界面上也点不到它）
        val len = ch.endFrame - ch.startFrame          // 先记住长度（整体移动 = 长度不变）
        val snap = Constants.msToFrames(Constants.SNAP_MS, project.sampleRate)
        val snapped = (frame / snap) * snap            // 吸附到网格
        // 【按序夹取】整体移动只能在自己和邻居之间的空档里滑动：
        // 拖过头就停在邻居边上（而不是叠上去把顺序弄乱）
        val lo = project.prevEndBefore(index)               // 最早：前一个的终点
        val hi = project.nextStartAfter(index) - len        // 最晚：后一个的起点 - 自己的长度
        if (hi < lo) {   // 空档太窄 → 拒绝移动（防御性，正常不会发生）
            statusMessage = "第 ${index + 1} 个字帧和邻居挨得太紧，拖不动（先把邻居拉开）"
            return
        }
        val start = snapped.coerceIn(lo, hi)
        ch.startFrame = start                          // 新起点
        ch.endFrame = start + len                      // 新终点（保持原长度）
        clampCharFrame(ch, project.totalFrames)
        ch.transposeCache = effectiveTransposeAt(project.keyframes, ch.startFrame)   // 新位置可能落在别的变调区间
        markEdited()   // 拖字帧的过程中每一帧都要重画
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // 【Tab 切换字帧】选中下一个/上一个（快速跳转的键盘版）
    fun cycleChar(delta: Int) {   // 切换选中的字帧（Tab 键）
        if (project.chars.isEmpty()) return   // 没有字帧就退出
        val cur = project.selectedChar ?: -1           // 没选中就当 -1（第一次按 → 跳到 0）
        // 双重取模：Kotlin 的 % 结果可能是负数（-1 % 3 = -1），
        // 加一次 size 再取模把结果拉回 0..size-1（环形切换）
        val next = ((cur + delta) % project.chars.size + project.chars.size) % project.chars.size   // 环形切换：双重取模保证结果落在 0..size-1（负数也安全）
        project.selectedChar = next
        val ch = project.chars[next]
        if (ch.isPlaced) seek(ch.startFrame)           // 已打轴就跳到它（边听边核对）
        // 状态栏顺手提示"下一个待打轴的字是哪个"（前缀不变式：下一个永远紧跟着已打轴的那一段）
        // 顺手提示"歌词里还有几个字没打轴"（字帧数 < 歌词字数时）
        val tip = if (project.frameCount < project.lyricCount)
            " · 还有 ${project.lyricCount - project.frameCount} 个字没打轴" else " · 歌词里的字都打完了"
        val text = project.lyricTextAt(next)
        statusMessage = "选中第 ${next + 1} 个字帧" + (if (text.isEmpty()) "" else "「$text」") +
            " (${next + 1}/${project.frameCount})$tip"   // 状态栏报"选中了哪个字帧（第几个/共几个）"
        markEdited()   // 选中项变了 → 立刻重画（旧的高亮要撤掉）
    }

    // ============================================
    // 【←/→：切到上一个/下一个字帧（环形，不动播放线）】
    // 用户要求："左右键功能改成切换到上一个/下一个字帧，并支持循环
    //           （第一个字帧+左键变成最后一个字帧，最后一个反之亦然）"
    // 【和 cycleChar 的区别】cycleChar 是"跳过去"（会 seek，transport 的 ⏮/⏭ 用它）；
    // 这个只改选中 + 把视图滚过去，播放线一律不动 —— 和"单击字帧只选中"保持一致。
    // ============================================
    fun selectRelative(delta: Int) {   // ← / → ：环形切换选中的字帧
        if (project.chars.isEmpty()) {   // 一个字帧都没有：给一句明确提示，别让人以为键坏了
            statusMessage = "还没有字帧：Alt+左键在波形上点一下就能建一个"
            return
        }
        val n = project.chars.size
        val cur = project.selectedChar ?: if (delta >= 0) -1 else 0    // 没选中时：→ 从第一个开始，← 从最后一个开始
        // 双重取模：Kotlin 的 % 可能是负数（-1 % 3 = -1），加一次 n 再取模拉回 0..n-1 → 环形
        val next = ((cur + delta) % n + n) % n
        selectChar(next)                          // 复用"选中"那条路（状态栏回执 + 重画）
        project.chars.getOrNull(next)?.let { if (it.isPlaced) ensureVisible(it.startFrame) }   // 视图滚过去（不动播放线）
        val wrapTip = if (n > 1 && delta < 0 && next == n - 1 && (cur == 0 || cur == -1)) "（从第一个绕到最后一个）"
                      else if (n > 1 && delta > 0 && next == 0 && cur == n - 1) "（从最后一个绕到第一个）"
                      else ""   // n==1 时没有"绕"这回事，别误导用户
        statusMessage = statusMessage + wrapTip
    }

    fun selectFirst() {   // Home：切到第一个字帧
        if (project.chars.isEmpty()) { statusMessage = "还没有字帧"; return }
        selectChar(0)
        project.chars[0].takeIf { it.isPlaced }?.let { ensureVisible(it.startFrame) }
        statusMessage = "已切到第一个字帧 · " + statusMessage
    }

    fun selectLast() {    // End：切到最后一个字帧
        if (project.chars.isEmpty()) { statusMessage = "还没有字帧"; return }
        val last = project.chars.size - 1
        selectChar(last)
        project.chars[last].takeIf { it.isPlaced }?.let { ensureVisible(it.startFrame) }
        statusMessage = "已切到最后一个字帧 · " + statusMessage
    }

    // ============================================
    // 【变调关键帧】
    // ============================================

    // 【加关键帧】在 frame 处加一个关键帧，半音沿用当前位置的值（默认 0）
    fun addKeyframeAt(frame: Long) {   // 在 frame 处加变调关键帧
        if (!requireTimeline()) return   // 没载入音频 → 不建（关键帧也要落在时间轴上）
        val snap = Constants.msToFrames(Constants.SNAP_MS, project.sampleRate)
        val snapped = (frame / snap) * snap   // 吸附到网格
        val semitone = effectiveTransposeAt(project.keyframes, snapped)   // 沿用当前值
        project.keyframes.add(PitchKeyframe(frame = snapped, semitone = semitone))   // 沿用当前变调值
        project.keyframes.sortBy { it.frame }                             // 保持有序（取值函数依赖）
        project.selectedKeyframe = project.keyframes.indexOfFirst { it.frame == snapped }   // 选中刚加的那个
        statusMessage = "已加变调关键帧：${semitone} 半音"
        markEdited()   // 加了关键帧 → 阶梯曲线立刻变
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // 【选中关键帧】
    fun selectKeyframe(index: Int?) {   // 选中关键帧（null = 取消）
        project.selectedKeyframe = index?.takeIf { it in project.keyframes.indices }   // 下标合法才选中
        project.selectedChar = null   // 互斥：选关键帧就取消字帧选中
        markEdited()   // 选中方块变亮色 → 立刻重画
    }

    // 【改关键帧半音】+/- 键或竖直拖动：delta 正 = 升调
    fun changeKeyframe(delta: Int) {   // 改关键帧半音（+/- 键或竖直拖动）
        val ki = project.selectedKeyframe ?: return   // 没选中就不动
        val kf = project.keyframes.getOrNull(ki) ?: return
        // 半音数加上增量，夹在 ±12（MAX_SEMITONE）以内
        kf.semitone = (kf.semitone + delta).coerceIn(-Constants.MAX_SEMITONE, Constants.MAX_SEMITONE)   // 加上增量并夹在 ±12 内
        refreshTransposes()                           // 变调变了，所有字帧的缓存都要刷新
        statusMessage = "变调 → ${kf.semitone} 半音"
        markEdited()   // 半音变了 → 阶梯曲线立刻重画
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // 【删除关键帧】
    fun deleteSelectedKeyframe() {   // 删除选中的关键帧
        pushUndo("删除关键帧")
        val ki = project.selectedKeyframe ?: return
        lastDeletedKeyframe = ki to project.keyframes[ki]   // 【撤销用】存快照
        lastDeletedChar = null
        project.keyframes.removeAt(ki)                // 删掉它
        project.selectedKeyframe = null
        refreshTransposes()                           // 删掉后那段变调变了，刷新缓存
        statusMessage = "已删除变调关键帧"
        markEdited()   // 删了关键帧 → 曲线立刻重画
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
        revisionAfterDelete = editRevision   // 【撤销用】删除完成时的版本号（refreshTransposes 里也 bump 过）
    }

    // 【刷新所有字帧的变调缓存】关键帧变了之后调
    private fun refreshTransposes() {   // 刷新所有字帧的变调缓存
        for (ch in project.chars) {
            if (ch.isPlaced) ch.transposeCache = effectiveTransposeAt(project.keyframes, ch.startFrame)   // 重算这个字帧时刻的变调
        }
        markEdited()   // 变调缓存可能影响别的轨道的显示 → 一并重画
    }

    // ============================================
    // 【输入简谱】给【选中的】字帧填下房子里的数字（键盘 1-7 与 0）
    // digit：1..7 = do..si；0 = 休止符
    // 为什么要"先选中"：简谱是挂在某个字上的，没选中的话不知道填给谁
    // ============================================
    fun setJianpu(digit: Int) {
        pushUndo("填简谱 $digit")
        val idx = project.selectedChar
        if (idx == null) {
            statusMessage = "先在波形/歌词栏选中一个字帧（Tab 切换），再按 1-7 输入简谱"
            return
        }
        // 【鲁棒性】简谱只认 1..7（音级）、0（休止符）、-1（清空）。
        // 命令层必须自己校验：界面只送合法值，但越界值一旦进来（脚本调用/以后加别的入口）
        // 就会变成一条谁也解释不了的数据（鲁棒性测试抓到过 jianpu=8）。
        if (digit != JIANPU_EMPTY && digit != JIANPU_REST && digit !in 1..7) {
            statusMessage = "简谱只能是 1-7（0 = 休止符），收到的是 $digit，已忽略"
            return
        }
        val ch = project.chars.getOrNull(idx) ?: return
        ch.jianpu = digit   // 可观察属性：改完界面【立刻】重画（不用等播放）
        val shown = if (digit == JIANPU_REST) "0（休止符）" else "$digit"
        // 【把绝对音高一起报出来】简谱是首调，光看数字不知道会响哪个音 ——
        // 写上"= F4（F 调）"用户一眼就能核对调性偏移算得对不对（他也是这么听出来的）。
        val absLabel = jianpuToMidiPitch(digit, ch.jianpuOctave, project.key)
            ?.let { " = ${pitchName(it)}（${keyName(project.key)} 调）" } ?: ""   // 0/未填 → 没有音高可报
        statusMessage = "「${project.lyricTextAt(idx)}」简谱 → $shown ${jianpuOctaveLabel(ch.jianpuOctave)}$absLabel"
        // 【即时试听】填简谱 = 定音，当场听一声这个音（和钢琴卷帘打音符的行为一致）
        // （0 = 休止符不响；1..7 换算成 MIDI 音高；八度点算进去；★ 调性偏移也要算进去！
        //   这里以前漏传 project.key，于是"F 调填 1"试听出来是 C4 而不是 F4 ——
        //   简谱是【首调】，数字本身没有绝对音高，不加调性偏移就等于把整首歌当 C 调。）
        val pitch = jianpuToMidiPitch(digit, ch.jianpuOctave, project.key)
        if (pitch != null) noteSynth.previewOn(pitch)
        markEdited()   // 【用户报障点】按数字键后下房子要立刻出现数字
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // ============================================
    // 【高低八度点】简谱里数字上方加点 = 高八度，下方加点 = 低八度（惯例最多各两个）
    // 键位：↑ = 加一个高点 / ↓ = 加一个低点（用户明确要求"↑/↓直接修改"）
    // 【为什么允许"还没填数字就先加点"】点描述的是这个字的音区，可以先定点再填数字；
    // 而且按了必须看得见变化 —— 用户报过"实测键盘输入无效"，看不见反馈就等于没生效
    // ============================================
    fun changeJianpuOctave(delta: Int) {
        val idx = project.selectedChar
        if (idx == null) {   // 没选中就不知道往哪个字上加
            statusMessage = "先选中一个字帧（Tab 切换 / 点波形），再用 ↑/↓ 加减八度点"
            return
        }
        val ch = project.chars.getOrNull(idx) ?: return
        // 夹在 ±JIANPU_OCTAVE_MAX：简谱惯例最多两个点，房子也装不下更多
        val next = (ch.jianpuOctave + delta).coerceIn(-JIANPU_OCTAVE_MAX, JIANPU_OCTAVE_MAX)
        if (next == ch.jianpuOctave) {   // 已经到顶/到底：说明白，别让用户以为按键坏了
            statusMessage = "「${project.lyricTextAt(idx)}」已经到八度点上限（${jianpuOctaveLabel(next)}）"
            return
        }
        // ============================================
        // 【音高必须在钢琴窗音域之内】★ 用户要求："调整八度的限制音符在钢琴窗之内，超出就提示警告"
        // 只在"已经填了简谱"时校验：还没填数字时八度点是可以先定的（它只描述音区，不产生音高）。
        // 超出就【不改】并把原因说清楚 —— 否则用户会得到一个钢琴窗上根本看不到的音，
        // 而且那个音在谱图里也没有依据。
        // ============================================
        val range = visiblePitchRange
        val targetPitch = jianpuToMidiPitch(ch.jianpu, next, project.key)
        if (targetPitch != null && targetPitch !in range) {
            val num = jianpuLabel(ch.jianpu)
            statusMessage = "⚠ 超出钢琴窗音域（${pitchName(range.first)}~${pitchName(range.last)}）：" +
                "「${project.lyricTextAt(idx)}」$num ${jianpuOctaveLabel(next)} = ${pitchName(targetPitch)}，" +
                "已忽略这次调整（谱图只分析 ${Spectrogram.MIN_FREQ_HZ.toInt()}~${Spectrogram.MAX_FREQ_HZ.toInt()}Hz）"
            return
        }
        ch.jianpuOctave = next   // 可观察属性：改完立刻重画
        val num = jianpuLabel(ch.jianpu).ifEmpty { "未填数字" }
        // 同样报出绝对音高：加一个点 = ±12 半音，用户能直接看到 65(F4) → 77(F5)
        val absLabel2 = jianpuToMidiPitch(ch.jianpu, next, project.key)
            ?.let { " = ${pitchName(it)}（${keyName(project.key)} 调）" } ?: ""
        statusMessage = "「${project.lyricTextAt(idx)}」$num · ${jianpuOctaveLabel(next)}$absLabel2（→↑ 加点 / →↓ 去点）"
        // 【即时试听】八度点变了 = 音高变了，当场听一声（没填数字就不响）
        // ★ 同样必须带调性（以前漏了 → 在非 C 调下试听音高整体偏低/偏高一个调性偏移）
        val pitch = jianpuToMidiPitch(ch.jianpu, next, project.key)
        if (pitch != null) noteSynth.previewOn(pitch)
        markEdited()   // 八度点变了 → 下房子立刻重画
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // 【清空简谱】把下房子恢复成空容器
    fun clearJianpu() {
        pushUndo("清空简谱")
        val idx = project.selectedChar ?: return
        val ch = project.chars.getOrNull(idx) ?: return
        ch.jianpu = JIANPU_EMPTY
        statusMessage = "「${project.lyricTextAt(idx)}」简谱已清空"
        markEdited()   // 清空也要立刻看得见
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // 【换八度】钢琴卷帘显示的那个八度（键位改成 PageUp/PageDown + Ctrl+↑/↓，
    // 因为 ↑/↓ 现在归简谱的高低八度点了 —— 用户明确要求）
    fun setOctave(delta: Int) {   // 换八度（PageUp/PageDown 键）
        val newOctave = (octave + delta).coerceIn(0, 9)   // 夹在 0~9（太低/太高没意义）
        if (newOctave != octave) {   // 真的变了才动
            octave = newOctave
            statusMessage = "钢琴卷帘八度 → C${octave}（PageUp/PageDown 换）"     // 如 C4 → C5
        }
    }

    // 【删除当前选中项】Delete 键：优先级 关键帧 > 字帧
    fun deleteSelected() {   // 删除当前选中项（Delete 键）
        when {   // 按优先级匹配：关键帧 > 字帧
            project.selectedKeyframe != null -> deleteSelectedKeyframe()   // 是关键帧 → 删关键帧
            project.selectedChar != null -> deleteChar(project.selectedChar!!)   // 是字帧 → 删字帧
        }
    }

    // ============================================================
    // 【钢琴轨状态枚举】留在这里的原因：UI（TransportBar）和测试大量引用
    // TunerState.PianoState.READY 这个稳定名字。枚举的位置是 API 的一部分，
    // 渲染状态机本体已经搬到 PianoBaker.kt（内部解耦、对外稳定）。
    // ============================================================
    enum class PianoState { IDLE, RENDERING, READY, UNSUPPORTED }   // 钢琴轨的四种状态（界面直接显示）

    // ============================================================
    // 【给内部协作者的最小接口】PianoBaker 通过这两个 internal 方法和 TunerState 交互。
    // 对 UI/测试不可见：它们仍然只调 state.renderPianoTrackNow() 等公开转发。
    // ============================================================

    /** 播放中改字帧时被 PianoBaker 调用：只暂停（不动播放线、不回位），并写状态栏说明 */
    internal fun pauseForPianoEdit() {
        if (!isPlaying) return   // 本来就停着 → 什么都不做
        player?.pause()          // 停（不 flush 时钟、不动播放线）
        noteSynth.allOff()       // 实时兜底那条路的挂音也收掉
        isPlaying = false
        statusMessage = "已暂停：改动了字帧 → 正在重新渲染钢琴轨（渲染完再播就是采样级同步）"
    }

    /** 给内部协作者写状态栏消息 */
    internal fun postStatus(msg: String) { statusMessage = msg }

    /** 手动触发一次渲染（界面上"钢琴轨"那个按钮）：转发给 PianoBaker，跳过去抖立刻重渲 */
    fun renderPianoTrackNow() = piano.renderNow()


    // ============================================================
    // 【一键渲染：导出 WAV】用户说的"先渲染到一个音频文件再发声"
    //
    // 导出的是【伴奏 + 钢琴】混好的成品（钢琴烘进去，和播放时听到的完全一致）。
    // 也顺手把导出这件事做了一半（原来"没做的"清单里有它）。
    // ============================================================
    fun exportMixToWav(): File? {
        val a = audio ?: run { statusMessage = "先打开音频再导出"; return null }
        if (!PianoRenderer.available) {
            statusMessage = "本机不支持离线渲染，暂时无法导出（可以先用实时 MIDI 听）"
            return null
        }
        statusMessage = "正在渲染并导出…（钢琴轨离线渲染中）"
        return try {
            val notes = piano.collectNotes()   // 音符清单由 PianoBaker 统一收集（和烘焙同一条算法）
            val pcm = PianoRenderer.render(notes, project.totalFrames, project.sampleRate)
                ?: run { statusMessage = "渲染失败，导出取消"; return null }
            // 【混音】伴奏 × 伴奏音量 + 钢琴 × 钢琴音量，逐帧相加并夹取
            val ch = a.format.channels
            val frames = minOf(project.totalFrames, a.frames).toInt()
            val vol = if (audioMuted) 0f else audioVolume
            val pvol = if (pianoMuted) 0f else pianoVolume
            val mixed = ShortArray(frames * ch)
            for (i in 0 until frames) {
                val p = if (i < pcm.size) pcm[i] * pvol else 0f
                for (c in 0 until ch) {
                    val acc = a.pcm[i * ch + c] * vol
                    mixed[i * ch + c] = (acc + p).coerceIn(-32768f, 32767f).toInt().toShort()
                }
            }
            // 【导出到哪里】音频文件旁边（用户最容易找到），文件名带"混音"后缀
            val src = a.file
            val out = File(src.parentFile ?: File("."), src.nameWithoutExtension + "-混音.wav")
            WavWriter.write(out, mixed, project.sampleRate, ch)
            statusMessage = "已导出：${out.absolutePath}（${notes.size} 个音，钢琴已烘进音频）"
            out
        } catch (e: Throwable) {
            statusMessage = "导出失败：${e.message}"
            null
        }
    }

    // ============================================
    // 【定调性】用户要求："我应该能给整首歌曲定调性，比如 F 调，默认 C 调"
    // 简谱是首调记谱：1 = 主音上的 do。改调性 → 简谱换算出的音高/钢琴窗显示立刻全变。
    // key：0=C, 1=C#, 2=D, 3=Eb, 4=E, 5=F, 6=Gb, 7=G, 8=Ab, 9=A, 10=Bb, 11=B
    // ============================================
    fun setKey(k: Int) {   // 定全曲调性（主音半音数 0~11）
        pushUndo("改调性")
        val next = ((k % 12) + 12) % 12   // 夹进 0~11（负数/超界也安全）
        if (next == project.key) {
            statusMessage = "已经是 ${tuner.model.keyName(next)} 调"
            return
        }
        project.key = next   // 可观察：改完简谱换算/钢琴窗显示立刻全变
        statusMessage = "调性 → ${tuner.model.keyName(next)} 调（简谱 1 = 主音上的 do）"
        markEdited()   // 钢琴窗的显示跟着变 → 通知重画
        piano.invalidate()   // 钢琴要响的内容变了 → 标记钢琴轨失效（后台自动重渲）
    }

    // ============================================
    // 【整体八度偏移】用户需求（2026-09-25）："加个整体八度偏移"
    //
    // 【是什么】把**所有已填简谱的字帧**的八度点一起 +1/-1 —— 谱面自动填的八度整体
    // 错了一档（比如谱图主频在泛音上、或官方谱面的 scale 基准不同）时，一个键就把
    // 整谱搬上/搬下一个八度，比一个个 ↑/↓ 快得多。
    //
    // 【为什么不改工程调性（project.key）】改调性 = 简谱数字按主音重算（首调），音程
    // 关系不变；整体八度偏移 = 所有字的**八度点**同时加/减 —— 数字不变、每个音整体
    // 上/下移一个八度。两者互补：调错了用调性、整体高/低了一个八度用这个。
    //
    // 【边界】每个字帧的八度点各自夹在 ±JIANPU_OCTAVE_MAX（±2）：已经 +2 的字不再加
    // （防越界），其余正常移动 —— 状态栏报出实际改了多少个、有几个到顶没动。
    // 【没填简谱的字帧跳过】八度点依附于简谱数字（没有数字的点没有意义）。
    // ============================================
    fun transposeAllOctaves(delta: Int) {
        if (delta !in -1..1) return          // 一次只走一个八度（界面只送 ±1）
        var moved = 0
        var atLimit = 0
        for (ch in project.chars) {
            if (!ch.isPlaced) continue
            if (ch.jianpu == JIANPU_EMPTY || ch.jianpu == JIANPU_REST) continue   // 没数字/休止符：没有八度点可移
            val next = (ch.jianpuOctave + delta).coerceIn(-JIANPU_OCTAVE_MAX, JIANPU_OCTAVE_MAX)
            if (next == ch.jianpuOctave) { atLimit++; continue }                  // 这个字已到 ±2 顶
            ch.jianpuOctave = next
            moved++
        }
        markEdited()
        piano.invalidate()
        val dir = if (delta > 0) "+" else "-"
        statusMessage = when {
            moved == 0 -> "没有可移动的字帧（都没填简谱，或全部已到八度点上限 ±$JIANPU_OCTAVE_MAX）"
            atLimit > 0 -> "整体八度$dir${1}：已移 $moved 个字帧（$atLimit 个已到上限 ±$JIANPU_OCTAVE_MAX 没动）· 请核对"
            else -> "整体八度$dir${1}：已移 $moved 个字帧 · 请核对"
        }
    }
}
