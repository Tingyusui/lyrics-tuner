// 顶部菜单栏：所有"不需要即时点击"的功能都在这里（用户 2026-10-05："臃肿的按钮全部收到顶部菜单栏"）。
// 挂在窗口内的 JMenuBar 上（三个平台一致）；菜单动作走 TunerState 上登记的回调与命令，
// 所以菜单/键盘/界面三处共用同一套实现，谁都不用重复"弹对话框 + 选文件"。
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
import tuner.model.KEY_MAX
import tuner.model.KEY_NAMES
import tuner.model.KEY_NAMES_FLAT

object NativeMenuBar {

    /** 构建菜单栏。加速键按平台自动给（mac = ⌘，其他 = Ctrl）。 */
    fun build(state: TunerState): JMenuBar {
        val mask = java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx

        fun item(menu: JMenu, label: String, key: Int? = null, shift: Boolean = false, action: () -> Unit) {
            val entry = JMenuItem(label)
            if (key != null) {
                entry.accelerator = KeyStroke.getKeyStroke(key, mask or (if (shift) ActionEvent.SHIFT_MASK else 0))
            }
            // 菜单点击本来就在 EDT 上（包 invokeLater 会异步，测试的 doClick 断言就抢跑了）
            entry.addActionListener { action() }
            menu.add(entry)
        }

        fun check(menu: JMenu, label: String, checked: Boolean, action: (Boolean) -> Unit) {
            val entry = JCheckBoxMenuItem(label, checked)
            entry.addActionListener { action(entry.isSelected) }
            menu.add(entry)
        }

        fun radio(menu: JMenu, group: ButtonGroup, label: String, selected: Boolean, action: () -> Unit) {
            val entry = JRadioButtonMenuItem(label, selected)
            entry.addActionListener { action() }
            group.add(entry)
            menu.add(entry)
        }

        val bar = JMenuBar()

        // ── 文件 ──
        val file = JMenu("文件")
        item(file, "打开音频…", KeyEvent.VK_O) { state.openAudioDialog?.invoke() }
        item(file, "打开 .rachel 工程…") { state.openRachelDialog?.invoke() }
        item(file, "加载 MOD 文件夹…") { state.openModDialog?.invoke() }
        item(file, "导入歌词 / 谱面…") { state.importLyricsDialog?.invoke() }
        file.addSeparator()
        item(file, "保存", KeyEvent.VK_S) { state.saveRachel() }
        item(file, "导出为 .rachel…", KeyEvent.VK_S, shift = true) { state.exportDialog?.invoke() }
        item(file, "导出 WAV…") { state.exportWavDialog?.invoke() }
        bar.add(file)

        // ── 编辑 ──
        val edit = JMenu("编辑")
        item(edit, "撤回", KeyEvent.VK_Z) { state.undo() }
        item(edit, "重做", KeyEvent.VK_Z, shift = true) { state.redo() }
        edit.addSeparator()
        item(edit, "复制这段到播放条（副歌复制）", KeyEvent.VK_D, shift = true) { state.copySegmentToPlayhead() }
        bar.add(edit)

        // ── 播放 ──
        val play = JMenu("播放")
        item(play, "播放 / 暂停（空格）") { state.playPause() }
        play.addSeparator()
        val speedGroup = ButtonGroup()
        for (s in listOf(0.5f, 0.75f, 1.0f)) {
            radio(play, speedGroup, "倍速 ${s}x", state.speed == s) { state.setSpeed(s) }
        }
        bar.add(play)

        // ── 调性 ──
        val key = JMenu("调性")
        val keyGroup = ButtonGroup()
        for (k in 0..KEY_MAX) {
            val sharp = KEY_NAMES[k]
            val flat = KEY_NAMES_FLAT[k]
            radio(key, keyGroup, if (sharp == flat) sharp else "$sharp/$flat", state.project.key == k) { state.setKey(k) }
        }
        key.addSeparator()
        item(key, "自动测调性") { state.autoDetectKey() }
        bar.add(key)

        // ── 打轴 ──
        val tune = JMenu("打轴")
        item(tune, "捕捉字头（按起音铺初稿 / 已有字帧则吸附对齐）") { state.autoCaptureCharStarts() }
        item(tune, "自动填谱（按旋律谱图填简谱）") { state.autoFillPitchFromSpectrogram() }
        item(tune, "结尾吸附（音符结尾 = 下一个音符起点）") { state.autoSnapNoteEnds() }
        tune.addSeparator()
        item(tune, "整体八度 +1") { state.transposeAllOctaves(1) }
        item(tune, "整体八度 −1") { state.transposeAllOctaves(-1) }
        tune.addSeparator()
        item(tune, "找重复段（自动检测）", KeyEvent.VK_R) { state.suggestRepeat() }
        item(tune, "谱面检查（可玩性）", KeyEvent.VK_K) { state.checkChart() }
        bar.add(tune)

        // ── 视图 ──
        val view = JMenu("视图")
        check(view, "旋律谱图", state.showSpectrogram) { state.toggleSpectrogram() }
        val track = JMenu("音轨")
        val trackGroup = ButtonGroup()
        val trackLabels = mapOf("mix" to "原曲", "vocal" to "纯人声（原曲 − 伴奏）", "accomp" to "纯伴奏")
        for ((mode, label) in trackLabels) {
            radio(track, trackGroup, label, state.audioMode == mode) { state.setAudioMode(mode) }
        }
        view.add(track)
        view.addSeparator()
        item(view, "钢琴窗八度 +1", KeyEvent.VK_PAGE_UP) { state.setOctave(1) }
        item(view, "钢琴窗八度 −1", KeyEvent.VK_PAGE_DOWN) { state.setOctave(-1) }
        item(view, "重渲钢琴轨（把钢琴混进播放流）") { state.renderPianoTrackNow() }
        view.addSeparator()
        check(view, "自动保存（最后一次编辑 2 秒后保存）", state.autoSave) { state.setAutoSave(it) }
        bar.add(view)

        // ── 帮助 ──
        val help = JMenu("帮助")
        item(help, "使用帮助", KeyEvent.VK_F1) { state.toggleHelp() }
        bar.add(help)

        return bar
    }

    /** 装到窗口内的顶部菜单栏（Compose 的窗口就是 JFrame；首帧建好后再挂，否则窗口列表还是空的） */
    fun install(state: TunerState) {
        val bar = build(state)
        EventQueue.invokeLater {
            // 窗口还没建好时列表是空的：这一帧挂不上就算了（不影响使用）
            Frame.getWindows().filterIsInstance<javax.swing.JFrame>().firstOrNull()?.jMenuBar = bar
        }
    }
}
