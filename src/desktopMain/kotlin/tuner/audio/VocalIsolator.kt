// 纯人声提取：原曲 − 伴奏 = 人声。两条轨是同源混音，按采样对齐、按增益匹配后相减，伴奏互相抵消
//（实测 -40dB 以上），比谱减法/中值滤波简单一个数量级。三步：对齐（粗搜 20ms → 细搜逐帧）、增益匹配、相减限幅。
// ★ 采样率必须一致才做（不一致直接报中文错误，不做糙的重采样 —— 线性插值会把高频搅浑）。
package tuner.audio

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

object VocalIsolator {

    /** 提取结果：人声 PCM（16bit 交织）+ 对齐信息（状态栏说明用） */
    class Result(
        val pcm: ShortArray,        // 人声（16bit 交织，L R L R）
        val channels: Int,          // 声道数（跟原曲一致）
        val offsetFrames: Long,     // 伴奏相对原曲的偏移（帧；对齐用的）
        val gain: Float,            // 伴奏的增益系数（增益匹配用的）
    )

    /**
     * 从原曲与伴奏提取纯人声。
     * @throws IllegalArgumentException 采样率不一致 / 任一轨太短
     */
    fun extract(song: LoadedAudio, accomp: LoadedAudio): Result {
        val sr = song.format.sampleRate.toInt()
        require(sr == accomp.format.sampleRate.toInt()) {
            "原曲与伴奏的采样率不一致（$sr Hz vs ${accomp.format.sampleRate.toInt()} Hz），做不了纯人声提取"
        }
        val ch = min(song.format.channels, accomp.format.channels)
        require(ch >= 1) { "原曲与伴奏都没有声道信息" }

        val songPcm = song.pcm
        val accPcm = accomp.pcm
        // 可用的帧数 = 两条轨里较短的那个（都按自己的声道数折算成帧）
        val songFrames = songPcm.size / song.format.channels
        val accFrames = accPcm.size / accomp.format.channels
        val frames = min(songFrames, accFrames)
        require(frames > sr / 2) { "音频太短（不足半秒），做不了纯人声提取" }

        // 窗口取**中段** 3 秒：前奏/尾奏常有淡入淡出、两条轨头部还可能有静音差异（歌不到 6 秒取整段）。
        // 分两步搜为了省钱：全范围逐帧搜太贵，粗搜 + 细搜合计几十毫秒而精度仍到 1 帧。
        val winFrames = min(frames / 2, sr * 3)                       // 窗口：中段 3 秒
        val winFrom = (frames - winFrames) / 2                        // 窗口起点（居中）
        // ★ 范围只给 ±250ms（同源导出的偏移只有几十毫秒的编码延迟），别放宽到 ±2 秒：
        // 周期性强的段落（长音/持续和弦）在宽范围里有多个等值解，实测合成 440Hz 基线在 ±2s 里挑到错一个周期倍数。
        val maxShiftFrames = sr / 4L                                  // 粗搜范围 ±250ms

        // 读一个采样（song 用自己的声道数；accomp 同理）—— 局部函数，避免越界
        fun songAt(frame: Int, c: Int): Int {
            val i = frame * song.format.channels + c
            return if (i < songPcm.size) songPcm[i].toInt() else 0
        }
        // ★ 越界返回 0，绝不 coerceIn 到边界：夹取会拿**边界采样**来减（实测前 25ms 全在用 shifted[0] 减，
        // 残差 0.0791 全来自那 1000 帧）。返回 0 = "伴奏没有这段，不减"，不会出巨错。
        fun accAt(frame: Int, c: Int): Int {
            if (frame < 0) return 0                                       // 出界（偏移后越过曲头）→ 不减
            val i = frame * accomp.format.channels + c
            return if (i < accPcm.size) accPcm[i].toInt() else 0          // 出界（越过曲尾）→ 不减
        }

        val coarseStep = (sr / 50).coerceAtLeast(1)                   // 20ms
        val stride = 64                                               // 窗口内隔 64 采样取点（省 64 倍）
        var bestCoarse = 0L
        // ★ 判据用**归一化负相关**而不是差值平方和：伴奏轨被响度归一化/增益不同时，
        // 差值平方和被"振幅差"主导、把时间对齐带偏（实测 2 倍响的伴奏挑到 +454 帧，应 ±1000）；
        // 相关系数对振幅差免疫、只对相位/时间敏感，这是配准的标准做法。
        fun costAt(cand: Long, stride: Int): Double {
            var sa = 0.0     // Σ(song × accomp)
            var ss = 0.0     // Σ(song²)
            var aa = 0.0     // Σ(accomp²)
            var frame = winFrom
            val winEnd = winFrom + winFrames
            while (frame < winEnd) {
                for (c in 0 until ch) {
                    val s = songAt(frame, c).toDouble()
                    val a = accAt(frame + cand.toInt(), c).toDouble()
                    sa += s * a
                    ss += s * s
                    aa += a * a
                }
                frame += stride
            }
            val denom = kotlin.math.sqrt(ss * aa)
            // 负相关：相关越高（两条轨越像）cost 越小；退化的窗口（全静音）给 0（不参与竞争）
            return if (denom <= 1e-9) 0.0 else -sa / denom
        }

        // ★ 从 0 开始向两边扩展遍历：纯周期段落在整数周期处 cost 完全相等，从最负开始会把最偏的等值点锁死。
        val maxK = ((maxShiftFrames + coarseStep - 1) / coarseStep).toInt()   // 步数（向上取整）
        var bestCoarseCost = Double.MAX_VALUE
        println("[纯人声] ① 粗搜：${maxK * 2 + 1} 个候选 × 窗口 $winFrames 帧（stride=$stride）")
        for (k in 0..maxK) {
            for (cand in longArrayOf(k.toLong() * coarseStep, -k.toLong() * coarseStep)) {
                if (k > 0 && cand == 0L) continue                              // ±0 重复（k=0 已算过）
                if (abs(cand) > maxShiftFrames) continue                       // 超出搜索范围
                val cost = costAt(cand, stride)
                if (cost < bestCoarseCost) { bestCoarseCost = cost; bestCoarse = cand }
            }
        }

        // 细对齐：粗对齐结果 ±40ms 里逐帧搜（★ 同样从中心向两边：粗对齐结果先到）
        val fineRange = (sr / 25).coerceAtLeast(1)                    // ±40ms
        println("[纯人声] ② 粗搜完成 bestCoarse=$bestCoarse → 细搜 ±$fineRange 帧")
        var bestOffset = bestCoarse
        var bestCost = Double.MAX_VALUE
        for (k in 0..fineRange) {
            for (cand in longArrayOf(bestCoarse + k, bestCoarse - k)) {
                val cost = costAt(cand, 4)                            // 细搜窗口小，隔 4 采样取点也够
                if (cost < bestCost) { bestCost = cost; bestOffset = cand }
            }
        }
        val offset = bestOffset.toInt()                               // 伴奏要偏移多少帧才对齐

        // ★ 增益不能用"整轨 RMS"比：RMS(song) 含人声能量会把 gain 抬高（实测基线 gain=1.41，应 1.0）→ 过减、消不干净。
        // 人声间歇而伴奏连续，所以切成 50ms 块取 ratio 的**低分位数（25%）**：人声停顿处 song ≈ 伴奏 → ratio ≈ 真实增益。
        val blockFrames = (sr / 20).coerceAtLeast(1)                  // 50ms 一块
        val ratios = ArrayList<Float>()
        var block = winFrom
        while (block + blockFrames <= winFrom + winFrames) {
            var sumS = 0.0
            var sumA = 0.0
            var n = 0
            for (f in block until block + blockFrames) {
                for (c in 0 until ch) {
                    val s = songAt(f, c).toDouble()
                    val a = accAt(f + offset, c).toDouble()
                    sumS += s * s
                    sumA += a * a
                    n++
                }
            }
            val rmsS = sqrt(sumS / n.coerceAtLeast(1))
            val rmsA = sqrt(sumA / n.coerceAtLeast(1))
            if (rmsA > 1e-9) ratios.add((rmsS / rmsA).toFloat())
            block += blockFrames
        }
        // 25 分位数（人声停顿处的块）：块太少（窗口 < 200ms）时退回整轨比值
        val gain = if (ratios.size >= 4) {
            ratios.sort()
            ratios[(ratios.size - 1) / 4]
        } else {
            // 整轨 RMS 比（窗口太短切不出块时的兜底）
            var sumSong = 0.0
            var sumAcc = 0.0
            var count = 0
            var frame = winFrom
            val winEnd = winFrom + winFrames
            while (frame < winEnd) {
                for (c in 0 until ch) {
                    val s = songAt(frame, c).toDouble()
                    val a = accAt(frame + offset, c).toDouble()
                    sumSong += s * s
                    sumAcc += a * a
                    count++
                }
                frame += 16
            }
            val rmsSong = sqrt(sumSong / count.coerceAtLeast(1))
            val rmsAcc = sqrt(sumAcc / count.coerceAtLeast(1))
            if (rmsAcc > 1e-9) (rmsSong / rmsAcc).toFloat() else 1f
        }

        // vocal = song − gain×accomp@offset。输出帧数 = 原曲帧数（人声跟原曲对齐，方便与字帧/播放线共用时间轴）。
        val out = ShortArray(songFrames * ch)
        for (f in 0 until songFrames) {
            for (c in 0 until ch) {
                val s = songAt(f, c)
                val a = accAt(f + offset, c)
                // 相减：伴奏乘增益后从原曲里减掉；夹在 16bit 范围（溢出会绕回产生爆音）
                val v = s - (a * gain).toInt()
                out[f * ch + c] = v.coerceIn(-32768, 32767).toShort()
            }
        }
        return Result(out, ch, offset.toLong(), gain)
    }
}
