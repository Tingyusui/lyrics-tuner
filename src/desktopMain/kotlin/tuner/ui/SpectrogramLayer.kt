// ============================================
// 【SpectrogramLayer.kt】谱图的"画"：能量矩阵 → 热力位图，以及音高 ↔ 频率格换算
//
// 【为什么要把谱图烤成一张位图】谱图有 7000 列 × 48 行 = 33 万个格子。
// 如果每帧都用 drawRect 一格一格画，60fps 下直接卡死；烤成 ImageBitmap 之后，
// 每帧只有【一次 drawImage】（缩放交给 GPU/软件光栅器），播放时几乎零开销。
// 代价是位图要生成一次（几十~两百毫秒），所以放在后台线程做（见 PianoRollView）。
//
// 【频域怎么对应】这是用户明确要求的一点，做法是"两头都走对数频率轴"：
//   · 谱图的每一格 = 一个对数等宽的频率中心（一格≈一个半音，见 Spectrogram.kt）
//   · 钢琴窗的每一行 = 一个 MIDI 音高（半音等距 = 对数等距）
//   两条轴都是对数的 ⇒ 它们之间是【线性映射】，只要算出"顶行音高对应的格"和
//   "底行音高对应的格"，就能把整张谱图按正确的比例贴到 24 行上（不多不少、不偏不斜）。
//   pitchToBinFloat() 就是这个换算的唯一入口。
//
// 【时值怎么对应】横轴直接用工程的帧时间轴：
//   谱图列 ←→ 源帧的换算含【窗中心补偿】（见 Spectrogram.frameToColumn），
//   剩下的交给 Timeline.xOf 的同一个比例 —— 所以谱图和字帧、播放线是同一根时间尺。
// ============================================
package tuner.ui

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import tuner.audio.Spectrogram
import kotlin.math.ln
import kotlin.math.pow

// ============================================
// 【显示阈值】用户要求："mel 谱图应该加个阈值，功率太低不显示"、"阈值设高一点，
// 或者创建一个能调阈值的滑块" —— 两样都做了：默认值 0.25（见 Spectrogram.DEFAULT_DISPLAY_THRESHOLD），
// 并且在控制条上给了滑块，改它只需重建位图（几十毫秒），不用重算 FFT，所以能实时拖。
// 低于阈值的格子【什么都不画】—— 好处有两个：
//   ① 画面干净：只有真正有声音的地方才亮，背景不会被弱噪声糊成一片灰；
//   ② 少干活：位图生成时跳过的格子越多越快（3 分钟音频有 270 万格）。
// ============================================

// 【位图宽度上限】屏幕最宽也就 1600 像素，但【放大时的线性插值】需要一些余量才平滑，
// 所以上限给到 4096（比屏幕宽 2.5 倍）。超过上限就按比例合并列（取区间内的最大值，
// 避免把细旋律"平均掉"）。列密了（hop 256）之后，3 分钟音频有 28000 列 → 压到 4096。
private const val MAX_IMAGE_WIDTH = 4096

// ============================================
// 【buildSpectrogramImage】能量矩阵 → 位图（低频在下、高频在上）
// 低于阈值的格不画；列数超过 MAX_IMAGE_WIDTH 时按区间取最大值合并。
// ⚠️ 像素行 y = binCount-1-bin：把低频放到图像【下方】，这样贴到钢琴窗上时
//    与"行越高音越高"的方向一致（否则谱图整个上下颠倒）。
// ============================================
internal fun buildSpectrogramImage(
    spec: Spectrogram,
    threshold: Float = Spectrogram.DEFAULT_DISPLAY_THRESHOLD,
): ImageBitmap {
    val h = spec.binCount
    val srcW = spec.frameCount
    val merge = if (srcW > MAX_IMAGE_WIDTH) srcW.toFloat() / MAX_IMAGE_WIDTH else 1f   // 每列合并多少源列
    val w = if (merge > 1f) MAX_IMAGE_WIDTH else srcW
    val image = ImageBitmap(w, h)
    val canvas = Canvas(image)
    val paint = Paint()
    for (col in 0 until w) {
        // 这一列对应的源列区间（合并时取区间最大值 —— 旋律的亮点不能被平均掉）
        val from = (col * merge).toInt()
        val to = if (merge > 1f) ((col + 1) * merge).toInt().coerceAtMost(srcW) else from + 1
        for (bin in 0 until h) {
            var v = 0f
            for (c in from until to) {
                val e = spec.at(c, bin)
                if (e > v) v = e
            }
            if (v <= threshold) continue                 // ★ 阈值：功率太低不显示（见常量说明）
            paint.color = heatColor(v)
            val y = (h - 1 - bin).toFloat()              // 垂直翻转（见文件头）
            canvas.drawRect(col.toFloat(), y, col + 1f, y + 1f, paint)
        }
    }
    return image
}

