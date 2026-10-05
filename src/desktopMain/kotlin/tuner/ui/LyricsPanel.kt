// 左栏：歌词输入 + 逐字状态 chip。
// 【为什么必须 remember】InputState 若跟着重组重建，用户打的字会整段消失（字帧编辑会触发重组）。
// 【为什么改字不动时间】字帧不存文字，第 i 个槽显示什么字是 lyricTextAt(i) 实时取的。
package tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import love.yinlin.compose.ui.text.Input
import love.yinlin.compose.ui.text.InputState
import love.yinlin.compose.ui.text.Text
import tuner.app.Shortcuts
import tuner.app.TunerState
import tuner.model.formatTime

/** 歌词列：输入框（weight 大，窗口越大它越长）+ 逐字 chip（可滚） */
@Composable
fun LyricsPanel(
    state: TunerState,
    modifier: Modifier = Modifier,
    onFocusChanged: (Boolean) -> Unit = {},   // 打字时全局快捷键让位
) {
    val inputState = remember { InputState(state.lyricsText) }

    val typed = inputState.text
    LaunchedEffect(typed) { state.applyLyrics(typed) }   // 边打字边重解析：波形上的字立刻跟着变

    // 导入谱面时歌词是外面改的，要同步回输入框（打字时两者相等，不会打架）
    LaunchedEffect(state.lyricsText) {
        if (inputState.text != state.lyricsText) inputState.text = state.lyricsText
    }

    Column(
        modifier = modifier
            .width(Font.scaled(280))
            .fillMaxHeight()
            .background(Palette.laneBg)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("歌词", color = Palette.iconFg, fontSize = Font.title)

        Input(
            state = inputState,
            hint = "把歌词粘进来（一行一句）",
            maxLines = 200,
            minLines = 8,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1.4f)
                .onFocusChanged { onFocusChanged(it.isFocused) },
        )

        Column(
            Modifier
                .fillMaxWidth()
                .weight(0.6f)
                .verticalScroll(rememberScrollState()),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val project = state.project
                val sr = project.sampleRate
                val frameCount = project.frameCount
                val total = maxOf(frameCount, project.lyricCount)
                for (i in 0 until total) {
                    val isFrame = i < frameCount
                    val text = project.lyricTextAt(i)
                    val selected = isFrame && i == project.selectedChar
                    val bg = when {
                        selected -> Palette.charSelected
                        isFrame -> Palette.charPlaced
                        else -> Palette.charUnplaced
                    }
                    val label = when {
                        isFrame && text.isEmpty() -> "·（无字）"
                        isFrame -> "$text ${formatTime(project.chars[i].startFrame, sr)}"
                        else -> text
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(bg.copy(alpha = if (selected) 1f else 0.6f))
                            // 亮黄描边 = 下一个要打的位置（Alt/Option+左键点波形会插在这里）
                            .then(
                                if (i == frameCount) Modifier.border(1.dp, Palette.charFlag, RoundedCornerShape(4.dp))
                                else Modifier,
                            )
                            .clickable {
                                if (isFrame) {
                                    state.selectChar(i)
                                    state.seek(project.chars[i].startFrame)
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    ) {
                        Text(label, color = Palette.iconFg, fontSize = Font.small)
                    }
                }
            }
        }

        if (state.project.chars.isEmpty() && state.project.lyricCount == 0) {
            Text(
                "粘歌词到上面 → " + Shortcuts.hint("Alt+左键") + "点波形加字帧　（F1 帮助）",
                color = Palette.iconFg.copy(alpha = 0.5f),
                fontSize = Font.small,
            )
        }
    }
}
