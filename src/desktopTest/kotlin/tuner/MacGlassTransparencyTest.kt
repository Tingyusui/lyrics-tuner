// ============================================
// 【MacGlassTransparencyTest.kt】"窗户真的透"的自动化守卫（mac 分支）
//
// 【防的是什么】用户实测报障（2026-10-05）："并没有透明，你似乎保留了所有不透明元素"。
// 根因不是"没设透明度"，而是**半透明层叠加**：轨道底 0.86 之上再画卷帘行 0.86，
// 叠加后 alpha = 1-(1-0.86)² ≈ 0.98 —— 看起来就是完全不透明。
// 这类问题**离屏渲染也能查**（不需要真机、不需要模糊）：同一界面用**两种完全不同的背景**渲染两次，
// 逐像素比较 —— 换了背景还是原样的像素，就是被不透明元素盖住的地方。
//
// 【为什么值得自动化】玻璃这种"观感"问题以后很容易被一行不透明背景悄悄破坏
// （比如给某个视图加个 `background(...)`），而肉眼只会在真机上才看出来。这条测试把它变成红灯。
// ============================================
package tuner

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import tuner.ui.MacMaterials
import tuner.ui.TunerScreen
import java.io.File
import javax.imageio.ImageIO

class MacGlassTransparencyTest {

