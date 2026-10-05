// 整幅预览：全曲压成一条，中间的亮框 = 主视窗的取景；拖框/点击 = 平移主视窗。
package tuner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import tuner.Constants
import tuner.app.TunerState
import tuner.model.Timeline

/** 整幅预览：高度由父 Column 的 weight 分配（写死 .height 会被压成固定高度，父级多分的高变成死区） */
@Composable
fun OverviewStrip(state: TunerState, modifier: Modifier = Modifier) {
    val peaks = state.peaks
    val timeline = state.timeline
    val audio = state.audio

    // 必须是 Compose 状态：普通 var 重组即重置，顶层 var 是全局单例会互相污染且改它不重绘
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    // key 包住绘制层：视窗或 editRevision 一变，子树重建 → 绘制修饰符是新的 → 必然重画。
    // 这是第二道保险（第一道是工程数据本身可观察）——"绘制期读状态会不会触发重绘"在不同 Compose 版本
    // 行为不一致（本工程踩过：暂停时滚轮平移视窗，值变了画面纹丝不动），组合期的 key 依赖登记不挑版本。
    // 手势层单独一层 Box：拖动时 key 变化会重建子树，挂在被重建子树上的手势会被取消。
    Box(
        modifier = modifier
            // Compose 的 Canvas 默认不裁剪，播放线/字形跑到边界外会盖到隔壁左栏（歌词面板）上
            .clipToBounds()
            .fillMaxWidth()
            .fillMaxHeight()
            .background(Palette.laneBg)
            .border(1.dp, Palette.laneBorder)
            .onSizeChanged { canvasSize = it }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val frame = (offset.x / size.width.toFloat() * (audio?.frames ?: 0L)).toLong()
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    timeline.setStart(frame - timeline.spanFrames(width) / 2, width)
                }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    val frame = (change.position.x / size.width.toFloat() * (audio?.frames ?: 0L)).toLong()
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    timeline.setStart(frame - timeline.spanFrames(width) / 2, width)
                }
            }
    ) {
    key(timeline.startFrame, timeline.framesPerPixel, state.editRevision) {
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            // drawWithCache：波形只随状态变化重算，不随播放线每帧重画
            .drawWithCache {
                onDrawBehind {
                    val w = size.width
                    val h = size.height
                    val total = audio?.frames ?: 0L
                    if (peaks != null && total > 0) {
                        val framesPerPx = total / w
                        for (x in 0 until w.toInt()) {
                            val f0 = (x * framesPerPx).toLong()
                            val f1 = ((x + 1) * framesPerPx).toLong().coerceAtMost(total)
                            val (mn, mx) = peaks.query(f0, f1)
                            // 采样值 ±32768 → 像素 y：中线在中间，min 往上、max 往下
                            val yTop = h / 2f * (1f + mn / 32768f)
                            val yBot = h / 2f * (1f + mx / 32768f)
                            drawLine(
                                Palette.waveDim,
                                Offset(x.toFloat(), yTop),
                                Offset(x.toFloat(), yBot.coerceAtLeast(yTop + 0.5f)),   // 至少 0.5px 才画得出
                                strokeWidth = 1f
                            )
                        }
                        drawLine(Palette.waveCenter, Offset(0f, h / 2f), Offset(w, h / 2f), 1f)
                    }
                    val widthPx = w
                    val span = timeline.spanFrames(widthPx)
                    val vx0 = timeline.startFrame.toFloat() / (total.coerceAtLeast(1)) * w
                    val vx1 = (timeline.startFrame + span).toFloat() / (total.coerceAtLeast(1)) * w
                    val vw = (vx1 - vx0).coerceAtLeast(2f)
                    // 整曲一屏时视口 = 整条，填色会把概览染成一片橙（实测像 bug），所以只在更窄时填
                    if (vw < w * 0.98f) {
                        drawRect(
                            Palette.playheadGlow,
                            topLeft = Offset(vx0, 0f),
                            size = Size(vw, h)
                        )
                    }
                    drawRect(
                        Palette.playhead,
                        topLeft = Offset(vx0, 0f),
                        size = Size(vw, h),
                        style = Stroke(width = 1f)
                    )
                    val px = state.position.toFloat() / (total.coerceAtLeast(1)) * w
                    drawLine(Palette.playhead, Offset(px, 0f), Offset(px, h), 2f)
                }
            }
    ) {
    }
    }   // ← key(视窗, 工程版本号) 结束
    }   // ← 手势层 Box 结束
}
