// 自动打轴 / 自动填谱的纯计算层（TunerState 只负责把结果落进工程）。
// 自动结果都是"给初稿"：起音检测会被鼓点/换气触发，音高提取在混响重、和声多的段落会飘 —— 命令层一律在状态栏写明"请核对"。
package tuner.app

import tuner.audio.Onsets
import tuner.audio.Spectrogram
import tuner.model.JIANPU_BASE_PITCH
import tuner.model.JIANPU_OCTAVE_MAX
import tuner.model.JIANPU_SEMITONES
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

class PitchSegment(
    val pitch: Int,
    val startFrame: Long,
    val endFrame: Long,
) {
    val lengthFrames: Long get() = endFrame - startFrame
}

object AutoTune {

    // ① 把起音分配给字（没打过轴时铺初稿）：按"相邻间隔 > maxGapFrames"切段 → 名额按每段起音个数比例
    // 分配 → 段内等距取目标时刻 → 每个目标吸附到**离它最近的**起音（距离打平才比强度）。
    // ⚠️ 别改成"取段内最强"（字帧会在格内往后漂最多半格：22.31s 开唱被铺到 23.83s）
    // 或"按强度取前 slots 个"（最强的全堆在副歌 → 第一个字帧落到一分钟后）；两条都被用户报障过。
    fun distribute(
        onsets: Onsets,
        slots: Int,
        totalFrames: Long,
        defaultLenFrames: Long,
        /** > 0 = 按"相邻起音间隔超过它"把起音切成若干段，名额按段内起音数比例分配 */
        maxGapFrames: Long = 0L,
    ): List<LongRange> {
        if (slots <= 0 || onsets.isEmpty() || totalFrames <= 0L) return emptyList()

        val picked: List<Long> = if (onsets.size <= slots) {
            onsets.frames.toList()
        } else {
            pickEvenly(onsets, slots, maxGapFrames)
        }

        val out = ArrayList<LongRange>(picked.size)
        for ((i, startRaw) in picked.withIndex()) {
            val start = startRaw.coerceIn(0L, totalFrames - 1)
            val next = if (i + 1 < picked.size) picked[i + 1].coerceAtMost(totalFrames) else null
            val end = when {
                next != null && next > start -> next
                else -> (start + defaultLenFrames).coerceAtMost(totalFrames)
            }
            if (end <= start) continue
            out.add(start until end)
        }
        return out
    }

    /** 名额按段（runsOf）内起音数比例分配，段内等距取目标时刻并吸附最近的起音；返回时间升序且严格递增。 */
    fun pickEvenly(onsets: Onsets, slots: Int, maxGapFrames: Long = 0L): List<Long> {
        if (onsets.isEmpty() || slots <= 0) return emptyList()
        if (onsets.size <= slots) return onsets.frames.toList()
        val runs = if (maxGapFrames > 0L) runsOf(onsets, maxGapFrames) else listOf(onsets.frames.indices)
        val quota = allocateQuotas(onsets, runs, slots)

        val out = ArrayList<Long>(slots)
        var lastPicked = Long.MIN_VALUE
        for ((k, r) in runs.withIndex()) {
            val q = quota[k]
            val t0 = onsets.frames[r.first]
            val t1 = onsets.frames[r.last]
            val span = t1 - t0
            for (b in 0 until q) {
                // 目标时刻：只有 1 个名额时取段中点；否则从段首到段末等距（首尾正好压在真实起音上）
                val target = if (q <= 1) (t0 + t1) / 2 else t0 + span * b / (q - 1)
                var bestIdx = -1
                var bestDist = Long.MAX_VALUE
                var bestStrength = -1f
                for (i in r) {
                    // 跳过已被前一个目标占用的起音，否则槽数会莫名少一个
                    if (onsets.frames[i] <= lastPicked) continue
                    val d = kotlin.math.abs(onsets.frames[i] - target)
                    if (d < bestDist || (d == bestDist && onsets.strengths[i] > bestStrength)) {
                        bestDist = d
                        bestIdx = i
                        bestStrength = onsets.strengths[i]
                    }
                }
                if (bestIdx < 0) continue
                val frame = onsets.frames[bestIdx]
                if (frame > lastPicked) {
                    out.add(frame)
                    lastPicked = frame
                }
            }
        }
        return out
    }

