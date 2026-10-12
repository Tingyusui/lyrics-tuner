// 波形轨的全部鼠标手势：只管"鼠标事件 → 该干什么"，不碰 Canvas/布局/字号。只依赖 hitChar + state，不反向依赖 WaveformView。
//
// 硬规则（勿改语义）：单击 = 无条件定位播放条（点在字帧上顺带选中）；主修饰键+单击 = 只选中；Alt+单击空白 = 建字帧；
// 拖边缘 6px = 改边界、拖房子 = 整体移动、拖波形/标尺 = 擦洗；右键 = 删字帧；滚轮 = 平移，主修饰键+滚轮 = 缩放。
// mac 上主修饰键不能用 Control（Control+左键被系统翻成右键 = 删除字帧）。
package tuner.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import tuner.app.TunerState

// 横向位移小于这么多像素算手抖、不算拖动：真实鼠标按下会抖 1~3px 而 Compose 给鼠标的 slop 只有约 1px，
// 不设阈值则单击被当成拖动（tap 取消 = "点了没反应"）。5px 的死区（擦洗开头约 114ms）比单击落点漂移划算。
internal const val DRAG_JITTER_PX = 5f

/** 几何参数（画布宽/标尺高/字形半宽）由调用方按事件现场算好传进来 */
class WaveformGestures {

    var dragMode by mutableStateOf<String?>(null)   // "seek"/"move"/"start"/"end"
        private set
    var dragCharIndex by mutableStateOf(-1)
        private set

    // detectTapGestures 的回调里拿不到修饰键，所以按下时先记下来（Press 一定先到）
    var altDownAtPress by mutableStateOf(false)
        private set
    var primaryDownAtPress by mutableStateOf(false)
        private set

    var pressX by mutableStateOf(0f)
        private set
    var pressY by mutableStateOf(0f)
        private set

    // 这次拖动是否已经压过历史：改数据的拖动整个手势只记一步，且必须等"真的动了"才记
    // （onDragStart 只是按下，没过死区就松手 = 没改，压了就是白占一格撤销）
    private var dragRecorded = false

    private fun recordDragOnce(state: TunerState) {
        if (!dragRecorded) {
            state.beginCharDrag()
            dragRecorded = true
        }
    }

    fun onPress(alt: Boolean, primary: Boolean, x: Float, y: Float) {
        altDownAtPress = alt
        primaryDownAtPress = primary
        pressX = x
        pressY = y
    }

    // 单击与拖动共用这一份判定：手抖时单击会变成拖动（tap 取消、drag 接手），两条路径各写一份早晚漂移成两个行为。
    private fun altPressAction(
        state: TunerState,
        x: Float,
        y: Float,
        width: Float,
        rulerPx: Float,
        glyphHalfW: Float,
        yOnHouse: (Float) -> Boolean,
    ) {
        val timeline = state.timeline
        val hitIdx = if (y >= rulerPx && yOnHouse(y)) {
            hitChar(state.project, timeline, x, width, glyphHalfW, wide = false)
        } else -1
        when {
            hitIdx >= 0 && primaryDownAtPress -> state.selectChar(hitIdx)                       // 主修饰键+Alt：只选中
            hitIdx < 0 -> state.placeCharAt(timeline.frameAt(x, width))                       // Alt+空白：建字帧
            else -> {                                                                            // Alt+房子：同单击
                state.seek(timeline.frameAt(x, width))
                state.selectChar(hitIdx)
            }
        }
    }

    fun onTap(
        state: TunerState,
        offset: Offset,
        width: Float,
        rulerPx: Float,
        glyphHalfW: Float,
        yOnHouse: (Float) -> Boolean,
    ) {
        val timeline = state.timeline
        if (altDownAtPress) {
            altPressAction(state, offset.x, offset.y, width, rulerPx, glyphHalfW, yOnHouse)
            return
        }
        val frame = timeline.frameAt(offset.x, width)
        val hitIndex = if (offset.y >= rulerPx && yOnHouse(offset.y)) {
            hitChar(state.project, timeline, offset.x, width, glyphHalfW, wide = false)
        } else -1
        when {
            hitIndex >= 0 && primaryDownAtPress -> state.selectChar(hitIndex)   // 主修饰键+单击：只选中
            else -> {
                state.seek(frame)                                            // 无条件定位（点哪听哪）
                if (hitIndex >= 0) state.selectChar(hitIndex)                // 点在房子上则顺带选中
            }
        }
    }

