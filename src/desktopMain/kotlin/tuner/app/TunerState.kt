// 单一数据源：界面只从这里读状态、只调这里的命令改状态；状态变了界面自动重画（声明式），界面自己不存数据。
package tuner.app

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import love.yinlin.coroutines.Coroutines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.coroutines.EmptyCoroutineContext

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
import tuner.lyrics.RachelPackager
import tuner.lyrics.RachelSlots
import tuner.model.CharFrame
import tuner.model.JIANPU_EMPTY
import tuner.model.JIANPU_OCTAVE_MAX
import tuner.model.JIANPU_REST
import tuner.model.PitchKeyframe
import tuner.model.Timeline
import tuner.model.TunerFile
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

class TunerState {

    var audio by mutableStateOf<LoadedAudio?>(null)
        private set
    // 伴奏轨（MOD 加载时留着）："纯人声 = 原曲 − 伴奏"要两条轨都在才能算
    var accompAudio by mutableStateOf<LoadedAudio?>(null)
        private set
    var peaks by mutableStateOf<WaveformPeaks?>(null)
        private set
    var player by mutableStateOf<AudioPlayer?>(null)
        private set

    // 空工程也要有统一的采样率基准：还没载入音频时的时间换算也得一致
    var project by mutableStateOf(TunerProject(sampleRate = Constants.DEFAULT_SAMPLE_RATE, totalFrames = 0L))
        private set

    // 视窗：所有轨道共用（播放线跨轨对齐的关键）
    var timeline = Timeline(totalFrames = 0L)
        private set

    var isPlaying by mutableStateOf(false)
        private set

    // @JvmName 加在 setter 上（委托属性本体不适用），避开和 fun setSpeed(F) 的 JVM 签名冲突
    var speed by mutableStateOf(1.0f)
        @JvmName("setSpeedProperty") private set

    var octave by mutableStateOf(4)
        @JvmName("setOctaveProperty") private set

    var lyricsText by mutableStateOf("")

    // internal set：内部协作者（PianoBaker）也要写状态栏；对外仍只读
    var statusMessage by mutableStateOf("请打开音频文件（FLAC/WAV）")
        internal set

    var isLoading by mutableStateOf(false)

    // 载入代次：打开音频/工程都是"后台解码 → 回主线程装状态"，两次打开挨着发起时先回来的可能是旧那次
    // （现象：明明选了 B，界面上是 A）。每次载入自增一次，回主线程时对不上就当过期结果丢掉。
    private var loadToken = 0

    // 悬停注释：鼠标停在界面控件上时，状态栏左下角显示它是干什么的（移开即恢复状态消息）
    var hoverHint by mutableStateOf<String?>(null)

    // .rachel 三件套：mediaSourceDir = 只读的 MOD 来源（我们从不往里写）；mediaFiles = 打开 .rachel 时
    // 媒体槽位落成的临时文件（重写时按需读）；currentArchive = 当前保存目标（null = 还没导出过）。
    // setter 用 internal 而不是 private：自动保存必须先有保存目标才动作，测试得能设这个目标（同模块可见）。
    var currentArchive by mutableStateOf<File?>(null)
        internal set

    // 自动保存：默认关（用户要求）；开了之后"最后一次编辑 2 秒没再动"自动存一次。
    // 去抖的原因：打轴时一秒能改十几次，每次都重写 120MB 的归档太浪费。
    var autoSave by mutableStateOf(false)
        @JvmName("autoSaveProperty") private set
    private var autoSaveTimer: java.util.Timer? = null

    fun setAutoSave(v: Boolean) {
        autoSave = v
        if (!v) autoSaveTimer?.cancel()
        // 打开开关但还没有工程文件时，自动保存按设计什么也不做 —— 必须在打开的那一刻说清前提，
        // 否则用户以为它坏了。
        statusMessage = when {
            !v -> "自动保存：关"
            currentArchive == null -> "自动保存：开 —— 但还没有工程文件：先在菜单「文件 → 导出为 .rachel…」导一次，之后编辑才会自动保存"
            else -> "自动保存：开（最后一次编辑 2 秒后自动 ⌘S）"
        }
    }

    /** 编辑后调度一次自动保存（只在有工程文件时） */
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
    var archiveDirty by mutableStateOf(false)
        private set
    var songId by mutableStateOf<String?>(null)
        private set
    var songName by mutableStateOf<String?>(null)
        private set
    // 对话框回调由界面层（TunerScreen）登记进来：键盘/菜单不依赖 Swing，测试里能换成假回调。
    // null = 界面还没挂上（菜单只有在界面起来后才装）。
    var showHelp by mutableStateOf(false)
        private set

    fun toggleHelp() {
        showHelp = !showHelp
        if (showHelp) statusMessage = "使用帮助（F1 或 Esc 关闭）"
    }

    var exportDialog: (() -> Unit)? = null
    var openAudioDialog: (() -> Unit)? = null
    var openRachelDialog: (() -> Unit)? = null
    var openModDialog: (() -> Unit)? = null
    var importLyricsDialog: (() -> Unit)? = null
    var exportWavDialog: (() -> Unit)? = null
    private var mediaSourceDir: File? = null
    private var mediaFiles: Map<String, File> = emptyMap()

    val noteSynth = NoteSynth()

    // 两条独立的线：audioVolume/audioMuted = 字帧/伴奏（缩放采样值）；pianoVolume/pianoMuted = 钢琴试听
    // （NoteSynth CC7）。都刻意避开系统混音器的 MASTER_GAIN —— 它在三平台支持参差不齐（有的直接抛异常）。
    var audioVolume by mutableStateOf(1.0f)
        @JvmName("audioVolumeProperty") private set
    var audioMuted by mutableStateOf(false)
        @JvmName("audioMutedProperty") private set
    var pianoVolume by mutableStateOf(1.0f)
        @JvmName("pianoVolumeProperty") private set
    var pianoMuted by mutableStateOf(false)
        @JvmName("pianoMutedProperty") private set
    // M/S 的语义（Mute 优先、Solo 非独占）是纯函数，规则在 app/Mixer.kt；这里只存两个开关。
    var pianoSolo by mutableStateOf(false)
        @JvmName("pianoSoloProperty") private set
    var audioSolo by mutableStateOf(false)
        @JvmName("audioSoloProperty") private set

    fun setAudioVolume(v: Float) {
        audioVolume = if (v.isNaN() || v.isInfinite()) audioVolume else v.coerceIn(0f, 1f)
        player?.setVolume(audioVolume)
        statusMessage = "伴奏音量 → ${"%d%%".format((audioVolume * 100).toInt())}${if (audioMuted) "（已静音）" else ""}"
    }

    // M/S 的唯一应用点：把开关组合推给引擎（规则在 Mixer.kt），免得两个按钮各管各的、组合起来行为不对。
    private fun applyMixer() {
        val midiOn = Mixer.isAudible(MixLine.PIANO, pianoMuted, pianoSolo, audioMuted, audioSolo)
        val audioOn = Mixer.isAudible(MixLine.AUDIO, pianoMuted, pianoSolo, audioMuted, audioSolo)
        noteSynth.setMuted(!midiOn)
        player?.setPianoMuted(!midiOn)
        player?.setMuted(!audioOn)       // 伴奏/字帧（照常写零数据，节拍不乱）
    }

    fun isLineAudible(line: MixLine): Boolean =
        Mixer.isAudible(line, pianoMuted, pianoSolo, audioMuted, audioSolo)

    val soloActive: Boolean get() = Mixer.soloActive(pianoSolo, audioSolo)

    // 静音照常写零数据（节拍不乱）
    fun setAudioMuted(m: Boolean) {
        audioMuted = m
        applyMixer()
        statusMessage = if (m) "伴奏 M 已按下（字帧/伴奏不出声，播放/打轴照常）" else "伴奏 M 已抬起"
    }

    fun setAudioSolo(v: Boolean) {
        audioSolo = v
        applyMixer()
        statusMessage = if (v) "伴奏 S 已按下（只听到伴奏；再点一次取消）" else "伴奏 S 已抬起"
    }

    fun setPianoVolume(v: Float) {
        pianoVolume = if (v.isNaN() || v.isInfinite()) pianoVolume else v.coerceIn(0f, 1f)
        noteSynth.setVolume(pianoVolume)
        player?.setPianoVolume(pianoVolume)
        statusMessage = "钢琴音量 → ${"%d%%".format((pianoVolume * 100).toInt())}${if (pianoMuted) "（已静音）" else ""}"
    }

    fun setPianoMuted(m: Boolean) {
        pianoMuted = m
        applyMixer()
        statusMessage = if (m) "钢琴 M 已按下（试听/播放的琴声不响）" else "钢琴 M 已抬起"
    }

    fun setPianoSolo(v: Boolean) {
        pianoSolo = v
        applyMixer()
        statusMessage = if (v) "钢琴 S 已按下（只听到琴声；再点一次取消）" else "钢琴 S 已抬起"
    }

    // audioMode = 当前听哪条轨，也是谱图用哪条轨算的依据："mix" 原曲 / "vocal" 纯人声 / "accomp" 纯伴奏。
    // 谱图跟着走是因为人声轨最干净（伴奏的鼓点/和声全消掉），阈值不用卡 80% 也能看清旋律。
    var audioMode by mutableStateOf("mix")
        @JvmName("audioModeProperty") private set
    var vocalAudio by mutableStateOf<LoadedAudio?>(null)
        private set
    var vocalExtracting by mutableStateOf(false)
        private set

    // 各模式各存一份波形峰值：以前切到人声/伴奏时播放器与谱图换轨了、波形还是原曲（耳朵听人声、
    // 眼睛看原曲，精校对不上）。峰值本来都建好了，只是没存进状态；现在播放、谱图、波形永远同一条轨。
    private var mixPeaks: WaveformPeaks? = null
    private var accompPeaks: WaveformPeaks? = null
    private var vocalPeaks: WaveformPeaks? = null

    fun setAudioMode(mode: String) {
        if (mode == audioMode) return
        if (mode == "vocal" && vocalAudio == null) {
            makeVocalIsolate()
            return
        }
        audioMode = mode
        applyAudioMode()
        statusMessage = when (mode) {
            "vocal" -> "切换到纯人声（原曲 − 伴奏）· 谱图用纯人声算，阈值不用卡高"
            "accomp" -> "切换到纯伴奏（听清伴奏对时间）"
            else -> "切换到原曲"
        }
    }

