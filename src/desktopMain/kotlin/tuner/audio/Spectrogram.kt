// ============================================
// 【Spectrogram.kt】音频"旋律可视化"谱图（给钢琴窗当半透明衬底）
//
// 【用户要求（最新一版）】"mel 谱图帧率要高、分辨率要高、要清晰，这个很重要；
//   实在不行用小波变换；还有阈值设高一点，或者创建一个能调阈值的滑块。"
//
// 【为什么用 STFT 而不是小波 / CQT】这决定是权衡过的，不是偷懒：
//   · 小波（CQT）的好处是"低频长窗、高频短窗"的时频自适应；但它要做数十个不同长度的
//     滤波器卷积，纯 Kotlin 实现 3 分钟音频要几十秒，或者得引入 FFT 重采样那套复杂算法。
//   · 而钢琴窗只看 100~2000Hz 的旋律线：4096 点窗（9.77Hz 分辨率）已经能分开 G3 以上的半音
//     （G3=196Hz，半音间隔 11.6Hz > 9.77Hz），低频那点差别本来也不是旋律要看的东西。
//   · 真正决定"看起来清不清晰"的是【时间列有多密】和【画的时候有没有做插值】——
//     这两项做好了，观感提升比换小波大得多。所以本版把力气花在这两处。
//
// 【本版为了"更清晰"做的四件事】
//   ① 时间列加密 4 倍：hop 1024 → 256（25.6ms → 6.4ms 一列，39 → 156 帧/秒）。
//      STFT 的窗长没变（频率分辨率不变），但重叠窗让能量的"起音斜坡"被描得更细，
//      看上去音符边界更利落 —— 对打轴来说正好是"这一声从哪一帧开始"更容易看准。
//   ② 频率格加密 2 倍：48 → 96 格（每半音约 1.85 格），并且用【线性插值】取该格的幅度
//      （不再取最近的一个 FFT 频点），画面不会有"台阶格子"。
//   ③ 并行计算：列之间互不依赖，按 CPU 核数分块并行（每块用自己的 FFT 缓冲，无锁）。
//      列数翻了 4 倍，靠并行把总时间压回 1~3 秒（后台一次，不打扰界面）。
//   ④ 绘制时线性插值放大（见 SpectrogramLayer.kt 的 filterQuality）——
//      这一条对"清不清晰"影响最大：48 格放大到 367 像素高，不插值就是一片横条纹。
//
// 【参数】（40kHz 素材）
//   fftSize = 4096 → 频率分辨率 40000/4096 ≈ 9.8Hz
//   hop     = 256  → 每列 6.4ms（156 列/秒）
//   频段    = 100Hz ~ 2000Hz（人声/钢琴旋律的主要能量）
//   分箱    = 96 个对数等宽格（100→2000Hz 跨 4.32 个八度 ≈ 每格 0.045 八度 ≈ 半个半音）
// ============================================
package tuner.audio

