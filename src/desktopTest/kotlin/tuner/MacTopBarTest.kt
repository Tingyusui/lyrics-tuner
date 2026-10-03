// ============================================
// 【MacTopBarTest.kt】macOS 标题栏（左上角三个圆点）的回归测试
//
// 用户 2026-10-03 报："为什么没有实现 Mac 的 UI？尤其那个左上角三个点。"
// 原生红黄绿拿不到（框架把 undecorated/transparent 写死了），所以这套是自绘的 ——
// 自绘就必须有测试钉着，否则"改一个颜色/挪一个像素"没人发现。
//
// 【为什么能在任何平台跑】测的是 MacTopBar 这个 @Composable 本身（离屏渲染），
// 不是"在 macOS 上才执行的分支"，所以在 Linux/Windows 的 CI 上一样会跑、一样会红。
// 这也是本工程的通行做法：界面用 ImageComposeScene 画出来再数像素。
// ============================================
package tuner

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.Alignment
import love.yinlin.compose.WindowController
import org.junit.Test
import tuner.ui.MacTopBar
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MacTopBarTest {

    // 【macOS 的三个固定色】和 MacTopBar.kt 里的一致（故意写死在这里：这三个色是"系统外观"，
    // 一旦有人手滑调成别的颜色，测试就得红 —— 而不是跟着源码一起被改掉）
    private val macClose = 0xFF5F57
    private val macMin = 0xFEBC2E
    private val macZoom = 0x28C840

    // 造一个真的 WindowController（框架的公开构造器，不需要真窗口）
    private fun controller(title: String = "歌词打轴器 · lyrics-tuner"): WindowController = WindowController(
        placement = WindowPlacement.Floating,
        isMinimized = false,
        position = WindowPosition.Aligned(Alignment.Center),
        initSize = DpSize(1200.dp, 800.dp),
        initTitle = title,
        initIcon = null,
        initRoundedCorner = true,
    )

    // exit 放最后一个参数：这样 `sceneOf(controller) { exited = true }` 尾随 lambda 才绑得上
    private fun sceneOf(
        controller: WindowController,
        w: Int = 600,
        h: Int = 40,
        exit: () -> Unit = {},
    ) = ImageComposeScene(width = w, height = h, density = Density(1f)) { MacTopBar(controller, exit) }

    private fun frame(scene: ImageComposeScene): BufferedImage {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        val bytes = assertNotNull(scene.render().encodeToData(), "应能渲染").bytes
        return ImageIO.read(bytes.inputStream())
    }

    private fun rgb(img: BufferedImage, x: Int, y: Int): Int = img.getRGB(x, y) and 0xFFFFFF

    // 某个颜色的包围盒（tol = 容差，抗锯齿边缘算进来也没关系：判断用中心点）
    private data class Dot(val cx: Int, val cy: Int, val count: Int)

    private fun findDot(img: BufferedImage, color: Int, tol: Int = 8): Dot? {
        var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE; var x1 = -1; var y1 = -1; var n = 0
        val wr = (color shr 16) and 0xFF; val wg = (color shr 8) and 0xFF; val wb = color and 0xFF
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val p = rgb(img, x, y)
            if (abs(((p shr 16) and 0xFF) - wr) <= tol && abs(((p shr 8) and 0xFF) - wg) <= tol && abs((p and 0xFF) - wb) <= tol) {
                n++; if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
            }
        }
        return if (n == 0) null else Dot((x0 + x1) / 2, (y0 + y1) / 2, n)
    }

    // ============================================================
    // ① 三个圆点：在【左边】、颜色是 macOS 那三个、横排等间距（间距 20px = 12 + 8）
    //    这条同时钉住"没被挪到右边去"（用户的诉求就是左上角那三个点）
    // ============================================================
    @Test
    fun macTopBarPutsTrafficLightsOnTheLeft() {
        val scene = sceneOf(controller())
        val img = frame(scene)
        // 顺手存一张验收图（本工程的惯例：离屏渲染的截图放 build/ 供人看）
        ImageIO.write(img, "png", File("build/mac-topbar.png"))

        val close = assertNotNull(findDot(img, macClose), "找不到红色关闭点（#FF5F57）")
        val min = assertNotNull(findDot(img, macMin), "找不到黄色最小化点（#FEBC2E）")
        val zoom = assertNotNull(findDot(img, macZoom), "找不到绿色缩放点（#28C840）")

        // ① 必须在左半边（用户说的"左上角三个点"）
        assertTrue(close.cx < img.width / 4, "关闭点应在左侧（实际 x=${close.cx}，窗口宽 ${img.width}）")
        assertTrue(zoom.cx < img.width / 3, "三个点整体都在左侧（绿色点 x=${zoom.cx}）")

        // ② 从左到右依次是 关闭 / 最小化 / 缩放
        assertTrue(close.cx < min.cx, "黄点应在红点右边（红 ${close.cx} / 黄 ${min.cx}）")
        assertTrue(min.cx < zoom.cx, "绿点应在黄点右边（黄 ${min.cx} / 绿 ${zoom.cx}）")

        // ③ 同一行（圆心 y 相同），且圆心间距 ≈ 20px（12px 圆 + 8px 间隙）
        assertEquals(close.cy, zoom.cy, "三个点必须在同一行（红 y=${close.cy}，绿 y=${zoom.cy}）")
        val pitch1 = min.cx - close.cx
        val pitch2 = zoom.cx - min.cx
        assertTrue(abs(pitch1 - 20) <= 3, "红黄圆心间距应 ≈20px（实际 $pitch1）")
        assertTrue(abs(pitch2 - 20) <= 3, "黄绿圆心间距应 ≈20px（实际 $pitch2）")

        // ④ 每个点的实心色块面积 ≈ 12px 圆的面积（π·6² ≈ 113）：说明画的是圆点、大小对
        for ((name, d) in listOf("红" to close, "黄" to min, "绿" to zoom)) {
            assertTrue(d.count in 85..125, "$name 点面积应接近 12px 圆（实际 ${d.count} 像素）")
        }

        // ⑤ 平时是"干净的圆点"：没有悬停时点里不该有深色字形
        //   （字形是黑色半透明；若误画出来，纯色像素会明显少一截）
        val glyphDark = countDarkInside(img, close, min, zoom)
        assertTrue(glyphDark == 0, "没有悬停时点里不该有字形像素（实际 $glyphDark 个）")

        println("[标题栏] 红点(${close.cx},${close.cy}) 黄点(${min.cx},${min.cy}) 绿点(${zoom.cx},${zoom.cy})，" +
            "间距 $pitch1/$pitch2，面积 ${close.count}/${min.count}/${zoom.count}")

        // ⑥ 标题居中：亮色文字像素的重心应落在窗口中线附近（不是紧贴圆点左侧排）
        val (titleCount, titleCx) = titleCentroid(img, from = zoom.cx + 12)
        assertTrue(titleCount > 30, "应能数到标题文字像素（实际 $titleCount）")
        assertTrue(abs(titleCx - img.width / 2) <= img.width * 0.08,
            "标题应居中（重心 x=$titleCx，中线 ${img.width / 2}）")
        println("[标题栏] 标题像素 $titleCount 个，重心 x=$titleCx（中线 ${img.width / 2}）")

        scene.close()
    }

    // 点内部的深色像素（字形）数量
    // ★ 必须按【圆形】取样：圆点直径只有 12px，围着圆心取方形的话四角是顶栏的深色底，
    //   会被误当成"字形"（第一版就是这么错的，测试红得莫名其妙）。
    private fun countDarkInside(img: BufferedImage, vararg dots: Dot): Int {
        var n = 0
        for (d in dots) {
            for (dy in -4..4) for (dx in -4..4) {
                if (dx * dx + dy * dy > 16) continue          // 只数落在圆内的像素（半径 4）
                val p = rgb(img, d.cx + dx, d.cy + dy)
                val luma = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                if (luma < 110) n++   // 红黄绿三色的亮度都远高于 110，只有深色字形会掉下来
            }
        }
        return n
    }

    // 亮色（标题文字）像素的个数与 x 重心：跳过左边的圆点区
    private fun titleCentroid(img: BufferedImage, from: Int): Pair<Int, Int> {
        var n = 0; var sum = 0
        for (y in 0 until img.height) for (x in from until img.width) {
            val p = rgb(img, x, y)
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            if (r > 150 && g > 150 && b > 150) { n++; sum += x }   // 浅灰蓝的标题文字
        }
        return n to (if (n == 0) 0 else sum / n)
    }

    // ============================================================
    // ② 悬停才浮现字形（macOS 的行为：平时干净，鼠标上去才显示 × − ⤢）
    // ============================================================
    @Test
    fun macTopBarShowsGlyphsOnlyOnHover() {
        val scene = sceneOf(controller())
        val before = frame(scene)
        val close = assertNotNull(findDot(before, macClose), "找不到红点")
        assertEquals(0, countDarkInside(before, close), "悬停前不该有字形")

        // 【模拟真实鼠标】先把指针放在顶栏中间（不在圆点上），再"移"到圆点上。
        // 真实鼠标给的是 Move，进入/离开（Enter/Exit）是 Compose 自己按命中路径推出来的。
        scene.sendPointerEvent(PointerEventType.Move, Offset(300f, close.cy.toFloat()))
        frame(scene)
        scene.sendPointerEvent(PointerEventType.Move, Offset(close.cx.toFloat(), close.cy.toFloat()))

        // 【为什么要连渲染几帧再判断】指针事件是走场景的事件管线投递的，不是"发出去就立刻改了状态"；
        // 状态改完还要一次重组 + 重绘。只渲染一帧会"看早了"——这条用例最早就是这么偶发红的
        // （单独跑绿、和别的用例一起跑红）。这里给最多 5 帧，拿到字形就停。
        var hovered: BufferedImage? = null
        var darkAfter = 0
        for (attempt in 1..5) {
            val img = frame(scene)
            val n = countDarkInside(img, close)
            if (n > 0) {
                hovered = img
                darkAfter = n
                break
            }
        }
        assertNotNull(hovered, "鼠标移上去后应在圆点里浮现字形（5 帧后仍是 0 个深色像素）")
        assertTrue(darkAfter > 4, "字形像素太少（实际 $darkAfter）")
        ImageIO.write(hovered, "png", File("build/mac-topbar-hover.png"))
        println("[标题栏] 悬停后字形像素 = $darkAfter")
        scene.close()
    }

    // ============================================================
    // ③ 三个点真的接到"该干的活"上（不是画着好看）：
    //    红=关闭 / 黄=最小化 / 绿=最大化↔还原，都走框架的 WindowController
    // ============================================================
    @Test
    fun macTrafficLightsAreWiredToTheWindowActions() {
        // 绿点：点一下 → 最大化；再点一下 → 还原（框架的 toggleMaximize 就是"缩放"）
        val c1 = controller()
        val s1 = sceneOf(c1)
        val img1 = frame(s1)
        val zoom = assertNotNull(findDot(img1, macZoom), "找不到绿点")
        click(s1, zoom.cx, zoom.cy)
        assertTrue(c1.maximize, "点绿点应该最大化（macOS 的绿点 = 缩放）")
        click(s1, zoom.cx, zoom.cy)
        assertTrue(!c1.maximize, "再点一次绿点应该还原")
        s1.close()

        // 黄点：点一下 → 最小化
        val c2 = controller()
        val s2 = sceneOf(c2)
        val min = assertNotNull(findDot(frame(s2), macMin), "找不到黄点")
        click(s2, min.cx, min.cy)
        assertTrue(c2.minimize, "点黄点应该最小化")
        s2.close()

        // 红点：点一下 → 走框架给的 onExit（和右上角那个 × 同一条路）
        val c3 = controller()
        var exited = false
        val s3 = sceneOf(c3) { exited = true }
        val close = assertNotNull(findDot(frame(s3), macClose), "找不到红点")
        click(s3, close.cx, close.cy)
        assertTrue(exited, "点红点应该触发关闭回调")
        s3.close()

        println("[标题栏] 三个圆点的动作都接对了：绿=缩放 黄=最小化 红=关闭")
    }

    // 完整的一次鼠标点击（按下 + 抬起）——和 UiRenderTest 里的做法一致
    private fun click(scene: ImageComposeScene, x: Int, y: Int) {
        val pos = Offset(x.toFloat(), y.toFloat())
        scene.sendPointerEvent(PointerEventType.Press, pos, buttons = PointerButtons(isPrimaryPressed = true))
        scene.sendPointerEvent(PointerEventType.Release, pos)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }
}
