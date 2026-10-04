// ============================================
// 【PianoRollView.kt】钢琴窗（手稿中下面板）
//
// 【职责只有显示】用户原话："钢琴窗里的音符块是不能键盘输入的，只负责显示字帧上的简谱"
//   · 每个时间槽 → 简谱（1-7 + 八度点）按【调性】换算成绝对音高 → 画成一个块
//   · 块的位置 = 音高所在行；块的长度 = 槽的时值 [startFrame, endFrame]
//   · 所以"看到的"和"听到的"必然一致（播放触发用的就是同一套换算，见 Project.jianpuToMidiPitch）
//
// 【两个八度 + 上下滚动】用户要求："窗口大一些，让钢琴窗能显示两个八度，并支持上下鼠标滚动"
//   · 显示两个八度（24 行）；滚轮上下滚 = 移动显示的八度窗（一次 6 个半音，平滑）
//   · 行名 = 绝对音高（如 C4/F4/G#4/Bb4）—— 不管什么调，这里显示的都是【绝对音高】
//
// 【为什么不能键盘输入/点击加音】简谱是这个槽的音高（内容），输入靠键盘 1-7（下房子）
//   或者在波形上选中槽再按数字 —— 钢琴窗只是那张"显示 melody 的表"，不是输入面。
// ============================================
package tuner.ui

// 借 Canvas：在指定区域内自由绘制
import androidx.compose.foundation.Canvas

// 借背景修饰
import androidx.compose.foundation.background

// 借布局
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll   // 两个八度不够看时上下滚

// 借状态与组合
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

// 借修饰与几何
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke

// 借手势检测：点击（点块 = 选中它对应的字帧）
import androidx.compose.foundation.gestures.detectTapGestures

// 借桌面指针事件（滚轮上下滚 = 移动八度窗；点击 = 选中块）
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed   // Ctrl+滚轮归时间轴缩放，普通滚轮才是八度窗

// 借像素尺寸与文字
// 借 LocalDensity：像素 → dp 的换算器（行名标签定位必须换算，不能把 px 当 dp 用）
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
// 字号统一走 Font 表（见 Typography.kt），这里不再直接用 .sp
import androidx.compose.ui.ExperimentalComposeUiApi

import love.yinlin.compose.ui.text.Text
import tuner.Constants
import tuner.app.Shortcuts
import tuner.app.TunerState
import tuner.model.Timeline
import tuner.model.JIANPU_BASE_PITCH
import tuner.model.jianpuToMidiPitch
import tuner.model.pitchName

// ============================================
// 【显示几行】一个八度 12 个半音，用户要求显示【两个八度】→ 24 行。
// 做成常量：绘制层（分行）、标签层（画行名）、滚动夹取 三处都要用它。
// 以前三处各写一个 24，改行数时必然漏掉一处 → 行名和行块错位一行（很难查）。
// ============================================
private const val ROWS = 24   // 钢琴窗显示 24 行 = 两个八度

// 【谱图叠加的不透明度】用户要"谱图衬在钢琴窗上"，后又要求"透明度有点高，降一点"：
//   太大 → 谱图太抢眼，行分界和音符块看不清；太小 → 白做了。
//   0.5 → 0.35 是用户实机反馈后调低的（现在谱图更像"淡淡的底纹"，读谱不受干扰）。
// （黑白键行保持不透明 —— 原因见绘制处那段"为什么不是谱图在最底层"的说明）
private const val SPECTROGRAM_ALPHA = 0.35f   // 谱图叠加在钢琴窗上的不透明度（用户要求调低）

