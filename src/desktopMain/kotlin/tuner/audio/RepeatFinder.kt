// 自动找"重复段"：用能量包络自相关（不是 chroma/神经网络）。目标只有一句话"副歌是不是在别处又唱了一遍、
// 偏移多少秒"，而能量包络对演唱/伴奏的整体起伏很敏感、副歌重复时两条包络形状几乎一样，且纯 Kotlin 毫秒级出结果。
// 结果是**建议**，采纳与否由人决定。纯函数（不碰设备与状态），所以用合成包络穷举测试。
package tuner.audio

object RepeatFinder {

    /** 一格包络代表多少毫秒（20ms：足够看清"什么时候在唱"，又不至于几十万格算不动） */
    const val HOP_MS = 20.0

    data class Suggestion(
        // ★ 单位是"格（cell）"不是采样帧：第一版命名成 lagFrames 却装"格"，调用方按帧/40000 换秒 →
        // 界面报出"每 0.0 秒重复一次"这种胡话（状态层测试当场抓到）。要秒/帧走下面的换算函数。
        val lagCells: Long,
        val confidence: Double,
        val overlapCells: Int,
    ) {
        fun lagFrames(sampleRate: Int): Long = cellsToFrames(lagCells, sampleRate)
        fun lagSeconds(sampleRate: Int): Double = lagFrames(sampleRate) / sampleRate.toDouble()
        /** 够不够格当"建议"给用户看（低于这个值就只说"没找到明显的重复"） */
        val isWorthShowing: Boolean get() = confidence >= 0.55 && lagCells > 0
    }

    /** 从包络里找最像"整体重复"的位移。envelope 每格 HOP_MS 毫秒；minLagCells 太小只是"相邻几句节奏像"。 */
    fun find(envelope: DoubleArray, minLagCells: Int = 50, maxLagCells: Int = Int.MAX_VALUE): Suggestion? {
        if (envelope.size < minLagCells * 2) return null
        // ★ 别限制"位移不超过信号一半"（size/2）——那是抓出来的真实 bug：副歌重复的位移通常就比一半大
        //（主歌 40s、副歌重复在 80s、曲子 150s → 位移 80 > 75），真正的峰根本不在搜索范围里，只能在一堆噪声里挑
        //（实测报 269 而正解是 350、r=1.0）。正确约束是"重叠区够长才可判断"：至少留 100 格（2 秒）。
        val minOverlap = maxOf(minLagCells, 100)
        val upper = minOf(maxLagCells, envelope.size - minOverlap)
        if (upper <= minLagCells) return null
        // 两条必须的规则（测试抓出来的）：① 只认局部峰值 —— 归一化互相关在接近的位移上是一条宽缓的丘，
        // 取丘肩会给出"差一点"的位移（实测真要找 350 却报 87）；② 近平局偏好更大的位移 —— 用户要找的
        // 通常是更远的那一次（近处多半是相邻句子），容差别放太宽会盖过"就是它"的那个峰。
        val PEAK_GAP = 5
        var best: Suggestion? = null
        val scores = HashMap<Int, Double>()
        for (lag in minLagCells..upper) {
            val n = envelope.size - lag
            if (n < minLagCells) continue
            // 归一化互相关（皮尔逊）—— 只看"形状像不像"，不受整体音量大小影响
            var sa = 0.0; var sb = 0.0; var saa = 0.0; var sbb = 0.0; var sab = 0.0
            for (i in 0 until n) {
                val a = envelope[i]; val b = envelope[i + lag]
                sa += a; sb += b; saa += a * a; sbb += b * b; sab += a * b
            }
            val ma = sa / n; val mb = sb / n
            val va = saa / n - ma * ma; val vb = sbb / n - mb * mb
            if (va <= 1e-12 || vb <= 1e-12) continue             // 有一边是"死平"的（静音段）→ 没意义
            val r = (sab / n - ma * mb) / kotlin.math.sqrt(va * vb)
            scores[lag] = r
        }
        // 选峰：局部最大 + 近平局取更远
        for ((lag, r) in scores) {
            val left = scores[lag - PEAK_GAP] ?: continue
            val right = scores[lag + PEAK_GAP] ?: continue
            if (r < left || r < right) continue                       // 不是峰 → 丢掉（丘肩）
            val cur = best
            best = when {
                cur == null -> Suggestion(lag.toLong(), r, envelope.size - lag)
                r > cur.confidence * 1.005 -> Suggestion(lag.toLong(), r, envelope.size - lag)
                kotlin.math.abs(r - cur.confidence) <= cur.confidence * 0.005 && lag > cur.lagCells ->
                    Suggestion(lag.toLong(), r, envelope.size - lag)   // 近平局 → 取更远的那个
                else -> cur
            }
        }
        return best
    }

    /** 把"采样帧"换算成包络格；[lagCells] 反过来换算成采样帧（给 kanji：界面要的是时间） */
    fun cellsToFrames(cells: Long, sampleRate: Int): Long =
        (cells * HOP_MS / 1000.0 * sampleRate).toLong()

    fun framesToCells(frames: Long, sampleRate: Int): Int =
        (frames / sampleRate.toDouble() * 1000.0 / HOP_MS).toInt()

    /** 从 PCM 算能量包络（均方根，逐格）—— 对"哪里在唱"足够敏感，且便宜。
     *  Short 重载是工程里的解码结果（16bit 交错），按满幅 32768 归一。 */
    fun envelopeOf(pcm: ShortArray, channels: Int, sampleRate: Int): DoubleArray {
        val ch = channels.coerceAtLeast(1)
        val frames = pcm.size / ch
        val cells = (frames / sampleRate.toDouble() * 1000.0 / HOP_MS).toInt()
        if (cells <= 0) return DoubleArray(0)
        val perCell = (sampleRate * HOP_MS / 1000.0).toInt().coerceAtLeast(1)
        val env = DoubleArray(cells)
        for (c in 0 until cells) {
            var sum = 0.0
            val base = c * perCell * ch
            var n = 0
            var i = base
            while (i < base + perCell * ch && i < pcm.size) {
                val v = pcm[i] / 32768.0; sum += v * v; n++; i += ch
            }
            env[c] = if (n > 0) kotlin.math.sqrt(sum / n) else 0.0
        }
        return env
    }

    fun envelopeOf(pcm: FloatArray, channels: Int, sampleRate: Int): DoubleArray {
        val ch = channels.coerceAtLeast(1)
        val frames = pcm.size / ch
        val cells = (frames / sampleRate.toDouble() * 1000.0 / HOP_MS).toInt()
        if (cells <= 0) return DoubleArray(0)
        val perCell = (sampleRate * HOP_MS / 1000.0).toInt().coerceAtLeast(1)
        val env = DoubleArray(cells)
        for (c in 0 until cells) {
            var sum = 0.0
            val base = c * perCell * ch
            var n = 0
            var i = base
            while (i < base + perCell * ch && i < pcm.size) {
                val v = pcm[i].toDouble(); sum += v * v; n++; i += ch      // 只取一个声道（能量形状够了）
            }
            env[c] = if (n > 0) kotlin.math.sqrt(sum / n) else 0.0
        }
        return env
    }
}
