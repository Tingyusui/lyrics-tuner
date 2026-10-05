// ============================================
// 【KeyBindings.kt】全局快捷键处理（手稿口径定死的键位表）
// 焦点规则：歌词 textbox 获得焦点时，**一个键都不抢**
//
// 【修饰键按平台分】本文件里凡是要"主修饰键"的地方都走 Shortcuts（见 Shortcuts.kt 的文件头）：
//   macOS = ⌘（Command），Windows/Linux = Ctrl。原来到处写 isCtrlPressed，
//   在 macOS 上等于：⌘+←/→ 不生效（掉进"上一个/下一个字帧"分支），而 Ctrl+←/→ 抢了系统的按词移动。
// ============================================
package tuner.app

// 借键盘事件类：KeyEvent / Key / 输入类型
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

// 借时间单位
import tuner.Constants

// ============================================
// 【handleKeyEvent】处理一个按键事件；返回 true = 已消费（不让文本框再处理）
// 在 TunerScreen 的根 Box 上用 onPreviewKeyEvent 挂进来
// 长按连续：Compose 对按住的键会连续发 KeyEventType.KeyDown（系统重复率），
// 所以长按 = 连续收到 KeyDown = 连续微调（手稿"可长按"）
// ============================================
// ============================================
// 【简谱键位表】数字键 → 简谱音级
// 主键盘 1-7 与小键盘 1-7 都认；0 = 休止符（简谱里的 0）
// ============================================
// 【主修饰键组合白名单】只有方向键这四种组合是"我们的"，其余组合（⌘/Ctrl + A/C/V/X/Z…）都让给文本/系统
private val PRIMARY_HOTKEY_KEYS: Set<Key> = setOf(
    Key.DirectionLeft, Key.DirectionRight,   // ⌘/Ctrl + ←/→ = 选中字帧**逐帧**微调时间位置
    Key.DirectionUp, Key.DirectionDown,      // 钢琴窗换八度（次要键位）
    Key.Z,                                   // ⌘/Ctrl + Z = 撤销上一次删除（误删兜底，见 TunerState.undoLastDelete）
    Key.S,                                   // ⌘/Ctrl + S = 保存工程到当前 .rachel（⇧⌘S = 导出为…）
)

// 【微调步长】见 Constants.NUDGE_FINE_US / NUDGE_COARSE_US
//   用户定：主修饰键+←/→ = 0.5ms（对齐齿音/爆破点这种细活），再加 Shift = 10ms（粗调快走）
//   【为什么不用"1 帧"】1 帧 = 40kHz 下的 0.025ms，小到按一下几乎看不出来 —— 用户反馈"一帧太短了"。
//   0.5ms = 20 帧（40kHz），既能做精细对齐，按下去又能看见变化。

private val DIGIT_TO_JIANPU: Map<Key, Int> = mapOf(
    Key.One to 1, Key.Two to 2, Key.Three to 3, Key.Four to 4,     // 主键盘
    Key.Five to 5, Key.Six to 6, Key.Seven to 7, Key.Zero to 0,
    Key.NumPad1 to 1, Key.NumPad2 to 2, Key.NumPad3 to 3, Key.NumPad4 to 4,   // 小键盘
    Key.NumPad5 to 5, Key.NumPad6 to 6, Key.NumPad7 to 7, Key.NumPad0 to 0,
)

// 【这一步按多少微秒】Shift 按住 = 10ms 粗调，否则 0.5ms 精调
private fun nudgeUs(event: KeyEvent): Long =
    if (event.isShiftPressed) Constants.NUDGE_COARSE_US else Constants.NUDGE_FINE_US

