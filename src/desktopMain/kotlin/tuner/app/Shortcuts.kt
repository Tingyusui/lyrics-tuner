// 主修饰键：mac = ⌘（Command/Meta），Windows/Linux = Ctrl；Alt（mac 叫 Option）三平台语义一致（Alt+单击 = 建字帧）。
// mac 上 Ctrl 整路让位：Control+左键会被 AppKit 翻成右键（本工程右键 = 删字帧 —— 用户按 Ctrl+单击想
// "只选中"，结果字帧被删了），Control+字母是 Emacs 光标键。isPrimary 是纯函数、平台标记可注入（否则 mac 上测不到 win 分支）。
package tuner.app

// 用框架的平台判断（内部按 os.name 判定），别自己再解析一遍系统信息
import love.yinlin.platform.Platform

object Shortcuts {

    val primaryIsMeta: Boolean = Platform.contains(Platform.MacOS)

    val primaryName: String get() = if (primaryIsMeta) "⌘" else "Ctrl"

    val selectOnlyHint: String get() = "$primaryName+单击"

    // Alt 在 mac 上叫 Option；名字只此一处，界面文案统一走 hint() 生成，不会改了 mac 忘了 win
    val altName: String get() = if (primaryIsMeta) "Option" else "Alt"

    val createFrameHint: String get() = "$altName+左键"

    val undoHint: String get() = "$primaryName+Z"

    fun isPrimary(meta: Boolean, ctrl: Boolean, onMac: Boolean = primaryIsMeta): Boolean =
        if (onMac) meta else ctrl

    /** macOS 上必须看 isMetaPressed（Command）—— isCtrlPressed 在 mac 上不归我们 */
    fun isPrimaryKeyEvent(meta: Boolean, ctrl: Boolean): Boolean = isPrimary(meta, ctrl)

    /** 这个"主修饰键 + 按键"组合该不该让给系统/文本：
     *  ① 主修饰键 + 不在 hotkeyKeys 白名单里的键（⌘A/C/V/X/Z = 全选/复制/粘贴/剪切/撤销，抢了就被抱怨）
     *  ② macOS 上任何 Ctrl 组合（Ctrl 不是我们的主修饰键，整路让位） */
    fun shouldYieldToSystem(
        key: Any,
        meta: Boolean,
        ctrl: Boolean,
        hotkeyKeys: Set<Any>,
        onMac: Boolean = primaryIsMeta,
    ): Boolean {
        if (onMac && ctrl) return true
        if (isPrimary(meta, ctrl, onMac) && key !in hotkeyKeys) return true
        return false
    }

    // 只替换带 "+" 的组合写法，避免误伤正文里偶然出现的这几个字母
    fun hint(text: String): String =
        text.replace("Ctrl+", "$primaryName+").replace("Alt+", "$altName+")
}
