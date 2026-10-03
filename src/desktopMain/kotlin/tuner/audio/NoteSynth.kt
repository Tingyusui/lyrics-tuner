// ============================================
// 【NoteSynth.kt】钢琴试听：纯 Kotlin 合成（波形来自 PianoSynth）+ 自己开一条输出线
//
// 【为什么不再是 Gervill/MIDI】原来这里用的是 `MidiSystem.getSynthesizer()`（JDK 自带 Gervill）：
//   · 它要写 `java.util.prefs`，在沙盒/受限环境里直接抛 SecurityException（构建脚本里得塞
//     `-Djava.util.prefs.userRoot=…` 才绕过去）；
//   · 它是"另一个合成器进程内的黑盒"：音量/静音只能走 MIDI 的 CC7/通道静音，
//     延迟要自己猜一个常数补偿（`latencyMs = 120`）；
//   · 同一个 JDK 里的"拉模式"接口还是内部 API（见 PianoSynth.kt 文件头的完整来历）。
//   现在改成：**波形自己算（PianoSynth）+ 输出线自己开（SourceDataLine）**，
//   音量/静音就是乘一个系数，延迟就是这条线自己的缓冲大小 —— 全都看得见、可测。
//
// 【结构】一条常驻输出线 + 一个混音线程：
//   · `voices` = 正在响的音（音高 + 波形 + 播放位置 + 力度），混音线程每块把它们叠加起来写出去；
//   · 写 `write()` 在缓冲区满时阻塞 —— 这就是我们的节拍器（和 AudioPlayer 同一个套路）；
//   · 所有对 `voices` 的读写都在 `lock` 里（UI 线程会点试听，混音线程在跑）。
// 【和主播放流的关系】这条线是**独立**的（试听/实时兜底用），不与伴奏那条混在一起；
//   正式播放时钢琴是【离线烘好的轨】混进伴奏流（采样级同步），不走这里 —— 见 PianoBaker。
// ============================================
package tuner.audio

import tuner.Constants
import java.util.Arrays
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import kotlin.math.roundToInt

class NoteSynth {

    // 【输出线】null = 本机开不了（无音频设备）→ 试听静默降级，其余功能照常
    private var line: SourceDataLine? = null

    // 【可用】输出线是否就绪（状态栏显示"试听：开/关"）
    @Volatile
    var available: Boolean = false
        private set

    // 【延迟补偿】自己的线缓冲小，补偿量比 MIDI 那个 120ms 小得多（默认 40ms）。
    // ★ 口径仍只放在 TunerState 一处：它加提前量，这里不再自己猜（沿用旧注释的约定）。
    @Volatile
    var latencyMs: Int = 40

    // 【音量与静音】钢琴这条线（字帧/伴奏那条在 AudioPlayer 里；两条互不影响）
    @Volatile
    var volume: Float = 1.0f
        private set

    @Volatile
    var muted: Boolean = false
        private set

    // 【统计】发过多少次"起音"（测试用：验证播放线扫过音符时琴声真的被触发）
    @Volatile
    var noteOnCount: Int = 0
        private set

    @Volatile
    var lastNoteOnPitch: Int = -1
        private set

    // ============================================
    // 【内部：混音线程与声部】
    // ============================================
    private val sampleRate = Constants.DEFAULT_SAMPLE_RATE

    private class Voice(
        val pitch: Int,
        val buf: FloatArray,     // 波形（PianoSynth 的缓存，只读）
        val gain: Float,         // 力度 × 亮度换算后的增益
        var pos: Int = 0,        // 已经播到第几帧
        var fadeLeft: Int = 0,   // > 0 = 正在收尾淡出（剩下的帧数），淡完就移除
    )

    private val lock = Object()
    private val voices = ArrayList<Voice>()

    // 【块大小】512 帧 ≈ 12.8ms @40kHz：够小（延迟低）又不至于让混音线程太忙
    private val chunkFrames = 512
    // 【线缓冲】2048 帧 ≈ 51ms：write() 满时阻塞，成为节拍器
    private val lineBufferFrames = 2048
    // 【收尾淡出】5ms：避免"立刻停"带来的咔哒声
    private val fadeFrames = (0.005 * Constants.DEFAULT_SAMPLE_RATE).toInt().coerceAtLeast(8)