    /** 名额按段内起音数比例分配：每段至少 1 个、不超过该段起音数，总数正好 = slots */
    private fun allocateQuotas(onsets: Onsets, runs: List<IntRange>, slots: Int): IntArray {
        if (runs.size == 1) return intArrayOf(slots.coerceAtMost(runs[0].last - runs[0].first + 1))
        val total = onsets.frames.size
        val quota = IntArray(runs.size) { k ->
            val count = runs[k].last - runs[k].first + 1
            (slots.toLong() * count / total).toInt().coerceIn(1, count)
        }
        var sum = quota.sum()
        while (sum > slots) {                       // 名额多了：从名额最多的段里扣
            val k = quota.indices.filter { quota[it] > 1 }.maxByOrNull { quota[it] } ?: break
            quota[k]--; sum--
        }
        while (sum < slots) {                       // 名额少了：补给"名额/起音数"最小的段
            val k = quota.indices
                .filter { quota[it] < runs[it].last - runs[it].first + 1 }
                .minByOrNull { quota[it].toDouble() / (runs[it].last - runs[it].first + 1) } ?: break
            quota[k]++; sum++
        }
        return quota
    }

    /** 把起音按"相邻间隔 > maxGapFrames"切成若干连续段（下标区间，时间升序） */
    fun runsOf(onsets: Onsets, maxGapFrames: Long): List<IntRange> {
        if (onsets.size == 0) return emptyList()
        val runs = ArrayList<IntRange>()
        var from = 0
        for (i in 1 until onsets.frames.size) {
            if (onsets.frames[i] - onsets.frames[i - 1] > maxGapFrames) {
                runs.add(from..(i - 1))
                from = i
            }
        }
        runs.add(from..(onsets.frames.size - 1))
        return runs
    }

    // 旧的"取最长段"（正式流程已改用 trimToVocalStart）：唱词一句接一句（间隔 ≤ 2s），前奏/间奏的起音零散；起音太少就返回整体。
    fun longestRun(onsets: Onsets, sampleRate: Int, maxGapMs: Int = 2000): IntRange {
        if (onsets.size <= 1) return onsets.frames.indices
        val maxGapFrames = sampleRate.toLong() * maxGapMs / 1000
        var bestFrom = 0
        var bestTo = 0
        var from = 0
        for (i in 1 until onsets.frames.size) {
            val gap = onsets.frames[i] - onsets.frames[i - 1]
            if (gap > maxGapFrames) {
                if (i - 1 - from > bestTo - bestFrom) { bestFrom = from; bestTo = i - 1 }
                from = i
            }
        }
        if (onsets.frames.size - 1 - from > bestTo - bestFrom) { bestFrom = from; bestTo = onsets.frames.size - 1 }
        return bestFrom..bestTo
    }

    // ①·六 只裁掉"开头的前奏"，起点之后（含间奏之后的各个段落）全部保留 —— ★ 别改回"取最长段"。
    // 判据：按"相邻起音间隔 ≤ maxGapMs"切段 → 从前往后找第一段"够厚"的（≥ minRunOnsets，前奏里零散的
    // 伴奏起音凑不满）→ 从它起点保留到全曲最后一个起音。
    // ⚠️ "只留一段"是错的：实测 80% 阈值下起音被 13 秒间奏切成 22.3~100.6s 与 113.9~172.8s 两段，老版
    // 把后一段的 257 个起音全丢了（用户报障"整首歌你只覆盖了前半段"）。
    // 兜底：前奏本身很密导致起点偏早时，用户先把播放条点在第一句上再点捕捉字头（TunerState 以它为起点）。
    fun trimToVocalStart(
        onsets: Onsets,
        sampleRate: Int,
        maxGapMs: Int = 4000,
        minRunOnsets: Int = 4,        // 少于这么多个起音的段 = 前奏里的零星伴奏，跳过
    ): Onsets {
        if (onsets.size <= minRunOnsets) return onsets
        val maxGapFrames = sampleRate.toLong() * maxGapMs / 1000
        val runs = runsOf(onsets, maxGapFrames)

        val start = runs.firstOrNull { it.last - it.first + 1 >= minRunOnsets }?.first ?: runs.first().first
        if (start == 0) return onsets
        return Onsets(
            onsets.frames.copyOfRange(start, onsets.size),
            onsets.strengths.copyOfRange(start, onsets.size),
        )
    }

