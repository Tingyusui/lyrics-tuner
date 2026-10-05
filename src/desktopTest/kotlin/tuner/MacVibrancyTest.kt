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
    // 【测试 2】scrim 助手：只在 macOS 生效；轨道材质**恒不透明**（用户要求：绿框不做透明）
    //   ⚠️ 这条测试原来的口径是"所有材质都半透明"——用户 2026-10-05 明确分成两组后（绿框不透明、
    //   红框玻璃），旧断言就自相矛盾了。新的分工口径统一由
    //   MacGlassTransparencyTest.trackIsOpaqueAndChromeIsGlass 守（那里是唯一出处）。
    // ============================================
    @Test
    fun scrimAppliesOnlyOnMac() {
        val opaque = Color(0xFF16181D)
        val one = MacMaterials.scrim(opaque, 0.55f)
        if (MacMaterials.onMac) {
            assertTrue(one.alpha < 1f, "mac 上 scrim 必须能带透明度（红框玻璃靠它）")
            assertEquals(0.55f, one.alpha, 0.001f, "透明度应等于传入值")
            assertEquals(opaque.red, one.red, 0.001f, "色相不许变（只调透明度）")
        } else {
            assertEquals(1f, one.alpha, "非 mac 必须是原样不透明")
        }
        // 轨道：不透明（两平台一致 —— 打轴要看清波形，效率优先）
        assertEquals(1f, MacMaterials.track(opaque).alpha, "★ 轨道底恒不透明（用户要求：绿框不做透明）")
        assertEquals(1f, MacMaterials.tint(opaque).alpha, "★ 轨道上的淡层也恒不透明")
        println("[玻璃] scrim onMac=${MacMaterials.onMac} · 轨道 alpha=${MacMaterials.track(opaque).alpha}")
    }

    // ============================================
    // 【测试 3】底色分工：laneBg/rulerBg（轨道用）**不透明**；红框的底由 chrome() 提供玻璃感
    // ============================================
    @Test
    fun paletteSurfacesFollowTheGreenRedSplit() {
        assertEquals(1f, Palette.laneBg.alpha, "★ laneBg 是轨道底 → 必须不透明（绿框不做透明）")
        assertEquals(1f, Palette.rulerBg.alpha, "★ rulerBg 是标尺（轨道区）→ 必须不透明")
        assertEquals(1f, Palette.pianoWhiteRow.alpha, "★ 卷帘行 → 必须不透明")
        assertEquals(1f, Palette.pianoBlackRow.alpha, "★ 卷帘行 → 必须不透明")
        if (MacMaterials.onMac) {
            assertTrue(MacMaterials.chrome(Palette.laneBg).alpha < 1f, "红框的底（顶栏/状态栏）必须半透明")
        }
        println("[玻璃] 底色分工：laneBg ${Palette.laneBg.alpha} · 卷帘行 ${Palette.pianoBlackRow.alpha}")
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

    // ============================================
    // 【测试 5】帧描述解析（"背板跟随窗口尺寸"的取数路）
    // 【背景】上一版用 `[NSValue widthValue]`/`heightValue` 读宽高 —— NSValue 根本没有这两个方法，
    // 第一次轮询就 NSInvalidArgumentException（unrecognized selector）把进程崩了（exit 134，用户实测）。
    // 现在改读 description（NSObject 的方法、一定存在）再在这里解析 —— 把"能解析的格式"钉住，
    // 以后谁想换回按名字读宽高，这条测试和 crash log 都拦着。
    // ============================================
    @Test
    fun parseFrameDescriptionReadsWidthAndHeight() {
        // macOS 的 NSValue 包 NSRect 的 description 就是这个格式（实测）
        assertEquals(1920.0 to 1205.0, MacVibrancy.parseFrameDescription("NSRect: {{0, 0}, {1920, 1205}}"))
        // 带小数/负数（Retina 缩放、坐标平移）也要能读
        assertEquals(1440.5 to 900.25, MacVibrancy.parseFrameDescription("NSRect: {{-4, 0}, {1440.5, 900.25}}"))
        // 解析不出 → null（调用处打原文，绝不崩）
        assertEquals(null, MacVibrancy.parseFrameDescription("不是矩形"))
        assertEquals(null, MacVibrancy.parseFrameDescription(""))
        println("[玻璃] 帧描述解析：宽高从 description 读（widthValue/heightValue 不存在 —— 别再发明 selector）")
    }
}

// ============================================
// 【MAC3 补充测试】红框"衔接"的两个可量化前提（纯函数，不渲染，快）
//   ① 分隔线必须**很淡**（它是"结构提示"，抢眼就成了第四块板子）；
//   ② 圆角必须**只有一个出处**（cornerChrome）—— 每个 box 各自写一个数就会"看着不齐"。
// ============================================
class MacChromePolishTest {

    @Test
    fun separatorIsSubtleAndSingleSourced() {
        val sep = tuner.ui.MacMaterials.separator
        println("[衔接] 分隔线 alpha = ${sep.alpha}（mac 上应 ≈0.12，很淡）")
        assertTrue(sep.alpha > 0f, "分隔线得看得见")
        assertTrue(sep.alpha < 0.25f, "★ 分隔线必须很淡（>0.25 就成了色块，反而更不衔接）")
        assertEquals(
            tuner.ui.MacMaterials.cornerPanel,
            tuner.ui.MacMaterials.cornerChrome,
            "★ 红框圆角必须只有一个出处（改一处，所有 box 一起齐）",
        )
    }
}
