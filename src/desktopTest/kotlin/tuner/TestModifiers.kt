// ============================================
// 【TestModifiers.kt】测试里怎么造"主修饰键"
//
// 【为什么需要它】用户 2026-10-05 指出：macOS 的修饰键与 Windows/Linux 不同 ——
// 主修饰键在 mac 上是 ⌘（Command），不是 Control；而 Control+左键在 mac 上会被系统翻成右键。
// 于是测试里**不能**硬编 `isCtrlPressed = true` 来表示"按住我们的修饰键"：
// 那样在 macOS 上造出来的事件根本不会命中我们的快捷键（只有 Win/Linux 能过），
// 在 Windows/Linux 上又验不到 macOS 的口径。
//
// 这里的办法：按**真实平台**造事件（`Shortcuts.primaryIsMeta` 就是框架给的平台判断），
// 于是同一份测试在三平台上验的都是"本平台该有的行为"；
// 两台平台的纯逻辑分支差异则由 ShortcutsTest 里的纯函数断言覆盖（不依赖跑在哪台机器）。
// ============================================
package tuner

// 借 Compose 的事件类型：按键事件与指针修饰符
// （KeyEvent(key=, type=, …) 这个便利构造器标了 compose 内部 API，所以下面要 @OptIn —— 和工程里
//   其它造键盘事件的地方一个口径，见 SmokeTest 的 composeKeyDown）
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers

// 借本工程的平台口径（唯一事实来源）
import tuner.app.Shortcuts

object TestModifiers {

    /** 主修饰键是不是 ⌘（macOS） */
    val primaryIsMeta: Boolean = Shortcuts.primaryIsMeta

    /** 主修饰键的名字（打印诊断信息用） */
    val primaryName: String = Shortcuts.primaryName

    /** 主修饰键的指针修饰符：macOS = ⌘，Win/Linux = Ctrl */
    fun primaryPointer(): PointerKeyboardModifiers =
        if (primaryIsMeta) PointerKeyboardModifiers(isMetaPressed = true)
        else PointerKeyboardModifiers(isCtrlPressed = true)

    /**
     * 主修饰键的"按下"事件。
     * @param shift 是否同时按 Shift（粗调 10ms 那种组合）
     */
    @OptIn(InternalComposeUiApi::class)
    fun primaryKey(key: Key, shift: Boolean = false): KeyEvent =
        if (primaryIsMeta) {
            KeyEvent(key = key, type = KeyEventType.KeyDown, isMetaPressed = true, isShiftPressed = shift)
        } else {
            KeyEvent(key = key, type = KeyEventType.KeyDown, isCtrlPressed = true, isShiftPressed = shift)
        }

    /**
     * 真·Control 的指针修饰符。
     * 【只在 macOS 上有意义】mac 上 Control+左键会被 AppKit 翻成"右键"，
     * 所以测试用它来验"Control 不被当成只选中"（在 Win/Linux 上它就是主修饰键，别拿它做这个断言）。
     */
    fun controlPointer(): PointerKeyboardModifiers = PointerKeyboardModifiers(isCtrlPressed = true)

    /** 不带任何修饰键的指针修饰符（普通单击） */
    fun noModifiers(): PointerKeyboardModifiers = PointerKeyboardModifiers()
}
