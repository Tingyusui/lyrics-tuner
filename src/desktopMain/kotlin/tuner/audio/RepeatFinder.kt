// ============================================
// 【RepeatFinder.kt】自动找"重复段"（创新清单 1.2 的后半：把"手动指路"升级成"程序建议"）
//
// 【为什么用"能量包络自相关"而不是 chroma/神经网络】
//   目标只有一句话："副歌是不是在别处又唱了一遍？偏移多少秒？"
//   · 能量包络（每 20ms 一个能量值）对**演唱/伴奏的整体起伏**很敏感，副歌重复时两条包络形状几乎一样；
//   · 纯 Kotlin、不吃模型、不吃网络、毫秒级出结果（几十秒的曲子 × 几十个候选位移 = 几百万次乘法）；
//   · 结果是**建议**：准不准都只是"给你一个候选偏移"，采纳与否由人决定（⇧⌘D 那条路不变）。
//   chroma 类方法（对和声/旋律更敏感）以后可以再加一层，但那是精度优化，不是这条链路的前提。
//
// 【纯函数】输入是"能量包络 + 每格多少帧"，输出是候选位移与置信度 —— 不碰音频设备、不碰状态，
//   所以可以用**合成包络**穷举测试（真音频反而不好构造"确定有重复"的用例）。
// ============================================
package tuner.audio

object RepeatFinder {

    /** 一格包络代表多少毫秒（20ms：足够看清"什么时候在唱"，又不至于几十万格算不动） */
    const val HOP_MS = 20.0

    /** 一个候选：把 [fromFrame] 处的内容整体搬到 [toFrame]（= 加上 lagFrames），置信度 0~1 */
    data class Suggestion(
        // 【★ 单位：格（cell），不是采样帧】我第一版把它命名成 lagFrames 却在里面装"格"，
        // 调用方按"帧/40000"换成秒 → 界面上报出"每 0.0 秒重复一次"这种胡话（状态层测试当场抓到）。
        // 名字必须说清单位；要秒/帧就用下面的换算函数（需要采样率，所以不在 data class 里硬算）。
        val lagCells: Long,
        val confidence: Double,
        val overlapCells: Int,
    ) {
        fun lagFrames(sampleRate: Int): Long = cellsToFrames(lagCells, sampleRate)
        fun lagSeconds(sampleRate: Int): Double = lagFrames(sampleRate) / sampleRate.toDouble()
        /** 够不够格当"建议"给用户看（低于这个值就只说"没找到明显的重复"） */
        val isWorthShowing: Boolean get() = confidence >= 0.55 && lagCells > 0
    }

