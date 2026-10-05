// ============================================
// 【TransportBar.kt】传输条：⏮ ▶/⏸ ⏭ | 0.5x 0.75x 1.0x | 时间 | 操作提示
// （手稿：空格播放 · 快速跳到上/下一个字帧 · 0.5x）
// ============================================
package tuner.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import love.yinlin.compose.ui.input.Slider   // Rachel 的滑块（纯 Compose 画，三平台一致）
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.width   // 滑块宽度
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
// 字号统一走 Font 表（见 Typography.kt），这里不再直接用 .sp
import love.yinlin.compose.ui.text.Text
import tuner.Constants
import tuner.audio.Spectrogram
import tuner.app.Shortcuts
import tuner.app.TunerState
import tuner.model.formatTime

// ============================================
// 【TransportBar】传输条（一行）
// state = 全局状态（读写 isPlaying/speed/position）
// ============================================
@Composable
fun TransportBar(state: TunerState, modifier: Modifier = Modifier) {   // 传输条：⏮ ▶/⏸ ⏭ | 倍速 | 时间 | 提示
    val audio = state.audio   // 音频（总帧数/采样率）
    val sr = (audio?.format?.sampleRate ?: Constants.DEFAULT_SAMPLE_RATE.toFloat()).toInt()   // Float → Int（formatTime 用 Int）

    Row(   // 一行横排
        modifier = modifier
            .fillMaxWidth()
            .height(Font.scaled(40))           // 传输条固定高（40dp × 缩放系数；原 44 → 紧凑）
            // 【红框 = 玻璃板】用户 2026-10-05："红框部分应该加强液态玻璃设计"。
            // ★ 这里曾经直接画 Palette.laneBg —— 轨道区改成"不透明"之后，这条传输条
            //   也就跟着变不透明了（实测：玻璃审计里"红框·顶栏/传输条"是 **0%**，被抓出来）。
            //   所以红框的每一块都要显式走 chrome()，不能借用轨道那个底。
            .background(MacMaterials.chrome(Palette.laneBg))
            .padding(horizontal = 10.dp),      // 左右各留 10dp
        horizontalArrangement = Arrangement.spacedBy(8.dp),   // 子元素间距 8dp
        verticalAlignment = Alignment.CenterVertically        // 垂直居中
    ) {
        // 【⏮ 上一字帧】选中并跳到上一个（手稿"快速跳到上/下一个字帧"）
        TransportChip(onClick = { state.cycleChar(-1) }) {   // ⏮ 上一个字帧
            TransportIcon("prev", Modifier.size(Font.scaled(16)))   // 画图标
        }

        // 【▶/⏸ 播放/暂停】（手稿"空格播放"）
        TransportChip(onClick = { state.playPause() }, accent = true) {   // ▶/⏸ 播放暂停（accent = 橙色高亮）
            TransportIcon(if (state.isPlaying) "pause" else "play", Modifier.size(Font.scaled(16)))   // 在播就画暂停，否则画播放
        }

        // 【⏭ 下一字帧】
        TransportChip(onClick = { state.cycleChar(1) }) {   // ⏭ 下一个字帧
            TransportIcon("next", Modifier.size(Font.scaled(16)))   // 画图标
        }

        // 【倍速按钮组】0.5x / 0.75x / 1.0x（手稿"设置倍速"）
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {   // 倍速按钮组
            // 三个倍速 chip：当前倍速的那个高亮（selected）
            for (s in listOf(0.5f, 0.75f, 1.0f)) {   // 三个档位
                ToolChip(   // 一个小方块按钮
                    text = "${s}x",
                    selected = state.speed == s,       // 和当前倍速一致才亮
                    onClick = { state.setSpeed(s) }
                )
            }
        }

        // 【时间显示】当前 / 总长（m:ss.mmm）
        Text(   // 时间显示：当前位置 / 总长
            // 【★ 必须等宽】用户报障（2026-10-04）："时间的字体竟然不是等宽的，后面连着的所有文字
            // 都在前后抖动，很鬼畜。" —— 时间每帧都在变，比例字体下"1"比"8"窄，整行宽度就跟着变，
            // 右边的提示文字被推来推去。等宽字体让每个数字同宽 → 整行宽度恒定 → 不抖。
            text = "${formatTime(state.position, sr)} / ${formatTime(audio?.frames ?: 0L, sr)}",
            color = Palette.iconFg,
            fontSize = Font.body,
            fontFamily = Font.mono
        )

        // ============================================
        // 【操作提示搬走了】用户 2026-10-04："给所有的操作逻辑做一个帮助页，当然也放在顶栏。
        // 那一堆文字就可以去掉了。" —— 这里原来常驻一长串快捷键说明（占了大半行、窗口窄了还被截断），
        // 现在全部进帮助页（ui/HelpPage.kt，F1 / 顶栏「帮助」/ 下面这个「?」按钮三个入口）。
        // 界面因此清爽了一整行 —— 这正是用户要的"减少界面文字负担"。
        // ============================================
        Box(Modifier.weight(1f))       // 占满中间空隙，把「?」推到右边
        HelpButton(onClick = { state.toggleHelp() })   // 帮助入口（圆形 ?）
    }
}

