// 纯 Kotlin 钢琴合成器：不依赖 Java 音频库、不依赖 JDK 内部 API、没有子进程。原来靠 Gervill
//（离线烘轨要 --add-exports 内部 API、试听要写 java.util.prefs）两条路都在跨平台上咬过我们，而发声本身是纯逻辑。
// 音色 = 加法合成 + 分段衰减（高泛音衰减快、基频慢）、起音 3ms 升余弦、力度同时影响响度与亮度；
// 不用随机数，同样输入永远同样采样，测试才能逐样本断言。
package tuner.audio

import tuner.Constants
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

object PianoSynth {

    private const val CACHE_SECONDS = 3.0   // 钢琴衰减到基本听不见；更长的音符走"直接算"的慢路径（见 renderInto）

    // 泛音相对振幅。数量刻意少（7 个）：够像钢琴，又不至于让 3 分钟的歌烘轨变慢。
    private val HARMONICS = doubleArrayOf(1.0, 0.52, 0.30, 0.19, 0.12, 0.08, 0.05)

    // 槌击簇：起音瞬间的高频泛音（number, 相对振幅, 衰减时间常数秒）。
    // 只有"基频+泛音+慢衰减"听起来像风琴，钢琴的辨识度就在起音那一下的宽频谱。
    private val HAMMER = arrayOf(
        Triple(9, 0.10, 0.035),
        Triple(12, 0.06, 0.028),
        Triple(16, 0.04, 0.022),
    )

    private const val PEAK = 0.30f   // 单音够响（约 -10dB），又给和弦留了叠加空间

    // 软限幅：六音和弦线性叠加到 1.8 倍满幅，直接转 16bit 就是硬削顶（实测峰值顶到 32767 听着噼啪）。
    // 低于 LIMIT_KNEE 完全保真，超过后按 tanh 压向 LIMIT_CEIL（严格单调、不削平不翻号），上限留在满幅之下给取整留余量。
    private const val LIMIT_KNEE = 0.70f
    private const val LIMIT_CEIL = 0.95f

    private fun softLimit(x: Float): Float {
        val a = if (x < 0f) -x else x
        if (a <= LIMIT_KNEE) return x
        val over = ((a - LIMIT_KNEE) / (1f - LIMIT_KNEE)).toDouble()
        val y = LIMIT_KNEE + (LIMIT_CEIL - LIMIT_KNEE) * kotlin.math.tanh(over).toFloat()
        return if (x < 0f) -y else y
    }

    private val cache = HashMap<Int, FloatArray>()   // 音高 → 归一化波形（3 秒，单声道 float，±PEAK 以内）

    /** MIDI 音高 → 频率（Hz）；A4 = 69 = 440Hz */
    fun frequency(pitch: Int): Double = 440.0 * 2.0.pow((pitch - 69) / 12.0)

    /** 基频衰减时间常数（秒）：低音余韵长、高音短（钢琴的物理特性） */
    private fun fundamentalDecay(pitch: Int): Double {
        val f = frequency(pitch)
        return (2.6 / (1.0 + f / 900.0)).coerceIn(0.35, 2.6)
    }

    /** 取（或生成）某个音高的"标准波形"：3 秒、单声道、已归一化。同一个音高往往出现几十次，只算一次。 */
    fun noteBuffer(pitch: Int, sampleRate: Int): FloatArray {
        val key = pitch * 1_000_000 + sampleRate   // 采样率也进 key（换采样率要重算）
        cache[key]?.let { return it }
        val frames = (CACHE_SECONDS * sampleRate).toInt()
        val buf = FloatArray(frames)
        val f0 = frequency(pitch)
        val tau0 = fundamentalDecay(pitch)
        // 两条"像钢琴"与"像风琴"的分界：① 非谐性 —— 泛音是 f_n = n·f₀·√(1 + B·n²)，越高越偏高（低音弦粗 B 大）；
        // ② 双段衰减 —— 弦与音板耦合的快衰减（敲击感）+ 弦自身的慢余韵（单段指数衰减像拨弦）。
        // 指数衰减用递推乘因子（每样本一次乘法），不用每样本调 exp()：3 秒 × 48k × 7 个泛音会明显变慢。
        val b0 = 0.00015 * (220.0 / f0).pow(0.8)                    // 非谐系数 B（低音大、高音小）
        for (h in HARMONICS.indices) {
            val hn = h + 1
            val freq = f0 * hn * kotlin.math.sqrt(1.0 + b0 * hn * hn)   // ★ 非谐：泛音偏高（越高越偏）
            if (freq > sampleRate / 2.0 * 0.95) continue            // 超过奈奎斯特就不画（免得混叠成噪音）
            // 音区亮度收敛：高音区的泛音整体压暗（f₀ 越高滚降越早）
            val rolloff = exp(-(hn * f0) / 6500.0)
            val amp = HARMONICS[h] * rolloff
            val tau = tau0 / hn.toDouble().pow(0.75)                // 高泛音衰减更快
            val w = 2.0 * PI * freq / sampleRate
            // 双段衰减：35% 走快段（τ/4）、65% 走慢段（τ）—— 递推乘因子，不用 exp
            val fastAmp = 0.35
            val fastK = exp(-1.0 / (tau / 4.0 * sampleRate))
            val slowK = exp(-1.0 / (tau * sampleRate))
            var fast = fastAmp
            var slow = 1.0 - fastAmp
            for (i in 0 until frames) {
                buf[i] += (amp * (fast + slow) * sin(w * i)).toFloat()
                fast *= fastK
                slow *= slowK
            }
        }
        // 槌击簇（极快衰减的高频，只在开头有）
        for ((hn, amp, tau) in HAMMER) {
            val freq = f0 * hn
            if (freq > sampleRate / 2.0 * 0.95) continue
            val w = 2.0 * PI * freq / sampleRate
            for (i in 0 until frames) {
                val t = i.toDouble() / sampleRate
                buf[i] += (amp * exp(-t / tau) * sin(w * i)).toFloat()
            }
        }
        // 起音 3ms 升余弦（消除第一个采样突跳引起的咔哒声）
        val attack = (0.003 * sampleRate).toInt().coerceAtLeast(2)
        for (i in 0 until attack) {
            val g = 0.5 - 0.5 * kotlin.math.cos(PI * i / attack)
            buf[i] = (buf[i] * g).toFloat()
        }
        // 归一化到 PEAK（各音高振幅一致，音量才由力度和滑块决定）
        var peak = 0f
        for (v in buf) if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
        if (peak > 1e-6f) {
            val g = PEAK / peak
            for (i in buf.indices) buf[i] *= g
        }
        cache[key] = buf
        return buf
    }

