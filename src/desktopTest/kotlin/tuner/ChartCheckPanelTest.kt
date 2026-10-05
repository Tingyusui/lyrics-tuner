// ============================================
// 【ChartCheckPanelTest.kt】谱面检查浮层的测试（创新 2.2 的 UI 形态）
//
// 守三件事：
//   ① 开关状态机：openChartCheck 幂等（菜单加速键与键盘两路同时触发也不会"开了又关"）；
//   ② 浮层真的画出来（开着时与关着时的画面必须有差异）；
//   ③ Esc 关闭（KeyBindings 的口；和帮助页同一个交互）。
// 结果内容（哪些问题、怎么排）由 ChartCheckTest 守着 —— 这里只守"浮层与交互"。
// ============================================
package tuner

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import tuner.app.TunerState
import tuner.ui.TunerScreen

class ChartCheckPanelTest {

    // 造键盘事件（与 SmokeTest 同一个写法）
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private fun keyDown(key: Key): androidx.compose.ui.input.key.KeyEvent =
        androidx.compose.ui.input.key.KeyEvent(key = key, type = KeyEventType.KeyDown)

    // ============================================================
    // 【①】openChartCheck 幂等：两次触发 = 还是开着（不会"开了又关"）
    // ============================================================
    @Test
    fun openChartCheckIsIdempotent() {
        val s = TestAudio.syntheticState(seconds = 8)
        s.applyLyrics("幂等测试")
        s.placeCharAt(40_000L)   // 放一个字帧：检查要有"已打轴的东西"才有结果（applyLyrics 只写文本不建字帧）
        assertFalse(s.showChartCheck, "初始应关着")
        s.openChartCheck()
        assertTrue(s.showChartCheck, "第一次打开应开着")
        assertTrue(s.chartIssues.isNotEmpty(), "打开时应查过一遍（有问题就有结果）")
        s.openChartCheck()   // 菜单加速键与键盘两路同触发
        assertTrue(s.showChartCheck, "★ 第二次 open 不许把它关掉（幂等 —— toggle 会闪）")
        s.toggleChartCheck()   // Esc 走的就是 toggle（关）
        assertFalse(s.showChartCheck, "toggle（关）应关掉")
        println("[检查浮层] openChartCheck 幂等 ✓ toggle 关闭 ✓")
    }

    // ============================================================
    // 【②】浮层真的画出来：开着 vs 关着 的画面必须有明显差异
    // ============================================================
    @Test
    fun panelIsActuallyPaintedWhenOpen() {
        val s = TestAudio.syntheticState(seconds = 8)
        s.applyLyrics("浮层测试")
        s.placeCharAt(40_000L)
        val w = 1600; val h = 1000

        fun render(open: Boolean, out: String): java.awt.image.BufferedImage {
            // open = 幂等 open；关 = toggle（showChartCheck 是 private set，测试走公开的开关）
            if (open) s.openChartCheck() else if (s.showChartCheck) s.toggleChartCheck()
            val scene = ImageComposeScene(width = w, height = h, density = Density(1f)) {
                TunerScreen(state = s)
            }
            Snapshot.sendApplyNotifications()
            val bytes = assertNotNull(scene.render().encodeToData(), "应能渲染").bytes
            scene.close()
            val f = File(out); f.parentFile?.mkdirs()
            f.writeBytes(bytes)
            return ImageIO.read(f.inputStream())
        }

        val closed = render(false, "build/chartcheck-closed.png")
        val open = render(true, "build/chartcheck-open.png")

        // 逐行统计差异（隔列采样够快）：浮层是居中面板 —— 差异必须成片
        var diff = 0
        for (y in 0 until h step 2) {
            for (x in 0 until w step 2) {
                if (closed.getRGB(x, y) != open.getRGB(x, y)) diff++
            }
        }
        assertTrue(diff > 2000, "★ 打开浮层时画面应有明显差异（实际 $diff 个采样点）—— 浮层没画出来")
        println("[检查浮层] 开/关差异采样点 = $diff ✓")
    }

    // ============================================================
    // 【③】Esc 关闭（KeyBindings 的口）
    // ============================================================
    @Test
    fun escapeClosesThePanel() {
        val s = TestAudio.syntheticState(seconds = 8)
        s.openChartCheck()
        assertTrue(s.showChartCheck, "打开状态")
        val consumed = tuner.app.handleKeyEvent(s, lyricsFocused = false, event = keyDown(Key.Escape))
        assertTrue(consumed, "Esc 应被消费")
        assertFalse(s.showChartCheck, "★ Esc 应关掉检查浮层")
        println("[检查浮层] Esc 关闭 ✓")
    }
}