    /** 旧的"取最长段"（只留给测试/对比用） */
    fun trimToLongestRun(onsets: Onsets, sampleRate: Int, maxGapMs: Int = 2000): Onsets {
        val range = longestRun(onsets, sampleRate, maxGapMs)
        if (range.first == 0 && range.last == onsets.size - 1) return onsets
        return Onsets(
            onsets.frames.copyOfRange(range.first, range.last + 1),
            onsets.strengths.copyOfRange(range.first, range.last + 1),
        )
    }

    // ② 从谱图区间提取主导音高段（自动填简谱 / 识别一字多音）：逐列最强格（低于 minEnergy 记 NaN）
    // → 中值滤波（窗口 3）→ 游程编码（差 > 1.2 半音算换音）→ 丢掉过短的段（滑音/噪声）。
    // 返回空列表 = 该区间没有稳定音高（比如休止符），调用方当"没填"处理。
    fun dominantPitchSegments(
        spec: Spectrogram,
        startFrame: Long,
        endFrame: Long,
        sampleRate: Int,
        // ★ 与谱图显示阈值同一口径（默认 0.80，用户实测值）：用户要求"按照 80% 的阈值去做自动填谱"
        minEnergy: Float = Spectrogram.DEFAULT_DISPLAY_THRESHOLD,
        minSegmentMs: Int = 90,
    ): List<PitchSegment> {
        if (endFrame <= startFrame || spec.frameCount == 0) return emptyList()
        val colFrom = floor(spec.frameToColumn(startFrame)).toInt().coerceIn(0, spec.frameCount - 1)
        val colTo = kotlin.math.ceil(spec.frameToColumn(endFrame)).toInt().coerceIn(colFrom + 1, spec.frameCount)
        if (colTo - colFrom < 2) return emptyList()

        val n = colTo - colFrom
        val pitches = FloatArray(n) { Float.NaN }        // NaN = 这一列没有可靠音高
        for (i in 0 until n) {
            val col = colFrom + i
            var bestBin = -1
            var bestVal = 0f
            for (b in 0 until spec.binCount) {
                val v = spec.at(col, b)
                if (v > bestVal) { bestVal = v; bestBin = b }
            }
            if (bestBin >= 0 && bestVal >= minEnergy) {
                val freq = spec.binFrequency(bestBin)
                pitches[i] = Spectrogram.pitchOfFrequency(freq).toFloat()
            }
        }

        val smoothed = FloatArray(n) { Float.NaN }
        for (i in 0 until n) {
            val window = ArrayList<Float>(3)
            for (k in (i - 1)..(i + 1)) {
                if (k in 0 until n && !pitches[k].isNaN()) window.add(pitches[k])
            }
            if (window.isNotEmpty()) {
                window.sort()
                smoothed[i] = window[window.size / 2]
            }
        }

        val raw = ArrayList<PitchSegment>()
        var i = 0
        while (i < n) {
            val p = smoothed[i]
            if (p.isNaN()) { i++; continue }
            var j = i + 1
            while (j < n) {
                val q = smoothed[j]
                if (q.isNaN()) break
                if (abs(q - p) > 1.2f) break                 // 差超过一个半音就算换音了
                j++
            }
            val segStart = spec.columnToFrame((colFrom + i).toDouble())
            val segEnd = spec.columnToFrame((colFrom + j).toDouble())
            raw.add(PitchSegment(p.roundToInt(), segStart, segEnd))
            i = j
        }

        val minLen = sampleRate.toLong() * minSegmentMs / 1000
        val out = ArrayList<PitchSegment>()
        for (seg in raw) {
            if (seg.lengthFrames < minLen) continue
            val last = out.lastOrNull()
            if (last != null && last.pitch == seg.pitch && seg.startFrame - last.endFrame <= minLen) {
                out[out.size - 1] = PitchSegment(last.pitch, last.startFrame, seg.endFrame)
            } else {
                out.add(seg)
            }
        }
        return out
    }

