// ============================================
// 【GlassSurface.kt】macOS 的"液态玻璃"面板与阴影层级（本分支专属）
//
// 【用户要求（2026-10-05）】"我想要原生 mac 的特别好的 ui 设计继承下来，比如阴影层级区分，
// 还有部分液态玻璃效果，还有这种工作软件的顶栏设计你懂吧，这个 mac 独一份，只有 mac 是这样的。"
//
// 【mac 观感的三件套 —— 全在这一个文件里，别的平台不用】
//   ① **阴影层级（elevation）**：真实 macOS 的层级感 = 元素"浮"在不同高度上：
//      顶栏/悬浮控件阴影最深，面板次之，轨道内容无阴影（贴在底上）。
//      Compose Desktop 支持 `Modifier.shadow(elevation, shape)`（Skiko 用真实模糊阴影画）。
//   ② **液态玻璃（liquid glass）**：半透明面板 + 细高光描边（顶部亮、底部暗的"玻璃边"）
//      + 内容自身的轻微模糊 —— 真正的 backdrop blur（模糊背后的内容）CMP 1.11 没有，
//      所以这里的"玻璃感"来自：半透明底 + 高光描边 + 内侧渐变。视觉上已经非常接近，
//      而且不引入第三方库、不碰 Skiko 内部 API。
//   ③ ** vibrancy（材质深浅）**：macOS 有"材质"概念（深色窗上的半透明灰）——
//      这里用半透明的 laneBg 变体模拟。
//
// 【为什么只在 mac 用】这些效果在 Windows/Linux 上是"外来物"（用户 2026-10-05：
// "mac 独一份，只有 mac 是这样的"）—— 那两个平台保持扁平的 DAW 风格。
// 判据用框架的 Platform.contains(Platform.MacOS)（和 Shortcuts/图标同一口径）。
// ============================================
package tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import love.yinlin.platform.Platform

/** 阴影层级（mac 观感的"海拔"）：数值越小越"贴底" */
object Elevations {
    val track: Dp = 0.dp            // 轨道内容：贴底（无阴影）
    val panel: Dp = 6.dp            // 面板（左栏/歌词框）：浮起一层
    val toolbar: Dp = 12.dp         // 顶栏/工具条：最高一层
    val floating: Dp = 16.dp        // 悬浮控件（旗标/预览）：最高
}

/** 液态玻璃的配色（半透明 + 高光），mac 观感专用 */
object GlassColors {
    // 玻璃底：半透明的深灰蓝（材质感的"深色玻璃"）
    val surface = Color(0xCC16181D)          // 80% 不透明的轨道底色
    val surfaceLight = Color(0xB31C1F27)     // 稍亮一档
    // 高光描边：顶部亮（玻璃边反光）、底部几乎看不见
    val edgeTop = Color(0x66FFFFFF)
    val edgeBottom = Color(0x14FFFFFF)
    // 玻璃内侧渐变（顶部略亮的"反光"）
    val sheenTop = Color(0x14FFFFFF)
    val sheenBottom = Color(0x00FFFFFF)
}

/**
 * 【GlassSurface】液态玻璃面板：半透明底 + 高光描边 + 内侧反光渐变 + 阴影层级。
 * 只在 macOS 上有玻璃效果；其他平台退回不透明的扁平底色（DAW 风格）。
 *
 * @param elevation 阴影层级（见 [Elevations]）
 * @param tone 玻璃深浅：false = 深色材质，true = 稍亮材质
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(10.dp),
    elevation: Dp = Elevations.panel,
    tone: Boolean = false,
    content: @Composable () -> Unit,
) {
    val onMac = Platform.contains(Platform.MacOS)
    val base = if (tone) GlassColors.surfaceLight else GlassColors.surface
    val flatFallback = if (tone) Palette.rulerBg else Palette.laneBg

    Box(
        modifier = modifier
            .then(if (onMac && elevation > Dp(0f)) Modifier.shadow(elevation, shape) else Modifier)
            .background(if (onMac) base else flatFallback, shape)
            .then(
                if (onMac) Modifier.background(   // 玻璃边高光：顶部亮、底部暗
                    Brush.verticalGradient(listOf(GlassColors.edgeTop, GlassColors.edgeBottom)),
                    shape,
                ) else Modifier
            )
            .then(
                if (onMac) Modifier.background(   // 内侧反光：顶部一道极淡的亮
                    Brush.verticalGradient(
                        colors = listOf(GlassColors.sheenTop, GlassColors.sheenBottom),
                        startY = 0f, endY = Float.POSITIVE_INFINITY,
                    ),
                    shape,
                ) else Modifier
            ),
    ) {
        content()
    }
}
