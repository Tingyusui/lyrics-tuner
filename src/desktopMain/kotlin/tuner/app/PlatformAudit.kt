// 三桌面兼容自检：启动时打一行日志说清"本平台哪些能力成立"，用户报障时最有用。
// 坑：Windows 中文环境 File.readText() 按 GBK 解，读 UTF-8 的 .lrc/.json 必须走 tuner.io.TextFiles.readAuto（见 TextEncodingTest）。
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

    fun describe(): String {
        val os = System.getProperty("os.name") ?: "?"
        val headless = runCatching { GraphicsEnvironment.isHeadless() }.getOrElse { true }
        val menuMask = runCatching { Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx }.getOrElse { -1 }
        val maskName = when (menuMask) {
            java.awt.event.InputEvent.META_DOWN_MASK -> "⌘ Command"
            java.awt.event.InputEvent.CTRL_DOWN_MASK -> "Ctrl"
            else -> "未知($menuMask)"
        }
        return "系统 = $os · 无界面模式 = $headless · 菜单主修饰键 = $maskName · " +
            "窗口透明支持 = ${translucency()} · 等宽字体 = ${tuner.ui.Font.monoName}"
    }
}
