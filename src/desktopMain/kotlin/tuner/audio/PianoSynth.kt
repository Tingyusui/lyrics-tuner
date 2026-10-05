// ============================================
// 【PianoSynth.kt】纯 Kotlin 钢琴合成器（不依赖任何 Java 音频库、不依赖 JDK 内部 API）
//
// 【为什么要自己写】原来钢琴发声靠三样东西，每一样都在跨平台上咬过我们：
//   ① 离线烘轨用 Gervill 的"拉模式"接口（`com.sun.media.sound.AudioSynthesizer`）——
//      那是 **JDK 内部 API**：运行时必须加 `--add-exports=java.desktop/com.sun.media.sound=ALL-UNNAMED`，
//      在 IDEA / Compose 热重载里不传 jvmArgs 时还得**自己拉一个子 JVM** 去渲，那份 CLI 也要养着；
//   ② 实时试听用 `MidiSystem.getSynthesizer()`（Gervill）——虽然走的是公开 MIDI API，
//      但它要写 `java.util.prefs`（沙盒里直接抛 SecurityException，得再塞一个 -Djava.util.prefs.userRoot）；
//   ③ 两者都对"某些平台/某些 JVM 组合"敏感，功能探测、回退、校准代码越堆越多。
//   而钢琴发声这件事本身是**纯逻辑**（振荡器 + 包络 + 混音），完全可以在 Kotlin 里算干净：
//   于是有了这个文件 —— 没有 JDK 内部 API、没有子进程、没有能力探测，"本机不支持"这句话从此不存在。
//
// 【音色怎么来的：加法合成 + 分段衰减（都是确定性的，不用随机数）】
//   · 基频 + 一组泛音，泛音越高的初始振幅越小（钢琴的频谱包络）；
//   · 每个泛音**各衰减各的**：高泛音衰减快（敲击感），基频衰减慢（余韵）；
//   · 起音 3ms 升余弦（消除咔哒声）+ 一小簇极快衰减的高泛音当"槌击瞬间"的亮度；
//   · 力度（velocity）同时影响**响度**和**亮度**（力度大 → 高泛音多一点）。
//   · 不用随机数：同样的输入永远得到同样的采样，测试才能逐样本断言（工程规矩：能力/结果要可复现）。
//
// 【性能】每个音高渲一次 3 秒的"标准波形"缓存起来（`cache`），之后每个音符只是
//   "取前 N 帧 × 力度"的一次拷贝 —— 3 分钟的歌几百个音符，烘轨是几十毫秒级。
//   比原来反射调 Gervill 还快，且没有跨进程通信。
// ============================================
package tuner.audio

import tuner.Constants
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

object PianoSynth {

    // 【缓存时长】3 秒：钢琴衰减到基本听不见（更长的音符走"直接算"的慢路径，见 renderInto）
    private const val CACHE_SECONDS = 3.0

    // 【泛音表】相对振幅（钢琴大致是"基频最强、越高越弱"）；数量刻意少（7 个）：
    //   够像钢琴、又不至于让 3 分钟的歌烘轨变慢（性能与音色的取舍点）。
    private val HARMONICS = doubleArrayOf(1.0, 0.52, 0.30, 0.19, 0.12, 0.08, 0.05)

    // 【槌击簇】起音瞬间的高频泛音（number, 相对振幅, 衰减时间常数秒）
    //   为什么需要：只有"基频+泛音+慢衰减"听起来像风琴/口琴，钢琴的辨识度就在起音那一下的宽频谱。
    private val HAMMER = arrayOf(
        Triple(9, 0.10, 0.035),
        Triple(12, 0.06, 0.028),
        Triple(16, 0.04, 0.022),
    )

    // 【单音电平】0.30：单音够响（约 -10dB），又给和弦留了叠加空间
    private const val PEAK = 0.30f

    // ============================================
    // 【软限幅】为什么必须有它（这是自己写合成器最容易翻车的地方）：
    //   六个音一起响时线性叠加会到 1.8 倍满幅，直接交给 16bit 转换就是**硬削顶**——
    //   波形被削平，谐波失真听起来是"噼啪"的破音（实测就是这么被自己的测试抓出来的：
    //   六音和弦峰值顶到 32767）。
    //   这里用一个平滑的饱和曲线：低于 LIMIT_KNEE 完全保真（单音不受影响），
    //   超过之后按 tanh 压向上限 LIMIT_CEIL —— 严格单调、不会削平、不会翻号，
    //   听感是"轻轻压住"而不是破音（和真实乐器的过载很像）。
    //   上限刻意留在满幅之下（0.95），给"浮点 → 16bit 取整"留余量。
    // ============================================
    private const val LIMIT_KNEE = 0.70f
    private const val LIMIT_CEIL = 0.95f

    private fun softLimit(x: Float): Float {
        val a = if (x < 0f) -x else x
        if (a <= LIMIT_KNEE) return x
        val over = ((a - LIMIT_KNEE) / (1f - LIMIT_KNEE)).toDouble()
        val y = LIMIT_KNEE + (LIMIT_CEIL - LIMIT_KNEE) * kotlin.math.tanh(over).toFloat()
        return if (x < 0f) -y else y
    }

    // 【缓存】音高 → 归一化波形（3 秒，单声道 float，±PEAK 以内）。HashMap 只在烘轨/试听线程访问。
    private val cache = HashMap<Int, FloatArray>()

    /** MIDI 音高 → 频率（Hz）；A4 = 69 = 440Hz */
    fun frequency(pitch: Int): Double = 440.0 * 2.0.pow((pitch - 69) / 12.0)

