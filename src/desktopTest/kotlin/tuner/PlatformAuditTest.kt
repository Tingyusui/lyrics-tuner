// ============================================
// 【PlatformAuditTest.kt】三桌面自检：必须"永远能说话"
//
// 这条不测"平台一定支持什么"（我的开发机只有 macOS）—— 测的是**自检本身足够健壮**：
// 在无界面/受限环境里也不能抛异常，否则用户报障时连这行日志都拿不到。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertTrue
import tuner.app.PlatformAudit

class PlatformAuditTest {

    @Test
    fun describeNeverThrowsAndSaysSomethingUseful() {
        val line = PlatformAudit.describe()
        println("[自检] $line")
        assertTrue(line.contains("系统 ="), "要说清是哪个系统")
        assertTrue(line.contains("菜单主修饰键 ="), "要说清菜单主修饰键（mac=⌘ / 其他=Ctrl）")
        assertTrue(line.contains("窗口透明支持 ="), "要说清窗口透明支持（Linux 无合成器时会 NONE）")
        assertTrue(line.contains("等宽字体 ="), "要说清等宽字体（时间抖动的那个修复点）")
    }

    @Test
    fun translucencyIsOneOfTheKnownValues() {
        val t = PlatformAudit.translucency()
        println("[自检] 窗口透明支持 = $t")
        assertTrue(
            t in listOf(
                PlatformAudit.Translucency.PERPIXEL,
                PlatformAudit.Translucency.TRANSLUCENT,
                PlatformAudit.Translucency.NONE,
                PlatformAudit.Translucency.UNKNOWN,
            ),
            "只允许这四种（不许崩、不许返回别的）",
        )
    }
}
