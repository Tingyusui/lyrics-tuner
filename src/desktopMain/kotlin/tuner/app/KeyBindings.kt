// 全局快捷键总入口；歌词框获得焦点时一个键都不抢。
// 凡"主修饰键"一律走 Shortcuts（macOS = ⌘、Win/Linux = Ctrl）：到处写 isCtrlPressed 会让 ⌘+←/→ 掉进别的分支，同时 Ctrl+←/→ 抢了系统的按词移动。
package tuner.app

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

import tuner.Constants

// 挂在 TunerScreen 根 Box 的 onPreviewKeyEvent 上；返回 true = 已消费。长按 = 连续的 KeyDown（系统重复率）→ 连续微调。
// 主修饰键组合白名单：只有这几组是"我们的"，其余组合（⌘/Ctrl + A/C/V/X…）让给文本/系统。
// O/R/K 原来是菜单 accelerator（NativeMenuBar）；Win/Linux 的菜单搬进标题栏后那边没有窗口级加速了，由这里接管。
// PageUp/PageDown 进白名单是为了 Ctrl+PgUp/PgDn 不掉进"让位"分支（菜单 accelerator 时代它能用）。
private val PRIMARY_HOTKEY_KEYS: Set<Key> = setOf(
    Key.DirectionLeft, Key.DirectionRight,
    Key.DirectionUp, Key.DirectionDown,
    Key.Z,
    Key.S,
    Key.O,
    Key.R,
    Key.K,
    Key.PageUp,
    Key.PageDown,
)

// 微调步长（Constants.NUDGE_*）：主修饰键+←/→ = 0.5ms、加 Shift = 10ms；不用"1 帧"（40kHz 下 0.025ms，按一下看不出来，用户反馈"一帧太短了"）。

private val DIGIT_TO_JIANPU: Map<Key, Int> = mapOf(
    Key.One to 1, Key.Two to 2, Key.Three to 3, Key.Four to 4,     // 主键盘
    Key.Five to 5, Key.Six to 6, Key.Seven to 7, Key.Zero to 0,
    Key.NumPad1 to 1, Key.NumPad2 to 2, Key.NumPad3 to 3, Key.NumPad4 to 4,   // 小键盘
    Key.NumPad5 to 5, Key.NumPad6 to 6, Key.NumPad7 to 7, Key.NumPad0 to 0,
)

private fun nudgeUs(event: KeyEvent): Long =
    if (event.isShiftPressed) Constants.NUDGE_COARSE_US else Constants.NUDGE_FINE_US

fun handleKeyEvent(state: TunerState, lyricsFocused: Boolean, event: KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown) return false   // 只处理"按下"（忽略抬起，否则会触发两次）

    val key = event.key   // 取出按的是哪个键
    // ⚠️ 这里以前是 `val audio = state.audio ?: return false` —— 没载入音频时【所有】快捷键一起失效
    // （连删字帧、输简谱都不响应）。取不到就用默认采样率，任何功能都不依赖"有没有载入音频"。
    val sampleRate = state.audio?.format?.sampleRate?.toInt() ?: Constants.DEFAULT_SAMPLE_RATE

    // 歌词框有焦点 → 原样交给文本框。以前只让位"非 Ctrl 键"，于是 Ctrl+A 掉进下面的钢琴键位分支
    // 被当成"打一个 C 音"消费掉，文本框收不到 → 全选/复制/粘贴/撤销全失效。
    if (lyricsFocused) return false

    if (key == Key.Z && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed)) {
        return if (event.isShiftPressed) state.redo() else state.undo()
    }
    if (key == Key.Y && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && !event.isShiftPressed) {
        return state.redo()   // Windows 习惯的 Ctrl+Y
    }
    // ⇧⌘D = 副歌复制（把选中段平移到播放条）
    if (key == Key.D && event.isShiftPressed && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed)) {
        return state.copySegmentToPlayhead()
    }
    if (key == Key.F1) { state.toggleHelp(); return true }
    if (state.showHelp && key == Key.Escape) { state.toggleHelp(); return true }
    if (state.showChartIssues && key == Key.Escape) { state.closeChartIssues(); return true }

