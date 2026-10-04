// ============================================
// 【CleanClickGuard.kt】误删防护：右键删除必须是"一次干净的点击"
//
// 【为什么要有这个文件】用户 2026-10-05 报障："我发现缩放这个操作竟然能意外删除字帧"。
// 根因不是缩放本身，而是**右键删除原来挂在"按下"那一下**（WaveformView 里
// `onPointerEvent(Press)` + `isSecondaryPressed` → 立刻 deleteChar）。而：
//   · macOS 触控板的**双指轻点就是"右键"**（系统默认设置："辅助点按：用两个手指点按"），
//     用户只要在缩放/滚动（双指）时手指多停了一下、或者手势收尾时带出一个轻点，
//     系统就发一次右键 —— 于是"缩放"变成了"删字帧"；
//   · 这类误触在 Windows/Linux 上也可能发生（滚轮与右键挨得近的鼠标、触控板轻点）。
//
// 【判据】一次删除必须同时满足：
//   ① 是一次**右键**按下（左键/中键不算）；
//   ② 按下到抬起之间**没有任何滚动/缩放**事件（那是手势，不是点击）；
//   ③ 按下之前的一小段时间（quietMs）内**也没有滚动/缩放**（手势刚结束时带出的轻点最危险）；
//   ④ 按下与抬起**基本在同一处**（位移 ≤ moveTolPx，手抖不算拖动也不算点击）。
// 四条都是纯计算，时间由调用方传进来 —— 所以能写确定性单测（见 DeleteSafetyTest）。
//
// 【代价（如实写）】"刚滚完 300ms 内的那次右键"会被忽略 —— 想立刻右键删除时可能要多点一次。
// 这个代价换来的是"缩放不再删东西"，值。而且删除本身还有**撤销**兜底（见 TunerState.undoLastDelete）。
// ============================================
package tuner.ui

import kotlin.math.abs

class CleanClickGuard(
    private val moveTolPx: Float = 4f,   // 按下↔抬起的位移容差（像素）：超过就当成拖动/擦洗
    private val quietMs: Long = 300L,    // 最近这么久内有滚动/缩放 → 这次"点击"不算数
) {

    private var pressed = false          // 当前有没有"按下"待确认
    private var secondary = false        // 这一下按的是不是右键
    private var pressX = 0f
    private var pressY = 0f
    private var scrolledDuringPress = false   // 按下之后是否出现过滚动/缩放
    private var lastScrollAt = Long.MIN_VALUE / 2   // 最近一次滚动/缩放的时刻（初值取很远以前）

    /** 【按下】记录待确认的点击（secondary = 是否右键） */
    fun onPress(x: Float, y: Float, secondary: Boolean) {
        pressed = true
        this.secondary = secondary
        pressX = x
        pressY = y
        scrolledDuringPress = false
    }

    /** 【滚动/缩放】任何滚轮/触控板滚动/捏合都调这里：它会作废当前的候选点击 */
    fun onScroll(nowMs: Long) {
        lastScrollAt = nowMs
        scrolledDuringPress = true
    }

    /**
     * 【抬起】判定这次是不是"一次干净的右键点击"。
     * 返回 true = 可以执行删除；无论结果如何都会清掉候选状态（不会跨点击遗留）。
     */
    fun onRelease(nowMs: Long, x: Float, y: Float): Boolean {
        val wasRight = pressed && secondary
        val clean = wasRight &&
            !scrolledDuringPress &&                       // ② 按下期间没有滚动
            (nowMs - lastScrollAt) >= quietMs &&          // ③ 刚滚完不久 → 不算（防手势收尾的误触）
            abs(x - pressX) <= moveTolPx && abs(y - pressY) <= moveTolPx   // ④ 没移动
        pressed = false
        secondary = false
        scrolledDuringPress = false
        return clean
    }

    /** 【诊断/测试用】当前内部状态的可读描述 */
    fun describe(nowMs: Long): String =
        "pressed=$pressed secondary=$secondary scrolledDuringPress=$scrolledDuringPress " +
            "距上次滚动=${if (lastScrollAt == Long.MIN_VALUE / 2) "从未" else "${nowMs - lastScrollAt}ms"}"
}
