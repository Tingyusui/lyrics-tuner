// 起音检测（每个字什么时候开始发声）：在现成的谱图上算谱通量，不再做一次 FFT 或包络检波。
// 给的是【初稿/参考】不是最终答案（对鼓点/换气/滑音一样敏感）：最准的用法是"已粗略打过轴 → 吸附对齐"。
package tuner.audio

// 起音候选：源帧位置（升序）+ 相对强度（0~1，1 = 全曲最强的那个起音）。
class Onsets(
    val frames: LongArray,        // 每个起音的源帧位置（升序）
    val strengths: FloatArray,    // 对应的强度（0~1）
) {
    val size: Int get() = frames.size
    fun isEmpty(): Boolean = frames.isEmpty()

    /** 找离 target 最近、且在 windowFrames 之内的起音（返回它的帧位置；没有就 null） */
    fun nearest(target: Long, windowFrames: Long): Long? {
        var best: Long? = null
        var bestDist = Long.MAX_VALUE
        for (f in frames) {
            val d = kotlin.math.abs(f - target)
            if (d <= windowFrames && d < bestDist) { bestDist = d; best = f }
        }
        return best
    }
}

object OnsetDetector {

    // 都在真实音频上试过：70ms ≈ 人最快的咬字间隔，再近的峰基本是同一个起音；
    // 0.10 = 只留"相对最强起音 10% 以上"的峰，滤掉颤抖/尾音。
    const val MIN_GAP_MS = 70
    const val PEAK_THRESHOLD = 0.10f

    /** 从谱图里检出起音（谱通量 = 相邻两列的正向能量差之和，只算"变亮"；变暗是 offset）。
     *  sampleRate 用来把"最小间隔毫秒"换算成列数。 */
    fun detect(
        spec: Spectrogram,
        sampleRate: Int,
        // ★ 能量门限与【谱图显示阈值】同一口径（默认 0.80）：用户已经把谱图调到 80% 才看得清旋律，
        // 说明这首歌 80% 以下基本是底噪/伴奏；在低能量区找"能量上升"捡到的全是噪声抖动。
        energyFloor: Float = Spectrogram.DEFAULT_DISPLAY_THRESHOLD,
        minGapMs: Int = MIN_GAP_MS,
        peakThreshold: Float = PEAK_THRESHOLD,
    ): Onsets {
        val n = spec.frameCount
        if (n < 3) return Onsets(LongArray(0), FloatArray(0))

        val flux = FloatArray(n)
        var maxFlux = 0f
        for (c in 1 until n) {
            var sum = 0f
            for (b in 0 until spec.binCount) {
                val now = spec.at(c, b)
                if (now < energyFloor) continue          // 弱格（底噪/伴奏尾巴）不参与起音判定
                val d = now - spec.at(c - 1, b)
                if (d > 0f) sum += d                     // 只算"变亮"，不算"变暗"（后者是音结束）
            }
            flux[c] = sum
            if (sum > maxFlux) maxFlux = sum
        }
        if (maxFlux <= 1e-6f) return Onsets(LongArray(0), FloatArray(0))   // 整首都是静音

        val minGapCols = (minGapMs.toLong() * sampleRate / 1000 / spec.hopFrames).toInt().coerceAtLeast(1)
        val outFrames = ArrayList<Long>()
        val outStrength = ArrayList<Float>()
        var lastCol = Int.MIN_VALUE / 2

        for (c in 1 until n - 1) {
            val v = flux[c] / maxFlux
            if (v < peakThreshold) continue                                  // 太弱
            if (flux[c] < flux[c - 1] || flux[c] < flux[c + 1]) continue     // 不是局部极大
            // 这一列本身也要有"响亮格"才算候选（避免两个弱格之间的抖动被当成起音）
            var loud = false
            for (b in 0 until spec.binCount) { if (spec.at(c, b) >= energyFloor) { loud = true; break } }
            if (!loud) continue
            // 谱通量曲线是"渐强"的（Hann 窗 102ms 让能量有斜坡），峰值落在斜坡中部，直接取峰会比真实起音早。
            // 从峰往左回溯到强度降到峰值 25% 以下，那才是"声音刚起来"的位置。
            var riseCol = c
            val riseThreshold = flux[c] * 0.25f
            while (riseCol > 1 && flux[riseCol - 1] > riseThreshold) riseCol--
            // ★ 半个窗长的定位补偿：列 k 的窗口覆盖 [k*hop, k*hop + fftSize)，所以"看到上升"比真实起音早半个窗长，
            // 即 T ≈ columnToFrame(k) + fftSize/2。实测不补偿统一早 40~46ms（半个窗长 51ms 减去一点），补偿后 ~5ms。
            // 字头差 40ms 人耳已经能听出来，这条对打轴很要紧。
            val frame = spec.columnToFrame(riseCol.toDouble()) + spec.fftSize / 2
            if (c - lastCol < minGapCols) {
                // 太近：和上一个峰竞争，谁强留谁（一个起音的能量通常会亮好几列）
                if (outStrength.isNotEmpty() && v > outStrength.last()) {
                    outFrames[outFrames.size - 1] = frame
                    outStrength[outStrength.size - 1] = v
                    lastCol = c
                }
                continue
            }
            outFrames.add(frame)
            outStrength.add(v)
            lastCol = c
        }
        return Onsets(outFrames.toLongArray(), outStrength.toFloatArray())
    }
}