    @Volatile private var running = false

    init {
        openLine()
    }

    private fun openLine() {
        try {
            val fmt = AudioFormat(   // 16bit 小端立体声（和工程里其它输出一致）
                AudioFormat.Encoding.PCM_SIGNED,
                sampleRate.toFloat(), 16, 2, 4, sampleRate.toFloat(), false,
            )
            val l = AudioSystem.getSourceDataLine(fmt)
            l.open(fmt, lineBufferFrames * 4)   // 4 = 一帧字节数（立体声 16bit）
            l.start()
            line = l
            available = true
            running = true
            Thread({ mixLoop() }, "piano-voices").apply { isDaemon = true; start() }
        } catch (e: Throwable) {
            // 开不了线（无音频设备/被占用）→ 静默降级：界面照常，只是没试听
            available = false
            line = null
        }
    }

    // ============================================
    // 【mixLoop】混音线程：每块把正在响的声部叠加 → 乘音量/静音 → 写出去
    // 写出去那一刻如果缓冲满就会阻塞，天然按实时速度推进（不需要 sleep 校准）
    // ============================================
    private fun mixLoop() {
        val mix = FloatArray(chunkFrames)
        val bytes = ByteArray(chunkFrames * 4)
        while (running) {
            Arrays.fill(mix, 0f)
            synchronized(lock) {
                val it = voices.iterator()
                while (it.hasNext()) {
                    val v = it.next()
                    var i = 0
                    var done = false   // 这一块里"淡出淡完了" → 整块结束就移除
                    while (i < chunkFrames && v.pos < v.buf.size) {
                        var s = v.buf[v.pos] * v.gain
                        if (v.fadeLeft > 0) {                      // 收尾淡出（5ms，避免咔哒）
                            s *= v.fadeLeft.toFloat() / fadeFrames
                            v.fadeLeft--
                            if (v.fadeLeft == 0) done = true
                        }
                        mix[i] += s
                        v.pos++
                        i++
                        if (done) break
                    }
                    if (done || v.pos >= v.buf.size) it.remove()   // 淡完了 / 播完了 → 移除
                }
            }
            val g = if (muted) 0f else volume
            for (i in 0 until chunkFrames) {
                val s = (mix[i] * g).coerceIn(-1f, 1f)
                val v = (s * 32767f).toInt().toShort()
                bytes[i * 4] = (v.toInt() and 0xFF).toByte()
                bytes[i * 4 + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
                bytes[i * 4 + 2] = bytes[i * 4]
                bytes[i * 4 + 3] = bytes[i * 4 + 1]
            }
            val l = line ?: break
            try {
                l.write(bytes, 0, bytes.size)   // 缓冲满时阻塞 = 实时节拍器
            } catch (e: Throwable) {
                break   // 线被关掉（退出/设备掉了）→ 结束线程
            }
        }
    }

    // ============================================
    // 【startVoice】起一个声部（内部用）
    // 力度 → 增益的换算沿用旧口径（120/127 满力度，不顶满，给混音留余量）
    // ============================================
    private fun startVoice(pitch: Int, velocity01: Float): Boolean {
        if (pitch < 0 || pitch > 127) return false
        if (muted) return false                       // 静音时干脆不响
        val v = velocity01.coerceIn(0f, 1f)
        if (v <= 0f) return false
        val buf = PianoSynth.noteBuffer(pitch, sampleRate)
        synchronized(lock) {
            voices.removeAll { it.pitch == pitch }    // 同一个音不叠（旧实现也是这个语义）
            voices.add(Voice(pitch, buf, gain = v * (0.55f + 0.45f * v)))
        }
        noteOnCount++
        lastNoteOnPitch = pitch
        return true
    }

    /** 停一个音：不立刻掐掉，先淡出 5ms（免得咔哒） */
    private fun stopVoice(pitch: Int) {
        synchronized(lock) {
            for (v in voices) if (v.pitch == pitch) v.fadeLeft = fadeFrames
        }
    }

    // ============================================
    // 【音量 / 静音】
    // 现在就是"混音时乘一个系数"，不再走 MIDI 的 CC7/通道静音 —— 效果一样、可移植性更好
    // （旧注释里"CC7 比 MASTER_GAIN 可移植"的顾虑，在"自己混音"这条路上自然消失了）
    // ============================================
    fun setVolume(v: Float) {
        if (v.isNaN() || v.isInfinite()) return       // 非法值拒绝（保持旧行为）
        volume = v.coerceIn(0f, 1f)
    }

    fun setMuted(m: Boolean) {
        muted = m
        if (m) allOff()                               // 静音瞬间把正在响的也收掉（不留尾巴）
    }

    // ============================================
    // 【update】播放线扫过音符块：进入区间 → 起声部，离开 → 收声部
    // TunerState 每 16ms 调一次；notes = (显示音高, 帧区间) 列表
    // ★ 语义与旧实现完全一致（含计数、去重、越界音高跳过），只是发声从 MIDI 换成了自己的合成。
    //   它在正式播放时基本不会被用到（钢琴已经离线烘进伴奏流，采样级同步）；只在
    //   "钢琴轨还没烘好用户就按了播放"时兜底。
    // ============================================
    fun update(posFrames: Long, notes: List<Pair<Int, LongRange>>) {
        if (!available) return
        if (notes.isEmpty()) { allOff(); return }

        val shouldPlay = HashMap<Int, LongRange>()
        for ((pitch, range) in notes) {
            if (pitch < 0 || pitch > 127) continue
            if (posFrames >= range.first && posFrames < range.last) shouldPlay[pitch] = range
        }
        val velocity = if (muted) 0f else (120f * volume.coerceIn(0f, 1f)) / 127f
        synchronized(lock) {
            // 该停的：正在响但不在 shouldPlay 里
            for (v in voices) if (!shouldPlay.containsKey(v.pitch) && v.fadeLeft == 0) v.fadeLeft = fadeFrames
            // 该响的：在 shouldPlay 里、且没有活着的声部
            for ((pitch, _) in shouldPlay) {
                if (voices.none { it.pitch == pitch && it.fadeLeft == 0 }) startVoice(pitch, velocity)
            }
        }
    }

    // ============================================
    // 【previewOn/previewOff】即时试听（给槽填简谱、加减八度点时当场响一声）
    // 行为和旧实现一致：响 600ms 自动收；静音时不响。
    // ============================================
    fun previewOn(pitch: Int, velocity: Int = previewVelocity()) {
        if (pitch < 0 || pitch > 127) return
        if (!startVoice(pitch, velocity / 127f)) return
        Thread({
            Thread.sleep(600)                         // 旧行为：600ms 后自动收音
            stopVoice(pitch)
        }, "preview-autooff").apply { isDaemon = true; start() }
    }

    fun previewOff(pitch: Int) {
        stopVoice(pitch)
    }

    /** 试听力度：跟主音量走（静音时为 0 → 不响） */
    private fun previewVelocity(): Int =
        if (muted) 0 else (120f * volume.coerceIn(0f, 1f)).roundToInt().coerceIn(1, 120)

    // ============================================
    // 【allOff】全部收音：暂停/跳转/切歌时必须调，绝不留挂音
    // ============================================
    fun allOff() {
        synchronized(lock) {
            for (v in voices) v.fadeLeft = fadeFrames     // 都走 5ms 淡出（不留咔哒）
        }
    }

    /** 【测试/诊断用】当前正在响的声部数（含正在淡出的） */
    fun activeVoiceCount(): Int = synchronized(lock) { voices.size }

    // 【close】释放输出线（退出时调）
    fun close() {
        allOff()
        running = false
        try {
            line?.stop()
            line?.close()
        } catch (_: Throwable) {
        }
        line = null
        available = false
    }
}