    // ============================================
    // 【fundamentalDecay】基频衰减时间常数（秒）：低音余韵长、高音短（钢琴的物理特性）
    // ============================================
    private fun fundamentalDecay(pitch: Int): Double {
        val f = frequency(pitch)
        return (2.6 / (1.0 + f / 900.0)).coerceIn(0.35, 2.6)
    }

    // ============================================
    // 【noteBuffer】取（或生成）某个音高的"标准波形"：3 秒、单声道、已归一化
    // 缓存的意义：同一首歌里同一个音高往往出现几十次，只算一次
    // ============================================
    fun noteBuffer(pitch: Int, sampleRate: Int): FloatArray {
        val key = pitch * 1_000_000 + sampleRate   // 采样率也进 key（换采样率要重算）
        cache[key]?.let { return it }
        val frames = (CACHE_SECONDS * sampleRate).toInt()
        val buf = FloatArray(frames)
        val f0 = frequency(pitch)
        val tau0 = fundamentalDecay(pitch)
        // ============================================
        // 【音色升级（2026-10-05，用户："那个 kotlin 钢琴似乎很不错，优化优化音色"）】
        // 加了两样**真实钢琴的物理特征** —— 它们正是"像钢琴"与"像风琴"的分界：
        //   ① **非谐性（inharmonicity）**：钢琴弦有刚度，泛音不是严格的整数倍，
        //      而是 f_n = n·f₀·√(1 + B·n²)，**越高越偏离（偏高）**。B 随音区变化：
        //      低音弦粗 → B 大（更"浑"），高音弦细 → B 小（更"纯"）。
        //      没有这一条，频谱太整齐，听感会偏"电子"。
        //   ② **双段衰减（double decay）**：真实钢琴一个音有两次衰减 ——
        //      弦与音板耦合的**快速**初始衰减（敲击感）+ 弦自身的**慢**余韵。
        //      单段指数衰减听起来像拨弦/风琴；两段叠加才有钢琴的"叮——"。
        //   ③ 顺带按音区收敛亮度：高音区自然滚降（f₀ 越高，可用泛音越少、越高频越弱），
        //      低音区保留更多泛音（钢琴低音就是这么"厚"）。
        // 【实现取舍】用**递推乘因子**算指数衰减（每样本一次乘法），不用每样本调 exp() ——
        //   缓存里一个音高要算 3 秒 × 48k 采样 × 7 个泛音，两段各一次 exp 会明显变慢。
        // ============================================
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
        // ② 槌击簇（极快衰减的高频，只在开头有）
        for ((hn, amp, tau) in HAMMER) {
            val freq = f0 * hn
            if (freq > sampleRate / 2.0 * 0.95) continue
            val w = 2.0 * PI * freq / sampleRate
            for (i in 0 until frames) {
                val t = i.toDouble() / sampleRate
                buf[i] += (amp * exp(-t / tau) * sin(w * i)).toFloat()
            }
        }
        // ③ 起音 3ms 升余弦（消除第一个采样突跳引起的咔哒声）
        val attack = (0.003 * sampleRate).toInt().coerceAtLeast(2)
        for (i in 0 until attack) {
            val g = 0.5 - 0.5 * kotlin.math.cos(PI * i / attack)
            buf[i] = (buf[i] * g).toFloat()
        }
        // ④ 归一化到 PEAK（各音高振幅一致，音量才由力度和滑块决定）
        var peak = 0f
        for (v in buf) if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
        if (peak > 1e-6f) {
            val g = PEAK / peak
            for (i in buf.indices) buf[i] *= g
        }
        cache[key] = buf
        return buf
    }

    // ============================================
    // 【renderInto】把"一个音符"混进输出缓冲（**纯函数式**：只读缓存 + 累加到 out）
    //
    // startFrame / frames 都是**采样帧**（全工程的时间单位，见 Constants）；
    // velocity ∈ 0~1（响度 + 亮度）；out 是单声道 float 累加器（多声部靠多次调用叠加）。
    //
    // 【为什么末尾要 release】音符区间结束时信号还在响（钢琴余韵），直接截断会有"咔"的一声；
    // 这里在最后 RELEASE_SECONDS 内做个平滑收尾（线性淡出到 0），听感干净。
    // ============================================
    private const val RELEASE_SECONDS = 0.12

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

    // ============================================
    // 【render】音符清单 → 16bit **单声道** PCM（离线烘轨 / 导出 WAV 用）
    //
    // 【为什么是单声道 —— 这条是踩出来的】钢琴轨要交给 AudioPlayer 与伴奏"逐帧相加"，
    // 而那边的混音代码是 `pno[i0]`（**一个源帧取一个钢琴采样**，两个声道用同一个值）：
    //   · 返回立体声交织（长度 ×2）会让整条钢琴轨错位一倍（实测：本应 160000 帧变成 320000 帧，
    //     起振点也"晚"了 40000 帧——其实是索引被当成帧数读）；
    //   · 长度必须**恰好等于 totalFrames**（旧口径，PianoTrackTest 钉着）。
    // 【空谱 = 空轨】没有音符时返回长度 0 的数组（不是"totalFrames 个零"）——旧实现就是这么做的，
    //   而且 AudioPlayer 对 pno.size 做了越界保护，短轨 / 空轨都安全。
    // 【采样级同步】起振点写在音符的 startFrame 上，与伴奏在同一个源帧位置相加 → 零误差。
    // ============================================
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

    // 【默认力度】和旧的 MIDI 路径口径一致：120/127（不顶满，给混音留动态余量）
    const val DEFAULT_VELOCITY = 120f / 127f

    /** 试听时用的采样率：跟主播放流无关（自己一条输出线），用工程默认采样率 */
    val AUDITION_SAMPLE_RATE: Int get() = Constants.DEFAULT_SAMPLE_RATE
}