    /** 按当前 audioMode 换音频源（不重建工程） */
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
        player?.seek(pos.coerceAtMost(target.frames - 1).coerceAtLeast(0L))
        position = pos
        if (wasPlaying) player?.play(pos)
        peaks = when (audioMode) {
            "vocal" -> vocalPeaks
            "accomp" -> accompPeaks
            else -> mixPeaks
        }
        piano.invalidate()   // 烘焙轨的混音源变了 → 重渲
    }

    // 原曲 − 伴奏（VocalIsolator，采样对齐 + 增益匹配），后台算；两条轨都要在（手动打开的单文件没有伴奏）。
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
                    val vPeaks = WaveformPeaks.build(result.pcm, result.channels)
                    val vocal = LoadedAudio(
                        file = song.file,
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
                        vocalPeaks = vPeaks
                        audioMode = "vocal"
                        // ★ 状态栏先说成功，再做可能失败的后续：applyAudioMode/startSpectrogramBuild 中途
                        // 抛异常的话，排在后面的 statusMessage 根本不执行 → 状态栏永远停在"正在提取…"（实测）。
                        statusMessage = "已提取纯人声（对齐偏移 ${result.offsetFrames} 帧、增益 ${"%.2f".format(result.gain)}）· " +
                            "谱图已切换为纯人声 · 播放/试听听到的是人声轨"
                        runCatching {
                            applyAudioMode()
                            startSpectrogramBuild(vocal)
                        }.onFailure { e ->
                            statusMessage = "人声已提取，但切换/重算谱图失败：${e.message}"
                        }
                        // ★ 完成信号放最后：vocalExtracting=false 是外部（状态栏/测试）判断"提取完成"的
                        // 唯一信号；放早了观察者会看到"已完成"但波形还没换（实测抓住过这个竞态）。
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

    // 音量/静音的初值同步给合成器（它可能打不开，忽略即可）
    init {
        runCatching {
            noteSynth.setVolume(pianoVolume)
            noteSynth.setMuted(pianoMuted)
        }
    }

    // 重画计数器 editRevision：工程数据本身全是 Compose 快照状态（第一道保险），但绘制层用
    // drawWithCache —— "绘制期读到的状态变了要不要重算缓存"在不同 Compose 版本上不一致（实测：暂停时
    // 滚轮平移视窗，值变了画面纹丝不动）。所以每次编辑 +1，界面拿它当 key，代价只是重建一个画布。
    var editRevision by mutableStateOf(0)
        private set

    // 所有改工程数据的命令末尾都要调它
    // 打开音频 / 打开 .rachel 装工程都走这里（一处定义，避免两处漂移）。初始视窗约 30 秒一屏：
    // 整曲一屏就没东西可平移，字帧也只有 2px 宽、字形看不清。
    private fun rebuildTimeline(totalFrames: Long, sampleRate: Int) {
        timeline = Timeline(
            totalFrames = totalFrames,
            framesPerPixel = (sampleRate.toDouble() * Constants.INITIAL_VIEW_SECONDS) / Constants.INITIAL_TRACK_WIDTH,
            minFramesPerPixel = 1.0,
        )
    }

    private fun markEdited() {
        // 改了工程内容 → 与当前 .rachel 不一致（界面显示"未保存"）；currentArchive == null 表示还没导出过。
        archiveDirty = true
        if (autoSave && currentArchive != null) scheduleAutoSave()
        bumpRender()
        // TUNER_DEBUG_DUMP=1 时把真实数据打到控制台：界面 chip 是渲染出来的样子，排查时不能当数据源。
        if (debugDump) {
            println("[dump] rev=$editRevision 已打轴=" + project.placedCount + " " +
                project.chars.filter { it.isPlaced }
                    .mapIndexed { i, it -> "$i:${project.lyricTextAt(i)}@${it.startFrame}~${it.endFrame}" }
                    .joinToString(" "))
        }
    }

    // 只让绘制层重算，不算"改了工程数据"：纯选中、切显示层用它 —— 不该把工程标成"未保存"、更不该触发自动保存。
    private fun bumpRender() { editRevision++ }

    private val debugDump: Boolean = System.getenv("TUNER_DEBUG_DUMP") != null

    fun openAudio(path: String) {
        val token = ++loadToken
        isLoading = true
        // 阶段日志：偶发卡住时（实测整套测试出现过）看控制台就知道卡在哪一步。
        println("[openAudio] ① 开始载入 ${File(path).name}")
        statusMessage = "正在解码 ${File(path).name}…"   // 状态栏先显示正在解码的文件名（File.name 三平台都对，别手劈 "/" —— Windows 是 "\"）
        CoroutineScope(EmptyCoroutineContext).launch {
            Coroutines.io {
            println("[openAudio] ② IO 线程开始解码")
            try {
                val loaded = loadAudio(java.io.File(path))
                println("[openAudio] ③ 解码完成：${loaded.frames} 帧")
                val peakPyramid = WaveformPeaks.build(loaded.pcm, loaded.format.channels)
                println("[openAudio] ④ 峰值金字塔完成")
                val loadedSampleRate = loaded.format.sampleRate.toInt()
                // Compose 状态统一回主线程改（最稳）
                Coroutines.main {
                    if (token != loadToken) return@main   // 已被后一次载入顶掉：过期结果不许覆盖新状态
                    installAudio(loaded, peakPyramid)
                    // 把打开的音频记为媒体来源，否则从普通音频文件建的工程导出时不带音频槽位
                    // （实测撞到过：导出的 .rachel 再打开报"这里没有音频"）。记 File 引用，不读进内存。
                    mediaSourceDir = null
                    mediaFiles = mapOf(RachelSlots.AUDIO to File(path))
                    currentArchive = null
                    songId = File(path).nameWithoutExtension
                    songName = null
                }
            } catch (e: AudioLoadException) {
                Coroutines.main {
                    if (token != loadToken) return@main
                    isLoading = false
                    statusMessage = "载入失败：${e.message}"
                }
            } catch (e: Exception) {
                Coroutines.main {
                    if (token != loadToken) return@main
                    isLoading = false
                    statusMessage = "载入失败：${e.message}"
                }
            }
            }
        }
    }   // ← openAudio 结束

    // 加载 MOD 文件夹（槽位语义见 ModLoader.kt）：① accompaniment → 解码装状态 ② lyrics（LRC）→ 行级时间
    // ③ rhyme（琴韵谱面）→ 逐字时间 + 简谱，直接预加载成字帧（用户原话"直接预加载上去"，不用再点捕捉字头）
    // ④ config → 歌名/副歌时间。谱面必须在音频之后应用：字帧时间要按工程采样率换算、按总帧数夹取。
    // 打开 .rachel：媒体从归档解出来走"打开音频"同一条路，再用文件里的工程数据替换那份空工程
    // （字帧/简谱/关键帧/调性/歌词全部还原）。
    fun openRachel(path: String) {
        val token = ++loadToken
        val file = File(path)
        isLoading = true
        statusMessage = "正在打开 ${file.name}…"
        CoroutineScope(EmptyCoroutineContext).launch {
            Coroutines.io {
                try {
                    val tempDir = File(System.getProperty("java.io.tmpdir"), "lyrics-tuner-open")
                    val opened = RachelPackager.open(file, tempDir)
                    val audioFile = opened.mediaFiles[RachelSlots.AUDIO]
                        ?: opened.mediaFiles[RachelSlots.ACCOMPANIMENT]
                        ?: throw tuner.audio.AudioLoadException("这个 .rachel 里没有音频（audio/accompaniment 槽位都缺）")
                    val loaded = tuner.audio.loadAudio(audioFile)
                    val pyramid = WaveformPeaks.build(loaded.pcm, loaded.format.channels)
                    Coroutines.main {
                        if (token != loadToken) return@main
                        installAudio(loaded, pyramid)
                        // 再用文件里的工程数据替换（顺序不能反：installAudio 会重建一份空工程）
                        installProject(TunerFile.toProject(opened.tuner), opened.tuner)
                        mediaSourceDir = null
                        mediaFiles = opened.mediaFiles
                        currentArchive = file
                        songId = opened.tuner.songId
                        songName = opened.tuner.songName
                        archiveDirty = false
                        val slots = opened.mediaFiles.keys.joinToString("/")
                        statusMessage = "已打开 ${file.name} · ${loaded.frames / project.sampleRate} 秒 · " +
                            "${project.chars.size} 个字帧 · 调性 ${project.key} · 槽位 $slots"
                        isLoading = false
                    }
                } catch (e: Exception) {
                    Coroutines.main {
                        if (token != loadToken) return@main
                        isLoading = false
                        statusMessage = "打开 .rachel 失败：${e.message}"
                    }
                }
            }
        }
    }

    // 把一份工程数据装进状态（打开 .rachel 用）：project 整份替换、视窗按总帧数重建；
    // 顺手恢复设置项（钢琴窗八度、谱图阈值）—— 它们是"希望下次打开还在"的编辑口径。
    private fun installProject(p: TunerProject, dto: TunerFileDto) {
        project = p
        rebuildTimeline(p.totalFrames, p.sampleRate)
        octave = dto.settings.octave.coerceIn(0, 9)
        spectrogramThreshold = dto.settings.displayThreshold.coerceIn(0f, 1f)
        markEdited()
        piano.invalidate()
    }

    // 导出为 .rachel：第一次必须走这一步（MOD 目录只读，不能往里写）。媒体槽位按来源读（MOD 目录 /
    // 已打开的 .rachel）；成功后 currentArchive 指向它 —— 之后 ⌘S 都是重写这个文件。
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
            // 归档 info 写规范形状（官方 ModInfo 当前只有 author），ylcs 那边解析才不出岔子
            val archiveInfo = """{"author":"无名"}"""
            // 覆盖前先备份上一版（滚动两代，见 app/Backup.kt）；失败不拦保存，只在状态栏说一句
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

    // 写回当前 .rachel。没有当前文件时只提示、绝不往 MOD 目录里写（用户明确：MOD 只能导入）。
    fun saveRachel(): Boolean {
        val target = currentArchive
        if (target == null) {
            statusMessage = "还没有工程文件：先从 MOD 导入，再「导出为 .rachel」，之后就能 ⌘/Ctrl+S 保存"
            return false
        }
        return exportAsRachel(target)
    }

    fun openMod(dirPath: String) {
        val token = ++loadToken
        val dir = File(dirPath)
        isLoading = true
        statusMessage = "正在加载 MOD ${dir.name}…"
        CoroutineScope(EmptyCoroutineContext).launch {
            Coroutines.io {
                try {
                    val mod = tuner.lyrics.ModLoader.load(dir)
                    // ② 解码原曲：audio.rachelres → base.rachel 归档里解出 → accompaniment.rachelres 退回（约 300ms）
                    val loaded = when {
                        mod.audioFile != null -> loadAudio(mod.audioFile)
                        mod.audioBytes != null -> {
                            // 归档里的原曲字节要先落成临时文件：loadAudio 走 AudioSystem 的 SPI（按文件头
                            // 认格式），需要一个真实文件。放系统临时目录，不碰 MOD 目录本身。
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
                    // ②·五 伴奏轨也解码（"纯人声 = 原曲 − 伴奏"要两条轨都在）。★ 解码失败不拦整个 MOD
                    // 加载：伴奏缺了只影响纯人声/纯伴奏。jflac 对"连续解码不同采样率的流"有死循环 bug
                    // （实测 1252：44.1kHz 伴奏 → 48kHz 原曲会卡死，已加看门狗兜底），解不出就降级并说明。
                    val accompLoaded = mod.accompFile?.let {
                        runCatching { loadAudio(it) }.getOrNull()
                    }
                    val accompPyramid = accompLoaded?.let { WaveformPeaks.build(it.pcm, it.format.channels) }
                    val accompFailed = mod.accompFile != null && accompLoaded == null
                    val lrcText = mod.lyricsFile?.let { tuner.io.TextFiles.readAuto(it) }
                    val imported = lrcText?.let {
                        runCatching { tuner.lyrics.LrcLyricsParser.parse(it) }.getOrNull()
                    }
                    val rhymeImported = mod.rhymeFile?.let {
                        runCatching { tuner.lyrics.RhymeLyricsParser.parse(tuner.io.TextFiles.readAuto(it)) }.getOrNull()
                    }
                    Coroutines.main {
                        if (token != loadToken) return@main
                        installAudio(loaded, peakPyramid)
                        if (accompLoaded != null && accompPyramid != null) {
                            accompAudio = accompLoaded
                            accompPeaks = accompPyramid
                        } else {
                            accompAudio = null
                            accompPeaks = null
                        }
                        if (imported != null) {
                            applyLyrics(imported.text)
                            val offsetFrames = Constants.msToFrames(imported.offsetMs, project.sampleRate)
                            lyricLineStarts = imported.lineStartsMs.map {
                                (Constants.msToFrames(it, project.sampleRate) - offsetFrames).coerceAtLeast(0L)
                            }
                        }
                        if (rhymeImported != null) {
                            applyImportedLyrics(rhymeImported)
                        } else if (imported != null) {
                            statusMessage = "已加载 MOD（${imported.source}）：LRC 只有行级时间，" +
                                "点「捕捉字头」可按行时间逐句铺稿"
                        }
                        val meta = buildString {
                            if (!mod.name.isNullOrEmpty()) append("《${mod.name}》")
                            if (!mod.singer.isNullOrEmpty()) append(" · ${mod.singer}")
                            if (mod.chorusMs.isNotEmpty()) append(" · 副歌 ${mod.chorusMs.size} 段")
                            if (mod.audioFromArchive) append(" · 音频从 base.rachel 解出")
                            else if (mod.audioFile?.nameWithoutExtension == "accompaniment") append(" · 音频为伴奏（MOD 里没有原曲）")
                            if (accompFailed) append(" · ⚠ 伴奏轨解码失败（纯人声/纯伴奏不可用），主功能不受影响")
                        }
                        // 记下只读来源：MOD 目录只导入、从不写入；此刻还没有工程文件（未导出）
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
                        if (token != loadToken) return@main
                        isLoading = false
                        statusMessage = "MOD 加载失败：${e.message}"
                    }
                }
            }
        }
    }

    // 装入已解码的音频（⚠️ 必须在主线程调：会改 Compose 状态、还会开音频输出线）。
    // 单独抽出来是为了让"解码"（后台、慢）与"装状态"（主线程）分开，测试也能只解码一次反复装状态。
    fun installAudio(loaded: LoadedAudio, peakPyramid: WaveformPeaks) {
        val sr = loaded.format.sampleRate.toInt()
        val discarded = project.chars.size
        player?.close()
        audio = loaded
        peaks = peakPyramid
        mixPeaks = peakPyramid
        // 换音频 = 纯人声与伴奏模式作废（纯人声是"这条音频 − 伴奏"算出来的），听歌模式回原曲；伴奏轨也清空
        vocalAudio = null
        vocalPeaks = null
        accompPeaks = null
        audioMode = "mix"
        player = AudioPlayer(loaded)
        // 新播放器必须继承当前的音量/静音：这个设置跟着会话走、不跟着音频走（不然换一次音频就全丢）。
        player?.setVolume(audioVolume)
        player?.setMuted(audioMuted)
        project = TunerProject(sr, loaded.frames)
        rebuildTimeline(loaded.frames, sr)
        isPlaying = false
        markEdited()
        piano.invalidate()
        startSpectrogramBuild(loaded)
        println("[openAudio] ⑤ 装状态完成：${loaded.file.name} · ${player?.lineInfo}")
        // 成功路径也必须关掉 isLoading（这里漏过 → 状态栏永远拖着"处理中"的尾巴）
        isLoading = false
        statusMessage = "已载入 ${loaded.file.name} · " +
            "$sr Hz · ${loaded.format.channels} 声道 · " +
            formatTime(loaded.frames, sr) +

            (if (discarded > 0) " · 已清空平台上的 $discarded 个字帧（换音频=重新打轴）" else "") +

            if (player?.silentMode == true) " · 静音时钟（本机无音频设备）" else ""
    }

    // 旋律谱图：FFT 放后台算（3 分钟音频约 0.5~1 秒），算完只是换一个 FloatArray 引用，播放时零开销。
    // 用 token 而不是比较对象：换音频时旧任务可能还在跑，算完会把"上一首歌的谱图"装上来。
    var spectrogram by mutableStateOf<Spectrogram?>(null)
        private set
    var showSpectrogram by mutableStateOf(true)
        private set

    // 钢琴窗/八度点允许的音高范围：有谱图就用谱图覆盖的频段（100~2000Hz ≈ G2~C7），谱图没算好时退回
    // Constants.DEFAULT_PITCH_RANGE —— "钢琴窗滚动夹取"与"八度点校验"共用这个唯一口径。
    val visiblePitchRange: IntRange
        get() = spectrogram?.pitchRange ?: Constants.DEFAULT_PITCH_RANGE
    // 显示阈值（用户要求可调）：只决定"哪些格子画出来"，改它只重建位图（几十毫秒）、不用重算 FFT，
    // 所以拖动时能实时看到效果。@JvmName 加在 setter 上，避开与 fun setSpectrogramThreshold 的签名冲突。
    var spectrogramThreshold by mutableStateOf(Spectrogram.DEFAULT_DISPLAY_THRESHOLD)
        @JvmName("spectrogramThresholdProperty")
        private set
    private var spectrogramToken = 0
    var spectrogramLoading by mutableStateOf(false)
        private set

    // 逐句时间参考（LRC 的行级时间，换算成采样帧）：「捕捉字头」有它就走逐句铺稿（每句槽数 = 该句音槽数，
    // 铺在 [这行起点, 下一行起点) 里）。空列表 = 没有 LRC 参考，走纯起音路径。
    var lyricLineStarts by mutableStateOf(emptyList<Long>())
        private set

    fun toggleSpectrogram() {
        showSpectrogram = !showSpectrogram
        statusMessage = if (showSpectrogram) "已显示旋律谱图（钢琴窗衬底）" else "已隐藏旋律谱图"
        bumpRender()   // 显示/隐藏只是视图开关：settings 里没有它、不进 .rachel → 不能标"未保存"、更不能触发自动保存
    }

    // 滑块拖动时高频调用 → 这里只夹取 + 赋值，不打印日志、不干重活；位图重建由 PianoRollView 的
    // LaunchedEffect(spectrogram, threshold) 自动触发（后台线程）。
    fun setSpectrogramThreshold(v: Float) {
        if (v.isNaN() || v.isInfinite()) return
        val next = v.coerceIn(Spectrogram.MIN_DISPLAY_THRESHOLD, Spectrogram.MAX_DISPLAY_THRESHOLD)
        if (next == spectrogramThreshold) return
        spectrogramThreshold = next
    }

    // 自动捕捉字头：已有字帧 → 吸附对齐（±250ms 内最近的起音）；字帧不够 → 按起音铺初稿。
    // 自动结果只是初稿，状态栏一律写明"请核对"。
    fun autoCaptureCharStarts() {
        val a = audio ?: run { statusMessage = "先打开音频，再自动捕捉字头"; return }
        val spec = spectrogram ?: run {
            statusMessage = if (spectrogramLoading) "谱图还在分析（几十~几百毫秒），稍等一下再点"
                            else "音频太短，做不了谱图分析，只能手动打轴"
            return
        }
        // 门限起点 = 当前谱图阈值（默认 80%，用户要求）；检出的起音不够铺满字就一档档往下让
        // （80→65→50→35→20→12）—— 真实歌曲的人声不一定达到全曲峰值的 80%，门限太严只会铺出零星几个字帧。
        // 还有"早期起音"判据：80% 下起音可能全堆在副歌（用户报障"第一个字帧生成到了一分钟后"），
        // 所以第一个起音要落在 earlyLimit（全曲前 25%，且不早于 30 秒）内才停手。
        val slots = maxOf(project.totalNoteSlots, project.lyricCount, 1)
        val earlyLimit = maxOf(Constants.msToFrames(30_000L, project.sampleRate), project.totalFrames / 4)
        var floor = spectrogramThreshold
        var onsets = OnsetDetector.detect(spec, project.sampleRate, energyFloor = floor)
        val ladder = listOf(0.65f, 0.50f, 0.35f, 0.20f, 0.12f).filter { it < floor }
        for (f in ladder) {
            val enough = onsets.size >= slots
            val earlyOk = onsets.frames.isNotEmpty() && onsets.frames.first() <= earlyLimit
            if (enough && earlyOk) break
            val retry = OnsetDetector.detect(spec, project.sampleRate, energyFloor = f)
            if (retry.isEmpty()) continue
            // 换更好的：数量更多，或第一个起音更早（第一段主歌浮出来了）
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
        // 播放条是用户最明确的"人声从这里开始"提示：落在前半首（1 秒 ~ 55%）时只取它（往前留 500ms 容差）
        // 之后的起音 —— 直接解决"我点的是 20 秒，字帧却铺到一分钟后"。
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
        // 自动跳过前奏（见 AutoTune ①·六）：★ 不能用旧的"从前往后找连续点"—— 慢歌第一段主歌的起音
        // 间隔可能 >4 秒，会被旧判据直接跳过（用户报障"第一个字帧生成到了一分钟后"就是这个原因）。
        var trimmed = AutoTune.trimToVocalStart(onsets, project.sampleRate)
        // 保险：截得只剩不到一半槽数 → 跳前奏跳过头了，干脆用全部起音
        if (trimmed.size < slots / 2) trimmed = onsets
        val skipped = onsets.size - trimmed.size

        // 点「捕捉字头」= 给我一版能用的字帧：字帧数明显不够（少于歌词需要的槽数）就铺稿（覆盖半成品），
        // 已经够数就只做吸附对齐（不动数量，只把位置修准）。
        val incomplete = project.chars.size < slots
        if (incomplete) {
            // ---------- 模式 1：铺初稿 ----------
            val defaultLen = Constants.msToFrames(Constants.DEFAULT_CHAR_MS, project.sampleRate)
            // 逐句铺稿（有 LRC 行时间参考时优先）：每句槽数 = 该句音槽数，句区间 = [这行起点, 下一行起点)；
            // 句内等距铺 + 吸附最近起音（LRC 是大概、起音才是准确字头）。行数对不上就退回纯起音路径。
            val slotsPerLine = lyricsText.split('\n').filter { it.isNotBlank() }
                .map { line -> parseLyrics(line).sumOf { it.noteSlots.coerceAtLeast(1) } }
            val linePath = lyricLineStarts.isNotEmpty() && lyricLineStarts.size == slotsPerLine.size
            val ranges = if (linePath) {
                AutoTune.distributeByLines(
                    lyricLineStarts, slotsPerLine, onsets, project.totalFrames,
                    defaultLineFrames = Constants.msToFrames(4_000L, project.sampleRate),
                ).takeIf { it.isNotEmpty() }
            } else {
                // 按段分配名额（见 AutoTune ①）：拿整首当一段等宽划格会让间奏也分到名额、后半段被摊薄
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
                pushUndo("自动捕捉字头")
                project.chars.clear()
                for (r in ranges) {
                    project.chars.add(CharFrame(r.first, r.last))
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
            // ★ 新结果比现有的还少就不动它：绝不静默毁掉用户已经打好的轴
            if (project.chars.size > 0 && ranges.size < project.chars.size) {
                statusMessage = "起音只够铺 ${ranges.size} 个（阈值一路降到 ${"%.0f".format(floor * 100)}%），" +
                    "比现有的 ${project.chars.size} 个还少 —— 已取消，避免毁掉你已经打好的轴。" +
                    "可以把谱图阈值调低一点再试，或手动补"
                return
            }
            pushUndo("自动捕捉字头")
            project.chars.clear()
            for (r in ranges) {
                project.chars.add(CharFrame(r.first, r.last))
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
            val window = Constants.msToFrames(250L, project.sampleRate)
            val msOf = { f: Long -> f * 1000 / project.sampleRate }
            // 先收集"真会动的"，一个都没有就什么都不做（不占撤销格、不标脏）
            val moves = ArrayList<Pair<Int, Long>>()
            var sumShift = 0L
            var maxShift = 0L
            for (i in project.chars.indices) {
                val ch = project.chars[i]
                if (!ch.isPlaced) continue
                val target = onsets.nearest(ch.startFrame, window) ?: continue
                val delta = target - ch.startFrame
                if (delta != 0L) {
                    moves.add(i to target)
                    val d = kotlin.math.abs(delta)
                    sumShift += d
                    if (d > maxShift) maxShift = d
                }
            }
            if (moves.isEmpty()) {
                statusMessage = "所有字帧都已经在最近的起音上了（±250ms 内没有更合适的），共检出 ${onsets.size} 个起音"
                return
            }
            pushUndo("自动捕捉字头")
            for ((i, t) in moves) moveChar(i, t)
            statusMessage = "已把 ${moves.size} 个字帧吸附到最近的起音（平均移动 ${msOf(sumShift / moves.size)}ms，最大 ${msOf(maxShift)}ms）· 请核对"
        }
    }

    // 按谱图自动填音高 + 识别一字多音：每个字帧区间提取"主导音高段"，段数 = 这个字唱几个音
    // （1 段 → 填简谱 + 八度点；≥2 段 → 拆成多个字帧并补 (段数-1) 个 '-'；0 段 → 保留原帧、不填简谱）。
    // 【为什么必须同时改歌词文本】槽数必须等于"音符槽总数"，连字符就是"这个字多占一个槽"的语义
    // （parseLyrics 会给前一个字 +1 槽）—— 不补 '-' 字与槽立刻错位。
    fun autoFillPitchFromSpectrogram() {
        val spec = spectrogram ?: run {
            statusMessage = "谱图还没算好，稍等一下再点「自动填谱」"
            return
        }
        if (project.chars.isEmpty()) {
            statusMessage = "还没有字帧：先打轴（或点「捕捉字头」自动铺一版），再自动填谱"
            return
        }
        val sr = project.sampleRate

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

        val src = lyricsText
        val sb = StringBuilder(src.length + multiCount * 2)
        var wordIndex = 0
        for (c in src) {
            if (c == '\n' || c == '\r' || c.isWhitespace()) { sb.append(c); continue }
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

        pushUndo("自动填谱")   // 已确认有音高可填（filledCount>0），到这里才压历史
        rebuildLyricChars(newText)   // 上面已压过"自动填谱"一步：这里只灌文本，别再压第二步
        val rebuilt = ArrayList<CharFrame>(project.chars.size)
        for ((i, segs) in segsPerChar.withIndex()) {
            if (segs.isEmpty()) {
                project.chars.getOrNull(i)?.let { rebuilt.add(it) }
                continue
            }
            for (seg in segs) {
                val (jianpu, octave) = AutoTune.midiToJianpu(seg.pitch, project.key)
                val ch = CharFrame(startFrame = seg.startFrame, endFrame = seg.endFrame)
                ch.jianpu = jianpu
                ch.jianpuOctave = octave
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

        // 填完谱顺手跑八度连续性检测：只**提示**不改数据 —— 八度对不对最终要靠耳朵，自动改反而危险。
        // 判据见 AutoTune.detectOctaveJumps（比左右邻居都高/低 ≥ 一个八度且同方向）。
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

    // 音符结尾自动刷新：非最后一个 → 结尾 = 下一个音符起点；mel 主频提前断了的按断点提前结束。
    // 省性能：主频用 AutoTune.dominantPitchPerColumn 一次扫完整张谱图（几十毫秒），字帧只做线性查表。
    fun autoSnapNoteEnds() {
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
        val colPitch = AutoTune.dominantPitchPerColumn(spec, spectrogramThreshold)
        // minHold 120ms：咬字头几列本就不稳，一上来判"断了"会把短字砍掉；
        // minSilence 80ms：只静几列可能是换气/谱图抖动，不算"音断了"。
        val newEnds = AutoTune.snapNoteEnds(
            starts = LongArray(project.chars.size) { project.chars[it].startFrame },
            ends = LongArray(project.chars.size) { project.chars[it].endFrame },
            colPitch = colPitch,
            spec = spec,
            minHoldFrames = Constants.msToFrames(120L, sr),
            minSilenceFrames = Constants.msToFrames(80L, sr),
        )
        val msOf = { f: Long -> f * 1000 / sr }
        // 只动已打轴的；顺序不变式必须守住。先算出"要改成什么"，一个都不变就什么也不做（不占撤销格、不标脏）
        val moves = ArrayList<Pair<Int, Long>>()
        var sumShorten = 0L
        for (i in project.chars.indices) {
            if (!project.chars[i].isPlaced) continue
            val newEnd = newEnds[i].coerceAtLeast(project.chars[i].startFrame + 1)
            val nextStart = project.chars.getOrNull(i + 1)?.takeIf { it.isPlaced }?.startFrame
            val clamped = if (nextStart != null) newEnd.coerceAtMost(nextStart) else newEnd
            if (clamped != project.chars[i].endFrame) {
                sumShorten += kotlin.math.abs(clamped - project.chars[i].endFrame)
                moves.add(i to clamped)
            }
        }
        if (moves.isEmpty()) {
            statusMessage = "所有音符结尾都已经是正确的（下一个音符的起点，或 mel 主频的断点），没有改动"
            return
        }
        pushUndo("自动对齐音尾")
        for ((i, v) in moves) project.chars[i].endFrame = v
        checkOrder("autoSnapNoteEnds")
        markEdited()
        piano.invalidate()
        statusMessage = "已刷新 ${moves.size} 个音符结尾（非最后一个 = 下一个音符的起点；mel 主频提前断了的按断点提前结束，" +
            "共调整 ${msOf(sumShorten)}ms）· 请核对"
    }

    // 自动测调性（算法见 AutoTune.detectKey）：大小调都返回【主音】，保证"简谱 1 = 主音"成立；
    // 小调要提醒 3/6/7 级按大调表换算会偏高半音；置信度低（前两名咬得紧）时也要说清楚。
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
        // 调性是工程数据（进快照、会落盘）：改了就要能撤回；没变就不算编辑（不标脏、不压历史）
        if (oldKey != guess.key) {
            pushUndo("测调性")
            project.key = guess.key
            markEdited()
            piano.invalidate()
        }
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

    private fun startSpectrogramBuild(loaded: LoadedAudio) {
        spectrogramToken++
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

    // 焦点一进歌词框就在状态栏说清楚（以前这里静悄悄，用户按数字键/空格没反应，以为键盘坏了），并告诉他怎么恢复。
    fun onLyricsFocusChanged(focused: Boolean) {
        if (focused) statusMessage = "歌词框编辑中：全局快捷键暂时让位（点一下右边任意轨道即可恢复）"
    }

    // 解析歌词：**只动歌词，不动字帧** —— 时间是对着音频一点点调出来的，不能因为改了两个错别字就丢；
    // 文字按下标实时贴到字帧上（见 TunerProject.lyricTextAt），所以"改歌词"不需要迁移/重排任何数据。
    fun applyLyrics(text: String) {
        // 边打字边解析会高频调用：同类连续编辑合并成一步（coalesce），否则打 20 个字就塞满 20 步撤销。
        if (text != lyricsText) pushUndo("改歌词", coalesce = true)
        rebuildLyricChars(text)
        // 用"音符槽总数"而不是字数比：一字多音时拿字数比会一直显示"还有 N 个字没打轴"，越看越糊涂。
        val count = project.lyricCount
        val frames = project.frameCount
        val slots = project.totalNoteSlots
        statusMessage = buildString {
            append("歌词：$count 个字")
            if (slots != count) append(" / $slots 个音")
            append(" · 已打轴 $frames 个字帧")
            when {
                count == 0 -> append("（把歌词粘进来，字帧上就会实时显示对应的字）")
                frames > slots -> append("（有 ${frames - slots} 个字帧没有对应的字，可以右键删掉）")
                frames < slots -> append("（还有 ${slots - frames} 个音没打轴，在波形上 Alt+左键继续点）")
            }
        }
        markEdited()
    }

    // 只把歌词文本灌进状态（重解析 lyricChars），不记历史：撤回时的文本还原、以及"调用方自己已压过一步"（自动填谱）
    // 都走这里，避免一个用户动作压出两步撤销。
    private fun rebuildLyricChars(text: String) {
        lyricsText = text
        project.lyricChars.clear()
        project.lyricChars.addAll(parseLyrics(text))
    }

    // 导入歌词/谱面（按扩展名分派，见 lyrics/LyricsImport.kt）：.qrc 自带逐字时间 / .json 茶舍音游谱面
    // （逐字 + 简谱 + 滑音）/ .lrc 只有行级时间 / .txt 纯文本。QRC 要解密，放 IO 线程解析。
    fun openLyricsFile(path: String) {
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

    // 把导入结果装进工程。为什么"有条件"建字帧：文字与字帧按下标一一对应，只给一部分字建帧会让后面
    // 所有字错位 —— 所以只有"每个字都带时间"才建帧，否则只载歌词并在状态栏说明。
    // 导入是"重建"语义：一整套初稿覆盖手打的轴才合理，状态栏说清覆盖了多少，不做二次确认弹窗。
    fun applyImportedLyrics(imported: tuner.lyrics.ImportedLyrics) {
        applyLyrics(imported.text)
        val lyricsInfo = "歌词 ${project.lyricCount} 字" +
            (if (project.totalNoteSlots != project.lyricCount) " / ${project.totalNoteSlots} 个音" else "")

        // ①·五 行级时间参考：存成采样帧（应用 offset 之后与字帧同一时间轴）；谱面/QRC 没有行时间就清空。
        lyricLineStarts = if (imported.hasLineTiming) {
            val offsetFrames = Constants.msToFrames(imported.offsetMs, project.sampleRate)
            imported.lineStartsMs.map { (Constants.msToFrames(it, project.sampleRate) - offsetFrames).coerceAtLeast(0L) }
        } else emptyList()

        if (!imported.hasTiming) {
            statusMessage = "已载入 $lyricsInfo（${imported.source}）" +
                (imported.warning?.let { " · $it" } ?: "")
            markEdited()
            return
        }
        if (imported.timedCharCount != imported.chars.size) {
            statusMessage = "已载入 $lyricsInfo（${imported.source}）：只有 " +
                "${imported.timedCharCount}/${imported.chars.size} 个字带时间，为避免字帧与文字错位，本次没有建字帧"
            markEdited()
            return
        }
        // ④ 还没载入音频 → 时间轴长度为 0，建不了字帧（先载歌词，有音频后再导一次）
        if (project.totalFrames <= 0L) {
            statusMessage = "已载入 $lyricsInfo（${imported.source}）：音频还没载入，" +
                "等载入音频后再点一次这个按钮就能自动建好字帧"
            markEdited()
            return
        }

        val old = project.chars.size
        val built = buildCharFrames(imported)
        project.chars.clear()
        project.chars.addAll(built.frames)
        project.selectedChar = if (built.frames.isEmpty()) null else 0
        checkOrder("applyImportedLyrics")
        markEdited()
        piano.invalidate()
        if (built.frames.isNotEmpty()) seek(built.frames[0].startFrame)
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

    // 逐字毫秒 → 采样帧并保证不变式（顺序不能换）：① 减掉全局 offset（正值 = 歌词提前）② 起点夹到
    // 前一个终点之后（源数据有重叠的滑音边界，硬塞会破坏"时间从前到后"）③ 起止夹进 [0, totalFrames]。
    private class BuiltFrames(val frames: List<CharFrame>, val droppedOverlap: Int)

    private fun buildCharFrames(imported: tuner.lyrics.ImportedLyrics): BuiltFrames {
        val sr = project.sampleRate
        val total = project.totalFrames
        val offsetFrames = Constants.msToFrames(imported.offsetMs, sr)
        val out = ArrayList<CharFrame>(imported.chars.size)
        var prevEnd = 0L
        var dropped = 0
        for (c in imported.chars) {
            val ms = c.startMs ?: continue
            val rawStart = Constants.msToFrames(ms, sr) - offsetFrames
            val start = rawStart.coerceAtLeast(0L)
            if (start >= total) { dropped++; continue }
            val len = Constants.msToFrames(c.durationMs ?: 0L, sr).coerceAtLeast(1L)
            val s = start.coerceAtLeast(prevEnd)
            if (s != start) dropped++
            if (s >= total) { dropped++; continue }
            val e = (s + len).coerceAtMost(total)
            val ch = CharFrame(startFrame = s, endFrame = if (e > s) e else (s + 1).coerceAtMost(total))
            ch.jianpu = c.jianpu                                          // 音游谱面带来的简谱（QRC 是 -1 = 空）
            ch.jianpuOctave = c.octave
            out.add(ch)
            prevEnd = ch.endFrame
        }
        return BuiltFrames(out, dropped)
    }

    // 每次改动字帧之后调一次；不成立就把原因写到状态栏（宁可让用户看见"数据有问题"，也不要界面静静乱掉）。
    private fun checkOrder(where: String) {
        val bad = tuner.model.orderViolation(project.chars) ?: return
        statusMessage = "⚠ 字帧顺序异常（$where）：$bad"
    }

    fun playPause() {
        val p = player ?: return
        if (isPlaying) {
            p.pause()
            noteSynth.allOff()
            isPlaying = false
            // 暂停回位（用户要求）：打轴节奏是"选中 → 播放听 → 暂停 → 改"，暂停后播放线停在别处就得每次
            // 手动点回去。两个安全条件：下标还在范围内、且这个字帧真的打了轴（未打轴的 startFrame = -1，会飞到曲首）。
            val sel = project.selectedChar
            val ch = sel?.let { project.chars.getOrNull(it) }
            if (ch != null && ch.isPlaced) {
                seek(ch.startFrame)
                statusMessage = "已暂停 · 播放条回到选中的第 ${sel + 1} 个字帧 " +
                    formatTime(ch.startFrame, project.sampleRate)
            }
        } else {
            val from = if (p.positionFrames >= audio?.frames ?: 0L) 0L else p.positionFrames
            p.speed = speed
            p.play(from)
            isPlaying = true
        }
    }

    fun seek(frame: Long) {
        val p = player
        if (p != null) {
            p.seek(frame)
            // ★ 立刻同步显示位置，不能等下一次 tick：tick 以前只在播放中同步，于是"暂停时点波形定位"
            // 播放线根本不动，后面所有以播放线为基准的操作都用了旧时间点（集成测试抓到的整段错位）。
            position = p.positionFrames
        } else {
            position = frame.coerceIn(0L, project.totalFrames)
        }
        noteSynth.allOff()
    }

    fun setSpeed(s: Float) {
        val wasPlaying = isPlaying
        speed = s
        val p = player ?: return
        p.speed = s
        if (wasPlaying) p.play(p.positionFrames)
    }

    // UI 时钟：TunerScreen 里 LaunchedEffect { while(true) { delay(16); tick() } }
    fun tick() {
        val p = player ?: return
        val a = audio ?: return
        // 位置同步与是否在播无关：以前包在 if (isPlaying) 里，导致暂停状态下点波形定位不生效。
        // CrashGuard 抓到的崩溃摘要每个 tick 检查一次，显示到状态栏。
        CrashGuard.lastCrash?.let { msg ->
            if (statusMessage != msg) statusMessage = "⚠ $msg"
        }
        position = p.positionFrames
        piano.onTick()
        if (isPlaying) {
            if (p.positionFrames >= a.frames) {
                isPlaying = false
                noteSynth.allOff()
                rewindIfAtEnd()
            } else {
                driveSynth(p.positionFrames)
            }
        }
    }

    // 播到末尾自动停后把播放线拉回 0：否则界面停在最后像卡住（playPause 里也有"末尾则从头"的兜底）。
    fun rewindIfAtEnd() {
        val p = player ?: return
        val a = audio ?: return
        if (!isPlaying && p.positionFrames >= a.frames) {
            seek(0L)
        }
    }

    // 钢琴轨（离线渲染/烘轨）：实时 MIDI 与伴奏不是同一条流，相对时序不可控 —— "播放线扫到音符就响"
    // 做不到；离线渲成 PCM 混进同一条流后对齐误差是 0 个采样（见 audio/PianoRenderer.kt）。
    // 状态机（改谱 → 失效 → 去抖 400ms → 后台重渲 → 装轨）在 PianoBaker.kt；下面的转发属性保证对外 API 没变。
    private val piano = PianoBaker(this)

    // 转发属性：读它 = 读 piano.state（组合里仍然订阅得到），UI/测试继续用 state.pianoState 这个稳定名字。
    val pianoState: PianoState get() = piano.state
    var trackWidthPx by mutableStateOf(Constants.INITIAL_TRACK_WIDTH.toFloat())

    // 把某一帧滚进可视区（←/→、Home/End 切换字帧时用）。为什么不是 seek：用户明确要求"单单选中这个
    // 工作应该对播放条无影响"；已经在可视区就完全不动（避免小抖动），在左/右侧就落在左起/右起 1/5 处。
    fun ensureVisible(frame: Long) {
        val width = trackWidthPx.coerceAtLeast(1f)
        val start = timeline.startFrame
        val end = timeline.endFrame(width)
        if (frame in start..end) return
        val span = timeline.spanFrames(width)
        val target = frame - span / 5
        timeline.setStart(target.coerceAtLeast(0L), width)
    }

    var pianoBakeEnabled: Boolean
        get() = piano.bakeEnabled
        set(value) { piano.bakeEnabled = value }

    init {
        // 开机自检：排查"钢琴轨怎么显示实时"第一眼就看这一行。
        // 换成纯 Kotlin 合成器后不再需要 --add-exports / 子进程，别再把那套印出来误导人。
        println("[钢琴轨] 离线渲染可用 = ${PianoRenderer.available} · 方式 = ${PianoRenderer.mode()}" +
            "（纯 Kotlin 合成器：不需要任何 JVM 参数、不拉子进程、无 JDK 内部 API）")
    }
    var position by mutableStateOf(0L)
        private set

    // 把"当前时刻应该响的音"算给合成器：显示音高 = 简谱按调性换算 + 变调关键帧，提前触发量 = 合成器延迟。
    private fun driveSynth(posFrames: Long) {
        // 烘焙好了就别再实时触发：声音已经混进伴奏同一条流，再让合成器发一遍会听到两遍。
        // 还没渲好（刚编辑完/渲染中）就走这条路兜底 —— 功能不残，只是同步差一点。
        if (player?.hasPianoTrack == true) return
        val sr = project.sampleRate
        val leadFrames = noteSynth.latencyMs * sr / 1000   // 延迟补偿：合成器有缓冲，提前这么久触发才对得上画面
        val notes = mutableListOf<Pair<Int, LongRange>>()
        for (frame in project.chars) {
            if (!frame.isPlaced) continue
            val transpose = effectiveTransposeAt(project.keyframes, frame.startFrame)

            // 时值 = 整个槽 [start, end]；0=休止符不响、-1=没填不响。钢琴窗画的正是这个音，
            // 所以"看到的"和"听到的"必然一致。
            val jianpuPitch = jianpuToMidiPitch(frame.jianpu, frame.jianpuOctave, project.key)
            if (jianpuPitch != null) {
                val display = (jianpuPitch + transpose).coerceIn(0, 127)
                notes.add(display to (frame.startFrame..frame.endFrame))
            }
        }
        noteSynth.update(posFrames + leadFrames, notes)
    }

    // 空态（没载入音频）时间轴长度为 0 → timeline.frameAt() 会把任何点击都夹成第 0 帧，于是每次点击都
    // "成功"地把字帧放到 0:00.000（用户报障"我在任何地方打的字帧全都出现在了最开头"）。
    // 所以所有按时间落点的命令进门先问一句；返回 false 时提示语已经写好，调用方直接 return。
    private fun requireTimeline(): Boolean {
        if (project.totalFrames > 0L) return true
        statusMessage = if (isLoading) "音频还在解码，等状态栏出现「已载入」再打轴"
                        else "先打开音频文件（FLAC/WAV），再在波形上打轴"
        return false
    }

    fun placeCharAt(frame: Long) {
        if (!requireTimeline()) return
        val sr = project.sampleRate
        val snap = Constants.msToFrames(Constants.SNAP_MS, sr)
        val defaultLen = Constants.msToFrames(Constants.DEFAULT_CHAR_MS, sr)
        val snapped = (frame / snap) * snap
        // 点击 = 在时间轴上新增一个时间槽（不是"给某个字打轴"）：文字不在这里存，槽的下标就是身份，
        // 渲染时按下标去歌词里取字 —— 所以歌词里的字用完了也能继续建槽（只是没字显示）。
        // 按时间找插入位置：旧做法只会 add 到最后，所以在最前面的字帧之前建槽做不到。列表按时间有序，
        // 找到第一个"起点比我晚"的槽插到它前面（都不晚 = 插到最后）；用 startFrame 比是因为缝隙由它定义。
        var insertIndex = project.chars.size
        for (i in project.chars.indices) {
            if (project.chars[i].startFrame > snapped) {
                insertIndex = i
                break
            }
        }
        // 新槽只能待在"上一个的终点"和"下一个的起点"之间（闭区间，允许首尾相接），但必须塞得下 1 帧。
        val gapStart = if (insertIndex == 0) 0L                                  // 曲首
                       else project.chars[insertIndex - 1].endFrame              // 左邻居的终点
        val gapEnd = if (insertIndex >= project.chars.size) project.totalFrames   // 曲尾
                     else project.chars[insertIndex].startFrame                   // 右邻居的起点
        // 缝隙塞不下就拒绝而不是硬塞（硬塞破坏"时间从前到后"的不变式，鲁棒性测试抓过这个 bug）
        if (gapEnd - gapStart < 1L) {
            statusMessage = "这里放不下了：第 ${insertIndex} 和第 ${insertIndex + 1} 个字帧之间没有空隙，" +
                "先把它们之间挪开一点再打"
            return
        }
        // 被夹过 = 点的地方太靠边，状态栏要说一句"是贴过去的"，否则用户会以为点偏了
        val start = snapped.coerceIn(gapStart, gapEnd - 1L)
        // 默认长度（用户要求"不是最后一个字帧就拖到下一个字帧开始之前"）：有右邻居 → 终点顶到它的起点；
        // 最后一个 → DEFAULT_CHAR_MS（300ms），谁知道它唱多久，先给个能听的。
        val isLast = insertIndex >= project.chars.size
        val desiredEnd = if (isLast) (start + defaultLen).coerceAtMost(gapEnd) else gapEnd
        val ch = CharFrame(
            startFrame = start,
            endFrame = desiredEnd.coerceIn(start + 1L, gapEnd),
        )
        clampCharFrame(ch, project.totalFrames)
        val pushed = start != snapped
        val atEnd = insertIndex >= project.chars.size
        pushUndo("新建字帧")   // 守卫都过了、确实要改，才压历史（前面的 return 不占撤销格）
        project.chars.add(insertIndex, ch)
        project.selectedChar = insertIndex
        // 【插在中间会"串字"】文字按下标实时取，中间插一个槽 = 它后面的槽下标整体 +1 = 显示的字整体
        // 后移一位。这是模型的必然结果、不是 bug，所以状态栏必须明说，免得用户以为程序算错了。
        val text = project.lyricTextAt(insertIndex)
        statusMessage = "已放置第 ${insertIndex + 1} 个字帧" +
            (if (text.isEmpty()) "（歌词里没有第 ${insertIndex + 1} 个字）" else "「$text」") +
            " ${formatTime(start, sr)}–${formatTime(ch.endFrame, sr)}" +
            (if (pushed) "（这里空间不够，贴着邻居放的）" else "") +
            (if (!atEnd) "（插在中间：它后面的字帧文字整体后移一位，时间是打在音频上不动的）" else "")
        checkOrder("placeCharAt")
        seek(start)
        markEdited()
        piano.invalidate()
    }

    // 状态栏回执是用户要的（"选中字帧要有 ui 提示"）；波形那边另有高亮带 + 旗标。
    fun selectChar(index: Int?) {
        project.selectedChar = index?.takeIf { it in project.chars.indices }
        project.selectedKeyframe = null
        val idx = project.selectedChar
        statusMessage = if (idx == null) "已取消选中"
        else {
            val ch = project.chars[idx]
            val where = if (ch.isPlaced) formatTime(ch.startFrame, project.sampleRate) else "未打轴"
            "✔ 选中第 ${idx + 1} 个字帧" + (if (project.lyricTextAt(idx).isEmpty()) "" else "「${project.lyricTextAt(idx)}」") +
                " · $where · 简谱${jianpuLabel(ch.jianpu).ifEmpty { "空" }}"
        }
        bumpRender()   // 选中只改高亮，不算改工程数据
    }

    // 撤回/重做（快照栈见 app/EditHistory.kt）：pushUndo(label) 每次**编辑之前**调（快照是编辑前的状态），
    // undo()/redo() 在两条栈之间搬再放回工程。
    private val history = EditHistory()

    // ★ 必须深拷贝 ★：CharFrame/PitchKeyframe 的字段是可变快照状态、又不是 data class（没有 copy()），
    // 浅拷贝列表根本没拍下快照 —— 快照与工程指向同一批对象，之后任何原地修改都会把历史一起改掉。
    // 这里手写克隆、进出都克隆，同一份快照才能被反复恢复。
    private fun CharFrame.clone() = CharFrame(startFrame, endFrame, jianpu, jianpuOctave)
    private fun PitchKeyframe.clone() = PitchKeyframe(frame, semitone)

    private fun snapshot(label: String) = ProjectSnapshot(
        label = label,
        chars = project.chars.map { it.clone() },
        keyframes = project.keyframes.map { it.clone() },
        selectedChar = project.selectedChar,
        selectedKeyframe = project.selectedKeyframe,
        key = project.key,
        lyricsText = lyricsText,
    )

    /** 编辑前调：记一步历史（label 用于撤回提示；coalesce=true 时与上一步同类编辑合并，见 EditHistory） */
    private fun pushUndo(label: String, coalesce: Boolean = false) {
        history.record(snapshot(label), coalesce)
    }

    /** 撤回与重做共用这一条恢复路径，保证两边行为一致 */
    private fun restore(snap: ProjectSnapshot) {
        project.chars.clear(); project.chars.addAll(snap.chars.map { it.clone() })
        project.keyframes.clear(); project.keyframes.addAll(snap.keyframes.map { it.clone() })
        project.selectedChar = snap.selectedChar?.coerceIn(0, (snap.chars.size - 1).coerceAtLeast(0))
        project.selectedKeyframe = snap.selectedKeyframe?.coerceIn(0, (snap.keyframes.size - 1).coerceAtLeast(0))
        if (project.key != snap.key) project.key = snap.key
        // 文本也要还原：否则撤销"自动填谱/导入歌词"后文本留着那份改动、字帧却退回去了，字与槽对不上
        if (lyricsText != snap.lyricsText) rebuildLyricChars(snap.lyricsText)
        markEdited()
        checkOrder("restore")
    }

    // 自动找重复段（内核在 audio/RepeatFinder.kt，纯函数）：拿当前 PCM 算能量包络（按需算 + 缓存，3 分钟
    // 约 30ms，没必要让每次打开音频都付这个成本）→ 状态栏给一条**建议**。采纳与否仍走人工那条路
    // （选中第一遍的第一个字帧 + 播放条到位 + ⇧⌘D）。
    private var repeatCache: Pair<LoadedAudio, DoubleArray>? = null

    fun suggestRepeat(): tuner.audio.RepeatFinder.Suggestion? {
        val a = audio
        if (a == null) {
            statusMessage = "自动检测重复段：先打开音频"
            return null
        }
        val env = repeatCache?.takeIf { it.first === a }?.second ?: run {
            val sr = a.format.sampleRate.toInt()
            val built = tuner.audio.RepeatFinder.envelopeOf(a.pcm, a.format.channels, sr)
            repeatCache = a to built
            built
        }
        val sr = a.format.sampleRate.toInt()
        // 位移下限给 8 秒：太近的位移只说明"相邻句子节奏像"，不是"副歌又唱了一遍"
        val minCells = tuner.audio.RepeatFinder.framesToCells(8L * sr, sr)
        val sug = tuner.audio.RepeatFinder.find(env, minLagCells = minCells)
        statusMessage = if (sug != null && sug.isWorthShowing) {
            val fromSec = sug.lagSeconds(sr)
            "自动检测：内容像是每 ${"%.1f".format(fromSec)} 秒重复一次（置信度 ${"%.2f".format(sug.confidence)}）" +
                "　→ 选中第一遍的第一个字帧、把播放条放到 ${"%.1f".format(fromSec)} 秒处，按 ⇧⌘D 复制"
        } else {
            "自动检测：没找到明显的重复段（置信度不足）—— 副歌复制仍可手动用 ⇧⌘D"
        }
        println("[找重复] ${statusMessage}")
        return sug
    }

    // 谱面可玩性检查（规则与阈值见 app/ChartCheck.kt，纯函数）：把"导出→游戏里试→被拒→回来猜"变成
    // 先离线查一遍。【重要】只提示、绝不自动改工程 —— 打轴是人的判断。
    var chartIssues by mutableStateOf<List<ChartIssue>>(emptyList())
        private set
    // 明细面板开关：statusMessage 一行放不下几十条，检查完把列表摊在面板里（Esc / 点空白关闭）
    var showChartIssues by mutableStateOf(false)
        private set

    fun checkChart(): List<ChartIssue> {
        val issues = ChartCheck.check(project.chars, project.keyframes, project.totalFrames, project.key, project.sampleRate)
        chartIssues = issues
        showChartIssues = true
        statusMessage = ChartCheck.summary(issues)
        return issues
    }

    fun closeChartIssues() { showChartIssues = false }

    // 副歌复制（内核见 app/ChorusCopy.kt）：选中第一遍副歌的第一个字帧 → 播放条放到第二遍起点 → ⇧⌘D。
    // 规则：把"从选中处到播放条之前的这一段已打轴字帧"整体平移（平移量 = 播放条 − 这段第一个字帧起点），
    // 简谱/八度照抄、原字帧一个不动；整段记一步撤回。不做自动找重复段（易"帮你找错地方"），找重复段只给建议。
    fun copySegmentToPlayhead(): Boolean {
        val sel = project.selectedChar
        if (sel == null || sel !in project.chars.indices) {
            statusMessage = "副歌复制：先选中**第一遍**副歌的第一个字帧（Tab 切换选中），再把播放条放到第二遍的起点"
            return false
        }
        val target = position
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
        markEdited()
        project.selectedChar = project.chars.indexOfFirst { it.startFrame >= target }
        checkOrder("copySegmentToPlayhead")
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

    fun deleteChar(index: Int) {
        if (index !in project.chars.indices) return
        val gone = project.lyricTextAt(index)
        val wasPlaced = project.chars[index].isPlaced
        val placedBefore = project.placedCount
        pushUndo("删除字帧")
        project.chars.removeAt(index)
        // 删除语义（用户明确要求"你不能删除后面所有字帧，你得全部向前移位"）：只 removeAt 这一下 ——
        // 后面的字帧时间是打在音频上的，不该因为前面少了一个字就丢；每个字帧自己的 start/end/简谱/音符都不动。
        project.selectedChar = null
        val kept = project.placedCount
        statusMessage = "已删除字帧「$gone」（还剩 ${project.chars.size} 个）" +
            (if (wasPlaced) " · 后面的已打轴字帧整体前移（时间不变，仍打轴 $kept 个）" else "") +
            (if (wasPlaced && placedBefore == 1) " · 现在没有已打轴的字帧了" else "")
        checkOrder("deleteChar")
        markEdited()
        piano.invalidate()
    }

    // 微调字帧：开始 + 结束一起移、长度不变；步长由 KeyBindings 按 Constants（0.5ms 精调 / Shift 10ms 粗调）折算。
    fun nudgeChar(deltaFrames: Long) {
        // 守卫放在 pushUndo 之前：没选中/没打轴时不能压空历史，也不能一声不吭（以前这里静悄悄，用户以为 ⌘←/→ 坏了）
        val idx = project.selectedChar
        if (idx == null) {
            statusMessage = "先选中一个字帧（Tab 切换 / 点波形），再用 ${Shortcuts.primaryName}+←/→ 微调时间"
            return
        }
        val ch = project.chars.getOrNull(idx) ?: return
        if (!ch.isPlaced) {
            statusMessage = "「${project.lyricTextAt(idx)}」还没打轴：先在波形上 Alt+左键点一下给它定位"
            return
        }
        val len = ch.endFrame - ch.startFrame
        // 【按序夹取】左不越过前一个的终点、右不越过后一个的起点（顶住了就原地不动）
        val lo = project.prevEndBefore(idx)
        val hi = project.nextStartAfter(idx) - len
        if (hi < lo) {
            statusMessage = "第 ${idx + 1} 个字帧和邻居挨得太紧，挪不动（先把邻居拉开）"
            return
        }
        val target = (ch.startFrame + deltaFrames).coerceIn(lo, hi)
        // 顶到邻居 = 原地不动：没改就不该占撤销格/标脏，只解释一句
        if (target == ch.startFrame) {
            statusMessage = "第 ${idx + 1} 个字帧已经顶到相邻的字帧，挪不动（顺序不能乱）"
            return
        }
        pushUndo(if (deltaFrames >= 0) "字帧右移" else "字帧左移")
        ch.startFrame = target
        ch.endFrame = target + len
        clampCharFrame(ch, project.totalFrames)
        seek(ch.startFrame)
        statusMessage = "微调第 ${idx + 1} 个字帧" + (if (project.lyricTextAt(idx).isEmpty()) "" else "「${project.lyricTextAt(idx)}」") +
            " → ${formatTime(ch.startFrame, project.sampleRate)}"
        markEdited()
        piano.invalidate()
    }

    fun resizeChar(index: Int, edge: String, frame: Long) {
        val ch = project.chars.getOrNull(index) ?: return
        if (!ch.isPlaced) return
        val snap = Constants.msToFrames(Constants.SNAP_MS, project.sampleRate)
        val snapped = (frame / snap) * snap            // 拖到哪都先吸附到 10ms 网格
        // 按序夹取：拖左边界最晚不能晚于自己的终点、拖右边界最晚不能晚过后一个的起点
        if (edge == "start") {
            val lo = project.prevEndBefore(index)
            ch.startFrame = snapped.coerceIn(lo, ch.endFrame - 1)
            ch.endFrame = ch.endFrame.coerceAtLeast(ch.startFrame + 1)
        } else {
            val hi = project.nextStartAfter(index)
            ch.endFrame = snapped.coerceIn(ch.startFrame + 1, hi.coerceAtLeast(ch.startFrame + 1))
        }
        clampCharFrame(ch, project.totalFrames)
        markEdited()
        piano.invalidate()
    }

    // 拖动整个手势压一步历史：moveChar/resizeChar 在 pointer move 里会被反复调，各自压一步会把撤销栈灌满。
    internal fun beginCharDrag() = pushUndo("拖动字帧")

    // 纯修改：不碰历史（历史由调用方按"一次手势一步"压，见 beginCharDrag；自动铺稿自己压一步）。
    fun moveChar(index: Int, frame: Long) {
        val ch = project.chars.getOrNull(index) ?: return
        if (!ch.isPlaced) return
        val len = ch.endFrame - ch.startFrame
        val snap = Constants.msToFrames(Constants.SNAP_MS, project.sampleRate)
        val snapped = (frame / snap) * snap
        // 整体移动只能在自己和邻居之间的空档里滑动：拖过头就停在邻居边上（不叠上去把顺序弄乱）
        val lo = project.prevEndBefore(index)
        val hi = project.nextStartAfter(index) - len
        if (hi < lo) {
            statusMessage = "第 ${index + 1} 个字帧和邻居挨得太紧，拖不动（先把邻居拉开）"
            return
        }
        val start = snapped.coerceIn(lo, hi)
        ch.startFrame = start
        ch.endFrame = start + len
        clampCharFrame(ch, project.totalFrames)
        markEdited()
        piano.invalidate()
    }

    fun cycleChar(delta: Int) {
        if (project.chars.isEmpty()) return
        val cur = project.selectedChar ?: -1
        // 双重取模：Kotlin 的 % 结果可能为负（-1 % 3 = -1），加一次 size 再取模才落回 0..size-1（环形）
        val next = ((cur + delta) % project.chars.size + project.chars.size) % project.chars.size
        project.selectedChar = next
        val ch = project.chars[next]
        if (ch.isPlaced) seek(ch.startFrame)
        val tip = if (project.frameCount < project.lyricCount)
            " · 还有 ${project.lyricCount - project.frameCount} 个字没打轴" else " · 歌词里的字都打完了"
        val text = project.lyricTextAt(next)
        statusMessage = "选中第 ${next + 1} 个字帧" + (if (text.isEmpty()) "" else "「$text」") +
            " (${next + 1}/${project.frameCount})$tip"
        bumpRender()   // 切选中只改高亮
    }

    // ←/→ 切上一个/下一个字帧（环形，不动播放线）。与 cycleChar 的区别：cycleChar 会 seek（⏮/⏭ 用它），
    // 这里只改选中 + 把视图滚过去，和"单击字帧只选中"保持一致。
    fun selectRelative(delta: Int) {
        if (project.chars.isEmpty()) {
            statusMessage = "还没有字帧：Alt+左键在波形上点一下就能建一个"
            return
        }
        val n = project.chars.size
        val cur = project.selectedChar ?: if (delta >= 0) -1 else 0
        val next = ((cur + delta) % n + n) % n
        selectChar(next)
        project.chars.getOrNull(next)?.let { if (it.isPlaced) ensureVisible(it.startFrame) }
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

    fun addKeyframeAt(frame: Long) {
        if (!requireTimeline()) return
        pushUndo("加变调关键帧")
        val snap = Constants.msToFrames(Constants.SNAP_MS, project.sampleRate)
        val snapped = (frame / snap) * snap
        val semitone = effectiveTransposeAt(project.keyframes, snapped)
        project.keyframes.add(PitchKeyframe(frame = snapped, semitone = semitone))
        project.keyframes.sortBy { it.frame }
        project.selectedKeyframe = project.keyframes.indexOfFirst { it.frame == snapped }
        statusMessage = "已加变调关键帧：${semitone} 半音"
        markEdited()
        piano.invalidate()
    }

    fun selectKeyframe(index: Int?) {
        project.selectedKeyframe = index?.takeIf { it in project.keyframes.indices }
        project.selectedChar = null
        bumpRender()   // 选中只改高亮，不算改工程数据
    }

    // 键盘 +/- 用：一次按键一步历史
    fun changeKeyframe(delta: Int) {
        val ki = project.selectedKeyframe
        if (ki == null) {
            statusMessage = "先在钢琴轨上点选一个变调关键帧，再用 +/- 升降半音"
            return
        }
        project.keyframes.getOrNull(ki) ?: return
        pushUndo("改变调")
        adjustSelectedKeyframe(delta)
    }

    // 竖拖用：整个手势只压一步（PitchKeyframeTrack.onDragStart 调 beginKeyframeDrag），拖动过程本身不记历史 ——
    // 否则每移动一下就是一帧、撤销栈瞬间被灌满（波形那边同款处理，见 beginCharDrag）。
    internal fun beginKeyframeDrag() = pushUndo("拖动关键帧")

    internal fun adjustSelectedKeyframe(delta: Int) {
        val ki = project.selectedKeyframe ?: return
        val kf = project.keyframes.getOrNull(ki) ?: return
        kf.semitone = (kf.semitone + delta).coerceIn(-Constants.MAX_SEMITONE, Constants.MAX_SEMITONE)
        statusMessage = "变调 → ${kf.semitone} 半音"
        markEdited()
        piano.invalidate()
    }

    fun deleteSelectedKeyframe() {
        val ki = project.selectedKeyframe ?: return
        pushUndo("删除关键帧")
        project.keyframes.removeAt(ki)
        project.selectedKeyframe = null
        statusMessage = "已删除变调关键帧"
        markEdited()
        piano.invalidate()
    }

    // 给选中的字帧填简谱（1..7 = do..si，0 = 休止符）；简谱挂在字上，没选中就不知道填给谁。
    fun setJianpu(digit: Int) {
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
        // 重按同一个数字 = 用户只想再听一次这个音：照旧试听，但不占撤销格
        if (ch.jianpu != digit) pushUndo("填简谱 $digit")
        ch.jianpu = digit
        val shown = if (digit == JIANPU_REST) "0（休止符）" else "$digit"
        // 把绝对音高一起报出来：简谱是首调，光看数字不知道会响哪个音 —— 写上"= F4（F 调）"，
        // 用户一眼就能核对调性偏移算得对不对。
        val absLabel = jianpuToMidiPitch(digit, ch.jianpuOctave, project.key)
            ?.let { " = ${pitchName(it)}（${keyName(project.key)} 调）" } ?: ""
        statusMessage = "「${project.lyricTextAt(idx)}」简谱 → $shown ${jianpuOctaveLabel(ch.jianpuOctave)}$absLabel"
        // 即时试听（填简谱 = 定音）：★ 必须带上 project.key —— 这里以前漏传，于是"F 调填 1"试听出来
        // 是 C4 而不是 F4（简谱是首调，不加调性偏移就等于把整首歌当 C 调）。
        val pitch = jianpuToMidiPitch(digit, ch.jianpuOctave, project.key)
        if (pitch != null) noteSynth.previewOn(pitch)
        markEdited()
        piano.invalidate()
    }

    // 高低八度点：数字上方加点 = 高八度，下方加点 = 低八度（惯例最多各两个）；↑ 加点 / ↓ 去点。
    // 允许"还没填数字就先加点"（点只描述音区）：按了必须看得见变化，否则就是用户报过的"键盘输入无效"。
    fun changeJianpuOctave(delta: Int) {
        val idx = project.selectedChar
        if (idx == null) {
            statusMessage = "先选中一个字帧（Tab 切换 / 点波形），再用 ↑/↓ 加减八度点"
            return
        }
        val ch = project.chars.getOrNull(idx) ?: return

        val next = (ch.jianpuOctave + delta).coerceIn(-JIANPU_OCTAVE_MAX, JIANPU_OCTAVE_MAX)
        if (next == ch.jianpuOctave) {
            statusMessage = "「${project.lyricTextAt(idx)}」已经到八度点上限（${jianpuOctaveLabel(next)}）"
            return
        }
        // 音高必须在钢琴窗音域内（用户要求"超出就提示警告"）：只在已经填了简谱时校验 —— 没填数字时
        // 八度点可以先定（它只描述音区、不产生音高）。超出就不改并说清原因，否则用户得到一个看不见的音。
        val range = visiblePitchRange
        val targetPitch = jianpuToMidiPitch(ch.jianpu, next, project.key)
        if (targetPitch != null && targetPitch !in range) {
            val num = jianpuLabel(ch.jianpu)
            statusMessage = "⚠ 超出钢琴窗音域（${pitchName(range.first)}~${pitchName(range.last)}）：" +
                "「${project.lyricTextAt(idx)}」$num ${jianpuOctaveLabel(next)} = ${pitchName(targetPitch)}，" +
                "已忽略这次调整（谱图只分析 ${Spectrogram.MIN_FREQ_HZ.toInt()}~${Spectrogram.MAX_FREQ_HZ.toInt()}Hz）"
            return
        }
        pushUndo("改八度点")
        ch.jianpuOctave = next
        val num = jianpuLabel(ch.jianpu).ifEmpty { "未填数字" }
        val absLabel2 = jianpuToMidiPitch(ch.jianpu, next, project.key)
            ?.let { " = ${pitchName(it)}（${keyName(project.key)} 调）" } ?: ""
        statusMessage = "「${project.lyricTextAt(idx)}」$num · ${jianpuOctaveLabel(next)}$absLabel2（→↑ 加点 / →↓ 去点）"
        // 即时试听：八度点变了 = 音高变了；★ 同样必须带调性（以前漏了 → 非 C 调下试听音高整体偏移）
        val pitch = jianpuToMidiPitch(ch.jianpu, next, project.key)
        if (pitch != null) noteSynth.previewOn(pitch)
        markEdited()
        piano.invalidate()
    }

    fun clearJianpu() {
        val idx = project.selectedChar
        if (idx == null) {
            statusMessage = "先选中一个字帧（Tab 切换 / 点波形），再用 Shift+0 清空简谱"
            return
        }
        val ch = project.chars.getOrNull(idx) ?: return
        if (ch.jianpu == JIANPU_EMPTY) {
            statusMessage = "「${project.lyricTextAt(idx)}」简谱本来就是空的"
            return
        }
        pushUndo("清空简谱")
        ch.jianpu = JIANPU_EMPTY
        statusMessage = "「${project.lyricTextAt(idx)}」简谱已清空"
        markEdited()
        piano.invalidate()
    }

    fun setOctave(delta: Int) {
        val newOctave = (octave + delta).coerceIn(0, 9)
        if (newOctave != octave) {
            octave = newOctave
            statusMessage = "钢琴卷帘八度 → C${octave}（PageUp/PageDown 换）"
        }
    }

    fun deleteSelected() {
        when {
            project.selectedKeyframe != null -> deleteSelectedKeyframe()
            project.selectedChar != null -> deleteChar(project.selectedChar!!)
            else -> statusMessage = "先选中一个字帧或变调关键帧，再按 Delete 删除"
        }
    }

    // PianoState 留在 TunerState 里：UI 与测试大量引用 TunerState.PianoState.READY 这个稳定名字（枚举位置是 API 的一部分）。
    enum class PianoState { IDLE, RENDERING, READY, UNSUPPORTED }

    // 给内部协作者的最小接口：PianoBaker 只走这两个 internal 方法；UI/测试仍只调公开转发（renderPianoTrackNow 等）。

    /** PianoBaker 在播放中改字帧时调：只暂停（不动播放线、不回位），并写状态栏说明 */
    internal fun pauseForPianoEdit() {
        if (!isPlaying) return
        player?.pause()
        noteSynth.allOff()
        isPlaying = false
        statusMessage = "已暂停：改动了字帧 → 正在重新渲染钢琴轨（渲染完再播就是采样级同步）"
    }

    internal fun postStatus(msg: String) { statusMessage = msg }

    /** 手动重渲（转发给 PianoBaker，跳过去抖） */
    fun renderPianoTrackNow() = piano.renderNow()

    // 导出【伴奏 + 钢琴】混好的 WAV（钢琴烘进去，和播放时听到的完全一致）。
    fun exportMixToWav(): File? {
        val a = audio ?: run { statusMessage = "先打开音频再导出"; return null }
        if (!PianoRenderer.available) {
            statusMessage = "本机不支持离线渲染，暂时无法导出（可以先用实时 MIDI 听）"
            return null
        }
        statusMessage = "正在渲染并导出…（钢琴轨离线渲染中）"
        return try {
            val notes = piano.collectNotes()
            val pcm = PianoRenderer.render(notes, project.totalFrames, project.sampleRate)
                ?: run { statusMessage = "渲染失败，导出取消"; return null }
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

    // 定全曲调性（用户要求"能给整首歌曲定调性，比如 F 调，默认 C 调"）：简谱是首调，1 = 主音上的 do，
    // 改调性 → 简谱换算出的音高与钢琴窗显示立刻全变。key：0=C … 11=B。
    fun setKey(k: Int) {
        val next = ((k % 12) + 12) % 12
        if (next == project.key) {
            statusMessage = "已经是 ${tuner.model.keyName(next)} 调"
            return
        }
        pushUndo("改调性")
        project.key = next
        statusMessage = "调性 → ${tuner.model.keyName(next)} 调（简谱 1 = 主音上的 do）"
        markEdited()
        piano.invalidate()
    }

    // 整体八度偏移：所有已填简谱的字帧八度点一起 ±1（谱面自动填的八度整体错一档时，一个键就搬完）。
    // 为什么不改 project.key：改调性是按主音重算（首调，音程不变），整体八度偏移是数字不变、每个音整体
    // 上/下移一个八度，两者互补。边界：每个字帧各自夹在 ±JIANPU_OCTAVE_MAX，到顶的跳过并在状态栏报数。
    fun transposeAllOctaves(delta: Int) {
        if (delta !in -1..1) return
        fun shift(o: Int) = (o + delta).coerceIn(-JIANPU_OCTAVE_MAX, JIANPU_OCTAVE_MAX)
        // 先数一遍"真会动的"，一个都没有就什么都不做（避免压一步空历史）
        val movable = project.chars.count {
            it.isPlaced && it.jianpu != JIANPU_EMPTY && it.jianpu != JIANPU_REST && shift(it.jianpuOctave) != it.jianpuOctave
        }
        if (movable == 0) {
            statusMessage = "没有可移动的字帧（都没填简谱，或全部已到八度点上限 ±$JIANPU_OCTAVE_MAX）"
            return
        }
        pushUndo("整体八度${if (delta > 0) "+" else "-"}1")
        var moved = 0
        var atLimit = 0
        for (ch in project.chars) {
            if (!ch.isPlaced) continue
            if (ch.jianpu == JIANPU_EMPTY || ch.jianpu == JIANPU_REST) continue
            val next = shift(ch.jianpuOctave)
            if (next == ch.jianpuOctave) { atLimit++; continue }
            ch.jianpuOctave = next
            moved++
        }
        markEdited()
        piano.invalidate()
        val dir = if (delta > 0) "+" else "-"
        statusMessage = if (atLimit > 0) {
            "整体八度$dir${1}：已移 $moved 个字帧（$atLimit 个已到上限 ±$JIANPU_OCTAVE_MAX 没动）· 请核对"
        } else {
            "整体八度$dir${1}：已移 $moved 个字帧 · 请核对"
        }
    }
}
