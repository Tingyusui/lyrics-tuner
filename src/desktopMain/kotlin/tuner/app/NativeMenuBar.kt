// 菜单模型 + macOS 的 Swing 渲染。三个平台吃同一份模型（model()），改菜单只改一处：
//   macOS     → build() 渲染成 JMenuBar，挂到窗口后由系统挪到屏幕顶部（main() 里设了 useScreenMenuBar）
//   Win/Linux → ui/MenuTopBar.kt 渲染成标题栏内的 Compose 下拉菜单（窗口是无边框自绘标题栏，
//               jMenuBar 只能堆在标题栏外面，所以那边不走 Swing）
// 菜单动作走 TunerState 上登记的回调与命令，菜单/键盘/界面三处共用同一套实现。
package tuner.app

import java.awt.EventQueue
import java.awt.Frame
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.ButtonGroup
import javax.swing.JCheckBoxMenuItem
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.JRadioButtonMenuItem
import javax.swing.KeyStroke
import love.yinlin.platform.Platform
import tuner.model.KEY_MAX
import tuner.model.KEY_NAMES
import tuner.model.KEY_NAMES_FLAT

/** 菜单项（平台无关）。checked/selected 是 lambda：Compose 菜单弹出时读实时状态；
 *  Swing 菜单不会重组，靠 TunerScreen 的状态监听整体重建来刷新。 */
sealed interface MenuEntry {
    /** @param shortcutKey AWT 键码：macOS 上是真加速键；Win/Linux 只生成右侧提示文案（真处理在 KeyBindings.kt）
     *  @param hint 覆盖提示文案：真实键位与"加速键"不一致时用（PgUp/F1 在 KeyBindings 里是裸键） */
    class Action(
        val label: String,
        val shortcutKey: Int? = null,
        val shift: Boolean = false,
        val hint: String? = null,
        val onClick: () -> Unit,
    ) : MenuEntry

    class Check(val label: String, val checked: () -> Boolean, val onToggle: (Boolean) -> Unit) : MenuEntry

    class Radio(val label: String, val selected: () -> Boolean, val onSelect: () -> Unit) : MenuEntry

    /** 只有一级子菜单（音轨）；Compose 侧渲染成"组标题 + 缩进项"，不做真二级弹窗 */
    class SubMenu(val label: String, val entries: List<MenuEntry>) : MenuEntry

    data object Separator : MenuEntry
}

class TopMenu(val label: String, val entries: List<MenuEntry>)

object NativeMenuBar {

    /** 键码 → 菜单右侧提示文案。只有 Win/Linux 的 Compose 菜单会用到（mac 的 Swing 菜单自己画加速键） */
    private fun shortcutHint(key: Int?, shift: Boolean, hint: String?): String? {
        if (hint != null) return hint
        val name = when (key) {
            null -> return null
            KeyEvent.VK_PAGE_UP -> "PgUp"
            KeyEvent.VK_PAGE_DOWN -> "PgDn"
            KeyEvent.VK_F1 -> "F1"
            else -> KeyEvent.getKeyText(key)
        } ?: return null
        return Shortcuts.primaryName + "+" + (if (shift) "Shift+" else "") + name
    }

