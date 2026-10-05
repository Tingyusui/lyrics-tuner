// ============================================
// 【HelpPageTest.kt】帮助页：内容齐 + 三个入口 + 能渲染
//
// 【用户要求（2026-10-04）】"给所有的操作逻辑做一个帮助页，当然也放在顶栏。那一堆文字就可以去掉了。"
// 所以这条测试守三件事：
//   ① 内容**齐**：每个功能域（播放/打轴/波形/混音/工程/自动/排错）都得有章节 —— 否则"去掉了界面文字"
//      就变成"哪儿都查不到"；
//   ② 修饰键**按平台**写：mac 上必须出现 ⌘ / Option（不能对着 mac 用户写 Ctrl / Alt）；
//   ③ 入口**能用**：F1 切换、菜单里有「使用帮助」、状态开关驱动覆盖层。
// ============================================
package tuner

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import tuner.app.handleKeyEvent
import tuner.app.Shortcuts
import tuner.ui.HelpContent

@OptIn(androidx.compose.ui.InternalComposeUiApi::class)   // KeyEvent 构造是 compose 内部 API（本工程测试里一贯这么造键事件）
class HelpPageTest {

    @Test
    fun helpCoversEveryFeatureArea() {
        val all = HelpContent.allText()
        // 功能域关键词（"那一堆文字"搬过去以后，每个域都得能查到）
        val must = listOf(
            "播放", "打轴", "字帧", "波形", "滚轮", "混音", "Solo", "Mute",
            ".rachel", "保存", "自动", "捕捉", "测调性", "崩溃", "crash.log",
        )
        for (k in must) {
            assertTrue(all.contains(k), "帮助页里应该能查到「$k」（否则功能等于没说明）")
        }
        val sections = HelpContent.sections()
        assertTrue(sections.size >= 6, "帮助页至少分 6 节（现在 ${sections.size} 节）")
        println("[帮助] ${sections.size} 节 / ${sections.sumOf { it.entries.size }} 条：${sections.joinToString("、") { it.title }}")
    }

    @Test
    fun helpUsesPlatformModifierNames() {
        val all = HelpContent.allText()
        // 主修饰键：mac = ⌘ / 其他 = Ctrl；Alt 键名：mac = Option / 其他 = Alt
        assertTrue(
            all.contains(Shortcuts.primaryName),
            "帮助里的修饰键必须用平台名（${Shortcuts.primaryName}），不能硬编",
        )
        assertTrue(all.contains(Shortcuts.altName), "Alt/Option 也要按平台写")
        if (Shortcuts.primaryIsMeta) {
            assertTrue(all.contains("⌘"), "macOS 上帮助里应出现 ⌘")
            // ⚠️ 断言消息会被**先算出来**（即使条件为真）——所以消息里不能写"假设失败才成立"的代码。
            // 我第一版在消息里用 `first { it.contains("Ctrl") }`，条件为真时照样抛 NoSuchElementException。
            val ctrlLine = all.lines().firstOrNull { it.contains("Ctrl") }
            assertFalse(
                ctrlLine != null,
                "★ macOS 上不该出现 Ctrl+（会误导用户）—— 实际出现在：$ctrlLine",
            )
        }
    }

    @Test
    fun f1TogglesHelpAndEscapeClosesIt() {
        val s = TestAudio.syntheticState(seconds = 5)
        assertFalse(s.showHelp, "默认不显示帮助（不挡着打轴）")
        // F1 打开
        val f1 = KeyEvent(Key.F1, KeyEventType.KeyDown)
        assertTrue(handleKeyEvent(s, lyricsFocused = false, event = f1), "F1 应被我们处理")
        assertTrue(s.showHelp, "F1 之后帮助应打开")
        // F1 再按 = 关闭
        handleKeyEvent(s, lyricsFocused = false, event = f1)
        assertFalse(s.showHelp, "F1 是开关（再按一次关闭）")
        // Esc 关：先打开再 Esc
        s.toggleHelp()
        assertTrue(s.showHelp)
        handleKeyEvent(s, lyricsFocused = false, event = KeyEvent(Key.Escape, KeyEventType.KeyDown))
        assertFalse(s.showHelp, "Esc 应关闭帮助")
        println("[帮助] F1 开关 ✓ · Esc 关闭 ✓")
    }

    @Test
    fun helpOverlayRendersAndDiffersFromTheNormalScreen() {
        // 打开帮助后画面必须真的变了（防"开关翻转但界面没画"）
        fun render(showHelp: Boolean): IntArray {
            val s = TestAudio.syntheticState(seconds = 5)
            if (showHelp) s.toggleHelp()
            val scene = ImageComposeScene(width = 1280, height = 800, density = Density(1f)) {
                tuner.ui.TunerScreen(state = s)
            }
            scene.render()
            val img = scene.render()
            val f = java.io.File(if (showHelp) "build/help-open.png" else "build/help-closed.png")
            f.parentFile?.mkdirs(); f.writeBytes(img.encodeToData()!!.bytes)
            scene.close()
            // 【像素要从 PNG 读回】scene.render() 给的是 Compose 的 ImageBitmap（没有 getRGB）——
            // 本工程其他像素测试也是"写出 PNG 再用 ImageIO 读"这个路子。
            // ★ 上一版我忘读像素、直接返回全 0 的数组 → 报"0% 差异"，差点误判成"帮助没画出来"。
            val read = javax.imageio.ImageIO.read(f.inputStream())
            val px = IntArray(read.width * read.height)
            read.getRGB(0, 0, read.width, read.height, px, 0, read.width)
            return px
        }
        val closed = render(false)
        val open = render(true)
        var diff = 0
        for (i in closed.indices) if (closed[i] != open[i]) diff++
        val ratio = diff.toDouble() / closed.size
        println("[帮助] 打开帮助后画面变化 %.0f%%（截图：build/help-open.png）".format(ratio * 100))
        assertTrue(ratio > 0.15, "打开帮助应显著改变画面（实际 %.1f%%）—— 否则是开关没接上".format(ratio * 100))
    }

    @Test
    fun menuHasAHelpEntry() {
        val s = TestAudio.syntheticState(seconds = 5)
        val bar = tuner.app.NativeMenuBar.build(s)
        var found = false
        for (i in 0 until bar.menuCount) {
            val m = bar.getMenu(i)
            if (m.text != "帮助") continue
            for (j in 0 until m.itemCount) if (m.getItem(j)?.text == "使用帮助") found = true
        }
        assertTrue(found, "★ 顶栏菜单里必须有「帮助 → 使用帮助」（用户明确要求放顶栏）")
    }
}
