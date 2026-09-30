// ============================================
// 【NoteSynth.kt】音符试听：JDK 自带的 Gervill MIDI 合成器（GM 音色）
// 本机实测：synth = Gervill、Emergency GM sound set（129 音色）、
// 0 号音色 = Acoustic Grand Piano（大钢琴）、latency = 120000 µs
// 本机实测坑：不设 -Djava.util.prefs.userRoot 时 Sync Timer Thread 会抛
// SecurityException（build.gradle.kts 里已设）
// ============================================
package tuner.audio

import javax.sound.midi.MidiSystem
import javax.sound.midi.MidiChannel
import javax.sound.midi.Synthesizer
import kotlin.math.roundToInt

// ============================================
// 【NoteSynth】钢琴卷帘的"听"：播放线扫过音符块时发 noteOn/noteOff
// 为什么用 MIDI 合成器：零依赖（JDK 自带）、真钢琴音色、按音符触发最简单
// ============================================
class NoteSynth {

    // 【合成器】null = 打不开（无 soundbank/无设备）→ 试听静默降级
    private var synth: Synthesizer? = null   // 合成器；null = 打不开（降级为静默）
    private var channel: MidiChannel? = null   // MIDI 通道 0（钢琴）

    // 【可用】MIDI 是否就绪（状态栏显示"试听：开/关"）
    var available: Boolean = false   // MIDI 是否就绪（状态栏显示"试听开/关"）
        private set

    // 【延迟补偿】提前触发的毫秒数（合成器有 ~120ms 缓冲延迟，
    // 提前这么久触发，声音和播放线对得上）；可在状态栏调
    var latencyMs: Int = 120   // 延迟补偿：合成器有 ~120ms 缓冲，提前这么久触发才对得上

    // ============================================
    // 【音量与静音】用户要求："钢琴和字帧分别的音量调节，还能分开控制静音"
    // 这里是【钢琴（MIDI 试听）】那条线；字帧/伴奏那条线在 AudioPlayer 里。
    //
    // 【为什么用 MIDI 的 CC7 / setMute】这是 MIDI 规范的标准控制器，
    //   三个平台上的实现（Windows: 内置合成器 / macOS: JavaSound 的软合成 / Linux: Gervill）
    //   都支持 —— 比走系统混音器的 MASTER_GAIN 可移植得多（那个有的平台直接不支持）。
    // CC7 = 通道音量（0~127）；setMute = 通道静音（MIDI 规范的通道静音，比逐个 noteOff 干净）。
    // ============================================
    // 当前音量 0~1（内部换算成 CC7 的 0~127）
    // 【默认拉满】实测：Gervill 软合成的输出电平本来就低（峰值只有 ~5% 满幅），
    // 再打 CC7 折扣（0.8 → -1.9dB）钢琴就彻底听不见了（用户报"钢琴没声"就是这个）。
    var volume: Float = 1.0f   // 钢琴音量（默认拉满；软合成本身电平低，别再打折）
        @JvmName("setVolumeProperty") private set
    // 是否静音（true = 钢琴整条通道静音）
    var muted: Boolean = false   // 钢琴是否静音
        @JvmName("setMutedProperty") private set

    // 【设钢琴音量】v ∈ 0~1；非法值（负数/超 1/NaN/Infinity）拒绝，别让脏数据进来
    fun setVolume(v: Float) {   // 设钢琴音量（0~1 → CC7 的 0~127）
        if (v.isNaN() || v.isInfinite()) return   // 非法值拒绝
        volume = v.coerceIn(0f, 1f)
        val cc7 = (volume * 127f).roundToInt().coerceIn(0, 127)   // 0~1 → 0~127
        channel?.controlChange(7, cc7)    // CC7 = 通道音量（MIDI 标准）
        channel?.controlChange(11, 127)   // CC11 = 表情（expression）：MIDI 里另一级增益，
                                          // 有的合成器默认很低 —— 拉满，别让它再打一次折扣
    }

    // 【设钢琴静音】m = true 静音 / false 恢复
    fun setMuted(m: Boolean) {   // 设钢琴静音（MIDI 通道静音）
        muted = m
        val ch = channel ?: return
        ch.setMute(m)          // MIDI 通道静音（规范级，比逐个 noteOff 干净）
        if (m) ch.allSoundOff()   // 静音瞬间把正在响/淡出的也立刻停（不留尾巴）
    }

