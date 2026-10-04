// ============================================
// 【WaveformGestures.kt】波形轨的全部鼠标手势（独立文件，解耦）
//
// 【为什么单独拆出来】用户报障"单击选中/定位都做不了了，你到底改了什么，能不能解耦一点"。
// 以前手势逻辑和波形绘制挤在 WaveformView 一个文件里 650+ 行，任何一次改绘制/改布局
// 都可能不小心碰到手势。现在手势自成一体：
//   · 本文件只管"鼠标事件 → 该干什么"，不碰 Canvas、不碰布局、不碰字号；
//   · 绘制层改一百次，只要不显式改这里，手势行为一个字节都不变；
//   · 语义全部是纯函数调用（state 操作），可以脱离窗口直接单测。
//
// 【依赖方向】只依赖 ui 包里的 hitChar（CharFrameOverlay）+ app/model（state 自带），
// 不反向依赖 WaveformView —— 以后想把手势挪去别的轨（比如概览条）直接复用。
//
// 【手势规则（第二十三轮定的硬规则，勿改语义）】
//   · 单击            = 无条件定位播放条（点在字帧上则顺带选中）
//   · 主修饰键+单击   = 只选中，不动播放条（macOS = ⌘+单击，Win/Linux = Ctrl+单击；
//                        **mac 上不能用 Control** —— Control+左键会被系统翻成右键 = 删除字帧）
//   · Alt+单击空白    = 建字帧（并选中新建的那个）
//   · Alt+单击字帧    = 和单击一样（定位 + 选中）
//   · 拖边缘 6px      = 改边界；拖房子 = 整体移动；拖波形/标尺 = 擦洗播放条
//   · 右键            = 删除点到的字帧（宽松判定）
//   · 滚轮            = 平移；主修饰键+滚轮 = 缩放（锚在鼠标处）
// ============================================
package tuner.ui

// 借 Compose 状态（瞬态手势字段要可观察：它们驱动界面"正在拖动"的反馈）
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// 借几何（tap 回调的落点）
import androidx.compose.ui.geometry.Offset

// 借数学绝对值
import kotlin.math.abs

// 借状态与模型
import tuner.app.TunerState

// ============================================
// 【抖动过滤阈值】横向位移小于这么多像素 = "手抖"，不算拖动。
//
// 【为什么必须有】真实鼠标按下去手会抖 1~3 像素，而 Compose 给鼠标的拖动阈值（slop）只有约 1px。
// 不设阈值的话：① 单击会被当成拖动 → tap 被取消（就是"点了没反应"那个 bug 的一半原因）；
//              ② 点一下字帧就会把它悄悄挪走 1~3px（1px ≈ 23ms，打轴时听得出来）。
//
// 【为什么取 5px】两类动作要分得开：
//   · 单击时的手抖：实测 0~3px（抖到 4px 的也有，但少见）
//   · 人"想拖"的时候：一定会移动十几像素以上（没人用 3px 的拖动去调时间轴）
// 取 5px 的代价是"擦洗"开头有 5px 死区（约 114ms），但擦洗本来就看画面找位置，不吃这点精度；
// 而"单击落点必须精确"是打轴的刚需 —— 宁可死区大一点，也不能让单击漂。
// ============================================
internal const val DRAG_JITTER_PX = 5f

// ============================================
// 【WaveformGestures】波形轨手势的"状态 + 语义"容器
// 用法：composable 里 `remember { WaveformGestures() }`，然后把指针事件转发给
// 对应的方法。所有几何参数（画布宽/标尺高/字形半宽/房子带判定）由调用方按事件
// 现场算好传进来 —— 手势本身不知道也不关心画布长什么样。
// ============================================
class WaveformGestures {

    // ---------- 瞬态手势状态（null = 没在拖；"seek"/"move"/"start"/"end" = 拖的类型） ----------
    var dragMode by mutableStateOf<String?>(null)   // 拖动模式：null=没拖、"seek"/"move"/"start"/"end"
        private set
    var dragCharIndex by mutableStateOf(-1)   // 正在拖哪个字帧（-1 = 没有）
        private set

