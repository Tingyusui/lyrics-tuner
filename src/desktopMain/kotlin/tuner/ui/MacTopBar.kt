// ============================================
// 【MacTopBar.kt】macOS 版标题栏：左上角那三个"红黄绿"（交通灯）
//
// 【为什么要单独做一套】用户 2026-10-03 报："为什么没有实现 Mac 的 UI？尤其那个左上角三个点。"
// 查清楚的事实（别再来回猜）：
//   · Rachel 3.6.1 的窗口是【无边框 + 透明】—— PlatformApplication.desktop.kt 里
//     `undecorated = true, transparent = true` 是**写死的**，所以拿不到系统原生的红黄绿按钮。
//     那个开关在上游框架里，下游改不了（也没有第二个窗口可供替换）。
//   · 但"标题栏长什么样"正是框架留给下游的扩展点：`TopBar(controller, onExit)` 是 protected open，
//     框架自己也在用同一个插槽（DefaultTopBar），双击标题栏最大化/拖拽移动都由框架的 DragArea 提供。
//   · 所以：原生按钮=做不到（框架限制）；macOS 观感=下游该做，这里自绘一套。
//
// 【和 DefaultTopBar 的关系】不是"全平台都改成苹果样"——那在 Windows 上反而更不原生。
// Main.kt 里按 love.yinlin.platform.platform 二选一：
//   macOS → 本文件（左上角三个点）；Windows/Linux → 框架默认（右上角最小化/最大化/关闭）。
//
// 【度量照 macOS 的习惯来，不拍脑袋】
//   · 圆点直径 12dp、圆心间距 20dp（12 + 8 的间隙）、第一个点左边距 14dp
//   · 颜色：#FF5F57 关闭 / #FEBC2E 最小化 / #28C840 缩放(最大化)
//   · 窗口失焦时三个点变成灰的（macOS 就是这样，不是装饰）
//   · 平时是干净的三个圆点；鼠标移上去才浮现字形（× − ⤢）
//   · 标题居中显示（macOS 习惯），右侧留出与灯组等宽的空档，标题才是真居中
// ============================================
package tuner.ui

// 借 Compose 基础：容器/背景/圆角/点击/画布
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape

// 借状态与重组
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

// 借对齐/修饰符/实验 API 标记
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow

// 借几何与绘制（字形是画出来的，不是贴图：任意缩放都清晰）
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

// 借鼠标进出事件（悬停才显示字形）—— 本工程别处已在用同一个 API（PianoRollView/PitchKeyframeTrack）
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent

// 借"窗口是否在前台"（失焦时三个点变灰）—— 离屏渲染环境里恒为 true
import androidx.compose.ui.platform.LocalWindowInfo

// 借长度单位
import androidx.compose.ui.unit.dp

// 借 Rachel 的主题与窗口控制（controller 是框架给下游的窗口控制口：minimize / toggleMaximize）
import love.yinlin.compose.Theme
import love.yinlin.compose.WindowController

// 借 bold：Rachel 的 TextStyle.bold 是 love.yinlin.compose 包里的【扩展属性】，
// 框架自己的 DefaultTopBar 在同一个包里所以不用 import，我们在别的包，必须显式 import
import love.yinlin.compose.bold
import love.yinlin.compose.ui.container.ThemeContainer
import love.yinlin.compose.ui.text.SimpleEllipsisText

// 【三个圆点的颜色】照着 macOS 的取值（别调"更好看的色"，那就不像 macOS 了）
private val MAC_CLOSE = Color(0xFFFF5F57)   // 关闭（红）
private val MAC_MIN = Color(0xFFFEBC2E)   // 最小化（黄）
private val MAC_ZOOM = Color(0xFF28C840)   // 缩放/最大化（绿）

// 【失焦时的灰】窗口不在前台时三个点统一变灰（macOS 的行为）
private val MAC_IDLE = Color(0xFF5A5F6A)   // 借用 Palette.charUnplaced 的灰，深色顶栏上看得清

// 【几何】macOS 的圆点直径/间隙（dp）
private val DOT_SIZE = 12.dp   // 圆点直径
private val DOT_GAP = 8.dp   // 圆点之间的间隙（所以圆心间距 = 20dp）

// 【灯组总宽】= 12×3 + 8×2 = 52dp。右侧要留同样宽的空档，标题才是"真居中"（而不是被灯组挤偏）
private val LIGHTS_WIDTH = DOT_SIZE * 3 + DOT_GAP * 2

