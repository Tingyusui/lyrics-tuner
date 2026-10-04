// ============================================
// 【WaveformView.kt】滑动窗口 / 细节波形图（手稿主波形区）
// 职责边界：波形绘制 + 标尺 + 字帧"小房子"字形 + 播放线 + 全部鼠标手势。
// 字帧上的【文字标签】（Text 叠加层）和【点击命中判定】已拆到 CharFrameOverlay.kt ——
// 本文件只管"画波形和字帧框、处理鼠标"，文字怎么放不关心。
// 滚轮平移 · Ctrl+滚轮缩放（锚在鼠标处）· 单击定位 · Alt+左键建帧/选中 · 拖动改边界 · 右键删 · 播放线
// ============================================
package tuner.ui

// 借 Canvas：在指定区域内自由绘制
import androidx.compose.foundation.Canvas

// 借背景修饰
import androidx.compose.foundation.background

// 借手势检测：拖动 / 点击
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures

// 借布局：铺满
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth

// 借状态与组合
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

// 借 LocalDensity：dp → px 的换算器（标尺高度要和绘制层的像素值算得一致）
import androidx.compose.ui.platform.LocalDensity

// 借 Modifier：摆位/大小/点击等修饰的入口
import androidx.compose.ui.Modifier

// 借绘制缓存（波形只随状态重算，不随播放线每帧重画）
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache

// 借几何类
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size

// 借描边样式（字帧框画空心矩形用）
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke

// 借桌面指针事件（滚轮 + Ctrl/Alt 键 + 右键判断）
// isSecondaryPressed 是桌面扩展函数（定义在 PointerEvent.skiko.kt），
// 必须 import androidx.compose.ui.input.pointer.isSecondaryPressed 才能用
// isAltPressed 同理，是 PointerKeyboardModifiers 的桌面扩展属性（判断 Alt 是否按着）
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput

// 借像素尺寸回调（画布大小换算用）
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
// 字号统一走 Font 表（见 Typography.kt），这里不再直接用 .sp

// onPointerEvent 是桌面实验 API，要 @OptIn
import androidx.compose.ui.ExperimentalComposeUiApi

// 借数学绝对值（已随手势迁到 WaveformGestures，本文件不再用）

// 借工程状态与模型
import tuner.Constants
import tuner.app.Shortcuts
import tuner.app.TunerState
import tuner.model.Timeline

// ============================================
// 【抖动过滤阈值】横向位移小于这么多像素 = "手抖"，不算拖动。
// 定义已挪到 WaveformGestures.kt（手势解耦后唯一来源是那里，两处共用，别再复制）。
// 为什么取 5px 的完整说明也在那边。
// ============================================

