// "会变的数字必须等宽"的守卫：比例字体里 "1" 窄 "8" 宽，时间每变一帧整串宽度就变一次，
// 紧跟其后的提示文案被推得前后抖（用户报障"很鬼畜"）。
// 用 TextMeasurer 逐像素比较：字符数相同的不同数字组合，宽度必须完全相等（与具体数字无关）。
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

    /** 在真实 Compose 环境里量文字宽度（px） */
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
        val a = width(Font.mono, "0:00.000 / 3:21.045")
        val b = width(Font.mono, "1:11.111 / 8:88.888")
        val c = width(Font.mono, "0:01.960 / 3:21.045")
        println("[等宽] Font.mono 宽度：$a / $b / $c")
        assertEquals(a, b, 0.01f, "★ 等宽字体下不同数字的宽度必须相同（否则时间一播就抖）")
        assertEquals(a, c, 0.01f, "★ 同上")
        // 对照组：比例字体（默认）宽度本来就不同 —— 这就是必须显式指定等宽的理由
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
