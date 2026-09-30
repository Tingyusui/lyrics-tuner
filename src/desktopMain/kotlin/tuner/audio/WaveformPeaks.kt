// ============================================
// 【WaveformPeaks.kt】波形峰值金字塔：把全曲采样值预压成"每块最高/最低"
// 为什么要预压：全曲 720 万帧，逐帧画 60fps 会卡死；
// 预压成 min/max 后，画一列只要查 1~2 个块 —— 缩放到任何级别都流畅
// ============================================
package tuner.audio

import kotlin.math.max
import kotlin.math.min

// 【单级峰值】这一级里每块 blockFrames 帧的最低/最高值（左右声道取均值后）
class PeakLevel(   // 单级峰值：每块 blockFrames 帧的最低/最高值
    val blockFrames: Int,     // 一块代表多少帧（0 级 256，往上每级 ×2）
    val mins: ShortArray,     // 每块的最低值
    val maxs: ShortArray,     // 每块的最高值
)

// ============================================
// 【WaveformPeaks】多级峰值：levels[0] 最细（256帧/块），往上逐级粗化
// 构造私有 → 只能通过 build() 创建（保证金字塔结构合法）
// ============================================
class WaveformPeaks private constructor(   // 多级峰值金字塔：levels[0] 最细（256帧/块），往上逐级粗化
    val levels: List<PeakLevel>,
    // 【逐采样动态加载】用户要求"波形图的分辨率足够高（可以做动态加载）"：
    // 金字塔最细只有 256 帧/块 —— 深缩放（每像素 < 128 帧）时波形会变成一块块台阶，
    // 精校对瞬时波形（齿音/呼吸/字头瞬态）恰恰要看这个精度。
    // 所以 build 时顺手留住原始 PCM 引用（不复制，音频本来就在内存里），
    // 深缩放时 queryExact 直接逐采样扫 —— 这就是"动态加载"：平时不花任何额外内存/时间，
    // 只在放大到块粒度不够用的时候才按需读原始采样。
    private val pcm: ShortArray?,   // 原始 PCM（build 一定传；null 只可能是防御性构造）
    private val channels: Int,      // 声道数（查精确值时把声道合成单声）
) {
    // ============================================
    // 【queryExact】逐采样精确查询（只在深缩放时用）
    // 逐帧把左右声道取均值 → 更新 min/max。范围要小（< 256 帧），否则扫得太慢。
    // 没有原始 PCM 就退回 0（绘制层会兜底，不会崩）。
    // ============================================
    fun queryExact(startFrame: Long, endFrame: Long): Pair<Short, Short> {   // 逐采样精确 min/max（深缩放专用）
        val p = pcm
        if (p == null || channels <= 0) return 0.toShort() to 0.toShort()   // 没有原始采样：退回 0
        var mn = Short.MAX_VALUE
        var mx = Short.MIN_VALUE
        var f = startFrame.coerceAtLeast(0L)
        val end = endFrame.coerceAtMost(p.size.toLong() / channels)
        while (f < end) {
            var sum = 0
            for (c in 0 until channels) sum += p[(f * channels + c).toInt()].toInt()   // 声道取均值（和金字塔同口径）
            val v = (sum / channels).toShort()
            if (v < mn) mn = v
            if (v > mx) mx = v
            f++
        }
        return mn to mx   // mn/mx 本来就是 Short，不用再转
    }
    // ============================================
    // 【query】查一段帧范围的 min/max（画波形一列就查一次）
    // 做法：挑"块大小 ≤ 范围跨度"的最细一级，把覆盖到的块聚合起来
    // ============================================
    fun query(startFrame: Long, endFrame: Long): Pair<Short, Short> {   // 查一段帧范围的 min/max（画波形一列就查一次）
        if (endFrame <= startFrame) return 0.toShort() to 0.toShort()   // 退化区间（空区间）直接返回 0，不抛异常
        val span = (endFrame - startFrame).toInt()   // 这段范围跨多少帧
        // 挑级别：块大小不超过跨度的一半（保证一列至少覆盖 2 块，不会漏峰）
        var level = levels.first()   // 从最细的一级开始试
        for (l in levels) {   // 挑"块大小 ≤ 跨度一半"的最细一级（保证一列至少覆盖 2 块，不漏峰）
            if (l.blockFrames * 2 <= span) level = l else break   // 这一级够细就用它；再粗就停
        }
        val startBlock = (startFrame / level.blockFrames).toInt()   // 起点落在第几块
        val endBlock = ((endFrame - 1) / level.blockFrames).toInt()   // 终点落在第几块（endFrame-1 避免边界多算一块）
        // 【Short 聚合】min/max 要用 Int 中转（Short 的 min/max 没有重载），最后转回 Short
        // 用 Int 中转（Short 的 min/max 没有重载），最后转回 Short
        var mn = Int.MAX_VALUE   // 用 Int 中转（Short 的 min/max 没有重载）
        var mx = Int.MIN_VALUE   // 用 Int 中转（Short 的 min/max 没有重载）
        for (b in startBlock..endBlock) {   // 把覆盖到的块聚合起来
            if (b < 0 || b >= level.mins.size) continue   // 越界的块跳过（末尾可能多算一块）
            mn = min(mn, level.mins[b].toInt())           // 聚合这一块的最高/最低
            mx = max(mx, level.maxs[b].toInt())   // 更新最高
        }
        return mn.toShort() to mx.toShort()               // 返回 (最低, 最高)
    }

    companion object {   // 伴生对象：build 是"工厂方法"，保证只能造出合法金字塔
        // ============================================
        // 【build】从全曲 PCM 建金字塔（载入时算一次，180s 实测 <100ms）
        // 0 级：256 帧/块（左右声道取均值）；之后每级块大小 ×2、块数减半
        // ============================================
        fun build(pcm: ShortArray, channels: Int): WaveformPeaks {   // 从全曲 PCM 建金字塔（载入时算一次，180 秒实测 <100ms）
            val levels = mutableListOf<PeakLevel>()   // 逐级收集
            var blockFrames = 256   // 0 级：256 帧/块（基准粒度）
            // 逐级建：直到块数 <= 256（再往上粒度就比"整曲一屏"还粗了）
            while (pcm.size / (blockFrames * channels) >= 1) {   // 还能建出至少一块就继续
                val blockCount = (pcm.size / channels / blockFrames) + 1   // 这一级有多少块
                val mins = ShortArray(blockCount)   // 这一级每块的最低值
                val maxs = ShortArray(blockCount)   // 这一级每块的最高值
                // 每块扫一遍：帧内所有声道的均值 → 更新 min/max
                for (b in 0 until blockCount) {          // 逐块扫
                    val frameStart = b.toLong() * blockFrames   // 这块的起始帧
                    val frameEnd = min(pcm.size.toLong() / channels, frameStart + blockFrames)   // 结束帧（末块不超总长）
                    var mn = Short.MAX_VALUE                  // 先给最大值（下面找比它小的）
                    var mx = Short.MIN_VALUE                  // 先给最小值（下面找比它大的）
                    var f = frameStart   // 帧游标
                    while (f < frameEnd) {   // 扫完这一块
                        // 左右声道取均值（画波形不需要立体声分开）
                        var sum = 0   // 帧内所有声道求和（后面取均值）
                        for (c in 0 until channels) {        // 一帧内所有声道加起来
                            sum += pcm[(f * channels + c).toInt()].toInt()   // 交错排列：第 f 帧第 c 声道
                        }
                        val v = (sum / channels).toShort()   // 声道取均值（画波形不分开）
                        if (v < mn) mn = v                   // 更新这一块的最低
                        if (v > mx) mx = v                   // 更新这一块的最高
                        f++                                  // 下一帧
                    }
                    mins[b] = mn                             // 这块的最低值记下来
                    maxs[b] = mx                             // 最高值记下来
                }
                levels.add(PeakLevel(blockFrames, mins, maxs))   // 这一级建完，收进去
                // 下一级：块大小 ×2；块数已经很少就停
                if (blockCount <= 256) break   // 块数已经很少，再往上粒度比"整曲一屏"还粗，停
                blockFrames *= 2   // 下一级：块大小翻倍、块数减半
            }
            return WaveformPeaks(levels, pcm, channels)   // 建好了（pcm 留着给深缩放的逐采样查询）
        }
    }
}
