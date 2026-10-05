
// ============================================
// 【WindowCornerTest.kt】圆角只有一处真相
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// ============================================
// 【圆角只有一处真相（用户实测：两层圆角不匹配 / 全屏直角突出）】
// 这两条把"几何关系"钉死：普通窗口 20dp、全屏 0dp，而且背板与内容必须读**同一个值**。
// ============================================
class WindowCornerTest {

    @Test
    fun fullscreenHasSquareCornersAndWindowedHasRounded() {
        assertEquals(0, tuner.ui.MacMaterials.cornerDpFor(fullscreen = true), "★ 全屏时圆角必须是 0（macOS 全屏窗口本身是直角，否则四个直角处会露出没盖住的一块）")
        assertEquals(
            tuner.ui.MacMaterials.windowCornerDp,
            tuner.ui.MacMaterials.cornerDpFor(fullscreen = false),
            "普通窗口用统一的窗口圆角",
        )
        assertTrue(tuner.ui.MacMaterials.windowCornerDp > 0, "普通窗口显然要有圆角")
        println("[圆角] 普通窗口 ${tuner.ui.MacMaterials.cornerDpFor(false)}dp · 全屏 ${tuner.ui.MacMaterials.cornerDpFor(true)}dp ✓")
    }

    @Test
    fun contentAndBackboardReadTheSameSource() {
        // 内容（Compose）读 currentCornerDp；背板（原生）由 TunerScreen 用同一个值同步过去 ——
        // 这里守"这个共享状态存在且等于窗口圆角"，防止哪天又有人各写一个数（那就是"两层圆角不匹配"回来了）
        // 【先归位再断言】MacTopBarTest 的点击用例可能把共享状态切到全屏口径 —— 测试之间共享状态要归位
        tuner.ui.MacMaterials.currentCornerDp = tuner.ui.MacMaterials.cornerDpFor(fullscreen = false)
        assertEquals(
            tuner.ui.MacMaterials.windowCornerDp,
            tuner.ui.MacMaterials.currentCornerDp,
            "★ 共享的圆角状态默认 = 窗口圆角（背板与内容都读它）",
        )
        println("[圆角] 共享状态 = ${tuner.ui.MacMaterials.currentCornerDp}dp ✓")
    }

    @Test
    fun maximizeSwitchesTheSharedCornerSource() {
        // 【最大化 → 直角（修"最大化/还原后圆角不跟着变"）】MacTopBar 观察 controller.maximize
        // 调 syncCornerForMaximize：最大化 = 0（窗口本身直角，内容也归零，角上不露缺口）、
        // 还原 = 窗口圆角（20dp）。框架自己在最大化时实时关掉裁剪 —— 我们必须跟得上。
        assertEquals(
            0,
            tuner.ui.MacMaterials.syncCornerForMaximize(maximize = true),
            "★ 最大化时共享圆角必须归零（窗口直角，内容跟着）",
        )
        assertEquals(
            tuner.ui.MacMaterials.windowCornerDp,
            tuner.ui.MacMaterials.syncCornerForMaximize(maximize = false),
            "还原后共享圆角回到窗口圆角",
        )
        // 收尾归位（别的用例还读这个共享状态）
        tuner.ui.MacMaterials.currentCornerDp = tuner.ui.MacMaterials.windowCornerDp
        println("[圆角] 最大化 → 0dp · 还原 → ${tuner.ui.MacMaterials.windowCornerDp}dp ✓")
    }
}
