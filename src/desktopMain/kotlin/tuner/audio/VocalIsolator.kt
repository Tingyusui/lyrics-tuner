// ============================================
// 【VocalIsolator.kt】纯人声提取：原曲 − 伴奏 = 人声
//
// 【用户需求（2026-09-25）】"用原曲和伴奏做纯人声试试，这样听得清楚，
//   mel 谱图也干净，不用特别卡阈值了。"
//
// 【原理】MOD 的原曲（audio）和伴奏（accompaniment）是**同源混音**：
//   原曲 = 人声 + 伴奏。伴奏轨通常就是"原曲减掉人声"做出来的，
//   所以把两条轨**按采样对齐、按增益匹配后相减**，伴奏互相抵消，剩下人声 ——
//   这比谱减法/中值滤波简单一个数量级，而且同源混音的抵消效果极好（伴奏 -40dB 以上）。
//
// 【三步】
//   ① 【对齐】两条轨的采样起点可能差一点（导出时的编码延迟）：
//      粗对齐按块步长搜（±2 秒、20ms 步长）→ 细对齐逐帧搜（±40ms），
//      判据 = 差值平方和最小（互相关等价形式）。窗口取**中段** 3 秒 ——
//      前奏/尾奏常有淡入淡出与编辑差异，中段最稳。
//   ② 【增益匹配】伴奏可能比原曲里的伴奏成分响/轻一点（响度归一化过）：
//      按中段 RMS 比例缩放伴奏，让两条轨的伴奏成分能量一致，相减才消得干净。
//   ③ 【相减 + 限幅】vocal = song − gain×accomp，采样值夹在 16bit 范围内。
//
// 【采样率】必须一致才做（不一致直接报中文错误，不做糙的重采样 ——
//   线性插值重采样会把高频搅浑，得不偿失；1201 的原曲/伴奏都是 48kHz）。
// 【纯函数】输入两条 LoadedAudio、输出人声 PCM；不碰状态，可单测。
// ============================================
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

        // ============================================================
        // ①【对齐】粗搜（20ms 步长）→ 细搜（逐帧），判据是**归一化互相关**（见 costAt）
        //   —— 不用差值平方和：伴奏轨被响度归一化/增益不同时，差值平方和被"振幅差"主导，
        //   把时间对齐带偏（实测 2 倍响的伴奏挑到 +454 帧，应 ±1000）。
        // 【为什么用中段】前奏/尾奏常有淡入淡出、两条轨的头部还可能有静音差异，
        //   取中段 3 秒做窗口最稳（歌不到 6 秒时取整段）。
        // 【为什么分两步】全范围逐帧搜太贵；粗搜 20ms 步长 + 细搜 ±40ms 逐帧，
        //   两步合计几十毫秒，精度仍到 1 帧。
        // ============================================================
        val winFrames = min(frames / 2, sr * 3)                       // 窗口：中段 3 秒
        val winFrom = (frames - winFrames) / 2                        // 窗口起点（居中）
        // 【±250ms】同源导出的偏移只有几十毫秒（编码延迟），±250ms 绰绰有余。
        // ★ 别放宽到 ±2 秒：周期性强的段落（长音/持续和弦）在宽范围里有**多个等值解**，
        //   差值平方和挑不准（实测合成 440Hz 基线在 ±2s 里挑到 -20000 帧 = 错一个周期倍数）；
        //   窄范围既准又省（粗搜 250/20 = 13 次而不是 200 次）。
        val maxShiftFrames = sr / 4L                                  // 粗搜范围 ±250ms

        // 读一个采样（song 用自己的声道数；accomp 同理）—— 局部函数，避免越界
        fun songAt(frame: Int, c: Int): Int {
            val i = frame * song.format.channels + c
            return if (i < songPcm.size) songPcm[i].toInt() else 0
        }
        // 【★ 越界返回 0，绝不夹取到边界】踩过的坑：相减时 f+offset 越界（伴奏比原曲短/
        // 偏移后出界）时 coerceIn(0, ...) 会拿**边界采样**来减 —— 前 25ms 全在用
        // shifted[0] 减，残差巨大（实测 err 0.0791 全来自这 1000 帧）。
        // 越界返回 0 = "伴奏没有这段，不减" —— 不会出巨错；真实场景两条轨几乎等长，
        // 只有曲头/曲尾一小段不受影响。
        fun accAt(frame: Int, c: Int): Int {
            if (frame < 0) return 0                                       // 出界（偏移后越过曲头）→ 不减
            val i = frame * accomp.format.channels + c
            return if (i < accPcm.size) accPcm[i].toInt() else 0          // 出界（越过曲尾）→ 不减
        }

        // ①·一 粗对齐：20ms 步长，窗口内每隔 stride 个采样取一个点算差值平方和
        // 【平手取 |shift| 更小的】★ 纯周期段落（长音/持续和弦）在整数周期偏移处
        //   差值平方和**完全相等**（多解等值）——严格小于才换的话会保留"遍历到的第一个"，
        //   而遍历从最负的 shift 开始 → 总是挑到最偏的解（实测合成基线挑到 -10000 帧）。
        //   平手取离 0 更近的：导出延迟本来就小，物理上也更合理。
        val coarseStep = (sr / 50).coerceAtLeast(1)                   // 20ms
        val stride = 64                                               // 窗口内隔 64 采样取点（省 64 倍）
        var bestCoarse = 0L
        // ============================================================
        // 【遍历顺序从 0 开始向两边扩展 + cost 用归一化负相关】★ 两个坑都修过：
        //   ① 遍历顺序：纯周期段落（长音/持续和弦）在"整数周期"偏移处 cost **完全相等**
        //      （多解等值，440/220Hz 的等值点是 ±2000 帧的倍数）。从最负的 shift 开始遍历
        //      会把第一个等值点（最偏的）锁死；0 又可能不在粗搜格点上（maxShift 不是
        //      step 整数倍时），细搜就永远够不到 0 —— 实测基线挑到 -2000、偏移伴奏
        //      挑到 -20000 帧。从 0 开始：等值点抢不过先到的（离 0 最近的赢）。
        //   ② cost 用**归一化负相关**（而不是差值平方和）：伴奏轨被响度归一化/增益不同时，
        //      差值平方和被"振幅差"主导，把时间对齐带偏（实测 2 倍响的伴奏挑到 +454 帧，
        //      应 ±1000）。相关系数对振幅差**免疫**，只对相位/时间敏感 —— 这是配准的标准做法。
        // ============================================================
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

        // ①·二 细对齐：粗对齐结果 ±40ms 里逐帧搜（★ 同样从中心向两边：粗对齐结果先到）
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

        // ============================================================
        // ②【增益匹配】★ 不能用"整轨 RMS"比：原曲 = 人声 + 伴奏，RMS(song) 包含
        //   人声能量 → gain 被人声抬高（实测合成基线 gain=1.41，应 1.0）→ 相减过减、
        //   伴奏消不干净。人声是【间歇】的（句间停顿/字间空隙），伴奏连续 ——
        //   把窗口切成 50ms 块，每块算 ratio = RMS(song块)/RMS(伴奏块@offset)，
        //   取**低分位数（25%）**当 gain：人声停顿处的块 song ≈ 伴奏 → ratio ≈ 真实增益；
        //   人声占主导的块 ratio 被抬高，取低分位数正好把它们滤掉。
        // ============================================================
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

        // ============================================================
        // ③【相减 + 限幅】vocal = song − gain×accomp@offset
        //   输出帧数 = 原曲帧数（人声轨跟原曲对齐，方便与字帧/播放线共用时间轴）。
        // ============================================================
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
