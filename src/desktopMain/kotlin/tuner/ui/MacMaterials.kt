// ============================================
// 【MacMaterials.kt】macOS 的"材质"层：半透明 scrim + 高光边 + 圆角 + 阴影
//
// 【为什么要有这一层】用户 2026-10-05："没有真正的 ios27 的液态玻璃的高级感。我说的液态玻璃可是
// **能透过本窗口看到底下一层窗口的颜色**的那种。"
//
//   真 macOS 液态玻璃 = 三样东西叠出来的：
//     ① **背板**：AppKit 的 NSVisualEffectView（blendingMode = behindWindow）——
//        模糊窗口背后的内容。这是 ui/MacVibrancy.kt 装的（原生，Compose 做不到）。
//     ② **scrim（本文件）**：压在背板上的半透明色。"玻璃"的配方就是这个 ——
//        完全不透明的色 → 看不到背后（那就不是玻璃）；完全没有色 → 糊成一团看不清字。
//     ③ **高光边 + 圆角 + 阴影**：玻璃的"物理感"（顶亮底暗的边、连续圆角、柔和投影）。
//
// 【平台口径】只在 macOS 上给 alpha；Windows/Linux 拿到的就是不透明的原色（那两平台保持扁平 DAW 风格，
// 用户："这个分支不应该做到蓝框里"、玻璃是"mac 独一份"）。判断集中在 [onMac] 一处。
// ============================================
package tuner.ui

import androidx.compose.ui.graphics.Color
import love.yinlin.platform.Platform

object MacMaterials {

    /** 是不是 macOS（全工程的"要不要玻璃"只认这一处） */
    val onMac: Boolean get() = Platform.contains(Platform.MacOS)

    // ============================================
    // 【scrim 浓度】照 macOS 深色模式的观感取值：
    //   0xFF = 完全不透明（看不到背后）· 0x00 = 完全透明
    //   轨道内容要"能透出一点"但仍看得清波形 → 0.86 左右；
    //   工具条/状态栏是"玻璃板"，可以更透一点 → 0.55 左右；
    //   歌词面板是侧栏（macOS 侧栏就是半透明材质）→ 0.72 左右。
    // ============================================
    private const val ALPHA_TRACK = 0.86f    // 轨道底（波形要清晰，故最浓）
    private const val ALPHA_SIDEBAR = 0.72f  // 左栏（macOS 侧栏材质）
    private const val ALPHA_CHROME = 0.55f   // 工具条/状态栏/顶栏（玻璃板，最透）

    /** 【核心助手】mac 上把不透明色变成 scrim（保色相、加透明），其他平台原样返回 */
    fun scrim(color: Color, alpha: Float): Color = if (onMac) color.copy(alpha = alpha) else color

    // ============================================
    // 【三档材质】给界面各处用（名字按"这块在 macOS 上是什么材质"取）
    // ============================================
    /** 轨道/内容区：透一点（能看到背后的颜色，但波形仍然清楚） */
    fun track(color: Color): Color = scrim(color, ALPHA_TRACK)

    /** 侧栏/面板：macOS 的 sidebar 材质浓度 */
    fun sidebar(color: Color): Color = scrim(color, ALPHA_SIDEBAR)

    /** 工具条/状态栏/顶栏：玻璃板浓度（最透） */
    fun chrome(color: Color): Color = scrim(color, ALPHA_CHROME)

    // ============================================
    // 【玻璃的物理感】高光边 / 内侧反光 / 阴影
    //   照苹果 HIG 的观感：玻璃的边**上亮下暗**（光从上面来），内侧顶部有一道极淡的反光。
    // ============================================
    val rimTop = Color(0x59FFFFFF)       // 上边高光（35% 白）
    val rimBottom = Color(0x0FFFFFFF)    // 下边几乎无光（6% 白）
    val rimSide = Color(0x1FFFFFFF)      // 左右边（12% 白）
    val sheenTop = Color(0x12FFFFFF)     // 内侧顶部反光（7% 白）
    val hairline = Color(0x1FFFFFFF)     // 分隔发丝线（12% 白）

    /** 玻璃面板的圆角：macOS 用**连续圆角**（squircle）；Compose 只有普通圆角，取大一点的半径近似 */
    val cornerPanel = 12
    val cornerBar = 0                    // 贴边的工具条不需要圆角（窗口自身是方的）

    // ============================================
    // 【阴影层级】真实 macOS 的层次感：越"高"的元素阴影越大越柔
    //   （Compose 的 Modifier.shadow 在 Skiko 上是真实模糊阴影）
    // ============================================
    val elevationTrack = 0
    val elevationPanel = 8
    val elevationChrome = 14
    val elevationFloating = 20
}
