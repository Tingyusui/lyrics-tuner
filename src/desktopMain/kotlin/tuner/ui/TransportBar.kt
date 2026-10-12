// 顶部唯一一行：播放控制 + 时间 + 混音 + 谱图阈值。
// 只放"要边听边即时调"的控件；其余功能一律在顶部菜单栏（app/NativeMenuBar.kt）。
package tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import love.yinlin.compose.ui.input.Slider
import love.yinlin.compose.ui.text.Text
import tuner.Constants
import tuner.app.TunerState
import tuner.audio.Spectrogram
import tuner.model.formatTime

/** 传输条：⏮ ▶/⏸ ⏭ · 时间 · 混音（钢琴/伴奏 音量 + M/S）· 谱图阈值 */
@Composable
fun TransportBar(state: TunerState, modifier: Modifier = Modifier) {
    val audio = state.audio
    val sr = (audio?.format?.sampleRate ?: Constants.DEFAULT_SAMPLE_RATE.toFloat()).toInt()

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(Font.scaled(44))
            .background(Palette.laneBg)
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TransportChip(state, "prev", "上一个字帧（选中并定位播放条）") { state.cycleChar(-1) }
        TransportChip(state, if (state.isPlaying) "pause" else "play", "播放 / 暂停（空格）", accent = true) {
            state.playPause()
        }
        TransportChip(state, "next", "下一个字帧（选中并定位播放条）") { state.cycleChar(1) }

        // 时间必须等宽：比例字体下每帧宽度都在变，后面的内容会被推来推去
        Text(
            text = "${formatTime(state.position, sr)} / ${formatTime(audio?.frames ?: 0L, sr)}",
            color = Palette.iconFg,
            fontSize = Font.body,
            fontFamily = Font.mono,
        )

        Box(Modifier.width(Font.scaled(8)))
        MixerStrip(state)
        ThresholdSlider(state)
    }
}

/** 圆形/方形小按钮：图形 + 悬停注释 */
@Composable
private fun TransportChip(
    state: TunerState,
    shape: String,
    hint: String,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(Font.scaled(32))
            .clip(RoundedCornerShape(8.dp))
            .background(if (accent) Palette.playhead.copy(alpha = 0.3f) else Palette.laneBg)
            .hoverHint(state, hint)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        TransportIcon(shape, Modifier.size(Font.scaled(16)))
    }
}

/**
 * 谱图显示阈值：往右 = 只显示更响的格子（画面干净），往左 = 显示更多弱音。
 * 拖它只重建位图、不重算 FFT，所以能实时拖 —— 这是它留在界面上的理由。
 */
@Composable
private fun ThresholdSlider(state: TunerState) {
    if (state.spectrogram == null || !state.showSpectrogram) return

    // 行程映射到 [MIN_DISPLAY_THRESHOLD, MAX]（用户实测有用区间都偏高端，全行程都给有效范围）
    val span = Spectrogram.MAX_DISPLAY_THRESHOLD - Spectrogram.MIN_DISPLAY_THRESHOLD
    Text("阈", color = Palette.iconFg.copy(alpha = 0.7f), fontSize = Font.small)
    Slider(
        value = (state.spectrogramThreshold - Spectrogram.MIN_DISPLAY_THRESHOLD) / span,
        onValueChange = { t -> state.setSpectrogramThreshold(Spectrogram.MIN_DISPLAY_THRESHOLD + t * span) },
        onValueChangeFinished = { },
        modifier = Modifier.width(Font.scaled(64)),
        trackColor = Palette.laneBorder,
        activeColor = Palette.note,
        thumbColor = Palette.iconFg,
    )
    Text(
        text = "${(state.spectrogramThreshold * 100).toInt()}%",
        color = Palette.iconFg.copy(alpha = 0.7f),
        fontSize = Font.tiny,
        fontFamily = Font.mono,
    )
}

/**
 * 混音条：钢琴（MIDI）与伴奏各一条音量 + M/S。
 * 音量刻意不走系统 MASTER_GAIN（三平台支持参差不齐）：钢琴走 MIDI 控制器、伴奏走采样缩放。
 * Mute 优先于 Solo；Solo 非独占（逻辑在 app/Mixer.kt）。
 */
@Composable
fun MixerStrip(state: TunerState, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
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
        MixButton(state, "M", "钢琴静音（M：这条线不出声）", state.pianoMuted, Palette.charSelected) {
            state.setPianoMuted(!state.pianoMuted)
        }
        MixButton(state, "S", "钢琴独奏（S：只留这条线）", state.pianoSolo, Palette.charFlag) {
            state.setPianoSolo(!state.pianoSolo)
        }

        Box(Modifier.width(Font.scaled(10)))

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
        MixButton(state, "M", "伴奏静音（M：这条线不出声）", state.audioMuted, Palette.charSelected) {
            state.setAudioMuted(!state.audioMuted)
        }
        MixButton(state, "S", "伴奏独奏（S：只留这条线）", state.audioSolo, Palette.charFlag) {
            state.setAudioSolo(!state.audioSolo)
        }

        // Solo 是全局模式：不写出来用户会以为另一条轨坏了
        if (state.soloActive) Text("SOLO", color = Palette.charFlag, fontSize = Font.tiny)
    }
}

/** 单字母小按钮（22dp）。通用 chip 的横向内边距是为中文两字设计的，做单字母会虚胖、挤爆这一行。 */
@Composable
private fun MixButton(
    state: TunerState,
    letter: String,
    hint: String,
    active: Boolean,
    activeColor: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(Font.scaled(22))
            .clip(RoundedCornerShape(5.dp))
            .background(if (active) activeColor.copy(alpha = 0.30f) else Palette.laneBg)
            .border(1.dp, if (active) activeColor else Palette.laneBorder, RoundedCornerShape(5.dp))
            .hoverHint(state, hint)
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
