// 配色集中在这里：UI 回归测试按这些常量色探测组件，改半透明/改容差都会让像素断言全错。
// 轨道配色 Rachel 的 Theme.color.* 覆盖不到，换主题只改这一处。
package tuner.ui

import androidx.compose.ui.graphics.Color

object Palette {
    val laneBg = Color(0xFF16181D)
    val laneGrid = Color(0xFF23262E)
    val laneBorder = Color(0xFF2E323C)

    // 标尺比轨道略亮：一眼认出"这里不建字帧"
    val rulerBg = Color(0xFF1C1F27)
    val rulerTick = Color(0xFF454B59)

    val wave = Color(0xFF4FC3F7)
    val waveDim = Color(0xFF2A6E8C)
    val waveCenter = Color(0xFF3A3F4A)

    val playhead = Color(0xFFFF7043)
    val playheadGlow = Color(0x55FF7043)

    val charUnplaced = Color(0xFF5A5F6A)
    val charPlaced = Color(0xFF2E86DE)
    val charSelected = Color(0xFFFFA726)
    val charFlag = Color(0xFFFFEE58)
    val note = Color(0xFF66BB6A)
    val noteSelected = Color(0xFFFFEE58)

    val keyframeLine = Color(0xFFAB7BE5)
    val keyframeNode = Color(0xFFD1B3FF)

    // 黑键行比白键行深
    val pianoBlackRow = Color(0xFF1B1E24)
    val pianoWhiteRow = Color(0xFF20242C)

    val iconFg = Color(0xFFCFD8DC)

    // 谱面检查面板：必改（红）/ 建议（琥珀）—— 与选中高亮的橙色区分开，免得"警告"看着像"选中"
    val issueFatal = Color(0xFFFF5252)
    val issueSoft = Color(0xFFFFB74D)
}
