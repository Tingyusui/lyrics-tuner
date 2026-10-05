// ============================================
// 【MonoTimeTest.kt】"会变的数字必须等宽"的守卫
//
// 【用户报障（2026-10-04）】"播放过程中显示时间的字符的字体竟然不是等宽的，
// 后面连着的所有文字都在前后抖动，很鬼畜。"
//
// 【根因】比例字体里每个数字的字宽不同（"1" 窄、"8" 宽）→ 时间每变一帧，"0:01.960 / 3:21.045"
// 这一串的总宽就变一次 → 紧跟其后的提示文案被推来推去（在窗口内容较满时它不再右对齐，
// 而是紧贴时间后面，所以整串一起抖）。
//
// 【这条测试怎么量】用 Compose 自己的文本测量（TextMeasurer）：同一串字符数相同的文本，
// 宽度必须**逐像素相等**（等宽）——与具体是哪些数字无关。这是布局无关的硬不变式。
// ============================================
package tuner

import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import tuner.ui.Font

class MonoTimeTest {

    /** 在真实 Compose 环境里量一串文字的宽度（px） */
    private fun width(fontFamily: androidx.compose.ui.text.font.FontFamily?, text: String): Float {
        var result = -1f
        val scene = ImageComposeScene(width = 800, height = 200, density = Density(1f)) {
            val measurer: TextMeasurer = rememberTextMeasurer()
            val layout = measurer.measure(text, TextStyle(fontSize = 15.sp, fontFamily = fontFamily))
            result = layout.size.width.toFloat()
        }
        scene.render()
        scene.close()
        return result
    }

    @Test
    fun monospaceTimeHasTheSameWidthForDifferentNumbers() {
        // 等宽：字符数相同的不同数字组合，宽度必须完全相等
        val a = width(Font.mono, "0:00.000 / 3:21.045")
        val b = width(Font.mono, "1:11.111 / 8:88.888")
        val c = width(Font.mono, "0:01.960 / 3:21.045")
        println("[等宽] Font.mono 宽度：$a / $b / $c")
        assertEquals(a, b, 0.01f, "★ 等宽字体下不同数字的宽度必须相同（否则时间一播就抖）")
        assertEquals(a, c, 0.01f, "★ 同上")
        // 而比例字体（默认）宽度会不一样 —— 这条说明"为什么必须显式指定等宽"
        val d = width(null, "0:00.000 / 3:21.045")
        val e = width(null, "1:11.111 / 8:88.888")
        println("[等宽] 默认（比例）字体宽度：$d / $e —— 差 ${kotlin.math.abs(d - e)}px（这就是抖动来源）")
        assertNotEquals(d, e, "默认比例字体下宽度本来就不同（正因如此才要显式用等宽）")
    }

    @Test
    fun fontMonoIsARealMonospaceFamily() {
        assertEquals(
            androidx.compose.ui.text.font.FontFamily.Monospace, Font.mono,
            "Font.mono 必须是通用等宽族（三平台都映射到系统等宽字体）",
        )
        assertTrue(Font.mono != androidx.compose.ui.text.font.FontFamily.Default, "不能是默认比例字体")
    }
}
