// 升降调关键帧轨：阶梯曲线（每个关键帧管一段时间的半音数）+ 关键帧方块。
// 左键空白加/点方块选，竖拖改值，右键删（同样要过 CleanClickGuard 的"干净点击"判定）。
package tuner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.ExperimentalComposeUiApi
import kotlin.math.abs
import kotlin.math.roundToInt
import tuner.Constants
import tuner.app.Shortcuts
import tuner.app.TunerState
import tuner.model.Timeline
import tuner.model.effectiveTransposeAt

/** y 轴 = 半音数（±12），曲线按关键帧分段成阶梯 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PitchKeyframeTrack(state: TunerState, modifier: Modifier = Modifier) {
    val timeline = state.timeline
    val clickGuard = remember { CleanClickGuard() }
    val audio = state.audio

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    var dragIndex by remember { mutableStateOf(-1) }
    // 本次拖动是否已压过历史：整个手势只记一步，且等"真的改了半音"才记（按下但没动 = 白占一格撤销）
    var dragRecorded by remember { mutableStateOf(false) }

    // key 包住绘制层（组合期 key 不挑 Compose 版本）；手势层单独一层身份稳定的 Box ——
    // 拖关键帧会改 editRevision，挂在被重建子树上的 pointerInput 会被取消。
    Box(
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight()               // 高度交给父级的 weight（写死会留死区）
            // Compose 的 Canvas 默认不裁剪，播放线/字形跑到边界外会盖到隔壁左栏（歌词面板）上
            .clipToBounds()
            .background(Palette.laneBg)
            .onSizeChanged { canvasSize = it }
            .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                clickGuard.onScroll(System.currentTimeMillis())
                val width = canvasSize.width.coerceAtLeast(1).toFloat()
                if (Shortcuts.isPrimary(event.keyboardModifiers.isMetaPressed, event.keyboardModifiers.isCtrlPressed)) {
                    // 主修饰键+滚轮 = 缩放（锚在鼠标处），和波形/卷帘共用同一个 Timeline
                    timeline.zoomAt(change.position.x, if (change.scrollDelta.y < 0) 1.2 else 1 / 1.2, width)
                } else {
                    timeline.panBy(change.scrollDelta.y * width * 0.1f, width)
                }
                change.consume()       // 别传给外层
            }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    val frame = timeline.frameAt(offset.x, width)
                    val idx = hitKeyframe(state, timeline, offset.x, width)
                    if (idx >= 0) {
                        state.selectKeyframe(idx)
                    } else {
                        state.addKeyframeAt(frame)
                    }
                }
            }
            // 右键不"按下就删"：等抬起时确认一次"干净的点击"（防缩放收尾的误触，见 CleanClickGuard）
            .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                clickGuard.onPress(change.position.x, change.position.y, secondary = event.buttons.isSecondaryPressed)
            }
            .onPointerEvent(PointerEventType.Release, PointerEventPass.Initial) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                if (clickGuard.onRelease(System.currentTimeMillis(), change.position.x, change.position.y)) {
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    val idx = hitKeyframe(state, timeline, change.position.x, width)
                    if (idx >= 0) {
                        state.selectKeyframe(idx)
                        state.deleteSelectedKeyframe()
                    }
                }
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { offset ->
                        val width = canvasSize.width.coerceAtLeast(1).toFloat()
                        val idx = hitKeyframe(state, timeline, offset.x, width)
                        dragIndex = idx
                        dragRecorded = false
                        if (idx >= 0) state.selectKeyframe(idx)
                    },
                    onDrag = { change, dragAmount ->
                        val h = canvasSize.height.coerceAtLeast(1).toFloat()
                        if (dragIndex >= 0) {
                            // 每拖 1/24 高度 = 1 半音（24 = ±12 全程）
                            val delta = (-dragAmount.y / h * 24f).roundToInt()
                            if (delta != 0) {
                                if (!dragRecorded) {           // 第一次真改才压历史，快照 = 改动前的状态
                                    state.beginKeyframeDrag()
                                    dragRecorded = true
                                }
                                state.adjustSelectedKeyframe(delta)
                            }
                        }
                    },
                    onDragEnd = { dragIndex = -1; dragRecorded = false }
                )
            }
    ) {
    key(timeline.startFrame, timeline.framesPerPixel, state.editRevision) {
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .drawWithCache {
                onDrawBehind {
                    val w = size.width
                    val h = size.height

                    // 0 半音 = 中线，+12 = 顶部、-12 = 底部
                    fun yOfSemitone(semi: Int): Float = h / 2f * (1f - semi / 12f)

                    drawLine(Palette.waveCenter, Offset(0f, yOfSemitone(0)), Offset(w, yOfSemitone(0)), 1f)
                    for (semi in listOf(6, -6, 12, -12)) {
                        drawLine(Palette.laneGrid, Offset(0f, yOfSemitone(semi)), Offset(w, yOfSemitone(semi)), 1f)
                    }

                    val total = audio?.frames ?: 0L
                    if (total > 0) {
                        val f0 = timeline.startFrame
                        val f1 = timeline.endFrame(w)
                        var current = effectiveTransposeAt(state.project.keyframes, f0)   // 视窗左边缘处的变调
                        var x = 0f
                        for (kf in state.project.keyframes) {
                            val kx = timeline.xOf(kf.frame, w)
                            if (kx < 0) { current = kf.semitone; continue }   // 在视野左侧
                            if (kx > w) break                                  // 在视野右侧
                            val y = yOfSemitone(current)
                            drawLine(Palette.keyframeLine, Offset(x, y), Offset(kx, y), 2f)
                            drawLine(Palette.keyframeLine, Offset(kx, y), Offset(kx, yOfSemitone(kf.semitone)), 2f)   // 跳变
                            x = kx
                            current = kf.semitone
                        }
                        drawLine(Palette.keyframeLine, Offset(x, yOfSemitone(current)), Offset(w, yOfSemitone(current)), 2f)
                    }

                    for ((i, kf) in state.project.keyframes.withIndex()) {
                        val kx = timeline.xOf(kf.frame, w)
                        if (kx < -8 || kx > w + 8) continue       // 不在视野内（留 8px 余量）
                        val ky = yOfSemitone(kf.semitone)
                        val color = if (i == state.project.selectedKeyframe) Palette.noteSelected else Palette.keyframeNode
                        drawRect(
                            color,
                            topLeft = Offset(kx - 4f, ky - 4f),   // 以 (kx,ky) 为中心画 8px 方块
                            size = Size(8f, 8f)
                        )
                    }

                    val px = timeline.xOf(state.position, w)
                    drawLine(Palette.playhead, Offset(px, 0f), Offset(px, h), 2f)
                }
            }
    ) {
    }
    }   // ← key(视窗, 工程版本号) 结束
    }   // ← 手势层 Box 结束
}

/** 点击 x 落在哪个关键帧方块上（±8px）；没点到 = -1 */
private fun hitKeyframe(state: TunerState, timeline: Timeline, x: Float, width: Float): Int {
    for ((i, kf) in state.project.keyframes.withIndex()) {
        val kx = timeline.xOf(kf.frame, width)
        if (abs(x - kx) <= 8f) return i
    }
    return -1
}