// ============================================
// 【HelpButton】传输条右端的「?」—— 帮助页的第三个入口（顶栏菜单 / F1 / 这个按钮）
// 用「?」而不是"帮助"两个字：界面清爽，含义也通用（用户要求"减少界面文字负担"）。
// ============================================
@Composable
private fun HelpButton(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(Font.scaled(22))
            .clip(RoundedCornerShape(11.dp))                       // 圆形（和方形的 M/S 区分开）
            .background(Palette.laneBg)
            .border(1.dp, Palette.laneBorder, RoundedCornerShape(11.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text("?", color = Palette.iconFg.copy(alpha = 0.85f), fontSize = Font.small)
    }
}

// ============================================
// 【调名标签】一个音有【两个名字】（等音异名）：C# = Db、F# = Gb、A# = Bb …
// 用户原话里两个名字都提到了（"比如 C#调，Gb调"）—— 所以黑键干脆把两个名字都印在 chip 上
// （"C#/Db"），用户按哪个名字记都能一眼找到。白键两个名字相同，只印一个。
// 【为什么只留这一处】标签的拼法只在这一个函数里决定，
// chip 上的字和右边"当前 = X 调"的回显必然一致（不会一个写 C# 一个写 Db）。
// ============================================
private fun keyChipLabel(k: Int): String {                       // 调名标签（黑键双名）
    val sharp = tuner.model.KEY_NAMES[k]                         // 升号写法（C#）
    val flat = tuner.model.KEY_NAMES_FLAT[k]                     // 降号写法（Db）
    return if (sharp == flat) sharp else "$sharp/$flat"           // 白键同名 → 只印一个；黑键 → 印两个
}

// ============================================
// 【KeySignatureStrip】定调性：给整首歌选一个调（简谱 1 = 主音上的 do）
//
// 【用户要求】"我应该能给整首歌曲定调性，比如 C#调、Gb调、A调，默认 C调"
//
// 【为什么要"定调"这件事】本工程用【简谱（首调）】记谱：字帧里填的 1-7 是"唱名"，
// 不是绝对音高。唱名要变成真实的音高（MIDI 音高 → 钢琴窗上的位置 → 发声频率），
// 必须知道"1 到底等于哪个音" —— 这就是调性（主音）。
//   C 调：1 = C4；F 调：1 = F4；A 调：1 = A4（同一个"1"，F 调比 C 调高 5 个半音）
// 所以改调性 = 全曲所有字帧的简谱【同时】移调，钢琴窗上的块会整体上下走 ——
// 这是"换调性"应有的行为（简谱是相对的，调性决定绝对位置）。默认 C 调。
//
// 【语汇说明】"C#调"和"Db调"是同一个调（12 个半音只有 12 个调，名字有两套写法）。
// 所以 chip 上黑键写成 "C#/Db" —— 用户不管按哪套名字记，都能一眼找到那个键。
//
// 【为什么用 12 个平铺的 chip，而不是下拉菜单】
//   · 三平台一致：下拉/弹窗在 Linux 上的弹出定位偶有问题，平铺没有"弹出"这回事
//   · 打轴时换调是高频操作（对谱子试唱），一眼能看到、一下能点到，比两层菜单快
//   · 12 个调只占一行（约 600dp），窗口够宽，不需要藏起来
// ============================================
@Composable
fun KeySignatureStrip(state: TunerState, modifier: Modifier = Modifier) {   // 定调性：12 个调各一个 chip
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,        // 垂直居中
        horizontalArrangement = Arrangement.spacedBy(4.dp)     // chip 间距 4dp
    ) {
        // 【标签】告诉用户这一串是什么（"调"字，一眼看出这是调性选择）
        Text("调", color = Palette.iconFg, fontSize = Font.body)
        // 【12 个调】按"半音数 0~11"的顺序排：C C#/Db D D#/Eb E F F#/Gb G G#/Ab A A#/Bb B
        for (k in 0..tuner.model.KEY_MAX) {   // KEY_MAX = 11（12 个半音）
            ToolChip(
                text = keyChipLabel(k),                          // 调名（黑键 "C#/Db"）
                selected = state.project.key == k,                // 当前调 → 橙色高亮
                onClick = { state.setKey(k) }                     // 点它 = 定这个调
            )
        }
        // 【"= X 调"回显删掉了】用户 2026-10-04："选择调性……那一行那么多按钮是不是很臃肿？
        // 让界面清爽一点。" —— 12 个 chip 里**亮着的那个**就是当前调（橙色高亮），
        // 再在旁边写一遍"= C#/Db 调"是重复信息，白占一行宽度。删掉后这行短了约 90dp。
    }
}