    // ③ 绝对音高 → 简谱数字 + 八度点（按调性反推，与 jianpuToMidiPitch 互为逆运算）。
    // 带八度候选是为了不让 rel=11（B）被错判成"下一个八度的 1"；调外音取最接近的调内音。
    fun midiToJianpu(pitch: Int, key: Int): Pair<Int, Int> {
        val tonic = JIANPU_BASE_PITCH + ((key % 12) + 12) % 12
        val rel = pitch - tonic
        val octaveBase = floor(rel / 12.0).toInt()
        val within = rel - octaveBase * 12
        var bestDegree = 1
        var bestOctaveOffset = 0
        var bestDist = Int.MAX_VALUE
        for ((degree, semitone) in JIANPU_SEMITONES) {
            for (offset in -1..1) {
                val dist = abs(semitone + offset * 12 - within)
                if (dist < bestDist) {
                    bestDist = dist
                    bestDegree = degree
                    bestOctaveOffset = offset
                }
            }
        }
        val octave = (octaveBase + bestOctaveOffset).coerceIn(-JIANPU_OCTAVE_MAX, JIANPU_OCTAVE_MAX)
        return bestDegree to octave
    }

    // ④ 自动测调性（Krumhansl-Schmuckler）：整首压成 12 维音级分布（chroma）→ 与 24 个模板（12 大调 +
    // 12 小调各自移调）做皮尔逊相关 → 取最高；置信度 = (第一名相关 − 第二名相关) / |第一名相关|。
    // 【关于小调】简谱换算表是大调音阶，所以小调也返回小调主音（保证"1 = 主音"），但小调的 3/6/7 级
    // 按大调表换算会偏高半音，要在状态栏提示用户手动调。

    /** 大调听感轮廓（Krumhansl & Kessler 1982）：主音 6.35 最稳，属音 4.38 次之 */
    private val MAJOR_PROFILE = floatArrayOf(
        6.35f, 2.23f, 3.48f, 2.33f, 4.38f, 4.09f, 2.52f, 5.19f, 2.39f, 3.66f, 2.29f, 2.88f,
    )

    /** 小调听感轮廓（同上，自然小调版本） */
    private val MINOR_PROFILE = floatArrayOf(
        6.33f, 2.68f, 3.52f, 5.38f, 2.60f, 3.53f, 2.54f, 4.75f, 3.98f, 2.69f, 3.34f, 3.17f,
    )

    class KeyGuess(
        val key: Int,             // 主音（0=C … 11=B）—— 大小调都给"主音"，保证"简谱 1 = 主音"
        val isMinor: Boolean,     // 是不是小调（只影响提示语；简谱换算表仍是大调）
        val confidence: Float,
        val chroma: FloatArray,
    )

    /** 从谱图推测调性；整首都没有"够响"的内容（或全是噪声）时返回 null。
     *  @param energyFloor 只统计能量 ≥ 这个值的列（与谱图显示阈值同口径） */
    fun detectKey(
        spec: Spectrogram,
        energyFloor: Float = Spectrogram.DEFAULT_DISPLAY_THRESHOLD,
    ): KeyGuess? {
        if (spec.frameCount == 0) return null

        // 【必须统计所有"超过门限且是局部峰"的格，而不是每列只取最强一格】
        // 和弦/多声部同时响时只取最强格会把其它音全丢掉 —— 实测：只弹 C-E-G 三和弦时 chroma 只剩一个
        // 音级，调性相关退化成一堆平局（错判成 E 调、置信度 0%）。局部峰同时也抑制了泛音重复计数。
        val chroma = FloatArray(12)
        for (col in 0 until spec.frameCount) {
            for (b in 1 until spec.binCount - 1) {
                val v = spec.at(col, b)
                if (v < energyFloor) continue
                if (v < spec.at(col, b - 1) || v < spec.at(col, b + 1)) continue
                val pitch = Spectrogram.pitchOfFrequency(spec.binFrequency(b)).roundToInt()
                chroma[((pitch % 12) + 12) % 12] += v
            }
        }
        val total = chroma.sum()
        if (total <= 1e-3f) return null

        val normalized = FloatArray(12) { chroma[it] / total }
        var bestKey = 0
        var bestMinor = false
        var bestCorr = -2f
        var secondCorr = -2f
        for (minor in booleanArrayOf(false, true)) {
            val profile = if (minor) MINOR_PROFILE else MAJOR_PROFILE
            for (root in 0..11) {
                val corr = correlation(normalized, profile, root)
                if (corr > bestCorr) {
                    secondCorr = bestCorr
                    bestCorr = corr
                    bestKey = root
                    bestMinor = minor
                } else if (corr > secondCorr) {
                    secondCorr = corr
                }
            }
        }
        val denom = kotlin.math.abs(bestCorr).coerceAtLeast(1e-6f)
        val confidence = ((bestCorr - secondCorr) / denom).coerceIn(0f, 1f)
        return KeyGuess(bestKey, bestMinor, confidence, chroma)
    }

