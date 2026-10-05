// 小组件：传输图标（Canvas 画的几何图形，不用字体符号 —— 省得缺字形出豆腐块）+ 悬停注释。
package tuner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import tuner.app.TunerState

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
