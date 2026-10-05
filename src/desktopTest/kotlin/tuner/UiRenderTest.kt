// 离屏渲染测试：把界面真画出来再用像素断言布局。用 ImageComposeScene 而不是截屏工具，
// 因为本机 app 窗口被别的窗口遮挡，xwd/ffmpeg 抓回来的是"屏幕 + app"的混合体（实测确认）；
// 离屏渲染不经过窗口管理器，才是可信的"界面画对了没有"的证据。跑法：./run.sh desktopTest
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
// 给离屏场景发指针事件要显式带上修饰键（WaveformView 靠它判断 Alt+左键）
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Density

import java.io.File
import javax.imageio.ImageIO
import java.awt.image.BufferedImage

import tuner.app.TunerState
import tuner.ui.CharGlyph
import tuner.ui.Palette
import tuner.ui.TunerScreen

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class UiRenderTest {

    // 钢琴窗两个八度的行数 —— 和 PianoRollView 里的 ROWS 对齐
    private val ROWS = 24

    private val openedStates = mutableListOf<TunerState>()

    // 关玩家：AudioPlayer 里有写音频的线程和一条打开的声卡输出线，不关它会一直活着。
    // 实测后果：整套测试跑到后面，解码异步链路会卡住（单跑全绿、整套偶发"正在解码…"超时）。
    @AfterTest
    fun closeOpenedPlayers() {
        for (st in openedStates) runCatching { st.player?.close() }
        openedStates.clear()
    }

    // 解码结果由 TestAudio 全测试共用（只解一次，见 TestAudio.kt）
    private fun loadedState(): TunerState {
        val s = TestAudio.state()
        openedStates.add(s)
        // 谱图是后台异步算的（约 1 秒）：开着它，同一段代码在算好前/算好后像素不同，
        // 而本文件多条断言是"按颜色数像素"的，必须画面确定。谱图渲染另有 SpectrogramTest 守。
        if (s.showSpectrogram) s.toggleSpectrogram()
        return s
    }

    // 合成音频版：版式/交互用例跟音频里是什么歌无关，不该被那个 400MB 素材卡住
    // （否则在没放素材的机器上全都不跑，见 TestAudio.syntheticState）
    private fun syntheticLoadedState(seconds: Int = 20): TunerState {
        val s = TestAudio.syntheticState(seconds = seconds)
        openedStates.add(s)
        if (s.showSpectrogram) s.toggleSpectrogram()   // 画面必须确定，同 loadedState
        return s
    }

    // 颜色 → 便于断言的 ARGB 整数
    private fun argb(c: androidx.compose.ui.graphics.Color): Int {
        fun ch(v: Float) = (v * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(c.red) shl 16) or (ch(c.green) shl 8) or ch(c.blue)
    }

    private fun rgb(img: BufferedImage, x: Int, y: Int): Int = img.getRGB(x, y) and 0xFFFFFF

    // 某个调色板颜色在画面里的包围盒（没有则 null）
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

    // 播放线在波形轨画布里的 x（负数 = 溢出到画布左边之外）
    private fun timeline_xOfNegative(state: tuner.app.TunerState): Float {
        val t = state.timeline
        return ((state.position - t.startFrame) / t.framesPerPixel).toFloat()
    }

    // 两幅图的差异包围盒，没有差异返回 null（Java 没有 PIL 的 ImageChops）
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

    // 主界面离屏渲染：主题底色 + 四条轨道按顺序排布 + 标尺在最上面。防的是"界面结构被改坏、
    // 轨道没铺满、字帧/简谱没画出来"这类只有看图才知道的问题。
    @Test
    fun mainScreenRendersAllFourTracks() {
        val state = loadedState()

        state.applyLyrics("四万秋啊——\n中古汉语")
        state.placeCharAt(40000L)                 // 1s
        state.placeCharAt(160000L)                // 4s
        state.placeCharAt(320000L)                // 8s
        state.placeCharAt(480000L)                // 12s
        state.selectChar(1)                       // 选中第二个（看选中配色）
        // 填简谱，验证下房子里的数字真的画出来
        state.selectChar(0); state.setJianpu(6)
        state.selectChar(1); state.setJianpu(1)
        state.selectChar(2); state.setJianpu(3)
        state.selectChar(3); state.setJianpu(0)    // 0 = 休止符
        state.addKeyframeAt(0L)
        state.changeKeyframe(2)
        state.seek(40000L * 3)                    // 播放线放到 3s（画面中间偏左）
        // 选中放最后：加关键帧会清掉字帧选中，放最后截图里才有完整的选中提示（高亮柱+旗标）
        state.selectChar(1)                       // 选中第 2 个字帧（"万"）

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

        // 检测口径：drawLine 画的波形带约 0.75 合成系数（实测 wave(79,195,247) → (64,152,192)），
        // 精确比对会全落空 → 波形这类描线色用色相判定；底色/行色这类大色块仍用精确比对。
        fun isCyan(r: Int, g: Int, b: Int) = b > r + 60 && g > r + 40 && g > b - 70

        // 逐行数青色像素找出波形带；轨道列左边界取标尺左边缘 —— 写死 x>=270 会把左栏的
        // 青色按钮也数进来（左栏宽随版式变过），取标尺边缘永远不会过期。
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
        // 波形中间的中线会把一条波形切成上下两段：间隔 <= 4px 的相邻带要合并，
        // 否则上下半波会被当成两条轨道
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

        var lane = 0
        for (y in 0 until H step 3) lane += rowCount(img, y, Palette.laneBg, tol = 4)
        val laneRatio = lane.toDouble() / (W.toDouble() * (H / 3))
        println("[UI] laneBg 占比 = %.1f%%".format(laneRatio * 100))
        assertTrue(laneRatio > 0.40, "laneBg 应占画面主体，实际 %.1f%%".format(laneRatio * 100))

        assertTrue(bigBands.size >= 2, "应能看到概览条与细节波形两条青色带，实际 ${bigBands.size}")
        val overviewBand = bigBands.first()
        val waveBand = bigBands[1]
        println("[UI] 概览条 y=${overviewBand.first}..${overviewBand.last}（高 ${overviewBand.last - overviewBand.first}）")
        println("[UI] 细节波形 y=${waveBand.first}..${waveBand.last}（高 ${waveBand.last - waveBand.first}）")
        assertTrue(
            overviewBand.last - overviewBand.first > 20,
            "概览条太矮，疑似没铺满分配高度：${overviewBand.last - overviewBand.first}px",
        )
        // 带高 = 波形幅度，跟这段音频有多响有关，不能拿绝对值当"铺满了"的判据
        // （引子偏轻带子自然窄）→ 改用与素材无关的判据：细节带不该比概览带矮，
        // 真正的"铺满"由后面标尺顶→钢琴窗顶的几何量断言。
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

        // 行色必须精确比对，不许放容差：波形轨里有 (28,31,39) 这类与黑键行只差 1~3 的
        // 混合色（高亮带/字帧填充叠出来的），一放宽容差就会把波形轨当成钢琴卷帘，
        // 轨道几何全错。另外谱图会盖住行色，所以 loadedState() 先关谱图。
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

        val ruler = assertNotNull(bboxOf(img, Palette.rulerBg, tol = 0), "应有波形标尺(rulerBg)")
        println("[UI] 标尺 bbox = $ruler")
        assertTrue(ruler.x1 - ruler.x0 > W / 2, "标尺应横跨大半宽度，实际 ${ruler.x1 - ruler.x0}")
        assertTrue(
            ruler.y0 <= waveBand.first + 3,
            "标尺应紧贴细节波形顶部（标尺 y0=${ruler.y0}, 波形 y0=${waveBand.first}）",
        )

        val black = assertNotNull(bboxOf(img, Palette.pianoBlackRow, tol = 0), "应有钢琴黑键行")
        val white = assertNotNull(bboxOf(img, Palette.pianoWhiteRow, tol = 0), "应有钢琴白键行")
        println("[UI] 钢琴黑键行 bbox = $black")
        println("[UI] 钢琴白键行 bbox = $white")
        assertTrue(waveBand.last < black.y0, "细节波形应在钢琴卷帘上方")
        assertTrue(
            black.y1 - black.y0 > 100,
            "钢琴卷帘太矮，疑似没铺满分配高度：${black.y1 - black.y0}px",
        )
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

        val kf = assertNotNull(bboxOf(img, Palette.keyframeLine, tol = 40), "应有变调关键帧曲线")
        println("[UI] 变调曲线 bbox = $kf")
        assertTrue(kf.y0 > black.y0, "变调轨应在钢琴卷帘下方（${kf.y0} vs ${black.y0}）")

        var bestX = -1
        var bestN = 0
        for (x in 0 until W) {
            val n = colCount(img, x, Palette.playhead, tol = 20)
            if (n > bestN) { bestN = n; bestX = x }
        }
        println("[UI] 播放线 x=$bestX 覆盖 $bestN 行")
        assertTrue(bestN > 300, "播放线应贯穿多轨（实际只有 $bestN 行）")

        val charBox = bboxOf(img, Palette.charPlaced, tol = 60)
        assertNotNull(charBox, "已放置的字帧应画出手稿那个字形(charPlaced)")

        // ⑦-补 字形里的歌词字必须真的画出来（用户报过"有框没字"）：叠加文字层原来用
        // onSizeChanged 存的画布尺寸，布局阶段才回调，第一帧组合时是 0×0 → 字号只有 3.7px；
        // 改用 BoxWithConstraints 才正常。所以必须断言文字像素 > 0，光有框不算过。
        var textPx = 0
        var selPx = 0
        val laneTop = ruler0Top(img)
        val laneBot = laneTop + 90                        // 上房子所在的高度范围（留点余量）
        for (y in laneTop until minOf(laneBot, H)) {
            for (x in trackX0 until W) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                // 未选中字文字色 iconFg(207,216,220)；选中字文字色 charSelected(255,167,38)
                if (kotlin.math.abs(r - 207) <= 30 && kotlin.math.abs(g - 216) <= 30 && kotlin.math.abs(b - 220) <= 30) textPx++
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

        val statusTop = H - 24                       // StatusBar = 24dp
        println("[UI] 变调曲线底 y=${kf.y1}，状态栏上沿 y=$statusTop")
        assertTrue(
            kf.y1 >= statusTop - 130,
            "变调轨离状态栏太远，说明轨道没铺满（曲线底 ${kf.y1} vs 状态栏 $statusTop）",
        )

        var pureWhite = 0
        for (y in 0 until H) {
            for (x in 0 until W) {
                if (rgb(img, x, y) == 0xFFFFFF) pureWhite++
            }
        }
        println("[UI] 纯白像素 = $pureWhite")
        assertTrue(pureWhite < W * H / 100, "纯白像素过多（${pureWhite}），疑似有大片未绘制区域")
    }

    // 空态渲染不能崩：还没打开音频时的界面（手稿要求此时给出明确引导）
    @Test
    fun emptyStateRendersWithoutAudio() {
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

        var lane = 0
        for (y in 0 until img.height step 3) lane += rowCount(img, y, Palette.laneBg, tol = 4)
        val ratio = lane.toDouble() / (img.width.toDouble() * (img.height / 3))
        println("[UI] 空态 laneBg 占比 = %.1f%%".format(ratio * 100))
        assertTrue(ratio > 0.40, "空态底色也应铺满，实际 %.1f%%".format(ratio * 100))

        // 空态必须给出看得见的引导：用户报过"我在任何地方打的字帧全都出现在了最开头"
        // （空态时间轴长度为 0，点哪儿都堆到 0:00.000；命令层已守门，这里守提示）。
        // 本机有素材时会先显示「音频解码中…」、没有时是「先点左上『打开音频』…」，
        // 所以按颜色+位置断言，不锁死文案：iconFg 以 55% 压在 laneBg 上 ≈ (124,130,133)。
        var hintPx = 0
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

        // 歌词框必须够长（用户要求）：取输入框底色（框内右侧采样，避开提示文字），
        // 数这一底色在左栏连续铺了多少行 = 框高。采样点按 Font.scaled 算，
        // 写死 (238,130) 的话面板一变宽/行高一变就落到框外。
        val panelW = tuner.ui.Font.scaled(280).value.toInt()          // 左栏像素宽（密度 1 时 dp = px）
        val sampleX = panelW - 30                                     // 框内靠右（避开提示文字）
        val sampleY = tuner.ui.Font.scaled(44).value.toInt() +
            tuner.ui.Font.scaled(40).value.toInt() + 60               // 传输条 + 控制条 + 标题行下方
        val inputBg = img.getRGB(sampleX, sampleY)
        var run = 0
        var best = 0
        for (y in 60 until img.height - 60) {
            var n = 0
            for (x in 12 until panelW - 12) if (img.getRGB(x, y) == inputBg) n++
            if (n > (panelW - 24) * 3 / 5) { run++; if (run > best) best = run } else run = 0
        }
        println("[UI] 歌词输入框高度 ≈ $best px（${W}x$H 窗口，采样点 ($sampleX,$sampleY)）")
        assertTrue(best > 200, "歌词框太短了（只有 $best px）—— 用户要求「歌词框要够长」，应该吃满剩余高度")
    }

    // 暂停时平移视窗必须让画面变化 —— 用户报过"没播放的时候滚轮操作无反应"：
    // Timeline.startFrame 曾是普通 var（不可观察 → 不重绘），播放中"看起来能动"
    // 只是搭了 position 每 16ms 变化的便车。这里钉死暂停状态，只平移，断言两帧像素不同。
    @Test
    fun panWhilePausedRedrawsTheView() {
        val state = loadedState()
        state.applyLyrics("平移测试")
        state.placeCharAt(40000L)
        state.placeCharAt(400000L)
        assertFalse(state.isPlaying, "这个测试必须在暂停状态下跑")

        // 先放大，保证有东西可平移（整曲一屏时平移量会被夹成 0，那是正确行为）
        state.timeline.zoomAt(600f, 4.0, 1180f)

        // 必须复用同一个 scene：新建 scene 会从头组合、自然读到新 startFrame，测不出
        // "改了值但界面不重绘"。一个 scene 连画两帧，才等价于"界面已画好、用户滚一下滚轮"。
        val scene = ImageComposeScene(width = 1440, height = 900, density = Density(1f)) {
            TunerScreen(state = state)
        }
        fun shot(): BufferedImage {
            // 状态写入要经过 snapshot 通知才触发重绘：真实 app 由帧循环每帧做，离屏场景得自己来。
            // 少了这句，即使 Timeline 已是可观察状态，第二帧也会原样复用缓存。
            Snapshot.sendApplyNotifications()
            val bytes = assertNotNull(scene.render().encodeToData(), "应能渲染").bytes
            return ImageIO.read(bytes.inputStream())
        }

        val before = shot()

        val startBefore = state.timeline.startFrame
        state.timeline.panBy(300f, 1180f)
        val startAfter = state.timeline.startFrame
        assertTrue(startAfter != startBefore, "平移后 startFrame 应该变了（$startBefore → $startAfter）")

        val after = shot()

        val bbox = diffBox(before, after)
        println("[平移重绘] startFrame $startBefore → $startAfter，两帧差异区域 = ${bbox?.toList()}")
        assertNotNull(
            bbox,
            "暂停时平移视窗后画面没有任何变化 —— Timeline 的视窗字段多半又变回普通 var 了（不可观察 → 不重绘）",
        )

        val fppBefore = state.timeline.framesPerPixel
        state.timeline.zoomAt(600f, 2.0, 1180f)
        val zoomed = shot()
        val zoomDiff = diffBox(after, zoomed)
        println("[缩放重绘] framesPerPixel $fppBefore → ${state.timeline.framesPerPixel}，差异区域 = ${zoomDiff?.toList()}")
        assertTrue(state.timeline.framesPerPixel < fppBefore, "放大后每像素帧数应更小")
        assertNotNull(zoomDiff, "暂停时缩放后画面也没有变化（同样说明视窗不可观察）")

        scene.close()   // 一个 scene 用到底，别忘了关
    }

    // 顶部只有一行、而且矮（用户 2026-10-05：臃肿按钮全收进菜单栏，只留即时调整的控件）。
    // 守三件事：行高 ≤60px（直接量布局不猜像素）、播放键真画在那行里、窗口窄到 1200 时
    // 那行内容不被 Row 悄悄裁掉。用合成音频，不依赖 400MB 素材。
    @Test
    fun topChromeIsOneThinRowAndNothingIsClipped() {
        val state = syntheticLoadedState()
        state.applyLyrics("顶部一行")

        var topH = 0
        val probe = ImageComposeScene(width = 1280, height = 400, density = Density(1f)) {
            androidx.compose.foundation.layout.Column {
                androidx.compose.foundation.layout.Box(
                    androidx.compose.ui.Modifier.onGloballyPositioned { topH = it.size.height }
                ) { tuner.ui.TransportBar(state) }
            }
        }
        renderFrame(probe)
        probe.close()
        println("[chrome] 顶部控件行高度 = ${topH}px")
        assertTrue(topH in 1..60, "顶部控件行应当只有一行控件那么高（现在 ${topH}px）")

        for ((W, H) in listOf(Constants.WINDOW_WIDTH to Constants.WINDOW_HEIGHT, 1200 to 800)) {
            val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
                TunerScreen(state = state)
            }
            val img = renderFrame(scene)
            if (W == Constants.WINDOW_WIDTH) {
                val out = File("build/ui-chrome.png")
                out.parentFile?.mkdirs()
                out.writeBytes(assertNotNull(scene.render().encodeToData()).bytes)
            }
            val playPx = colorCount(img, 0, 130, 0, topH, listOf(Palette.playhead))
            assertTrue(playPx > 10, "播放键应画在顶部那一行里（${W}x$H 下只有 $playPx 像素）")

            val bg = argb(Palette.laneBg) and 0xFFFFFF
            var rightmost = -1
            for (x in W - 1 downTo 0) {
                if ((0 until topH).any { y -> (img.getRGB(x, y) and 0xFFFFFF) != bg }) { rightmost = x; break }
            }
            println("[chrome] ${W}x$H：顶部行内容最右 x=$rightmost")
            assertTrue(rightmost in 1 until W - 8, "顶部行的内容被裁掉了：最右 x=$rightmost（窗口 $W）")
            scene.close()
        }
    }

    // 悬停注释要落在窗口左下角（用户 2026-10-05）：① 悬停真的写入状态；
    // ② 注释真的画在状态栏（Palette.note 色）；③ 移开即恢复状态消息。
    @Test
    fun hoveringAButtonShowsItsHintInTheBottomLeft() {
        val state = syntheticLoadedState()
        val W = 1280
        val H = 800
        val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
            TunerScreen(state = state)
        }
        renderFrame(scene)
        assertTrue(state.hoverHint == null, "没悬停时不该有注释")

        // 传输行：padding 10 + [prev 32][8][play 32][8][next 32]，行高 44×1.15 → 圆心 y≈25
        scene.sendPointerEvent(PointerEventType.Move, Offset(66f, 25f))
        val img = renderFrame(scene)
        println("[悬停] hoverHint = ${state.hoverHint}")
        assertNotNull(state.hoverHint, "悬停播放键应当给出注释")
        assertTrue(state.hoverHint!!.contains("播放"), "悬停播放键的注释应当是播放相关（现在 ${state.hoverHint}）")

        val n = colorCount(img, 0, 400, H - 40, H, listOf(Palette.note))
        println("[悬停] 状态栏里 note 色（注释文字）像素 = $n")
        assertTrue(n > 20, "注释应当画在窗口左下角的状态栏里（note 色像素 $n）")

        scene.sendPointerEvent(PointerEventType.Exit, Offset(66f, 25f))
        assertTrue(state.hoverHint == null, "鼠标移开应恢复状态消息")
        scene.close()
    }

    // 播放线、字帧字形都必须被画布裁掉：视窗滚过播放线后 xOf() 返回负数，Canvas 默认不裁剪，
    // 就会盖到隔壁的歌词栏上（用户实测报过）——轨道画布必须 clipToBounds。
    @Test
    fun playheadDoesNotSpillIntoLeftPanel() {
        val state = loadedState()
        state.applyLyrics("越界测试")
        state.placeCharAt(40000L)

        // ★ 别犯的错：溢出量必须只一点点（正好落在左栏的 ~20px 内）。把视窗推到 100 秒时
        // 播放线跑到窗口外被窗口裁掉了，根本测不出问题。
        state.seek(40000L * 60)
        state.timeline.setStart(40000L * 60 + 20000L, 1180f)
        assertTrue(
            state.position < state.timeline.startFrame,
            "构造条件：播放线应在视窗左边缘之外（position=${state.position} start=${state.timeline.startFrame}）",
        )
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

        // 只查轨道区，避开传输条/调性行/工具行（那里的 chip 本来就有橙色，不是溢出）
        val playheadRgb = argb(Palette.playhead) and 0xFFFFFF
        val pr = (playheadRgb shr 16) and 0xFF
        val pg = (playheadRgb shr 8) and 0xFF
        val pb = playheadRgb and 0xFF
        var spill = 0
        for (y in 124 until 876) {
            for (x in 0 until 256) {                       // 0..255 = 左栏
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                // 容差 20：区分播放线橙(255,112,67) 与字帧选中橙(255,167,38)
                if (kotlin.math.abs(r - pr) <= 20 && kotlin.math.abs(g - pg) <= 20 && kotlin.math.abs(b - pb) <= 20) spill++
            }
        }
        println("[越界检查] 左栏里的播放线颜色像素 = $spill")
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

    // 下面几条测试的共同点：全部发生在暂停状态（用户报过"右键删除要立刻生效，别等我播放
    // 才刷新 UI""选中字帧要有提示""实测键盘输入无效""很多功能无论有没有播放都要做"）。
    // 以前删除/输入其实都执行了，只是没触发重画，播放线每 16ms 一变才"顺手"画出来。

    // 渲染一帧 + 手动发快照通知（离屏场景要自己来，理由同上）
    private fun renderFrame(scene: ImageComposeScene): BufferedImage {
        Snapshot.sendApplyNotifications()
        val bytes = assertNotNull(scene.render().encodeToData(), "应能渲染").bytes
        return ImageIO.read(bytes.inputStream())
    }

    private fun shotPng(scene: ImageComposeScene): ByteArray? =
        scene.render().encodeToData()?.bytes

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
        fun windowX(state: TunerState, frame: Long): Float = left + state.timeline.xOf(frame, width.toFloat())
        // 两种 y 对应两种意图（见 WaveformView.yOnHouse）：bodyY = 波形区（单击定位/拖动擦洗），
        // houseY = 顶部"小房子"带（单击选中字帧、播放条不动）。标尺 21px + 上房子约 38px，
        // 房子带约 [top+23, top+59]，所以 +32 在房子里、+150 在波形区。
        fun bodyY(): Float = (top + 150).toFloat()
        fun houseY(): Float = (top + 32).toFloat()
    }

    private fun ruler0Top(img: BufferedImage): Int =
        assertNotNull(bboxOf(img, Palette.rulerBg, tol = 0), "应能找到波形标尺").y0

    private fun trackGeom(img: BufferedImage): TrackGeom {
        val ruler = assertNotNull(bboxOf(img, Palette.rulerBg, tol = 0), "应能找到波形标尺")
        val piano = assertNotNull(bboxOf(img, Palette.pianoBlackRow, tol = 0), "应能找到钢琴卷帘")
        return TrackGeom(left = ruler.x0, width = ruler.x1 - ruler.x0 + 1, top = ruler.y0, bottom = piano.y0)
    }

    // 暂停时右键删除字帧必须立刻重画（用户报障"不能等我播放再刷新 UI"），
    // 走完整链路：离屏窗口 → 指针事件 → onPointerEvent(右键) → deleteChar → 重画。
    @Test
    fun rightClickDeleteRedrawsWhilePaused() {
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

        // 删第一个：按删除语义后面的字帧只【整体前移】，时间原样保留
        // （用户要求"你不能删除后面所有字帧，你得全部向前移位"）
        val victim = state.project.chars[0]
        val victimX = geo.windowX(state, victim.startFrame).toInt()
        val glyphColors = listOf(Palette.charPlaced, Palette.charSelected)
        val colBefore = colorCount(before, victimX - 30, victimX + 30, geo.top, geo.bottom, glyphColors)
        println("[删除重画] 删除前，第 1 个字帧那一列的字形像素 = $colBefore（x=$victimX）")
        assertTrue(colBefore > 50, "删除前那一列应该有字形（实际 $colBefore 个像素）")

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
        val otherX = geo.windowX(state, state.project.chars[0].startFrame).toInt()
        val otherPx = colorCount(after, otherX - 30, otherX + 30, geo.top, geo.bottom, glyphColors)
        println("[删除重画] 另一个字帧那一列的像素 = $otherPx（应该还在）")
        assertTrue(otherPx > 50, "只该删一个，另一个字帧不该消失（实际 $otherPx）")

        val out = File("build/ui-render-after-delete.png")
        out.parentFile?.mkdirs()
        out.writeBytes(assertNotNull(scene.render().encodeToData()).bytes)
        scene.close()
    }

    // 误删防护的真事件链路：缩放中的右键不许删，干净的右键照旧删。守卫判据在
    // DeleteSafetyTest 里纯逻辑测过，这里证的是 WaveformView 的 Press/Scroll/Release
    // 三个钩子确实把状态喂给了守卫 —— 缺了这条，"删除从按下挪到抬起"可能整个弄坏且不报错。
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

        // ① 先缩放（主修饰键+滚轮），紧接着右键 —— 必须什么都不发生
        scene.sendPointerEvent(
            PointerEventType.Scroll, Offset(x, y),
            scrollDelta = Offset(0f, -1f), keyboardModifiers = mods,
        )
        scene.sendPointerEvent(PointerEventType.Press, Offset(x, y), buttons = PointerButtons(isSecondaryPressed = true))
        scene.sendPointerEvent(PointerEventType.Release, Offset(x, y))
        renderFrame(scene)
        println("[误删防护] 缩放中右键之后：字帧数 = ${state.project.chars.size}（应为 2）")
        assertEquals(2, state.project.chars.size, "★ 缩放期间的右键不许删字帧（用户报障的场景）")

        // ② 等过守卫的静默窗（它用真实时钟，300ms），再来一次干净的右键 —— 这次必须删掉
        Thread.sleep(350)
        scene.sendPointerEvent(PointerEventType.Press, Offset(x, y), buttons = PointerButtons(isSecondaryPressed = true))
        scene.sendPointerEvent(PointerEventType.Release, Offset(x, y))
        renderFrame(scene)
        println("[误删防护] 干净右键之后：字帧数 = ${state.project.chars.size}（应为 1）")
        assertEquals(1, state.project.chars.size, "干净的右键仍然要能删（原有功能不能丢）")
        scene.close()
    }

    // 选中字帧必须有醒目的 UI 提示（用户报障"不然我怎么知道我选没选中"）：
    // ① 标尺下沿的亮黄旗标只出现在选中的那一列；② 字形两侧多出贯穿轨道的高亮带。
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

        // ① 旗标只该在"当前选中的那一列"的标尺带里
        val flagY0 = geo.top
        val flagY1 = geo.top + 18
        val flagOnB = colorCount(shotB, x1 - 10, x1 + 10, flagY0, flagY1, listOf(Palette.charFlag))
        val flagOffB = colorCount(shotB, x0 - 10, x0 + 10, flagY0, flagY1, listOf(Palette.charFlag))
        println("[选中提示] B 帧（选中第 2 个）：选中列旗标像素=$flagOnB，未选中列旗标像素=$flagOffB")
        assertTrue(flagOnB > 20, "选中的字帧上应该有亮黄旗标（实际 $flagOnB 个像素）")
        assertEquals(0, flagOffB, "没选中的字帧上不该有旗标（实际 $flagOffB 个像素）")

        // ② 高亮带：选中列两侧（字形外）那一竖条应整条变色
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

    // 暂停时输简谱必须立刻出现在下房子里（用户报障"实测键盘输入无效，没有出现简谱"）。
    // 口径 = 两帧像素 diff：下房子的位置随布局变，猜位置很脆，而"这一列像素变没变"与布局无关。
    // ★ 别犯的错：旧口径 lastGlyphRow 把钢琴卷帘上边缘的深色当成字形下沿，测量带错位 24px，
    //   数字明明画出来了却测不到。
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

        state.changeJianpuOctave(1)
        val withDot = renderFrame(scene)
        val dotChanged = diffInColumn(after, withDot, x)
        println("[简谱输入] 加一个高八度点后变化的像素 = $dotChanged（octave=${state.project.chars[0].jianpuOctave}）")
        assertEquals(1, state.project.chars[0].jianpuOctave, "↑ 应该记下 +1 个八度点")
        assertTrue(dotChanged > 8, "八度点画出来之后那一列必须变（只变了 $dotChanged 个像素）")

        state.changeJianpuOctave(1)
        state.changeJianpuOctave(1)
        assertEquals(2, state.project.chars[0].jianpuOctave, "两个点就是上限")
        assertTrue(
            state.statusMessage.contains("上限") || state.statusMessage.contains("八度点"),
            "到上限时要说一声：${state.statusMessage}",
        )
        scene.close()
    }

    // 键盘链路端到端：窗口 → 焦点 → onPreviewKeyEvent → 简谱 → 重画。用离屏窗口真发按键事件，
    // 避免"单测过了但真窗口里按不动"这种假通过（用户报"实测键盘输入无效"）。口径同两帧像素 diff。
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

        // 先点一下轨道：模拟用户"点波形选字"，顺便把键盘焦点收回根节点
        val y = geo.bodyY()
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(x.toFloat(), y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(x.toFloat(), y))
        val afterClick = renderFrame(scene)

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

    // 手势层重构之后鼠标点击/拖动必须照样能用：手势曾挪到身份稳定的 Box 上，防止
    // "点击建字帧/拖动字帧"被 key 重建打断 —— 这条是那次重构的回归保险。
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

        // ① 左键单击 = 只挪播放条（用户规则"鼠标单击是更改播放条位置"）。注意方向是反的：
        // 老规则"左键单击建字帧"已作废，现在单击必须【不】建字帧，播放/暂停都生效。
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

        // ①·五 Alt+左键 = 在点击处建字帧（用户规则"alt+鼠标左键是创建字帧"）。
        // 修饰键要在 Press 事件里带上 —— WaveformView 就是在 Press 时记下 Alt 状态的。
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

        // ②【拖动字帧】位置必须跟着鼠标走（手势没被 key 重建打断）。
        // 先把字帧拉长到 1 秒：300ms 只有 ~12px 宽，而 Compose 拖动要等移动超过触摸斜率
        // （约 10~16px）才认，起点会被推到命中区外 —— 这是测试构造问题，不是 bug。
        state.resizeChar(0, "end", 40000L * 5)
        val first = state.project.chars[0]        // 列表按时间排：第 0 个仍是 4s 那个
        val before = first.startFrame
        val dragFrom = geo.windowX(state, before) + 15f        // 字形中段（离左右边缘都 > 6px）
        // ★ 拖字帧要落在"小房子"上：y 在波形区就成了擦洗播放条（见 TrackGeom.houseY）
        val dragY = geo.houseY()
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(dragFrom, dragY),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        // 分几次移动：真实拖动是一串 Move，一次跳太远会和触摸斜率判定打架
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

    // 手抖的单击也必须把播放条挪到点的地方（用户报过"当前无选中字帧的时候鼠标左键单击
    // 怎么能从头播放呢？应该要让播放条到鼠标点的地方，注意音频也是"）。
    // 真因：真实鼠标按下必抖 1~3px，而 Compose 给鼠标的拖动阈值约 1px，抖一下就被
    // detectDragGestures 当成拖动并 consume，tap 发现事件被消费就取消 → 单击回调根本不执行；
    // 而空白处拖动当时什么都不做，这一下彻底白按。回归口径：按下点固定、松手漂 1~4px，
    // 播放条必须落在【按下点】。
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

        // ① 基准：一次干净的单击（鼠标一动不动）= "我点的地方"
        state.seek(0L)
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(pressX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(pressX, y))
        renderFrame(scene)
        val clean = state.position
        assertTrue(clean > 0L, "干净单击本身就该把播放条挪过去（基准值 $clean）")

        // ② 回归：按下后手抖再松开，落点必须和干净单击【一模一样】。判据直接跟基准比，
        // 不写"算出来的期望帧"——窗口坐标与组件坐标差几个像素，容易把测试自己写错。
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

    // 单击字帧的两种语义：主修饰键+单击 = 只选中（播放条一动都不动，用户要求"单单选中
    // 这个工作应该对播放条无影响"）；普通单击 = 定位 + 顺带选中。选中 = 纯粹的编辑目标标记
    // （填简谱/改边界/删除作用在它身上）；想从它开始听 = 选中 → 播放 → 暂停 → 再播放。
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

    // 空白处按住左右拖 = 擦洗播放条（不建字帧、不选字帧）。既是"抖动单击"那条的底层机制，
    // 也是 DAW 里常用的擦洗手势。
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

    // 抖动的单击【不许】把字帧挪走：拖动识别阈值对鼠标只有约 1px，没有抖动过滤的话
    // "点一下字帧"就会把它悄悄移走 20~70ms。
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

    // 桌面端 Compose 的 KeyEvent 包的是它自己的内部对象（不是 AWT 事件），只能用
    // Compose 的工厂函数造（@InternalComposeUiApi）；真窗口里由系统送进来。
    @OptIn(InternalComposeUiApi::class)
    private fun composeKeyDown(key: Key): androidx.compose.ui.input.key.KeyEvent =
        androidx.compose.ui.input.key.KeyEvent(
            key = key,
            type = KeyEventType.KeyDown,
        )

    // 字帧首尾相接（导入了 QRC/音游谱面）时，单击时值中部仍要能定位播放条 —— 用户报过
    // "鼠标点击更改播放条位置又坏了"：老命中判定把整个时值范围都算成"点在字帧上"，
    // 点哪儿都被吞成"只选中"。修法见 CharFrameOverlay.hitChar 的 wide 参数：单击只认竖线
    // 附近的字形区，时值中部还给"单击空白 = 定位"，拖动/右键仍用宽松判定。以前只测过稀疏
    // 字帧，漏掉了密布这一半。
    @Test
    fun clickSeeksThroughDenseCharFrames() {
        val state = loadedState()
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
        // 波形区单击 = 定位播放条，房子带（轨道顶/底那两条）单击 = 选中字帧
        // （见 WaveformView.yOnHouse）；+30 在上房子里、+150 在中间波形区
        val houseY = geo.top + 30f
        val waveY = geo.top + 150f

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
        val framesPerPx = state.timeline.framesPerPixel
        assertTrue(
            kotlin.math.abs(after - midFrame) <= (framesPerPx * 2).toLong() + 1,
            "落点应贴近点的位置（期望 ≈$midFrame，实际 $after）",
        )

        // ①·五 用户报障的确切场景：点"两个房子之间的空地"（x = 相邻竖线中点，y 在房子带上）
        // → 必须定位播放条。老 bug：命中半径固定 19px 而密集字帧间距只有十几像素，命中区
        // 互相重叠 → 点哪儿都被判成"选中"。修复：半径收窄到邻居间距的 30%（见 hitChar）。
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

        val countBefore = state.project.frameCount
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(midX, waveY),
            buttons = PointerButtons(isSecondaryPressed = true),
        )
        renderFrame(scene)
        println("[密集字帧] 右键点波形区中部：字帧数 $countBefore → ${state.project.frameCount}")
        assertEquals(countBefore - 1, state.project.frameCount, "右键在字帧时值内也要能删掉它")

        scene.close()
    }

    // 真实鼠标单击的事件形态：按下 → 一串微小 Move（手抖/125Hz 回报率）→ 松手。
    // 一次单击会带 5~30 个 Move（每个 ±0~2px），只发"一次 Move"漏掉了"多次小位移累积"。
    // 这里钉死：无论中间抖多少次，落点必须和干净单击一致。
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

        // ① 基准：一次干净的单击（鼠标一动不动）
        state.seek(0L)
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(pressX, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(PointerEventType.Release, Offset(pressX, y))
        renderFrame(scene)
        val clean = state.position
        assertTrue(clean > 0L, "干净单击本身就该把播放条挪过去（基准值 $clean）")

        // ② 真实抖动串：连发 16 次 ±1px 的小 Move（模拟 125Hz 鼠标 128ms 的抖动）再松开。
        // 单次位移都小于拖动阈值，但事件次数是真实鼠标的量级。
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

    // Alt+按下手抖成拖动时必须和 Alt+单击行为完全一致：手势解耦后"单击与拖动"共用同一套
    // Alt 判定（altPressAction）—— Alt+空白两条路径都建字帧（建在【按下点】）；
    // Alt+房子两条路径都定位 + 选中。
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

        // ① Alt+空白 → 拖动路径：按下 Alt 后按住并移动（超过阈值 → tap 取消、drag 接手）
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
        val placed = state.project.chars.first { it.isPlaced && it.startFrame > 40000L * 10 }
        val expectFrame = state.timeline.frameAt(placeX - geo.left, geo.width.toFloat())
        assertTrue(
            kotlin.math.abs(placed.startFrame - expectFrame) < 40000L,
            "新字帧应建在按下点附近（实际 ${placed.startFrame}，期望约 $expectFrame）",
        )

        // ② Alt+房子 → 拖动路径：点 8s 字帧的小房子应定位 + 选中（和单击一样，不是移动字帧）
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
        assertEquals(40000L * 8, state.project.chars[0].startFrame, "Alt+房子不该把字帧拖走")

        scene.close()
    }
}
