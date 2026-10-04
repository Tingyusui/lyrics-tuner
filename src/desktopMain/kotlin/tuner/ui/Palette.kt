// ============================================
// 【Palette.kt】波形轨道的配色常量
// Rachel 的 Theme.color.* 覆盖不了 DAW 风格的轨道配色，
// 这里集中定义，换主题只改这一处
// ============================================
package tuner.ui

import androidx.compose.ui.graphics.Color

// 【object】单例：全局一份，Palette.waveBg 这样用
object Palette {
    // ============================================
    // 【底色 = mac 材质】用户 2026-10-05："液态玻璃可是能透过本窗口看到底下一层窗口的颜色。"
    // 背板（AppKit 的 NSVisualEffectView）已经装在窗口最底层（ui/MacVibrancy.kt），
    // 所以这里的底色在 macOS 上必须**带透明度** —— 否则原生模糊被不透明色整块盖住，等于没装。
    // Windows/Linux 拿到的仍是不透明原色（MacMaterials 内部按平台分叉，这两平台观感不变）。
    // ============================================
    // 【轨道底色】深灰蓝（DAW 风格，波形看得清）；mac 上 = 透出背板一点的 scrim
    val laneBg = MacMaterials.track(Color(0xFF16181D))   // 整幅预览/波形/卷帘/变调轨共用的底
    val laneGrid = Color(0xFF23262E)          // 网格线（比底色浅一点）
    val laneBorder = Color(0xFF2E323C)        // 轨道边框

    // 【波形标尺】顶部刻针区：底色比轨道略亮，刻度线再亮一点，一眼能区分"这里不建字帧"
    val rulerBg = MacMaterials.track(Color(0xFF1C1F27))   // 标尺底色（mac 上同样透出背板）
    val rulerTick = Color(0xFF454B59)   // 标尺刻度线（再亮一点）

    // 【波形】左半 + 右半（立体声感）；高亮段（播放线附近）
    val wave = Color(0xFF4FC3F7)              // 主波形（浅蓝）
    val waveDim = Color(0xFF2A6E8C)           // 暗波形（整幅预览用）
    val waveCenter = Color(0xFF3A3F4A)        // 波形中线

    // 【播放线】亮橙（所有轨道里最醒目的元素）
    val playhead = Color(0xFFFF7043)   // 播放线：所有轨道里最醒目的元素
    val playheadGlow = Color(0x55FF7043)      // 播放线光晕（半透明）

    // 【字帧框】状态色：未打轴灰 / 已打轴蓝 / 选中橙 / 选中旗标亮黄
    val charUnplaced = Color(0xFF5A5F6A)   // 字帧未打轴（灰）
    val charPlaced = Color(0xFF2E86DE)   // 字帧已打轴（蓝）
    val charSelected = Color(0xFFFFA726)   // 字帧被选中（橙）
    // 【选中旗标】标尺下沿那个倒三角：用比橙更亮的黄，波形再花也一眼看得见
    // （用户原话："选中字帧要有 ui 提示，不然我怎么知道我选没选中"）
    val charFlag = Color(0xFFFFEE58)   // 选中旗标（亮黄，和播放线的橙区分开）

    // 【音符块】钢琴卷帘的块（绿色系，DAW 惯例）；选中亮黄
    val note = Color(0xFF66BB6A)   // 音符块（绿，DAW 惯例）
    val noteSelected = Color(0xFFFFEE58)   // 音符块被选中（亮黄）

    // 【变调关键帧】阶梯曲线（紫色系）；关键帧方块
    val keyframeLine = Color(0xFFAB7BE5)   // 变调阶梯曲线（紫）
    val keyframeNode = Color(0xFFD1B3FF)   // 关键帧方块（淡紫）

    // 【卷帘黑键行】黑键行的底色比白键行深（一眼分清半音）
    // ★ 用户实测反馈（2026-10-05）："并没有透明，你似乎保留了所有不透明元素" ——
    //   卷帘行底色是**整窗最大的一块**，之前是不透明的，直接把背板的模糊盖死了。
    //   自动审计（渲染两次换背景、看哪些像素不变）指认出的"0% 变化"区域就是这里。
    val pianoBlackRow = MacMaterials.tint(Color(0xFF1B1E24))   // 卷帘黑键行底色（深；mac 上半透明）
    val pianoWhiteRow = MacMaterials.tint(Color(0xFF20242C))   // 卷帘白键行底色（浅；mac 上半透明）

    // 【图标/按钮】传输条
    val iconFg = Color(0xFFCFD8DC)   // 图标/文字前景色（浅灰蓝）
}
