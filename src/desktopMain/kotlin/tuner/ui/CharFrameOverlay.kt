// ============================================
// 【CharFrameOverlay.kt】字帧的文字标签（叠加层）与点击命中判定
//
// 【为什么要从 WaveformView 里拆出来】WaveformView 已经 700+ 行（手势 + 绘制 + 标签 + 命中），
// 而"字帧上的字画在哪"这件事其实是独立的一套几何：
//   ① CharLabels —— 用 Compose 的 Text 把歌词字/简谱数字叠在 Canvas 画的"小房子"上
//      （Canvas 画中文文本麻烦，所以文字走组合层，房子走绘制层，两层共用 CharGlyph 的几何）；
//   ② hitChar —— 鼠标 x 落在哪个字帧上（单击选中 / 右键删除 / 拖动判定都用它）。
// 这两件事不碰波形采样、不碰播放线，自成一体，拆出来后 WaveformView 只管"波形 + 手势"。
//
// 【可见性】都是 internal（模块内可见）：WaveformView 要调它们；
// 外面（测试）不需要直接碰 —— 测试走"真鼠标事件 → 状态"的端到端路径。
// ============================================
package tuner.ui

// 借布局：叠加层要铺满画布，并用 offset/size 把字放进"小房子的正方形"里
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size

// 借状态与组合
import androidx.compose.runtime.Composable

// 借对齐与修饰
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

// 借 LocalDensity：绘制层给的是像素，Modifier.offset/size 要的是 dp，
// 必须用密度换算 —— 直接把 px 当 dp 用只在 1 倍缩放的屏幕上凑巧对
// （用户把系统缩放调到 125%/150% 后文字会漂，这是踩过的坑）
import androidx.compose.ui.platform.LocalDensity

// 借长度单位（toDp/toSp 是 Density 的成员扩展，在 with(density) 作用域里直接可用，无需 import）
import androidx.compose.ui.unit.dp

// 借 Rachel 的 Text（字帧中文标签；CMP 的 androidx Text 也可以，这里用框架的）
import love.yinlin.compose.ui.text.Text

// 借全局常量与模型
import tuner.Constants
import tuner.app.TunerState
import tuner.model.Timeline
import tuner.model.TunerProject
import tuner.model.jianpuLabel