    /** 把模板按 root 旋转后与音级分布做皮尔逊相关（模板第 0 位是"主音"的权重） */
    private fun correlation(chroma: FloatArray, profile: FloatArray, root: Int): Float {
        var mc = 0f
        var mp = 0f
        for (i in 0..11) { mc += chroma[i]; mp += profile[i] }
        mc /= 12f
        mp /= 12f
        var num = 0f
        var dc = 0f
        var dp = 0f
        for (i in 0..11) {
            val t = profile[((i - root) % 12 + 12) % 12]
            val a = chroma[i] - mc
            val b = t - mp
            num += a * b
            dc += a * a
            dp += b * b
        }
        return if (dc <= 1e-9f || dp <= 1e-9f) 0f else (num / kotlin.math.sqrt(dc * dp))
    }

    // ⑤ 每列主频：**一次全曲扫描**（28153 列 × 96 格 ≈ 270 万次浮点比较，几十毫秒），之后所有字帧线性查表。
    // ⚠️ 别改回逐字帧调 dominantPitchSegments —— 相邻字帧的边界列会被重复扫好几遍。
    // 口径与 dominantPitchSegments 一致（该列最强格）；能量低于 minEnergy 记 NaN（静音/气声，不参与"音断没断"）。
    fun dominantPitchPerColumn(spec: Spectrogram, minEnergy: Float): FloatArray {
        val out = FloatArray(spec.frameCount) { Float.NaN }
        for (c in 0 until spec.frameCount) {
            var bestBin = -1
            var bestVal = 0f
            for (b in 0 until spec.binCount) {
                val v = spec.at(c, b)
                if (v > bestVal) { bestVal = v; bestBin = b }
            }
            if (bestBin >= 0 && bestVal >= minEnergy) {
                out[c] = Spectrogram.pitchOfFrequency(spec.binFrequency(bestBin)).toFloat()
            }
        }
        return out
    }

    // ⑥ 音符结尾自动刷新（用户要求）：非最后一个字帧 → 结尾 = 下一个字的起点；但主频在它开始后、
    // 下一个音符之前就断掉（且其后连续静了 ≥ minSilenceFrames，默认 ~80ms）时，按断点提前结束。
    // 提前结束还要求"开始后过了 minHold"（默认 ~120ms）：咬字头几列本来就不稳，一上来判"断了"会把短字全砍掉。
    // colPitch 由 dominantPitchPerColumn 一次扫好传进来，这里每个字帧只做线性查表。
    fun snapNoteEnds(
        starts: LongArray,
        ends: LongArray,
        colPitch: FloatArray,
        spec: Spectrogram,
        minHoldFrames: Long,
        minSilenceFrames: Long,
    ): LongArray {
        val out = ends.copyOf()
        for (i in starts.indices) {
            val start = starts[i]
            // ★ 最后一个字帧不动：老实现会把它改成 start+300ms（手动拉长的尾字帧被悄悄截短）
            if (i + 1 >= starts.size) continue
            val gapEnd = starts[i + 1]
            if (gapEnd <= start) continue                      // 顺序异常的帧不动（不变式由调用方守住）
            out[i] = gapEnd                                    // ① 默认：唱到下一个音符开口
            val colFrom = spec.frameToColumn(start + minHoldFrames).toInt().coerceIn(0, spec.frameCount - 1)
            val colTo = spec.frameToColumn(gapEnd).toInt().coerceIn(colFrom, spec.frameCount)
            var lastVoiced = -1
            for (c in colTo - 1 downTo colFrom) {
                if (!colPitch[c].isNaN()) { lastVoiced = c; break }
            }
            if (lastVoiced < 0) continue
            val silenceFrames = gapEnd - spec.columnToFrame(lastVoiced.toDouble())
            if (silenceFrames >= minSilenceFrames && lastVoiced > colFrom) {
                val newEnd = spec.columnToFrame(lastVoiced.toDouble())
                if (newEnd > start) out[i] = newEnd
            }
        }
        return out
    }

