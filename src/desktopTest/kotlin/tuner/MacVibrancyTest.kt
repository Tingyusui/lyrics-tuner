// ============================================
// 【MacVibrancyTest.kt】液态玻璃的"可离屏验证"部分
//
// 【为什么只能测这些】真玻璃（NSGlassEffectView / NSVisualEffectView 模糊窗口背后的内容）
// 必须有**真窗口 + 真桌面**才看得到，离屏渲染（ImageComposeScene）里没有 AppKit 窗口，
// 所以"看起来对不对"没法自动化 —— 那部分由实机目视（我看不到屏幕，得由用户看）。
//
// 【能自动化的、且值得自动化的】
//   ① **材质枚举的数值**：Material/BlendingMode/State 的取值必须与 Apple 官方文档一致 ——
//      这些数字是跨语言边界的"魔法数"，写错一个就是"玻璃没效果"或"效果不对"，而且极难肉眼发现。
//      这里把官方文档里的枚举逐个钉住（文档：developer.apple.com/documentation/appkit/nsvisualeffectview）。
//   ② **平台口径**：scrim（半透明）只在 macOS 生效，Windows/Linux 必须拿到不透明原色 ——
//      规则式断言（跑在哪个平台都能过）。
//   ③ **失败路径不炸**：没有窗口时 install() 必须"安静地失败"（返回 false、写 lastError），
//      绝不能让 app 起不来 —— 这正是最该测的健壮性。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import androidx.compose.ui.graphics.Color
import tuner.ui.MacMaterials
import tuner.ui.MacVibrancy
import tuner.ui.Palette

class MacVibrancyTest {

    // ============================================
    // 【测试 1】材质/模式/状态的取值 = Apple 官方文档
    // ============================================
    @Test
    fun materialsMatchAppleDocumentation() {
        // NSVisualEffectMaterial（官方枚举的顺序/取值；错一个玻璃就"不对味"）
        assertEquals(3, MacVibrancy.MATERIAL_TITLEBAR)                 // titlebar
        assertEquals(4, MacVibrancy.MATERIAL_SELECTION)                // selection
        assertEquals(5, MacVibrancy.MATERIAL_MENU)                     // menu
        assertEquals(6, MacVibrancy.MATERIAL_POPOVER)                  // popover
        assertEquals(7, MacVibrancy.MATERIAL_SIDEBAR)                  // sidebar
        assertEquals(10, MacVibrancy.MATERIAL_HEADER_VIEW)             // headerView
        assertEquals(11, MacVibrancy.MATERIAL_SHEET)                   // sheet
        assertEquals(12, MacVibrancy.MATERIAL_WINDOW_BACKGROUND)       // windowBackground
        assertEquals(13, MacVibrancy.MATERIAL_HUD_WINDOW)              // hudWindow（深色 HUD，工具类 app 的选择）
        assertEquals(15, MacVibrancy.MATERIAL_FULL_SCREEN_UI)          // fullScreenUI
        assertEquals(17, MacVibrancy.MATERIAL_TOOL_TIP)                // toolTip
        assertEquals(18, MacVibrancy.MATERIAL_CONTENT_BACKGROUND)      // contentBackground
        assertEquals(20, MacVibrancy.MATERIAL_UNDER_WINDOW_BACKGROUND) // underWindowBackground
        assertEquals(21, MacVibrancy.MATERIAL_UNDER_PAGE_BACKGROUND)   // underPageBackground

        // NSVisualEffectBlendingMode：★ behindWindow 才是"透到窗口背后"（用户要的就是这个）
        assertEquals(0, MacVibrancy.BLENDING_BEHIND_WINDOW)
        assertEquals(1, MacVibrancy.BLENDING_WITHIN_WINDOW)

        // NSVisualEffectState
        assertEquals(0, MacVibrancy.STATE_FOLLOWS_WINDOW_ACTIVE)
        assertEquals(1, MacVibrancy.STATE_ACTIVE)
        assertEquals(2, MacVibrancy.STATE_INACTIVE)
        println("[玻璃] 材质枚举与 Apple 文档一致（behindWindow=0 是'透到窗口背后'的关键）")
    }

