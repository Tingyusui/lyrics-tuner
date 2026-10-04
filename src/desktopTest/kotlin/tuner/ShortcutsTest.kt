// ============================================
// 【ShortcutsTest.kt】修饰键的**平台口径**：macOS 上主修饰键是 ⌘，Control 不是我们的
//
// 【为什么要专门测这个】用户 2026-10-05 报的问题：
//   "mac 的键盘什么的和 win 或者 linux 不一样，所以有些快捷键实际上在 mac 上要改 ——
//    比如 mac 没有 ctrl 但有 control，而 control 加鼠标左键在 mac 的语义里是右键，
//    而 mac 还有一个 command 键"
// 落到代码里就是两个坑：
//   ① 键盘：原来到处 `event.isCtrlPressed` → macOS 上 ⌘+←/→ 不生效，而 Control+←/→ 抢了系统的按词移动；
//   ② 鼠标：Control+左键在 mac 上被系统翻成右键 = 本工程的**删除字帧** → 想"只选中"结果删了。
// 修法见 app/Shortcuts.kt（主修饰键 = macOS 的 ⌘ / Win-Linux 的 Ctrl；mac 上 Control 整路让位）。
//
// 【这台机器测不到另一台平台怎么办】判断本身抽成了纯函数（isPrimary / shouldYieldToSystem 都带
// onMac 参数），所以**两条平台分支在任何机器上都能验**；下面只有"集成那两条"按真实平台分支断言。
// ============================================
package tuner

// 借 kotlin.test 断言
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// 借被侧：平台口径 + 键盘入口 + 手势（只看"解析后的主修饰键"怎么影响点击语义）
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.isMetaPressed   // ⌘（Meta）在指针修饰符上的扩展属性
import androidx.compose.ui.InternalComposeUiApi        // KeyEvent 的便利构造器标了 compose 内部 API
import tuner.app.Shortcuts
import tuner.app.TunerState
import tuner.app.handleKeyEvent
import tuner.ui.WaveformGestures

class ShortcutsTest {

    // 本工程真正要用的"主修饰键组合"白名单（和 KeyBindings 里的一致：方向键那一组）
    private val arrows = setOf(Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown)

    // ============================================================
    // 【一】纯函数：主修饰键到底是谁
    // ============================================================
    @Test
    fun macUsesCommandAndControlIsNotOurs() {
        // ★ 用户指出的核心差异：macOS 上按 ⌘ 才算"我们的修饰键"
        assertTrue(
            Shortcuts.isPrimary(meta = true, ctrl = false, onMac = true),
            "macOS 上 ⌘（Command/Meta）才是主修饰键",
        )
        assertFalse(
            Shortcuts.isPrimary(meta = false, ctrl = true, onMac = true),
            "★ macOS 上 Control 不是我们的主修饰键（Control+左键=右键、Control+字母=光标键）",
        )
    }

    @Test
    fun windowsAndLinuxUseControl() {
        assertTrue(
            Shortcuts.isPrimary(meta = false, ctrl = true, onMac = false),
            "Windows/Linux 上 Ctrl 是主修饰键",
        )
        assertFalse(
            Shortcuts.isPrimary(meta = true, ctrl = false, onMac = false),
            "Windows/Linux 上 Win 键（Meta）不是我们的主修饰键",
        )
    }

    // ============================================================
    // 【二】纯函数：该不该让给系统/文本
    // ============================================================
    @Test
    fun ourArrowCombosAreNeverYielded() {
        assertFalse(
            Shortcuts.shouldYieldToSystem(Key.DirectionLeft, meta = true, ctrl = false, hotkeyKeys = arrows, onMac = true),
            "macOS：⌘+← 是我们的（微调字帧），不许让",
        )
        assertFalse(
            Shortcuts.shouldYieldToSystem(Key.DirectionLeft, meta = false, ctrl = true, hotkeyKeys = arrows, onMac = false),
            "Win/Linux：Ctrl+← 是我们的，不许让",
        )
    }

    @Test
    fun lettersAreAlwaysLeftToTheSystem() {
        // 【注意这里没有 S 和 Z】它们现在是我们的快捷键（⌘S 保存 / ⌘Z 撤销删除）——
        // 剪贴板那三件套（A/C/V/X）才是永远让位的
        for (k in listOf(Key.A, Key.C, Key.V, Key.X)) {
            assertTrue(
                Shortcuts.shouldYieldToSystem(k, meta = true, ctrl = false, hotkeyKeys = arrows, onMac = true),
                "macOS：⌘+$k 是文本编辑（全选/复制/粘贴/剪切/撤销），必须让",
            )
            assertTrue(
                Shortcuts.shouldYieldToSystem(k, meta = false, ctrl = true, hotkeyKeys = arrows, onMac = false),
                "Win/Linux：Ctrl+$k 是文本编辑，必须让",
            )
        }
    }

    @Test
    fun macYieldsEveryControlCombinationEvenOurArrows() {
        // mac 上 Control 整路不是我们的：连方向键也让（那是系统的"按词移动光标"）
        assertTrue(
            Shortcuts.shouldYieldToSystem(Key.DirectionLeft, meta = false, ctrl = true, hotkeyKeys = arrows, onMac = true),
            "★ macOS：Control+← 归系统（按词移动光标），我们不抢",
        )
        assertTrue(
            Shortcuts.shouldYieldToSystem(Key.A, meta = false, ctrl = true, hotkeyKeys = arrows, onMac = true),
            "★ macOS：Control+A（Emacs 式行首）归系统",
        )
    }