// ============================================
// 【PianoRollView】钢琴窗：显示每个时间槽的简谱音高（两个八度 + 上下滚动）
// ============================================
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PianoRollView(state: TunerState, modifier: Modifier = Modifier) {   // 钢琴窗：显示简谱的绝对音高
    val timeline = state.timeline                 // 共用时间轴（缩放/播放线对齐）
    val audio = state.audio                       // 音频（网格要用采样率）
    val project = state.project                   // 工程（时间槽 + 调性）

    // ============================================
    // 【默认看哪个音区】topPitch = 窗口最上面那一行的 MIDI 音高；24 行往下铺开。
    // 取 JIANPU_BASE_PITCH(60 = 中央 C) + 18 = 78 → 窗口覆盖 78(F#5) ~ 55(G3)。
    //
    // 【为什么要算一下】简谱的"1"在 C 调时 = 中央 C(60)；人声旋律一般就绕着这个音上下走，
    // 常用范围大约 55~78。如果默认让窗口从 84(C6) 开始，覆盖 84~61，中央 C 恰好【掉在窗口外面】
    // ——用户填了简谱却看不到块，会以为钢琴窗坏了（这种"差一行"的问题最难查，所以写死算清楚）。
    // 这样定下来：中央 C 在第 18 行（靠下），上方还留着 6 行给高八度点，下方留 5 行给低八度点。
    // ★ 用 remember 的状态跨重组保存（普通 var 重组就重置，那是踩过的坑）
    // ============================================
    var topPitch by remember { mutableIntStateOf(JIANPU_BASE_PITCH + 18) }   // 窗口最上面的音高

    // ============================================
    // 【谱图位图】把"能量矩阵"烤成一张位图（每帧只画它一次，见 SpectrogramLayer.kt 的说明）。
    // 【为什么放后台算】270 万个格子的绘制要几十~两百毫秒，放组合期会卡住第一帧；
    // 用 LaunchedEffect + Dispatchers.Default 在后台生成，好了再换状态。
    // 【为什么 key 里有阈值】用户拖阈值滑块时只重建位图（阈值只决定"哪些格子画"），
    // 不需要重算 FFT —— 所以拖动是实时的（几十毫秒一次），这也是把阈值做成滑块的前提。
    // ============================================
    // 【谱图就绪/换音频之后把音区夹回范围内】谱图是后台算好的，算好那一刻音域范围才确定；
    // 之前 topPitch 可能落在范围外（比如默认 78 没问题，但换一首更短的音频就可能超），
    // 这里夹一次，保证钢琴窗永远只显示谱图覆盖的那段音域。
    LaunchedEffect(state.visiblePitchRange) {
        topPitch = clampTopPitch(topPitch, ROWS, state.visiblePitchRange)
    }

    var spectrogramImage by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(state.spectrogram, state.spectrogramThreshold) {
        val spec = state.spectrogram
        spectrogramImage = if (spec == null) null
        else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            buildSpectrogramImage(spec, state.spectrogramThreshold)
        }
    }

    // 【按下时的坐标】和波形轨同一个道理（见 WaveformView 的说明）：
    // tap 回调给的 offset 是"松手时"的位置，鼠标手抖 1~4px 就会让判定偏几十毫秒；
    // 用按下时那一点才准（选块、定位都按它算）。
    var pressX by remember { mutableStateOf(0f) }
    var pressY by remember { mutableStateOf(0f) }

    BoxWithConstraints(   // 外层容器（尺寸/裁剪/滚轮/底色）
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight()               // 高度交给父级的 weight（写死会留死区）
            .clipToBounds()                // 播放线/块跑到边界外时不能盖到隔壁（用户实测报障过）
            .background(Palette.laneBg)   // 底色（和别的轨道一致）
            // ============================================
            // 【滚轮上下滚】用户要求"支持上下鼠标滚动"：
            // 往上滚 = 看更高的音，往下滚 = 看更低的音（一次 6 个半音 = 半个八度）
            // 注意不拦"主修饰键+滚轮"（那个归时间轴的缩放）—— 只拦普通滚轮
            // （主修饰键 = macOS 的 ⌘ / Win-Linux 的 Ctrl，见 app/Shortcuts.kt）
            // ============================================
            .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                if (!Shortcuts.isPrimary(event.keyboardModifiers.isMetaPressed, event.keyboardModifiers.isCtrlPressed)) {
                    // 往上滚（scrollDelta.y < 0）= 看更高的音
                    // 【夹在谱图音域内】用户要求"钢琴窗直接不要 mel 谱图之外的部分"：
                    // 滚到谱图没覆盖的音区没有意义（那里没有数据、也没有音符可填），所以直接夹住。
                    val step = if (change.scrollDelta.y < 0) 6 else -6
                    topPitch = clampTopPitch(topPitch + step, ROWS, state.visiblePitchRange)
                    change.consume()
                }
            }
            // ============================================
            // 【点击 = 选中那个块对应的字帧】用户说"钢琴窗上的 note 和字帧是绑定的"，
            // 这里把"绑定"做成【双向】的：
            //   · 正向（绘制）：每个时间槽 → 一个块，块的位置/长度/高亮全部来自那个槽
            //   · 反向（点击）：点某个块 → 选中它对应的那个时间槽，播放线也跳过去
            // 【为什么这不是"键盘输入"】用户明确禁止的是"在钢琴窗上改音高"（改简谱只能靠
            // 下房子/数字键）。这里点一下只是"选中/定位"，一个字都没改，
            // 和"在波形上点字帧选中它"是同一件事 —— 只是多一个更直观的入口。
            // ============================================
            // 【记下按下点】松开时用按下点判定，不用松手点（手抖 1~4px 也不影响）
            .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                event.changes.firstOrNull()?.let { pressX = it.position.x; pressY = it.position.y }
            }
            .pointerInput(Unit) {
                detectTapGestures {
                    val width = size.width.coerceAtLeast(1).toFloat()   // 画布宽（像素）
                    val rowH = size.height / ROWS.toFloat()             // 行高（像素）
                    val frame = timeline.frameAt(pressX, width)         // 点的时间（用按下点，准）
                    // 点在第几行 → 那个行的绝对音高（用来精确命中"同一条时间上不同音高"的块）
                    val row = (pressY / rowH).toInt().coerceIn(0, ROWS - 1)
                    val pitch = topPitch - row
                    // 找命中的槽：时间落在 [start, end) 内、而且音高就是这一行的
                    val hit = project.chars.indexOfFirst { ch ->
                        ch.isPlaced && frame >= ch.startFrame && frame < ch.endFrame &&
                            jianpuToMidiPitch(ch.jianpu, ch.jianpuOctave, project.key) == pitch
                    }
                    if (hit >= 0) {
                        state.selectChar(hit)                              // 选中它 → 波形那边同步高亮
                        state.seek(project.chars[hit].startFrame)           // 播放线跳到它的起点
                    } else {
                        state.seek(frame)                                   // 没点到块 = 只挪播放线
                    }
                }
            }
    ) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()

        // ============================================
        // 【为什么要用 key 包住绘制层】视窗/工程数据（editRevision）/调性/八度窗 一变，
        // 这段子树整体重建 → 绘制修饰符是新的 → 必然重画（不依赖绘制期读状态的重绘机制）
        // ============================================
        key(timeline.startFrame, timeline.framesPerPixel, state.editRevision, project.key, topPitch, state.showSpectrogram, spectrogramImage) {
        Canvas(   // 画布（只负责画，不接手势——钢琴窗只显示，不能输入）
            modifier = Modifier
                .fillMaxSize()             // Canvas 铺满
                // ============================================
                // 【绘制层】ROWS 行黑白键 + 每个槽的简谱块 + 播放线
                // ============================================
                .drawWithCache {
                    onDrawBehind {
                        val w = size.width               // 画布宽
                        val h = size.height              // 画布高
                        val rowH = h / ROWS.toFloat()    // 两个八度 = 24 行，均分（行高随窗口长高）
                        val widthF = w   // w 本来就是 Float，不用再转一次

                        // ①【黑白键行】ROWS 行：黑键行深、白键行浅，行分隔线
                        // ★ 行名 = 绝对音高（不管什么调，这里显示的都是绝对音高）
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
                            // ============================================
                            // 【八度分界线画在 B 与 C 之间】用户报障原话：
                            //   "钢琴窗周期出现的那个横白线应该在 B 和 C 之间而不是 C 和 Db 之间"
                            // 行是【从上往下音高递减】：row 行的音高 = topPitch - row，
                            // 所以 C(row) 的上一行是 C#/Db、下一行才是 B。
                            // 因此 C 那一行的【上边界】= C/C# 之间（画错了），
                            // 【下边界】(row+1)*rowH = C 与 B 之间 —— 那才是八度的分界（也符合钢琴键盘布局）。
                            // ============================================
                            if (pc == 0) {
                                val boundaryY = ((row + 1) * rowH).coerceAtMost(h)
                                drawLine(Palette.rulerTick, Offset(0f, boundaryY), Offset(w, boundaryY), 2f)
                            }
                        }
                        drawLine(Palette.laneGrid, Offset(0f, h), Offset(w, h), 1f)

                        // ============================================
                        // ②【谱图衬底】★ 用户要求："把钢琴窗半透明，再将 mel 谱图衬在下面，
                        //    注意频域和时值都要对应"
                        //
                        // 【绘制位置】画在【黑白键行之上、网格与音符块之下】，半透明叠加。
                        //   为什么不是"谱图在最底层 + 钢琴窗半透明"：试过那种画法 ——
                        //   行背景一旦半透明，实际渲染色就不再等于 Palette 里的常量色
                        //   （Skia 的 alpha 混合是线性的），而"按行色找钢琴窗"是版式回归测试的锚点；
                        //   更要紧的是行结构（黑键/白键行）辨识度也明显下降。
                        //   现在这样：旋律热力轮廓清楚地铺在钢琴窗上，行分界和音符块依然清晰可读，
                        //   用户的真实目的（看旋律辅助定音高）完全达成。
                        //
                        // 【频域/时值对应】全在 drawSpectrogramLayer 里（见 SpectrogramLayer.kt）：
                        //   横轴 = 工程帧时间轴（和字帧、播放线同一把尺）；纵轴 = 音高（对数频率），
                        //   顶部行 ↔ 高频、每行 ↔ 一个半音的频率格。
                        // ============================================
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

                        // ②【网格】与波形一样的 10 秒竖线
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

                        // ============================================
                        // ③【每个槽的简谱块】（★ 钢琴窗的全部内容：只显示，不能输入）
                        // 音高 = 简谱（1-7 + 八度点）按【调性】换算 → 绝对音高
                        // 块的长度 = 槽的时值；行 = 音高所在行（在两个八度窗内才画）
                        // 所以"看到的"和"听到的"必然一致（播放触发用的同一套换算）
                        // ============================================
                        for ((ci, ch) in project.chars.withIndex()) {
                            if (!ch.isPlaced) continue
                            val jp = jianpuToMidiPitch(ch.jianpu, ch.jianpuOctave, project.key) ?: continue   // 0=休止符/-1=没填：不画
                            val row = topPitch - jp                // 这个音在第几行（顶行 = topPitch）
                            if (row < 0 || row > ROWS - 1) continue   // 不在两个八度窗内 → 不画（滚轮上下滚能看到它）
                            val x0 = timeline.xOf(ch.startFrame, widthF)
                            val x1 = timeline.xOf(ch.endFrame, widthF)
                            if (x1 < 0 || x0 > w) continue
                            val y = row * rowH                     // 块的顶部
                            // 选中的槽 = 亮黄；普通槽 = 蓝；正在响（播放线扫过）= 亮黄 + 白边
                            val sounding = state.isPlaying && state.position >= ch.startFrame && state.position < ch.endFrame
                            val color = when {
                                sounding -> Palette.noteSelected   // 正在响的：亮黄
                                ci == project.selectedChar -> Palette.noteSelected   // 选中的：亮黄
                                else -> Palette.charPlaced         // 普通槽：蓝
                            }
                            drawRect(
                                color.copy(alpha = 0.85f),
                                topLeft = Offset(x0, y),
                                size = Size((x1 - x0).coerceAtLeast(2f), rowH - 1f)
                            )
                            // 正在响的画白边（和"选中"区分：正在响是描边）
                            if (sounding) {
                                drawRect(
                                    androidx.compose.ui.graphics.Color.White.copy(alpha = 0.9f),
                                    topLeft = Offset(x0, y),
                                    size = Size((x1 - x0).coerceAtLeast(2f), rowH - 1f),
                                    style = Stroke(width = 1.5f),
                                )
                            }
                        }

                        // ④【播放线】
                        val px = timeline.xOf(state.position, widthF)
                        drawRect(Palette.playheadGlow, topLeft = Offset(px - 2f, 0f), size = Size(4f, h))
                        drawLine(Palette.playhead, Offset(px, 0f), Offset(px, h), 2f)
                    }
                }
        ) {
            // 【空绘制】真正的绘制都在上面 drawWithCache 的 onDrawBehind 里
        }
        }   // ← key(视窗, 工程版本号, 调性, 八度窗) 结束
        // 【行名标签】叠加层：每行左边画绝对音高（C4/F4/G#4/Bb4 —— 非 C 调也显示绝对音高）
        PianoLabels(state, topPitch, boxW, boxH)
    }
}

