// 字帧的字形几何（手稿上那个"小房子"）：上房子装歌词字、下房子是它的镜像装简谱，竖线贯穿整条波形。
// 字帧覆盖在波形上把波形"切开"；Canvas 绘制层和 Text 叠加层必须共用这里同一套数字，否则字和框对不上。
package tuner.ui

import tuner.model.JIANPU_OCTAVE_MAX

/** 一次算好所有关键 y 坐标（px，原点在波形轨画布左上角） */
class CharGlyphGeom(
    val squareH: Float,
    val halfW: Float,
    val triH: Float,
    val sqTopY: Float,
    val sqBotY: Float,
    val topApexY: Float,
    val botApexY: Float,
    val botSqTopY: Float,
    val botSqBotY: Float,
) {
    /** midY = 时值横线基准 */
    val midY: Float get() = (topApexY + botApexY) / 2f

    /** centerY = 整个字形的垂直中心（定位"字写在房子里"） */
    val centerY: Float get() = (sqTopY + botSqBotY) / 2f

    private val dotRowH: Float get() = squareH * 0.17f
    val jianpuDotR: Float get() = (squareH * 0.085f).coerceAtLeast(1.2f)

    /** 八度点画哪几个 y（简谱惯例：点在上 = 高八度）；没有点时返回空表 */
    fun jianpuDotYs(octave: Int): List<Float> {
        val n = octave.coerceIn(-JIANPU_OCTAVE_MAX, JIANPU_OCTAVE_MAX).let { if (it < 0) -it else it }
        if (n == 0) return emptyList()
        return (0 until n).map { i ->
            if (octave > 0) botSqTopY + dotRowH * (i + 0.5f)
            else botSqBotY - dotRowH * (i + 0.5f)
        }
    }

    /** 数字能用的上下沿：让开八度点占掉的那几行 */
    fun jianpuDigitTopY(octave: Int): Float {
        val n = octave.coerceIn(0, JIANPU_OCTAVE_MAX)
        return botSqTopY + dotRowH * n
    }

    fun jianpuDigitBottomY(octave: Int): Float {
        val n = (-octave).coerceIn(0, JIANPU_OCTAVE_MAX)
        return botSqBotY - dotRowH * n
    }
}

/** 比例都从车道高度推出来，窗口与轨道高度变化都不会走形 */
object CharGlyph {

    /** 区域太矮时的兜底高度（保证房子和竖线都还画得出来） */
    private const val GLYPH_MIN_H = 60f

    /** 正方形半宽 / 高：比 0.5 略宽，跟手稿"方方正正但不瘦长"的比例一致 */
    private const val HALF_W_RATIO = 0.62f

    /** 房子是固定尺寸的（不随轨道高度放大），竖线拉满才是切割线；正方形取区域高的 10% 再夹在 [14, 24] */
    fun of(areaTop: Float, areaBottom: Float): CharGlyphGeom {
        val areaH = (areaBottom - areaTop).coerceAtLeast(GLYPH_MIN_H)

        val squareH = (areaH * 0.10f).coerceIn(14f, 24f)
        val triH = squareH * 0.5f
        val halfW = squareH * HALF_W_RATIO

        val sqTopY = areaTop
        val sqBotY = sqTopY + squareH
        val topApexY = sqBotY + triH
        val botSqBotY = areaBottom
        val botSqTopY = botSqBotY - squareH
        val botApexY = botSqTopY - triH              // 下房子的尖（朝上）—— 竖线下端

        return CharGlyphGeom(
            squareH = squareH,
            halfW = halfW,
            triH = triH,
            sqTopY = sqTopY,
            sqBotY = sqBotY,
            topApexY = topApexY,
            botApexY = botApexY,
            botSqTopY = botSqTopY,
            botSqBotY = botSqBotY,
        )
    }

    // 字帧很窄（比如 10ms）时光按"起点到终点"判定会点不到，这里保证至少有这么宽的可点区域
    fun hitHalfWidth(laneTop: Float, laneBot: Float): Float =
        of(laneTop, laneBot).halfW + 4f
}
