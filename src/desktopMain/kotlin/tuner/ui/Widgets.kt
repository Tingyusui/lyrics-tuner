// 小组件：传输图标（Canvas 画的几何图形，不用字体符号 —— 省得缺字形出豆腐块）+ 悬停注释。
package tuner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import tuner.app.TunerState
import tuner.model.Timeline

/** 每 10 秒一条竖线：波形轨与钢琴窗共用（各写一份时改一处必漏另一处）。yTop/yBot = 竖线上下端。 */
fun DrawScope.drawTimeGrid(
    timeline: Timeline,
    sampleRate: Int,
    width: Float,
    yTop: Float,
    yBot: Float,
    color: Color,
) {
    val step = sampleRate.toLong() * 10
    val f0 = timeline.startFrame
    val f1 = timeline.endFrame(width)
    var f = (f0 / step) * step                      // 视窗左边往前第一个整格
    while (f <= f1) {
        if (f >= f0) {
            val x = timeline.xOf(f, width)
            drawLine(color, Offset(x, yTop), Offset(x, yBot), 1f)
        }
        f += step
    }
}

/**
 * 鼠标悬停时把注释交给状态栏左下角（移开即清空）。
 * 界面上的图标按钮只留图形，含义靠这里补 —— 悬停注释不占布局，所以不会把界面撑胖。
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.hoverHint(state: TunerState, text: String): Modifier = this
    .onPointerEvent(PointerEventType.Enter) { state.hoverHint = text }
    .onPointerEvent(PointerEventType.Exit) { state.hoverHint = null }

/** 传输图标：shape = play / pause / prev / next */
@Composable
fun TransportIcon(shape: String, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        when (shape) {
            "play" -> {   // ▶
                val p = Path().apply {
                    moveTo(w * 0.2f, h * 0.15f)
                    lineTo(w * 0.85f, h * 0.5f)
                    lineTo(w * 0.2f, h * 0.85f)
                    close()
                }
                drawPath(p, Palette.playhead)
            }
            "pause" -> {   // ‖
                drawRect(Palette.iconFg, topLeft = Offset(w * 0.2f, h * 0.15f), size = Size(w * 0.22f, h * 0.7f))
                drawRect(Palette.iconFg, topLeft = Offset(w * 0.58f, h * 0.15f), size = Size(w * 0.22f, h * 0.7f))
            }
            "prev" -> {   // ◁|
                val p = Path().apply {
                    moveTo(w * 0.7f, h * 0.2f)
                    lineTo(w * 0.25f, h * 0.5f)
                    lineTo(w * 0.7f, h * 0.8f)
                    close()
                }
                drawPath(p, Palette.iconFg)
                drawRect(Palette.iconFg, topLeft = Offset(w * 0.78f, h * 0.2f), size = Size(w * 0.1f, h * 0.6f))
            }
            "next" -> {   // |▷
                val p = Path().apply {
                    moveTo(w * 0.3f, h * 0.2f)
                    lineTo(w * 0.75f, h * 0.5f)
                    lineTo(w * 0.3f, h * 0.8f)
                    close()
                }
                drawPath(p, Palette.iconFg)
                drawRect(Palette.iconFg, topLeft = Offset(w * 0.12f, h * 0.2f), size = Size(w * 0.1f, h * 0.6f))
            }
        }
    }
}