    // ⑦ 八度连续性检测（用户要求）：与左右邻（各自有音高的）都差 > 12 半音且同方向 → 疑似八度点标错。
    // 为什么比"两侧"而不是只比一侧：人声里单侧大跳很正常（副歌起句动辄 +7~12 半音），而"比两边都高/低
    // 很多"的孤立尖峰几乎只来自谱图主频在基频/泛音之间跳变。返回疑似字帧下标（空 = 没有疑似）。
    const val OCTAVE_JUMP_SEMITONES = 12

    fun detectOctaveJumps(pitches: List<Float?>): List<Int> {
        val out = ArrayList<Int>()
        for (i in pitches.indices) {
            val p = pitches[i] ?: continue
            val prev = pitches.getOrNull(i - 1)
            val next = pitches.getOrNull(i + 1)
            var upLeft = false; var upRight = false
            var downLeft = false; var downRight = false
            if (prev != null) {
                upLeft = p - prev >= OCTAVE_JUMP_SEMITONES
                downLeft = prev - p >= OCTAVE_JUMP_SEMITONES
            }
            if (next != null) {
                upRight = p - next >= OCTAVE_JUMP_SEMITONES
                downRight = next - p >= OCTAVE_JUMP_SEMITONES
            }
            if ((upLeft && upRight) || (downLeft && downRight)) out.add(i)
        }
        return out
    }

    // ⑧ 逐句铺稿（有 LRC 行级时间时用）：每句槽数 = 该句音槽数，句区间 = [本行起点, 下一行起点)
    // （最后一行用默认句长兜底）；句内等距取目标时刻，有起音就吸附最近的（限制在句区间内、不跨句），
    // 检不出起音就纯等距 —— 有 LRC 参考时"铺满每一句"比"起音不够就不铺"更符合用户意图。
    fun distributeByLines(
        lineStarts: List<Long>,
        slotsPerLine: List<Int>,
        onsets: Onsets?,
        totalFrames: Long,
        defaultLineFrames: Long,
    ): List<LongRange> {
        if (lineStarts.isEmpty() || totalFrames <= 0L) return emptyList()
        val out = ArrayList<LongRange>()
        for (i in lineStarts.indices) {
            val slots = slotsPerLine.getOrNull(i)?.coerceAtLeast(1) ?: 1
            if (slots <= 0) continue
            val lineStart = lineStarts[i].coerceIn(0L, (totalFrames - 1).coerceAtLeast(0L))
            val nextRaw = lineStarts.getOrNull(i + 1)
            val gapEnd = if (nextRaw != null && nextRaw > lineStart) nextRaw else (lineStart + defaultLineFrames).coerceAtMost(totalFrames)
            if (gapEnd <= lineStart) continue
            val span = gapEnd - lineStart
            for (b in 0 until slots) {
                val target = lineStart + span * b / slots
                val snapped = onsets?.let { o ->
                    o.frames.minByOrNull { f ->
                        if (f < lineStart) (lineStart - f) else if (f >= gapEnd) (f - gapEnd + 1) else kotlin.math.abs(f - target)
                    }?.takeIf { f -> f in lineStart until gapEnd }
                } ?: target
                val start = snapped.coerceIn(lineStart, gapEnd - 1)
                val nextTarget = if (b + 1 < slots) lineStart + span * (b + 1) / slots else gapEnd
                val end = maxOf(start + 1, nextTarget).coerceAtMost(totalFrames)
                if (end <= start) continue
                out.add(start until end)
            }
        }
        return out
    }
}
