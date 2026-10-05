// 钢琴窗：每个时间槽的简谱按调性换算成绝对音高画成块（位置 = 音高行，长度 = 槽的时值）+ 上下滚轮换音区。
// 用户定死：这里只显示、不能键盘输入（改简谱靠数字键 1-7），行名永远是绝对音高（非 C 调也一样）。
package tuner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll   // 两个八度不够看时上下滚
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed   // 主修饰键+滚轮归时间轴缩放，普通滚轮才是八度窗
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.ExperimentalComposeUiApi

import love.yinlin.compose.ui.text.Text
import tuner.Constants
import tuner.app.Shortcuts
import tuner.app.TunerState
import tuner.model.Timeline
import tuner.model.JIANPU_BASE_PITCH
import tuner.model.jianpuToMidiPitch
import tuner.model.pitchName

// 两个八度 = 24 行。绘制分行、行名标签、滚动夹取三处共用：以前各写一个 24，改行数时必漏一处 → 错位一行。
private const val ROWS = 24

// 叠加不透明度：0.5 → 0.35 是用户实机反馈后调低的（太大谱图抢眼、行分界和音符块看不清）
private const val SPECTROGRAM_ALPHA = 0.35f

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PianoRollView(state: TunerState, modifier: Modifier = Modifier) {
    val timeline = state.timeline
    val audio = state.audio
    val project = state.project

    // 默认音区：取 60+18 让中央 C 落在第 18 行（靠下、上方留 6 行给高八度点）。若从 84 起，中央 C 恰好
    // 掉在窗口外，用户填了简谱却看不到块。必须是 remember 的状态：普通 var 重组就重置（踩过的坑）。
    var topPitch by remember { mutableIntStateOf(JIANPU_BASE_PITCH + 18) }

    // 谱图算好那刻音域范围才确定，这里夹一次保证只显示谱图覆盖的音域
    LaunchedEffect(state.visiblePitchRange) {
        topPitch = clampTopPitch(topPitch, ROWS, state.visiblePitchRange)
    }

    // 270 万格的绘制要几十~两百毫秒，放组合期会卡住第一帧，所以在 Dispatchers.Default 上烤位图。
    // key 里有阈值：拖滑块只重建位图、不重算 FFT，所以拖动是实时的。
    var spectrogramImage by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(state.spectrogram, state.spectrogramThreshold) {
        val spec = state.spectrogram
        spectrogramImage = if (spec == null) null
        else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            buildSpectrogramImage(spec, state.spectrogramThreshold)
        }
    }

    var pressX by remember { mutableStateOf(0f) }
    var pressY by remember { mutableStateOf(0f) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight()               // 高度交给父级的 weight（写死会留死区）
            .clipToBounds()                // 播放线/块跑到边界外时不能盖到隔壁（用户实测报障过）
            .background(Palette.laneBg)
            .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                // 只拦普通滚轮（主修饰键+滚轮归时间轴缩放）。夹在谱图音域内：用户要求"钢琴窗直接不要
                // mel 谱图之外的部分"，那里没数据也没音符可填
                if (!Shortcuts.isPrimary(event.keyboardModifiers.isMetaPressed, event.keyboardModifiers.isCtrlPressed)) {
                    val step = if (change.scrollDelta.y < 0) 6 else -6
                    topPitch = clampTopPitch(topPitch + step, ROWS, state.visiblePitchRange)
                    change.consume()
                }
            }
            // 点击 = 选中块对应的字帧（用户说"钢琴窗上的 note 和字帧是绑定的"）。用户禁止的是在钢琴窗上
            // 改音高 —— 这里一个字都没改，只是选中/定位。
            .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                event.changes.firstOrNull()?.let { pressX = it.position.x; pressY = it.position.y }
            }
            .pointerInput(Unit) {
                detectTapGestures {
                    val width = size.width.coerceAtLeast(1).toFloat()
                    val rowH = size.height / ROWS.toFloat()
                    val frame = timeline.frameAt(pressX, width)
                    // 行号 → 绝对音高：精确命中"同一时间上不同音高"的块
                    val row = (pressY / rowH).toInt().coerceIn(0, ROWS - 1)
                    val pitch = topPitch - row
                    val hit = project.chars.indexOfFirst { ch ->
                        ch.isPlaced && frame >= ch.startFrame && frame < ch.endFrame &&
                            jianpuToMidiPitch(ch.jianpu, ch.jianpuOctave, project.key) == pitch
                    }
                    if (hit >= 0) {
                        state.selectChar(hit)                              // 波形那边同步高亮
                        state.seek(project.chars[hit].startFrame)
                    } else {
                        state.seek(frame)                                   // 没点到块 = 只挪播放线
                    }
                }
            }
    ) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()

        key(timeline.startFrame, timeline.framesPerPixel, state.editRevision, project.key, topPitch, state.showSpectrogram, spectrogramImage) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    onDrawBehind {
                        val w = size.width
                        val h = size.height
                        val rowH = h / ROWS.toFloat()    // 行高随窗口长高
                        val widthF = w   // w 本来就是 Float

                        for (row in 0 until ROWS) {
                            val pitch = topPitch - row   // 顶行最高音，往下逐行降半音
                            val pc = ((pitch % 12) + 12) % 12
                            val isBlack = pc in setOf(1, 3, 6, 8, 10)
                            drawRect(
                                if (isBlack) Palette.pianoBlackRow else Palette.pianoWhiteRow,
                                topLeft = Offset(0f, row * rowH),
                                size = Size(w, rowH)
                            )
                            drawLine(Palette.laneGrid, Offset(0f, row * rowH), Offset(w, row * rowH), 1f)
                            // 八度分界线画在 C 行的【下边界】：用户报障"横白线应该在 B 和 C 之间而不是 C 和 Db 之间"——
                            // 行从上往下音高递减，C 行的下一行才是 B
                            if (pc == 0) {
                                val boundaryY = ((row + 1) * rowH).coerceAtMost(h)
                                drawLine(Palette.rulerTick, Offset(0f, boundaryY), Offset(w, boundaryY), 2f)
                            }
                        }
                        drawLine(Palette.laneGrid, Offset(0f, h), Offset(w, h), 1f)

                        // 谱图衬底画在黑白键行之上、网格与音符块之下。不能改成"谱图在最底层 + 钢琴窗半透明"：
                        // 行背景一半透明后实际渲染色就不等于 Palette 常量色（Skia 的 alpha 混合是线性的），
                        // 而"按行色找钢琴窗"是版式回归测试的锚点。
                        val spec = state.spectrogram
                        val specImg = spectrogramImage
                        if (state.showSpectrogram && spec != null && specImg != null) {
                            drawSpectrogramLayer(
                                spec = spec,
                                image = specImg,
                                topPitch = topPitch,
                                rows = ROWS,
                                startFrame = timeline.startFrame,
                                endFrame = timeline.endFrame(widthF),
                                canvasW = w,
                                canvasH = h,
                                alpha = SPECTROGRAM_ALPHA,
                            )
                        }

                        // 与波形一样的 10 秒竖线
                        val sr = (audio?.format?.sampleRate ?: Constants.DEFAULT_SAMPLE_RATE.toFloat()).toInt()
                        val total = audio?.frames ?: 0L
                        if (total > 0) {
                            val f0 = timeline.startFrame
                            val f1 = timeline.endFrame(widthF)
                            val gridStep = sr.toLong() * 10
                            var gridFrame = (f0 / gridStep) * gridStep
                            while (gridFrame <= f1) {
                                if (gridFrame >= f0) {
                                    val x = timeline.xOf(gridFrame, widthF)
                                    drawLine(Palette.laneGrid, Offset(x, 0f), Offset(x, h), 1f)
                                }
                                gridFrame += gridStep
                            }
                        }

                        // 看到的和听到的必然一致：块的行与播放触发用同一套 jianpuToMidiPitch 换算
                        for ((ci, ch) in project.chars.withIndex()) {
                            if (!ch.isPlaced) continue
                            val jp = jianpuToMidiPitch(ch.jianpu, ch.jianpuOctave, project.key) ?: continue   // 0=休止符/-1=没填：不画
                            val row = topPitch - jp
                            if (row < 0 || row > ROWS - 1) continue   // 不在两个八度窗内 → 不画（滚轮能滚到它）
                            val x0 = timeline.xOf(ch.startFrame, widthF)
                            val x1 = timeline.xOf(ch.endFrame, widthF)
                            if (x1 < 0 || x0 > w) continue
                            val y = row * rowH
                            val sounding = state.isPlaying && state.position >= ch.startFrame && state.position < ch.endFrame
                            val color = when {
                                sounding -> Palette.noteSelected
                                ci == project.selectedChar -> Palette.noteSelected
                                else -> Palette.charPlaced
                            }
                            drawRect(
                                color.copy(alpha = 0.85f),
                                topLeft = Offset(x0, y),
                                size = Size((x1 - x0).coerceAtLeast(2f), rowH - 1f)
                            )
                            // 正在响的画白边（与"选中"的实心亮黄区分）
                            if (sounding) {
                                drawRect(
                                    androidx.compose.ui.graphics.Color.White.copy(alpha = 0.9f),
                                    topLeft = Offset(x0, y),
                                    size = Size((x1 - x0).coerceAtLeast(2f), rowH - 1f),
                                    style = Stroke(width = 1.5f),
                                )
                            }
                        }

                        val px = timeline.xOf(state.position, widthF)
                        drawRect(Palette.playheadGlow, topLeft = Offset(px - 2f, 0f), size = Size(4f, h))
                        drawLine(Palette.playhead, Offset(px, 0f), Offset(px, h), 2f)
                    }
                }
        ) {
        }
        }   // ← key(视窗, 工程版本号, 调性, 八度窗) 结束
        // 行名标签叠加层：用户要求"如果有非 C 调的调性应该显示绝对音高"
        PianoLabels(state, topPitch, boxW, boxH)
    }
}

/** 行名标签（叠加 Text）：每行左边画绝对音高（C4/F4/G#4/Bb4） */
@Composable
private fun PianoLabels(state: TunerState, topPitch: Int, canvasWidth: Float, canvasHeight: Float) {
    Box(Modifier.fillMaxSize()) {
        val rowH = canvasHeight / ROWS.toFloat()
        // 绘制层给的是像素，Modifier.offset 要的是 dp，必须走 LocalDensity 换算：以前写 `(row * rowH + 2).dp`
        // 只在 1 倍缩放的屏幕上凑巧对，系统缩放调到 125%/150% 后行名会一行行往下漂
        val density = LocalDensity.current
        val leftDp = with(density) { 4f.toDp() }
        for (row in 0 until ROWS) {
            val pitch = topPitch - row
            val topDp = with(density) { (row * rowH + 2f).toDp() }
            Box(Modifier.offset(x = leftDp, y = topDp)) {
                Text(
                    text = pitchName(pitch),       // 不管什么调都是绝对音高
                    color = Palette.iconFg.copy(alpha = 0.7f),
                    fontSize = Font.small
                )
            }
        }
    }
}
