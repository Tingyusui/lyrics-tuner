// 字帧的文字标签（叠加层）与点击命中判定 —— 从 WaveformView 拆出来：这两件事不碰波形采样、不碰播放线。
package tuner.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
// 绘制层给的是像素，Modifier.offset/size 要的是 dp，必须走 LocalDensity 换算 ——
// 直接把 px 当 dp 用只在 1 倍缩放的屏幕上凑巧对（系统缩放 125%/150% 后文字会一行行往下漂）
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import love.yinlin.compose.ui.text.Text
import tuner.Constants
import tuner.app.TunerState
import tuner.model.Timeline
import tuner.model.TunerProject
import tuner.model.jianpuLabel

/** 字帧上的字符标签：位置 = 字帧起点 x，只画视野内的已放置字帧 */
@Composable
internal fun CharLabels(
    state: TunerState,
    timeline: Timeline,
    canvasWidth: Float,
    canvasHeight: Float,
) {
    val project = state.project
    val density = LocalDensity.current
    // 几何必须和绘制层完全一致（覆盖整条波形区），否则字落在框外
    val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
    val g = CharGlyph.of(rulerPx + 2f, canvasHeight - 2f)
    val fontPx = g.squareH * 0.62f
    val fontSizeSp = with(density) { fontPx.toSp() }
    val jianpuFontSp = with(density) { (g.squareH * 0.68f).toSp() }

    Box(Modifier.fillMaxSize()) {
        // 空态下时间轴长度为零，点哪里都会被夹成第 0 帧 —— 先让用户看出要去打开音频
        if (state.audio == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = if (state.isLoading) "音频解码中…" else "先点左上「打开音频」（FLAC/WAV），再在这里打轴",
                    color = Palette.iconFg.copy(alpha = 0.55f),
                    fontSize = Font.body,
                    maxLines = 1,
                )
            }
        }
        for ((i, ch) in project.chars.withIndex()) {
            if (!ch.isPlaced) continue
            val x = timeline.xOf(ch.startFrame, canvasWidth)
            if (x < -40f || x > canvasWidth + 40f) continue
            val leftDp = with(density) { (x - g.halfW).toDp() }
            val topDp = with(density) { g.sqTopY.toDp() }
            val boxWDp = with(density) { (g.halfW * 2f).toDp() }
            val boxHDp = with(density) { g.squareH.toDp() }
            val selected = i == project.selectedChar
            Box(   // 标签容器正好盖在上房子的正方形上
                Modifier
                    .offset(x = leftDp, y = topDp)
                    .size(width = boxWDp, height = boxHDp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = project.lyricTextAt(i),   // 按下标实时取，字帧本身不存文字
                    color = if (selected) Palette.charSelected else Palette.iconFg,
                    fontSize = fontSizeSp,
                    maxLines = 1,
                )
            }
            // 八度点可能先于数字被 ↑/↓ 定好，这时房子不算"空"：数字位置也要算出来，别和点打架
            val jianpu = jianpuLabel(ch.jianpu)
            val hasOctaveDots = ch.jianpuOctave != 0
            if (jianpu.isNotEmpty() || hasOctaveDots) {
                val digitTopDp = with(density) { g.jianpuDigitTopY(ch.jianpuOctave).toDp() }
                val digitBotDp = with(density) { g.jianpuDigitBottomY(ch.jianpuOctave).toDp() }
                val digitHDp = digitBotDp - digitTopDp   // 数字可用区高度
                val numFontSp = if (hasOctaveDots) with(density) { (g.squareH * 0.5f).toSp() } else jianpuFontSp
                Box(
                    Modifier
                        .offset(x = leftDp, y = digitTopDp)
                        .size(width = boxWDp, height = digitHDp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = jianpu,                                        // 1..7 或 0（还没填就是空串）
                        color = if (selected) Palette.charSelected else Palette.iconFg,
                        fontSize = numFontSp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * 点击 x 落在哪个字帧框上；没点到 = -1。
 *
 * wide 是两种口径，对应两种意图：单击严格（只认竖线附近的字形区，时值中部算空白 → 走"单击空白 = 定位"），
 * 拖动/右键宽松（连时值范围一起算，长字帧中部也能拖、身上任何位置都能右键删）。
 * 单击必须收窄：导入 QRC 后字帧首尾相接铺满整首，老口径点哪儿都"点在字帧上"，定位彻底失效。
 */
internal fun hitChar(
    project: TunerProject,
    timeline: Timeline,
    x: Float,
    width: Float,
    glyphHalfW: Float,
    wide: Boolean = true,      // true = 连时值范围一起算（拖动/右键）；false = 只认字形区（单击）
): Int {
    if (project.chars.isEmpty()) return -1

    var bestIdx = -1
    var bestDist = Float.MAX_VALUE
    for ((i, ch) in project.chars.withIndex()) {
        if (!ch.isPlaced) continue
        val d = kotlin.math.abs(x - timeline.xOf(ch.startFrame, width))
        if (d < bestDist) { bestDist = d; bestIdx = i }
    }
    if (bestIdx < 0) return -1

    if (wide) {
        // 取"命中区包含 x、且字形最近"的那一个：字帧首尾相接时会同时落进多个命中区，
        // 返回第一个会把目标错认成左邻居（右键删错帧 / 拖错帧）。
        var hit = -1
        var bestD = Float.MAX_VALUE
        for ((i, ch) in project.chars.withIndex()) {
            if (!ch.isPlaced) continue
            val x0 = timeline.xOf(ch.startFrame, width)
            val x1 = timeline.xOf(ch.endFrame, width)
            val hitL = minOf(x0 - glyphHalfW, x0 - 2f)
            val hitR = maxOf(x0 + glyphHalfW, x1)
            if (x < hitL || x > hitR) continue
            val d = kotlin.math.abs(x - x0)
            if (d < bestD) { bestD = d; hit = i }
        }
        return hit
    }

    // 严格口径：命中半宽 = min(字形半宽, 与邻居竖线间距的 30%)。固定用 ±19px 时字帧一密命中区就互相重叠；
    // 取 50% 则相邻命中区正好在正中相接、依然没空隙 —— 30% 才能让两个房子之间稳稳留出空白。
    val ch = project.chars[bestIdx]
    val x0 = timeline.xOf(ch.startFrame, width)
    var limit = glyphHalfW
    project.chars.getOrNull(bestIdx - 1)?.takeIf { it.isPlaced }?.let {
        limit = minOf(limit, (x0 - timeline.xOf(it.startFrame, width)) * 0.3f)
    }
    project.chars.getOrNull(bestIdx + 1)?.takeIf { it.isPlaced }?.let {
        limit = minOf(limit, (timeline.xOf(it.startFrame, width) - x0) * 0.3f)
    }
    return if (bestDist <= limit.coerceAtLeast(0.5f)) bestIdx else -1
}