    /** 用给定的背景渲染一次界面，返回像素数组（ARGB） */
    private fun renderPixels(seed: Int, out: String): IntArray {
        val s = TestAudio.syntheticState(seconds = 12)
        s.applyLyrics("玻璃审计")
        s.placeCharAt(40_000L)
        val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
            Box(Modifier.fillMaxSize()) {
                Canvas(Modifier.fillMaxSize()) {
                    // 两种对比极强的背景（换背景后"能透出来的地方"一定变色）
                    if (seed == 0) {
                        drawRect(Brush.horizontalGradient(listOf(Color(0xFFE53935), Color(0xFF1E88E5), Color(0xFFFDD835))))
                    } else {
                        drawRect(Brush.verticalGradient(listOf(Color(0xFF00E676), Color(0xFF111111))))
                        drawCircle(Color.White, radius = 140f, center = Offset(420f, 420f))
                    }
                }
                TunerScreen(state = s)
            }
        }
        scene.render()
        val f = File(out); f.parentFile?.mkdirs()
        f.writeBytes(scene.render().encodeToData()!!.bytes)
        scene.close()
        val img = ImageIO.read(f.inputStream())
        val px = IntArray(img.width * img.height)
        img.getRGB(0, 0, img.width, img.height, px, 0, img.width)
        return px
    }

    /** 某块矩形区域里"换背景后变化"的像素比例（0 = 完全不透明，1 = 全都变） */
    private fun changedRatio(a: IntArray, b: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var changed = 0; var total = 0
        for (y in y0 until y1 step 2) {
            for (x in x0 until x1 step 2) {
                val i = y * W + x
                val p = a[i]; val q = b[i]
                val d = kotlin.math.abs(((p shr 16) and 0xFF) - ((q shr 16) and 0xFF)) +
                    kotlin.math.abs(((p shr 8) and 0xFF) - ((q shr 8) and 0xFF)) +
                    kotlin.math.abs((p and 0xFF) - (q and 0xFF))
                if (d > 6) changed++
                total++
            }
        }
        return changed.toDouble() / total
    }

    @Test
    fun theWindowIsActuallyTransparent() {
        val a = renderPixels(0, "build/glass-audit-a.png")
        val b = renderPixels(1, "build/glass-audit-b.png")

        // 各区域（1920×1080 窗口、按版式取的矩形）——"能透出背后"的比例
        val areas = listOf(
            "顶栏/传输条" to intArrayOf(0, 0, W, 40),
            "工具条一整行" to intArrayOf(0, 40, W, 80),
            "轨道区（波形）" to intArrayOf(340, 240, W - 20, 420),
            "★钢琴卷帘区（曾是最不透的一块）" to intArrayOf(340, 480, W - 20, 640),
            "左栏面板（歌词区）" to intArrayOf(0, 240, 280, 640),
            "状态栏" to intArrayOf(0, H - 40, W, H),
        )
        println("[玻璃审计] 换背景后各区域「变化」像素比例（越高越透）：")
        for ((name, r) in areas) {
            val ratio = changedRatio(a, b, r[0], r[1], r[2], r[3])
            println("  %-34s %.0f%%".format(name, ratio * 100))
            if (MacMaterials.onMac) {
                assertTrue(
                    ratio > 0.15,
                    "★ $name 太不透（只有 %.0f%% 的像素会随背景变）——被不透明元素盖住了；".format(ratio * 100) +
                        "检查有没有人往这里加了不透明 background（半透明层叠加也会变不透明）",
                )
            }
        }
        // 钢卷帘那块以前是 0%（完全不透明），这里单独钉一条更严的
        if (MacMaterials.onMac) {
            val roll = changedRatio(a, b, 340, 480, W - 20, 640)
            assertTrue(roll > 0.6, "钢琴卷帘区曾经是 0%%（叠了两层 0.86），现在必须明显透出（实际 %.0f%%）".format(roll * 100))
        }
    }

    // ============================================
    // 【测试 2】框架那层"窗口底色"必须是透明的（用户实测报障的根因）
    //   框架 Theme.kt 最后一行：Box(Modifier.background(background ?: colorTheme.background)) { content() }
    //   —— 它画在圆角裁剪里面，不透明就把背板的模糊整块盖住（只有圆角缝里能看到玻璃）。
    //   这里既断言"我们覆写后的值真的透明"，也**真的渲染一遍**（把框架那层包进来）验证透得出来。
    // ============================================
    @Test
    fun frameworkWindowBackgroundIsTransparentOnMac() {
        // ① 值：mac 上必须返回"全透明"（非 mac 返回 null = 用框架主题色，那两平台本该不透明）
        val app = TunerApplication()      // 我们的应用类（background 覆写就在这里）
        val bg = app.windowBackground
        if (MacMaterials.onMac) {
            assertTrue(bg != null, "★ mac 上必须覆写窗口底色（null = 框架会铺不透明的主题色，玻璃就被盖住）")
            assertEquals(0f, bg!!.alpha, "★ 窗口底色必须全透明，实际 alpha=${bg.alpha}")
            println("[玻璃审计] 框架窗口底色 = 全透明 ✓（覆盖前是 colorTheme.background，不透明）")
        } else {
            assertEquals(null, bg, "非 mac 应保持 null（用框架主题色）")
        }

        // ② 渲染：把框架那层 Theme 包进来（和真实窗口的层次一致），换背景看能不能透
        val s = TestAudio.syntheticState(seconds = 8)
        s.applyLyrics("窗口底色")
        s.placeCharAt(40_000L)
        fun renderPx(seed: Int, out: String): IntArray {
            val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
                Box(Modifier.fillMaxSize()) {
                    Canvas(Modifier.fillMaxSize()) {
                        if (seed == 0) drawRect(Brush.horizontalGradient(listOf(Color(0xFFE53935), Color(0xFF1E88E5))))
                        else drawRect(Brush.horizontalGradient(listOf(Color(0xFF00E676), Color(0xFF111111))))
                    }
                    // ★ 关键：这层就是框架 ComposedLayout 干的事（Theme 会画 background）
                    love.yinlin.compose.Theme(background = app.windowBackground) {
                        TunerScreen(state = s)
                    }
                }
            }
            scene.render()
            val f = File(out); f.parentFile?.mkdirs()
            f.writeBytes(scene.render().encodeToData()!!.bytes)
            scene.close()
            val img = ImageIO.read(f.inputStream())
            val px = IntArray(img.width * img.height)
            img.getRGB(0, 0, img.width, img.height, px, 0, img.width)
            return px
        }
        val a = renderPx(0, "build/glass-window-bg-a.png")
        val b = renderPx(1, "build/glass-window-bg-b.png")
        // 取整窗一大块（含轨道 + 卷帘）看透出比例
        val ratio = changedRatio(a, b, 340, 240, W - 20, 700)
        println("[玻璃审计] 含框架底色那层的整片区域：换背景后变化 %.0f%%".format(ratio * 100))
        if (MacMaterials.onMac) {
            assertTrue(
                ratio > 0.5,
                "★ 框架那层底色必须透明（现在只有 %.0f%% 会随背景变）——".format(ratio * 100) +
                    "检查 TunerApplication.background 覆写还在不在",
            )
        }
    }

    private companion object {
        const val W = 1920
        const val H = 1080
    }
}