fun handleKeyEvent(state: TunerState, lyricsFocused: Boolean, event: KeyEvent): Boolean {   // 键盘事件总入口；返回 true = 这个键我处理了，false = 让给别人
    // 只处理"按下"事件（KeyUp 忽略，避免重复触发）
    if (event.type != KeyEventType.KeyDown) return false   // 只处理"按下"（忽略抬起，否则会触发两次）

    val key = event.key   // 取出按的是哪个键
    // 【采样率】只有"按毫秒微调/跳转"的键位需要它。
    // ⚠️ 这里以前写的是 `val audio = state.audio ?: return false` —— 没载入音频时
    // 【所有】快捷键一起失效（连删字帧、输简谱都不响应）。现在改成"取不到就用默认 40kHz"，
    // 保证任何一个功能都不依赖"有没有载入音频/有没有在播放"。
    val sampleRate = state.audio?.format?.sampleRate?.toInt() ?: Constants.DEFAULT_SAMPLE_RATE   // 没载入音频就用统一兜底采样率

    // ============================================
    // 【歌词框焦点让位】只要光标在歌词框里，全局快捷键【一个都不抢】
    // 用户报障："textbox 什么全选、复制、粘贴都用不了" —— 根因就在这一行：
    //   以前的写法是"打字时只让位非 Ctrl 键，Ctrl 组合照旧处理"，
    //   于是 Ctrl+A 掉进了下面的"钢琴键位"分支（Key.A），被当成"打一个 C 音"消费掉了，
    //   文本框根本收不到 → 全选/复制/粘贴/撤销全部失效；
    //   而且 Ctrl+←/→ 在文本框里本来是"按词移动光标"，也会被我们抢走。
    // 现在：正在编辑歌词 → 原样交给文本框（我们的快捷键等点回轨道再用）。
    // ============================================
    if (lyricsFocused) return false   // 歌词框正在打字 → 所有键都归它（包括 Ctrl+A/C/V/X/Z）

    // ============================================
    // 【帮助页的键】用户 2026-10-04："给所有的操作逻辑做一个帮助页，当然也放在顶栏。"
    //   · F1：随时开关帮助（三平台通用、不和任何输入法/快捷键冲突）
    //   · Esc：帮助开着时关掉它（"看完就走"的直觉操作）
    // 放在最前面：帮助是"模式"，开着的时候优先响应这两个键。
    // ============================================
    // ============================================
    // 【撤回 / 重做】用户 2026-10-04："做好撤回重做逻辑，要让用户能够用 Z 撤回
    // （mac 是 command，win 是 ctrl，懂我意思）"
    //   ⌘Z / Ctrl+Z      = 撤回
    //   ⇧⌘Z / ⇧Ctrl+Z    = 重做（macOS 的通用约定；Windows 上 Ctrl+Y 也常见，两个都收）
    // 放在最前面：这两个键在任何情况下都该优先响应（除了歌词框正在打字 —— 上面已经让位了）。
    // ============================================
    if (key == Key.Z && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed)) {
        return if (event.isShiftPressed) state.redo() else state.undo()
    }
    if (key == Key.Y && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && !event.isShiftPressed) {
        return state.redo()   // Windows 习惯的 Ctrl+Y
    }
    // 【副歌复制】⇧⌘D / ⇧Ctrl+D：把"选中处到播放条"这一段字帧平移到播放条（创新清单 1.2）
    if (key == Key.D && event.isShiftPressed && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed)) {
        return state.copySegmentToPlayhead()
    }
    if (key == Key.F1) { state.toggleHelp(); return true }
    if (state.showHelp && key == Key.Escape) { state.toggleHelp(); return true }
    // 【谱面检查浮层】Esc 关闭（和帮助页同一个口）；⌘/Ctrl+K = 打开（幂等：菜单加速键
    //   与键盘两路可能同时到，open 不会像 toggle 那样"开了又关"）
    if (state.showChartCheck && key == Key.Escape) { state.toggleChartCheck(); return true }
    if (key == Key.K && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed)) {
        state.openChartCheck()
        return true
    }

    // ============================================
    // 【保险丝】修饰键组合该不该让位 —— 判定收在 Shortcuts.shouldYieldToSystem（纯函数、可单测）：
    //   ① 主修饰键（macOS ⌘ / Win-Linux Ctrl）+ 非白名单键 → 让位（⌘A/C/V/X/Z 是文本与系统的）
    //   ② macOS 上任何 Ctrl 组合 → 整路让位（Control+字母是 macOS 的 Emacs 式光标键）
    // 就算上面那道焦点判断因为某种原因没生效，也绝不能把 ⌘V / Ctrl+V 吃掉
    // —— 用户报的"复制粘贴用不了"就是从这类抢键来的。
    // ============================================
    if (Shortcuts.shouldYieldToSystem(
            key = key,
            meta = event.isMetaPressed,
            ctrl = event.isCtrlPressed,
            hotkeyKeys = PRIMARY_HOTKEY_KEYS,
        )
    ) return false

    return when {   // 按顺序匹配，第一个命中的生效
        // 【空格】播放/暂停（手稿"空格播放"）
        key == Key.Spacebar -> {   // 空格 = 播放/暂停
            state.playPause()
            true   // 已处理
        }
        // ============================================
        // 【←/→】切换到上一个/下一个字帧（环形，不动播放线）
        // 用户要求（2026-09-24 改）："左右键功能改成切换到上一个/下一个字帧，并支持循环
        //   （第一个字帧+左键变成最后一个字帧，最后一个反之亦然）"
        // 原来的"←/→ 微调 10ms"挪到 Ctrl+←/→（见下面），语义更清楚：
        //   裸箭头 = 在字帧之间走；带 Ctrl = 改这个字帧的时间。
        // ============================================
        key == Key.DirectionLeft && !Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) -> {   // ← = 上一个字帧（到头绕到最后一个）
            state.selectRelative(-1)
            true
        }
        key == Key.DirectionRight && !Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) -> {  // → = 下一个字帧（到尾绕回第一个）
            state.selectRelative(1)
            true
        }
        // 【Home/End】快速切到第一个/最后一个字帧（用户要求："还支持在选中某字帧下 home/end
        // 功能键快速切换到第一个/最后一个字帧"）。注意 Home/End 在文本编辑里是"行首/行尾"，
        // 所以歌词框聚焦时会被上面的 lyricsFocused 提前拦掉，不影响打字。
        key == Key.MoveHome -> {   // Home = 第一个字帧
            state.selectFirst()
            true
        }
        key == Key.MoveEnd -> {    // End = 最后一个字帧
            state.selectLast()
            true
        }
        // 【主修饰键+↑/↓】钢琴卷帘八度 ±1（次要键位；主要键位是 PageUp/PageDown，
        // 因为 ↑/↓ 现在归简谱的高低八度点了 —— 用户明确要求）
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.DirectionUp -> {   // ⌘/Ctrl+↑ = 卷帘八度 +1
            state.setOctave(1)
            true
        }
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.DirectionDown -> {   // ⌘/Ctrl+↓ = 卷帘八度 -1
            state.setOctave(-1)
            true
        }
        // 【↑/↓】简谱的高低八度点 ±1（用户明确要求"高低八度点要的，↑/↓直接修改"）
        // 【历史】↑/↓ 以前是"钢琴卷帘换八度"，现在让位给简谱八度点，
        //        卷帘八度挪到 PageUp/PageDown（Ctrl+↑/↓ 也保留，见上面两条）
        key == Key.DirectionUp -> {   // ↑ = 加一个高八度点
            state.changeJianpuOctave(1)
            true
        }
        key == Key.DirectionDown -> {   // ↓ = 加一个低八度点
            state.changeJianpuOctave(-1)
            true
        }
        // 【PageUp/PageDown】钢琴卷帘换八度（原来在 ↑/↓ 上）
        key == Key.PageUp -> {   // PageUp = 卷帘八度 +1
            state.setOctave(1)
            true
        }
        key == Key.PageDown -> {   // PageDown = 卷帘八度 -1
            state.setOctave(-1)
            true
        }
        // 【Tab】切换字帧（快速跳转的键盘版；Shift+Tab 反向）
        key == Key.Tab -> {   // Tab = 切下一个字帧（Shift+Tab 反向）
            state.cycleChar(if (event.isShiftPressed) -1 else 1)
            true
        }
        // 【Delete/Backspace】删除当前选中项
        key == Key.Delete || key == Key.Backspace -> {   // Delete/Backspace = 删除当前选中项
            state.deleteSelected()
            true
        }
        // 【Esc】清空选中
        key == Key.Escape -> {   // Esc = 清空选中
            state.selectChar(null)
            true
        }
        // 【+/-】变调关键帧 ±1 半音
        // 【+/=/-】选中关键帧升/降 1 半音（+ 和 = 是同一个键的两种叫法）
        key == Key.Plus || key == Key.Equals -> {   // + 或 = = 关键帧升 1 半音
            state.changeKeyframe(1)
            true
        }
        key == Key.Minus -> {   // - = 关键帧降 1 半音
            state.changeKeyframe(-1)
            true
        }
        // ============================================
        // 【主修饰键+←/→】微调选中字帧的时间位置
        // 用户要求（第二版，2026-09-24）："一帧太短了，改成 0.5ms，Ctrl+Shift 改成 10ms"
        //   主修饰键+←/→       = 0.5ms（40kHz 下 20 帧）—— 对齐齿音/爆破点的细活
        //   主修饰键+Shift+←/→ = 10ms（400 帧）—— 粗调，长按连发时走得快
        // （macOS 上这个"主修饰键"就是 ⌘ —— 见 Shortcuts.kt）
        // 长按由系统的按键重复连续触发；步长在 Constants 里（换采样率也按毫秒折算）。
        // （原来这里的"播放线 ±1 秒"挪走了：播放线定位交给"点波形/标尺"和滚轮，
        //   方向键这一组统一服务于"选中的字帧"。）
        // ============================================
        key == Key.DirectionLeft && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) -> {    // ⌘/Ctrl+← = 字帧左移 0.5ms（Shift：10ms）
            state.nudgeChar(-Constants.usToFrames(nudgeUs(event), sampleRate))
            true
        }
        key == Key.DirectionRight && Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) -> {   // ⌘/Ctrl+→ = 字帧右移 0.5ms（Shift：10ms）
            state.nudgeChar(Constants.usToFrames(nudgeUs(event), sampleRate))
            true
        }
        // ============================================
        // 【⌘/Ctrl+Z】撤销上一次删除
        // 用户 2026-10-05 报障："我发现缩放这个操作竟然能意外删除字帧" —— 触发条件已在
        // ui/CleanClickGuard.kt 修掉（右键删除要过"干净点击"判定），这条是**兜底**：
        // 删除不可逆太危险，误删了要能一键放回去。
        // 【为什么不跟文本框冲突】歌词框聚焦时上面早就 return false 了（原样交给文本框），
        // 所以打字时的 ⌘Z 仍然是文本框自己的撤销。
        // ============================================
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.Z -> {
            state.undoLastDelete()
            true
        }
        // ============================================
        // 【⌘/Ctrl+S】保存工程（写到当前 .rachel）；⇧⌘S = 导出为…（弹保存对话框）
        // 用户要求（2026-10-05）："所有之后的修改就在该 rachel 文件的基础上" —— 所以
        // 保存是最高频的动作之一，必须给平台惯例键位（macOS 上就是 ⌘S）。
        // 歌词框聚焦时上面早已 return（⌘S 不会跟我们抢）。
        // ============================================
        Shortcuts.isPrimaryKeyEvent(event.isMetaPressed, event.isCtrlPressed) && key == Key.S -> {
            if (event.isShiftPressed) state.exportDialog?.invoke()   // ⇧⌘S = 另存为 / 第一次导出
            else state.saveRachel()                                  // ⌘S = 保存到当前文件
            true
        }
        // 【Shift+0】清空简谱（恢复空容器）
        // ⚠️ 必须排在"数字键 → 简谱"之前：Shift+0 的 key 也是 Key.Zero，
        // 顺序反了就会被下面那条当成"输入休止符 0"，永远清不掉
        key == Key.Zero && event.isShiftPressed -> {
            state.clearJianpu()
            true
        }
        // 【1-7 / 0】给选中的字帧输简谱（0 = 休止符）
        // 放在钢琴键位之前：数字键和 A-K 字母键不冲突，但先匹配更清楚
        DIGIT_TO_JIANPU.containsKey(key) -> {
            state.setJianpu(DIGIT_TO_JIANPU.getValue(key))
            true
        }
        // 【其它键】钢琴窗只负责显示简谱（用户："钢琴窗里的音符块是不能键盘输入的，
        // 只负责显示字帧上的简谱"），所以 A-K 那套 DAW 键位整个删掉了；
        // 没被上面匹配的键一律不消费（让给系统/文本框）
        else -> false
    }
}