// 【字形类型】三个点各自要画的小符号
private enum class TrafficGlyph { CLOSE, MINIMIZE, ZOOM }

// ============================================
// 【MacTopBar】macOS 版标题栏本体
// 背景/内边距/标题字号都沿用框架 DefaultTopBar 那一套（Theme），
// 只有"窗口按钮放左边 + 长成圆点"这一点是按 macOS 改的 —— 这样和 Windows/Linux 版只是布局差异，
// 不会出现"两个平台像两个软件"的割裂感。
// ============================================
@Composable
fun MacTopBar(controller: WindowController, onExit: () -> Unit) {
    // ============================================
    // 【工作软件的顶栏（2026-10-05 升级）】用户："这种工作软件的顶栏设计你懂吧，这个 mac 独一份。"
    // 三层 mac 观感（都在 ui/GlassSurface.kt 里）：
    //   ① 液态玻璃材质：半透明底 + 顶部高光描边 + 内侧反光（不是不透明的色块）
    //   ② 阴影层级：顶栏是最高一层（Elevations.toolbar）—— 下面的内容"沉"在它后面
    //   ③ 底部一条发丝分隔线（工作软件顶栏与内容区的界限，玻璃边的高光感）
    // ============================================
    val backgroundColor = Theme.color.primaryContainer
    val bgBrush = remember(backgroundColor) {
        Brush.verticalGradient(colors = listOf(backgroundColor.copy(alpha = 0.75f), backgroundColor))
    }
    // 【窗口是否在前台】失焦时三个点变灰 —— 这条让"这个窗口能不能接收操作"一眼可见
    val focused = LocalWindowInfo.current.isWindowFocused

    // ============================================
    // 【★ 最大化 → 内容圆角归零（修"最大化/还原后圆角不跟着变"）】
    // 框架在最大化时会关掉它自己的圆角裁剪（窗口本身变直角），我们内容的圆角也必须同步归零，
    // 否则四个角上露出"圆角缺口"。为什么挂在这里：MacTopBar 始终被组合（它就是顶栏）、
    // 且拿得到 controller —— TunerScreen 只有 state，够不着窗口状态；
    // 读 controller.maximize 就订阅了它的变化（最大化/还原都会走到这里）。
    // ============================================
    val maximized = controller.maximize
    LaunchedEffect(maximized) {
        MacMaterials.syncCornerForMaximize(maximized)
    }

    ThemeContainer {
        Column {   // 顶栏本体 + 底部分隔线（Column 是为了分隔线在阴影之外）
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    // ① 阴影层级：顶栏是最高一层（真实模糊阴影，内容区"沉"在它后面）
                    .shadow(Elevations.toolbar, RoundedCornerShape(0.dp))
                    // ② 液态玻璃材质：半透明 + 顶部高光描边 + 内侧反光
                    .background(GlassColors.surface)
                    .background(
                        Brush.verticalGradient(
                            listOf(GlassColors.edgeTop, GlassColors.edgeBottom, GlassColors.edgeBottom)
                        )
                    )
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(GlassColors.sheenTop, GlassColors.sheenBottom),
                            startY = 0f, endY = Float.POSITIVE_INFINITY,
                        )
                    )
                    // ③ 玻璃边：顶部一条 1px 高光（macOS 窗口顶部那条"反光"）
                    .background(
                        Brush.verticalGradient(listOf(GlassColors.edgeTop, Color.Transparent)),
                        RoundedCornerShape(topStart = 0.dp, topEnd = 0.dp),
                    )
                    .padding(Theme.padding.value9),
            ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // ① 左上角：三个圆点（关闭 / 最小化 / 缩放）
            TrafficLights(controller = controller, focused = focused, onExit = onExit)

            // ② 中间：标题（居中，macOS 习惯）
            // begin: 用 weight 撑满中间，标题在中间区域居中；右侧再用等宽 Spacer 抵消灯组，才是整条顶栏的真居中
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                SimpleEllipsisText(text = controller.title, style = Theme.typography.v7.bold)
            }
            Spacer(modifier = Modifier.width(LIGHTS_WIDTH))
        }
            }   // Box（顶栏本体）
            // ④ 底部发丝分隔线：顶栏与内容区的界限（玻璃边高光感，macOS 窗口顶部那条"反光"的对面）
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Brush.horizontalGradient(listOf(Color.Transparent, GlassColors.edgeTop, Color.Transparent)))
            )
        }   // Column（顶栏 + 分隔线）
    }
}

