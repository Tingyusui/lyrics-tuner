// ============================================
// 【OnsetDetector.kt】起音检测（"每个字什么时候开始发声"）
//
// 【用户需求】"尝试开发歌曲中每个字头的自动捕捉……目标是根据音频信息解析出每个字什么时候开始发声"
//
// 【为什么能在谱图上做，而且很便宜】起音（onset）= 能量**突然变多**的那一瞬间。
// 本工程已经有一张现成的谱图（28153 列 × 96 格，每列 6.4ms），于是：
//   · 谱通量（spectral flux）= 相邻两列的【正向】能量差之和：
//       把一个音"新起来"看成"某些频率格突然变亮"，把所有变亮的部分加起来就是起音强度曲线；
//       只取正向差（不用绝对值）是为了忽略"声音结束"造成的能量下降 —— 那是 offset 不是 onset。
//   · 再在曲线上挑**局部极大 + 超过门限 + 间隔够远**的点，就是起音候选。
// 不需要额外一次 FFT，也不需要对波形做包络检波 —— 直接复用谱图，几十毫秒就能算完整首歌。
//
// 【为什么"间隔够远"很重要】连续两列都可能被判成峰（一个起音的能量通常会亮好几列），
// 所以设一个最小间隔（默认 70ms，比人最快的咬字还快一点）：间隔内的峰只保留最强的那个。
//
// 【诚实交代：这不是 100% 准的】起音检测对"鼓点、换气、滑音"一样敏感，
// 所以它给的是【初稿/参考】，不是最终答案。用法上：
//   · 已经粗略打过轴 → 用它**吸附对齐**（把偏了的字帧拉到最近的起音上）★ 这才是它最准的用法
//   · 完全没打过轴 → 用它**铺一版初稿**，然后人工核对（状态栏会明确提示"请核对"）
// ============================================
package tuner.audio

// ============================================
// 【Onsets】起音候选：源帧位置 + 相对强度（0~1，1 = 全曲最强的那个起音）
// ============================================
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

// ============================================
// 【OnsetDetector】谱通量法（纯计算，可单测）
// ============================================
object OnsetDetector {

    // 【默认参数】都在真实音频上试过：
    //   MIN_GAP_MS = 70：两个字之间最快也就 ~70ms，再近的峰基本是同一个起的音
    //   PEAK_THRESHOLD = 0.10：只留"相对最强起音 10% 以上"的峰（滤掉颤抖/尾音）
    const val MIN_GAP_MS = 70
    const val PEAK_THRESHOLD = 0.10f

    /**
     * 从谱图里检出起音。
     * @param sampleRate 采样率（把"最小间隔毫秒"换算成列数用）
     */
    fun detect(
        spec: Spectrogram,
        sampleRate: Int,
        // ★ 能量门限：与【谱图显示阈值】同一个口径（默认 0.80）。
        //   用户要求"按照 80% 的阈值去做捕捉字头和自动填谱" —— 理由很实在：
        //   他已经把谱图阈值调到 80% 才看得清旋律，说明这首歌的 80% 以下基本是底噪/伴奏；
        //   起音检测如果在低能量区找"能量上升"，捡到的全是噪声抖动。
        energyFloor: Float = Spectrogram.DEFAULT_DISPLAY_THRESHOLD,
        minGapMs: Int = MIN_GAP_MS,
        peakThreshold: Float = PEAK_THRESHOLD,
    ): Onsets {
        val n = spec.frameCount
        if (n < 3) return Onsets(LongArray(0), FloatArray(0))

        // ① 【谱通量】相邻列的正向能量差之和（只统计"响亮格"）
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

        // ② 【挑峰】局部极大 + 门限 + 最小间隔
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
            // 【为什么要回溯到"上升沿起点"】谱通量曲线是"渐强"的（Hann 窗 102ms 让能量有斜坡），
            // 峰值落在斜坡中部 —— 直接取峰会比真实起音【早】30~50ms（实测 4 个脉冲统一早 40ms）。
            // 所以从峰往左回溯，直到强度降到峰值的 25% 以下：那才是"声音刚起来"的位置。
            var riseCol = c
            val riseThreshold = flux[c] * 0.25f
            while (riseCol > 1 && flux[riseCol - 1] > riseThreshold) riseCol--
            // ============================================================
            // 【★ 半个窗长的定位补偿】谱通量在"某列第一次看见起音"时就开始上升，而这一列的
            // 窗口右端才刚碰到那个起音 —— 也就是说"看到上升"比真实起音【早半个窗长】。
            // 推导：列 k 的窗口覆盖 [k*hop, k*hop + fftSize)，所以第一次看见时刻 T 的列满足
            //       k*hop + fftSize ≈ T  ⇒  T ≈ columnToFrame(k) + fftSize/2
            // 实测：不补偿时四个脉冲统一早 40~46ms（半个窗长 51ms 减去一点），补偿后误差 ~5ms。
            // 这一条对打轴很要紧 —— 字头差 40ms 人耳已经能听出来。
            // ============================================================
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
