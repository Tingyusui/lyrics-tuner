// ============================================
// 【PitchKeyframeTrack.kt】升降调关键帧轨（手稿右下面板）
// 阶梯曲线：每个关键帧管一段时间的半音数；左键加/选，竖拖改值，右键删
// ============================================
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

// ============================================
// 【PitchKeyframeTrack】变调关键帧轨
// y 轴 = 半音数（±12）；拖动关键帧上下改半音；曲线 = 阶梯（分段常值）
// ============================================
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PitchKeyframeTrack(state: TunerState, modifier: Modifier = Modifier) {   // 升降调关键帧轨：阶梯曲线 + 关键帧方块
    val timeline = state.timeline   // 共用时间轴
    // 【误删防护】右键删除要过"干净点击"判定（滚动/缩放期间与刚结束时的右键不算，见 CleanClickGuard）
    val clickGuard = remember { CleanClickGuard() }
    val audio = state.audio   // 音频（总帧数/采样率）

    // 【画布尺寸】像素
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }   // 画布尺寸

    // 【拖动状态】null = 没在拖；-1 = 没选中；其他 = 拖的关键帧下标
    var dragIndex by remember { mutableStateOf(-1) }   // 正在拖哪个关键帧（-1 = 没有）

    // 【为什么要用 key 包住绘制层】视窗（Timeline 左边缘 + 每像素帧数）或工程版本号
    // （editRevision，任何一次编辑都会 +1）一变，这段子树整体重建 → 绘制修饰符是新的 → 必然重画。
    // 第一道保险是"工程数据本身可观察"（见 Project.kt）；这里是第二道（组合期 key 不挑版本）。
    // 【手势层为什么单独一层 Box】拖关键帧改半音时 editRevision 会变 → key 变化 →
    // 子树重建；手势若挂在被重建的子树上会被取消，所以挂在身份稳定的外层 Box 上。
    Box(   // 手势层 + 底色（身份稳定，不参与重建）
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight()               // 高度交给父级的 weight（写死会留死区）
            // 裁剪：Compose 的 Canvas 默认【不裁剪】，播放线/字帧字形跑到边界外时
            // 会直接盖到隔壁的左栏（歌词面板）上 —— 用户实测报障过。
            .clipToBounds()
            .background(Palette.laneBg)
            .onSizeChanged { canvasSize = it }   // 记下像素尺寸（点击换算用）
            // 【滚轮】与其他轨道共用 Timeline
            .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent   // 没有滚动点就退出
                // 【误删防护】滚动/缩放会作废"候选的右键删除"（同波形区，见 CleanClickGuard）
                clickGuard.onScroll(System.currentTimeMillis())
                val width = canvasSize.width.coerceAtLeast(1).toFloat()
                if (Shortcuts.isPrimary(event.keyboardModifiers.isMetaPressed, event.keyboardModifiers.isCtrlPressed)) {
                    // 主修饰键+滚轮 = 缩放（锚在鼠标处），和波形/卷帘共用同一个 Timeline
                    // （主修饰键 = macOS 的 ⌘ / Win-Linux 的 Ctrl）
                    timeline.zoomAt(change.position.x, if (change.scrollDelta.y < 0) 1.2 else 1 / 1.2, width)
                } else {
                    // 普通滚轮 = 平移
                    timeline.panBy(change.scrollDelta.y * width * 0.1f, width)
                }
                change.consume()       // 消费掉事件（别传给外层）
            }
            // 【点击】左键空白 = 加关键帧；点方块 = 选中
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    val frame = timeline.frameAt(offset.x, width)   // 点在第几帧
                    val idx = hitKeyframe(state, timeline, offset.x, width)   // 点在哪个方块上
                    if (idx >= 0) {
                        state.selectKeyframe(idx)           // 点中方块 = 选中
                    } else {
                        state.addKeyframeAt(frame)          // 空白 = 加关键帧
                    }
                }
            }
            // 【右键删除关键帧】同样不"按下就删"：等抬起时确认一次"干净的点击"
            // （理由见 CleanClickGuard 的文件头：用户报障"缩放竟然能意外删除字帧"）
            .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent   // 没有按下点就退出
                clickGuard.onPress(change.position.x, change.position.y, secondary = event.buttons.isSecondaryPressed)
            }
            .onPointerEvent(PointerEventType.Release, PointerEventPass.Initial) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent   // 没有抬起点就退出
                if (clickGuard.onRelease(System.currentTimeMillis(), change.position.x, change.position.y)) {
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    val idx = hitKeyframe(state, timeline, change.position.x, width)   // 点到哪个方块了
                    if (idx >= 0) {
                        state.selectKeyframe(idx)          // 先选中
                        state.deleteSelectedKeyframe()     // 再删（复用删除逻辑）
                    }
                }
            }
            // 【拖动】竖直拖 = 改半音（拖多远改多少：一整条高 = ±12）
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { offset ->
                        val width = canvasSize.width.coerceAtLeast(1).toFloat()
                        val idx = hitKeyframe(state, timeline, offset.x, width)   // 按住哪个方块了
                        dragIndex = idx                        // 记住（onDrag 里要用）
                        if (idx >= 0) state.selectKeyframe(idx)   // 顺带选中
                    },
                    onDrag = { change, dragAmount ->
                        val h = canvasSize.height.coerceAtLeast(1).toFloat()
                        if (dragIndex >= 0) {                  // 确实按住了一个方块
                            // 每拖 1/24 高度 = 1 半音（24 = ±12 全程）
                            val delta = (-dragAmount.y / h * 24f).roundToInt()
                            if (delta != 0) state.changeKeyframe(delta)
                        }
                    },
                    onDragEnd = { dragIndex = -1 }
                )
            }
            // 【手势层到此结束】下面才是绘制层（绘制层被 key 包着，可以随时重建）
    ) {
    key(timeline.startFrame, timeline.framesPerPixel, state.editRevision) {
    Canvas(   // 画布（只负责画，不接手势）
        modifier = Modifier
            .fillMaxSize()   // 铺满手势层
            // ============================================
            // 【绘制层】阶梯曲线 + 关键帧方块 + 播放线
            // ============================================
            .drawWithCache {
                onDrawBehind {
                    val w = size.width
                    val h = size.height
                    val widthF = w.toFloat()

                    // 【y 轴换算】半音 → y：0 半音 = 中线，+12 = 顶部，-12 = 底部
                    fun yOfSemitone(semi: Int): Float = h / 2f * (1f - semi / 12f)

                    // ①【参考线】0 半音中线 + ±6/±12 刻度
                    drawLine(Palette.waveCenter, Offset(0f, yOfSemitone(0)), Offset(w, yOfSemitone(0)), 1f)
                    for (semi in listOf(6, -6, 12, -12)) {
                        drawLine(Palette.laneGrid, Offset(0f, yOfSemitone(semi)), Offset(w, yOfSemitone(semi)), 1f)
                    }

                    // ②【阶梯曲线】从左边缘到右边缘，按关键帧分段画水平线 + 跳变竖线
                    val total = audio?.frames ?: 0L
                    if (total > 0) {
                        val f0 = timeline.startFrame
                        val f1 = timeline.endFrame(widthF)
                        // 当前段值 = 视窗左边缘处的变调
                        var current = effectiveTransposeAt(state.project.keyframes, f0)
                        var x = 0f
                        for (kf in state.project.keyframes) {
                            val kx = timeline.xOf(kf.frame, widthF)
                            if (kx < 0) { current = kf.semitone; continue }   // 关键帧在视野左侧
                            if (kx > w) break                                  // 关键帧在视野右侧
                            // 画当前段的水平线（从上一段结束到这个关键帧）
                            val y = yOfSemitone(current)
                            drawLine(Palette.keyframeLine, Offset(x, y), Offset(kx, y), 2f)
                            // 跳变竖线
                            drawLine(Palette.keyframeLine, Offset(kx, y), Offset(kx, yOfSemitone(kf.semitone)), 2f)
                            x = kx
                            current = kf.semitone
                        }
                        // 最后一段画到右边缘
                        drawLine(Palette.keyframeLine, Offset(x, yOfSemitone(current)), Offset(w, yOfSemitone(current)), 2f)
                    }

                    // ③【关键帧方块】每个关键帧画一个小方块（选中亮色）
                    for ((i, kf) in state.project.keyframes.withIndex()) {
                        val kx = timeline.xOf(kf.frame, widthF)   // 这个关键帧画在哪个像素
                        if (kx < -8 || kx > w + 8) continue       // 不在视野内（留 8px 余量）跳过
                        val ky = yOfSemitone(kf.semitone)         // 半音数 → 画在哪个高度
                        // 选中的画亮黄，没选中画淡紫
                        val color = if (i == state.project.selectedKeyframe) Palette.noteSelected else Palette.keyframeNode
                        drawRect(
                            color,
                            topLeft = Offset(kx - 4f, ky - 4f),   // 以 (kx,ky) 为中心画 8px 方块
                            size = Size(8f, 8f)
                        )
                    }

                    // ④【播放线】
                    val px = timeline.xOf(state.position, widthF)
                    drawLine(Palette.playhead, Offset(px, 0f), Offset(px, h), 2f)
                }
            }
    ) {
        // 【空绘制】真正的绘制都在上面 drawWithCache 的 onDrawBehind 里
    }
    }   // ← key(视窗, 工程版本号) 结束
    }   // ← 手势层 Box 结束
}

// 【hitKeyframe】点击 x 落在哪个关键帧方块上（±8px）；没点到 = -1
private fun hitKeyframe(state: TunerState, timeline: Timeline, x: Float, width: Float): Int {   // x 落在哪个关键帧方块上（±8px）
    for ((i, kf) in state.project.keyframes.withIndex()) {
        val kx = timeline.xOf(kf.frame, width)   // 这个关键帧的 x
        if (abs(x - kx) <= 8f) return i   // 在 ±8px 内 = 命中
    }
    return -1   // 没点到
}
