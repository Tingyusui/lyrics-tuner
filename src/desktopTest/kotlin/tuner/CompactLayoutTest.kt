// ============================================
// 【CompactLayoutTest.kt】紧凑布局的守卫（用户 2026-10-05："界面布局要紧凑，
// 要让不是全屏的界面不拥挤" + "多做测试"）
//
// 【防的是什么】
//   ① **按钮被 Row 悄悄裁掉**（用户报过两次"功能消失"的根因）—— 窗口一大按钮就被
//      挤出右缘：任何窗口尺寸下，界面骨架区（顶栏三行）的右缘都不能有内容贴边；
//   ② **骨架区变高**（臃肿）—— 传输条/混音行/工具行加起来占太高，轨道区被挤没；
//      这里把"骨架区高度"钉死（≤200px，密度 1）—— 谁往骨架里加行/加高谁就红；
//   ③ **轨道区被挤没**（打轴要看清波形）—— 最小窗口 1200×800 下钢琴窗仍要 ≥200px
//      （两个八度 24 行看得清的底线）。
//
// 【怎么测】离屏渲染（ImageComposeScene，密度 1）三档窗口尺寸：
//   1920×1080（设计基准/还原尺寸）· 1440×900（常见笔记本）· 1200×800（最小窗口）。
//   骨架区底 = 第一条"青色波形带"的 y（概览条的波形横跨全宽，一眼可辨）。
// ============================================
package tuner

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import tuner.app.TunerState
import tuner.ui.Palette
import tuner.ui.TunerScreen

class CompactLayoutTest {

    // 【三档尺寸】设计基准（还原尺寸）/ 常见笔记本 / 最小窗口（Constants.WINDOW_MIN_*）
    private val sizes = listOf(
        1920 to 1080,   // 设计基准
        1440 to 900,    // 常见笔记本
        1200 to 800,    // 最小窗口（再小布局会挤坏 —— Constants 里钉着）
    )

    /** 渲染一次并读回像素 */
    private fun render(w: Int, h: Int, state: TunerState, out: String): java.awt.image.BufferedImage {
        val scene = ImageComposeScene(width = w, height = h, density = Density(1f)) {
            TunerScreen(state = state)
        }
        Snapshot.sendApplyNotifications()
        val bytes = assertNotNull(scene.render().encodeToData(), "应能渲染").bytes
        scene.close()
        val f = File(out); f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        return ImageIO.read(f.inputStream())
    }

    private fun rgb(img: java.awt.image.BufferedImage, x: Int, y: Int): Int =
        img.getRGB(x, y) and 0xFFFFFF

    private fun luma(p: Int): Int =
        (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000

    /** 骨架区底 = 第一条"青色波形带"的 y（概览条的波形横跨轨道区全宽） */
    private fun firstWaveRow(img: java.awt.image.BufferedImage, w: Int): Int {
        for (y in 60 until img.height) {
            var cyan = 0
            for (x in 400 until w step 4) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                // 波形青（waveDim(42,110,140) 混合后）蓝绿都高于红
                if (b > r + 30 && g > r + 20) cyan++
            }
            if (cyan > (w - 400) / 4 * 2 / 3) return y   // 2/3 都是青 = 波形带
        }
        return -1
    }

