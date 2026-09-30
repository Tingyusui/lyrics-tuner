// ============================================
// 【AutoTune.kt】自动打轴 / 自动填谱的算法层（纯计算，可单测）
//
// 这里放三件"从音频反推谱面"的纯函数，TunerState 只负责把结果落到工程里：
//   ① distribute()            —— 把检测到的起音分配给字（没打过轴时铺一版初稿）
//   ② dominantPitchSegments() —— 从谱图区间里提取主导音高段（自动填简谱 / 识别一字多音）
//   ③ midiToJianpu()          —— 绝对音高 → 简谱数字 + 高低八度点（按调性反推）
//
// 【为什么都放纯函数】这三件事的本质是"输入音频特征、输出时间与音高"，不碰界面也不碰工程状态；
// 放成纯函数既能直接单测（合成一段有节奏的音频就能验），也不会把 TunerState 再撑大。
//
// 【诚实交代】自动打轴/自动填谱都是**给初稿**：起音检测会被鼓点/换气触发，
// 音高提取在混响重、和声多的段落也会飘。所以命令层一律在状态栏写明"请核对"。
// ============================================
package tuner.app

import tuner.audio.Onsets
import tuner.audio.Spectrogram
import tuner.model.JIANPU_BASE_PITCH
import tuner.model.JIANPU_OCTAVE_MAX
import tuner.model.JIANPU_SEMITONES
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

// ============================================
// 【PitchSegment】一个稳定的音高段（自动填谱的最小单位）
// ============================================
class PitchSegment(
    val pitch: Int,          // MIDI 音高（四舍五入到最近的半音）
    val startFrame: Long,    // 段起点（源帧）
    val endFrame: Long,      // 段终点（源帧）
) {
    val lengthFrames: Long get() = endFrame - startFrame
}

object AutoTune {

    // ============================================================
    // ①【把起音分配给字】—— 没打过轴时铺初稿
    //
    // 【怎么挑】分两步（见 pickEvenly）：
    //   ① 先把起音按"段落"切开（歌里的前奏/间奏就是天然的分段，见 runsOf），
    //      **名额按每段的起音个数按比例分配** —— 唱得密的段多铺、间奏不铺、每段都铺得到；
    //   ② 段内在时间上**等距取名额个目标时刻**，每个目标吸附到**离它最近的起音**。
    //
    // 【为什么多段要按比例（而不是拿整首当一段按时间等宽划格）】用户的歌中间有 13 秒间奏，
    //   实测 80% 阈值下起音被切成"22.3~100.6s(311 个) · 113.9~172.8s(257 个)"两段。
    //   拿整首当一段划格，间奏那 13 秒也会分到好几个名额（字帧铺到间奏上），
    //   后半段 257 个起音反而被摊薄 —— 用户报障"整首歌你只覆盖了前半段，后半段都没有"。
    //
    // 【为什么目标时刻吸附到"最近"的起音，而不是"段内最强"的起音】用户的验收标准是
    //   "第一个字帧必须落在真正开唱处"。取"最强"会让字帧在格内往后漂最多半格 ——
    //   实测：22.31 秒开唱的句子被铺到 23.83 秒（晚了 1.5 秒）。取"最近"则首尾都正好
    //   落在真实起音上、中间贴着等距时间网格；距离打平时才用强度当裁判。
    //
    // 【为什么绝不能"按强度取前 slots 个"】副歌最响，最强的一批起音全堆在副歌，
    //   选出来按时间一排，第一个字帧直接落到一分钟后 —— 用户报障：
    //   "第一个字帧生成到了一分钟后！我点的是 20 秒！"（实测：80% 阈值下第一个起音 22.3 秒）。
    //
    // 【长度】与手动建字帧的规则保持一致：每个槽唱到下一个槽开始之前，
    // 最后一个用 defaultLen（谁知道它唱多久，先给个能听的）。
    // ============================================================
    fun distribute(
        onsets: Onsets,
        slots: Int,
        totalFrames: Long,
        defaultLenFrames: Long,
        /** > 0 = 按"相邻起音间隔超过它"把起音切成若干段，名额按段内起音数比例分配 */
        maxGapFrames: Long = 0L,
    ): List<LongRange> {
        if (slots <= 0 || onsets.isEmpty() || totalFrames <= 0L) return emptyList()

        // ① 挑 slots 个起音
        val picked: List<Long> = if (onsets.size <= slots) {
            onsets.frames.toList()                       // 起音不多：全用（本来按时间升序）
        } else {
            pickEvenly(onsets, slots, maxGapFrames)
        }

        // ② 生成区间：起点 = 起音位置，终点 = 下一个起点（最后一个用默认长度）
        val out = ArrayList<LongRange>(picked.size)
        for ((i, startRaw) in picked.withIndex()) {
            val start = startRaw.coerceIn(0L, totalFrames - 1)
            val next = if (i + 1 < picked.size) picked[i + 1].coerceAtMost(totalFrames) else null
            val end = when {
                next != null && next > start -> next                 // 唱到下一个字开口
                else -> (start + defaultLenFrames).coerceAtMost(totalFrames)
            }
            if (end <= start) continue                               // 越界/退化 → 丢掉
            out.add(start until end)
        }
        return out
    }