// ============================================
// 【heatColor】能量 0..1 → 热力颜色
// 配色按"越响越亮"排：深蓝黑 → 青蓝 → 黄绿 → 亮黄白。
// 为什么不用彩虹色：彩虹色在人眼里亮度不单调，弱音和强音看起来差不多亮，
// 而"看旋律"最需要一眼分出强弱轮廓。
// ============================================
internal fun heatColor(v: Float): Color {
    val t = v.coerceIn(0f, 1f)
    return if (t < 0.5f) {
        val k = t * 2f                                   // 前半段：深蓝 → 青
        Color(0.04f + 0.00f * k, 0.06f + 0.48f * k, 0.18f + 0.52f * k, 1f)
    } else {
        val k = (t - 0.5f) * 2f                          // 后半段：青 → 亮黄白
        Color(0.04f + 0.92f * k, 0.54f + 0.42f * k, 0.70f - 0.30f * k, 1f)
    }
}

// ============================================
// 【pitchToBinFloat】MIDI 音高 → 谱图频率格（浮点，便于线性插值到行上）
// 换算链：音高 → 频率（十二平均律）→ 频率在对数轴上的位置 → 格号
// 超出谱图频段的音高会被夹到两端（0 或 BIN_COUNT-1）。
// ============================================
internal fun pitchToBinFloat(pitch: Int): Float {
    val freq = 440.0 * 2.0.pow((pitch - 69) / 12.0)      // A4 = 440Hz 是十二平均律的基准
    val lo = Spectrogram.MIN_FREQ_HZ
    val hi = Spectrogram.MAX_FREQ_HZ
    if (freq <= lo) return 0f
    if (freq >= hi) return (Spectrogram.BIN_COUNT - 1).toFloat()
    return (ln(freq / lo) / ln(hi / lo) * (Spectrogram.BIN_COUNT - 1)).toFloat()
}

// 【频率 → 连续音高】已挪到 Spectrogram（audio 层）：app 与 ui 都要用，只能放在最底层。
// 这里直接用 Spectrogram.pitchOfFrequency(...)。

// ============================================
// 【限制钢琴窗顶行音高】用户要求："钢琴窗直接不要 mel 谱图之外的部分" ——
// 可滚动音域夹在 range 内，同时保证 rows 行都放得下：
//   顶行最高 = range.last（往下 24 行正好到 range.last-23）
//   顶行最低 = range.first + rows - 1（往上 0 行正好到 range.first）
// （范围比 rows 还窄时退化为 range.last，避免 coerceIn 的上下界颠倒。）
// ============================================
internal fun clampTopPitch(topPitch: Int, rows: Int, range: IntRange): Int {
    val maxTop = range.last
    val minTop = (range.first + rows - 1).coerceAtMost(maxTop)
    return topPitch.coerceIn(minTop, maxTop)
}

// ============================================
// 【谱图在画布上的 y 区间】★ 用户报障点："我怎么往顶上滚你为了覆盖钢琴窗拉伸梅尔谱图啊？
//   一定要对应啊，梅尔谱图不够宽那说明那部分钢琴窗不需要"
//
// 【正确做法】谱图的上下边界锚定在【频率对应的音高行】上，然后把位图的整个高度
// 映射到这一个区间里 —— 于是：
//   · 区间高度【恒定】（= 谱图频段 100~2000Hz 对应的 4.32 个八度 ≈ 51.9 行 × 行高），
//     与当前看的是哪个音区【无关】→ 换音区是"整体平移"，绝不会被拉伸；
//   · 音区滚到 2000Hz 以上时，谱图上边界落到画布下方 → 那些行【天然留空】
//     （那里本来就没有谱图数据，硬拉一张图上去才是错的）；
//   · 滚到 100Hz 以下时，整块谱图跑到画布外 → 调用方直接跳过绘制。
// 计算出来的区间可能超出画布（负值或大于画布高），交给 Canvas 的裁剪处理即可 —— 不要夹取，
// 一夹就又变成拉伸了。
// ============================================
internal fun spectrogramYRange(
    topPitch: Int,
    rows: Int,
    canvasH: Float,
    spec: Spectrogram,
): Pair<Float, Float> {
    val rowH = canvasH / rows
    val pitchHigh = Spectrogram.pitchOfFrequency(spec.maxFreqHz)   // 位图顶边 = 最高频（2000Hz → 约 95.2 音高）
    val pitchLow = Spectrogram.pitchOfFrequency(spec.minFreqHz)    // 位图底边 = 最低频（100Hz → 约 43.3 音高）
    // 【行的 y 约定】第 r 行（r = topPitch - pitch）占 [r*rowH, (r+1)*rowH]，行中心 = (r + 0.5) * rowH
    val yTop = ((topPitch - pitchHigh + 0.5) * rowH).toFloat()
    val yBottom = ((topPitch - pitchLow + 0.5) * rowH).toFloat()
    return yTop to yBottom
}