    /** 钢琴窗的高度（黑白键行大色块占的那段） */
    private fun pianoHeight(img: java.awt.image.BufferedImage, w: Int, fromY: Int): Int {
        val blkR = 27; val blkG = 30; val blkB = 36        // pianoBlackRow 0xFF1B1E24 = (27,30,36)
        var top = -1; var bot = -1
        for (y in fromY until img.height) {
            var n = 0
            for (x in 400 until w step 8) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                if (kotlin.math.abs(r - blkR) <= 3 && kotlin.math.abs(g - blkG) <= 3 && kotlin.math.abs(b - blkB) <= 3) n++
            }
            if (n > (w - 400) / 8 / 2) { if (top < 0) top = y; bot = y }
        }
        return if (top < 0) -1 else bot - top + 1
    }

    // ============================================================
    // 【核心】三档窗口尺寸下：骨架区右缘不许有内容贴边（按钮被裁 = 功能消失）
    // ============================================================
    @Test
    fun chromeRowsAreNeverClippedAtAnyWindowSize() {
        for ((i, size) in sizes.withIndex()) {
            val (w, h) = size
            val s = TestAudio.syntheticState(seconds = 12)
            s.applyLyrics("紧凑测试")
            s.placeCharAt(40_000L)
            val img = render(w, h, s, "build/compact-${w}x${h}.png")

            val mainTop = firstWaveRow(img, w)
            assertTrue(mainTop > 0, "${w}x${h}：应能找到概览条波形带（骨架区在哪都没量出来）")

            // ① 【骨架区高度钉死】传输+混音+工具行+发丝线 ≤ 200px（密度 1）——
            //    往骨架里加行/加高行 = 轨道区被挤没（臃肿），这条就红
            assertTrue(
                mainTop <= 200,
                "★ ${w}x${h}：骨架区（顶栏三行）占了 ${mainTop}px —— 太臃肿了（要 ≤200），" +
                    "轨道区被挤没（用户：界面布局要紧凑）",
            )

            // ② 【右缘不许有内容贴边】被 Row 裁掉的按钮会贴到窗口右缘（x ≥ w-5 还有亮像素）
            var clipped = 0
            for (y in 0 until mainTop) {
                for (x in w - 5 until w) {
                    if (luma(rgb(img, x, y)) > 100) clipped++   // 芯片文字/图标是亮的；玻璃底/发丝线是暗的
                }
            }
            assertTrue(
                clipped == 0,
                "★ ${w}x${h}：骨架区右缘有 ${clipped} 个亮像素贴边 —— 按钮被 Row 裁掉了" +
                    "（功能「消失」的根因；用 FlowRow 换行，别用单行 Row 硬挤）",
            )
            println("[紧凑] ${w}x${h}：骨架 ${mainTop}px ≤ 200 ✓ 右缘无裁切 ✓")
        }
    }

    // ============================================================
    // 【最小窗口下轨道区仍然够用】1200×800：钢琴窗 ≥ 200px（两个八度 24 行的底线）
    // ============================================================
    @Test
    fun minWindowSizeStillShowsTwoOctaves() {
        val (w, h) = 1200 to 800
        val s = TestAudio.syntheticState(seconds = 12)
        s.applyLyrics("最小窗口")
        s.placeCharAt(40_000L)
        val img = render(w, h, s, "build/compact-min-piano.png")
        val mainTop = assertNotNull(firstWaveRow(img, w), "应能找到波形带")
        val piano = pianoHeight(img, w, mainTop)
        assertTrue(piano > 0, "最小窗口下应能找到钢琴窗")
        assertTrue(
            piano >= 200,
            "★ 最小窗口（1200×800）下钢琴窗只有 ${piano}px —— 两个八度（24 行）要看得清（≥200）",
        )
        println("[紧凑] 最小窗口钢琴窗 = ${piano}px ≥ 200 ✓")
    }

    // ============================================================
    // 【左栏紧凑】面板 ≤ 310px 宽（264dp × 1.15）+ 输入框仍够长（≥200px）
    // ============================================================
    @Test
    fun lyricsPanelIsCompactAtSmallWindow() {
        val (w, h) = 1200 to 800
        val s = TestAudio.syntheticState(seconds = 12)
        val img = render(w, h, s, "build/compact-panel.png")

        // ============================================
        // 【从左缘"连续走"量输入框】输入框深色底 0xFF1F232B = (31,35,43)。
        // ★ 不能"全图扫匹配像素"：轨道区的钢琴白行(32,36,44)与它只差 1、网格线 laneGrid 也只差 4
        //   —— 它们在同一行 y 上（输入框与轨道并排），匹配数混在一起量出 380px（实测）。
        //   "从左缘走"的口径：从 x=8 往右走匹配像素（允许 ≤6px 的间隙跨过文字笔画/光标），
        //   走到断掉为止 —— 输入框行能走 ~290px；轨道行的左缘（x 0..311）是面板底/空白，
        //   根本走不起来 → 天然分开。
        // ============================================
        fun plateRun(y: Int): Int {
            var lastMatch = 7
            var x = 8
            while (x < 380) {
                val p = rgb(img, x, y)
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                val isPlate = kotlin.math.abs(r - 31) <= 2 && kotlin.math.abs(g - 35) <= 2 && kotlin.math.abs(b - 43) <= 2
                if (isPlate) lastMatch = x
                else if (x - lastMatch > 2) break   // 断了（面板底/边框/轨道区；间隙 2 = 文字笔画宽度）
                x++
            }
            return lastMatch - 7
        }
        // 输入框的行 = run > 200 的行（提示文案那一行会被文字打断、走不满 —— 少算几行没关系）
        var bestFrom = -1; var bestTo = -1; var maxRun = 0
        var from = -1
        for (y in 0 until img.height) {
            val run = plateRun(y)
            if (run > maxRun) maxRun = run
            if (run > 200) { if (from < 0) from = y }
            else if (from >= 0) { if (y - from > bestTo - bestFrom) { bestFrom = from; bestTo = y - 1 }; from = -1 }
        }
        if (from >= 0 && img.height - from > bestTo - bestFrom) { bestFrom = from; bestTo = img.height - 1 }
        assertTrue(bestFrom > 0, "应能找到左栏输入框的行（从左缘连续走 >200px）")
        val panelW = 7 + maxRun
        assertTrue(
            panelW <= 320,
            "★ 左栏宽 ${panelW}px —— 应 ≤320（264dp × 1.15 ≈ 304）：面板窄一点，轨道区才不挤",
        )
        val inputH = bestTo - bestFrom + 1
        assertTrue(
            inputH >= 200,
            "★ 最小窗口下歌词输入框只有 ${inputH}px —— 骨架紧凑之后它应该够长（≥200）",
        )
        println("[紧凑] 左栏宽 ${panelW}px ≤ 320 ✓ 输入框高 ${inputH}px ≥ 200 ✓")
    }
}
