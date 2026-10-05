// 测试里怎么造"主修饰键"：必须按**真实平台**造（`Shortcuts.primaryIsMeta`），
// 不能硬编 isCtrlPressed —— mac 的主修饰键是 ⌘ 而不是 Control（Control+左键还会被系统翻成右键），
// 硬编在 macOS 上根本命不中我们的快捷键。两平台的纯逻辑分支差异由 ShortcutsTest 覆盖。
package tuner

// KeyEvent(key=, type=, …) 这个便利构造器标了 compose 内部 API，所以下面要 @OptIn
// （与工程里其它造键盘事件的地方一个口径，见 SmokeTest 的 composeKeyDown）
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers

import tuner.app.Shortcuts

object TestModifiers {

    val primaryIsMeta: Boolean = Shortcuts.primaryIsMeta

    /** 主修饰键的显示名（诊断打印用） */
    val primaryName: String = Shortcuts.primaryName

    fun primaryPointer(): PointerKeyboardModifiers =
        if (primaryIsMeta) PointerKeyboardModifiers(isMetaPressed = true)
        else PointerKeyboardModifiers(isCtrlPressed = true)

    /** 主修饰键的按下事件；shift = 同时按 Shift（粗调 10ms 那种组合） */
    @OptIn(InternalComposeUiApi::class)
    fun primaryKey(key: Key, shift: Boolean = false): KeyEvent =
        if (primaryIsMeta) {
            KeyEvent(key = key, type = KeyEventType.KeyDown, isMetaPressed = true, isShiftPressed = shift)
        } else {
            KeyEvent(key = key, type = KeyEventType.KeyDown, isCtrlPressed = true, isShiftPressed = shift)
        }

    /**
     * 真·Control 的指针修饰符。**只在 macOS 上有意义**：mac 上 Control+左键会被 AppKit 翻成右键，
     * 用它验"Control 不被当成只选中"（Win/Linux 上它就是主修饰键，别拿它做这个断言）。
     */
    fun controlPointer(): PointerKeyboardModifiers = PointerKeyboardModifiers(isCtrlPressed = true)

    fun noModifiers(): PointerKeyboardModifiers = PointerKeyboardModifiers()
}
