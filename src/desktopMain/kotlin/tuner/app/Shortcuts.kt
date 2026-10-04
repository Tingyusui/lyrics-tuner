// ============================================
// 【Shortcuts.kt】修饰键的**平台口径**：一个地方说清"主修饰键"到底是谁
//
// 【为什么要有这个文件】用户 2026-10-05 指出的问题：
//   "mac 的键盘什么的和 win 或者 linux 不一样，所以有些快捷键实际上在 mac 上要改 ——
//    比如 mac 没有 ctrl 但有 control，而 control 加鼠标左键在 mac 的语义里是右键，
//    而 mac 还有一个 command 键"
//
// 具体到本工程，原来到处都是 `event.isCtrlPressed`，于是 macOS 上：
//   ① **鼠标**：Control+左键会被 AppKit/系统翻译成"右键"（secondary button）。
//      而本工程的右键 = **删除字帧** —— 也就是说 macOS 用户按 Ctrl+单击想"只选中"，
//      结果**把字帧删了**（Ctrl+单击在 mac 上根本到不了我们的"只选中"分支）。
//   ② 键盘：Ctrl+←/→ 在 macOS 的直觉里不是"微调"，⌘+←/→ 才是平台惯例；
//      而且 Ctrl+字母在 macOS 上是 Emacs 式的光标键（Ctrl+A 行首、Ctrl+E 行尾、Ctrl+K 删到行尾），
//      我们更不该抢。
//
// 【口径】
//   · **主修饰键（primary）** = macOS 的 ⌘（Command / Meta）；Windows/Linux 的 Ctrl。
//   · macOS 上 **Ctrl 完全不是我们的**（那一路留给系统/文本：Control+左键=右键、Ctrl+字母=光标键）。
//   · Alt（macOS 上叫 Option）三平台都留着，语义一致（Alt+单击 = 建字帧），不动。
//
// 【为什么把判断写成"纯函数 + 可注入平台标记"】工程规矩：核心判定要能单测。
// `isPrimary(meta, ctrl, onMac)` 是一支纯函数，测试里能把 mac 与 win 两条分支都验一遍
// （不然在 macOS 上永远测不到 Windows 的那条、反之亦然）。
// ============================================
package tuner.app

// 借框架的平台判断（内部按 os.name 判定，不是自己再解析一遍系统信息）
import love.yinlin.platform.Platform

object Shortcuts {

    /** 主修饰键是不是 ⌘（macOS）。true = macOS，false = Windows/Linux。 */
    val primaryIsMeta: Boolean = Platform.contains(Platform.MacOS)

    /** 主修饰键在界面/文档里的名字（写状态栏与提示时用，避免硬编 "Ctrl"） */
    val primaryName: String get() = if (primaryIsMeta) "⌘" else "Ctrl"

    /** "只选中"这个动作的修饰键名字（macOS 上是 ⌘+单击；Win/Linux 是 Ctrl+单击） */
    val selectOnlyHint: String get() = "$primaryName+单击"

    // ============================================
    // 【Alt 在 macOS 上叫 Option】用户 2026-10-05："文字提示的 alt 选中改成 option，mac 没有 alt。
    // 但你这个在 win 和 linux 上不能是 option。"
    // 优雅的做法：名字放在这里一处，界面文案统一走 hint() 生成本平台的说法 ——
    // 于是同一行提示在 mac 上写 "Option+左键"，在 Win/Linux 上写 "Alt+左键"，谁都不用在正文里
    // 硬编某个平台的名字（也就不会再出现"改了 mac 忘了 win"这种事）。
    // ============================================
    val altName: String get() = if (primaryIsMeta) "Option" else "Alt"

    /** "建字帧"那个动作的修饰键名字（macOS 上是 Option+左键；Win/Linux 是 Alt+左键） */
    val createFrameHint: String get() = "$altName+左键"

    /** "撤销上一次删除"的键名（macOS = ⌘+Z，Win/Linux = Ctrl+Z） */
    val undoHint: String get() = "$primaryName+Z"

    // ============================================
    // 【isPrimary】纯函数：这一组修饰键是不是"主修饰键组合"
    // onMac 默认取真实平台，测试可以显式传两边各验一次。
    // ============================================
    fun isPrimary(meta: Boolean, ctrl: Boolean, onMac: Boolean = primaryIsMeta): Boolean =
        if (onMac) meta else ctrl

    /**
     * 【isPrimaryKeyEvent】键盘事件里判主修饰键。
     * 注意：macOS 上必须用 isMetaPressed（Command）—— `isCtrlPressed` 在 mac 上是 Control，
     * 而 Control 在 mac 上不归我们（见文件头的口径）。
     */
    fun isPrimaryKeyEvent(meta: Boolean, ctrl: Boolean): Boolean = isPrimary(meta, ctrl)

    /**
     * 【shouldYieldToSystem】纯函数：这个"主修饰键 + 按键"组合是不是该**让给系统/文本**。
     *
     * 两类让位：
     *   ① 主修饰键 + 不在白名单里的键 —— 无论哪个平台都要让：⌘A/C/V/X/Z 与 Ctrl+A/C/V/X/Z
     *      都是"全选/复制/粘贴/剪切/撤销"，抢了就是用户报过的"复制粘贴用不了"。
     *   ② macOS 上任何 Ctrl 组合 —— Ctrl 不是我们的主修饰键，整路让给系统。
     *
     * @param hotkeyKeys 本工程真正要用的键（方向键那一组）
     */
    fun shouldYieldToSystem(
        key: Any,
        meta: Boolean,
        ctrl: Boolean,
        hotkeyKeys: Set<Any>,
        onMac: Boolean = primaryIsMeta,
    ): Boolean {
        if (onMac && ctrl) return true                                          // ② macOS：Ctrl 整路让位
        if (isPrimary(meta, ctrl, onMac) && key !in hotkeyKeys) return true      // ① 主修饰键 + 非白名单
        return false
    }

    // ============================================
    // 【给用户看的提示文案】状态栏/说明里不要再硬编 Ctrl 或 Alt
    // （用户就是在 mac 上被这个绊到的：mac 上主修饰键是 ⌘，而且 mac 没有 Alt、那个键叫 Option）
    // 只替换带 "+" 的组合写法（"Ctrl+" / "Alt+"）—— 避免误伤正文里偶然出现的这三个字母。
    // ============================================
    fun hint(text: String): String =
        text.replace("Ctrl+", "$primaryName+").replace("Alt+", "$altName+")
}