    // 【Alt/主修饰键 状态】按下左键时的修饰键（主修饰键 = macOS 的 ⌘ / Win-Linux 的 Ctrl）。
    // detectTapGestures 的回调里拿不到修饰键，
    // 所以 Press 事件里先记下来，tap / drag 回调里用（Press 一定先到，记得准）。
    var altDownAtPress by mutableStateOf(false)
        private set
    var primaryDownAtPress by mutableStateOf(false)
        private set

    // 【按下时的坐标】落点要用"按下那一点"而不是"越过拖动阈值那一点"：
    // 后者已经偏了 1~3px（≈23~68ms），定位就不准了。
    var pressX by mutableStateOf(0f)
        private set
    var pressY by mutableStateOf(0f)
        private set

    // ============================================
    // 【onPress】按下事件记录（onPointerEvent(Press) 里调）
    // ============================================
    fun onPress(alt: Boolean, primary: Boolean, x: Float, y: Float) {
        altDownAtPress = alt
        primaryDownAtPress = primary
        pressX = x
        pressY = y
    }

    // ============================================
    // 【altClickAction】"Alt+按下"的语义核心 ★ 单击与拖动共用的唯一判定
    //
    // 为什么要单独抽成一段共用代码：手抖时单击会变成拖动（tap 被取消、drag 接手），
    // 如果两条路径各写一份判定，早晚会漂移成两个行为（用户报障"点了没反应"的根源之一）。
    // 现在无论走哪条路径，Alt+按下的结果都完全一样：
    //   · 点在房子上（wide=false 命中）→ 和普通单击一样：定位 + 顺带选中（按住主修饰键时只选中）
    //   · 点在空白/波形区        → 建字帧
    // ============================================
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
        // 【和 tap 同口径】wide=false：只认竖线附近的字形区（点房子才算点中字帧）
        val hitIdx = if (y >= rulerPx && yOnHouse(y)) {
            hitChar(state.project, timeline, x, width, glyphHalfW, wide = false)
        } else -1
        when {
            hitIdx >= 0 && primaryDownAtPress -> state.selectChar(hitIdx)                       // 主修饰键+Alt：只选中
            hitIdx < 0 -> state.placeCharAt(timeline.frameAt(x, width))                       // Alt+空白：建字帧
            else -> {                                                                            // Alt+房子：和单击一样
                state.seek(timeline.frameAt(x, width))
                state.selectChar(hitIdx)
            }
        }
    }

    // ============================================
    // 【onTap】单击（detectTapGestures 的 onTap 里调）
    // 第二十三轮硬规则：单击 = 无条件定位播放条；点在字帧上顺带选中；
    // 主修饰键+单击 = 只选中；Alt+单击 = 上面的 altPressAction。
    // ============================================
    fun onTap(
        state: TunerState,
        offset: Offset,
        width: Float,
        rulerPx: Float,
        glyphHalfW: Float,
        yOnHouse: (Float) -> Boolean,
    ) {
        val timeline = state.timeline
        // ★ Alt+单击：直接走共用判定（和 Alt+拖动开始完全同口径，见 altPressAction）
        if (altDownAtPress) {
            altPressAction(state, offset.x, offset.y, width, rulerPx, glyphHalfW, yOnHouse)
            return
        }
        val frame = timeline.frameAt(offset.x, width)
        // 【点到哪个字帧了】-1 = 没点在字帧的"小房子"上（y 在房子带里才判，口径见 yOnHouse）
        val hitIndex = if (offset.y >= rulerPx && yOnHouse(offset.y)) {
            hitChar(state.project, timeline, offset.x, width, glyphHalfW, wide = false)
        } else -1
        when {
            hitIndex >= 0 && primaryDownAtPress -> state.selectChar(hitIndex)   // 主修饰键+单击：只选中
            else -> {
                state.seek(frame)                                            // 无条件定位
                if (hitIndex >= 0) state.selectChar(hitIndex)                // 点在房子上则顺带选中
            }
        }
    }

    // ============================================
    // 【onRightPress】右键（onPointerEvent(Press) 里判 isSecondaryPressed 后调）
    // 宽松判定（wide=true）：在字帧身上任何位置右键都能删（手稿"右键删除"）
    // ============================================
    fun onRightPress(state: TunerState, x: Float, width: Float, glyphHalfW: Float) {
        val idx = hitChar(state.project, state.timeline, x, width, glyphHalfW, wide = true)   // 点到哪个字帧了
        if (idx >= 0) state.deleteChar(idx)   // 点到了 = 删除它
    }

    // ============================================
    // 【onDragStart】拖动开始（detectDragGestures 的 onDragStart 里调）
    // 三种意图按"点在哪"分流（口径与单击一致）：
    //   · 标尺上          → 擦洗播放条
    //   · Alt+按下        → 走 altPressAction（和 Alt+单击完全同口径）
    //   · 边缘 6px 内     → 改边界 start/end（不论 y：右边界可能落在波形区里）
    //   · 房子带上        → 整体移动这个字帧
    //   · 中间波形区      → 擦洗播放条
    // ============================================
    fun onDragStart(
        state: TunerState,
        width: Float,
        rulerPx: Float,
        glyphHalfW: Float,
        yOnHouse: (Float) -> Boolean,
    ) {
        val timeline = state.timeline
        val project = state.project
        if (pressY < rulerPx) {   // 按在标尺上
            // 【标尺拖动】按住标尺左右拖 = 连续定位播放线（像刻针找位置）
            dragMode = "seek"
            dragCharIndex = -1
            state.seek(timeline.frameAt(pressX, width))   // 立刻挪到按下处
        } else if (altDownAtPress) {
            // ★【Alt 优先，与单击共用判定】手抖把 Alt+单击变成拖动时行为不能变（见 altPressAction）
            altPressAction(state, pressX, pressY, width, rulerPx, glyphHalfW, yOnHouse)
            dragMode = null                   // 建完/选完不进入拖动
            dragCharIndex = -1
        } else {
            // 【拖动判定】按住哪个字帧了（用按下点判；wide=true 连时值范围一起算 —— 拖长字帧中部也算）
            val idx = hitChar(project, timeline, pressX, width, glyphHalfW, wide = true)
            if (idx >= 0) {
                val ch = project.chars[idx]
                val edgePx = 6f                           // 边缘判定区：左右 6px 内算拖边界
                val startX = timeline.xOf(ch.startFrame, width)   // 字帧左边界画在哪个像素
                val endX = timeline.xOf(ch.endFrame, width)       // 右边界画在哪个像素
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
                    else -> {                                 // 按住中间波形 = 擦洗播放条
                        dragMode = "seek"; dragCharIndex = -1
                        state.seek(timeline.frameAt(pressX, width))
                    }
                }
            } else {
                // 【空白处拖动 = 擦洗播放条】★ 修"单击定位不灵"的关键：
                // 真实鼠标按下去必然抖 1~3px → Compose 判定成拖动 → tap 取消。
                // 这里必须也做同一件事：立刻 seek，并允许按住左右擦洗。
                dragMode = "seek"
                dragCharIndex = -1
                state.seek(timeline.frameAt(pressX, width))   // 落点 = 按下的那一点
            }
        }
    }

    // ============================================
    // 【onDrag】拖动过程（detectDragGestures 的 onDrag 里调）
    // 【抖动过滤】横向没走够 DRAG_JITTER_PX（5px）就当"手抖"，不动数据 ——
    // 否则单击字帧（手抖 1~4px）会把它悄悄挪走几十毫秒。
    // 注意：还没超过阈值时"seek"一律 seek 到按下点 —— 让"手抖的单击"与
    // "干净的单击"落点完全一致（误差 0 像素），超过阈值才真正跟着鼠标擦洗。
    // ============================================
    fun onDrag(state: TunerState, x: Float, width: Float) {
        val timeline = state.timeline
        val frame = timeline.frameAt(x, width)   // 拖到第几帧了
        val dxPx = abs(x - pressX)
        when (dragMode) {
            "seek" -> state.seek(
                if (dxPx < DRAG_JITTER_PX) timeline.frameAt(pressX, width) else frame
            )
            "move" -> if (dxPx >= DRAG_JITTER_PX) state.moveChar(dragCharIndex, frame)           // 整体移动字帧
            "start" -> if (dxPx >= DRAG_JITTER_PX) state.resizeChar(dragCharIndex, "start", frame) // 改左边界
            "end" -> if (dxPx >= DRAG_JITTER_PX) state.resizeChar(dragCharIndex, "end", frame)     // 改右边界
        }
    }

    // ============================================
    // 【onDragEnd】松手：清拖动状态
    // ============================================
    fun onDragEnd() {
        dragMode = null
        dragCharIndex = -1
    }
}
