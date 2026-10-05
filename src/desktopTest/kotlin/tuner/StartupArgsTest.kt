// ============================================
// 【StartupArgsTest.kt】`--open` 参数解析（纯函数，快）
// 守：四种写法都要认、没有就不认、"--open" 后面跟着另一个开关时**不能**把开关当路径。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import tuner.app.StartupArgs

class StartupArgsTest {

    @Test
    fun recognizesTheCommonSpellings() {
        assertEquals("a.rachel", StartupArgs.openPath(arrayOf("--open", "a.rachel")), "--open 路径")
        assertEquals("b.rachel", StartupArgs.openPath(arrayOf("--open=b.rachel")), "--open=路径")
        assertEquals("c.rachel", StartupArgs.openPath(arrayOf("c.rachel")), "裸路径（文件关联这么传）")
        assertEquals("d.RACHEL", StartupArgs.openPath(arrayOf("--verbose", "d.RACHEL")), "扩展名大小写不敏感")
        println("[启动参数] 四种写法都认 ✓")
    }

    @Test
    fun ignoresMissingOrMalformedArguments() {
        assertNull(StartupArgs.openPath(emptyArray()), "没有参数 → null")
        assertNull(StartupArgs.openPath(arrayOf("--verbose")), "只有别的开关 → null")
        assertNull(StartupArgs.openPath(arrayOf("--open")), "★ --open 后面没东西 → 不能瞎认")
        assertNull(
            StartupArgs.openPath(arrayOf("--open", "--verbose")),
            "★ --open 后面跟着另一个开关时，不能把开关当路径（否则会去开一个叫 --verbose 的文件）",
        )
        assertNull(StartupArgs.openPath(arrayOf("随便一个不是工程的文件.txt")), "非 .rachel 不认")
        println("[启动参数] 缺失/畸形参数一律不认 ✓")
    }

    @Test
    fun pathWithSpacesSurvives() {
        assertEquals(
            "/Users/me/我的歌/四万秋 .rachel",
            StartupArgs.openPath(arrayOf("--open", "/Users/me/我的歌/四万秋 .rachel")),
            "★ 带空格与中文的路径必须原样传下去（文件关联里太常见了）",
        )
        println("[启动参数] 带空格/中文的路径 ✓")
    }

    @Test
    fun looksOpenableIsStrictAboutReality() {
        // 不存在的路径不算"能打开"（避免启动时报一个莫名其妙的错）
        assertEquals(false, StartupArgs.looksOpenable("/definitely/not/here.rachel"))
        println("[启动参数] 不存在的路径不认 ✓")
    }
}