// ============================================
// 【WaveformView】主波形轨道（滑动窗口 + 细节波形）
// state = 全局状态；modifier = 外部尺寸（高度 160dp，宽铺满）
// ============================================
@OptIn(ExperimentalComposeUiApi::class)   // onPointerEvent 是桌面实验 API，要显式声明使用
@Composable
fun WaveformView(state: TunerState, modifier: Modifier = Modifier) {   // 细节波形轨：标尺 + 波形 + 字帧框 + 播放线
    val peaks = state.peaks                       // 峰值金字塔（画波形的数据源）
    val timeline = state.timeline                 // 共用的时间轴（缩放/平移/播放线对齐全靠它）
    val audio = state.audio                       // 音频（取总帧数和采样率）
    val project = state.project                   // 工程（字帧列表）

    // 【画布像素尺寸】onSizeChanged 回调像素大小（鼠标换算用）
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }   // 画布像素尺寸（鼠标换算用）

    // 【密度换算器】点击处理里要把 dp 标尺高度换成像素，和绘制层用同一口径
    val density = LocalDensity.current

    // 【字形半宽】点击判定要用：和绘制层同一套几何（见 CharGlyph.kt）
    fun glyphHalfW(): Float {
        val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
        val trackTop = rulerPx
        val trackH = (canvasSize.height - trackTop).coerceAtLeast(1f)
        return CharGlyph.hitHalfWidth(trackTop + 2f, trackTop + trackH * 0.24f)
    }   // dp→px 换算器（点击处理要用同一口径）

    // ============================================
    // 【"小房子"的 y 范围】——修"点击定位又坏了"的第二个维度 ★
    //
    // 【为什么要按 y 分带】导入 QRC / 音游谱面后字帧是【首尾相接铺满整首】的：
    //   光靠 x 根本分不出"点在字帧上"还是"点在空白处"（到处都在某个字帧的时值里），
    //   而且短字帧（约 20px 宽）的字形区（±19px）比它自己还宽、互相盖住。
    //   于是"单击定位播放条"整个失效（用户报障）。
    //
    //   好在字帧的字形本来就是"盖在波形上的小房子"：上房子在轨道顶上、下房子在轨道底下，
    //   中间那大片是【竖线贯穿的波形】。所以按 y 分成两带：
    //     · 点在【房子带】（上/下房子，含三角尖）→ 那个字帧的"操作区"（单击 = 选中它）
    //     · 点在【中间波形区】→ 一律算"空白"（单击 = 定位播放条 / 拖动 = 擦洗）
    //   这样两个用户要求就同时成立了：房子小、看得准、不会挡路；波形大、点哪儿听哪儿。
    // ============================================
    fun yOnHouse(y: Float): Boolean {
        val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
        val bottom = (canvasSize.height - 2f).coerceAtLeast(rulerPx + 2f)
        val g = CharGlyph.of(rulerPx + 2f, bottom)
        return y in g.sqTopY..g.topApexY || y in g.botApexY..g.botSqBotY
    }

    // ============================================
    // 【手势容器】全部鼠标手势已解耦到 WaveformGestures.kt（用户要求"解耦一点"）：
    // 本文件从此只管"画"，手势语义一个字节都不在这里 —— 改绘制不会再误伤手势。
    // remember = 整个生命周期只建一个（瞬态状态：拖动模式/按下点/Alt/Ctrl 都存在里面）。
    // ============================================
    val gestures = remember { WaveformGestures() }
    // 【误删防护】右键删除要过一次"干净点击"判定（滚轮/触控板手势期间与刚结束时的右键不算 —
    // 用户报障"缩放竟然能意外删除字帧"，见 CleanClickGuard）
    val clickGuard = remember { CleanClickGuard() }

    // 【为什么用 BoxWithConstraints 而不是普通 Box】
    // 叠加的文字层要知道画布尺寸，才能把字放进"小房子的正方形"里。
    // 原先靠 onSizeChanged 存 canvasSize —— 那是【布局阶段】才回调的，
    // 第一帧组合时它还是 0×0，于是算出 4px 的字（离屏渲染测试照出来的：
    // "[CharLabels 调试] canvasSize=0 x 0 → fontSizeSp=3.7.sp"）。
    // BoxWithConstraints 的 constraints 在组合期就可用，而父级用 weight 分配的是固定值，
    // 所以第一帧就能算对。
    BoxWithConstraints(   // 外层容器
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight()               // 高度交给父级的 weight（写死会留死区）
            // 裁剪：Compose 的 Canvas 默认【不裁剪】，播放线/字帧字形跑到边界外时
            // 会直接盖到隔壁的左栏（歌词面板）上 —— 用户实测报障过。
            .clipToBounds()
            .background(Palette.laneBg)
            .onSizeChanged {
                canvasSize = it                       // 鼠标换算用（事件在布局之后，没问题）
                state.trackWidthPx = it.width.toFloat()   // 报给状态层：←/→ 切换字帧时要用它把选中项滚进可视区
            }
    ) {
        // 画布尺寸（像素）：给叠加文字层算几何。用约束而不是实测值，第一帧就对
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()
        // ============================================
        // 【为什么还要用 key 包住绘制层】——"改了东西界面不刷新"的双保险
        //
        // 【第一道（根因修复）】工程数据本身已经是 Compose 可观察状态：
        //   project.chars / keyframes 是 SnapshotStateList，CharFrame 的每个字段是
        //   mutableStateOf（见 Project.kt 末尾那段说明）。数据一改，读过它的界面就会重画。
        //   用户报的两个 bug（"右键删除要等我播放再刷新 UI"、"按数字键输简谱没反应"）
        //   根因就是这里以前是普通 MutableList / 普通 var，改了没人通知界面。
        //
        // 【第二道（这一段 key）】把"视窗 + 工程版本号"当 key：
        //   ① 视窗左边缘 / ② 每像素帧数 —— 滚轮平移、缩放（用户报过"暂停时滚轮没反应"）
        //   ③ 工程的 editRevision —— 任何一次编辑（删字帧、输简谱、加音符……）都会 +1
        //   这三个值一变，这段子树整体重建 → 绘制修饰符是新的 → 必然重画。
        //   为什么要多这一道：绘制层用的是 drawWithCache，"绘制期读到的状态变了要不要重算"
        //   在不同 Compose 版本上行为并不一致（本工程就因为这类问题踩过坑）。
        //   组合期的 key 依赖登记是确定有效的，不挑版本。
        //   （实测记录：把 ③ 去掉后这几个测试仍然是绿的 —— 说明当前版本靠第一道就够；
        //     留着它是为了以后换 Compose 版本时不再复发，代价只是"编辑时重建一个画布"。）
        // 注：播放时这三个值都不变（只有播放线在动），所以不会每帧重建。
        // ============================================
        // 【手势层为什么单独放一层 Box】⚠️ 别把手势塞进下面的 key 里！
        // 拖动字帧时每个鼠标移动都会改工程数据 → editRevision +1 → key 变化 →
        // 子树重建。如果 pointerInput 挂在这段被重建的子树上，拖到一半手势协程就被
        // 取消，拖动直接断掉。所以：手势挂在【身份稳定】的外层 Box 上，只让画布重建。
        Box(   // 手势层（身份稳定，不参与重建）
            Modifier
                .fillMaxSize()
                // ============================================
                // 【滚轮】平移 + Ctrl+滚轮缩放（手稿"滚轮整体移动 / ctrl+滚轮缩放视窗"）
                // onPointerEvent(Scroll) = 桌面滚轮事件；scrollDelta.y 正 = 向下滚
                // ============================================
                .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    // 【误删防护】任何滚动/缩放都要告诉守卫：它会作废"正在候选的右键删除"，
                    // 并记下时刻（刚滚完不久的那次右键不算点击 —— 见 CleanClickGuard）
                    clickGuard.onScroll(System.currentTimeMillis())
                    val scroll = change.scrollDelta
                    val width = canvasSize.width.coerceAtLeast(1).toFloat()
                    if (Shortcuts.isPrimary(event.keyboardModifiers.isMetaPressed, event.keyboardModifiers.isCtrlPressed)) {
                        // ⌘/Ctrl+滚轮：缩放，锚在鼠标 x（缩放前后鼠标指着同一帧）
                        // （macOS 上主修饰键是 ⌘ —— Control+滚轮在 mac 上是系统缩放，不归我们）
                        timeline.zoomAt(change.position.x, if (scroll.y < 0) 1.2 else 1 / 1.2, width)
                    } else {
                        // 普通滚轮：平移，一格滚视窗的 10%
                        timeline.panBy(scroll.y * width * 0.1f, width)
                    }
                    change.consume()
                }
                // ============================================
                // 【点击】语义与实现都在 WaveformGestures.kt（第二十三轮硬规则：
                // 单击 = 无条件定位；主修饰键+单击 = 只选中；Alt+单击空白 = 建字帧）。
                // 主修饰键 = macOS 的 ⌘ / Win-Linux 的 Ctrl（见 app/Shortcuts.kt）。
                // 这里只负责把事件转发过去 —— 本文件不再持有任何手势语义。
                // ============================================
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val width = canvasSize.width.coerceAtLeast(1).toFloat()
                        val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
                        gestures.onTap(state, offset, width, rulerPx, glyphHalfW(), ::yOnHouse)
                    }
                }
                // ============================================
                // 【按下记录】detectTapGestures 的回调里拿不到修饰键，
                // 所以在 Press 事件里先记下"按下时 Alt/主修饰键 是否按着 + 按下点坐标"。
                // （Compose 的 onPointerEvent(Press) 在 tap 之前先到，这里记的状态是准的）
                // ============================================
                .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                    event.changes.firstOrNull()?.let {
                        // 交给误删守卫：记下"这一下是不是右键、按在哪"（删除要等抬起时确认干净）
                        clickGuard.onPress(it.position.x, it.position.y, secondary = event.buttons.isSecondaryPressed)
                        gestures.onPress(
                            alt = event.keyboardModifiers.isAltPressed,
                            // ★ 只选中用的"主修饰键"：macOS = ⌘，Win/Linux = Ctrl。
                            //   为什么 macOS 上不能用 Control：Control+左键会被系统翻成**右键**，
                            //   而本工程右键 = 删除字帧 —— 那样用户想"只选中"，结果把字帧删了。
                            primary = Shortcuts.isPrimary(
                                event.keyboardModifiers.isMetaPressed,
                                event.keyboardModifiers.isCtrlPressed,
                            ),
                            x = it.position.x,
                            y = it.position.y,
                        )
                    }
                }
                // ============================================
                // 【右键删除】手稿"右键删除"（宽松判定见 WaveformGestures），但**不再"按下就删"**。
                //
                // 用户 2026-10-05 报障："我发现缩放这个操作竟然能意外删除字帧" —— 根因就是这里原来挂在
                // Press 上：macOS 触控板的双指轻点=右键（系统默认），缩放/滚动时手指多停一下、
                // 或手势收尾带出一个轻点，就变成一次删除。
                // 现在：按下只记候选，**抬起时由 CleanClickGuard 确认这是一次干净的点击**才删
                // （期间/之前不久有滚动、或按下滑动过 → 一律不算）。
                //
                // ⚠️ macOS 上 Control+左键会被系统翻译成右键（用户指出过）—— 所以 mac 上
                //    "只选中"必须按 ⌘+单击；Control+单击在这里等于右键。
                // ============================================
                .onPointerEvent(PointerEventType.Release, PointerEventPass.Initial) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent   // 没有抬起点就退出
                    if (clickGuard.onRelease(System.currentTimeMillis(), change.position.x, change.position.y)) {
                        val width = canvasSize.width.coerceAtLeast(1).toFloat()
                        gestures.onRightPress(state, change.position.x, width, glyphHalfW())
                    }
                }
                // ============================================
                // 【拖动】字帧整体移动 / 边界调整 / 擦洗 —— 语义在 WaveformGestures
                // ============================================
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = {
                            val width = canvasSize.width.coerceAtLeast(1).toFloat()
                            val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
                            gestures.onDragStart(state, width, rulerPx, glyphHalfW(), ::yOnHouse)
                        },
                        onDrag = { change, _ ->        // 拖动过程中的每次移动都回调一次
                            val width = canvasSize.width.coerceAtLeast(1).toFloat()
                            gestures.onDrag(state, change.position.x, width)
                        },
                        onDragEnd = {                 // 松手：清拖动状态
                            gestures.onDragEnd()
                        }
                    )
                }
        ) {
        key(timeline.startFrame, timeline.framesPerPixel, state.editRevision) {
        Canvas(   // 画布（只负责画，不接手势）
            modifier = Modifier
                .fillMaxSize()             // Canvas 铺满 Box
                // ============================================
                // 【绘制层】波形 + 网格 + 字帧框 + 播放线
                // ============================================
                .drawWithCache {
                    onDrawBehind {
                        val w = size.width             // 画布宽（像素）
                        val h = size.height            // 画布高（像素）
                        val total = audio?.frames ?: 0L   // 全曲总帧数（没载入就是 0）
                        val widthF = w   // w 本来就是 Float，不用再转一次

                        // ⓪【标尺带】顶部 RULER_HEIGHT dp 高：点/拖这里只挪播放线，不建字帧
                        // 下面所有内容整体下移这块高度，标尺和波形不会互相压住
                        val rulerPx = Constants.RULER_HEIGHT.dp.toPx()
                        val trackTop = rulerPx                 // 轨道内容从标尺下沿开始
                        val trackH = (h - trackTop).coerceAtLeast(1f)

                        // ⓪-1 标尺底色（比轨道略亮一点，一眼能认出这是"刻针区"）
                        drawRect(
                            Palette.rulerBg,
                            topLeft = Offset(0f, 0f),
                            size = Size(w, rulerPx)
                        )
                        // ⓪-2 每 10 秒一个刻度线 + 与下方网格对齐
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
                                gf += step                            // 下一格
                            }
                        }
                        // ⓪-3 标尺下沿分隔线（和字帧框区域的视觉分界）
                        drawLine(Palette.rulerTick, Offset(0f, rulerPx), Offset(w, rulerPx), 1f)

                        // ①【细节波形】每像素列查峰值画竖线（手稿"细节波形图"）
                        // 字帧框占轨道区上 24%，波形画在下面 76% 里
                        if (peaks != null && total > 0) {
                            val f0 = timeline.startFrame
                            val f1 = timeline.endFrame(widthF)
                            val span = (f1 - f0).coerceAtLeast(1)
                            // 常量提到循环外：w/span 只算一次，别在 1440 列里各算一遍
                            val framesPerPx = span.toDouble() / w
                            // 【逐采样精度开关】用户要求"波形图分辨率足够高（可以做动态加载）"：
                            // 金字塔最细是 256 帧/块 —— 每像素代表的帧数少于 128 时，一列只够
                            // 覆盖不到半块，画出来全是重复的台阶（瞬态细节全丢）。
                            // 这时改走 queryExact 直接扫原始采样（动态加载：只有放大到这个程度才扫，
                            // 平时零开销）。阈值取 128：保证用块查询时每列至少覆盖 2 块（query 自己
                            // 的选级规则），不会出现"一整块压进一列"的糊。
                            val exact = framesPerPx < 128.0
                            for (x in 0 until w.toInt()) {
                                val a = f0 + (x * framesPerPx).toLong()
                                val b = (f0 + ((x + 1) * framesPerPx).toLong()).coerceAtMost(f1)
                                val (mn, mx) = if (exact) peaks.queryExact(a, b) else peaks.query(a, b)
                                // 波形区 = 标尺以下的【整块】轨道区
                                // （不再给字帧留专用车道：字帧是盖在波形上的切割线）
                                val zoneTop = trackTop
                                val zoneH = trackH
                                // 采样值（±32768）→ 像素 y：中线在中间，min 往上、max 往下
                                val yTop = zoneTop + zoneH / 2f * (1f + mn / 32768f)
                                val yBot = zoneTop + zoneH / 2f * (1f + mx / 32768f)
                                drawLine(
                                    Palette.wave,     // 亮蓝主波形
                                    Offset(x.toFloat(), yTop),
                                    Offset(x.toFloat(), yBot.coerceAtLeast(yTop + 0.5f)),   // 至少 0.5px 才画得出
                                    1f
                                )
                            }
                            // 波形中线
                            val midY = trackTop + trackH / 2f      // 整块波形区的垂直中点
                            drawLine(Palette.waveCenter, Offset(0f, midY), Offset(w, midY), 1f)
                        }

                        // ②【网格】每 10 秒一条竖线（40kHz 下 = 400000 帧）
                        if (total > 0) {
                            val f0 = timeline.startFrame
                            val f1 = timeline.endFrame(widthF)
                            val gridStep = sr1.toLong() * 10          // 10 秒
                            var gridFrame = (f0 / gridStep) * gridStep   // 视窗左边往前第一个整格
                            while (gridFrame <= f1) {
                                if (gridFrame >= f0) {
                                    val x = timeline.xOf(gridFrame, widthF)
                                    drawLine(Palette.laneGrid, Offset(x, trackTop), Offset(x, h), 1f)
                                }
                                gridFrame += gridStep               // 下一格
                            }
                        }

                        // ============================================
                        // ③【字帧】手稿上画的那个"小房子"字形
                        //    上房子 = 正方形 + 倒三角（尖朝下），尖接竖线顶端 → 装歌词字
                        //    竖线  = 这个字【开始发声】的那一瞬间
                        //    下房子 = 上房子关于竖线的镜像（尖朝上）→ 将来装简谱
                        // ============================================
                        // 【覆盖整条波形区】上房子贴波形顶、下房子贴波形底，
                        // 竖线贯穿中间 —— 看起来就是把波形"切开"
                        val g = CharGlyph.of(trackTop + 2f, h - 2f)    // 一次算好所有 y 坐标

                        // ---------- ③-0【选中提示·第一层：高亮带 + 旗标】----------
                        // 【用户原话】"选中字帧要有 ui 提示，不然我怎么知道我选没选中"。
                        // 光把颜色从蓝变橙不够醒目（波形上本来就花花绿绿），所以选中时额外画：
                        //   ① 一条贯穿整条轨道的半透明橙色"高亮柱"（比字形宽，像被框住的列）
                        //   ② 标尺下沿一个亮黄三角旗标（哪怕字帧只有 1px 宽也一眼看得见）
                        // 注意要【先画】这一层：它得垫在所有字形下面，不然会盖住旁边的字。
                        val selIdx = project.selectedChar   // 当前选中的字帧下标（null = 没选中）
                        val selChar = selIdx?.let { project.chars.getOrNull(it) }   // 选中项对象（越界就是 null）
                        if (selChar != null && selChar.isPlaced) {   // 只有"确实选中了一个已打轴的字"才画
                            val sx = timeline.xOf(selChar.startFrame, widthF)   // 选中字帧的竖线 x
                            val bandHalf = g.halfW + 8f                          // 高亮柱半宽 = 字形半宽 + 8px
                            drawRect(   // ① 高亮柱（半透明橙，透明到能看清底下的波形）
                                Palette.charSelected.copy(alpha = 0.16f),
                                topLeft = Offset(sx - bandHalf, 0f),
                                size = Size(bandHalf * 2f, h)
                            )
                            drawRect(   // ② 柱子的左右描边：让"边界"更明确
                                Palette.charSelected.copy(alpha = 0.45f),
                                topLeft = Offset(sx - bandHalf, 0f),
                                size = Size(bandHalf * 2f, h),
                                style = Stroke(width = 1f)
                            )
                            // ③ 标尺下沿的倒三角旗标（亮黄，和播放线的橙区分开）
                            val flag = Path().apply {
                                moveTo(sx - 7f, rulerPx - 13f)   // 左上角
                                lineTo(sx + 7f, rulerPx - 13f)   // 右上角
                                lineTo(sx, rulerPx - 2f)         // 下尖（指着轨道）
                                close()                          // 闭合 = 实心三角
                            }
                            drawPath(flag, Palette.charFlag)
                        }

                        for ((i, ch) in project.chars.withIndex()) {   // withIndex = 同时拿下标和字帧
                            if (!ch.isPlaced) continue                  // 没打轴的字不画
                            // 【竖线位置】= 起始帧的像素 x —— 这就是"这个字开始唱"的那一刻
                            val x = timeline.xOf(ch.startFrame, widthF)
                            val xEnd = timeline.xOf(ch.endFrame, widthF)
                            // 不在视野内跳过（用字形半宽留点余量，别让边缘的字闪现）
                            if (xEnd < -g.halfW || x > w + g.halfW) continue
                            // 选中的画橙色，没选中画蓝色
                            val selected = i == project.selectedChar
                            val color = if (selected) Palette.charSelected else Palette.charPlaced
                            // 选中的字形画粗一点、填充实一点（第 2 层选中提示）
                            val strokeW = if (selected) 2.5f else 1.5f
                            val topFill = if (selected) 0.38f else 0.22f

                            // ---------- 竖线：起始瞬间 ----------
                            drawLine(
                                color,
                                Offset(x, g.topApexY),
                                Offset(x, g.botApexY),
                                if (selected) 3f else 2f                     // 选中 3px / 普通 2px
                            )

                            // ---------- 上房子：五边形【一笔画】（装歌词字）----------
                            // ⚠️ 用户明确要求：正方形和三角形【共用的那条底边不许画出来】。
                            // 所以不能用 drawRect（它会把四条边都画上，那条共用边就成了
                            // 五边形内部的一条横线）。改成 Path 一笔画轮廓：
                            // 上边 → 右边 → 斜到下尖 → 斜回左下 → 左边（close 自动补上）。
                            val topHouse = Path().apply {
                                moveTo(x - g.halfW, g.sqTopY)       // 左上角起笔
                                lineTo(x + g.halfW, g.sqTopY)       // 上边
                                lineTo(x + g.halfW, g.sqBotY)       // 右边
                                lineTo(x, g.topApexY)               // 斜到下尖（尖朝下，接竖线）
                                lineTo(x - g.halfW, g.sqBotY)       // 斜回左下
                                close()                             // 闭合：自动画左边回到起点
                            }
                            drawPath(topHouse, color.copy(alpha = topFill))       // 淡填充，让字更清楚
                            drawPath(topHouse, color, style = Stroke(strokeW))    // 描边

                            // ---------- 下房子：上房子的镜像【一笔画】（装简谱 + 八度点）----------
                            // 同样是五边形一笔画：下边 → 右边 → 斜到上尖 → 斜回左上 → 左边
                            val botHouse = Path().apply {
                                moveTo(x - g.halfW, g.botSqBotY)    // 左下角起笔
                                lineTo(x + g.halfW, g.botSqBotY)    // 下边
                                lineTo(x + g.halfW, g.botSqTopY)    // 右边
                                lineTo(x, g.botApexY)               // 斜到上尖（尖朝上，接竖线）
                                lineTo(x - g.halfW, g.botSqTopY)    // 斜回左上
                                close()                             // 闭合：自动画左边
                            }
                            // 填充更淡：它是容器（装简谱数字 + 高低八度点）
                            drawPath(botHouse, color.copy(alpha = if (selected) 0.20f else 0.10f))
                            drawPath(botHouse, color.copy(alpha = 0.85f), style = Stroke(strokeW))

                            // ---------- 简谱的高/低八度点（简谱惯例：点在上 = 高八度）----------
                            // 数字是 Text 叠加层画的（Canvas 画中文/数字麻烦），点很小，直接在这里画圆
                            // 【为什么数字还没填也要画点】用户"↑/↓直接修改"八度点，按了必须看得见变化；
                            // 数字空着时点画淡一点，表示"音区已记下、数字待填"
                            val dotYs = g.jianpuDotYs(ch.jianpuOctave)   // 要画几个点、画在哪些 y
                            val dotAlpha = if (ch.jianpu < 0) 0.55f else 1f   // 还没填数字 → 点淡一点
                            for (dy in dotYs) {   // 逐个点
                                drawCircle(
                                    color.copy(alpha = dotAlpha),
                                    radius = g.jianpuDotR,
                                    center = Offset(x, dy)
                                )
                            }

                            // ---------- 时值横线：从起始到结束 ----------
                            // 字形本身只标"开始"的那一瞬；这个字唱多久靠这条淡横线表示。
                            // 保留它是因为"拖动左右边缘改边界"需要看得见范围（手稿的编辑规则）。
                            val spanW = (xEnd - x).coerceAtLeast(2f)
                            drawLine(
                                color.copy(alpha = if (selected) 0.9f else 0.45f),   // 选中更实，方便看边界
                                Offset(x, g.midY),
                                Offset(x + spanW, g.midY),
                                if (selected) 2f else 1f
                            )
                            // 结束端一个小竖标，好抓（拖右边界）
                            drawLine(
                                color.copy(alpha = if (selected) 0.9f else 0.45f),
                                Offset(x + spanW, g.midY - 4f),
                                Offset(x + spanW, g.midY + 4f),
                                if (selected) 2f else 1.5f
                            )
                        }

                        // ④【播放线】（手稿"播放线"）
                        val px = timeline.xOf(state.position, widthF)   // 当前播放位置画在哪个像素
                        // 光晕：4px 宽的半透明橙
                        drawRect(Palette.playheadGlow, topLeft = Offset(px - 2f, 0f), size = Size(4f, h))
                        // 主线：2px 宽的亮橙，从顶画到底
                        drawLine(Palette.playhead, Offset(px, 0f), Offset(px, h), 2f)
                    }
                }
        ) {
            // 【空绘制】真正的绘制都在上面 drawWithCache 的 onDrawBehind 里
        }
        }   // ← key(视窗左边缘, 每像素帧数, 工程版本号) 结束
        }   // ← 手势层 Box 结束
        // 【字帧文字标签】叠加组合层（Canvas 里画中文文本麻烦，用 Text 叠加）
        CharLabels(state, timeline, boxW, boxH)   // 叠加层：字帧文字（用组合期就拿到的尺寸）
    }
}

// ============================================