    // ============================================================
    // 【三】集成：真实平台上，键盘入口的行为
    // （按真实平台分支断言 —— 只验"本机该有的结果"，两平台的纯逻辑差异上面已经覆盖）
    // ============================================================
    @OptIn(InternalComposeUiApi::class)   // KeyEvent(key=, type=, …) 是 compose 内部 API（与工程其它地方同口径）
    @Test
    fun primaryArrowIsConsumedAndMacControlIsNot() {
        val s = TunerState()   // 不载入音频也要能用（快捷键不许依赖音频，这是以前修过的 bug）
        s.applyLyrics("测")
        s.placeCharAt(40000L)
        s.selectChar(0)

        // 主修饰键 + → ：三个平台都必须被我们消费（微调选中字帧）
        val primaryEvent = TestModifiers.primaryKey(Key.DirectionRight)
        assertTrue(
            handleKeyEvent(s, lyricsFocused = false, event = primaryEvent),
            "${TestModifiers.primaryName}+→ 必须被消费（这是我们的微调快捷键）",
        )

        if (Shortcuts.primaryIsMeta) {
            // macOS 专属：Control+→ 不该被我们消费（由上面 shouldYieldToSystem 的规则保证）
            val ctrlEvent = androidx.compose.ui.input.key.KeyEvent(
                key = Key.DirectionRight,
                type = androidx.compose.ui.input.key.KeyEventType.KeyDown,
                isCtrlPressed = true,
            )
            assertFalse(
                handleKeyEvent(s, lyricsFocused = false, event = ctrlEvent),
                "★ macOS：Control+→ 不该被我们吃掉（Control 在 mac 上归系统）",
            )
        }
    }

    // ============================================================
    // 【四】鼠标：解析后的"主修饰键"决定点击语义
    //   primary=true  → 只选中，播放条一动不动
    //   primary=false → 定位播放条 + 顺带选中（第二十三轮硬规则）
    // 这是 headless 的手势级验证：不依赖界面渲染，也不依赖音频素材。
    // ============================================================
    @Test
    fun primaryClickSelectsWithoutMovingThePlayhead() {
        // 用"合成音频"造状态：点击语义要有一条时间轴才验得了（totalFrames > 0），
        // 而这条测试跟"音频里是什么歌"毫无关系 —— 所以不依赖那个 400MB 的真实素材
        // （见 TestAudio.syntheticState 的说明：不依赖素材的用例不该被素材拖红）。
        val s = TestAudio.syntheticState()
        s.applyLyrics("测")
        s.placeCharAt(40000L)
        s.resizeChar(0, "end", 80000L)
        s.seek(0L)
        s.selectChar(null)

        val g = WaveformGestures()
        val width = 1000f
        val x = s.timeline.xOf(40000L, width)          // 点在字帧身上
        val yHouse = 1f                                 // y 取值无所谓：命中判定走 yOnHouse 回调

        // ① 主修饰键 + 单击 → 只选中，播放条不动
        g.onPress(alt = false, primary = true, x = x, y = yHouse)
        g.onTap(s, Offset(x, yHouse), width, rulerPx = 0f, glyphHalfW = 6f, yOnHouse = { true })
        assertEquals(0, s.project.selectedChar, "主修饰键+单击应选中字帧")
        assertEquals(0L, s.position, "★ 主修饰键+单击不许动播放条")

        // ② 普通单击 → 定位 + 顺带选中
        s.selectChar(null)
        g.onPress(alt = false, primary = false, x = x, y = yHouse)
        g.onTap(s, Offset(x, yHouse), width, rulerPx = 0f, glyphHalfW = 6f, yOnHouse = { true })
        assertEquals(0, s.project.selectedChar, "普通单击也要顺带选中")
        assertTrue(s.position > 0L, "★ 普通单击要定位播放条（实际 ${s.position}）")
    }

    // ============================================================
    // 【五】界面提示文案跟着平台走（不要再对着 mac 用户写 "Ctrl+单击"）
    // ============================================================
    @Test
    fun hintsUseThePlatformModifierName() {
        val expected = if (Shortcuts.primaryIsMeta) "⌘" else "Ctrl"
        assertEquals(expected, Shortcuts.primaryName, "主修饰键名字要跟平台一致")
        assertEquals(
            "${expected}+单击", Shortcuts.selectOnlyHint,
            "只选中的提示要写成 \"$expected+单击\"",
        )
        assertEquals(
            "${expected}+←", Shortcuts.hint("Ctrl+←"),
            "把旧文案里的 Ctrl 换成平台主修饰键（macOS 上就是 ⌘）",
        )
        // 【Alt 的名字】用户 2026-10-05："文字提示的 alt 选中改成 option，mac 没有 alt。
        // 但你这个在 win 和 linux 上不能是 option。" —— 这里把两个平台的说法都钉住
        val expectedAlt = if (Shortcuts.primaryIsMeta) "Option" else "Alt"
        assertEquals(expectedAlt, Shortcuts.altName, "macOS 上那个键叫 Option，Win/Linux 上叫 Alt")
        assertEquals(
            "${expectedAlt}+左键", Shortcuts.hint("Alt+左键建字帧").substringBefore("建字帧"),
            "提示里的 Alt 要按平台改成 Option（mac）/ Alt（Win-Linux）",
        )
        assertEquals("${expected}+Z", Shortcuts.undoHint, "撤销键的名字也要跟平台（⌘Z / CtrlZ）")
        // 指针修饰符与键盘事件都按真实平台造（TestModifiers 是测试侧的唯一入口）
        assertEquals(Shortcuts.primaryIsMeta, TestModifiers.primaryIsMeta)
        val pm: PointerKeyboardModifiers = TestModifiers.primaryPointer()
        assertEquals(
            Shortcuts.primaryIsMeta, pm.isMetaPressed,
            "主修饰键的指针修饰符：macOS 上必须是 Meta（⌘），否则 Control+左键会被系统当右键",
        )
    }
}