    // ============================================
    // 【测试 2】scrim（半透明）只在 macOS 生效
    // ============================================
    @Test
    fun scrimAppliesOnlyOnMac() {
        val opaque = Color(0xFF16181D)
        val one = MacMaterials.scrim(opaque, 0.55f)
        if (MacMaterials.onMac) {
            // mac：加了透明度（背板模糊才透得出来），色相不变
            assertTrue(one.alpha < 1f, "mac 上 scrim 必须带透明度（否则原生模糊被盖死）")
            assertEquals(0.55f, one.alpha, 0.001f, "透明度应等于传入值")
            assertEquals(opaque.red, one.red, 0.001f, "色相不许变（只调透明度）")
        } else {
            assertEquals(1f, one.alpha, "非 mac 必须是原样不透明（那两平台保持扁平风格）")
        }
        println("[玻璃] scrim 规则：onMac=${MacMaterials.onMac} → alpha=${one.alpha}")

        // 材质浓度的**不变式**（2026-10-05 重新平衡后定的；这几条比"谁比谁大"更本质）：
        //   ① 画在轨道底**之上**的 tint 必须比轨道底更淡 —— 否则两层叠加又变不透明（用户实测报障的根因）
        //   ② 工具条（玻璃板）必须比轨道底更透 —— 它是"最像玻璃"的一条
        //   ③ 浓度都必须在 (0,1) 开区间：0 = 完全看不见界面，1 = 完全不透明（都不是玻璃）
        val t = MacMaterials.track(opaque).alpha
        val tint = MacMaterials.tint(opaque).alpha
        val s = MacMaterials.sidebar(opaque).alpha
        val c = MacMaterials.chrome(opaque).alpha
        assertTrue(tint < t, "★ tint 必须比 track 更淡（否则叠加回不透明）：tint=$tint track=$t")
        assertTrue(c < t, "工具条应比轨道更透：chrome=$c track=$t")
        for ((name, v) in listOf("track" to t, "tint" to tint, "sidebar" to s, "chrome" to c)) {
            assertTrue(v > 0f && v < 1f, "$name 浓度必须在 (0,1)：$v")
        }
        println("[玻璃] 浓度：轨道 $t · tint $tint · 侧栏 $s · 工具条 $c（不变式：tint<track、chrome<track）")
    }

    // ============================================
    // 【测试 3】界面底色在 mac 上必须半透明（否则等于没装背板）
    // ============================================
    @Test
    fun paletteSurfacesAreTranslucentOnMac() {
        if (!MacMaterials.onMac) {
            assertEquals(1f, Palette.laneBg.alpha, "非 mac 底色应完全不透明")
            return
        }
        assertTrue(Palette.laneBg.alpha < 1f, "★ mac 上 laneBg 必须半透明，否则背板的模糊透不出来")
        assertTrue(Palette.rulerBg.alpha < 1f, "★ mac 上标尺底色同样要半透明")
        println("[玻璃] 底色：laneBg alpha=${Palette.laneBg.alpha} · rulerBg alpha=${Palette.rulerBg.alpha}")
    }

    // ============================================
    // 【测试 4】没有窗口时 install 必须安静失败（绝不能把 app 弄挂）
    // ============================================
    @Test
    fun installFailsQuietlyWithoutAWindow() {
        // 测试 JVM 里没有我们的 AppKit 窗口 → install 应当返回 false 并写下原因，
        // 而不是抛异常 / 崩进程（这条守的是"玻璃装不上不能影响用程序"）
        if (!MacMaterials.onMac) return
        val ok = runCatching { MacVibrancy.install() }.getOrElse { t ->
            throw AssertionError("install() 不许抛异常，实际抛了 ${t.javaClass.simpleName}: ${t.message}", t)
        }
        if (!ok) {
            assertTrue(
                MacVibrancy.lastError != null,
                "失败时必须写下原因（lastError），便于诊断（实际 null）",
            )
            println("[玻璃] 无窗口时安静失败 ✓ 原因：${MacVibrancy.lastError}")
        } else {
            println("[玻璃] 意外地装上了？（测试环境有窗口）installed=${MacVibrancy.installed}")
        }
    }
}