    /**
     * 从包络里找最像"整体重复"的位移。
     *
     * @param envelope 能量包络（每格 HOP_MS 毫秒；值已归一化到 0~1 更好，没归一化也能用）
     * @param minLagCells 最小位移（太小的位移没意义：那只是"相邻几句节奏像"）
     * @param maxLagCells 最大位移（一般不关心超过整曲一半的位移）
     */
    fun find(envelope: DoubleArray, minLagCells: Int = 50, maxLagCells: Int = Int.MAX_VALUE): Suggestion? {
        if (envelope.size < minLagCells * 2) return null
        // 【★ 真实 bug（测试+离线复算抓出来的）】我原来限制"位移不超过信号一半"（size/2）——
        // 结果：副歌重复的位移**通常就比一半大**（主歌 40s、副歌重复在 80s，而曲子 150s → 位移 80 > 75），
        // 于是真正的峰**根本不在搜索范围里**，检测器只能在一堆噪声里挑（实测报 269，而正解是 350、r=1.0）。
        // 正确约束是"**重叠区够长**才可判断"，不是"位移小于一半"：
        // 至少留 100 格（= 2 秒）的重叠，就足以判断"这两段像不像"。
        val minOverlap = maxOf(minLagCells, 100)
        val upper = minOf(maxLagCells, envelope.size - minOverlap)
        if (upper <= minLagCells) return null
        // ============================================
        // 【★ 两条必须的规则（测试抓出来的）】
        // ① **只认局部峰值**：归一化互相关在"接近的位移"上是一条宽缓的丘，取丘肩会给出
        //    一个"差一点"的位移（实测：真要找 350，却报 87 —— 87 是另一个丘的肩）。
        //    所以 lag 的相关系数必须比 lag±PEAK_GAP 都大，才算一个候选峰。
        // ② **近平局时偏好更大的位移**：周期性强的段落会让很多位移的相关系数几乎一样；
        //    而用户要找的"副歌重复"通常是**更远**的那一次（近处多半是相邻句子）。所以在
        //    相关系数相差 <0.5% 时，选位移更大的那个（容差别放太宽：会盖过"就是它"的那个峰）。
        // ============================================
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

    /**
     * 从单声道 PCM 算能量包络（均方根，逐格）。
     * 刻意简单：能量 = 这一格里样本平方的均值再开方 —— 对"哪里在唱"足够敏感，且便宜。
     */
    /** 【Short 重载】工程里的解码结果是 `LoadedAudio.pcm: ShortArray`（16bit 交错）——按满幅 32768 归一 */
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


    // ============================================
    // 【★ chroma 精度层（创新清单 1.2 后半的精度优化）】
    // 【它解决什么问题】能量包络只看"哪里在唱"——两段"节奏像但旋律不同"的内容
    //   （比如主歌与副歌的鼓点一样、唱的调不一样）在包络上高度相关 → 假阳性。
    //   chroma 看的是**音高轮廓**（每格里 12 个音级各占多少能量）：
    //   副歌重复时旋律一样 → chroma 序列也几乎一样；旋律不同（移调/换旋律）→ chroma 相关性低。
    //   最终判据 = 能量相关 × (1-W) + chroma 相似度 × W —— 能量管"像不像在唱"，
    //   chroma 管"唱的是不是同一段旋律"。
    //
    // 【怎么算 chroma】★ 复用已有的 Spectrogram（FFT 已写好、每半音约 1.85 格的分辨率）：
    //   把每列的 96 个对数频率格按"频率 → 音级"（pitchClass）折叠求和 → 12 维 chroma 向量，
    //   再按包络的 20ms 粒度合并 —— 自己再写一个短窗 DFT 分辨率不够（20ms 窗在 65Hz 区
    //   连半音都分不开），复用 FFT 是又准又省的那条路。
    // ============================================

    /**
     * 【chroma 序列】谱图 → 每个包络格一个 12 维音级占比向量（行 = 格，列 = 音级 0..11）。
     * @param spec 已算好的谱图（Spectrogram.build；调用方对 null 自己退回纯能量版）
     * @param cells 目标格数（= 能量包络的格数，20ms 一格）
     */
    private fun chromaFromSpectrogram(spec: Spectrogram, cells: Int, sampleRate: Int): Array<DoubleArray> {
        val out = Array(cells) { DoubleArray(12) }
        val counts = IntArray(cells)
        // 【每列折进哪个音级】频率 → MIDI 音高 → pitchClass（0=C, 1=C#…）；只算一次（96 个格）
        val binToClass = IntArray(spec.binCount) { b ->
            val pitch = Spectrogram.pitchOfFrequency(spec.binFrequency(b))
            val pc = Math.round(pitch).toInt() % 12
            (pc + 12) % 12
        }
        // 【每列属于哪个包络格】列中心 → 源帧 → 毫秒 → 格（采样率由调用方传入 —— 谱图对象不存它）
        // ============================================
        // 【★ 只取谱峰（每列最强的 3 格）】Hann 窗的主瓣约 39Hz（FFT 4096 @ 40kHz）——
        //   比半音间隔（220Hz 处 13Hz）宽 3 倍，全谱折叠时相邻 2~3 个音级都被涂上能量，
        //   移调 6 半音的两个分布的余弦被泄漏稀释（实测 sim 0.77，区分不开）。
        //   谱峰 = 乐音基频/谐波的位置，泄漏的糊底不参与 —— 这是 chroma 特征的通用做法
        //   （spectral peak → chroma）。移调后谱峰整体平移 → 分布清晰平移 → 余弦显著降低 ✓
        // ============================================
        val PEAKS_PER_COL = 3
        val idx = IntArray(spec.binCount) { it }
        for (col in 0 until spec.frameCount) {
            val frame = spec.columnToFrame(col.toDouble())
            val cell = (frame * 1000.0 / sampleRate / HOP_MS).toInt()
            if (cell < 0 || cell >= cells) continue
            // 按能量从大到小取前 3 个格（96 格的选择排序片段，够快）
            val top = idx.copyOf()
            for (i in 0 until PEAKS_PER_COL) {
                var bestI = i
                for (j in i + 1 until top.size) {
                    if (spec.at(col, top[j]) > spec.at(col, top[bestI])) bestI = j
                }
                val t = top[i]; top[i] = top[bestI]; top[bestI] = t
                val e = spec.at(col, top[i]).toDouble()
                if (e > 0f) out[cell][binToClass[top[i]]] += e
            }
            counts[cell]++
        }
        // 【归一化】每格的音级能量 → 占比（去掉整体响度的影响：比的是轮廓不是音量）
        for (c in 0 until cells) {
            var total = 0.0
            for (k in 0 until 12) total += out[c][k]
            if (total > 1e-12) for (k in 0 until 12) out[c][k] /= total
        }
        return out
    }

    /**
     * 【两条 chroma 序列的相关性】给定 lag（包络格），把 chroma[c] 与 chroma[c+lag] 逐格算
     * "12 维向量的余弦相似度"再平均 —— 旋律一样 → 每格的音级分布一样 → 相似度接近 1。
     * （比"把 12 维拍平做皮尔逊"更对：音级分布有结构，余弦直接比形状；静音格 chroma 无意义，跳过。）
     */
    private fun chromaSimilarity(chroma: Array<DoubleArray>, lag: Int, cells: Int): Double {
        var sum = 0.0
        var n = 0
        for (c in 0 until cells) {
            val a = chroma[c]; val b = chroma[c + lag]
            var dot = 0.0; var na = 0.0; var nb = 0.0
            for (k in 0 until 12) { dot += a[k] * b[k]; na += a[k] * a[k]; nb += b[k] * b[k] }
            if (na > 1e-12 && nb > 1e-12) {
                sum += dot / kotlin.math.sqrt(na * nb)
                n++
            }
        }
        return if (n > 0) sum / n else 0.0
    }

    /**
     * 【★ chroma 版的 find】与能量版同一套"只认局部峰值 + 近平局取更远"的规则，
     * 但打分 = 能量相关 × (1-CHROMA_WEIGHT) + chroma 相似度 × CHROMA_WEIGHT。
     * 【退路】谱图算不出（音频短于一个 FFT 窗）→ 退回纯能量版（find）—— 精度层是锦上添花，
     * 绝不能让它把"能给出的建议"变成"给不出"。
     * @param pcm 16bit 交错 PCM（LoadedAudio.pcm 原样传入）
     */
    fun findWithChroma(
        pcm: ShortArray,
        channels: Int,
        sampleRate: Int,
        minLagCells: Int = 50,
        maxLagCells: Int = Int.MAX_VALUE,
    ): Suggestion? {
        val envelope = envelopeOf(pcm, channels, sampleRate)
        if (envelope.size < minLagCells * 2) return null
        // chroma：谱图算得出才算（算不出 → chroma = null → 打分退化为纯能量）
        val chroma: Array<DoubleArray>? = Spectrogram.build(pcm, channels, sampleRate)
            ?.let { chromaFromSpectrogram(it, envelope.size, sampleRate) }

        val minOverlap = maxOf(minLagCells, 100)
        val upper = minOf(maxLagCells, envelope.size - minOverlap)
        if (upper <= minLagCells) return null
        val PEAK_GAP = 5
        val w = CHROMA_WEIGHT
        var best: Suggestion? = null
        val scores = HashMap<Int, Double>()
        for (lag in minLagCells..upper) {
            val n = envelope.size - lag
            if (n < minLagCells) continue
            // ① 能量相关性（与 find 同一条皮尔逊 —— 只看形状，不受音量影响）
            var sa = 0.0; var sb = 0.0; var saa = 0.0; var sbb = 0.0; var sab = 0.0
            for (i in 0 until n) {
                val a = envelope[i]; val b = envelope[i + lag]
                sa += a; sb += b; saa += a * a; sbb += b * b; sab += a * b
            }
            val ma = sa / n; val mb = sb / n
            val va = saa / n - ma * ma; val vb = sbb / n - mb * mb
            if (va <= 1e-12 || vb <= 1e-12) continue
            val energyR = (sab / n - ma * mb) / kotlin.math.sqrt(va * vb)
            // ② chroma 相似度（音高轮廓；没有 chroma 就只按能量打分）
            val score = if (chroma != null) {
                val sim = chromaSimilarity(chroma, lag, n)
                energyR * (1.0 - w) + sim * w
            } else energyR
            scores[lag] = score
        }
        // 选峰：与 find 同一套规则（局部最大 + 近平局取更远）
        for ((lag, r) in scores) {
            val left = scores[lag - PEAK_GAP] ?: continue
            val right = scores[lag + PEAK_GAP] ?: continue
            if (r < left || r < right) continue
            val cur = best
            best = when {
                cur == null -> Suggestion(lag.toLong(), r, envelope.size - lag)
                r > cur.confidence * 1.005 -> Suggestion(lag.toLong(), r, envelope.size - lag)
                kotlin.math.abs(r - cur.confidence) <= cur.confidence * 0.005 && lag > cur.lagCells ->
                    Suggestion(lag.toLong(), r, envelope.size - lag)
                else -> cur
            }
        }
        return best
    }

    /** chroma 层的权重（0.35：能量为主、chroma 投票 —— 两层都认才算"像"） */
    const val CHROMA_WEIGHT = 0.35
}