// 保险丝：让位判定收在 Shortcuts.shouldYieldToSystem（纯函数、可单测）—— 就算上面那道焦点判断失效，也绝不能把 ⌘V / Ctrl+V 吃掉（用户报的"复制粘贴用不了"）。
    if (Shortcuts.shouldYieldToSystem(
            key = key,
            meta = event.isMetaPressed,
            ctrl = event.isCtrlPressed,
            hotkeyKeys = PRIMARY_HOTKEY_KEYS,
        )
    ) return false

    return when {   // 按顺序匹配，第一个命中的生效
        key == Key.Spacebar -> {   // 空格 = 播放/暂停
            state.playPause()
            true   // 已处理
        }
        // 裸 ←/→ = 在字帧之间走（环形）；带主修饰键才是改时间（见下）
        key == Key.DirectionLeft && !Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) -> {
            state.selectRelative(-1)
            true
        }
        key == Key.DirectionRight && !Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) -> {
            state.selectRelative(1)
            true
        }
        // Home/End = 第一个/最后一个字帧（歌词框聚焦时上面已提前拦掉，不影响文本的行首/行尾）
        key == Key.MoveHome -> {
            state.selectFirst()
            true
        }
        key == Key.MoveEnd -> {
            state.selectLast()
            true
        }
        // 主修饰键+↑/↓ = 卷帘八度 ±1（次要键位；主要键位是 PageUp/PageDown，因为 ↑/↓ 归了简谱八度点）
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.DirectionUp -> {
            state.setOctave(1)
            true
        }
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.DirectionDown -> {
            state.setOctave(-1)
            true
        }
        // ↑/↓ = 简谱高低八度点 ±1（用户明确要求）；原来占这两个键的卷帘八度挪到了 PageUp/PageDown
        key == Key.DirectionUp -> {
            state.changeJianpuOctave(1)
            true
        }
        key == Key.DirectionDown -> {
            state.changeJianpuOctave(-1)
            true
        }
        key == Key.PageUp -> {
            state.setOctave(1)
            true
        }
        key == Key.PageDown -> {
            state.setOctave(-1)
            true
        }
        key == Key.Tab -> {
            state.cycleChar(if (event.isShiftPressed) -1 else 1)
            true
        }
        key == Key.Delete || key == Key.Backspace -> {
            state.deleteSelected()
            true
        }
        key == Key.Escape -> {
            state.selectChar(null)
            true
        }
        key == Key.Plus || key == Key.Equals -> {
            state.changeKeyframe(1)
            true
        }
        key == Key.Minus -> {
            state.changeKeyframe(-1)
            true
        }
        // 主修饰键+←/→ 微调选中字帧的时间（步长见上）；原来这里的"播放线 ±1 秒"已挪走，方向键这一组统一服务于选中的字帧。
        key == Key.DirectionLeft && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) -> {
            state.nudgeChar(-Constants.usToFrames(nudgeUs(event), sampleRate))
            true
        }
        key == Key.DirectionRight && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) -> {
            state.nudgeChar(Constants.usToFrames(nudgeUs(event), sampleRate))
            true
        }
        // ⌘/Ctrl+S = 保存到当前 .rachel（用户要求"之后的修改都在该 rachel 文件的基础上"）；⇧⌘S = 导出为…
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.S -> {
            if (event.isShiftPressed) state.exportDialog?.invoke()
            else state.saveRachel()
            true
        }
        // ⌘/Ctrl+O/R/K：原菜单 accelerator，Win/Linux 菜单搬进标题栏后由这里接管（见上方白名单注释）
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.O -> {
            state.openAudioDialog?.invoke()
            true
        }
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.R -> {
            state.suggestRepeat()
            true
        }
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.K -> {
            state.checkChart()
            true
        }
        // Shift+0 = 清空简谱。⚠️ 必须排在"数字键 → 简谱"之前：Shift+0 的 key 也是 Key.Zero，
        // 顺序反了就被下面那条当成"输入休止符 0"，永远清不掉。
        key == Key.Zero && event.isShiftPressed -> {
            state.clearJianpu()
            true
        }
        DIGIT_TO_JIANPU.containsKey(key) -> {
            state.setJianpu(DIGIT_TO_JIANPU.getValue(key))
            true
        }
        // 钢琴窗不能键盘输入（只显示简谱）→ A-K 那套 DAW 键位已删；没被上面匹配的键一律不消费
        else -> false
    }
}