    // 【试听键的音量】即时试听一声的力度跟着音量走（音量 0 时轻一点，静音时干脆不响）
    private fun previewVelocity(): Int = if (muted) 0 else (120f * volume.coerceIn(0f, 1f)).roundToInt().coerceIn(1, 120)

    // 【正在响的音符】pitch -> (开始帧, 结束帧)；防止同一音重复 noteOn
    private val activeNotes = HashMap<Int, LongRange>()   // 正在响的音符：pitch → 区间（防重复 noteOn）

    // 【noteOn 计数】发过多少次 noteOn（测试用：验证"播放线扫过音符时琴声真的被触发"）。
    // 【为什么需要它】"钢琴没声"这类问题，环境里没法录音验证（pw-record 录到的是麦克风），
    // 但"触发没触发"是纯逻辑 —— 计个数就是决定性证据。
    @Volatile var noteOnCount: Int = 0   // 发出 noteOn 的次数（测试断言用）
        private set
    @Volatile var lastNoteOnPitch: Int = -1   // 最近一次 noteOn 的音高（测试断言用：验证"响的是哪个音"）
        private set

    init {   // 构造时尝试打开合成器
        try {   // 打不开就降级，绝不抛给调用方
            val s = MidiSystem.getSynthesizer()   // JDK 自带的 Gervill
            s.open()   // 打开（会写 java.util.prefs，所以要 -Djava.util.prefs.userRoot）
            val ch = s.channels.getOrNull(0) ?: throw Exception("无 MIDI 通道")   // 第 0 通道；没有就抛
            ch.programChange(0)     // 0 号音色 = Acoustic Grand Piano（大钢琴）
            ch.controlChange(7, (volume * 127f).roundToInt().coerceIn(0, 127))   // CC7 = 音量（跟 volume 字段同步）
            ch.controlChange(11, 127)   // CC11 = 表情（MIDI 标准的另一级增益，默认可能很低）
            synth = s   // 成功：记下来
            channel = ch   // 成功：记下通道
            available = true   // 标记可用
        } catch (e: Throwable) {   // 打不开 → 静默降级：其余功能照常，只是没试听
            // 打不开合成器 → 静默降级：其余功能照常，只是没有试听
            available = false   // 打不开：标记不可用
        }
    }

    // ============================================
    // 【update】播放线扫过音符块：进入区间 → noteOn，离开 → noteOff
    // TunerState 每 16ms 调一次；notes = (显示音高, 帧区间) 列表
    // 有效音高范围 0~127（parseLyrics 的占位块 pitch=-1 会被跳过）
    // ============================================
    fun update(posFrames: Long, notes: List<Pair<Int, LongRange>>) {   // 播放线扫过音符块：进入区间 → noteOn，离开 → noteOff
        val ch = channel ?: return   // 没合成器就直接返回
        if (notes.isEmpty()) { allOff(); return }   // 一个音都没有 → 全部收音

        // 【提前量】注意：这里的 posFrames 已经是 TunerState 加过延迟补偿（lead）的值，
        // 本类不再自己算提前量 —— 补偿口径只放在 TunerState 一处，避免两处各猜一个常数。
        val shouldPlay = HashMap<Int, LongRange>()   // 这一刻"应该正在响"的音
        for ((pitch, range) in notes) {   // 逐个音符判断
            if (pitch < 0 || pitch > 127) continue        // 占位块/越界块跳过
            // 播放线（含提前量）在区间内 → 这个音要响
            if (posFrames >= range.first && posFrames < range.last) {   // 在区间内（起点已含提前量）
                shouldPlay[pitch] = range   // 记进"该响"表
            }
        }

        // 【该停的音】在响但不在 shouldPlay 里 → noteOff
        synchronized(activeNotes) {                    // 加锁：写线程和 UI 线程都会碰这张表
            val it = activeNotes.entries.iterator()   // 用迭代器（边遍历边删才安全）
            while (it.hasNext()) {   // 逐个检查正在响的音
                val e = it.next()   // 当前正在响的那个音
                if (!shouldPlay.containsKey(e.key)) {  // 这一刻不该响的音 → 收掉
                    ch.noteOff(e.key)   // 这一刻不该响 → 收掉
                    it.remove()                        // 从"正在响"表里移除（iterator 的 remove 才安全）
                }
            }
            // 【该响的音】在 shouldPlay 但还没响 → noteOn（力度跟着音量走）
            // 满力度 = 120（不顶到 127 是给混音留一点动态余量）；音量滑块再按比例收。
            // ★ 力度换算与即时试听（previewVelocity）用同一个算法，两处口径一致。
            val velocity = previewVelocity()
            for ((pitch, _) in shouldPlay) {   // 把该响但还没响的音补上
                if (!activeNotes.containsKey(pitch)) {   // 已经在响的不要重复 noteOn（会叠音）
                    ch.noteOn(pitch, velocity)   // 力度跟音量走（MIDI 标准内，跨平台一致）
                    noteOnCount++
                    lastNoteOnPitch = pitch
                    activeNotes[pitch] = shouldPlay[pitch]!!   // 记进"正在响"
                }
            }
        }
    }

