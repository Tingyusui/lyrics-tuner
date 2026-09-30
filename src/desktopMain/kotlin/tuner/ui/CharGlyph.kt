// ============================================
// 【CharGlyph.kt】字帧的字形几何（手稿上画的那个"小房子"）
//
// 手稿原图（用户亲笔）长这样：
//
//    ╔═══════════════╗  ← 波形轨的上沿
//    ║   ┌────────┐  ║
//    ║   │   啊   │  ║  ← 上房子：正方形在上 + 倒置等腰三角形在下（尖朝下）
//    ║   └───┬────┘  ║     里面装"歌词的某个字"
//    ║       ▼       ║
//    ║  ～～～│～～～  ║  ← 竖线【贯穿整条波形】像切割线：
//    ║  ～～～│～～～  ║     标出这个字【开始发声】的那一瞬间
//    ║       ▲       ║
//    ║   ┌───┴────┐  ║
//    ║   │   6    │  ║  ← 下房子：上房子关于竖线的镜像（尖朝上），将来装【简谱】
//    ║   └────────┘  ║
//    ╚═══════════════╝  ← 波形轨的下沿
//
// 注意：字帧【不是单独一轨】，而是【覆盖在波形上面】的 —— 波形铺满整条轨道，
//       字帧的竖线盖上去把它切开（用户原话："像切割一样"）。
//
// 用户原话："一条竖线，上面有一个五边形小房子就像正方形下面的边与一个倒置的
// 等腰三角形的底边共用的形状，三角形的顶点正好与竖线相连……而竖线下面有个与
// 上面的小房子刚好对称的小房子，这个小房子将存放简谱。"
//
// 为什么把几何单独抽出来：Canvas 绘制层和 Text 叠加层（字写在房子里）必须用
// 同一套数字，否则字和框会对不上。这里只有纯数学，也方便单测。
// ============================================
package tuner.ui

// 借简谱八度点的上限（几何要按它排版）
import tuner.model.JIANPU_OCTAVE_MAX

// ============================================
// 【Geom】一次算好所有关键 y 坐标，画的时候直接用
// 约定：所有值都是像素（px），原点在波形轨画布的左上角
// ============================================
class CharGlyphGeom(
    val squareH: Float,     // 正方形的高（宽 = halfW × 2）
    val halfW: Float,       // 正方形半宽
    val triH: Float,        // 等腰三角形的高
    val sqTopY: Float,      // 上房子：正方形的上沿
    val sqBotY: Float,      // 上房子：正方形的下沿（= 三角形底边）
    val topApexY: Float,    // 上房子：三角形顶点（尖朝下）—— 竖线上端
    val botApexY: Float,    // 下房子：三角形顶点（尖朝上）—— 竖线下端
    val botSqTopY: Float,   // 下房子：正方形的上沿（= 三角形底边）
    val botSqBotY: Float,   // 下房子：正方形的下沿
) {
    // 竖线中点：画"时值横线"用它当基准（好看且不挡字形）
    val midY: Float get() = (topApexY + botApexY) / 2f

    // 整个字形的垂直中心（给"字写在房子里"定位用）
    val centerY: Float get() = (sqTopY + botSqBotY) / 2f

    // ============================================
    // 【简谱排版】下房子里 = 数字 + 高低八度点（简谱惯例：点在上 = 高八度，点在下 = 低八度）
    //
    //   ┌────┐  ← botSqTopY
    //   │ ·  │  ← 高点（octave > 0）：从正方形上沿往下排
    //   │ 6  │  ← 数字区（居中）
    //   │ ·  │  ← 低点（octave < 0）：从正方形下沿往上排
    //   └────┘  ← botSqBotY
    //
    // 为什么几何放在这里：点是在 Canvas 绘制层画的，数字是在 Text 叠加层画的，
    // 两边必须用同一套数字才不会错位（和上房子的字同理）。
    // ============================================
    private val dotRowH: Float get() = squareH * 0.17f          // 一行点占的高度
    val jianpuDotR: Float get() = (squareH * 0.085f).coerceAtLeast(1.2f)   // 点的半径

    // 八度点要画哪几个 y（不给点就返回空列表）
    fun jianpuDotYs(octave: Int): List<Float> {
        val n = octave.coerceIn(-JIANPU_OCTAVE_MAX, JIANPU_OCTAVE_MAX).let { if (it < 0) -it else it }
        if (n == 0) return emptyList()   // 没有点：返回空表（调用方不用特判）
        return (0 until n).map { i ->
            if (octave > 0) botSqTopY + dotRowH * (i + 0.5f)   // 高八度：从上沿往下排
            else botSqBotY - dotRowH * (i + 0.5f)              // 低八度：从下沿往上排
        }
    }

    // 数字能用的竖直区间（要让开点占掉的那几行）
    fun jianpuDigitTopY(octave: Int): Float {
        val n = octave.coerceIn(0, JIANPU_OCTAVE_MAX)          // 只有正数点在上面
        return botSqTopY + dotRowH * n
    }

    fun jianpuDigitBottomY(octave: Int): Float {
        val n = (-octave).coerceIn(0, JIANPU_OCTAVE_MAX)       // 只有负数点在下面
        return botSqBotY - dotRowH * n
    }
}

// ============================================
// 【CharGlyph】几何计算入口
// 比例都从"车道高度"推出来，所以窗口变大变小、轨道高度变化都不会走形
// ============================================
object CharGlyph {

    // 区域太矮时的兜底高度（保证房子和竖线都还画得出来）
    private const val GLYPH_MIN_H = 60f

    // 正方形半宽 / 高：比 0.5 略宽一点，跟手稿里"方方正正但不瘦长"的比例一致
    private const val HALF_W_RATIO = 0.62f

    // ============================================
    // 【of】给定字帧覆盖区域的上下沿（像素），算出整套几何
    // areaTop/areaBottom = 波形轨里"字帧要覆盖的那块"（现在是整条波形区）
    // 关键：房子是【固定尺寸】的（不随轨道高度无限放大），竖线则【拉满】，
    //       这样竖线才能真正像切割线一样贯穿整条波形。
    // ============================================
    fun of(areaTop: Float, areaBottom: Float): CharGlyphGeom {
        val areaH = (areaBottom - areaTop).coerceAtLeast(GLYPH_MIN_H)

        // 正方形/三角形的尺寸：按区域高度的 10% 取，并夹在 [14, 24] 像素
        // （太高会让房子占满整条轨道、太低看不清里面的字）
        val squareH = (areaH * 0.10f).coerceIn(14f, 24f)
        val triH = squareH * 0.5f
        val halfW = squareH * HALF_W_RATIO

        // 上房子贴着区域顶、下房子贴着区域底；中间的竖线把剩下的长度全吃掉
        val sqTopY = areaTop
        val sqBotY = sqTopY + squareH
        val topApexY = sqBotY + triH                 // 上房子的尖（朝下）—— 竖线上端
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

    // ============================================
    // 【hitHalfWidth】鼠标判定用的半宽：字形本身 + 一点余量
    // 字帧很窄（比如 10ms）时，光按"起点到终点"判定会点不到，
    // 这里保证至少有这么宽的可点区域
    // ============================================
    fun hitHalfWidth(laneTop: Float, laneBot: Float): Float =
        of(laneTop, laneBot).halfW + 4f
}