    /**
     * 【挑 slots 个起音】名额按段（[runsOf]）内的起音个数按比例分配，
     * 段内在时间上等距取目标时刻，每个目标吸附到离它最近的起音（距离打平取更响的）。
     * 返回时间升序、且严格递增（不会有两个槽落在同一个起音上）。
     */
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
                    // 【跳过已被占用的起音】前一个目标可能已经把它挑走了；跳过之后
                    // 每个目标总能找到"还没被用、且离它最近"的那一个 → 槽数不会莫名少一个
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
                if (frame > lastPicked) {       // 严格递增：同一个起音不会被两个槽抢到
                    out.add(frame)
                    lastPicked = frame
                }
            }
        }
        return out
    }

    /** 名额分配：按段内起音个数比例，每段至少 1 个、不超过该段自己的起音数，总数正好 = slots */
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

    /** 把起音按"相邻间隔 > maxGapFrames"切成若干连续段（返回下标区间列表，时间升序） */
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

    // ============================================================
    // ①·五【取最长的"连续起音段"】—— 自动跳过前奏/间奏
    //
    // 【为什么需要它】用户的歌经常有 20 秒前奏（他实测第一句在 22.24 秒才开始）。
    // 前奏里的伴奏起音（鼓点、分解和弦）也会被检出，如果直接拿来铺字，第一个字就落到前奏里去了。
    // 判据很简单：**唱词是一句接一句连续出现的**（相邻起音间隔通常 < 2 秒），
    // 而前奏/间奏的起音是零散的（间隔好几秒）。所以把起音按"间隔 ≤ maxGapMs"切成若干段，
    // 取**最长的一段**当作"真正在唱的部分"。
    //
    // 返回下标区间（下标指向 onsets），起音太少或全都很零散时返回整体。
    // ============================================================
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

    // ============================================================
    // ①·六【只裁掉"开头的前奏"，后面的段落一个都不许丢】★ 别改回"取最长段"
    //
    // 用户实测踩过三版坑，最终判据（2026-09-24，别再改回去）：
    //   ① 按"相邻起音间隔 ≤ maxGapMs"把起音切成若干连续段；
    //   ② 从前往后找**第一段"够厚"的**（段内起音个数 ≥ minRunOnsets，默认 4）——
    //      前奏里零散的伴奏起音凑不满，所以会被跳掉；
    //   ③ **从这一段的起点开始，到整首歌最后一个起音为止，全部保留**（不是只留这一段！）
    //
    // 【为什么"只留一段"是错的】用户的歌中间有个 13 秒间奏，实测 80% 阈值下起音被切成
    //   "22.3~100.6s(311 个) · 113.9~172.8s(257 个)"两段。老版取"最长且最早的一段"，
    //   于是 113.9 秒之后的 257 个起音**全被丢掉**，字帧只铺到 100.6 秒 ——
    //   用户报障："起音是对了，但是整首歌你只覆盖了前半段，后半段都没有"。
    //   一首歌的主歌/副歌本来就会被间奏切成好几段，跳过前奏 ≠ 只留一段。
    //
    // 【为什么还要"够厚"这个条件】用户之前报障过"第一个字帧在一分钟后 / 第一段主歌没字帧"，
    //   病根是前奏的零散起音被当成人声、或者第一段主歌被整段跳过。用"起音个数 ≥ 4"当前奏判据：
    //   前奏的零星鼓点/和弦（1~3 个一段）被跳过，而第一段主歌（一个字一个起音）稳稳保住。
    //   万一前奏本身很密（鼓点铺满）导致起点偏早：把播放条先点在第一句上再点「捕捉字头」，
    //   TunerState 会以播放条位置为起点（这是给用户的兜底入口）。
    // ============================================================
    fun trimToVocalStart(
        onsets: Onsets,
        sampleRate: Int,
        maxGapMs: Int = 4000,
        minRunOnsets: Int = 4,        // 少于这么多个起音的段 = 前奏里的零星伴奏，跳过
    ): Onsets {
        if (onsets.size <= minRunOnsets) return onsets
        val maxGapFrames = sampleRate.toLong() * maxGapMs / 1000
        val runs = runsOf(onsets, maxGapFrames)
        // 第一段"够厚"的就是真正开唱的位置；都没够厚就退回第一段（宁可多留，不可漏掉）
        val start = runs.firstOrNull { it.last - it.first + 1 >= minRunOnsets }?.first ?: runs.first().first
        if (start == 0) return onsets
        // ★ 只砍掉起点之前的前奏，起点之后（含间奏之后的各个段落）**全部保留**
        return Onsets(
            onsets.frames.copyOfRange(start, onsets.size),
            onsets.strengths.copyOfRange(start, onsets.size),
        )
    }

    /** 旧的"取最长段"（保留给测试/对比用，正式流程已改用 trimToVocalStart） */
    fun trimToLongestRun(onsets: Onsets, sampleRate: Int, maxGapMs: Int = 2000): Onsets {
        val range = longestRun(onsets, sampleRate, maxGapMs)
        if (range.first == 0 && range.last == onsets.size - 1) return onsets
        return Onsets(
            onsets.frames.copyOfRange(range.first, range.last + 1),
            onsets.strengths.copyOfRange(range.first, range.last + 1),
        )
    }

    // ============================================================
    // ②【从谱图区间提取主导音高段】—— 自动填简谱 / 识别一字多音
    //
    // 步骤（每一步都有它存在的理由）：
    //   1. 逐列取最强频率格 → 频率 → MIDI 音高（浮点）
    //      · 该列最强格的能量低于 minEnergy → 认为是静音/气声，记 null（不参与音高）
    //   2. 中值滤波（窗口 3）→ 去掉单列的跳变（谱图相邻列本来就会抖）
    //   3. 游程编码 → 连续相同的音高算一段
    //   4. 丢掉/并掉过短的段（< minSegmentMs）：那种多半是滑音或噪声
    //
    // 【返回空列表】= 这个区间里没有稳定音高（比如休止符），调用方当作"没填"处理。
    // ============================================================
    fun dominantPitchSegments(
        spec: Spectrogram,
        startFrame: Long,
        endFrame: Long,
        sampleRate: Int,
        // ★ 与谱图显示阈值同一口径（默认 0.80）：用户要求"按照 80% 的阈值去做自动填谱"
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

        // 中值滤波：窗口 3（只对有效列做；NaN 保持 NaN）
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

        // 游程编码 → 段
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

        // 丢掉过短的段（滑音/噪声），再把相邻同音高的段并起来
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

    // ============================================================
    // ③【绝对音高 → 简谱数字 + 八度点】按调性反推（与 jianpuToMidiPitch 互为逆运算）
    //
    // 思路：先算"相对主音的半音数"，再在【7 个音级 × 三个八度候选】里找最接近的那个 ——
    // 之所以要带八度候选，是为了让 rel=11（B）不会被错判成"下一个八度的 1"（12-1=11 距离更远）。
    // 自动填谱时音高是从谱图四舍五入来的，可能落在调外音上（比如 F 调里的 F#），
    // 这时取"最接近的调内音"——对打轴来说这就是最合理的近似。
    // ============================================================
    fun midiToJianpu(pitch: Int, key: Int): Pair<Int, Int> {
        val tonic = JIANPU_BASE_PITCH + ((key % 12) + 12) % 12
        val rel = pitch - tonic
        val octaveBase = floor(rel / 12.0).toInt()
        val within = rel - octaveBase * 12                    // 0..11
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

    // ============================================================
    // ④【自动测调性】用户需求（2026-09-24）："加一个自动分析调性的功能"
    //
    // 做法是音乐信息检索里的经典路子（Krumhansl-Schmuckler 调性轮廓）：
    //   1. 把整首歌的谱图压成 12 维**音级分布**（chroma / PCP）：
    //      逐列取最强频率格 → 频率 → 音高 → 只看它的**音级**（pitch class, 0~11），
    //      把那一列的能量累加到对应音级上。人耳觉得"这首歌是什么调"，本质上就是
    //      这 12 个音级哪个更常出现/更响（主音、属音、下属音最重）。
    //   2. 拿它和 24 个模板（12 个大调 + 12 个小调，各自移调）做**皮尔逊相关**，
    //      取相关最高的那个（模板值来自 Krumhansl & Kessler 1982 的听感实验）。
    //   3. 置信度 = (第一名相关 - 第二名相关) / |第一名相关| —— 差得越开越可信。
    //
    // 【关于小调】本工程的简谱换算表是大调音阶（1=0,2=2,3=4…），所以：
    //   · 大调歌曲 → key = 主音，简谱 1 = 主音 ✓
    //   · 小调歌曲 → 这里仍然返回**小调主音**（保证"1 = 主音"成立），
    //     但要提示用户：小调的 3/6/7 级按大调表换算会偏高半音，需要手动调。
    //     （也可以改成返回关系大调主音，那样简谱写 6 起就是小调 —— 两种记谱习惯都有，
    //      这里选择"1 = 主音"这一种，并在状态栏说清楚。）
    // ============================================================

    /** 大调听感轮廓（Krumhansl & Kessler 1982）：主音 6.35 最稳，属音 4.38 次之 */
    private val MAJOR_PROFILE = floatArrayOf(
        6.35f, 2.23f, 3.48f, 2.33f, 4.38f, 4.09f, 2.52f, 5.19f, 2.39f, 3.66f, 2.29f, 2.88f,
    )

    /** 小调听感轮廓（同上，自然小调版本） */
    private val MINOR_PROFILE = floatArrayOf(
        6.33f, 2.68f, 3.52f, 5.38f, 2.60f, 3.53f, 2.54f, 4.75f, 3.98f, 2.69f, 3.34f, 3.17f,
    )

    /** 调性推测结果 */
    class KeyGuess(
        val key: Int,             // 主音（0=C … 11=B）—— 大小调都给"主音"，保证"简谱 1 = 主音"
        val isMinor: Boolean,     // 是不是小调（只影响提示语；简谱换算表仍是大调）
        val confidence: Float,    // 0~1：第一名与第二名的差距（越接近 1 越可信）
        val chroma: FloatArray,   // 12 维音级分布（调试/以后画图用）
    )

    /**
     * 从谱图推测调性；整首都没有"够响"的内容（或全是噪声）时返回 null。
     * @param energyFloor 只统计能量 ≥ 这个值的列（与谱图显示阈值同口径）
     */
    fun detectKey(
        spec: Spectrogram,
        energyFloor: Float = Spectrogram.DEFAULT_DISPLAY_THRESHOLD,
    ): KeyGuess? {
        if (spec.frameCount == 0) return null

        // 1) 12 维音级分布
        // 【为什么要取"所有超过门限的局部峰"，而不是每列只取最强的一格】
        // 一首歌里经常是**和弦/多声部同时响**（伴奏 + 人声）。只取最强格会把和弦里的
        // 其它音全部丢掉 —— 实测：只弹 C-E-G 三和弦时，只取最强格会让 chroma 只剩一个音级，
        // 于是调性相关退化成一堆平局（实测错判成 E 调、置信度 0%）。
        // 改成"每个响亮且是局部极大的格都算一次"之后，和弦的三个音都能进 chroma。
        // 局部极大同时起到**抑制泛音**的作用：同一个音的相邻频率格不会重复计数。
        val chroma = FloatArray(12)
        for (col in 0 until spec.frameCount) {
            for (b in 1 until spec.binCount - 1) {
                val v = spec.at(col, b)
                if (v < energyFloor) continue                          // 不够响（与谱图显示阈值同口径）
                if (v < spec.at(col, b - 1) || v < spec.at(col, b + 1)) continue   // 不是局部峰
                val pitch = Spectrogram.pitchOfFrequency(spec.binFrequency(b)).roundToInt()
                chroma[((pitch % 12) + 12) % 12] += v
            }
        }
        val total = chroma.sum()
        if (total <= 1e-3f) return null                              // 没有有效内容

        // 2) 归一化后与 24 个模板比相关，取最好的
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

    /**
     * 把模板按 root 旋转后与音级分布做皮尔逊相关。
     * 旋转的含义：模板第 0 位是"主音"的权重，root=r 时表示"音级 r 是主音"。
     */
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
            val t = profile[((i - root) % 12 + 12) % 12]             // 移调后的模板值
            val a = chroma[i] - mc
            val b = t - mp
            num += a * b
            dc += a * a
            dp += b * b
        }
        return if (dc <= 1e-9f || dp <= 1e-9f) 0f else (num / kotlin.math.sqrt(dc * dp))
    }

    // ============================================================
    // ⑤【每列主频】一次全曲扫描，把"每一列的旋律音高"算出来
    //
    // 【为什么单独抽出来】"音符结尾自动吸附"和"八度连续性检测"都要用到
    // "每个字帧区间里旋律在哪、什么时候断"。逐字帧调 dominantPitchSegments 会把
    // 相邻字帧的边界列重复扫好几遍；这里**一次扫完整张谱图**（28153 列 × 96 格 ≈ 270 万次
    // 浮点比较，几十毫秒），之后所有字帧都是线性查表 —— 这是"省性能但效果不变"的关键。
    //
    // 【取列里最强的频率格当主频】与 dominantPitchSegments 的口径一致（该列最强格）；
    // 能量低于 minEnergy → 记 NaN（静音/气声，不参与"音断没断"的判断）。
    // ============================================================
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

    // ============================================================
    // ⑥【音符结尾自动刷新】用户需求（2026-09-25）：
    //   "音符结尾控制也做成自动刷新的，像字帧填字那个逻辑一样 ——
    //    如果这个音符不是最后一个，那么它结尾的位置就是下一个音符开始的位置；
    //    但如果 mel 谱图主频在这个音符开始后过一段时间、在下个音符开启之前断掉了，
    //    说明这个音的确提前结束了，就可以提前结束。"
    //
    // 【默认规则】非最后一个字帧 → 结尾 = 下一个字帧的起点（首尾相接，与手动建帧一致）。
    // 【提前结束】在 [起点 + minHold, 下一帧起点) 里从后往前找"最后一个有主频的列"：
    //   · 它之后到下一帧起点之间必须**连续静了 ≥ minSilenceFrames**（默认 ~80ms）——
    //     只静几列可能是换气的空隙/谱图的抖动，不算"音断了"；
    //   · 且必须满足"开始后过一段时间"（minHold，默认 ~120ms）—— 咬字的头几列本来
    //     就可能不稳定，一上来就判"断了"会把短字全砍掉；
    //   · 都满足 → 结尾 = 主频断掉处（音真的提前结束了）。
    //
    // 【省性能】colPitch 由 dominantPitchPerColumn **一次全曲扫描**算好传进来，
    // 这里每个字帧只做线性查表 —— 整首歌 300 个字帧也就几万次比较，瞬间完成。
    //
    // @param starts/ends 各字帧的起止帧（只读）；返回**新的 ends**（调用方负责写回）
    // @param gapFrames 下一帧起点为 -1（最后一个）时用 defaultEndFrames 兜底
    // ============================================================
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
            // 【★ 最后一个不动】用户需求原话："如果这个音符**不是最后一个**，那么它结尾
            //   的位置就是下一个音符开始的位置" —— 最后一个没有"下一个音符"，保持它
            //   自己原本的结尾（可能被手动拉长过，自动刷新不许截断它）。老实现在这里
            //   会把它改成 start+300ms（bug：手动拉长的尾字帧被悄悄截短）。
            if (i + 1 >= starts.size) continue
            val gapEnd = starts[i + 1]
            if (gapEnd <= start) continue                      // 顺序异常的帧不动（不变式由调用方守住）
            out[i] = gapEnd                                    // ① 默认：唱到下一个音符开口
            // ② 提前结束：区间里"主频断掉"且断得够久才算
            val colFrom = spec.frameToColumn(start + minHoldFrames).toInt().coerceIn(0, spec.frameCount - 1)
            val colTo = spec.frameToColumn(gapEnd).toInt().coerceIn(colFrom, spec.frameCount)
            // 从后往前找最后一个有主频的列
            var lastVoiced = -1
            for (c in colTo - 1 downTo colFrom) {
                if (!colPitch[c].isNaN()) { lastVoiced = c; break }
            }
            if (lastVoiced < 0) continue                       // 整段都没有主频（纯伴奏/气声）→ 保持默认
            // 主频断掉处 = 最后一个有声列的右端；它与 gapEnd 之间必须静了足够久
            val silenceFrames = gapEnd - spec.columnToFrame(lastVoiced.toDouble())
            if (silenceFrames >= minSilenceFrames && lastVoiced > colFrom) {
                val newEnd = spec.columnToFrame(lastVoiced.toDouble())
                if (newEnd > start) out[i] = newEnd            // 提前结束（音真的断了）
            }
        }
        return out
    }

    // ============================================================
    // ⑦【八度连续性检测】用户需求（2026-09-25）：
    //   "如果出现一个音比前一个、后一个同时高出很多或低出很多，
    //    说明有可能八度不对需要调整。"
    //
    // 【为什么比"两侧"而不是只比一侧】人声旋律里单侧大跳很正常（副歌起句动辄 +7~12 半音）；
    //   但"比两边都高出很多"的孤立尖峰几乎只出现在**八度点标错**上 ——
    //   谱图取主频在泛音/基频之间跳变时就会产生这种孤立峰。
    //
    // 【判据】对每个有音高的字帧 i：与左邻、右邻（各自有音高的）的音高差
    //   都 > OCTAVE_JUMP_SEMITONES（12 半音 = 一个八度）且同方向 → 疑似。
    // 返回疑似字帧的下标列表（空 = 没有疑似）。
    // ============================================================
    const val OCTAVE_JUMP_SEMITONES = 12

    fun detectOctaveJumps(pitches: List<Float?>): List<Int> {
        val out = ArrayList<Int>()
        for (i in pitches.indices) {
            val p = pitches[i] ?: continue                     // 没音高的不参与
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

    // ============================================================
    // ⑧【逐句铺稿】用户需求（2026-09-25）：
    //   "到时候解析的是 lrc 文件，这样就有大致句子时间参考了……这样就是逐句解析了"
    //
    // LRC 有【行级】时间（每句在什么时间开唱），把它存进工程后就能逐句铺稿：
    //   · 每句的槽数 = 该句的音槽数（noteSlots 之和，与歌词逐字对应）；
    //   · 句的区间 = [这行起点, 下一行起点)（最后一行用默认句长兜底）；
    //   · 句内槽在区间里**等距取目标时刻**，有起音就吸附到最近的起音（微调），
    //     没起音（这段太轻检不出）就纯等距 —— 有 LRC 参考时"铺满每一句"比
    //     "起音不够就不铺"更符合用户意图。
    //
    // @param lineStarts 每句起点（帧，与歌词行一一对应）
    // @param slotsPerLine 每句的音槽数（与行对应）
    // @param onsets 检出的起音（可 null：没有就用纯等距）
    // ============================================================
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
            // 句的右边界：下一行起点；没有下一行（或下一行更早/相同）→ 默认句长兜底
            val nextRaw = lineStarts.getOrNull(i + 1)
            val gapEnd = if (nextRaw != null && nextRaw > lineStart) nextRaw else (lineStart + defaultLineFrames).coerceAtMost(totalFrames)
            if (gapEnd <= lineStart) continue
            // 句内 targets：slots 个等距时刻（首 = 行起点，尾 = 下一行起点前一点）
            val span = gapEnd - lineStart
            for (b in 0 until slots) {
                val target = lineStart + span * b / slots
                // 有起音 → 吸附到最近的起音（限制在句区间内，不跨句）；没有 → 用目标时刻本身
                val snapped = onsets?.let { o ->
                    o.frames.minByOrNull { f ->
                        if (f < lineStart) (lineStart - f) else if (f >= gapEnd) (f - gapEnd + 1) else kotlin.math.abs(f - target)
                    }?.takeIf { f -> f in lineStart until gapEnd }
                } ?: target
                val start = snapped.coerceIn(lineStart, gapEnd - 1)
                // 终点：下一个槽的起点（纯等距时）；最后一个槽用下一行起点
                val nextTarget = if (b + 1 < slots) lineStart + span * (b + 1) / slots else gapEnd
                val end = maxOf(start + 1, nextTarget).coerceAtMost(totalFrames)
                if (end <= start) continue
                out.add(start until end)
            }
        }
        return out
    }
}
