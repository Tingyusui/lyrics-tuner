// ============================================
// 【NativeMenuBar.kt】顶部菜单栏：把"保存/导入/导出"这些工程动作做专业
//
// 【用户要求（2026-10-05）】"把很多在 ui 上的按钮，什么保存啊导入啊这些逻辑做的专业一些，
// 做到顶部菜单栏里面。windows 的 linux 的可能差不多，但 mac 的顶部菜单栏是融入原生 UI 的。"
//
// 【两平台的差别 —— 这就是"专业"的差别】
//   · **macOS**：`Desktop.setDefaultMenuBar(bar)` —— 菜单栏出现在**屏幕顶部的系统菜单栏**里
//     （和 Finder/Xcode 同一个位置，融进原生 UI，mac 独一份的行为）。
//     加速键用 `Toolkit.getMenuShortcutKeyMaskEx()` —— mac 上自动是 ⌘（Command），
//     Windows/Linux 上自动是 Ctrl —— 修饰键的平台口径由 AWT 自己给，不用我们再判一遍。
//   · **Windows/Linux**：`frame.setJMenuBar(bar)` —— 窗口内顶部的常规菜单栏（Office/VS 的样子）。
//     Compose 的窗口就是 JFrame（ComposeWindow extends JFrame），所以建首帧后
//     从 `Window.getWindows()` 里把它找出来挂上去。
//
// 【为什么菜单动作走 TunerState 的登记回调】对话框属于界面层（Swing 的 JFileChooser），
// 而菜单项也要弹它们 —— 用状态里登记的同一套回调（TunerScreen 启动时登记），
// 菜单/键盘/按钮三处共用，谁都不用重复实现"弹对话框 + 选文件"。
//
// 【不加菜单的功能】音量/阈值这类"拖动"交互留在界面（菜单里放滑块是反模式）；
// 打轴编辑（数字键/方向键）也留在键盘 —— 菜单只放"文件/工程级"的动作。
// ============================================
package tuner.app

import love.yinlin.platform.Platform
import java.awt.EventQueue
import java.awt.Frame
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.KeyStroke

object NativeMenuBar {

    /**
     * 【构建菜单栏】全部标签中文；加速键按平台自动给（mac=⌘ / 其他=Ctrl）。
     * @param state 应用状态（动作都走它；对话框走它登记的回调）
     */
    fun build(state: TunerState): JMenuBar {
        val mask = java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx   // mac=⌘ / 其他=Ctrl
        fun item(menu: JMenu, label: String, key: Int? = null, shift: Boolean = false, action: () -> Unit) {
            val it = JMenuItem(label)
            if (key != null) it.accelerator = KeyStroke.getKeyStroke(key, mask or (if (shift) ActionEvent.SHIFT_MASK else 0))
            // 菜单的点击事件本来就在 EDT 上（AWT 的规矩），直接调即可 ——
            // 包 invokeLater 会变成异步，测试里 doClick 的断言就抢在动作前面跑了（实测踩过）
            it.addActionListener { action() }
            menu.add(it)
        }
        fun separator(menu: JMenu) = menu.addSeparator()

        val bar = JMenuBar()

        // ── 文件 ──
        val file = JMenu("文件")
        item(file, "打开音频…", KeyEvent.VK_O) { state.openAudioDialog?.invoke() }
        item(file, "打开 .rachel 工程…") { state.openRachelDialog?.invoke() }
        item(file, "加载 MOD 文件夹…") { state.openModDialog?.invoke() }
        item(file, "导入歌词 / 谱面…") { state.importLyricsDialog?.invoke() }
        separator(file)
        item(file, "保存", KeyEvent.VK_S) { state.saveRachel() }                       // ⌘S / Ctrl+S
        item(file, "导出为 .rachel…", KeyEvent.VK_S, shift = true) { state.exportDialog?.invoke() }   // ⇧⌘S
        item(file, "导出 WAV…") { state.exportWavDialog?.invoke() }
        bar.add(file)

        // ── 编辑 ──
        val edit = JMenu("编辑")
        // 【撤回 / 重做】用户 2026-10-04："做好撤回重做逻辑，要让用户能够用 Z 撤回"
        item(edit, "撤回", KeyEvent.VK_Z) { state.undo() }                              // ⌘Z / Ctrl+Z
        item(edit, "重做", KeyEvent.VK_Z, shift = true) { state.redo() }                 // ⇧⌘Z / ⇧Ctrl+Z
        separator(edit)
        item(edit, "复制这段到播放条（副歌复制）", KeyEvent.VK_D, shift = true) { state.copySegmentToPlayhead() }
        bar.add(edit)
        // 【"使用帮助"不放在编辑菜单】它有自己的「帮助」菜单（F1）—— 两个菜单里各放一次是重复

        // ── 工程 ──
        val project = JMenu("工程")
        // 【谱面检查 → 打开浮层】结果在界面里可滚动看（不只状态栏一句话）；幂等 open（⌘K 与键盘两路同触发也不闪）
        item(project, "谱面检查（可玩性）", KeyEvent.VK_K) { state.openChartCheck() }
        separator(project)
        item(project, "播放 / 暂停（空格）") { state.playPause() }
        item(project, "钢琴窗八度 +1（PageUp）") { state.setOctave(1) }
        item(project, "钢琴窗八度 -1（PageDown）") { state.setOctave(-1) }
        item(project, "重渲钢琴轨") { state.renderPianoTrackNow() }
        separator(project)
        item(project, "测调性") { state.autoDetectKey() }
        bar.add(project)

        // ── 视图 ──
        val view = JMenu("视图")
        item(view, "旋律谱图 开/关") { state.toggleSpectrogram() }
        item(view, "音轨切换：原曲 → 人声 → 伴奏") {
            state.setAudioMode(
                when (state.audioMode) {
                    "vocal" -> "accomp"
                    "accomp" -> "mix"
                    else -> "vocal"
                }
            )
        }
        bar.add(view)

        // ── 帮助 ──（用户 2026-10-04："给所有的操作逻辑做一个帮助页，当然也放在顶栏。"）
        val help = JMenu("帮助")
        item(help, "使用帮助", KeyEvent.VK_F1) { state.toggleHelp() }
        bar.add(help)

        return bar
    }