    // ============================================
    // 【previewOn/previewOff】即时试听（短音）
    // 【什么时候用】给槽填简谱（1-7）或加减八度点时，当场响一声 ——
    // 用户按了键就必须立刻听到"这个音是什么"，不然打轴时只能在心里想象音高。
    // （钢琴窗本身不接受键盘输入，它只显示；见 PianoRollView 的说明。）
    // previewOn：立刻响；previewOff：立刻停
    // ============================================
    fun previewOn(pitch: Int, velocity: Int = previewVelocity()) {   // 试听：立刻响一声（填简谱/改八度点时用）
        val ch = channel ?: return   // 没合成器就返回
        if (pitch < 0 || pitch > 127) return   // 音高范围检查（MIDI 只有 0~127）
        if (muted) return   // 静音时干脆不响（连通道都不用碰）
        ch.noteOn(pitch, velocity)   // 发 noteOn（力度跟音量走）
        noteOnCount++
        lastNoteOnPitch = pitch
        synchronized(activeNotes) { activeNotes[pitch] = LongRange.EMPTY }   // 记进"正在响"（LongRange.EMPTY = 不是播放线扫的，是手点的）
        // 【自动收音】加音符块只是"试听一下这一声"，不该一直响。
        // 以前这里只 noteOn 没有 noteOff，音会挂到下一次 allOff 才停（比如暂停时），
        // 连敲几个键就叠成一团。这里起一个后台线程 600ms 后自动收音；
        // 播放线扫过时走的是 update() 那条路（有明确起止），不走这里。
        Thread({
            Thread.sleep(600)
            previewOff(pitch)
        }, "preview-autooff").apply { isDaemon = true; start() }
    }

    // 【试听收音】立刻停这一声
    fun previewOff(pitch: Int) {
        val ch = channel ?: return   // 没合成器就返回
        ch.noteOff(pitch)   // 发 noteOff
        synchronized(activeNotes) { activeNotes.remove(pitch) }   // 从"正在响"里移除
    }

    // ============================================
    // 【allOff】全部静音：暂停/拖动/切歌时必须调，绝不留挂音
    // ============================================
    fun allOff() {   // 全部静音：暂停/跳转/切歌时必须调，绝不留挂音
        val ch = channel ?: return   // 没合成器就返回
        synchronized(activeNotes) {   // 加锁：写线程和 UI 线程都会碰这张表
            for (pitch in activeNotes.keys) ch.noteOff(pitch)   // 逐个正常收音（有淡出）
            activeNotes.clear()   // 表清空
        }
        ch.allNotesOff()      // 通道级：所有 noteOn 全部停
        ch.allSoundOff()      // 声音级：连正在淡出的也立刻停（保证不留挂音）
    }

    // 【close】释放合成器（退出时调）
    fun close() {   // 释放合成器（界面销毁时调）
        try { allOff(); synth?.close() } catch (_: Exception) {}   // 先收音再关，异常忽略
        synth = null   // 置空
        channel = null   // 置空
        available = false   // 标记不可用
    }
}