// ============================================
// 【谱图衬底的绘制入口】给 PianoRollView 用。
// 【两条轴都"严格对应、不拉伸"】：
//   · 纵轴 = 音高（上面那段 spectrogramYRange 保证）；
//   · 横轴 = 帧时间轴：谱图列 → 源帧 → 画布像素，逐段精确映射（不再把可见区间拉到满宽）。
// ============================================
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSpectrogramLayer(
    spec: Spectrogram,
    image: ImageBitmap,
    topPitch: Int,
    rows: Int,
    startFrame: Long,
    endFrame: Long,
    canvasW: Float,
    canvasH: Float,
    alpha: Float,
) {
    // ① 纵向：谱图的 y 区间（高度恒定，随音区平移；超出画布的部分由 Canvas 裁掉）
    val (yTop, yBottom) = spectrogramYRange(topPitch, rows, canvasH, spec)
    if (yBottom <= 0f || yTop >= canvasH) return          // 完全不在视野内 → 什么都不画（留空）
    val dh = yBottom - yTop
    if (dh <= 0.5f) return

    // ② 横向：可见时间区间覆盖谱图哪几列（位图可能被降采样过，所以再换算一次列号）
    val colScale = image.width.toDouble() / spec.frameCount
    val maxCol = (image.width - 1).coerceAtLeast(0)
    val sx = kotlin.math.floor(spec.frameToColumn(startFrame) * colScale).toInt().coerceIn(0, maxCol)
    val ex = kotlin.math.ceil(spec.frameToColumn(endFrame) * colScale).toInt().coerceIn(sx + 1, image.width)

    // ③ 把这段位图放到"它对应的那几帧"所占的像素位置上（不是拉到整个画布宽）
    val spanFrames = (endFrame - startFrame).coerceAtLeast(1L)
    val pxPerFrame = canvasW / spanFrames
    val frameAtSx = spec.columnToFrame(sx / colScale)     // 位图第 sx 列对应的源帧
    val frameAtEx = spec.columnToFrame(ex / colScale)
    val dstLeft = ((frameAtSx - startFrame) * pxPerFrame).toFloat()
    val dstRight = ((frameAtEx - startFrame) * pxPerFrame).toFloat()
    val dw = dstRight - dstLeft
    if (dw <= 0.5f) return

    // ④ 一次绘制（半透明 + 双线性插值）
    // 【filterQuality = Medium 是"清晰"的关键】谱图位图比屏幕小（96 格 → 几百像素高），
    //   放大时若用最近邻插值（None）就是一片横条马赛克；双线性插值（Medium）让能量在行/列之间
    //   平滑过渡，看起来是一张连续热力图。（不用 High：双三次画质再细一点，但每帧重采样
    //   近 50 万像素，软件渲染下不划算。）
    drawImage(
        image = image,
        srcOffset = androidx.compose.ui.unit.IntOffset(sx, 0),
        srcSize = androidx.compose.ui.unit.IntSize(ex - sx, image.height),
        dstOffset = androidx.compose.ui.unit.IntOffset(
            dstLeft.toInt(),
            yTop.toInt(),
        ),
        dstSize = androidx.compose.ui.unit.IntSize(
            dw.toInt().coerceAtLeast(1),
            dh.toInt().coerceAtLeast(1),
        ),
        alpha = alpha,
        filterQuality = FilterQuality.Medium,
    )
}
