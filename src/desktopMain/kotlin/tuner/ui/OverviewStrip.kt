// ============================================
// 【OverviewStrip.kt】整幅预览窗口（手稿左侧竖条的全宽版）
// 全曲波形 + 可拖视口矩形；拖矩形/点击 = 平移主视窗
// ============================================
package tuner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import tuner.Constants
import tuner.app.TunerState
import tuner.model.Timeline

// ============================================
// 【OverviewStrip】整幅预览：整曲压成一条，中间的亮框 = 主视窗的"取景"
// state  = 全局状态（读 peaks/timeline/position）
// modifier = 外部传尺寸（高度由父 Column 的 weight 分配，宽铺满）
// ============================================
@Composable
fun OverviewStrip(state: TunerState, modifier: Modifier = Modifier) {   // 整幅预览：全曲波形 + 可拖视口矩形
    val peaks = state.peaks   // 峰值金字塔（画波形）
    val timeline = state.timeline   // 共用时间轴（缩放/播放线跨轨对齐）
    val audio = state.audio   // 音频（总帧数/采样率）

    // ============================================
    // 【画布像素尺寸】用 remember 的状态跨重组保存。
    // 为什么不用普通 var：重组后变量会重置；为什么不用顶层 var：那是全局单例，
    // 两个实例会互相污染，而且改它不会触发任何重绘（不是 Compose 状态）。
    // ============================================
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }   // 画布尺寸（点击换算用）

    // 【为什么要用 key 包住绘制层】视窗（Timeline 左边缘 + 每像素帧数）或工程版本号
    // （editRevision，任何一次编辑都会 +1）一变，这段子树整体重建 → 绘制修饰符是新的 → 必然重画。
    // 第一道保险是"工程数据本身可观察"（见 Project.kt）；这里是第二道：
    // "绘制期读状态会不会触发重绘"在不同 Compose 版本上行为不一致（本工程踩过：
    // 暂停时滚轮平移视窗，值变了画面纹丝不动），组合期的 key 依赖登记不挑版本。
    // 【手势层为什么单独一层 Box】拖动视口时工程数据/视窗会变 → key 变化 → 子树重建；
    // 手势挂在被重建的子树上会被取消，所以挂在身份稳定的外层 Box 上。
    Box(   // 手势层 + 底色（身份稳定，不参与重建）
        modifier = modifier
            // 裁剪：Compose 的 Canvas 默认【不裁剪】，播放线/字帧字形跑到边界外时
            // 会直接盖到隔壁的左栏（歌词面板）上 —— 用户实测报障过。
            .clipToBounds()
            // 【画布尺寸】宽度铺满；高度由外部 modifier 的 weight(0.5f) 决定。
            // 这里以前又写了一个 .height(48.dp)，而 Modifier.height 默认会"尊重传入约束"，
            // 于是 Canvas 被压成固定 48dp，父级分配的多余高度全变成空白 —— 四条轨道
            // 各留一截死区，窗口下半屏整个空着（离屏渲染测试照出来的）。
            // 正确做法：高度交给 weight，自己铺满。
            .fillMaxWidth()
            .fillMaxHeight()
            .background(Palette.laneBg)                                   // 轨道底色
            .border(1.dp, Palette.laneBorder)                             // 轨道边框
            // 【记下画布像素尺寸】鼠标换算要用（onSizeChanged 回调像素大小）
            .onSizeChanged { canvasSize = it }
            // 【点击/拖动】点击 = 主视窗跳到该处；拖动 = 平移主视窗
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    // 点击处 → 帧 → 主视窗中心对准它
                    val frame = (offset.x / size.width.toFloat() * (audio?.frames ?: 0L)).toLong()
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    timeline.setStart(frame - timeline.spanFrames(width) / 2, width)
                }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    // 拖动：拖到哪主视窗就跟到哪（整曲范围 → 帧位置）
                    val frame = (change.position.x / size.width.toFloat() * (audio?.frames ?: 0L)).toLong()
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    timeline.setStart(frame - timeline.spanFrames(width) / 2, width)
                }
            }
    ) {
    key(timeline.startFrame, timeline.framesPerPixel, state.editRevision) {
    Canvas(   // 画布（只负责画，不接手势）
        modifier = Modifier
            .fillMaxSize()
            // 【波形层】drawWithCache：只随状态变化重算，不随播放线每帧重画
            .drawWithCache {
                onDrawBehind {
                    val w = size.width               // 画布宽（像素）
                    val h = size.height              // 画布高（像素）
                    val total = audio?.frames ?: 0L  // 全曲总帧数
                    if (peaks != null && total > 0) {
                        // 每个像素列对应一段帧范围，查峰值画竖线
                        val framesPerPx = total / w
                        for (x in 0 until w.toInt()) {
                            val f0 = (x * framesPerPx).toLong()
                            val f1 = ((x + 1) * framesPerPx).toLong().coerceAtMost(total)
                            val (mn, mx) = peaks.query(f0, f1)
                            // 采样值（±32768）→ 像素 y：中线在中间，min 往上、max 往下
                            val yTop = h / 2f * (1f + mn / 32768f)
                            val yBot = h / 2f * (1f + mx / 32768f)
                            drawLine(
                                Palette.waveDim,     // 暗一点的波形（整幅预览不抢细节轨的视线）
                                Offset(x.toFloat(), yTop),
                                Offset(x.toFloat(), yBot.coerceAtLeast(yTop + 0.5f)),   // 至少 0.5px 才画得出
                                strokeWidth = 1f
                            )
                        }
                        // 中线
                        drawLine(Palette.waveCenter, Offset(0f, h / 2f), Offset(w, h / 2f), 1f)
                    }
                    // 【视口矩形】主视窗在整曲中的位置（亮橙半透明框）
                    // 只在"视窗比整曲窄"时才填色：启动时整曲一屏，视口=整条，
                    // 填色会把整条概览染成一片橙（实测就是一条大橙带，看着像 bug）
                    val widthPx = w
                    val span = timeline.spanFrames(widthPx)      // 主视窗现在显示多少帧
                    // 视口左边缘在整曲的哪个比例处 → 乘以宽度 = 画在哪个像素
                    val vx0 = timeline.startFrame.toFloat() / (total.coerceAtLeast(1)) * w
                    val vx1 = (timeline.startFrame + span).toFloat() / (total.coerceAtLeast(1)) * w
                    val vw = (vx1 - vx0).coerceAtLeast(2f)       // 视口宽度（至少 2px 才看得见）
                    if (vw < w * 0.98f) {
                        // 视窗比整曲窄时才填色（整曲一屏时填色会把整条染橙，看着像 bug）
                        drawRect(
                            Palette.playheadGlow,
                            topLeft = Offset(vx0, 0f),
                            size = Size(vw, h)
                        )
                    }
                    // 视口边框：亮橙细线（不管缩放多少都画，给"你在这"的参照）
                    // 视口边框：亮橙细线
                    drawRect(
                        Palette.playhead,               // 视口边框：亮橙细线
                        topLeft = Offset(vx0, 0f),
                        size = Size(vw, h),
                        style = Stroke(width = 1f)      // 空心（只描边不填充）
                    )
                    // 【播放线】整幅里也画一条
                    val px = state.position.toFloat() / (total.coerceAtLeast(1)) * w
                    drawLine(Palette.playhead, Offset(px, 0f), Offset(px, h), 2f)
                }
            }
    ) {
        // 【空绘制】真正的绘制都在上面 drawWithCache 的 onDrawBehind 里
    }
    }   // ← key(视窗, 工程版本号) 结束
    }   // ← 手势层 Box 结束
}

