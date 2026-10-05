// 误删防护：右键删除必须是一次"干净的点击"。
// 右键删除原来挂在按下那一下，而 macOS 触控板的双指轻点就是右键 → 缩放/滚动收尾带出的轻点会误删字帧。
// 判据全在 onRelease：右键 + 按下期间无滚动 + 刚滚完 quietMs 内不算 + 位移在容差内。
// 代价是"刚滚完 300ms 内的右键"被忽略（可能要多点一次），换来缩放不再删东西；删除还有撤销兜底。
package tuner.ui

import kotlin.math.abs

class CleanClickGuard(
    private val moveTolPx: Float = 4f,   // 按下↔抬起位移容差：超过算拖动/擦洗
    private val quietMs: Long = 300L,    // 最近这么久内有滚动/缩放 → 这次"点击"不算数
) {

    private var pressed = false
    private var secondary = false
    private var pressX = 0f
    private var pressY = 0f
    private var scrolledDuringPress = false
    private var lastScrollAt = Long.MIN_VALUE / 2   // 初值取很远以前

    fun onPress(x: Float, y: Float, secondary: Boolean) {
        pressed = true
        this.secondary = secondary
        pressX = x
        pressY = y
        scrolledDuringPress = false
    }

    /** 任何滚动/捏合都调这里：作废当前的候选点击 */
    fun onScroll(nowMs: Long) {
        lastScrollAt = nowMs
        scrolledDuringPress = true
    }

    /** true = 可以删除；无论结果如何都会清掉候选状态（不跨点击遗留） */
    fun onRelease(nowMs: Long, x: Float, y: Float): Boolean {
        val wasRight = pressed && secondary
        val clean = wasRight &&
            !scrolledDuringPress &&
            (nowMs - lastScrollAt) >= quietMs &&
            abs(x - pressX) <= moveTolPx && abs(y - pressY) <= moveTolPx
        pressed = false
        secondary = false
        scrolledDuringPress = false
        return clean
    }

    fun describe(nowMs: Long): String =
        "pressed=$pressed secondary=$secondary scrolledDuringPress=$scrolledDuringPress " +
            "距上次滚动=${if (lastScrollAt == Long.MIN_VALUE / 2) "从未" else "${nowMs - lastScrollAt}ms"}"
}