import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================
// 【Spectrogram】一张算好的谱图（不可变；能量已归一化到 0..1）
// data 的排列：[时间帧][频率格] 行优先（frame * binCount + bin）
// ============================================
class Spectrogram internal constructor(
    val frameCount: Int,        // 时间列数（每 hopFrames 个源采样一列）
    val binCount: Int,          // 频率格数（对数等宽）
    val hopFrames: Int,         // 时间步长（源采样帧）
    val fftSize: Int,           // STFT 窗口长度（源采样点）
    val minFreqHz: Double,      // 最低频率（第 0 格的中心频率）
    val maxFreqHz: Double,      // 最高频率（最后一格的中心频率）
    private val data: FloatArray,
) {
    /** 取某一列某一格的能量（0..1，越亮 = 那个频率在那个时刻越响）；越界返回 0 */
    fun at(frame: Int, bin: Int): Float {
        if (frame < 0 || frame >= frameCount || bin < 0 || bin >= binCount) return 0f
        return data[frame * binCount + bin]
    }

    /** 第 bin 格的中心频率（Hz） */
    fun binFrequency(bin: Int): Double {
        if (binCount <= 1) return minFreqHz
        val t = bin.toDouble() / (binCount - 1)
        return minFreqHz * (maxFreqHz / minFreqHz).pow(t)   // 对数等宽
    }

    // ============================================
    // 【谱图覆盖的音高范围】—— 钢琴窗"只显示这一段"的依据
    // 用户要求："钢琴窗直接不要 mel 谱图之外的部分"：谱图只分析 100~2000Hz，
    // 那钢琴窗的可滚动音域就夹在这段对应的音高里（约 43~96，即 G2~C7），
    // 于是画面上不会出现"一大片没有谱图的空白音区"，谱图也永远铺满钢琴窗。
    // ============================================
    val minPitch: Int get() = floor(pitchOfFrequency(minFreqHz)).toInt()    // 100Hz ≈ 43.3 → 43
    val maxPitch: Int get() = ceil(pitchOfFrequency(maxFreqHz)).toInt()     // 2000Hz ≈ 95.2 → 96

    /** 谱图覆盖的音高范围（闭区间） */
    val pitchRange: IntRange get() = minPitch..maxPitch

    // ============================================
    // 【源帧 → 谱图列】把工程的采样帧（Long）换成谱图列号（供绘制层用）
    // ⚠️ STFT 的第 k 列覆盖的是 [k*hop, k*hop + fftSize) 这段声音，它的"中心"在
    //    k*hop + fftSize/2。所以画图时的对应关系是：
    //      源帧 f ↔ 列 (f - fftSize/2) / hop
    //    不做这个补偿的话整张谱图会整体偏右半个窗长（约 51ms），
    //    看起来"谱图比唱的声音晚一点" —— 打轴时这就是明显的错位。
    // ============================================
    fun frameToColumn(sourceFrame: Long): Double =
        (sourceFrame - fftSize / 2.0) / hopFrames

    /** 谱图第 column 列对应源时间轴上的哪个采样帧（列中心） */
    fun columnToFrame(column: Double): Long = (column * hopFrames + fftSize / 2.0).toLong()

    companion object {
        // 【参数】见文件头"参数"
        const val FFT_SIZE = 4096
        const val HOP_FRAMES = 256        // 6.4ms 一列（156 列/秒）——用户要求"帧率要高"
        const val BIN_COUNT = 96          // 96 格（每半音约 1.85 格）——用户要求"分辨率要高"
        const val MIN_FREQ_HZ = 100.0
        const val MAX_FREQ_HZ = 2000.0
        private const val DB_FLOOR = -75.0        // 归一化下限（比这更轻的都算静音）

        // 【显示阈值默认值】"功率太低不显示"的那条线（0.80 ≈ 比峰值低 2dB，只留最响的部分）。
        // ★ 放在 audio 层而不是 ui 层：app（TunerState）也要用它，而依赖方向是 ui → app → audio，
        //   app 反向 import ui 的常量就乱套了。用户在控制条上的滑块调的就是这个值。
        // 【阈值范围】用户要求（2026-09-25）："把阈值改成 0% 到 100%" —— 全范围开放：
        //   有了纯人声谱（原曲 − 伴奏，伴奏消掉）之后 0% 也能看清旋律（底噪都消掉了），
        //   100% 只留最强格。默认仍是 80%（原曲模式下它才是"看得清"的值）。
        const val MIN_DISPLAY_THRESHOLD = 0.0f
        const val DEFAULT_DISPLAY_THRESHOLD = 0.80f
        const val MAX_DISPLAY_THRESHOLD = 1.0f

        // ============================================
        // 【频率 ↔ 连续音高】440Hz = A4 = MIDI 69（十二平均律的两个方向）
        // 放在 audio 层：app（八度点校验）与 ui（谱图贴图）都要用，
        // 而依赖方向是 ui → app → audio，所以只能放在这里最底层。
        // ============================================
        fun pitchOfFrequency(freq: Double): Double = 69.0 + 12.0 * ln(freq / 440.0) / ln(2.0)
        fun frequencyOfPitch(pitch: Double): Double = 440.0 * 2.0.pow((pitch - 69.0) / 12.0)

        // ============================================
        // 【build】从整曲 PCM 算一张谱图（后台线程调用；太短的音频返回 null）
        //
        // 【并行】列与列之间完全独立（每列只读自己那一段 PCM），所以按 CPU 核数分块并行，
        // 每块自己 new 一份 FFT 缓冲 —— 无共享写入、无需加锁，是最省事的并行方式。
        // 这也是"帧率提高 4 倍"还能保持在 1~3 秒内算完的原因。
        // ============================================
        fun build(pcm: ShortArray, channels: Int, sampleRate: Int): Spectrogram? {
            if (channels <= 0 || sampleRate <= 0) return null
            val totalFrames = pcm.size / channels
            if (totalFrames < FFT_SIZE) return null                  // 太短，做不了 STFT

            // ① 【降混成单声道】谱图只看旋律，不需要立体声（省一半计算）
            val mono = FloatArray(totalFrames)
            for (i in 0 until totalFrames) {
                var sum = 0f
                for (c in 0 until channels) sum += pcm[i * channels + c]
                mono[i] = sum / channels
            }

            // ② 【Hann 窗】两端渐弱，减少"截断"造成的频谱泄漏（不然每个音都会拖出假的旁瓣）
            val window = FloatArray(FFT_SIZE) { i ->
                (0.5 - 0.5 * cos(2.0 * PI * i / (FFT_SIZE - 1))).toFloat()
            }

            val columns = ((totalFrames - FFT_SIZE) / HOP_FRAMES) + 1
            val dbs = FloatArray(columns * BIN_COUNT)                // 先存 dB，最后原地归一化成 0..1

            // ③ 【每个频率格的中心频率】对数等宽（见文件头）
            val freqStep = sampleRate.toDouble() / FFT_SIZE          // 每个 FFT 频点多少 Hz
            val binFreqs = DoubleArray(BIN_COUNT) { k ->
                MIN_FREQ_HZ * (MAX_FREQ_HZ / MIN_FREQ_HZ).pow(k.toDouble() / (BIN_COUNT - 1))
            }
            // 预先算好每格对应的 FFT 频点位置（浮点）与插值权重，省掉内层循环里的除法
            val binPos = FloatArray(BIN_COUNT) { k -> (binFreqs[k] / freqStep).toFloat() }

            // ④ 【并行算所有列】
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)
                .coerceAtMost(columns)
            val localMax = FloatArray(threads) { -200f }
            if (threads <= 1) {
                computeRange(0, columns, mono, window, dbs, binPos, 0, localMax)
            } else {
                val pool = Executors.newFixedThreadPool(threads)
                try {
                    val tasks = (0 until threads).map { t ->
                        pool.submit {
                            val from = columns * t / threads
                            val to = columns * (t + 1) / threads
                            computeRange(from, to, mono, window, dbs, binPos, t, localMax)
                        }
                    }
                    tasks.forEach { it.get() }                      // 等全部算完（异常会在这里抛出）
                } finally {
                    pool.shutdown()
                }
            }
            val maxDb = localMax.max()

            // ⑤ 【归一化】以全局最大值为 0dB 参考，往下 DB_FLOOR dB 映射到 0..1（原地改，省一份内存）
            if (maxDb > DB_FLOOR) {
                val span = -DB_FLOOR                                 // 例如 75dB 动态范围
                for (i in dbs.indices) {
                    val v = ((dbs[i] - maxDb) / span + 1.0).toFloat() // maxDb → 1，maxDb-75 → 0
                    dbs[i] = v.coerceIn(0f, 1f)
                }
            }
            return Spectrogram(columns, BIN_COUNT, HOP_FRAMES, FFT_SIZE, MIN_FREQ_HZ, MAX_FREQ_HZ, dbs)
        }

        // ============================================
        // 【算一段列】[from, to) —— 每个线程调一次，用自己独立的 FFT 缓冲（无锁）
        // slot 是这块结果在 localMax 里的下标（用来汇总全局最大值）
        // ============================================
        private fun computeRange(
            from: Int,
            to: Int,
            mono: FloatArray,
            window: FloatArray,
            dbs: FloatArray,
            binPos: FloatArray,
            slot: Int,
            localMax: FloatArray,
        ) {
            val re = FloatArray(FFT_SIZE)
            val im = FloatArray(FFT_SIZE)
            val half = FFT_SIZE / 2f
            var myMax = -200f
            for (col in from until to) {
                val offset = col * HOP_FRAMES
                // 取一窗、乘窗函数、实部装信号、虚部清零
                for (i in 0 until FFT_SIZE) {
                    re[i] = mono[offset + i] * window[i]
                    im[i] = 0f
                }
                fft(re, im)
                val base = col * BIN_COUNT
                for (k in 0 until BIN_COUNT) {
                    // 【线性插值】格中心落在两个 FFT 频点之间时按距离加权 ——
                    // 直接取最近频点会让画面出现"台阶格子"（同一格的相邻列忽明忽暗）。
                    val pos = binPos[k]
                    val i0 = pos.toInt()
                    val frac = pos - i0
                    val m0 = magAt(re, im, i0, half)
                    val m1 = magAt(re, im, i0 + 1, half)
                    val mag = m0 + (m1 - m0) * frac
                    val db = (20.0 * log10(mag.toDouble() + 1e-7)).toFloat()   // 转 dB（对数刻度，和人耳一致）
                    dbs[base + k] = db
                    if (db > myMax) myMax = db
                }
            }
            localMax[slot] = myMax
        }

        /** 取第 idx 个 FFT 频点的幅度（已归一化掉 FFT 的 N 倍增益）；越界返回 0 */
        private inline fun magAt(re: FloatArray, im: FloatArray, idx: Int, half: Float): Float {
            if (idx <= 0 || idx >= re.size / 2) return 0f
            return sqrt(re[idx] * re[idx] + im[idx] * im[idx]) / half
        }

        // ============================================
        // 【FFT】原地 radix-2 Cooley-Tukey（迭代版，长度必须是 2 的幂）
        // 输入：re 实数、im 全 0；输出：re/im 是频域复数（共轭对称，前半段有效）
        // ============================================
        internal fun fft(re: FloatArray, im: FloatArray) {
            val n = re.size
            require(n > 0 && (n and (n - 1)) == 0) { "FFT 长度必须是 2 的幂：$n" }

            // ① 【位反转置换】把输入按二进制下标倒序重排（迭代版 FFT 的前提）
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j or bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }

            // ② 【蝶形运算】逐级合并：len = 2,4,8…n
            var len = 2
            while (len <= n) {
                val ang = -2.0 * PI / len
                val wr = cos(ang).toFloat()
                val wi = sin(ang).toFloat()
                var i = 0
                while (i < n) {
                    var curRe = 1f
                    var curIm = 0f
                    val half = len shr 1
                    for (k in 0 until half) {
                        val aRe = re[i + k]; val aIm = im[i + k]
                        val bRe = re[i + k + half]; val bIm = im[i + k + half]
                        val vRe = bRe * curRe - bIm * curIm
                        val vIm = bRe * curIm + bIm * curRe
                        re[i + k] = aRe + vRe; im[i + k] = aIm + vIm
                        re[i + k + half] = aRe - vRe; im[i + k + half] = aIm - vIm
                        // 旋转因子递推：cur *= w
                        val nextRe = curRe * wr - curIm * wi
                        curIm = curRe * wi + curIm * wr
                        curRe = nextRe
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}