    /** 菜单内容（三平台共用） */
    fun model(state: TunerState): List<TopMenu> {
        fun action(label: String, key: Int? = null, shift: Boolean = false, hint: String? = null, onClick: () -> Unit) =
            MenuEntry.Action(label, key, shift, shortcutHint(key, shift, hint), onClick)

        // ── 文件 ──
        val file = TopMenu("文件", listOf(
            action("打开音频…", KeyEvent.VK_O) { state.openAudioDialog?.invoke() },
            action("打开 .rachel 工程…") { state.openRachelDialog?.invoke() },
            action("加载 MOD 文件夹…") { state.openModDialog?.invoke() },
            action("导入歌词 / 谱面…") { state.importLyricsDialog?.invoke() },
            MenuEntry.Separator,
            action("保存", KeyEvent.VK_S) { state.saveRachel() },
            action("导出为 .rachel…", KeyEvent.VK_S, shift = true) { state.exportDialog?.invoke() },
            action("导出 WAV…") { state.exportWavDialog?.invoke() },
        ))

        // ── 编辑 ──
        val edit = TopMenu("编辑", listOf(
            action("撤回", KeyEvent.VK_Z) { state.undo() },
            action("重做", KeyEvent.VK_Z, shift = true) { state.redo() },
            MenuEntry.Separator,
            action("复制这段到播放条（副歌复制）", KeyEvent.VK_D, shift = true) { state.copySegmentToPlayhead() },
        ))

        // ── 播放 ──
        val play = TopMenu("播放", listOf(
            listOf<MenuEntry>(action("播放 / 暂停（空格）") { state.playPause() }, MenuEntry.Separator),
            listOf(0.5f, 0.75f, 1.0f).map { s ->
                MenuEntry.Radio("倍速 ${s}x", { state.speed == s }) { state.setSpeed(s) }
            },
        ).flatten())

        // ── 调性 ──
        val key = TopMenu("调性", listOf(
            (0..KEY_MAX).map { k ->
                val sharp = KEY_NAMES[k]
                val flat = KEY_NAMES_FLAT[k]
                MenuEntry.Radio(if (sharp == flat) sharp else "$sharp/$flat", { state.project.key == k }) { state.setKey(k) }
            },
            listOf(MenuEntry.Separator, action("自动测调性") { state.autoDetectKey() }),
        ).flatten())

        // ── 打轴 ──
        val tune = TopMenu("打轴", listOf(
            action("捕捉字头（按起音铺初稿 / 已有字帧则吸附对齐）") { state.autoCaptureCharStarts() },
            action("自动填谱（按旋律谱图填简谱）") { state.autoFillPitchFromSpectrogram() },
            action("结尾吸附（音符结尾 = 下一个音符起点）") { state.autoSnapNoteEnds() },
            MenuEntry.Separator,
            action("整体八度 +1") { state.transposeAllOctaves(1) },
            action("整体八度 −1") { state.transposeAllOctaves(-1) },
            MenuEntry.Separator,
            action("找重复段（自动检测）", KeyEvent.VK_R) { state.suggestRepeat() },
            action("谱面检查（可玩性）", KeyEvent.VK_K) { state.checkChart() },
        ))

        // ── 视图 ──
        val view = TopMenu("视图", listOf(
            MenuEntry.Check("旋律谱图", { state.showSpectrogram }) { state.toggleSpectrogram() },
            MenuEntry.SubMenu("音轨", listOf("mix" to "原曲", "vocal" to "纯人声（原曲 − 伴奏）", "accomp" to "纯伴奏").map { (mode, label) ->
                MenuEntry.Radio(label, { state.audioMode == mode }) { state.setAudioMode(mode) }
            }),
            MenuEntry.Separator,
            // PgUp/PgDn 与 F1 的真实键位是裸键（KeyBindings.kt），hint 覆盖掉加速键推导出的 Ctrl 前缀
            action("钢琴窗八度 +1", KeyEvent.VK_PAGE_UP, hint = "PgUp") { state.setOctave(1) },
            action("钢琴窗八度 −1", KeyEvent.VK_PAGE_DOWN, hint = "PgDn") { state.setOctave(-1) },
            action("重渲钢琴轨（把钢琴混进播放流）") { state.renderPianoTrackNow() },
            MenuEntry.Separator,
            MenuEntry.Check("自动保存（最后一次编辑 2 秒后保存）", { state.autoSave }) { state.setAutoSave(it) },
        ))

        // ── 帮助 ──
        val help = TopMenu("帮助", listOf(
            action("使用帮助", KeyEvent.VK_F1, hint = "F1") { state.toggleHelp() },
        ))

        return listOf(file, edit, play, key, tune, view, help)
    }

    // ── macOS：渲染成 Swing 菜单栏（挂上去后系统挪到屏幕顶部） ──

    private fun addEntries(menu: JMenu, entries: List<MenuEntry>, mask: Int) {
        var radioGroup: ButtonGroup? = null
        for (entry in entries) {
            if (entry !is MenuEntry.Radio) radioGroup = null   // 连续的单选归一组，被打断就另起一组
            when (entry) {
                is MenuEntry.Action -> {
                    val item = JMenuItem(entry.label)
                    if (entry.shortcutKey != null) {
                        item.accelerator = KeyStroke.getKeyStroke(
                            entry.shortcutKey, mask or (if (entry.shift) ActionEvent.SHIFT_MASK else 0)
                        )
                    }
                    // 菜单点击本来就在 EDT 上（包 invokeLater 会异步，测试的 doClick 断言就抢跑了）
                    item.addActionListener { entry.onClick() }
                    menu.add(item)
                }
                is MenuEntry.Check -> {
                    val item = JCheckBoxMenuItem(entry.label, entry.checked())
                    item.addActionListener { entry.onToggle(item.isSelected) }
                    menu.add(item)
                }
                is MenuEntry.Radio -> {
                    val group = radioGroup ?: ButtonGroup().also { radioGroup = it }
                    val item = JRadioButtonMenuItem(entry.label, entry.selected())
                    item.addActionListener { entry.onSelect() }
                    group.add(item)
                    menu.add(item)
                }
                is MenuEntry.SubMenu -> {
                    val sub = JMenu(entry.label)
                    addEntries(sub, entry.entries, mask)
                    menu.add(sub)
                }
                MenuEntry.Separator -> menu.addSeparator()
            }
        }
    }

    /** 构建 macOS 的 Swing 菜单栏。加速键按平台自动给（mac = ⌘）。 */
    fun build(state: TunerState): JMenuBar {
        val mask = java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
        val bar = JMenuBar()
        for (top in model(state)) {
            val menu = JMenu(top.label)
            addEntries(menu, top.entries, mask)
            bar.add(menu)
        }
        return bar
    }

    /** 挂到窗口菜单栏（仅 macOS：Win/Linux 的菜单在标题栏里，见 ui/MenuTopBar.kt）。
     *  首帧建好后再挂，否则窗口列表还是空的（调用方在 LaunchedEffect + withFrameNanos 之后调）。 */
    fun install(state: TunerState) {
        if (!Platform.contains(Platform.MacOS)) return
        val bar = build(state)
        EventQueue.invokeLater {
            // 窗口还没建好时列表是空的：这一帧挂不上就算了（状态一变 TunerScreen 会重装）
            Frame.getWindows().filterIsInstance<javax.swing.JFrame>().firstOrNull()?.jMenuBar = bar
        }
    }
}