// ============================================
// 【ToolStrip】工具行：钢琴轨/导出/人声/谱图/阈值/自动功能（第二行，修"装不下"）
//
// 【为什么从 KeySignatureStrip 里拆出来】用户报"默认窗口再大一点，都要装不下了"：
// 调性 12 个 chip + 钢琴轨 + 导出 + 人声 + 谱图 + 捕捉×4 + 阈值滑块全挤一行，
// 窗口 1600 宽时 Row 会把超出的子元素【悄悄裁掉】（用户看不到按钮 = 功能"消失"）。
// 拆成独立一行 + 窗口加大到 1920×1080，两步一起解决。
// ============================================
@Composable
fun ToolStrip(state: TunerState, modifier: Modifier = Modifier) {
    // ============================================
    // 【FlowRow 自动换行（用户："界面布局要紧凑，不是全屏的界面不拥挤"）】
    // 单行 Row 装不下时【悄悄裁掉】右边的按钮（功能"消失"）；FlowRow 装不下时
    // 自动换到下一行 —— 窗口宽就一行、窄就两行，按钮永远全看得见。
    // ============================================
    androidx.compose.foundation.layout.FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // ============================================
        // 【整体八度偏移】用户需求（2026-09-25）："加个整体八度偏移"
        // 一键把所有已填简谱的字帧的八度点一起 +1/-1（谱面自动填的八度整体错一档时用）。
        // 与"调性"互补：调错了用调性（12 个 chip），整体高/低了一个八度用这两个。
        // ============================================
        Text("八度", color = Palette.iconFg, fontSize = Font.body)
        ToolChip(
            text = "−1",
            onClick = { state.transposeAllOctaves(-1) },
        )
        ToolChip(
            text = "+1",
            onClick = { state.transposeAllOctaves(1) },
        )

        // ============================================
        // 【钢琴轨状态 + 一键渲染】用户要求："能不能做到特别低的延时…或者做成一键渲染"
        //
        // 这里给出两件事：
        //   · 一个状态灯：钢琴轨有没有"烘焙"好（烘好 = 钢琴已经混进伴奏同一条音频流，
        //     播放线扫到音符就是那个采样，零误差）
        //   · 一个按钮：手动重渲一次（平时编辑完会自动重渲，这里给个"我现在就要"的入口）
        //     再点一次可以导出 WAV（钢琴已经烘进去的成品）
        // ============================================
        Box(Modifier.width(Font.scaled(10)))   // 和左边的调性 chip 隔开
        ToolChip(   // 状态灯（点它 = 立即重新渲染钢琴轨）
            text = when (state.pianoState) {
                TunerState.PianoState.READY -> "钢琴轨 ✓"
                TunerState.PianoState.RENDERING -> "钢琴轨…"
                TunerState.PianoState.UNSUPPORTED -> "钢琴轨 实时"
                else -> "钢琴轨 未渲染"
            },
            selected = state.pianoState == TunerState.PianoState.READY,   // 就绪 = 高亮
            onClick = { state.renderPianoTrackNow() },
        )
        ToolChip(   // 一键渲染：导出"伴奏 + 钢琴"混好的 WAV
            text = "导出WAV",
            onClick = { state.exportMixToWav() },
        )
        // ============================================
        // 【纯人声切换】用户需求（2026-09-25）："用原曲和伴奏做纯人声试试，这样听得清楚，
        //   mel 谱图也干净，不用特别卡阈值了。"
        // chip 三态：原曲 → 纯人声 → 纯伴奏。点一下循环切换：
        //   · 纯人声 = 原曲 − 伴奏（同源混音相减，伴奏消掉）—— 试听听得清人声，
        //     谱图也跟着用纯人声重算（伴奏的鼓点/和声全消掉，阈值不用卡 80%）
        //   · MOD 加载时两条轨都留着才能算；手动打开的音频没有伴奏（点了给中文说明）
        // ============================================
        if (state.audio != null) {
            ToolChip(
                text = when (state.audioMode) {
                    "vocal" -> "人声 ✓"
                    "accomp" -> "伴奏"
                    else -> "原曲"
                },
                selected = state.audioMode != "mix",   // 切到人声/伴奏时高亮
                onClick = {
                    state.setAudioMode(
                        when (state.audioMode) {
                            "mix" -> "vocal"
                            "vocal" -> "accomp"
                            else -> "mix"
                        }
                    )
                },
            )
        }
        // ============================================
        // 【旋律谱图开关】钢琴窗底下那张"音频旋律热力图"（mel 谱图）的显隐。
        // 什么场景要关掉：谱图是给"没听过/不确定音高"时当参照用的；
        // 谱子已经填好、只想看干净的音符块时，关掉它画面更清爽。
        // 状态灯三种：… = 正在分析（后台 FFT）；谱图 = 可用可切；太短 = 音频太短做不了。
        // ============================================
        // 【数据源标记】用户问"mel 谱图真的是纯人声做的吗？" —— chip 上写明当前谱图
        // 用哪条轨算的（audioMode = vocal 时显示"人声谱"）：切换 chip（原曲/人声/伴奏）
        // 时谱图会跟着用那条轨重算，看这个标记就知道现在看的是谁的谱。
        ToolChip(
            text = when {
                state.spectrogramLoading -> "谱图…"
                state.spectrogram == null -> "谱图 无"
                !state.showSpectrogram -> "谱图 关"
                state.audioMode == "vocal" -> "人声谱 ✓"
                state.audioMode == "accomp" -> "伴奏谱"
                else -> "谱图 ✓"
            },
            selected = state.showSpectrogram && state.spectrogram != null,   // 正在显示才高亮
            onClick = { state.toggleSpectrogram() },
        )

        // ============================================
        // 【自动打轴 / 自动填谱】用户需求（2026-09-24）：
        //   "尝试开发歌曲中每个字头的自动捕捉……"、"根据 mel 谱图自动调整音高并自动为一字多音创建多字帧"
        // 两个按钮都只在有音频时才有意义（谱图是它们的数据源）：
        //   · 捕捉字头：没打过轴 → 按起音铺初稿；已有字帧 → 吸附对齐（把偏了的拉回起音）
        //   · 自动填谱：按谱图给每个字填简谱/八度点；一个字唱多个音时自动拆帧并给歌词补 '-'
        // 两者都是"给初稿"，状态栏会写明请核对。
        // ============================================
        if (state.audio != null) {
            ToolChip(
                text = "捕捉字头",
                onClick = { state.autoCaptureCharStarts() },
            )
            ToolChip(
                text = "自动填谱",
                onClick = { state.autoFillPitchFromSpectrogram() },
            )
            // 【音符结尾自动刷新】用户需求（2026-09-25）："音符结尾控制也做成自动刷新的"：
            // 非最后一个音符 → 结尾 = 下一个音符的起点；mel 主频提前断了的按断点提前结束。
            // （一次全曲扫描每列主频 + 线性查表，几十毫秒，不卡界面）
            ToolChip(
                text = "结尾吸附",
                onClick = { state.autoSnapNoteEnds() },
            )
            ToolChip(   // 自动分析调性（Krumhansl 音级轮廓相关；用当前谱图阈值当门限）
                text = "测调性",
                onClick = { state.autoDetectKey() },
            )
        }

        // ============================================
        // 【谱图显示阈值滑块】用户要求："阈值设高一点，或者创建一个能调阈值的滑块" —— 给了滑块。
        //   往右拖 = 阈值更高 = 只显示更响的格子（画面更干净）；往左拖 = 显示更多弱音细节。
        // 【为什么能实时拖】阈值只决定"位图里画哪些格子"，改它只需重建位图（几十毫秒，后台线程），
        //   不用重算 FFT —— 这一点是把它做成滑块的前提（见 TunerState.setSpectrogramThreshold）。
        // 【为什么没有谱图时不显示】谱图还没算好（或音频太短做不了）时，拖它没有任何可看的效果，
        //   不如藏起来，免得用户以为坏了。
        // ============================================
        if (state.spectrogram != null && state.showSpectrogram) {
            // 【滑块行程映射到 70%~90%】用户实测："每次我都要调到最高 80%"，于是把可用区间整体上移，
            // 滑块 0~1 对应阈值的 [MIN, MAX] —— 全行程都在有效范围里，不像以前一半行程是空档。
            // （不用 Compose Slider 的 valueRange 参数：Rachel 的 Slider 是自绘封装，不一定透传它，
            //   用"归一化 + 映射"这个写法不依赖任何额外参数。）
            val thrSpan = Spectrogram.MAX_DISPLAY_THRESHOLD - Spectrogram.MIN_DISPLAY_THRESHOLD
            Slider(
                value = (state.spectrogramThreshold - Spectrogram.MIN_DISPLAY_THRESHOLD) / thrSpan,
                onValueChange = { t ->
                    state.setSpectrogramThreshold(Spectrogram.MIN_DISPLAY_THRESHOLD + t * thrSpan)
                },
                onValueChangeFinished = { },
                modifier = Modifier.width(Font.scaled(64)),
                trackColor = Palette.laneBorder,
                activeColor = Palette.note,          // 绿色：和钢琴窗里的音符块同一色系
                thumbColor = Palette.iconFg,
            )
            Text(   // 当前阈值百分比（越大 = 只留越响的部分）
                text = "阈${(state.spectrogramThreshold * 100).toInt()}%",
                color = Palette.iconFg.copy(alpha = 0.7f),
                fontSize = Font.tiny
            )
        }
    }
}
// ============================================
// 【TransportChip】传输条圆形小按钮（图标用 Canvas 画的 TransportIcon）
// （第二行拆分时被误删过一次：这两个定义是 TransportBar/混音条的私有零件，
//   删了之后 TransportBar 里所有 TransportChip 调用全部解析不到 —— 已恢复）
// ============================================
@Composable
private fun TransportChip(   // 传输条的圆形小按钮
    onClick: () -> Unit,
    accent: Boolean = false,          // accent = 播放键（橙色高亮）
    content: @Composable () -> Unit,
) {
    Box(   // 固定 32dp 方块
        modifier = Modifier
            .size(Font.scaled(32))                              // 固定方块（32dp × 缩放系数）
            .background(
                if (accent) Palette.playhead.copy(alpha = 0.3f) else Palette.laneBg,
                androidx.compose.foundation.shape.RoundedCornerShape(8.dp)
            )
            .clickable(onClick = onClick),                      // 可点
        contentAlignment = Alignment.Center
    ) {
        content()   // 里面放图标
    }
}