// ============================================
// 【CharLabels】字帧上的字符标签（叠加层）
// 只画视野内的已放置字帧；位置 = 字帧起点 x，顶部 3dp
// ============================================
@Composable
internal fun CharLabels(
    state: TunerState,
    timeline: Timeline,
    canvasWidth: Float,
    canvasHeight: Float,
) {   // 字帧文字：写进"上房子的正方形"里（Canvas 画中文麻烦，用 Text 叠加）
    val project = state.project   // 工程（字帧/音符/关键帧）
    val density = LocalDensity.current
    // 【几何要和绘制层一致】绘制层用 (轨道区上沿 + 24% 处) 当字帧带，
    // 这里用同样的算式算出上房子的位置，字才会落在框里而不是飘在旁边
    val rulerPx = with(density) { Constants.RULER_HEIGHT.dp.toPx() }
    // 【几何要和绘制层完全一致】覆盖整条波形区（不再是顶部 24% 的车道）
    val g = CharGlyph.of(rulerPx + 2f, canvasHeight - 2f)
    // 字号 = 正方形高的 62%（留点边距，中文不贴框）
    val fontPx = g.squareH * 0.62f
    val fontSizeSp = with(density) { fontPx.toSp() }
    // 简谱是阿拉伯数字，同样的方框里可以给大一点（数字比汉字窄，撑得住）
    val jianpuFontSp = with(density) { (g.squareH * 0.68f).toSp() }

    Box(Modifier.fillMaxSize()) {                 // 叠加层铺满（画在波形上面）
        // ============================================
        // 【空态提示】没载入音频时在波形正中写一句话。
        // 用户报障："我在任何地方打的字帧全都出现在了最开头" —— 根因是空态下时间轴长度为零，
        // 点哪里都会被夹成第 0 帧（TunerState.requireTimeline 现在会拦住它）。
        // 光拦住还不够：得让用户一眼看出"这里现在还不能打轴、要先去打开音频"。
        // ============================================
        if (state.audio == null) {                // 还没载入音频
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(                            // 正中间一句引导
                    text = if (state.isLoading) "音频解码中…" else "先点左上「打开音频」（FLAC/WAV），再在这里打轴",
                    color = Palette.iconFg.copy(alpha = 0.55f),
                    fontSize = Font.body,
                    maxLines = 1,
                )
            }
        }
        for ((i, ch) in project.chars.withIndex()) {   // 逐字帧
            if (!ch.isPlaced) continue            // 没打轴的字没有位置可画
            val x = timeline.xOf(ch.startFrame, canvasWidth)   // 竖线所在的像素（= 字框中心）
            if (x < -40f || x > canvasWidth + 40f) continue    // 不在视野内跳过
            // 上房子正方形的位置（像素 → dp）
            val leftDp = with(density) { (x - g.halfW).toDp() }
            val topDp = with(density) { g.sqTopY.toDp() }
            val boxWDp = with(density) { (g.halfW * 2f).toDp() }
            val boxHDp = with(density) { g.squareH.toDp() }
            val selected = i == project.selectedChar
            Box(   // 标签容器：正好盖在上房子的正方形上
                Modifier
                    .offset(x = leftDp, y = topDp)
                    .size(width = boxWDp, height = boxHDp),
                contentAlignment = Alignment.Center,   // 字在正方形里居中
            ) {
                Text(   // 上房子：画歌词字（★ 按下标实时取，字帧本身不存文字）
                    text = project.lyricTextAt(i),
                    color = if (selected) Palette.charSelected else Palette.iconFg,   // 选中橙 / 普通浅灰
                    fontSize = fontSizeSp,
                    maxLines = 1,
                )
            }
            // 【下房子：画简谱】数字 + 高低八度点
            // 【为什么数字空着也要进这个分支】八度点（Canvas 画的圆点）可能在数字之前
            // 就被 ↑/↓ 定好了，这时房子不是"完全空的"，数字位置也要算出来不打架
            val jianpu = jianpuLabel(ch.jianpu)
            val hasOctaveDots = ch.jianpuOctave != 0
            if (jianpu.isNotEmpty() || hasOctaveDots) {
                // 【数字要避开八度点占的行】和 Canvas 层共用 CharGlyphGeom 里那套算法
                val digitTopDp = with(density) { g.jianpuDigitTopY(ch.jianpuOctave).toDp() }
                val digitBotDp = with(density) { g.jianpuDigitBottomY(ch.jianpuOctave).toDp() }
                val digitHDp = digitBotDp - digitTopDp                        // 数字可用区高度（dp）
                // 有点时字号缩小一档，免得数字和点挤在一起
                val numFontSp = if (hasOctaveDots) with(density) { (g.squareH * 0.5f).toSp() } else jianpuFontSp
                Box(
                    Modifier
                        .offset(x = leftDp, y = digitTopDp)                   // 从"数字区上沿"开始
                        .size(width = boxWDp, height = digitHDp),
                    contentAlignment = Alignment.Center,                      // 数字在数字区里居中
                ) {
                    Text(
                        text = jianpu,                                        // 1..7 或 0（还没填就是空串）
                        color = if (selected) Palette.charSelected else Palette.iconFg,
                        fontSize = numFontSp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

// ============================================
// 【hitChar】点击 x 落在哪个字帧框上；没点到 = -1
//
// 【wide 参数：两种判定口径，对应两种意图】★ 这是修"点击定位又坏了"的关键
//   · wide = false（**单击**用）：只认【竖线附近的字形区】（±字形半宽）。
//     于是字帧的"时值中部"就【不算点中字帧】→ 落到"单击空白 = 定位播放条"那条分支。
//   · wide = true（**拖动 / 右键**用）：连【时值范围】一起算命中。
//     拖长字帧的中部可以整体移动、在它身上任何位置右键都能删 —— 这两个操作需要宽松判定。
//
// 【为什么单击必须收窄】用户报障："鼠标点击更改播放条位置又坏了"。
//   根因是导入 QRC / 音游谱面之后字帧是**首尾相接铺满整首**的：
//   老口径把整段时值都算命中 → 点哪儿都"点在字帧上" → 全被吞成"只选中"，定位彻底失效。
//   收窄到字形区之后，字与字之间（时值中部）重新变成"空白"，点哪里听哪里又能用了；
//   而"想选中某个字"只需要点在它的竖线上（或字形上）—— 那本来就是它的身份标记。
// ============================================
internal fun hitChar(
    project: TunerProject,
    timeline: Timeline,
    x: Float,
    width: Float,
    glyphHalfW: Float,
    wide: Boolean = true,      // true = 连时值范围一起算（拖动/右键）；false = 只认字形区（单击）
): Int {
    if (project.chars.isEmpty()) return -1

    // ① 先找"竖线离点击处最近"的那个字帧
    var bestIdx = -1
    var bestDist = Float.MAX_VALUE
    for ((i, ch) in project.chars.withIndex()) {
        if (!ch.isPlaced) continue
        val d = kotlin.math.abs(x - timeline.xOf(ch.startFrame, width))
        if (d < bestDist) { bestDist = d; bestIdx = i }
    }
    if (bestIdx < 0) return -1

    // ②【宽松口径】（拖动 / 右键）：整个时值范围都算命中 —— 拖长字帧的中部、在它身上右键都能用
    if (wide) {
        for ((i, ch) in project.chars.withIndex()) {
            if (!ch.isPlaced) continue
            val x0 = timeline.xOf(ch.startFrame, width)
            val x1 = timeline.xOf(ch.endFrame, width)
            val hitL = minOf(x0 - glyphHalfW, x0 - 2f)
            val hitR = maxOf(x0 + glyphHalfW, x1)
            if (x >= hitL && x <= hitR) return i
        }
        return -1
    }

    // ============================================================
    // ③【严格口径】（单击）：命中半宽 = min(字形半宽, 与左右邻居间距的一半)
    //
    // ★ 这是用户报障"我点的是没有房子的区域，却被吞成选中"的真正原因：
    //   原先固定用"字形半宽 ±19px"判定，而字帧一密（导入 QRC / 自动铺稿后）相邻竖线
    //   只差约 13px —— 命中区互相重叠，把两个房子之间的空地也盖住了，于是点哪儿都命中。
    //   现在按"邻居间距的一半"自动收窄：**两个房子之间永远留得下空地**，
    //   而点在房子正中心（距离 0）时无论如何都算命中。
    // ============================================================
    val ch = project.chars[bestIdx]
    val x0 = timeline.xOf(ch.startFrame, width)
    var limit = glyphHalfW
    // 【★ 用间距的 30%，不能用 50%】踩过的坑：
    //   半径取"间距的一半"时，相邻两个命中区**刚好在正中点相接** —— 也就是依然没有空隙，
    //   用户点在两个房子的正中间照样被判成"点中字帧"（他报障"我点的是没有房子的区域"就是这个）。
    //   取 30% 之后，每个房子只占间距的 60%，中间稳稳留出 40% 的真空隙 → 那里一定能定位。
    project.chars.getOrNull(bestIdx - 1)?.takeIf { it.isPlaced }?.let {
        limit = minOf(limit, (x0 - timeline.xOf(it.startFrame, width)) * 0.3f)
    }
    project.chars.getOrNull(bestIdx + 1)?.takeIf { it.isPlaced }?.let {
        limit = minOf(limit, (timeline.xOf(it.startFrame, width) - x0) * 0.3f)
    }
    return if (bestDist <= limit.coerceAtLeast(0.5f)) bestIdx else -1
}
