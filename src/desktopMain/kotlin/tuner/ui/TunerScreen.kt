// 主界面：传输条 + 左歌词栏 + 四条轨道 + 状态栏。
// 布局原则（用户 2026-10-05）：界面上只留"要即时调整"的控件，其余动作全在顶部菜单栏。
package tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import love.yinlin.compose.ui.text.Text
import tuner.Constants
import tuner.app.StartupArgs
import tuner.app.StartupArgsHolder
import tuner.app.NativeMenuBar
import tuner.app.TunerState
import tuner.app.handleKeyEvent
import tuner.lyrics.LyricsImport
import tuner.model.keyName
import java.awt.EventQueue
import java.io.File
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

/**
 * @param state 可注入：正常运行自己 remember 一个，测试里传预先载好音频的 state 做离屏渲染。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TunerScreen(state: TunerState = remember { TunerState() }) {
    val focusRequester = remember { FocusRequester() }
    var lyricsFocused by remember { mutableStateOf(false) }

    // 启动参数 --open <文件>：让"双击 .rachel 就打开"成立。只做一次
    LaunchedEffect(Unit) {
        val path = StartupArgs.openPath(StartupArgsHolder.args)
        if (path != null) {
            if (StartupArgs.looksOpenable(path)) state.openRachel(path)
            else state.statusMessage = "启动参数里的文件打不开（不存在或不是 .rachel）：$path"
        }
    }

    // 没有音频时自动载入默认素材；测试注入的 state 已经载好了，不要覆盖
    LaunchedEffect(Unit) {
        if (state.audio == null && Constants.DEFAULT_AUDIO.exists()) {
            state.openAudio(Constants.DEFAULT_AUDIO.absolutePath)
        }
    }

    // 60fps 时钟：播放线推进 + MIDI 触发
    LaunchedEffect(Unit) {
        while (true) {
            delay(Constants.TICK_MS)
            state.tick()
        }
    }

    // Swing 文件对话框必须弹在 AWT 事件线程上
    fun choose(configure: (JFileChooser) -> Unit, onPicked: (File) -> Unit) {
        state.isLoading = true
        EventQueue.invokeLater {
            val chooser = JFileChooser()
            configure(chooser)
            val result = chooser.showOpenDialog(null)
            state.isLoading = false
            if (result == JFileChooser.APPROVE_OPTION) onPicked(chooser.selectedFile)
        }
    }

    // MOD / 工程都用同一个"上次去过的目录"当起点（用户把 MOD 都收在一个目录里）
    var lastDir by remember { mutableStateOf<File?>(null) }
    fun startDir(chooser: JFileChooser) {
        (lastDir ?: Constants.findModRoot())?.let { if (it.isDirectory) chooser.currentDirectory = it }
    }

    val onOpenAudio: () -> Unit = {
        choose({ it.fileFilter = FileNameExtensionFilter("音频 (FLAC/WAV)", "flac", "wav") }) {
            state.openAudio(it.absolutePath)
        }
    }
    val onImportLyrics: () -> Unit = {
        choose({
            it.fileFilter = FileNameExtensionFilter(
                "歌词/谱面 (QRC/LRC/JSON/TXT)",
                *LyricsImport.extensions.toTypedArray(),
            )
        }) { state.openLyricsFile(it.absolutePath) }
    }
    val onOpenMod: () -> Unit = {
        choose({
            it.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            it.dialogTitle = "选择 MOD 工作目录（含 .rachelres 资源的文件夹）"
            startDir(it)
        }) {
            // 记父目录：下次打开能一眼看到所有兄弟 MOD
            lastDir = it.parentFile ?: it
            state.openMod(it.absolutePath)
        }
    }
    val onOpenRachel: () -> Unit = {
        choose({
            it.dialogTitle = "打开 .rachel 工程（本程序导出的工程文件）"
            it.fileFilter = FileNameExtensionFilter("Rachel 工程 (*.rachel)", "rachel")
            startDir(it)
        }) {
            lastDir = it.parentFile
            state.openRachel(it.absolutePath)
        }
    }
    val onExportRachel: () -> Unit = {
        EventQueue.invokeLater {
            val chooser = JFileChooser()
            chooser.dialogTitle = "导出为 .rachel 工程"
            chooser.fileFilter = FileNameExtensionFilter("Rachel 工程 (*.rachel)", "rachel")
            chooser.selectedFile = File("${(state.songName ?: state.songId ?: "lyrics-tuner").replace('/', '_')}.rachel")
            startDir(chooser)
            if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                var target = chooser.selectedFile
                if (target.extension != "rachel") target = File(target.parentFile, target.name + ".rachel")
                lastDir = target.parentFile
                state.exportAsRachel(target)
            }
        }
    }

    // 对话框属于界面层（Swing），菜单/键盘只负责"动作 → 调用"，全部登记到状态上
    state.exportDialog = onExportRachel
    state.openAudioDialog = onOpenAudio
    state.openRachelDialog = onOpenRachel
    state.openModDialog = onOpenMod
    state.importLyricsDialog = onImportLyrics
    state.exportWavDialog = { state.exportMixToWav() }

    // mac 的 Swing 菜单栏不参与 Compose 重组：这些"勾选态"被别处改掉（快捷键/撤回/命令）时要重装一次，
    // 否则菜单里的单选/复选会停在旧值。Win/Linux 的菜单是标题栏里的 Compose 组件，弹出时读实时状态，不用重装。
    LaunchedEffect(state.project.key, state.speed, state.audioMode, state.showSpectrogram, state.autoSave) {
        NativeMenuBar.install(state)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.laneBg)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { handleKeyEvent(state, lyricsFocused, it) },
    ) {
        Column(Modifier.fillMaxSize()) {
            TransportBar(state)

            Row(Modifier.fillMaxWidth().weight(1f)) {
                LyricsPanel(state, onFocusChanged = { focused ->
                    lyricsFocused = focused
                    state.onLyricsFocusChanged(focused)
                })

                Column(
                    Modifier
                        .fillMaxHeight()
                        .weight(1f)
                        // 点轨道 = 把键盘焦点从歌词框收回根节点（否则快捷键被让位吞掉）
                        .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
                            focusRequester.requestFocus()
                        },
                ) {
                    // 高度比例：钢琴窗要装下两个八度（24 行），所以它最大
                    OverviewStrip(state, Modifier.weight(0.45f))
                    WaveformView(state, Modifier.weight(1.6f))
                    PianoRollView(state, Modifier.weight(1.9f))
                    PitchKeyframeTrack(state, Modifier.weight(0.55f))
                }
            }

            StatusBar(state)
        }

        if (state.showHelp) HelpOverlay(onClose = { state.toggleHelp() })
        if (state.showChartIssues) ChartReportOverlay(state.chartIssues, onClose = { state.closeChartIssues() })
    }

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    DisposableEffect(Unit) {
        onDispose {
            state.player?.close()
            state.noteSynth.close()
        }
    }
}

/** 状态栏：左边是悬停注释 / 状态消息，右边是当前各种模式与输出线实况 */
@Composable
private fun StatusBar(state: TunerState) {
    val audio = state.audio
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(Font.scaled(24))
            .background(Palette.laneBg)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val hint = state.hoverHint
        Text(
            text = hint ?: (state.statusMessage + if (state.isLoading) " （处理中…）" else ""),
            color = if (hint != null) Palette.note else Palette.iconFg.copy(alpha = 0.85f),
            fontSize = Font.small,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = statusRight(state, audio != null),
            color = Palette.iconFg.copy(alpha = 0.6f),
            fontSize = Font.small,
            fontFamily = Font.mono,   // "缓冲85ms"每帧都在变，比例字体下整串会抖
        )
    }
}