    private const val RELEASE_SECONDS = 0.12

    /** 把一个音符混进输出缓冲（只读缓存 + 累加到 out）；startFrame / frames 都是**采样帧**。
     *  末尾 0.12s 线性淡出：区间结束时信号还在响（余韵），直接截断会有"咔"的一声。 */
    fun renderInto(
        out: FloatArray,
        pitch: Int,
        startFrame: Int,
        frames: Int,
        sampleRate: Int,
        velocity: Float,
    ) {
        if (frames <= 0 || velocity <= 0f) return
        if (pitch < 0 || pitch > 127) return
        val vel = velocity.coerceIn(0f, 1f)
        // 力度 → 响度；力度也影响亮度（弱奏暗一点）：弱奏时把高频泛音整体压一压
        val gain = vel * (0.55f + 0.45f * vel)
        val bright = 0.55f + 0.45f * vel
        val buf = noteBuffer(pitch, sampleRate)
        val release = (RELEASE_SECONDS * sampleRate).toInt().coerceAtLeast(2)
        val from = maxOf(0, -startFrame)                     // 起点在 0 之前时跳过一段（夹取）
        for (i in from until frames) {
            val pos = startFrame + i
            if (pos < 0 || pos >= out.size) continue
            val src = if (i < buf.size) buf[i] else continue   // 超过缓存长度：余韵已极小，直接不画（省时间）
            // 亮度：把"与上一采样之差"当作高频分量，按力度加回去（极简的高频倾斜）
            val hi = if (i > 0 && i - 1 < buf.size) (src - buf[i - 1]) else 0f
            var v = src + hi * (bright - 0.55f) * 1.2f
            // 收尾淡出（最后 release 帧）
            val remain = frames - i
            if (remain < release) v *= remain.toFloat() / release
            out[pos] += v * gain
        }
    }

    // 音符清单 → 16bit **单声道** PCM（离线烘轨 / 导出 WAV 用）。
    // ★ 必须单声道且长度恰好 = totalFrames：AudioPlayer 是 `pno[i0]`（一个源帧取一个钢琴采样，两声道共用）。
    // 返回立体声交织（长度 ×2）会让整条钢琴轨错位一倍（实测本应 160000 帧变成 320000 帧，起振点也"晚"了 40000 帧）。
    // 空谱 = 长度 0 的数组（不是"totalFrames 个零"，旧口径，PianoTrackTest 钉着），AudioPlayer 对 pno.size 有越界保护。
    fun render(notes: List<NoteEvent>, totalFrames: Long, sampleRate: Int): ShortArray {
        if (totalFrames <= 0 || notes.isEmpty()) return ShortArray(0)   // 空工程 / 空谱：空轨
        val mono = FloatArray(totalFrames.toInt())
        for (n in notes) {
            renderInto(
                out = mono,
                pitch = n.pitch,
                startFrame = n.startFrame.toInt(),
                frames = (n.endFrame - n.startFrame).toInt(),
                sampleRate = sampleRate,
                velocity = DEFAULT_VELOCITY,
            )
        }
        val pcm = ShortArray(mono.size)
        for (i in mono.indices) pcm[i] = (softLimit(mono[i]) * 32767f).toInt().toShort()
        return pcm
    }

    // 和旧的 MIDI 路径口径一致：120/127（不顶满，给混音留动态余量）★ 起振点写在音符 startFrame 上 = 零误差。
    const val DEFAULT_VELOCITY = 120f / 127f

    /** 试听时用的采样率：跟主播放流无关（自己一条输出线），用工程默认采样率 */
    val AUDITION_SAMPLE_RATE: Int get() = Constants.DEFAULT_SAMPLE_RATE
}
