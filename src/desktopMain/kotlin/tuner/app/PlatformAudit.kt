// ============================================
// 【PlatformAudit.kt】三桌面（macOS / Windows / Linux）兼容自检
//
// 【为什么要有这个文件（2026-10-05 三桌面排查）】
//   我的开发机只有 macOS，**没法真的在 Windows/Linux 上跑** —— 那就把"平台相关的能力"变成
//   启动时的一行日志：出问题时用户把这几行发来，我立刻知道是"哪个能力"在这个平台上不成立，
//   而不是靠猜。（这也是这一轮排查的产出：能自动查的就自动查，查不了的至少说清楚。）
//
// 【已经排查掉、确认没问题的项（代码审查 + 纯函数测试）】
//   · 路径：没有硬编码分隔符/绝对路径（全走 java.io.File）；
//   · 字体：等宽用 FontFamily.Monospace（三平台各自映射到系统等宽字体），没有写 SF/Helvetica；
//   · 修饰键名：统一走 Shortcuts（mac ⌘/Option，Win/Linux Ctrl/Alt），没有硬编字符串；
//   · 换行：解析歌词时统一把 \r\n / \r 归一成 \n；
//   · 菜单加速键：Toolkit.menuShortcutKeyMaskEx（mac=⌘ / 其他=Ctrl）；
//   · 窗口底色：窗口背板透明只在 macOS 开（Win/Linux 用框架不透明底色，避免无合成器的 Linux 黑窗）；
//   · **文本编码：这一轮真的抓到并修了 bug** —— `File.readText()` 在 Windows 中文环境按 GBK 解，
//     读 UTF-8 的 .lrc/.json 会乱码 → 统一改走 tuner.io.TextFiles.readAuto（BOM 识别 + UTF-8 严格 +
//     平台编码兜底，见 TextEncodingTest）。
// ============================================
package tuner.app

import java.awt.GraphicsEnvironment
import java.awt.Toolkit

object PlatformAudit {

    /** 窗口透明度的支持情况（Linux 上没有合成器时会返回 NONE —— 那时"透明窗口"会渲染成黑色） */
    enum class Translucency { PERPIXEL, TRANSLUCENT, NONE, UNKNOWN }

    fun translucency(): Translucency = runCatching {
        val dev = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice
        when {
            dev.isWindowTranslucencySupported(
                java.awt.GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT
            ) -> Translucency.PERPIXEL
            dev.isWindowTranslucencySupported(
                java.awt.GraphicsDevice.WindowTranslucency.TRANSLUCENT
            ) -> Translucency.TRANSLUCENT
            else -> Translucency.NONE
        }
    }.getOrElse { Translucency.UNKNOWN }

    /** 启动日志：一行说清"这个平台上哪些能力成立"（用户报障时这一行最有用） */
    fun describe(): String {
        val os = System.getProperty("os.name") ?: "?"
        val headless = runCatching { GraphicsEnvironment.isHeadless() }.getOrElse { true }
        val menuMask = runCatching { Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx }.getOrElse { -1 }
        // mac=⌘(META) / 其他=Ctrl(CONTROL)：直接把掩码翻译成人话
        val maskName = when (menuMask) {
            java.awt.event.InputEvent.META_DOWN_MASK -> "⌘ Command"
            java.awt.event.InputEvent.CTRL_DOWN_MASK -> "Ctrl"
            else -> "未知($menuMask)"
        }
        return "系统 = $os · 无界面模式 = $headless · 菜单主修饰键 = $maskName · " +
            "窗口透明支持 = ${translucency()} · 等宽字体 = ${tuner.ui.Font.monoName}"
    }
}
