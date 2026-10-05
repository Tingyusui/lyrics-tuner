// 主波形轨（标尺 + 波形 + 字帧"小房子"+ 播放线 + 全部鼠标手势）。文字标签/命中判定在 CharFrameOverlay.kt，
// 手势语义在 WaveformGestures.kt —— 本文件只管画和转发事件。
package tuner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
// isSecondaryPressed / isAltPressed 是桌面扩展函数，必须显式 import 才能用
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.ExperimentalComposeUiApi
import tuner.Constants
import tuner.app.Shortcuts
import tuner.app.TunerState
import tuner.model.Timeline

// 抖动过滤阈值 DRAG_JITTER_PX 的唯一来源在 WaveformGestures.kt（两处共用，别再复制）。

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun WaveformView(state: TunerState, modifier: Modifier = Modifier) {
    val peaks = state.peaks
    val timeline = state.timeline
    val audio = state.audio
    val project = state.project

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val density = LocalDensity.current

    /** 点击判定用的字形半宽（和绘制层同一套几何） */
    fun glyphHalfW(): Float {
        val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
        val trackTop = rulerPx
        val trackH = (canvasSize.height - trackTop).coerceAtLeast(1f)
        return CharGlyph.hitHalfWidth(trackTop + 2f, trackTop + trackH * 0.24f)
    }

    /**
     * "小房子"的 y 范围。导入 QRC 后字帧首尾相接铺满整首，短字帧的字形区比它自己还宽、互相盖住，
     * 光靠 x 分不出"点在字帧上"还是"空白"，单击定位会整个失效。
     * 所以上/下房子那两带算"操作区"（单击 = 选中），中间波形区一律算空白（单击 = 定位 / 拖动 = 擦洗）。
     */
    fun yOnHouse(y: Float): Boolean {
        val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
        val bottom = (canvasSize.height - 2f).coerceAtLeast(rulerPx + 2f)
        val g = CharGlyph.of(rulerPx + 2f, bottom)
        return y in g.sqTopY..g.topApexY || y in g.botApexY..g.botSqBotY
    }

    val gestures = remember { WaveformGestures() }
    // 右键删除要过"干净点击"判定：macOS 触控板双指轻点就是右键，缩放/滚动收尾带出的轻点会误删字帧
    val clickGuard = remember { CleanClickGuard() }

    // 用 BoxWithConstraints 而不是普通 Box：onSizeChanged 是布局阶段才回调的，第一帧组合时尺寸还是 0×0，
    // 叠加文字层会算出 4px 的字；constraints 在组合期就可用，第一帧就对。
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight()               // 高度交给父级的 weight（写死会留死区）
            // Compose 的 Canvas 默认不裁剪，播放线/字形跑到边界外会盖到隔壁左栏（歌词面板）上
            .clipToBounds()
            .background(Palette.laneBg)
            .onSizeChanged {
                canvasSize = it
                state.trackWidthPx = it.width.toFloat()   // ←/→ 切字帧时要用它把选中项滚进可视区
            }
    ) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()
        // key 是"改了数据界面不刷新"的第二道保险：drawWithCache 在"绘制期读状态要不要重算"上不挑版本，
        // 组合期的 key 依赖登记才是确定有效的。手势层必须身份稳定、单独一层 Box —— 拖动时每次移动都改
        // editRevision，挂在被重建子树上的 pointerInput 会让拖到一半的协程被取消。播放时 key 不变，不重建。
        Box(
            Modifier
                .fillMaxSize()
                .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    // 任何滚动/缩放都要告诉守卫：作废候选的右键删除
                    clickGuard.onScroll(System.currentTimeMillis())
                    val scroll = change.scrollDelta
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    if (Shortcuts.isPrimary(event.keyboardModifiers.isMetaPressed, event.keyboardModifiers.isCtrlPressed)) {
                        // 主修饰键+滚轮 = 缩放，锚在鼠标 x；mac 上 Control+滚轮是系统缩放，不归我们
                        timeline.zoomAt(change.position.x, if (scroll.y < 0) 1.2 else 1 / 1.2, width)
                    } else {
                        timeline.panBy(scroll.y * width * 0.1f, width)
                    }
                    change.consume()
                }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val width = canvasSize.width.coerceAtLeast(1).toFloat()
                        val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
                        gestures.onTap(state, offset, width, rulerPx, glyphHalfW(), ::yOnHouse)
                    }
                }
                // detectTapGestures 的回调里拿不到修饰键，所以 Press 里先记下（Press 在 tap 之前先到）
                .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                    event.changes.firstOrNull()?.let {
                        clickGuard.onPress(it.position.x, it.position.y, secondary = event.buttons.isSecondaryPressed)
                        gestures.onPress(
                            alt = event.keyboardModifiers.isAltPressed,
                            // mac 上不能用 Control：Control+左键会被系统翻成右键 = 删字帧，想"只选中"结果删了
                            primary = Shortcuts.isPrimary(
                                event.keyboardModifiers.isMetaPressed,
                                event.keyboardModifiers.isCtrlPressed,
                            ),
                            x = it.position.x,
                            y = it.position.y,
                        )
                    }
                }
                // 右键不"按下就删"（那曾让"缩放"变成"删字帧"）：按下只记候选，抬起时确认为干净点击才删
                .onPointerEvent(PointerEventType.Release, PointerEventPass.Initial) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    if (clickGuard.onRelease(System.currentTimeMillis(), change.position.x, change.position.y)) {
                        val width = canvasSize.width.coerceAtLeast(1).toFloat()
                        gestures.onRightPress(state, change.position.x, width, glyphHalfW())
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = {
                            val width = canvasSize.width.coerceAtLeast(1).toFloat()
                            val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
                            gestures.onDragStart(state, width, rulerPx, glyphHalfW(), ::yOnHouse)
                        },
                        onDrag = { change, _ ->
                            val width = canvasSize.width.coerceAtLeast(1).toFloat()
                            gestures.onDrag(state, change.position.x, width)
                        },
                        onDragEnd = {
                            gestures.onDragEnd()
                        }
                    )
                }
        ) {
        key(timeline.startFrame, timeline.framesPerPixel, state.editRevision) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    onDrawBehind {
                        val w = size.width
                        val h = size.height
                        val total = audio?.frames ?: 0L
                        val widthF = w   // w 本来就是 Float

                        // 顶部标尺带：点/拖这里只挪播放线，不建字帧；下面内容整体下移这块高度
                        val rulerPx = Constants.RULER_HEIGHT.dp.toPx()
                        val trackTop = rulerPx
                        val trackH = (h - trackTop).coerceAtLeast(1f)

                        drawRect(
                            Palette.rulerBg,
                            topLeft = Offset(0f, 0f),
                            size = Size(w, rulerPx)
                        )
                        val sr1 = (audio?.format?.sampleRate ?: Constants.DEFAULT_SAMPLE_RATE.toFloat()).toInt()
                        if (total > 0) {
                            val step = sr1.toLong() * 10             // 每 10 秒一个刻度
                            var gf = (timeline.startFrame / step) * step   // 视窗左边往前第一个整格
                            val right = timeline.endFrame(widthF)
                            while (gf <= right) {
                                if (gf >= timeline.startFrame) {
                                    val x = timeline.xOf(gf, widthF)
                                    drawLine(Palette.rulerTick, Offset(x, 0f), Offset(x, rulerPx), 1f)
                                }
                                gf += step
                            }
                        }
                        drawLine(Palette.rulerTick, Offset(0f, rulerPx), Offset(w, rulerPx), 1f)

                        if (peaks != null && total > 0) {
                            val f0 = timeline.startFrame
                            val f1 = timeline.endFrame(widthF)
                            val span = (f1 - f0).coerceAtLeast(1)
                            // 常量提到循环外：w/span 只算一次，别在 1440 列里各算一遍
                            val framesPerPx = span.toDouble() / w
                            // 用户要求"波形图分辨率足够高（可以做动态加载）"：金字塔最细是 256 帧/块，
                            // 每像素代表的帧数少于 128 时一列覆盖不到半块、画出来全是重复台阶，这时改走 queryExact
                            // 直接扫原始采样（只有放大到这个程度才扫，平时零开销）。
                            val exact = framesPerPx < 128.0
                            for (x in 0 until w.toInt()) {
                                val a = f0 + (x * framesPerPx).toLong()
                                val b = (f0 + ((x + 1) * framesPerPx).toLong()).coerceAtMost(f1)
                                val (mn, mx) = if (exact) peaks.queryExact(a, b) else peaks.query(a, b)
                                // 波形铺满标尺以下的整块轨道区：字帧是盖在波形上的切割线
                                val zoneTop = trackTop
                                val zoneH = trackH
                                // 采样值（±32768）→ 像素 y：中线在中间，min 往上、max 往下
                                val yTop = zoneTop + zoneH / 2f * (1f + mn / 32768f)
                                val yBot = zoneTop + zoneH / 2f * (1f + mx / 32768f)
                                drawLine(
                                    Palette.wave,
                                    Offset(x.toFloat(), yTop),
                                    Offset(x.toFloat(), yBot.coerceAtLeast(yTop + 0.5f)),   // 至少 0.5px 才画得出
                                    1f
                                )
                            }
                            val midY = trackTop + trackH / 2f
                            drawLine(Palette.waveCenter, Offset(0f, midY), Offset(w, midY), 1f)
                        }

                        if (total > 0) {
                            val f0 = timeline.startFrame
                            val f1 = timeline.endFrame(widthF)
                            val gridStep = sr1.toLong() * 10          // 每 10 秒一条网格竖线
                            var gridFrame = (f0 / gridStep) * gridStep
                            while (gridFrame <= f1) {
                                if (gridFrame >= f0) {
                                    val x = timeline.xOf(gridFrame, widthF)
                                    drawLine(Palette.laneGrid, Offset(x, trackTop), Offset(x, h), 1f)
                                }
                                gridFrame += gridStep
                            }
                        }

                        // 字帧 = 盖在整条波形区上的"小房子"：上房子装歌词字、下房子是镜像装简谱，竖线 = 开始发声那一瞬
                        val g = CharGlyph.of(trackTop + 2f, h - 2f)

                        // 选中提示第一层（用户要求"选中字帧要有 ui 提示"）：高亮柱 + 亮黄旗标。
                        // 必须【先画】—— 它得垫在所有字形下面，不然会盖住旁边的字。
                        val selIdx = project.selectedChar
                        val selChar = selIdx?.let { project.chars.getOrNull(it) }
                        if (selChar != null && selChar.isPlaced) {
                            val sx = timeline.xOf(selChar.startFrame, widthF)
                            val bandHalf = g.halfW + 8f
                            drawRect(
                                Palette.charSelected.copy(alpha = 0.16f),
                                topLeft = Offset(sx - bandHalf, 0f),
                                size = Size(bandHalf * 2f, h)
                            )
                            drawRect(
                                Palette.charSelected.copy(alpha = 0.45f),
                                topLeft = Offset(sx - bandHalf, 0f),
                                size = Size(bandHalf * 2f, h),
                                style = Stroke(width = 1f)
                            )
                            val flag = Path().apply {
                                moveTo(sx - 7f, rulerPx - 13f)
                                lineTo(sx + 7f, rulerPx - 13f)
                                lineTo(sx, rulerPx - 2f)
                                close()
                            }
                            drawPath(flag, Palette.charFlag)
                        }

                        for ((i, ch) in project.chars.withIndex()) {
                            if (!ch.isPlaced) continue
                                            val x = timeline.xOf(ch.startFrame, widthF)
                            val xEnd = timeline.xOf(ch.endFrame, widthF)
                            // 不在视野内跳过（用字形半宽留余量，别让边缘的字闪现）
                            if (xEnd < -g.halfW || x > w + g.halfW) continue
                            val selected = i == project.selectedChar
                            val color = if (selected) Palette.charSelected else Palette.charPlaced
                                            val strokeW = if (selected) 2.5f else 1.5f
                            val topFill = if (selected) 0.38f else 0.22f

                            drawLine(
                                color,
                                Offset(x, g.topApexY),
                                Offset(x, g.botApexY),
                                if (selected) 3f else 2f
                            )

                            // 必须是【一笔画】的 Path：用户要求正方形和三角形共用的那条底边不许画出来，
                            // 用 drawRect 会把四条边都画上，那条共用边就成了五边形内部的横线。
                            //（下房子同理，不再重复）
                            val topHouse = Path().apply {
                                moveTo(x - g.halfW, g.sqTopY)
                                lineTo(x + g.halfW, g.sqTopY)
                                lineTo(x + g.halfW, g.sqBotY)
                                lineTo(x, g.topApexY)
                                lineTo(x - g.halfW, g.sqBotY)
                                close()
                            }
                            drawPath(topHouse, color.copy(alpha = topFill))
                            drawPath(topHouse, color, style = Stroke(strokeW))

                            val botHouse = Path().apply {
                                moveTo(x - g.halfW, g.botSqBotY)
                                lineTo(x + g.halfW, g.botSqBotY)
                                lineTo(x + g.halfW, g.botSqTopY)
                                lineTo(x, g.botApexY)
                                lineTo(x - g.halfW, g.botSqTopY)
                                close()
                            }
                            // 填充更淡：它是容器（装简谱数字 + 高低八度点）
                            drawPath(botHouse, color.copy(alpha = if (selected) 0.20f else 0.10f))
                            drawPath(botHouse, color.copy(alpha = 0.85f), style = Stroke(strokeW))

                            // 八度点在这里画圆（数字由 Text 叠加层画）。用户用 ↑/↓ 直接改八度点，所以数字空着
                            // 也要画，只是淡一点表示"音区已记下、数字待填"
                            val dotYs = g.jianpuDotYs(ch.jianpuOctave)
                            val dotAlpha = if (ch.jianpu < 0) 0.55f else 1f
                            for (dy in dotYs) {
                                drawCircle(
                                    color.copy(alpha = dotAlpha),
                                    radius = g.jianpuDotR,
                                    center = Offset(x, dy)
                                )
                            }

                            // 时值横线：字形只标"开始"那一瞬，唱多久靠它表示；拖左右边缘改边界需要看得见范围
                            val spanW = (xEnd - x).coerceAtLeast(2f)
                            drawLine(
                                color.copy(alpha = if (selected) 0.9f else 0.45f),
                                Offset(x, g.midY),
                                Offset(x + spanW, g.midY),
                                if (selected) 2f else 1f
                            )
                                            drawLine(
                                color.copy(alpha = if (selected) 0.9f else 0.45f),
                                Offset(x + spanW, g.midY - 4f),
                                Offset(x + spanW, g.midY + 4f),
                                if (selected) 2f else 1.5f
                            )
                        }

                        val px = timeline.xOf(state.position, widthF)
                        drawRect(Palette.playheadGlow, topLeft = Offset(px - 2f, 0f), size = Size(4f, h))
                        drawLine(Palette.playhead, Offset(px, 0f), Offset(px, h), 2f)
                    }
                }
        ) {
        }
        }   // ← key(视窗左边缘, 每像素帧数, 工程版本号) 结束
        }   // ← 手势层 Box 结束
        // 字帧文字走叠加组合层（Canvas 里画中文麻烦），尺寸用组合期就拿到的
        CharLabels(state, timeline, boxW, boxH)
    }
}