// ============================================
// 【MixerStrip】混音条：钢琴（MIDI）与 伴奏/字帧 各一条音量滑块 + 各一个静音键
//
// 【为什么琴声/伴奏要分开】打轴时你经常想"只听伴奏对时间"或"只听琴声核对音高"，
// 两条线各管各的，静音也是分开的（用户明确要求"还能分开控制静音"）。
// 【跨平台】音量不走系统混音器的 MASTER_GAIN（Windows/macOS/Linux 支持参差不齐）：
//   钢琴走 NoteSynth 的 MIDI 标准控制器、伴奏走"缩放采样值"（见 TunerState 注释）。
// （第二行拆分时被误删过一次，已按原行为恢复：两条线各一条滑块 + 一个静音键）
// ============================================
@Composable
fun MixerStrip(state: TunerState, modifier: Modifier = Modifier) {   // 混音条：两条线各一条滑块 + M/S
    // ============================================
    // 【用户报障（2026-10-04）】"UI 出现元素重叠，如响度滑条和是否静音。对了，改成 M S 表示
    // Mute 和 Solo 吧，这个逻辑你要会写。"
    //   · 重叠的根因：原来是 [滑块 56dp][静音 两字 chip] —— 中文两字 chip 很宽，
    //     两条线加起来把这一行挤爆，滑块和 chip 视觉上就压到一起了；
    //   · 改法：**紧凑方形 M / S 按钮**（单个字母、固定 22dp）—— 一个字母比"静音"两个字窄得多，
    //     两条线各两个按钮也比原来各一个两字 chip 更省地方，且是 DAW 的通用写法（一眼懂）。
    //   · 逻辑在 app/Mixer.kt（纯函数）：Mute 优先于 Solo；Solo 非独占。
    // ============================================
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        // 【钢琴（MIDI）线】滑块 + M + S
        Text("🎹", color = Palette.iconFg, fontSize = Font.body)
        Slider(
            value = state.pianoVolume,
            onValueChange = { state.setPianoVolume(it) },
            onValueChangeFinished = { },
            modifier = Modifier.width(Font.scaled(48)),
            trackColor = Palette.laneBorder,
            activeColor = Palette.note,
            thumbColor = Palette.iconFg,
        )
        MixButton(
            letter = "M",
            active = state.pianoMuted,                          // M 按下 = 这条线静音
            activeColor = Palette.charSelected,                // M 用琥珀色（DAW 惯例）
            onClick = { state.setPianoMuted(!state.pianoMuted) },
        )
        MixButton(
            letter = "S",
            active = state.pianoSolo,                           // S 按下 = solo（其它线静音）
            activeColor = Palette.charFlag,                    // S 用亮黄（和 M 区分开）
            onClick = { state.setPianoSolo(!state.pianoSolo) },
        )

        Box(Modifier.width(Font.scaled(10)))   // 两条线之间隔开（比按钮间距大，分组清楚）

        // 【伴奏/字帧线】滑块 + M + S
        Text("🔊", color = Palette.iconFg, fontSize = Font.body)
        Slider(
            value = state.audioVolume,
            onValueChange = { state.setAudioVolume(it) },
            onValueChangeFinished = { },
            modifier = Modifier.width(Font.scaled(48)),
            trackColor = Palette.laneBorder,
            activeColor = Palette.playhead,
            thumbColor = Palette.iconFg,
        )
        MixButton(
            letter = "M",
            active = state.audioMuted,
            activeColor = Palette.charSelected,
            onClick = { state.setAudioMuted(!state.audioMuted) },
        )
        MixButton(
            letter = "S",
            active = state.audioSolo,
            activeColor = Palette.charFlag,
            onClick = { state.setAudioSolo(!state.audioSolo) },
        )

        // 【Solo 模式提示】任一条线 solo 时给一个明确的状态字 —— 否则用户会以为"另一条轨坏了"
        // （这是专业软件都有的反馈：Solo 是个"全局模式"，必须看得见）
        if (state.soloActive) {
            Text("SOLO", color = Palette.charFlag, fontSize = Font.tiny)
        }
    }
}

// ============================================
// 【MixButton】混音条上的 M / S 小按钮（固定 22dp 见方，一个字母）
// 【为什么不用通用 ToolChip】ToolChip 有 10dp 横向内边距（为中文两字设计的），
// 拿来做单字母按钮会虚胖、又把这一行挤满 —— 这正是用户报的"元素重叠"的成因。
// ============================================
@Composable
private fun MixButton(
    letter: String,
    active: Boolean,
    activeColor: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(Font.scaled(22))                                          // 见方，够点又不占地
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(5.dp))
            .background(if (active) activeColor.copy(alpha = 0.30f) else Palette.laneBg)
            .border(
                width = androidx.compose.ui.unit.Dp(1f),
                color = if (active) activeColor else Palette.laneBorder,
                shape = androidx.compose.foundation.shape.RoundedCornerShape(5.dp),
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = letter,
            color = if (active) activeColor else Palette.iconFg.copy(alpha = 0.75f),
            fontSize = Font.small,
        )
    }
}
