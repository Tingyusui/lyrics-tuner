// ============================================
// 【StartupArgsTest.kt】`--open` 参数解析 + 运行时打开队列（纯逻辑，快）
// 守：四种写法都要认、没有就不认、"--open" 后面跟着另一个开关时**不能**把开关当路径。
// 以及 macOS 文件关联的运行时队列（OpenFilesHandler → 队列 → 界面消费）：
// 入队的要能按序取走、取走后清空（同一条不能被开两次）。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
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

    // ============================================
    // 【运行时打开队列（macOS 文件关联的"app 已开着"路径）】
    // OpenFilesHandler 入队（线程安全）→ 界面层 drain 取走 —— 同一条不能被开两次。
    // 队列是全局单例：测试前后都要清干净（别的用例/别的轮次还用同一个 holder）。
    // ============================================
    @Test
    fun runtimeOpenQueueEnqueuesAndDrains() {
        val q = tuner.app.StartupArgsHolder.runtimeOpenFiles
        q.clear()   // 收尾归位（全局单例，前面别的测试可能留了东西）

        // ① 入队两条 → 队列里按序可见
        tuner.app.StartupArgsHolder.enqueueRuntimeOpen("/a/第一首.rachel")
        tuner.app.StartupArgsHolder.enqueueRuntimeOpen("/b/第二首.rachel")
        assertEquals(2, q.size, "入队两条后队列里应有两条")

        // ② drain 一次全取走，且保持顺序
        val drained = tuner.app.StartupArgsHolder.drainRuntimeOpenFiles()
        assertEquals(
            listOf("/a/第一首.rachel", "/b/第二首.rachel"),
            drained,
            "取走的顺序必须与入队一致（先点开的先开）",
        )
        assertEquals(0, q.size, "取走后队列必须清空（否则同一条会被开两次）")

        // ③ 再 drain 一次 = 空（没有重复消费）
        assertTrue(tuner.app.StartupArgsHolder.drainRuntimeOpenFiles().isEmpty(), "再取一次应为空")

        // ④ 收尾归位（清干净，别把本测试的路径留给后面的用例）
        q.clear()
        println("[运行时队列] 入队/按序取走/清空 ✓")
    }
}
