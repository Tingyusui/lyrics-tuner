// ============================================
// 【PlaceholderArt.kt】给"缺的 BASE 槽位"生成占位图片（纯 AWT，桌面端可用）
//
// 【为什么要有它】用户 2026-10-05："要符合人家规定啊，base 五项当然要齐全。"
// 生态的 ModManager 认定可用源目录至少要有 config / audio / record / background / lyrics；
// 从"普通音频文件"建的工程没有 record（方形封面）和 background（9:16 背景图）——
// 缺了这两项导出的文件就是残缺的。所以这里生成**符合官方内容约定**的占位图：
//   · record     = 方形（512×512）：深底 + 金色"小房子"（本工程的字形）+ 歌名；
//   · background = 9:16（720×1280）：深色渐变。
// 占位图只在该槽位缺失时生成；MOD 里本来就有的图**原样保留**（一个字节不动）。
// ============================================
package tuner.lyrics

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

object PlaceholderArt {

    // 本工程的两个特征色（= ui/Palette.kt 的 charSelected / wave）
    private val GOLD = Color(0xFF, 0xA7, 0x26)
    private val DARK1 = Color(0x1B, 0x20, 0x30)
    private val DARK2 = Color(0x0C, 0x0E, 0x14)

    private fun graphics(img: BufferedImage): Graphics2D = img.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
    }

    /**
     * 方形封面（512×512）：官方内容约定 "方形封面图片"。
     * 深底 + 金色小房子（本工程的字形）+ 歌名（中文名用逻辑字体 SansSerif，各平台都能出汉字）。
     */
    fun squareCover(songName: String): ByteArray {
        val S = 512
        val img = BufferedImage(S, S, BufferedImage.TYPE_INT_RGB)
        val g = graphics(img)
        g.paint = GradientPaint(0f, 0f, DARK1, S.toFloat(), S.toFloat(), DARK2)
        g.fillRect(0, 0, S, S)

        // 金色小房子（描边，和图标的角标同一字形）
        val cx = S / 2.0
        val hw = S * 0.34
        val hh = S * 0.38
        val top = S * 0.22
        val roofH = hh * 0.38
        val eaveY = top + roofH
        val house = Path2D.Double().apply {
            moveTo(cx, top)
            lineTo(cx + hw / 2, eaveY); lineTo(cx + hw / 2, top + hh)
            lineTo(cx - hw / 2, top + hh); lineTo(cx - hw / 2, eaveY)
            closePath()
        }
        g.color = GOLD
        g.stroke = BasicStroke(S * 0.022f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.draw(house)

        // 歌名（一行放不下就截断；占位图够用就好）
        g.color = Color(0xE6, 0xEA, 0xF0)
        g.font = Font("SansSerif", Font.BOLD, S / 12)
        val fm = g.fontMetrics
        val shown = if (fm.stringWidth(songName) > S * 0.86) {
            var t = songName
            while (t.isNotEmpty() && fm.stringWidth(t + "…") > S * 0.86) t = t.dropLast(1)
            if (t.isEmpty()) "…" else "$t…"
        } else songName
        g.drawString(shown, (S - fm.stringWidth(shown)) / 2f, (S * 0.72).toInt() + fm.ascent / 2f)

        // 出處水印
        g.font = Font("SansSerif", Font.PLAIN, S / 28)
        g.color = Color(0x8A, 0x93, 0x9E)
        val w = "由歌词打轴器导出"
        g.drawString(w, (S - g.fontMetrics.stringWidth(w)) / 2f, S * 0.92f)

        g.dispose()
        return toPng(img)
    }

    /** 9:16 背景（720×1280）：官方内容约定 "9:16 背景图片"。深色渐变占位。 */
    fun background9x16(): ByteArray {
        val W = 720
        val H = 1280
        val img = BufferedImage(W, H, BufferedImage.TYPE_INT_RGB)
        val g = graphics(img)
        g.paint = GradientPaint(0f, 0f, DARK2, W.toFloat(), H.toFloat(), DARK1)
        g.fillRect(0, 0, W, H)
        // 中间一道青色波形（本工程的"音频"特征，让占位背景不那么空）
        g.color = Color(0x11, 0x9F, 0xD4)
        g.stroke = BasicStroke(6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val wave = Path2D.Double()
        for (i in 0..60) {
            val t = i / 60.0
            val env = kotlin.math.sin(Math.PI * t)
            val y = H * 0.5 + kotlin.math.sin(t * Math.PI * 8) * H * 0.06 * env
            val x = W * 0.08 + W * 0.84 * t
            if (i == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
        }
        g.draw(wave)
        g.dispose()
        return toPng(img)
    }

    private fun toPng(img: BufferedImage): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
}