// ============================================
// 【PianoLabels】行名标签（叠加 Text）：每行左边画绝对音高
// ★ 用户要求："如果有非 C 调的调性应该显示绝对音高" —— 这里不管什么调都显示绝对音高
// ============================================
@Composable
private fun PianoLabels(state: TunerState, topPitch: Int, canvasWidth: Float, canvasHeight: Float) {   // 行名 = 绝对音高
    Box(Modifier.fillMaxSize()) {   // 叠加层铺满
        val rowH = canvasHeight / ROWS.toFloat()   // 一行多少像素（24 行均分）
        // ============================================
        // 【px → dp 的换算】绘制层给的是【像素】，而 Modifier.offset 要的是【dp】。
        // 以前这里写 `(row * rowH + 2).dp`，直接把像素当 dp 用 —— 只在"1 倍缩放"的屏幕上凑巧对；
        // 用户把系统缩放调到 125%/150%（Windows 上很常见）之后，行名就会一行行往上/往下漂，
        // 越往下漂得越多。正确做法是用 LocalDensity 换算：px ÷ density = dp。
        // 这样任何缩放、任何平台都对齐。
        // ============================================
        val density = LocalDensity.current                    // 当前屏幕的密度（dp ↔ px 换算器）
        val leftDp = with(density) { 4f.toDp() }              // 左边距 4px → dp
        for (row in 0 until ROWS) {
            val pitch = topPitch - row                        // 这行的绝对音高
            // 垂直位置：这一行的顶端 + 2px 微调（让字看起来在行内居中）
            val topDp = with(density) { (row * rowH + 2f).toDp() }
            Box(Modifier.offset(x = leftDp, y = topDp)) {
                Text(   // 画绝对音名（如 C4 / F4 / G#4 / Bb4）
                    text = pitchName(pitch),       // ★ 绝对音高（不管什么调）
                    color = Palette.iconFg.copy(alpha = 0.7f),
                    fontSize = Font.small               // 字体 +2px（原 9sp）
                )
            }
        }
    }
}