private fun statusRight(state: TunerState, hasAudio: Boolean): String = buildString {
    append(keyName(state.project.key) + " 调")
    append(" · 八度 C${state.octave}")
    if (hasAudio) {
        append(
            " · " + when (state.audioMode) {
                "vocal" -> "纯人声"
                "accomp" -> "纯伴奏"
                else -> "原曲"
            }
        )
        append(" · " + when {
            state.spectrogramLoading -> "谱图…"
            state.spectrogram == null -> "谱图无"
            state.showSpectrogram -> "谱图开"
            else -> "谱图关"
        })
        append(
            " · " + when (state.pianoState) {
                TunerState.PianoState.READY -> "钢琴轨 ✓"
                TunerState.PianoState.RENDERING -> "钢琴轨…"
                TunerState.PianoState.UNSUPPORTED -> "钢琴轨 实时"
                else -> "钢琴轨 未渲染"
            }
        )
    }
    append(" · 工程 " + (state.currentArchive?.name ?: "未导出"))
    if (state.archiveDirty) append(" ●")
    if (hasAudio) {
        val pl = state.player
        append(" · " + if (pl?.silentMode == true) "静音时钟" else "输出 ${pl?.lineInfo ?: "-"}")
    } else {
        append(" · 未载入音频")
    }
}