    /** 右键：宽松判定（wide=true），在字帧身上任何位置都能删 */
    fun onRightPress(state: TunerState, x: Float, width: Float, glyphHalfW: Float) {
        val idx = hitChar(state.project, state.timeline, x, width, glyphHalfW, wide = true)
        if (idx >= 0) state.deleteChar(idx)
    }

    /** 拖动开始：按"点在哪"分流（标尺 → 擦洗；Alt → 共用判定；边缘 6px → 改边界；房子 → 整体移动；波形 → 擦洗） */
    fun onDragStart(
        state: TunerState,
        width: Float,
        rulerPx: Float,
        glyphHalfW: Float,
        yOnHouse: (Float) -> Boolean,
    ) {
        val timeline = state.timeline
        val project = state.project
        dragRecorded = false
        if (pressY < rulerPx) {
            dragMode = "seek"
            dragCharIndex = -1
            state.seek(timeline.frameAt(pressX, width))
        } else if (altDownAtPress) {
            altPressAction(state, pressX, pressY, width, rulerPx, glyphHalfW, yOnHouse)
            dragMode = null
            dragCharIndex = -1
        } else {
            // 用按下点判；wide=true 连时值范围一起算
            val idx = hitChar(project, timeline, pressX, width, glyphHalfW, wide = true)
            if (idx >= 0) {
                val ch = project.chars[idx]
                val edgePx = 6f
                val startX = timeline.xOf(ch.startFrame, width)
                val endX = timeline.xOf(ch.endFrame, width)
                val nearStart = abs(pressX - startX) <= edgePx
                val nearEnd = abs(pressX - endX) <= edgePx
                when {
                    nearStart -> {                            // 按住左边缘 = 拖起点
                        dragMode = "start"; dragCharIndex = idx; state.selectChar(idx)
                    }
                    nearEnd -> {                              // 按住右边缘 = 拖终点
                        dragMode = "end"; dragCharIndex = idx; state.selectChar(idx)
                    }
                    yOnHouse(pressY) -> {                     // 按住小房子 = 整体移动
                        dragMode = "move"; dragCharIndex = idx; state.selectChar(idx)
                    }
                    else -> {                                 // 中间波形 = 擦洗
                        dragMode = "seek"; dragCharIndex = -1
                        state.seek(timeline.frameAt(pressX, width))
                    }
                }
            } else {
                // 空白处拖动也必须立刻 seek：按下必抖 1~3px 会被判成拖动、tap 取消，这里是"点哪听哪"的兜底
                dragMode = "seek"
                dragCharIndex = -1
                state.seek(timeline.frameAt(pressX, width))
            }
        }
    }

    /** 横向没走够 DRAG_JITTER_PX 就当手抖不动数据；"seek" 没过阈值时一律 seek 到按下点，与干净单击落点完全一致 */
    fun onDrag(state: TunerState, x: Float, width: Float) {
        val timeline = state.timeline
        val frame = timeline.frameAt(x, width)
        val dxPx = abs(x - pressX)
        when (dragMode) {
            "seek" -> state.seek(
                if (dxPx < DRAG_JITTER_PX) timeline.frameAt(pressX, width) else frame
            )
            "move" -> if (dxPx >= DRAG_JITTER_PX) { recordDragOnce(state); state.moveChar(dragCharIndex, frame) }
            "start" -> if (dxPx >= DRAG_JITTER_PX) { recordDragOnce(state); state.resizeChar(dragCharIndex, "start", frame) }
            "end" -> if (dxPx >= DRAG_JITTER_PX) { recordDragOnce(state); state.resizeChar(dragCharIndex, "end", frame) }
        }
    }

    fun onDragEnd() {
        dragMode = null
        dragCharIndex = -1
    }
}