// ============================================
// 【TrafficLights】三个圆点 + 悬停显示字形
// 【为什么悬停状态挂在这一层】macOS 是"鼠标进到这三个点里的任意一个，三个字形同时出现"，
// 所以判定必须挂在【整组】上，而不是每个点各判各的（各判各的会出现"只有当前那个显示字形"的怪样子）。
// ============================================
@OptIn(ExperimentalComposeUiApi::class)   // onPointerEvent 是桌面端的实验 API（本工程别处也在用）
@Composable
private fun TrafficLights(controller: WindowController, focused: Boolean, onExit: () -> Unit) {
    var hovered by remember { mutableStateOf(false) }   // 鼠标是否停在这组圆点上
    Row(
        modifier = Modifier
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false },
        horizontalArrangement = Arrangement.spacedBy(DOT_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrafficDot(
            color = if (focused) MAC_CLOSE else MAC_IDLE,   // 失焦统一变灰
            glyph = TrafficGlyph.CLOSE,
            showGlyph = hovered,
            onClick = onExit,   // 关闭：走框架给的 onExit（和右上角那个 × 同一条路）
        )
        TrafficDot(
            color = if (focused) MAC_MIN else MAC_IDLE,
            glyph = TrafficGlyph.MINIMIZE,
            showGlyph = hovered,
            onClick = { controller.minimize = true },   // 最小化：框架的 WindowController 字段
        )
        TrafficDot(
            color = if (focused) MAC_ZOOM else MAC_IDLE,
            glyph = TrafficGlyph.ZOOM,
            showGlyph = hovered,
            onClick = controller::toggleMaximize,   // 缩放：最大化 ↔ 还原（框架自带，和双击标题栏同一个方法）
        )
    }
}

// ============================================
// 【TrafficDot】单个圆点
// 不走 Rachel 的 Icon/Button：那些自带主题色与涟漪，而这三个点是"系统外观"级别的元素，
// 颜色/大小/字形都必须精确（红黄绿是 macOS 的固定色，不能被主题覆盖）。
// ============================================
@Composable
private fun TrafficDot(color: Color, glyph: TrafficGlyph, showGlyph: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(DOT_SIZE)   // 12dp 圆
            .clip(CircleShape)
            .background(color)
            // 【点掉涟漪】macOS 的交通灯没有任何按下动画；indication = null 才是原样
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (showGlyph) {
            // 字形画在 12dp 的画布上（几何按比例写，缩放不会糊）
            Canvas(modifier = Modifier.size(DOT_SIZE)) { drawTrafficGlyph(glyph) }
        }
    }
}

// ============================================
// 【drawTrafficGlyph】三个字形（× − ⤢）
// 用深色半透明画（macOS 的字形是黑色 ~50% 压在彩色圆点上，不是纯黑也不是白色）。
// ============================================
private fun DrawScope.drawTrafficGlyph(glyph: TrafficGlyph) {
    val ink = Color(0x8C000000)                                   // 字形颜色：黑 55%
    val w = size.width
    val h = size.height
    val stroke = Stroke(width = w * 0.11f, cap = StrokeCap.Round)   // 线宽随圆点尺寸走

    when (glyph) {
        // ×：两条对角线（只画中间 40% 那段，太长了像叉号贴边）
        TrafficGlyph.CLOSE -> {
            drawLine(ink, Offset(w * 0.32f, h * 0.32f), Offset(w * 0.68f, h * 0.68f), stroke.width, StrokeCap.Round)
            drawLine(ink, Offset(w * 0.68f, h * 0.32f), Offset(w * 0.32f, h * 0.68f), stroke.width, StrokeCap.Round)
        }
        // −：一条横线
        TrafficGlyph.MINIMIZE -> {
            drawLine(ink, Offset(w * 0.30f, h * 0.50f), Offset(w * 0.70f, h * 0.50f), stroke.width, StrokeCap.Round)
        }
        // ⤢：两个对角的小三角（macOS 的"缩放"就是这个形状，不是加号）
        TrafficGlyph.ZOOM -> {
            val tr = Path().apply {
                moveTo(w * 0.70f, h * 0.30f)   // 右上角
                lineTo(w * 0.70f, h * 0.52f)
                lineTo(w * 0.48f, h * 0.30f)
                close()
            }
            val bl = Path().apply {
                moveTo(w * 0.30f, h * 0.70f)   // 左下角
                lineTo(w * 0.30f, h * 0.48f)
                lineTo(w * 0.52f, h * 0.70f)
                close()
            }
            drawPath(tr, ink)
            drawPath(bl, ink)
        }
    }
}
