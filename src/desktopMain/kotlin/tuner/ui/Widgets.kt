// ============================================
// 【Widgets.kt】小组件：Canvas 画的传输图标 + 通用小方块按钮
// 图标用 Canvas 画三角/竖条，不用字体符号 —— 避免缺字形出"豆腐块"
// ============================================
package tuner.ui

// 借 Canvas：在指定区域内自由绘制（波形/图标都靠它）
import androidx.compose.foundation.Canvas

// 借背景/边框/点击/圆角等修饰
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape

// 借布局容器与内边距
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding

// 借 @Composable 注解
import androidx.compose.runtime.Composable

// 借对齐方式
import androidx.compose.ui.Alignment

// 借 Modifier：摆位/大小/点击等修饰的入口
import androidx.compose.ui.Modifier

// 借裁剪（配合圆角）
import androidx.compose.ui.draw.clip

// 借几何类：Offset = 一个点，Size = 宽高
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size

// 借 Path：画三角形/多边形
import androidx.compose.ui.graphics.Path

// 借字号/长度单位 sp 与 dp
import androidx.compose.ui.unit.dp
// 字号统一走 Font 表（见 Typography.kt），这里不再直接用 .sp

// 借 Rachel 的文字组件（默认吃 Rachel 主题样式）
import love.yinlin.compose.ui.text.Text

// ============================================
// 【TransportIcon】传输条图标：用 Path 画几何图形
// shape = "play"(▶ 三角) / "pause"(‖ 两竖条) / "prev"(◁|) / "next"(|▷)
// ============================================
@Composable
fun TransportIcon(shape: String, modifier: Modifier = Modifier) {   // 用 Canvas 画的传输图标（不用字体符号，避免缺字形出豆腐块）
    Canvas(modifier = modifier) {   // 在给到的尺寸里自由绘制
        val w = size.width          // 画布宽
        val h = size.height         // 画布高
        when (shape) {   // 按图标名分支
            // ▶ 三角形：三个点的 Path，close() 闭合填充
            "play" -> {   // ▶ 播放：一个三角形
                val p = Path().apply {   // Path = 一笔画出来的形状
                    moveTo(w * 0.2f, h * 0.15f)     // 左上
                    lineTo(w * 0.85f, h * 0.5f)     // 右中（尖角）
                    lineTo(w * 0.2f, h * 0.85f)     // 左下
                    close()   // 闭合
                }
                drawPath(p, Palette.playhead)       // 播放键用播放线同款橙色
            }
            // ‖ 两根竖条（暂停）
            "pause" -> {   // ⏸ 暂停：两根竖条
                drawRect(Palette.iconFg, topLeft = Offset(w * 0.2f, h * 0.15f), size = Size(w * 0.22f, h * 0.7f))   // 左边竖条
                drawRect(Palette.iconFg, topLeft = Offset(w * 0.58f, h * 0.15f), size = Size(w * 0.22f, h * 0.7f))   // 右边竖条
            }
            // ◁| 上一个字帧：左三角 + 右竖条
            "prev" -> {                              // ⏮ 上一个：三角形 + 右边一根竖条
                val p = Path().apply {               // Path = 一笔画出来的形状
                    moveTo(w * 0.7f, h * 0.2f)       // 落笔：右上
                    lineTo(w * 0.25f, h * 0.5f)      // 画到正左方中点（三角的尖朝左）
                    lineTo(w * 0.7f, h * 0.8f)       // 画到右下
                    close()                          // 闭合
                }
                drawPath(p, Palette.iconFg)          // 画出三角形
                drawRect(Palette.iconFg, topLeft = Offset(w * 0.78f, h * 0.2f), size = Size(w * 0.1f, h * 0.6f))   // 右边那根竖条
            }
            // |▷ 下一个字帧：左竖条 + 右三角
            "next" -> {                              // ⏭ 下一个：三角形 + 左边一根竖条
                val p = Path().apply {               // Path = 一笔画出来的形状
                    moveTo(w * 0.3f, h * 0.2f)       // 落笔：右上起
                    lineTo(w * 0.75f, h * 0.5f)      // 画到正右方中点（三角的尖）
                    lineTo(w * 0.3f, h * 0.8f)       // 画到右下
                    close()                          // 闭合（回到起点）
                }
                drawPath(p, Palette.iconFg)          // 把三角形画出来
                drawRect(Palette.iconFg, topLeft = Offset(w * 0.12f, h * 0.2f), size = Size(w * 0.1f, h * 0.6f))   // 左边那根竖条
            }
        }
    }
}

// ============================================
// 【ToolChip】通用小方块按钮：传输条/工具栏的按钮都长这样
// selected = true 时橙色高亮边框
// ============================================
@Composable
fun ToolChip(   // 通用小方块按钮（倍速 chip 等）
    text: String,                     // 按钮上的字
    selected: Boolean = false,        // 是否选中
    onClick: () -> Unit,              // 点击事件
    modifier: Modifier = Modifier,
) {
    Box(   // 方块
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))                                            // 圆角
            .background(if (selected) Palette.charSelected.copy(alpha = 0.25f) else Palette.laneBg) // 底色：选中淡橙
            .border(
                width = androidx.compose.ui.unit.Dp(1f),                                // 边框 1dp
                color = if (selected) Palette.charSelected else Palette.laneBorder,     // 选中橙边框
                shape = RoundedCornerShape(6.dp)
            )
            .clickable(onClick = onClick)                                               // 可点
            .padding(horizontal = 10.dp, vertical = 6.dp),                              // 内边距
        contentAlignment = Alignment.Center
    ) {
        Text(   // 文字
            text = text,
            color = if (selected) Palette.charSelected else Palette.iconFg,   // 选中橙 / 普通浅灰
            fontSize = Font.normal
        )
    }
}
