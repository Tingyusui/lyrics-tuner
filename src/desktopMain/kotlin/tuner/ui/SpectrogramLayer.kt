// 谱图的"画"：能量矩阵 → 热力位图 + 音高↔频率格换算。
// 33 万格逐格 drawRect 会卡死，所以烤成 ImageBitmap、每帧只 drawImage 一次（生成放后台线程）；
// 纵轴与钢琴窗都是对数轴 → 之间是线性映射。阈值只在建位图时用，改它不重算 FFT。
package tuner.ui

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import tuner.audio.Spectrogram
import kotlin.math.ln
import kotlin.math.pow

private const val MAX_IMAGE_WIDTH = 4096

/** 低于阈值的格什么都不画：画面干净，且位图生成更快 */
internal fun buildSpectrogramImage(
    spec: Spectrogram,
    threshold: Float = Spectrogram.DEFAULT_DISPLAY_THRESHOLD,
): ImageBitmap {
    val h = spec.binCount
    val srcW = spec.frameCount
    val merge = if (srcW > MAX_IMAGE_WIDTH) srcW.toFloat() / MAX_IMAGE_WIDTH else 1f
    val w = if (merge > 1f) MAX_IMAGE_WIDTH else srcW
    val image = ImageBitmap(w, h)
    val canvas = Canvas(image)
    val paint = Paint()
    for (col in 0 until w) {
        // 合并列时取区间最大值：旋律的亮点不能被平均掉
        val from = (col * merge).toInt()
        val to = if (merge > 1f) ((col + 1) * merge).toInt().coerceAtMost(srcW) else from + 1
        for (bin in 0 until h) {
            var v = 0f
            for (c in from until to) {
                val e = spec.at(c, bin)
                if (e > v) v = e
            }
            if (v <= threshold) continue
            paint.color = heatColor(v)
            // 低频放到图像下方（y = binCount-1-bin），否则贴到钢琴窗上会上下颠倒
            val y = (h - 1 - bin).toFloat()
            canvas.drawRect(col.toFloat(), y, col + 1f, y + 1f, paint)
        }
    }
    return image
}

/** 能量 0..1 → 热力色。不用彩虹色：它的亮度不单调，弱音和强音看起来一样亮 */
internal fun heatColor(v: Float): Color {
    val t = v.coerceIn(0f, 1f)
    return if (t < 0.5f) {
        val k = t * 2f                                   // 深蓝 → 青
        Color(0.04f + 0.00f * k, 0.06f + 0.48f * k, 0.18f + 0.52f * k, 1f)
    } else {
        val k = (t - 0.5f) * 2f                          // 青 → 亮黄白
        Color(0.04f + 0.92f * k, 0.54f + 0.42f * k, 0.70f - 0.30f * k, 1f)
    }
}

/** MIDI 音高 → 谱图频率格（浮点，便于插值）；超出频段的音高夹到两端 */
internal fun pitchToBinFloat(pitch: Int): Float {
    val freq = 440.0 * 2.0.pow((pitch - 69) / 12.0)
    val lo = Spectrogram.MIN_FREQ_HZ
    val hi = Spectrogram.MAX_FREQ_HZ
    if (freq <= lo) return 0f
    if (freq >= hi) return (Spectrogram.BIN_COUNT - 1).toFloat()
    return (ln(freq / lo) / ln(hi / lo) * (Spectrogram.BIN_COUNT - 1)).toFloat()
}

// 【频率 → 连续音高】在 Spectrogram（audio 层）：app 与 ui 都要用，只能放最底层。

/** 用户要求"钢琴窗直接不要 mel 谱图之外的部分"；范围比 rows 窄时退化，避免 coerceIn 上下界颠倒 */
internal fun clampTopPitch(topPitch: Int, rows: Int, range: IntRange): Int {
    val maxTop = range.last
    val minTop = (range.first + rows - 1).coerceAtMost(maxTop)
    return topPitch.coerceIn(minTop, maxTop)
}

/**
 * 谱图在画布上的 y 区间。用户报障过"往顶上滚你就为了覆盖钢琴窗拉伸梅尔谱图"：上下边界锚定在音高行上，
 * 区间高度恒定（与看哪个音区无关），换音区是整体平移。区间超出画布时交给 Canvas 裁剪 —— 夹取就又变成拉伸。
 */
internal fun spectrogramYRange(
    topPitch: Int,
    rows: Int,
    canvasH: Float,
    spec: Spectrogram,
): Pair<Float, Float> {
    val rowH = canvasH / rows
    val pitchHigh = Spectrogram.pitchOfFrequency(spec.maxFreqHz)   // 位图顶边 = 最高频
    val pitchLow = Spectrogram.pitchOfFrequency(spec.minFreqHz)    // 位图底边 = 最低频
    // 第 r 行占 [r*rowH, (r+1)*rowH]，行中心 = (r + 0.5) * rowH
    val yTop = ((topPitch - pitchHigh + 0.5) * rowH).toFloat()
    val yBottom = ((topPitch - pitchLow + 0.5) * rowH).toFloat()
    return yTop to yBottom
}

/** 谱图衬底入口（PianoRollView 用）：横轴逐段精确映射到帧时间轴，不拉到满宽 */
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
    val (yTop, yBottom) = spectrogramYRange(topPitch, rows, canvasH, spec)
    if (yBottom <= 0f || yTop >= canvasH) return
    val dh = yBottom - yTop
    if (dh <= 0.5f) return

    // 位图可能降采样过，列号要按 image.width / frameCount 再换算
    val colScale = image.width.toDouble() / spec.frameCount
    val maxCol = (image.width - 1).coerceAtLeast(0)
    val sx = kotlin.math.floor(spec.frameToColumn(startFrame) * colScale).toInt().coerceIn(0, maxCol)
    val ex = kotlin.math.ceil(spec.frameToColumn(endFrame) * colScale).toInt().coerceIn(sx + 1, image.width)

    val spanFrames = (endFrame - startFrame).coerceAtLeast(1L)
    val pxPerFrame = canvasW / spanFrames
    val frameAtSx = spec.columnToFrame(sx / colScale)
    val frameAtEx = spec.columnToFrame(ex / colScale)
    val dstLeft = ((frameAtSx - startFrame) * pxPerFrame).toFloat()
    val dstRight = ((frameAtEx - startFrame) * pxPerFrame).toFloat()
    val dw = dstRight - dstLeft
    if (dw <= 0.5f) return

    // filterQuality 必须用 Medium（双线性）：位图比屏幕小，None 放大是一片横条马赛克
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
