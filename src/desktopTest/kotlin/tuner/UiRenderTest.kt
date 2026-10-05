// ============================================
// 【UiRenderTest.kt】离屏渲染测试：把界面真画出来，再用像素断言布局
// 为什么不用截屏工具：本机 app 窗口被浏览器等窗口遮挡，xwd/ffmpeg 抓回来的
// 是"屏幕内容 + app 内容"的混合体，看到的白块/橙块根本不是 app 画的（实测确认）。
// Compose 的 ImageComposeScene 能在测试进程里把 @Composable 直接渲染成位图，
// 完全不经过窗口管理器 —— 这才是可信的"界面画对了没有"的证据。
// 跑法：./run.sh desktopTest
// ============================================
package tuner

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
// Alt/Ctrl 这类键盘修饰键：给离屏场景发指针事件时要显式带上（WaveformView 靠它判断 Alt+左键）
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.unit.Density

import java.io.File
import javax.imageio.ImageIO
import java.awt.image.BufferedImage

import tuner.app.TunerState
import tuner.ui.CharGlyph
import tuner.ui.Palette
import tuner.ui.TunerScreen

// ============================================
// 【UiRenderTest】渲染主界面 → 逐元素做像素断言
// ============================================
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class UiRenderTest {

    // 钢琴窗显示的行数（两个八度）—— 和 PianoRollView 里的 ROWS 对齐
    private val ROWS = 24


    // 等异步载入完成（判据 = 状态栏进入终态且 player 就位）
    // 这个测试类建过的状态（收尾时统一关播放器）
    private val openedStates = mutableListOf<TunerState>()

    // 【收尾】每个测试跑完都关掉播放器。
    // 为什么要管：AudioPlayer 里有【写音频的线程】和一条打开的声卡输出线，
    // 不关的话它会一直活着（局部变量跑了但线程还攥着引用）。
    // 实测后果：整套测试串行跑到后面，解码/flac 那条异步链路就卡住不动了
    // （单跑全绿、整套偶发"正在解码…"超时），就是资源被前面几个测试吃光了。
    @AfterTest
    fun closeOpenedPlayers() {
        for (st in openedStates) runCatching { st.player?.close() }
        openedStates.clear()
    }

    // 载好音频的状态：解码结果由 TestAudio 全测试共用（只解一次，见 TestAudio.kt）
    private fun loadedState(): TunerState {
        val s = TestAudio.state()
        openedStates.add(s)   // 收尾时统一关播放器（不然写音频的线程会一直活着）
        // 【关掉旋律谱图衬底】谱图是后台异步算的（约 1 秒），开着它会让"钢琴窗的像素"
        // 变得不确定：同一段代码，谱图算好前/算好后渲染出来的颜色不同 —— 本文件里
        // 好几条断言是"按颜色数像素"的版式测试，必须有一个确定的画面。
        // （谱图本身的渲染另有一条专门的测试：SpectrogramTest.spectrogramIsPaintedInPianoRoll）
        if (s.showSpectrogram) s.toggleSpectrogram()
        return s
    }

    // 【合成音频版 loadedState】给"跟音频里是什么歌无关"的版式/交互用例用：
    // 它们只需要一条有时间轴的工程（见 TestAudio.syntheticState），
    // 不该被那个 400MB 的真实素材卡住 —— 否则这些用例在任何没放素材的机器上都不跑。
    private fun syntheticLoadedState(seconds: Int = 20): TunerState {
        val s = TestAudio.syntheticState(seconds = seconds)
        openedStates.add(s)
        if (s.showSpectrogram) s.toggleSpectrogram()   // 同 loadedState：画面必须确定
        return s
    }

    // 颜色 → 便于断言的整数（ARGB）
    private fun argb(c: androidx.compose.ui.graphics.Color): Int {
        fun ch(v: Float) = (v * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(c.red) shl 16) or (ch(c.green) shl 8) or ch(c.blue)
    }

    private fun rgb(img: BufferedImage, x: Int, y: Int): Int = img.getRGB(x, y) and 0xFFFFFF

    // 某个调色板颜色在画面里的包围盒（没有则返回 null）
    private data class Box(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val count: Int)

    private fun bboxOf(img: BufferedImage, color: androidx.compose.ui.graphics.Color, tol: Int = 6): Box? {
        val want = argb(color) and 0xFFFFFF
        val wr = (want shr 16) and 0xFF
        val wg = (want shr 8) and 0xFF
        val wb = want and 0xFF
        var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE
        var x1 = -1; var y1 = -1; var n = 0
        for (y in 0 until img.height) {
            for (x in 0 until img.width) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (kotlin.math.abs(r - wr) <= tol && kotlin.math.abs(g - wg) <= tol && kotlin.math.abs(b - wb) <= tol) {
                    if (x < x0) x0 = x
                    if (y < y0) y0 = y
                    if (x > x1) x1 = x
                    if (y > y1) y1 = y
                    n++
                }
            }
        }
        return if (n == 0) null else Box(x0, y0, x1, y1, n)
    }

    // 播放线在"波形轨画布"里的 x（负数 = 溢出到画布左边之外）
    private fun timeline_xOfNegative(state: tuner.app.TunerState): Float {
        val t = state.timeline
        return ((state.position - t.startFrame) / t.framesPerPixel).toFloat()
    }

    // ============================================
    // 【两幅图的差异包围盒】没有差异返回 null
    // Java 标准库没有 PIL 的 ImageChops，自己数一遍像素（测试里图片不大，够快）
    // ============================================
    private fun diffBox(a: BufferedImage, b: BufferedImage): IntArray? {
        var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE
        var x1 = -1; var y1 = -1
        for (y in 0 until minOf(a.height, b.height)) {
            for (x in 0 until minOf(a.width, b.width)) {
                if (a.getRGB(x, y) != b.getRGB(x, y)) {
                    if (x < x0) x0 = x
                    if (y < y0) y0 = y
                    if (x > x1) x1 = x
                    if (y > y1) y1 = y
                }
            }
        }
        return if (x1 < 0) null else intArrayOf(x0, y0, x1, y1)
    }

    // 某一行里，指定颜色占了多少列
    private fun rowCount(img: BufferedImage, y: Int, color: androidx.compose.ui.graphics.Color, tol: Int = 8): Int {
        val want = argb(color) and 0xFFFFFF
        val wr = (want shr 16) and 0xFF; val wg = (want shr 8) and 0xFF; val wb = want and 0xFF
        var n = 0
        for (x in 0 until img.width) {
            val p = rgb(img, x, y)
            if (kotlin.math.abs(((p shr 16) and 0xFF) - wr) <= tol &&
                kotlin.math.abs(((p shr 8) and 0xFF) - wg) <= tol &&
                kotlin.math.abs((p and 0xFF) - wb) <= tol
            ) n++
        }
        return n
    }

    // 某一列里，指定颜色占了多少行
    private fun colCount(img: BufferedImage, x: Int, color: androidx.compose.ui.graphics.Color, tol: Int = 8): Int {
        val want = argb(color) and 0xFFFFFF
        val wr = (want shr 16) and 0xFF; val wg = (want shr 8) and 0xFF; val wb = want and 0xFF
        var n = 0
        for (y in 0 until img.height) {
            val p = rgb(img, x, y)
            if (kotlin.math.abs(((p shr 16) and 0xFF) - wr) <= tol &&
                kotlin.math.abs(((p shr 8) and 0xFF) - wg) <= tol &&
                kotlin.math.abs((p and 0xFF) - wb) <= tol
            ) n++
        }
        return n
    }

    // ============================================
    // 【测试 1】主界面离屏渲染：主题底色 + 四条轨道按顺序排布 + 标尺在最上面
    // ============================================
    @Test
    fun mainScreenRendersAllFourTracks() {
        val state = loadedState()

        // 打点内容，好让各轨道都有东西可画：
        // ① 歌词 → 字帧；② 放到时间轴；③ 加音符；④ 加变调关键帧
        state.applyLyrics("四万秋啊——\n中古汉语")
        state.placeCharAt(40000L)                 // 1s
        state.placeCharAt(160000L)                // 4s
        state.placeCharAt(320000L)                // 8s
        state.placeCharAt(480000L)                // 12s
        state.selectChar(1)                       // 选中第二个（看选中配色）
        // 给前四个字帧填上简谱（下房子里的数字），验证它真的画出来
        state.selectChar(0); state.setJianpu(6)
        state.selectChar(1); state.setJianpu(1)
        state.selectChar(2); state.setJianpu(3)
        state.selectChar(3); state.setJianpu(0)    // 0 = 休止符
        // 【新模型】音高 = 槽上的简谱，所以不需要"加音符块"这一步了：
        // 上面 setJianpu(6/1/3/0) 已经把四个槽的音高定好了，钢琴窗会按调性换算成绝对音高画块。
        state.addKeyframeAt(0L)
        state.changeKeyframe(2)
        state.seek(40000L * 3)                    // 播放线放到 3s（画面中间偏左）
        // 【最后再选中一个字帧】上面加音符/加关键帧会改选中项（加关键帧会清掉字帧选中），
        // 所以放在最后 —— 这样离屏截图里能看到完整的选中提示（高亮柱 + 旗标 + 加粗描边）
        state.selectChar(1)                       // 选中第 2 个字帧（"万"）

        // 【按真实窗口尺寸渲染】用户要求"窗口大一些" → 常量改成 1600x1000 了，
        // 验收截图也应该就是这个尺寸（不然截图和用户看到的窗口对不上）。
        val W = Constants.WINDOW_WIDTH
        val H = Constants.WINDOW_HEIGHT
        val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val image = scene.render()
        val png = assertNotNull(image.encodeToData(), "渲染结果应能编码成 PNG").bytes
        val out = File("build/ui-render.png")
        out.parentFile?.mkdirs()
        out.writeBytes(png)
        scene.close()

        val img = ImageIO.read(out.inputStream())
        assertNotNull(img, "PNG 应能读回")
        assertEquals(W, img.width)
        assertEquals(H, img.height)
        println("[UI] 离屏渲染已保存：${out.absolutePath} (${img.width}x${img.height})")

        // 【检测口径】为什么不用"精确等于 Palette.wave"：
        // drawLine 画出来的波形在渲染管线里带了约 0.75 的合成系数（实测
        // wave(79,195,247) 落在 (64,152,192)），精确比对会全部落空。
        // 所以波形这类"填充/描线"色改用色相判定，底色/行色这类大色块仍用精确比对。
        fun isCyan(r: Int, g: Int, b: Int) = b > r + 60 && g > r + 40 && g > b - 70

        // 逐行统计"青色像素数"，找出波形所在水平带
        // 【只统计轨道列】左边界取标尺的左边缘（标尺只画在轨道区里）——
        // 以前写死 x >= 270（那时的左栏宽 260dp）；现在左栏是 280dp × 缩放 ≈ 322px，
        // 写死 270 会把左栏里的青色按钮也数进来。取标尺左边缘就永远不会过期。
        val trackX0 = assertNotNull(bboxOf(img, Palette.rulerBg, tol = 0), "应能找到波形标尺").x0
        val cyanRows = IntArray(H)
        for (y in 0 until H) {
            var n = 0
            for (x in trackX0 until W) {
                val p = rgb(img, x, y)
                if (isCyan((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)) n++
            }
            cyanRows[y] = n
        }
        val trackW = W - trackX0
        val cyanBands = mutableListOf<IntRange>()
        var bs = -1
        for (y in 0 until H) {
            if (cyanRows[y] > trackW / 8) {
                if (bs < 0) bs = y
            } else {
                if (bs >= 0) { cyanBands.add(bs until y); bs = -1 }
            }
        }
        if (bs >= 0) cyanBands.add(bs until H)
        // 每条波形中间有一条"中线"（waveCenter），会把一条波形切成上下两段。
        // 间隔 <= 4px 的相邻段要合并回一条，否则会把上下半波当成两条轨道。
        val merged = mutableListOf<IntRange>()
        for (b in cyanBands.filter { it.last - it.first > 2 }) {
            val lastRange = merged.lastOrNull()
            if (lastRange != null && b.first - lastRange.last <= 4) {
                merged[merged.size - 1] = lastRange.first..b.last
            } else {
                merged.add(b)
            }
        }
        val bigBands = merged.filter { it.last - it.first > 10 }
        println("[UI] 青色（波形）水平带 = " + bigBands.map { "${it.first}..${it.last}" })

        // ①【主题底色】laneBg 必须是画面主体
        var lane = 0
        for (y in 0 until H step 3) lane += rowCount(img, y, Palette.laneBg, tol = 4)
        val laneRatio = lane.toDouble() / (W.toDouble() * (H / 3))
        println("[UI] laneBg 占比 = %.1f%%".format(laneRatio * 100))
        assertTrue(laneRatio > 0.40, "laneBg 应占画面主体，实际 %.1f%%".format(laneRatio * 100))

        // ②【两条波形轨】概览条 + 细节波形 = 两块青色带，且都横跨轨道列
        assertTrue(bigBands.size >= 2, "应能看到概览条与细节波形两条青色带，实际 ${bigBands.size}")
        val overviewBand = bigBands.first()
        val waveBand = bigBands[1]
        println("[UI] 概览条 y=${overviewBand.first}..${overviewBand.last}（高 ${overviewBand.last - overviewBand.first}）")
        println("[UI] 细节波形 y=${waveBand.first}..${waveBand.last}（高 ${waveBand.last - waveBand.first}）")
        assertTrue(
            overviewBand.last - overviewBand.first > 20,
            "概览条太矮，疑似没铺满分配高度：${overviewBand.last - overviewBand.first}px",
        )
        // 【口径说明】青色带的高度 = 波形画出来的幅度，它跟"这段音频有多响"有关，
        // 所以不能拿一个绝对值当"轨道有没有铺满"的判据（素材开头的引子偏轻，带子自然窄）。
        // 这里改成两条【与素材无关】的判据：
        //   ① 细节波形带不能比概览条带还矮（细节轨分到的高度是概览轨的 3 倍多）
        //   ② 下面用轨道几何量真正的轨道高度（标尺顶 → 钢琴窗顶），断言它真的吃满了
        assertTrue(
            waveBand.last - waveBand.first > 30,
            "细节波形带太窄（${waveBand.last - waveBand.first}px）—— 波形像是没画出来",
        )
        assertTrue(
            waveBand.last - waveBand.first >= overviewBand.last - overviewBand.first,
            "细节波形带（${waveBand.last - waveBand.first}px）不该比概览条带" +
                "（${overviewBand.last - overviewBand.first}px）还矮",
        )
        assertTrue(overviewBand.first < waveBand.first, "概览条应在细节波形上方")

        // 【检测口径】行色用【精确比对】：钢琴窗的黑白键行是不透明的大色块，
        // 渲染出来与常量色一致。⚠️ 千万别用容差（如 tol=3）：波形轨里存在
        // (28,31,39) 这类"与黑键行只差 1~3"的混合色（高亮带/字帧填充叠出来的），
        // 一放宽容差，bboxOf 就会把波形轨的像素当成钢琴卷帘，轨道几何全错。
        // （旋律谱图会盖在钢琴窗上改变行色，所以本文件的 loadedState() 会先关掉谱图。）
        // ============================================
        var pianoTop = -1
        var pianoBottom = -1
        for (y in 0 until H) {
            var n = 0
            for (x in trackX0 until W) {
                val p = rgb(img, x, y)
                val blk = argb(Palette.pianoBlackRow) and 0xFFFFFF
                val wht = argb(Palette.pianoWhiteRow) and 0xFFFFFF
                if (p == blk || p == wht) n++
            }
            if (n > trackW / 2) {
                if (pianoTop < 0) pianoTop = y
                pianoBottom = y
            }
        }
        assertTrue(pianoTop > 0, "应能找到钢琴窗（检查胶水层的行色）")
        val waveTrackH = pianoTop - ruler0Top(img)
        val pianoTrackH = pianoBottom - pianoTop + 1
        println("[UI] 细节波形轨高 = $waveTrackH px，钢琴窗轨高 = $pianoTrackH px（$ROWS 行 → 每行 ${pianoTrackH / 24f} px）")
        assertTrue(waveTrackH > 200, "细节波形轨只有 ${waveTrackH}px —— 没吃满分到的高度")
        assertTrue(pianoTrackH > 240, "钢琴窗只有 ${pianoTrackH}px —— 两个八度（24 行）要看得清，至少要 240px")
        assertTrue(
            pianoTrackH / 24f >= 10f,
            "钢琴窗一行只有 ${pianoTrackH / 24f}px —— 音名会挤在一起（用户要求能看清两个八度）",
        )

        // ③【标尺】rulerBg 是一条横带，且紧贴细节波形顶部
        val ruler = assertNotNull(bboxOf(img, Palette.rulerBg, tol = 0), "应有波形标尺(rulerBg)")
        println("[UI] 标尺 bbox = $ruler")
        assertTrue(ruler.x1 - ruler.x0 > W / 2, "标尺应横跨大半宽度，实际 ${ruler.x1 - ruler.x0}")
        assertTrue(
            ruler.y0 <= waveBand.first + 3,
            "标尺应紧贴细节波形顶部（标尺 y0=${ruler.y0}, 波形 y0=${waveBand.first}）",
        )

        // ④【钢琴卷帘】黑白键行交替，且整块有 12 行、铺满分配高度
        // （精确比对：行背景是不透明大色块，理由见上面那段检测口径）
        val black = assertNotNull(bboxOf(img, Palette.pianoBlackRow, tol = 0), "应有钢琴黑键行")
        val white = assertNotNull(bboxOf(img, Palette.pianoWhiteRow, tol = 0), "应有钢琴白键行")
        println("[UI] 钢琴黑键行 bbox = $black")
        println("[UI] 钢琴白键行 bbox = $white")
        assertTrue(waveBand.last < black.y0, "细节波形应在钢琴卷帘上方")
        assertTrue(
            black.y1 - black.y0 > 100,
            "钢琴卷帘太矮，疑似没铺满分配高度：${black.y1 - black.y0}px",
        )
        // 黑白行交替：按行统计两种行色，切换次数应接近 11（12 行）
        var switches = 0
        var last: Char = ' '
        for (y in black.y0..black.y1) {
            val nb = rowCount(img, y, Palette.pianoBlackRow, tol = 0)
            val nw = rowCount(img, y, Palette.pianoWhiteRow, tol = 0)
            val cur = if (nb > nw) 'k' else if (nw > nb) 'w' else last
            if (cur != last && last != ' ') switches++
            last = cur
        }
        println("[UI] 钢琴行黑白切换次数 = $switches（12 行应为 11 次左右）")
        assertTrue(switches >= 8, "钢琴黑白键行交替次数偏少：$switches")

        // ⑤【变调关键帧轨】紫色曲线在钢琴卷帘下方
        val kf = assertNotNull(bboxOf(img, Palette.keyframeLine, tol = 40), "应有变调关键帧曲线")
        println("[UI] 变调曲线 bbox = $kf")
        assertTrue(kf.y0 > black.y0, "变调轨应在钢琴卷帘下方（${kf.y0} vs ${black.y0}）")

        // ⑥【播放线】应有一条竖直贯穿多轨的亮橙线
        var bestX = -1
        var bestN = 0
        for (x in 0 until W) {
            val n = colCount(img, x, Palette.playhead, tol = 20)
            if (n > bestN) { bestN = n; bestX = x }
        }
        println("[UI] 播放线 x=$bestX 覆盖 $bestN 行")
        assertTrue(bestN > 300, "播放线应贯穿多轨（实际只有 $bestN 行）")

        // ⑦【字帧字形】手稿那个"小房子"：竖线 + 上房子（装歌词字）+ 下房子（装简谱）
        val charBox = bboxOf(img, Palette.charPlaced, tol = 60)
        assertNotNull(charBox, "已放置的字帧应画出手稿那个字形(charPlaced)")

        // ⑦-补【字形里的歌词字必须真的画出来】（上房子贴在波形顶，所以文字也在上半部）
        // 这条断言防的是一个真踩过的坑：叠加文字层原来用 onSizeChanged 存的画布尺寸，
        // 那是布局阶段才回调的，第一帧组合时它是 0×0 → 算出的字号只有 3.7px，
        // 于是"有框没有字"。改成 BoxWithConstraints（约束组合期就可用）后才正常。
        // 所以这里必须断言"文字颜色的像素数 > 0"，光有框不算过。
        var textPx = 0
        var selPx = 0
        // 【上房子贴在波形轨顶部】文字就在标尺下沿往下的那一段里。
        // 以前写死"轨道从 y=143 开始"—— 那是旧版式的高度；现在改成从图里量标尺顶，
        // 版式再改（传输条变高/权重变化）这条断言也不会跟着失效。
        val laneTop = ruler0Top(img)
        val laneBot = laneTop + 90                        // 上房子所在的高度范围（留点余量）
        for (y in laneTop until minOf(laneBot, H)) {
            for (x in trackX0 until W) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                // 未选中字的文字色 iconFg(207,216,220)
                if (kotlin.math.abs(r - 207) <= 30 && kotlin.math.abs(g - 216) <= 30 && kotlin.math.abs(b - 220) <= 30) textPx++
                // 选中字的文字色 charSelected(255,167,38)
                if (kotlin.math.abs(r - 255) <= 30 && kotlin.math.abs(g - 167) <= 35 && kotlin.math.abs(b - 38) <= 40) selPx++
            }
        }
        println("[UI] 字帧带里：未选中字文字像素=$textPx 选中字文字像素=$selPx")
        assertTrue(
            textPx > 30,
            "字帧里应该能看见歌词字（文字像素只有 $textPx，疑似又出现\"有框没字\"）",
        )
        assertTrue(
            selPx > 20,
            "选中的字帧应该用选中的橙色显示文字（像素只有 $selPx）",
        )

        // ⑦-补2【下房子里的简谱必须画出来】
        // 下房子贴在【波形轨】的底部：波形轨是 y 143..460（轨道区 44..876 里的第二条），
        // 所以下房子大约在 y 430..460。别去查 H-180（那是钢琴卷帘区，当然找不到）。
        var jianpuPx = 0
        val botTop = 425
        val botBot = 465
        for (y in botTop until botBot) {
            for (x in 260 until W) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (kotlin.math.abs(r - 207) <= 30 && kotlin.math.abs(g - 216) <= 30 && kotlin.math.abs(b - 220) <= 30) jianpuPx++
                if (kotlin.math.abs(r - 255) <= 30 && kotlin.math.abs(g - 167) <= 35 && kotlin.math.abs(b - 38) <= 40) jianpuPx++
            }
        }
        println("[UI] 下房子里（简谱）的文字像素 = $jianpuPx")
        assertTrue(
            jianpuPx > 20,
            "下房子里应该能看见简谱数字（像素只有 $jianpuPx）—— 检查 setJianpu 与下房子的文字层",
        )

        // ⑧【不留死区】最下面一条轨道（变调轨）的下沿应接近状态栏上沿，
        //    也就是四条轨道要把主体区域填满 —— 这正是"内层 Canvas 写死高度"
        //    那个 bug 的回归断言
        val statusTop = H - 24                       // StatusBar = 24dp
        println("[UI] 变调曲线底 y=${kf.y1}，状态栏上沿 y=$statusTop")
        assertTrue(
            kf.y1 >= statusTop - 130,
            "变调轨离状态栏太远，说明轨道没铺满（曲线底 ${kf.y1} vs 状态栏 $statusTop）",
        )

        // ⑨【没有大片纯白】纯白只该来自文字/输入框，不该出现大色块
        var pureWhite = 0
        for (y in 0 until H) {
            for (x in 0 until W) {
                if (rgb(img, x, y) == 0xFFFFFF) pureWhite++
            }
        }
        println("[UI] 纯白像素 = $pureWhite")
        assertTrue(pureWhite < W * H / 100, "纯白像素过多（${pureWhite}），疑似有大片未绘制区域")
    }

    // ============================================
    // 【测试 2】空态渲染也不能崩：还没打开音频时的界面
    // 手稿要求"暂时没有歌词文件"时给出明确引导
    // ============================================
    @Test
    fun emptyStateRendersWithoutAudio() {
        // 【窗口尺寸跟着版式走】不再写死 1280x800：用户要求"窗口大一些"，
        // 真实窗口已经是 1600x1000 了（常量在 Constants 里，测试直接读，避免两处不一致）
        val W = Constants.WINDOW_WIDTH
        val H = Constants.WINDOW_HEIGHT
        val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
            TunerScreen(state = TunerState())      // 空 state：没音频、没歌词
        }
        val image = scene.render()
        val png = assertNotNull(image.encodeToData(), "空态也应能渲染").bytes
        val out = File("build/ui-render-empty.png")
        out.parentFile?.mkdirs()
        out.writeBytes(png)
        scene.close()

        val img = ImageIO.read(out.inputStream())
        assertNotNull(img, "空态 PNG 应能读回")

        // 空态下轨道区是空的（没有波形），但底色与传输条必须在
        // 【2026-10-05 改口径】mac 观感玻璃化（GlassSurface）之后，左栏/顶栏不再是纯 laneBg
        // （半透明玻璃/材质底），占比自然下降 —— 所以这条改成"深色像素占比"（玻璃也属深色系），
        // 守的还是同一件事："空态的底应该铺满，不能出现大片白/未画区域"。
        var dark = 0
        var total = 0
        for (y in 0 until img.height step 3) {
            for (x in 0 until img.width step 3) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                total++
                if (r < 90 && g < 95 && b < 105) dark++      // 深色系（laneBg/玻璃/黑键行都算）
            }
        }
        val ratio = dark.toDouble() / total
        println("[UI] 空态深色底占比 = %.1f%%".format(ratio * 100))
        assertTrue(ratio > 0.55, "空态底色也应铺满（深色系：laneBg/玻璃），实际 %.1f%%".format(ratio * 100))

        // 【空态必须有引导文字】
        // 防的是用户报的"我在任何地方打的字帧全都出现在了最开头"：
        // 空态下时间轴长度是 0，点哪儿都会堆到 0:00.000（命令层已加守门，这里守"看得见的提示"）。
        // 【诚实说明】本机素材存在 → 新建的 TunerState 会立刻自动载入，所以画面正中这时
        // 显示的多半是「音频解码中…」；素材不存在时才是「先点左上『打开音频』…」。
        // 两种情况都是"正中有一行引导文字"，所以这里按颜色+位置断言（不锁死具体文案）。
        // 颜色是 iconFg 以 55% 透明度压在 laneBg 上 → 约 (124,130,133)，用容差判色相即可。
        var hintPx = 0
        // 引导文字画在"细节波形轨"的中间；轨道区从传输条+控制条下面开始，
        // 所以扫描范围从固定行改成"按窗口高度取中段"（版式一改也不用跟着调这个数）
        for (y in (img.height / 6) until (img.height * 3 / 5)) {
            for (x in 300 until img.width) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (r in 105..145 && g in 112..150 && b in 115..155 && b >= r) hintPx++
            }
        }
        println("[UI] 空态波形区的引导文字像素 = $hintPx")
        assertTrue(hintPx > 50, "空态波形正中应该有「先点左上『打开音频』…」的引导文字（实际 $hintPx 个像素）")

        // 【歌词框必须够长】用户要求"歌词框要够长"。
        // 【2026-10-05 改口径】输入框改自绘、**颜色按平台分**（mac 深色底 0xFF1F232B /
        // Win-Linux 浅色底）—— 量**输入框底色**的连续行数 = 歌词框高度：
        // 底色像素 = "深色底(31,35,43)±5 或 浅色(>200)"，两种平台的底都认（测试在哪个平台就量哪个）。
        val panelW = tuner.ui.Font.scaled(264).value.toInt()          // 左栏像素宽（密度 1 时 dp = px；264 = 紧凑后的面板宽）
        var run = 0
        var best = 0
        for (y in 60 until img.height - 60) {
            var n = 0
            for (x in 12 until panelW - 12) {
                val p = img.getRGB(x, y)
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                // mac 的深色底 0xFF1F232B = (31,35,43)；Win/Linux 的浅色底（框架 backgroundVariant）
                val isPlate = (kotlin.math.abs(r - 31) <= 5 && kotlin.math.abs(g - 35) <= 5 && kotlin.math.abs(b - 43) <= 5) ||
                    (r > 200 && g > 200 && b > 200)
                if (isPlate) n++
            }
            if (n > (panelW - 24) * 2 / 5) { run++; if (run > best) best = run } else run = 0
        }
        println("[UI] 歌词输入框高度 ≈ $best px（${W}x$H 窗口，按输入框底色量）")
        assertTrue(best > 200, "歌词框太短了（只有 $best px）—— 用户要求「歌词框要够长」，应该吃满剩余高度")
    }

    // ============================================
    // 【测试 3】暂停状态下"平移视窗"必须让画面真的变化
    // 防的是用户实测报的 bug："没播放的时候滚轮操作无反应"。
    // 根因：Timeline.startFrame 以前是普通 var，不是 Compose 状态 → 改了它不会重绘。
    //   播放中之所以"看起来能动"，是因为 state.position 每 16ms 变一次，
    //   绘制块被反复重跑、顺手读到了新的 startFrame（搭了播放线的便车）。
    // 这个测试把状态钉死在"暂停"，然后只平移视窗，断言两帧像素必须不同。
    // ============================================
    @Test
    fun panWhilePausedRedrawsTheView() {
        val state = loadedState()
        state.applyLyrics("平移测试")
        state.placeCharAt(40000L)
        state.placeCharAt(400000L)
        // 关键：确保是暂停状态（isPlaying = false 是载入后的默认值，这里显式确认）
        assertFalse(state.isPlaying, "这个测试必须在暂停状态下跑")

        // ① 先放大一点，保证"有东西可以平移"（整曲一屏时平移量会被夹成 0，那是正确行为）
        state.timeline.zoomAt(600f, 4.0, 1180f)

        // 【关键】必须复用同一个 scene！
        // 每次新建 scene 会从头组合一遍，那自然能读到新的 startFrame —— 测不出
        // "改了值但界面不重绘"这个 bug。真实场景是：界面已经画好了，用户滚了一下滚轮，
        // 此时只有"状态变化通知"能让它重画。所以这里一个 scene 连画两帧。
        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        fun shot(): BufferedImage {
            // 【为什么手动通知一次】Compose 的状态写入要经过 snapshot 通知才会触发重绘，
            // 真实 app 里这一步由帧循环（Recomposer）每帧自动做；离屏场景要自己来。
            // 少了这句，即使 Timeline 已经是可观察状态，第二帧也会原样复用缓存。
            Snapshot.sendApplyNotifications()
            val bytes = assertNotNull(scene.render().encodeToData(), "应能渲染").bytes
            return ImageIO.read(bytes.inputStream())
        }

        val before = shot()

        // ② 暂停状态下平移视窗（模拟滚轮）
        val startBefore = state.timeline.startFrame
        state.timeline.panBy(300f, 1180f)
        val startAfter = state.timeline.startFrame
        assertTrue(startAfter != startBefore, "平移后 startFrame 应该变了（$startBefore → $startAfter）")

        val after = shot()

        // ③ 【核心断言】暂停状态下，光平移视窗就必须让画面变化
        val bbox = diffBox(before, after)
        println("[平移重绘] startFrame $startBefore → $startAfter，两帧差异区域 = ${bbox?.toList()}")
        assertNotNull(
            bbox,
            "暂停时平移视窗后画面没有任何变化 —— Timeline 的视窗字段多半又变回普通 var 了（不可观察 → 不重绘）",
        )

        // ④ 顺带确认缩放也同样可观察（Ctrl+滚轮那条路）
        val fppBefore = state.timeline.framesPerPixel
        state.timeline.zoomAt(600f, 2.0, 1180f)
        val zoomed = shot()
        val zoomDiff = diffBox(after, zoomed)
        println("[缩放重绘] framesPerPixel $fppBefore → ${state.timeline.framesPerPixel}，差异区域 = ${zoomDiff?.toList()}")
        assertTrue(state.timeline.framesPerPixel < fppBefore, "放大后每像素帧数应更小")
        assertNotNull(zoomDiff, "暂停时缩放后画面也没有变化（同样说明视窗不可观察）")

        scene.close()   // 一个 scene 用到底，别忘了关
    }

    // ============================================
    // 【测试 4】播放线不能画到左栏（歌词面板）上面去
    // 用户实测报障："鼠标滚动可使播放条出现在左栏之上"。
    // 根因：Canvas 默认【不裁剪】。视窗滚过播放线之后 timeline.xOf() 返回负数，
    // 播放线就被画到画布左边界之外，直接盖在隔壁的歌词面板上。
    // 字帧字形、字帧文字标签也有同样问题（x 为负时溢出）。
    // ============================================
    // ============================================================
    // 【工程文件按钮必须真的画出来】左栏的「打开 .rachel 工程 / 导出为 .rachel… / 保存」
    // 是这次新增的最高频动作（用户要求"之后所有修改都在该 rachel 文件的基础上"）。
    // 左栏是个纵向 Column，自己加东西最容易把别人挤没（用户报过"按钮被 Row 悄悄裁掉"），
    // 所以这里量一下：这三个按钮的底色像素必须真实存在。
    // 【用合成音频】这条与"音频里是什么歌"无关 —— 不依赖那个 400MB 素材。
    // ============================================================
    @Test
    fun projectFileButtonsAreVisibleInTheLeftPanel() {
        val state = syntheticLoadedState()
        state.applyLyrics("按钮可见性")
        // 【用设计基准窗口尺寸】和 toolStripIsFullyVisible 同一个口径（1920×1080）——
        // 版式断言要对着"设计基准"量，不然窗口一小，量的位置就整体上移了
        val scene = ImageComposeScene(width = Constants.WINDOW_WIDTH, height = Constants.WINDOW_HEIGHT, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        // 主按钮底色（从渲染结果采样：RGB 36,113,163）。
        // 【2026-10-05 紧凑化后】图标按钮与主按钮并排一行（在输入框下面），文案缩短为「导出…」/「保存 ●」
        // —— 按钮变窄、位置随内容上移：扫描整个左栏（y 从 200 到状态栏），阈值按新按钮尺寸放宽
        val buttonBlue = Color(0xFF2471A3)
        val n = colorCount(img, 0, 340, 200, 1000, listOf(buttonBlue))
        println("[左栏] 工程文件主按钮的底色像素 = $n")
        // 先把渲染结果落盘（失败时才有东西可看），再断言
        val out = File("build/ui-project-buttons.png")
        out.parentFile?.mkdirs()
        out.writeBytes(assertNotNull(scene.render().encodeToData()).bytes)
        assertTrue(n > 1_200, "左栏的工程文件主按钮（导出…/保存 ●）应当可见（底色像素 $n）")
        scene.close()
    }

    @Test
    fun toolStripIsFullyVisible() {
        // 【用户报"默认窗口再大一点，都要装不下了"】工具行（八度/钢琴轨/导出/人声/谱图/
        // 阈值/捕捉×4）以前全挤在调性行里，Row 把超出的按钮【悄悄裁掉】——用户看不到
        // 按钮 = 功能"消失"。现在拆成独立工具行 + 窗口 1920×1080。
        // 这条测试量"工具行内容的最右像素 < 窗口宽-8"：被裁的话内容会顶到窗口右缘。
        val state = loadedState()
        state.applyLyrics("工具行")
        val W = Constants.WINDOW_WIDTH
        val H = Constants.WINDOW_HEIGHT
        val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        // ============================================
        // 【工具行的 y 范围按布局常量算】传输条 44dp + 混音行 40dp → 工具行到 (44+40+40)dp。
        // ★ 老口径"逐行精确比对 laneBg"在 mac 观感玻璃化后失效：红框底是**半透明 chrome**，
        //   离屏渲染叠在透明画布上合成色不再是精确 laneBg —— 数出 0 行（2026-10-05 实测）。
        //   布局常量与 TunerScreen 用同一张 Font.scaled 表，版式改了这里跟着走。
        // ============================================
        // 【紧凑后的一行高】传输 40 + 混音 38；工具行是 FlowRow（高度随内容，1~2 行 chip）
        val toolY0 = tuner.ui.Font.scaled(40 + 38).value.toInt() + 2
        val toolY1 = tuner.ui.Font.scaled(40 + 38 + 40).value.toInt() - 2
        // 内容 = 亮像素（文字/选中的芯片/滑块）：阈值 100 —— 芯片文字(≈214)/选中橙(≈176)在之上，
        // 发丝线（半透明白压深底 ≈ 51~65，实测 y=124 那条横线刚过 60）与玻璃底都在之下
        fun isContent(x: Int, y: Int): Boolean {
            val p = img.getRGB(x, y)
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            return (r * 299 + g * 587 + b * 114) / 1000 > 100
        }
        var rightmost = -1
        for (x in W - 1 downTo 0) {
            var hasContent = false
            for (y in toolY0 until toolY1) {
                if (isContent(x, y)) { hasContent = true; break }
            }
            if (hasContent) { rightmost = x; break }
        }
        println("[工具行] 带内 y=$toolY0..$toolY1，内容最右像素 x=$rightmost（窗口 $W，padding 10dp）")
        assertTrue(rightmost in 1 until W - 8, "★ 工具行的内容必须完整可见（不被 Row 裁掉）：最右 x=$rightmost，窗口 $W")
        scene.close()
    }

@Test
    fun playheadDoesNotSpillIntoLeftPanel() {
        val state = loadedState()
        state.applyLyrics("越界测试")
        state.placeCharAt(40000L)

        // 播放线放在 60 秒，视窗左边缘只往后挪 0.5 秒 ——
        // 【关键】必须只溢出一点点：溢出的像素数要正好落在左栏范围内（约 20px）。
        // （第一版我把视窗推到 100 秒，播放线跑到窗口外被窗口裁掉了，测不出问题。）
        state.seek(40000L * 60)
        state.timeline.setStart(40000L * 60 + 20000L, 1180f)
        assertTrue(
            state.position < state.timeline.startFrame,
            "构造条件：播放线应在视窗左边缘之外（position=${state.position} start=${state.timeline.startFrame}）",
        )
        // 算出溢出多少像素，确认它确实应该落在左栏上
        val spillPx = timeline_xOfNegative(state)
        println("[越界检查] 播放线在画布内的 x = $spillPx（负数 = 画到画布左边之外）")
        assertTrue(
            spillPx < -4f && spillPx > -240f,
            "构造条件：溢出量应落在左栏宽度内（实际 x=$spillPx）",
        )

        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val bytes = assertNotNull(scene.render().encodeToData(), "应能渲染").bytes
        scene.close()
        val out = java.io.File("build/ui-render-spill.png")
        out.writeBytes(bytes)
        val img = ImageIO.read(out.inputStream())
        assertNotNull(img, "应能读回")

        // 左栏宽度 = 260dp（LyricsPanel 固定宽）。只查轨道区（y 124..876），
        // 避开传输条/调性行/工具行（那里的 chip 本来就有橙色，不是溢出）。
        val playheadRgb = argb(Palette.playhead) and 0xFFFFFF
        val pr = (playheadRgb shr 16) and 0xFF
        val pg = (playheadRgb shr 8) and 0xFF
        val pb = playheadRgb and 0xFF
        var spill = 0
        // 【y 从 124 起】调性行/工具行（44+40+40=124dp）是横跨全宽的行，里面的
        // chip（选中的调 = 橙）本来就在 x<256 处 —— 那是合法 UI，不是"播放线溢出"。
        // 播放线只画在轨道区（两行之下），检查轨道区的 y 才是这条测试的本意。
        for (y in 124 until 876) {
            for (x in 0 until 256) {                       // 0..255 = 左栏
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                // 容差 20：能区分播放线橙(255,112,67) 与 字帧选中橙(255,167,38)
                if (kotlin.math.abs(r - pr) <= 20 && kotlin.math.abs(g - pg) <= 20 && kotlin.math.abs(b - pb) <= 20) spill++
            }
        }
        println("[越界检查] 左栏里的播放线颜色像素 = $spill")
        // 【诊断】橙色像素的 x/y 分布（定位是哪个元素被误判成播放线橙）
        if (spill > 0) {
            val xs = HashMap<Int, Int>(); val ys = HashMap<Int, Int>()
            for (y in 124 until minOf(876, img.height)) {
                for (x in 0 until minOf(256, img.width)) {
                    val p2 = rgb(img, x, y)
                    val r = (p2 shr 16) and 0xFF; val g = (p2 shr 8) and 0xFF; val b = p2 and 0xFF
                    if (kotlin.math.abs(r - pr) <= 20 && kotlin.math.abs(g - pg) <= 20 && kotlin.math.abs(b - pb) <= 20) {
                        xs[x] = (xs[x] ?: 0) + 1; ys[y] = (ys[y] ?: 0) + 1
                    }
                }
            }
            println("[越界检查] x 分布 = " + xs.entries.sortedBy { it.key }.take(12))
            println("[越界检查] y 分布 = " + ys.entries.sortedBy { it.key }.take(12))
        }
        assertEquals(
            0, spill,
            "播放线画到左栏上面去了（$spill 个像素）—— 轨道画布缺 clipToBounds",
        )
    }

    // ================================================================
    // 以下测试 5~9 针对用户 2026-xx 的这一轮报障：
    //   "右键删除要及时删除不能等我播放再刷新 UI"
    //   "选中字帧要有 UI 提示，不然我怎么知道我选没选中"
    //   "实测键盘输入无效，没有出现简谱"
    //   "你要注意很多功能无论有没有播放都要做"
    // 共同点：全部发生在【暂停】状态。以前删除/输入其实都执行了，只是没触发重画，
    // 一播放播放线每 16ms 变一次才"顺手"画出来 —— 所以这些测试全都钉死 isPlaying=false。
    // ================================================================

    // 渲染一帧 + 手动发快照通知（离屏场景要自己来，见测试 3 的注释）
    private fun renderFrame(scene: ImageComposeScene): BufferedImage {
        Snapshot.sendApplyNotifications()
        val bytes = assertNotNull(scene.render().encodeToData(), "应能渲染").bytes
        return ImageIO.read(bytes.inputStream())
    }

    // 把当前场景编码成 PNG 字节（存验收截图用）
    private fun shotPng(scene: ImageComposeScene): ByteArray? =
        scene.render().encodeToData()?.bytes

    // 在矩形范围里数"某几种颜色"的像素数（tol = 颜色容差）
    private fun colorCount(
        img: BufferedImage,
        x0: Int, x1: Int, y0: Int, y1: Int,
        colors: List<Color>,
        tol: Int = 24,
    ): Int {
        val wants = colors.map { argb(it) and 0xFFFFFF }
        var n = 0
        for (y in y0.coerceAtLeast(0) until minOf(y1, img.height)) {
            for (x in x0.coerceAtLeast(0) until minOf(x1, img.width)) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                for (w in wants) {
                    if (kotlin.math.abs(r - ((w shr 16) and 0xFF)) <= tol &&
                        kotlin.math.abs(g - ((w shr 8) and 0xFF)) <= tol &&
                        kotlin.math.abs(b - (w and 0xFF)) <= tol
                    ) { n++; break }
                }
            }
        }
        return n
    }

    // 波形轨在窗口里的几何（点击坐标要用它换算）
    private class TrackGeom(val left: Int, val width: Int, val top: Int, val bottom: Int) {
        // 轨道区里某个时间点 → 窗口 x
        fun windowX(state: TunerState, frame: Long): Float = left + state.timeline.xOf(frame, width.toFloat())
        // 【两种 y 对应两种意图】(见 WaveformView.yOnHouse 的说明)
        //   bodyY  = 中间的波形区 → 单击 = 定位播放条 / 拖动 = 擦洗
        //   houseY = 顶部"小房子"带 → 单击 = 选中那个字帧（播放条不动）
        // 标尺 21px + 上房子约 38px：房子带约 [top+23, top+59]，所以 +32 在房子里、+150 在波形区。
        fun bodyY(): Float = (top + 150).toFloat()
        fun houseY(): Float = (top + 32).toFloat()
    }

    // 标尺（波形轨顶部那条刻针区）最上面一行 = 细节波形轨的顶
    private fun ruler0Top(img: BufferedImage): Int =
        assertNotNull(bboxOf(img, Palette.rulerBg, tol = 0), "应能找到波形标尺").y0

    private fun trackGeom(img: BufferedImage): TrackGeom {
        val ruler = assertNotNull(bboxOf(img, Palette.rulerBg, tol = 0), "应能找到波形标尺")
        val piano = assertNotNull(bboxOf(img, Palette.pianoBlackRow, tol = 0), "应能找到钢琴卷帘")
        return TrackGeom(left = ruler.x0, width = ruler.x1 - ruler.x0 + 1, top = ruler.y0, bottom = piano.y0)
    }

    // ============================================
    // 【测试 5】暂停状态下"右键删除字帧"必须立刻重画（用户报障点 1）
    // 走的是完整链路：离屏窗口 → 指针事件 → onPointerEvent(右键) → deleteChar → 重画
    // ============================================
    @Test
    fun rightClickDeleteRedrawsWhilePaused() {
        // 用合成音频：这条只验"删了立刻重画"，与音频内容无关（见 syntheticLoadedState）
        val state = syntheticLoadedState()
        state.applyLyrics("删我啊")          // 3 个字帧
        state.placeCharAt(40000L * 4)             // 4s 处放第一个
        state.placeCharAt(40000L * 8)             // 8s 处放第二个
        state.selectChar(null)                    // 取消选中：三个字形都是蓝色，方便数像素
        assertFalse(state.isPlaying, "这个测试必须在暂停状态下跑（用户就是暂停时删的）")

        val W = 1440
        val H = 900
        val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val before = renderFrame(scene)
        val geo = trackGeom(before)
        println("[删除重画] 波形轨几何 = left=${geo.left} width=${geo.width} top=${geo.top} bottom=${geo.bottom}")

        // 被删的那个字帧画在哪一列
        // 删第一个：按新的删除语义，后面的字帧只是【整体前移】，它的时间和画面都该原样保留
        // （用户明确要求："你不能删除后面所有字帧，你得全部向前移位"）
        val victim = state.project.chars[0]
        val victimX = geo.windowX(state, victim.startFrame).toInt()
        val glyphColors = listOf(Palette.charPlaced, Palette.charSelected)
        val colBefore = colorCount(before, victimX - 30, victimX + 30, geo.top, geo.bottom, glyphColors)
        println("[删除重画] 删除前，第 1 个字帧那一列的字形像素 = $colBefore（x=$victimX）")
        assertTrue(colBefore > 50, "删除前那一列应该有字形（实际 $colBefore 个像素）")

        // 右键点它（Press + Release 走完一次完整的鼠标动作）
        val y = geo.bodyY()
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(victimX.toFloat(), y),
            buttons = PointerButtons(isSecondaryPressed = true),
        )
        scene.sendPointerEvent(
            PointerEventType.Release,
            Offset(victimX.toFloat(), y),
        )
        val after = renderFrame(scene)

        assertEquals(1, state.project.chars.size, "放了 2 个字帧、右键删掉 1 个 → 还剩 1 个")
        val colAfter = colorCount(after, victimX - 30, victimX + 30, geo.top, geo.bottom, glyphColors)
        println("[删除重画] 删除后，同一列的字形像素 = $colAfter")
        assertEquals(
            0, colAfter,
            "右键删除后那一列还留着字形（$colAfter 个像素）—— 说明删除没有立刻重画，又在等播放蹭重画",
        )
        // 顺带确认另一列的字形还在（别把整个轨都擦掉）
        val otherX = geo.windowX(state, state.project.chars[0].startFrame).toInt()   // 删完前移上来的那个（原第 2 个）
        val otherPx = colorCount(after, otherX - 30, otherX + 30, geo.top, geo.bottom, glyphColors)
        println("[删除重画] 另一个字帧那一列的像素 = $otherPx（应该还在）")
        assertTrue(otherPx > 50, "只该删一个，另一个字帧不该消失（实际 $otherPx）")

        val out = File("build/ui-render-after-delete.png")
        out.parentFile?.mkdirs()
        out.writeBytes(assertNotNull(scene.render().encodeToData()).bytes)
        scene.close()
    }

    // ============================================================
    // 【误删防护·真事件链路】缩放中的右键不许删；干净的右键照旧删
    //
    // 【为什么要这条】守卫的判据在 DeleteSafetyTest 里已经纯逻辑测过了，但那几条是**直接调守卫**；
    // 这里要证的是**真事件链路接对了**：WaveformView 里 Press / Scroll / Release 三个钩子确实
    // 把状态喂给了守卫 —— 否则"把删除从按下挪到抬起"完全可能把右键删除整个弄坏（而且不报错）。
    // 用合成音频，所以任何机器都能跑。
    // ============================================================
    @Test
    fun zoomingNeverDeletesButACleanRightClickDoes() {
        val state = syntheticLoadedState()
        state.applyLyrics("删我啊")
        state.placeCharAt(40_000L * 4)
        state.placeCharAt(40_000L * 8)
        state.selectChar(null)
        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val geo = trackGeom(renderFrame(scene))
        val x = geo.windowX(state, state.project.chars[0].startFrame).toFloat()
        val y = geo.bodyY()
        val mods = TestModifiers.primaryPointer()

        // ① 先缩放（主修饰键+滚轮），紧接着来一次右键 —— 必须什么都不发生
        scene.sendPointerEvent(
            PointerEventType.Scroll, Offset(x, y),
            scrollDelta = Offset(0f, -1f), keyboardModifiers = mods,
        )
        scene.sendPointerEvent(PointerEventType.Press, Offset(x, y), buttons = PointerButtons(isSecondaryPressed = true))
        scene.sendPointerEvent(PointerEventType.Release, Offset(x, y))
        renderFrame(scene)
        println("[误删防护] 缩放中右键之后：字帧数 = ${state.project.chars.size}（应为 2）")
        assertEquals(2, state.project.chars.size, "★ 缩放期间的右键不许删字帧（用户报障的场景）")

        // ② 等过守卫的"静默窗"（它用真实时钟，300ms），再来一次干净的右键 —— 这次必须删掉
        Thread.sleep(350)
        scene.sendPointerEvent(PointerEventType.Press, Offset(x, y), buttons = PointerButtons(isSecondaryPressed = true))
        scene.sendPointerEvent(PointerEventType.Release, Offset(x, y))
        renderFrame(scene)
        println("[误删防护] 干净右键之后：字帧数 = ${state.project.chars.size}（应为 1）")
        assertEquals(1, state.project.chars.size, "干净的右键仍然要能删（原有功能不能丢）")
        scene.close()
    }

    // ============================================
    // 【测试 6】选中字帧必须有醒目的 UI 提示（用户报障点 2）
    // 断言两件事：① 标尺下沿的亮黄旗标只出现在"选中的那一列"
    //            ② 字形两侧多出一条贯穿轨道的高亮带（选中前那一带是背景色）
    // ============================================
    @Test
    fun selectedCharHasObviousIndicator() {
        val state = loadedState()
        state.applyLyrics("选中提示")
        state.placeCharAt(40000L * 4)
        state.placeCharAt(40000L * 12)
        assertFalse(state.isPlaying, "暂停状态也要能看出选中")

        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }

        state.selectChar(0)                     // 选中第 1 个
        val shotA = renderFrame(scene)
        val geo = trackGeom(shotA)
        state.selectChar(1)                     // 换成第 2 个
        val shotB = renderFrame(scene)

        val x0 = geo.windowX(state, state.project.chars[0].startFrame).toInt()
        val x1 = geo.windowX(state, state.project.chars[1].startFrame).toInt()
        println("[选中提示] 两个字帧的窗口 x = $x0 / $x1；标尺带 y=${geo.top}..${geo.top + 18}")

        // ① 旗标（亮黄）只该在"当前选中的那一列"的标尺带里
        val flagY0 = geo.top
        val flagY1 = geo.top + 18
        val flagOnB = colorCount(shotB, x1 - 10, x1 + 10, flagY0, flagY1, listOf(Palette.charFlag))
        val flagOffB = colorCount(shotB, x0 - 10, x0 + 10, flagY0, flagY1, listOf(Palette.charFlag))
        println("[选中提示] B 帧（选中第 2 个）：选中列旗标像素=$flagOnB，未选中列旗标像素=$flagOffB")
        assertTrue(flagOnB > 20, "选中的字帧上应该有亮黄旗标（实际 $flagOnB 个像素）")
        assertEquals(0, flagOffB, "没选中的字帧上不该有旗标（实际 $flagOffB 个像素）")

        // ② 高亮带：选中列两侧（字形外、带内）那一竖条应该整条变色
        val bandX0 = x1 + 20
        val bandX1 = x1 + 28
        var bandChanged = 0
        for (y in geo.top until geo.bottom) {
            for (x in bandX0 until bandX1) {
                if (shotA.getRGB(x, y) != shotB.getRGB(x, y)) bandChanged++
            }
        }
        println("[选中提示] 选中列右侧 8px 条带里变化的像素 = $bandChanged（贯穿整条轨道的高亮带）")
        assertTrue(
            bandChanged > 500,
            "选中后字形两侧应该有贯穿轨道的高亮带（实际只变了 $bandChanged 个像素）",
        )
        scene.close()
    }

    // ============================================
    // 【测试 7】暂停状态下按数字键输简谱：必须立刻出现在下房子里（用户报障点 3）
    //
    // 口径 = 【两帧像素 diff】：按下数字键前各渲染一帧，数"有多少像素变了"。
    // 为什么不用"数某个位置的颜色"：下房子在窗口里的位置会随布局变（混音条加了一行、
    // 标尺高度、字帧比例……），靠猜位置非常脆 —— 而"这一列里像素变没变"跟布局无关。
    // （以前的定位口径踩过坑：`lastGlyphRow` 把"钢琴卷帘上边缘的深色"当成了字形下沿，
    //   整个测量带区错位 24px，数字明明画出来了却测不到。）
    // ============================================
    @Test
    fun jianpuAppearsImmediatelyWhilePaused() {
        val state = loadedState()
        state.applyLyrics("简谱测试")
        state.placeCharAt(40000L * 4)
        state.selectChar(0)
        assertFalse(state.isPlaying, "暂停状态就要能输简谱")

        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        // 数"这个字帧那一列"里两帧之间的差异像素数（波形轨一带；x±30 覆盖字形）
        fun diffInColumn(a: BufferedImage, b: BufferedImage, x: Int): Int {
            var n = 0
            for (y in 130 until 560) {
                for (xx in (x - 30)..(x + 30)) {
                    if (a.getRGB(xx, y) != b.getRGB(xx, y)) n++
                }
            }
            return n
        }

        val before = renderFrame(scene)
        val x = trackGeom(before).windowX(state, state.project.chars[0].startFrame).toInt()

        state.setJianpu(6)                     // 模拟按数字键（键盘链路另有 KeyInputTest）
        val after = renderFrame(scene)
        val changed = diffInColumn(before, after, x)
        println("[简谱输入] 按 6 之后那一列变化的像素 = $changed（数据 jianpu=${state.project.chars[0].jianpu}）")
        assertEquals(6, state.project.chars[0].jianpu, "数字键应该写进数据")
        assertTrue(
            changed > 50,
            "按下数字键后下房子里必须立刻出现简谱数字（那一列只变了 $changed 个像素）",
        )

        // ③【八度点】↑ 加点 → 下房子上沿出现圆点（用户要求"↑/↓直接修改"）
        state.changeJianpuOctave(1)
        val withDot = renderFrame(scene)
        val dotChanged = diffInColumn(after, withDot, x)
        println("[简谱输入] 加一个高八度点后变化的像素 = $dotChanged（octave=${state.project.chars[0].jianpuOctave}）")
        assertEquals(1, state.project.chars[0].jianpuOctave, "↑ 应该记下 +1 个八度点")
        assertTrue(dotChanged > 8, "八度点画出来之后那一列必须变（只变了 $dotChanged 个像素）")

        // ④ 再按 ↑ 到上限 → 再按必须被拒绝（不能越界）
        state.changeJianpuOctave(1)
        state.changeJianpuOctave(1)
        assertEquals(2, state.project.chars[0].jianpuOctave, "两个点就是上限")
        assertTrue(
            state.statusMessage.contains("上限") || state.statusMessage.contains("八度点"),
            "到上限时要说一声：${state.statusMessage}",
        )
        scene.close()
    }

    // ============================================
    // 【测试 9】键盘链路端到端：窗口 → 焦点 → onPreviewKeyEvent → 简谱 → 重画
    // 用户报"实测键盘输入无效"。这里用离屏窗口真发一次按键事件，
    // 一路走到界面像素上，避免"单测过了但真窗口里按不动"这种假通过。
    // 口径同样是【两帧像素 diff】（跟布局无关，见测试 7 的注释）
    // ============================================
    @Test
    fun keyboardDigitReachesTheScreenEndToEnd() {
        val state = loadedState()
        state.applyLyrics("键盘测试")
        state.placeCharAt(40000L * 4)
        state.selectChar(0)

        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        fun diffInColumn(a: BufferedImage, b: BufferedImage, x: Int): Int {
            var n = 0
            for (y in 130 until 560) {
                for (xx in (x - 30)..(x + 30)) {
                    if (a.getRGB(xx, y) != b.getRGB(xx, y)) n++
                }
            }
            return n
        }

        val before = renderFrame(scene)
        val geo = trackGeom(before)
        val x = geo.windowX(state, state.project.chars[0].startFrame).toInt()

        // 【先点一下轨道】—— 模拟用户"点波形选字"，顺便把键盘焦点收回根节点
        val y = geo.bodyY()
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(x.toFloat(), y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(x.toFloat(), y))
        val afterClick = renderFrame(scene)

        // 真发一个"6"键（按下 + 抬起）
        val consumed = scene.sendKeyEvent(composeKeyDown(Key.Six))
        val after = renderFrame(scene)
        val changed = diffInColumn(afterClick, after, x)
        println("[键盘链路] 按 6：事件被消费=$consumed 数据=${state.project.chars[0].jianpu} 那一列变化=$changed")
        assertEquals(6, state.project.chars[0].jianpu, "按 6 应该把简谱写成 6")
        assertTrue(
            changed > 50,
            "按 6 之后画面里必须立刻出现那个数字（那一列只变了 $changed 个像素）",
        )
        scene.close()
    }

    // ============================================
    // 【测试 8】重构手势层之后，鼠标点击/拖动必须照样能用
    // （为了防止"点击建字帧/拖动字帧"被 key 重建打断，手势挪到了身份稳定的 Box 上；
    //   这个测试就是那次重构的回归保险）
    // ============================================
    @Test
    fun mouseClickAndDragStillWork() {
        val state = loadedState()
        state.applyLyrics("拖动我")
        state.placeCharAt(40000L * 4)              // 第 1 个字放在 4s
        assertFalse(state.isPlaying, "暂停状态下也要能点、能拖")

        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        val geo = trackGeom(img)

        // ============================================
        // ①【左键单击】= 只挪播放条（用户定的规则："鼠标单击是更改播放条位置"）
        //    注意：以前的规则是"左键单击建字帧"，所以这条测试是【反过来】的 ——
        //    现在单击必须【不】建字帧，只把播放条挪过去（播放/暂停都生效）。
        // ============================================
        val clickX = geo.windowX(state, 40000L * 16)      // 16s 处（空白）
        val y = geo.bodyY()
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(clickX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(
            PointerEventType.Release,
            Offset(clickX, y),
        )
        renderFrame(scene)
        println(
            "[鼠标手势] 单击后：已放置字帧数 = ${state.project.chars.count { it.isPlaced }}，" +
                "播放条 = ${state.position}（目标是 ${40000L * 16}）",
        )
        assertEquals(1, state.project.chars.count { it.isPlaced }, "★ 单击【不该】建字帧（建字帧要 Alt+左键）")
        val seekErr = kotlin.math.abs(state.position - 40000L * 16)
        assertTrue(seekErr < 40000L * 0.2f, "单击应该把播放条挪到点击处附近（差 ${seekErr} 帧）")

        // ============================================
        // ①·五【Alt+左键】= 在点击处建字帧（用户定的规则："alt+鼠标左键是创建字帧"）
        //    键盘修饰键要在 Press 事件里带上 —— WaveformView 就是在 Press 时记下 Alt 状态的。
        // ============================================
        val altX = geo.windowX(state, 40000L * 20)        // 20s 处（空白）
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(altX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
            keyboardModifiers = PointerKeyboardModifiers(isAltPressed = true),   // ★ 按住 Alt
        )
        scene.sendPointerEvent(
            PointerEventType.Release,
            Offset(altX, y),
            keyboardModifiers = PointerKeyboardModifiers(isAltPressed = true),
        )
        renderFrame(scene)
        println("[鼠标手势] Alt+单击后：已放置字帧数 = ${state.project.chars.count { it.isPlaced }}")
        assertEquals(2, state.project.chars.count { it.isPlaced }, "★ Alt+左键应该建出一个字帧")

        // ②【拖动字帧】→ 位置必须跟着鼠标走（手势没被 key 重建打断）
        // 【先把字帧拉长到 1 秒】字形命中区 = 字形半宽 ∪ 时值长度；300ms 的字帧只有 ~12px 宽，
        // 而 Compose 的拖动要等鼠标移动超过"触摸斜率"（约 10~16px）才认，起点会被推到命中区外。
        // 这不是 bug，是测试构造问题 —— 拉长到 1 秒（~39px）就稳了。
        state.resizeChar(0, "end", 40000L * 5)
        val first = state.project.chars[0]        // 列表按时间排：第 0 个仍是 4s 那个
        val before = first.startFrame
        val dragFrom = geo.windowX(state, before) + 15f        // 字形中段（离左右边缘都 > 6px）
        // ★ 拖字帧必须落在"小房子"上：y 在波形区的话那是"擦洗播放条"（见 TrackGeom.houseY）
        val dragY = geo.houseY()
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(dragFrom, dragY),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        // 分几次移动（真实拖动是一串 Move 事件；一次跳太远会和"触摸斜率"判定打架）
        for (step in 1..12) {
            scene.sendPointerEvent(
                PointerEventType.Move,
                Offset(dragFrom + 5f * step, dragY),            // 小步长：模拟真实鼠标的连续移动
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            renderFrame(scene)                                  // 让手势协程有机会处理
        }
        scene.sendPointerEvent(
            PointerEventType.Release,
            Offset(dragFrom + 60f, dragY),
        )
        renderFrame(scene)
        val after = state.project.chars[0].startFrame
        println("[鼠标手势] 拖动：startFrame $before → $after")
        assertTrue(after != before, "拖动字帧应该改变它的位置（手势被重建打断的话这里就不会变）")
        scene.close()
    }

    // ============================================
    // 【测试 10】带鼠标抖动的"单击"也必须把播放条挪到点的地方（用户报障点）
    //
    // 用户原话："当前无选中字帧的时候鼠标左键单击怎么能从头播放呢？
    //           应该要让播放条到鼠标点的地方，注意音频也是"
    //
    // 【真因】真实鼠标按下去手一定抖 1~3 像素，而 Compose 给鼠标的拖动阈值（slop）约 1px：
    //   抖一下就被旁边的 detectDragGestures 当成拖动并 consume，
    //   tap 手势发现事件被消费就取消 —— 单击回调根本不执行；
    //   而"在空白处拖动"当时什么都不做 → 这一下彻底白按：播放条没动、音频没动，
    //   接着按播放自然还是从 0:00 开始。
    //
    // 这个测试就是那次报障的回归保险：按下点固定，松手时漂 1~3px，播放条必须落在【按下点】。
    // ============================================
    @Test
    fun clickWithMouseJitterStillSeeks() {
        val state = loadedState()
        state.applyLyrics("抖动")
        assertFalse(state.isPlaying, "这个测试在暂停状态下跑")
        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        val geo = trackGeom(img)
        val pressX = geo.windowX(state, 40000L * 12)      // 12s 处按下
        val y = geo.bodyY()

        // ①【基准】一次干净的单击（鼠标一动不动）：这就是"我点的地方"
        state.seek(0L)
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(pressX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(pressX, y))
        renderFrame(scene)
        val clean = state.position
        assertTrue(clean > 0L, "干净单击本身就该把播放条挪过去（基准值 $clean）")

        // ②【回归】按下之后手抖 1~3 像素再松开：落点必须和干净单击【一模一样】
        //    （判据不写"算出来的期望帧"—— 窗口坐标和组件坐标差几个像素，容易把测试自己写错；
        //      这里直接跟基准比，正是用户要的那句话："单击要把播放条放到我点的地方"）
        for (drift in listOf(1, 2, 3, 4)) {              // 覆盖实测的手抖范围（0~4px）
            state.seek(0L)                               // 先回 0，好看出到底动没动
            scene.sendPointerEvent(
                PointerEventType.Press, Offset(pressX, y),
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            scene.sendPointerEvent(
                PointerEventType.Move, Offset(pressX + drift, y + drift),   // 按下之后手往右下抖
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            scene.sendPointerEvent(PointerEventType.Release, Offset(pressX + drift, y + drift))
            renderFrame(scene)
            println("[抖动单击] 抖 ${drift}px → 播放条 ${state.position}（干净单击 = $clean）")
            assertEquals(
                clean, state.position,
                "抖 ${drift}px 的单击必须和干净单击落在同一处（实际 ${state.position}，基准 $clean）",
            )
        }
        scene.close()
    }

    // ============================================
    // 【测试 13】单击字帧 = 只选中，播放条一动都不动（用户 2026-09-24 修订的规则）
    //
    // 用户原话："鼠标单击想选中字帧的时候还得让它能选中，不用 alt，
    //           而且单单选中这个工作应该对播放条无影响，
    //           我想要从某个字帧开始播放我自己通过暂停、播放实现就好"
    //
    // 所以：选中 = 纯粹的"编辑目标标记"（填简谱/改边界/删除作用在它身上），
    //       想从它开始听 = 选中 → 播放 → 暂停（暂停会把播放条拉回选中字帧）→ 再播放。
    // ============================================
    @Test
    fun clickOnCharFrameSelectsItWithoutMovingThePlayhead() {
        val state = loadedState()
        state.applyLyrics("选中我")
        state.placeCharAt(40000L * 8)                // 8s 处放一个
        state.resizeChar(0, "end", 40000L * 9)       // 拉长到 1 秒，好点中
        state.selectChar(null)                       // 先取消选中，看这一下能不能选中
        state.seek(40000L * 2)                       // 播放条先停在 2s
        val posBefore = state.position
        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        val geo = trackGeom(img)
        val onFrameX = geo.windowX(state, 40000L * 8)            // ★ 点字帧的【竖线】（小房子中心）
        val y = geo.houseY()          // ★ 且 y 要落在"小房子"上（见 TrackGeom.houseY）

        // ①【主修饰键+单击字帧的小房子】→ 选中它，播放条不许动（macOS = ⌘，Win/Linux = Ctrl）
        //    （第二十三轮改：普通单击现在会"定位 + 顺带选中"，"只选中"改由 Ctrl+单击承担）
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(onFrameX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
            keyboardModifiers = TestModifiers.primaryPointer(),
        )
        scene.sendPointerEvent(
            PointerEventType.Release, Offset(onFrameX, y),
            keyboardModifiers = TestModifiers.primaryPointer(),
        )
        renderFrame(scene)
        println("[选中] ${TestModifiers.primaryName}+单击：选中=${state.project.selectedChar} 播放条 ${posBefore} → ${state.position}")
        assertEquals(0, state.project.selectedChar, "主修饰键+单击字帧应该选中它")
        assertEquals(posBefore, state.position, "★ 主修饰键+单击只选中，不许动播放条")

        // ①·五【普通单击字帧】→ 定位播放条 + 顺带选中（用户报障"单击改不了播放条"的正解）
        state.selectChar(null)
        val posBefore2 = state.position
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(onFrameX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(onFrameX, y))
        renderFrame(scene)
        println("[选中] 普通单击字帧：选中=${state.project.selectedChar} 播放条 ${posBefore2} → ${state.position}")
        assertEquals(0, state.project.selectedChar, "普通单击字帧也要选中它")
        assertTrue(state.position != posBefore2, "★ 普通单击必须能改播放条位置（不再被'只选中'吞掉）")
        assertEquals(1, state.project.chars.size, "单击字帧不该建出新字帧")

        // ②【单击空白】→ 只挪播放条，选中保持不变（这样"选中着目标 + 到处试听"可以并存）
        val emptyX = geo.windowX(state, 40000L * 20)
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(emptyX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(emptyX, y))
        renderFrame(scene)
        val expected = state.timeline.frameAt(emptyX - geo.left, geo.width.toFloat())
        println("[选中] 点空白后：播放条=${state.position}（期望约 $expected）选中=${state.project.selectedChar}")
        assertTrue(
            kotlin.math.abs(state.position - expected) < 40000L,
            "单击空白应该把播放条挪过去（实际 ${state.position}，期望约 $expected）",
        )
        assertEquals(0, state.project.selectedChar, "点空白不该把选中弄丢（选中与定位互不干扰）")
        assertEquals(1, state.project.chars.size, "点空白（没按 Alt）不该建字帧")
        scene.close()
    }

    // ============================================
    // 【测试 11】在空白处按住左右拖 = 擦洗播放条（不建字帧、不选字帧）
    // 这条既是"抖动单击"那条的底层机制，也是 DAW 里常用的擦洗手势。
    // ============================================
    @Test
    fun dragOnEmptySpaceScrubsThePlayhead() {
        val state = loadedState()
        state.applyLyrics("擦洗")
        assertFalse(state.isPlaying)
        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        val geo = trackGeom(img)
        val startX = geo.windowX(state, 40000L * 6)
        val y = geo.bodyY()

        scene.sendPointerEvent(
            PointerEventType.Press, Offset(startX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        for (step in 1..10) {                              // 往右拖 10 步、共 100px
            scene.sendPointerEvent(
                PointerEventType.Move, Offset(startX + 10f * step, y),
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            renderFrame(scene)
        }
        scene.sendPointerEvent(PointerEventType.Release, Offset(startX + 100f, y))
        renderFrame(scene)

        val expected = state.timeline.frameAt(startX + 100f - geo.left, geo.width.toFloat())
        println("[擦洗] 播放条 ${state.position}（期望约 $expected）字帧数=${state.project.chars.size}")
        assertTrue(
            kotlin.math.abs(state.position - expected) < 40000L,   // 1 秒容差（拖动过程中有事件节流）
            "在空白处拖动应该擦洗播放条：实际 ${state.position}，期望约 $expected",
        )
        assertEquals(0, state.project.chars.size, "擦洗（不按 Alt）不该建出字帧")
        scene.close()
    }

    // ============================================
    // 【测试 12】抖动的单击【不许】把字帧挪走
    // 拖动识别阈值对鼠标只有约 1px，没有抖动过滤的话，"点一下字帧"就会把它悄悄移走 20~70ms。
    // ============================================
    @Test
    fun jitterClickDoesNotNudgeACharFrame() {
        val state = loadedState()
        state.applyLyrics("别动我")
        state.placeCharAt(40000L * 8)
        state.resizeChar(0, "end", 40000L * 9)             // 拉长到 1 秒，保证点得中
        val before = state.project.chars[0].startFrame
        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        val geo = trackGeom(img)
        // 点在字帧中段（离左右边缘都远）
        val clickX = geo.windowX(state, 40000L * 8 + 20000L)
        val y = geo.bodyY()

        scene.sendPointerEvent(
            PointerEventType.Press, Offset(clickX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(
            PointerEventType.Move, Offset(clickX + 2f, y + 1f),      // 抖 2px
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(clickX + 2f, y + 1f))
        renderFrame(scene)
        println("[抖动保护] 字帧起点 $before → ${state.project.chars[0].startFrame}")
        assertEquals(before, state.project.chars[0].startFrame, "抖 2px 的单击不许改动字帧的时间")
        scene.close()
    }

    // ============================================
    // 【造键盘事件】桌面端 Compose 的 KeyEvent 里包的是它自己的内部对象
    // （不是 AWT 事件），所以要用 Compose 的工厂函数来造，它标了 @InternalComposeUiApi。
    // 真窗口里这个事件由系统送进来，只有测试需要自己造。
    // ============================================
    @OptIn(InternalComposeUiApi::class)
    private fun composeKeyDown(key: Key): androidx.compose.ui.input.key.KeyEvent =
        androidx.compose.ui.input.key.KeyEvent(
            key = key,
            type = KeyEventType.KeyDown,
        )

    // ============================================
    // 【回归】字帧首尾相接时，单击"时值中部"仍能定位播放条（用户报障点）
    //
    // 用户原话："鼠标点击更改播放条位置又坏了"。
    // 根因：导入 QRC / 音游谱面之后字帧是【铺满整首、首尾相接】的，而老的命中判定
    // 把【整个时值范围】都算成"点在字帧上" → 点哪儿都被吞成"只选中"，定位彻底失效。
    //
    // 修法（见 CharFrameOverlay.hitChar 的 wide 参数）：单击只认"竖线附近的字形区"，
    // 时值中部还给"单击空白 = 定位"；拖动/右键仍用宽松判定。
    // 这条测试就是那个场景的可执行版本 —— 以前只测过"稀疏字帧"，漏掉了密布这一半。
    // ============================================
    @Test
    fun clickSeeksThroughDenseCharFrames() {
        val state = loadedState()
        // 用真实 QRC 导入：字帧首尾相接铺满全曲（正是用户遇到的情形）
        state.applyImportedLyrics(
            tuner.lyrics.LyricsImport.parse(File("src/desktopTest/resources/qrc/1001.qrc"))
        )
        assertTrue(state.project.frameCount > 100, "导入后应是密集字帧（现在 ${state.project.frameCount}）")
        state.selectChar(null)

        val W = Constants.WINDOW_WIDTH
        val H = Constants.WINDOW_HEIGHT
        val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        val geo = trackGeom(img)
        // 【两种 y，对应两种意图】(见 WaveformView.yOnHouse 的说明)
        //   · 波形区（房子带之外）：单击 = 定位播放条
        //   · 房子带上（轨道顶/底那两条）：单击 = 选中那个字帧
        // 波形轨高约 312px：标尺 21 + 上房子约 38 → 房子带大约在 [23, 59]；
        // 取 +30 落在上房子里、取 +150 落在中间的波形区。
        val houseY = geo.top + 30f
        val waveY = geo.top + 150f

        // ① 点"第 3 个字帧的时值中部"（离它的竖线很远、y 在波形区）→ 必须定位播放条
        val ch = state.project.chars[3]
        val midFrame = (ch.startFrame + ch.endFrame) / 2
        val midX = geo.windowX(state, midFrame)
        val before = state.position
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(midX, waveY),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(midX, waveY))
        val after = state.position
        println("[密集字帧] 点波形区 x=$midX：播放条 $before → $after（选中=${state.project.selectedChar}）")
        assertTrue(after != before, "★ 字帧密布时点波形区也要能定位播放条（不能被吞成选中）")
        // 落点精度：允许 2 个像素的量化误差（frameAt 是整像素换算）
        val framesPerPx = state.timeline.framesPerPixel
        assertTrue(
            kotlin.math.abs(after - midFrame) <= (framesPerPx * 2).toLong() + 1,
            "落点应贴近点的位置（期望 ≈$midFrame，实际 $after）",
        )

        // ①·五【用户报障的确切场景】点"两个房子之间的空地"（x = 相邻两根竖线的中点，
        // y 就在房子带上）→ 必须定位播放条。老 bug：命中半径固定 19px、密集字帧间距只有
        // 十几像素，命中区互相重叠 → 点哪儿都被判成"选中"，播放条不动。
        // 修复：命中半径收窄到"邻居间距的 30%"（见 hitChar），两个房子之间留出 40% 的空隙。
        val chA = state.project.chars[3]
        val chB = state.project.chars[4]
        val gapMidX = (geo.windowX(state, chA.startFrame) + geo.windowX(state, chB.startFrame)) / 2f
        state.seek(0L)                       // 先把播放条挪开：前一步①已定位到同一点，不挪开会误判"没动"
        val beforeGap = state.position
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(gapMidX, houseY),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(gapMidX, houseY))
        renderFrame(scene)
        println("[密集字帧] 点两房子之间空地 x=$gapMidX（y=房子带）：播放条 $beforeGap → ${state.position}，选中=${state.project.selectedChar}")
        assertTrue(state.position != beforeGap, "★ 点两个房子之间的空地必须定位播放条（用户报障场景）")
        assertTrue(state.project.selectedChar == null, "点空地不该被吞成选中（实际选中 ${state.project.selectedChar}）")

        // ② 点同一个字帧的【小房子】→ 仍然是"只选中、播放条一动不动"（原行为不能丢）
        val x0 = geo.windowX(state, ch.startFrame)
        val posBefore = state.position
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(x0, houseY),
            buttons = PointerButtons(isPrimaryPressed = true),
            keyboardModifiers = TestModifiers.primaryPointer(),
        )
        scene.sendPointerEvent(
            PointerEventType.Release, Offset(x0, houseY),
            keyboardModifiers = TestModifiers.primaryPointer(),
        )
        println("[密集字帧] ${TestModifiers.primaryName}+点房子 x=$x0：播放条 $posBefore → ${state.position}，选中=${state.project.selectedChar}")
        assertEquals(posBefore, state.position, "主修饰键+点字帧的小房子只选中，不动播放条")
        assertEquals(3, state.project.selectedChar, "应该选中第 4 个字帧（下标 3）")

        // ③ 右键删字帧仍然宽松命中（点波形区中部也能删）—— 两种口径各管各的意图
        // ★ 必须发完整的 Press + Release：误删防护（CleanClickGuard）之后删除挂在
        //   【抬起时】确认"干净的右键"才执行（按下只记候选）—— 老写法只发 Press 是删不掉的。
        val countBefore = state.project.frameCount
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(midX, waveY),
            buttons = PointerButtons(isSecondaryPressed = true),
        )
        scene.sendPointerEvent(
            PointerEventType.Release, Offset(midX, waveY),
        )
        renderFrame(scene)
        println("[密集字帧] 右键点波形区中部：字帧数 $countBefore → ${state.project.frameCount}")
        assertEquals(countBefore - 1, state.project.frameCount, "右键在字帧时值内也要能删掉它")

        scene.close()
    }

    // ============================================
    // 【测试 14·补】真实鼠标"点击"的事件形态：按下 → 一串微小 Move（手抖/125Hz 回报率）→ 松手。
    // 真实鼠标一次单击会带上 5~30 个 Move 事件（每个 ±0~2px），以前的测试只发"一次 Move"，
    // 漏掉了"多次小位移累积"这条真实路径。这里钉死：无论中间抖多少次，落点必须和干净单击一致。
    // ============================================
    @Test
    fun jitterBurstClickLandsLikeCleanClick() {
        val state = loadedState()
        assertFalse(state.isPlaying, "这个测试在暂停状态下跑")
        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        val geo = trackGeom(img)
        val pressX = geo.windowX(state, 40000L * 12)      // 12s 处按下
        val y = geo.bodyY()

        // ①【基准】一次干净的单击（鼠标一动不动）
        state.seek(0L)
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(pressX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(pressX, y))
        renderFrame(scene)
        val clean = state.position
        assertTrue(clean > 0L, "干净单击本身就该把播放条挪过去（基准值 $clean）")

        // ②【真实抖动串】按下后连发 16 次 ±1px 的小 Move（模拟 125Hz 鼠标在 128ms 内的抖动），
        //    再松开。注意：单次位移都小于拖动阈值，但事件次数是真实鼠标的量级。
        for (burst in 0 until 3) {
            state.seek(0L)
            scene.sendPointerEvent(
                PointerEventType.Press, Offset(pressX, y),
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            var sign = 1
            for (i in 1..16) {
                val drift = (if (i % 2 == 0) 1 else -1) * sign * (1 + (i % 2))
                scene.sendPointerEvent(
                    PointerEventType.Move, Offset(pressX + drift, y),
                    buttons = PointerButtons(isPrimaryPressed = true),
                )
                sign = -sign
            }
            scene.sendPointerEvent(PointerEventType.Release, Offset(pressX + 1f, y))
            renderFrame(scene)
            println("[抖动串] 第 ${burst + 1} 串 16 次小 Move → 播放条 ${state.position}（干净单击 = $clean）")
            assertEquals(
                clean, state.position,
                "抖动串单击必须和干净单击落在同一处（实际 ${state.position}，基准 $clean）",
            )
        }
        scene.close()
    }

    // ============================================
    // 【测试 14·六】Alt+按下（手抖成拖动）必须和 Alt+单击行为完全一致 ——
    // 手势解耦后"单击与拖动"共用同一套 Alt 判定（altPressAction）：
    //   · Alt+空白：两条路径都建字帧，且建在【按下点】
    //   · Alt+房子：两条路径都定位 + 选中（和普通单击一样）
    // ============================================
    @Test
    fun altDragStartBehavesLikeAltClick() {
        val state = loadedState()
        state.applyLyrics("建帧")
        state.placeCharAt(40000L * 8)
        state.resizeChar(0, "end", 40000L * 9)   // 8s~9s 有一个字帧，好测"点房子"分支
        state.selectChar(null)
        assertFalse(state.isPlaying, "这个测试在暂停状态下跑")
        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        val img = renderFrame(scene)
        val geo = trackGeom(img)

        // ①【Alt+空白 → 拖动路径】按下 Alt 后按住并移动（超过拖动阈值 → tap 取消、drag 接手）
        val placeX = geo.windowX(state, 40000L * 16)
        val bodyY = geo.bodyY()
        val before = state.project.frameCount
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(placeX, bodyY),
            buttons = PointerButtons(isPrimaryPressed = true),
            keyboardModifiers = PointerKeyboardModifiers(isAltPressed = true),
        )
        for (step in 1..4) {   // 移动超过拖动阈值（真实手抖量级），让 drag 路径接手
            scene.sendPointerEvent(
                PointerEventType.Move, Offset(placeX + 3f * step, bodyY),
                buttons = PointerButtons(isPrimaryPressed = true),
                keyboardModifiers = PointerKeyboardModifiers(isAltPressed = true),
            )
            renderFrame(scene)
        }
        scene.sendPointerEvent(
            PointerEventType.Release, Offset(placeX + 12f, bodyY),
            keyboardModifiers = PointerKeyboardModifiers(isAltPressed = true),
        )
        renderFrame(scene)
        println("[Alt+拖动] 空白处按下拖动：字帧数 $before → ${state.project.frameCount}")
        assertEquals(before + 1, state.project.frameCount, "★ Alt+空白手抖成拖动也要建出字帧")
        // 建在按下点附近（按 Alt 规则：以 pressX 为准，不是松手处）
        val placed = state.project.chars.first { it.isPlaced && it.startFrame > 40000L * 10 }
        val expectFrame = state.timeline.frameAt(placeX - geo.left, geo.width.toFloat())
        assertTrue(
            kotlin.math.abs(placed.startFrame - expectFrame) < 40000L,
            "新字帧应建在按下点附近（实际 ${placed.startFrame}，期望约 $expectFrame）",
        )

        // ②【Alt+房子 → 拖动路径】点 8s 字帧的小房子：应定位 + 选中（和单击一样，不是移动字帧）
        state.selectChar(null)
        state.seek(40000L * 2)
        val posBefore2 = state.position
        val houseX = geo.windowX(state, 40000L * 8)
        val houseY = geo.houseY()
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(houseX, houseY),
            buttons = PointerButtons(isPrimaryPressed = true),
            keyboardModifiers = PointerKeyboardModifiers(isAltPressed = true),
        )
        for (step in 1..4) {
            scene.sendPointerEvent(
                PointerEventType.Move, Offset(houseX + 2f * step, houseY),
                buttons = PointerButtons(isPrimaryPressed = true),
                keyboardModifiers = PointerKeyboardModifiers(isAltPressed = true),
            )
            renderFrame(scene)
        }
        scene.sendPointerEvent(
            PointerEventType.Release, Offset(houseX + 8f, houseY),
            keyboardModifiers = PointerKeyboardModifiers(isAltPressed = true),
        )
        renderFrame(scene)
        println("[Alt+拖动] 房子上按下拖动：选中=${state.project.selectedChar} 播放条 $posBefore2 → ${state.position}")
        assertEquals(0, state.project.selectedChar, "★ Alt+房子手抖成拖动也要选中它（和单击一样）")
        assertTrue(state.position != posBefore2, "★ Alt+房子手抖成拖动也要定位播放条（和单击一样）")
        // 字帧没被"拖动"挪走（Alt 不是移动手势 —— 移动是普通拖动的事）
        assertEquals(40000L * 8, state.project.chars[0].startFrame, "Alt+房子不该把字帧拖走")

        scene.close()
    }
}
