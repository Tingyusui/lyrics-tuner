// ============================================
// 【GlassSurface.kt】macOS 的玻璃面板（"面板级"的液态玻璃）
//
// 【和 MacVibrancy 的分工】
//   · ui/MacVibrancy.kt = **窗口级背板**（AppKit 的 NSVisualEffectView，模糊窗口背后的内容）—— 真玻璃的"透"；
//   · 本文件 = **面板级**（半透明 scrim + 高光边 + 圆角 + 柔和阴影）—— 真玻璃的"质感"。
//   两者叠起来才是用户要的"ios27 液态玻璃的高级感"（用户 2026-10-05）。
//
// 【"高级感"具体是哪几笔】（照 Apple HIG 的观感，不是拍脑袋）：
//   ① **渐变高光边**：玻璃的边**上亮下暗**（光从上面来）—— 用渐变描边画，不是单色边；
//   ② **内侧反光**：顶部一道极淡的白（模拟玻璃厚度里的反光）；
//   ③ **柔和投影**：越"高"的元素投影越大越柔（Modifier.shadow = Skiko 的真实模糊阴影）；
//   ④ **半透明**：能透出背后的（模糊后的）内容 —— 完全不透明就不是玻璃了。
//
// 【平台口径】只在 macOS 有这些；Windows/Linux 退回不透明的扁平底色（MacMaterials 内部按平台分叉）。
// ============================================
package tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 阴影层级（mac 观感的"海拔"）：数值越小越"贴底" */
object Elevations {
    val track: Dp = 0.dp            // 轨道内容：贴底（无阴影）
    val panel: Dp = 8.dp            // 面板（左栏/歌词框）：浮起一层
    val toolbar: Dp = 14.dp         // 顶栏/工具条：最高一层
    val floating: Dp = 20.dp        // 悬浮控件（旗标/预览）：最高
}

/** 玻璃配色的统一入口（都指向 MacMaterials，避免同一套颜色写两遍） */
object GlassColors {
    val surface get() = MacMaterials.chrome(Color(0xFF16181D))
    val surfaceLight get() = MacMaterials.chrome(Color(0xFF1C1F27))
    val edgeTop get() = MacMaterials.rimTop
    val edgeBottom get() = MacMaterials.rimBottom
    val sheenTop get() = MacMaterials.sheenTop
    val sheenBottom: Color = Color.Transparent
}

/**
 * 【GlassSurface】玻璃面板：半透明 scrim + 渐变高光边 + 内侧反光 + 柔和阴影。
 * 只在 macOS 上有玻璃效果；其他平台退回不透明的扁平底色（DAW 风格）。
 *
 * @param elevation 阴影层级（见 [Elevations]）
 * @param tone 玻璃深浅：false = 深色材质，true = 稍亮材质
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(MacMaterials.cornerPanel.dp),
    elevation: Dp = Elevations.panel,
    tone: Boolean = false,
    content: @Composable () -> Unit,
) {
    val onMac = MacMaterials.onMac
    val base = if (tone) Color(0xFF1C1F27) else Color(0xFF16181D)
    val fill = if (onMac) MacMaterials.sidebar(base) else Palette.laneBg

    Box(
        modifier = modifier
            // ③ 柔和投影（真实模糊阴影；mac 上才有层级）
            .then(if (onMac && elevation > 0.dp) Modifier.shadow(elevation, shape) else Modifier)
            // ④ 半透明底：让窗口背板的模糊透出来
            .background(fill, shape)
            // ② 内侧反光：顶部一道极淡的白（玻璃厚度感）
            .then(
                if (onMac) Modifier.background(
                    Brush.verticalGradient(
                        colors = listOf(MacMaterials.sheenTop, Color.Transparent),
                        startY = 0f, endY = 900f,
                    ),
                    shape,
                ) else Modifier
            )
            // ① 渐变高光边：上亮下暗（用渐变 Brush 描边，不是单色边 —— 这就是"玻璃边"的关键）
            .then(
                if (onMac) Modifier.border(
                    width = 1.dp,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            MacMaterials.rimTop,
                            MacMaterials.rimSide,
                            MacMaterials.rimBottom,
                        ),
                    ),
                    shape = shape,
                ) else Modifier
            ),
    ) {
        content()
    }
}