    // ============================================
    // 【install】主分支：装到**窗口内的顶部菜单栏**（用户 2026-10-05：
    //   "我想说的是 mac 里面红框这些功能都应该做到蓝框那个地方……显然 windows/linux 没有那个地方，
    //    但你也要做到顶部的菜单里。哦说错了，我在主分支里。这个分支不应该做到蓝框里，但 mac 的分支确实要做"）
    //   → 主分支 = 窗口内顶栏（Win/Linux 形态，三个平台一致，"做到顶部的菜单里"）；
    //   → 蓝框（macOS 系统菜单栏）是 **mac 分支**的事（那边的 install 用 useScreenMenuBar 融进去）。
    //
    // 【为什么不是 setDefaultMenuBar】实测：从 jar/gradle 跑的进程不是"真正的 app bundle"，
    //   setDefaultMenuBar 的菜单在系统菜单栏里根本不出现（截图里只有进程名 "MainKt" + 苹果菜单）。
    //   而且它必须在"app 名"注册好之后才有意义 —— 主分支不折腾这个，老老实实挂窗口内顶栏。
    // ============================================
    fun install(state: TunerState) {
        val bar = build(state)
        if (Platform.contains(Platform.MacOS)) {
            // ====================================
            // 【macOS：菜单融进"蓝框"（屏幕顶部的系统菜单栏）—— 用户要的"mac 独一份"】
            //
            // 【标准做法：useScreenMenuBar，不是 setDefaultMenuBar】
            //   `apple.laf.useScreenMenuBar = true` 是 macOS Java 的官方开关：Swing 的 JMenuBar
            //   **搬到屏幕顶部**（和 Finder/Xcode 同一个位置）；之后正常 `frame.jMenuBar = bar`
            //   就会出现在蓝框里，加速键也自动变成 ⌘ —— 这正是"融入原生 UI"。
            //   （实测 setDefaultMenuBar 那条路在"从 jar/gradle 直接跑"的进程上根本不出现：
            //     截图里系统菜单栏只有进程名 MainKt + 苹果菜单 —— 那条路要真正的 app bundle。）
            //
            // 【时机是生死线】这两个 -D 属性必须在 **AWT 初始化之前**设置（晚了就无效）——
            //   所以它们放在 main() 的最前面（见 Main.kt），不在 instal 里；这里只是双保险再设一次。
            // ============================================
            runCatching {
                System.setProperty("apple.laf.useScreenMenuBar", "true")
                System.setProperty("apple.awt.application.name", APP_NAME)
                // 【同一套 JMenuBar】挂到窗口上 → useScreenMenuBar 让它出现在蓝框里
                EventQueue.invokeLater {
                    val frame = Frame.getWindows().filterIsInstance<javax.swing.JFrame>().firstOrNull()
                    if (frame != null) frame.jMenuBar = bar
                    else println("[菜单] 没找到可挂菜单栏的窗口（不影响使用）")
                }
            }.onFailure { println("[菜单] 蓝框融合失败（不影响使用）：${it.message}") }
        } else {
            // Windows/Linux：本分支不上玻璃/蓝框（用户："这个分支不应该做到蓝框里"）——
            // 老老实实挂窗口内顶栏
            EventQueue.invokeLater {
                val frame = Frame.getWindows().filterIsInstance<javax.swing.JFrame>().firstOrNull()
                if (frame != null) frame.jMenuBar = bar
                else println("[菜单] 没找到可挂菜单栏的窗口（不影响使用）")
            }
        }
    }

    /** 【应用名】macOS 蓝框里显示的那个名字（App 菜单的名字）；从 jar 跑时默认是 "MainKt"，要显式设 */
    const val APP_NAME = "歌词打轴器"
}
