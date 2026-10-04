// ============================================
// 【LyricsPanel.kt】歌词面板（手稿左下面板）
// 多行输入框（空态引导）+ 生成字帧按钮 + 逐字状态行（chip，可点选中）
// 目前没有歌词文件 → 由用户在这里输入/粘贴
// ============================================
package tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll   // 歌词 chip 区超出高度自己滚
import androidx.compose.foundation.rememberScrollState   // 记住滚动位置
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged   // 监听歌词输入框焦点（打字时全局快捷键让位）
import androidx.compose.ui.unit.dp
// 字号统一走 Font 表（见 Typography.kt），这里不再直接用 .sp
import love.yinlin.compose.ui.text.Input
import love.yinlin.compose.ui.text.InputState
import love.yinlin.compose.ui.input.CheckBox
import love.yinlin.compose.ui.text.Text
import love.yinlin.compose.ui.input.PrimaryButton
import tuner.app.Shortcuts
import tuner.app.TunerState
import tuner.model.formatTime

// ============================================
// 【LyricsPanel】歌词列（左侧 260dp）
// onFocusChanged：把"歌词输入框有没有焦点"报给主界面 —— 打字时全局快捷键要让位，
//                 否则在歌词框里敲空格会变成"播放/暂停"、敲字母会变成"打音符"
// ============================================
@Composable
fun LyricsPanel(   // 左栏：歌词输入 + 导入 + 逐字 chip
    state: TunerState,
    onOpenAudio: () -> Unit,
    modifier: Modifier = Modifier,
    onImportLyrics: () -> Unit = {},           // 导入 .qrc / .lrc / 音游谱面（主界面给文件对话框）
    onOpenMod: () -> Unit = {},                // 加载 MOD 文件夹（伴奏/LRC/琴韵谱面一把载入）
    // 【.rachel 工程文件】用户 2026-10-05："mod 文件夹只能导入，第一次一定要导出成 rachel 文件
    // 后面才能面向 rachel 文件做保存" —— 所以这三个动作是分开的（打开 / 导出为 / 保存）
    onOpenRachel: () -> Unit = {},             // 打开 .rachel（继续之前的工作）
    onExportRachel: () -> Unit = {},           // 导出为 .rachel…（第一次必须走这里，也是"另存为"）
    onSaveRachel: () -> Unit = {},             // 保存（⌘/Ctrl+S；写回当前 .rachel）
    onFocusChanged: (Boolean) -> Unit = {},   // 输入框焦点变化回调（默认空实现）
) {
    // ============================================
    // 【输入状态】Rachel 的 InputState：textbox 的受控状态
    // ⚠️ 必须用 remember 包住！这是用户报障的根因：
    //   "我打好歌词后创建一个字帧，textbox 里的东西就全消失了"
    // 原来的写法是 `InputState(state.lyricsText)` —— 每次【重组】都会新建一个 InputState，
    // 初值取 state.lyricsText。而"在波形上建一个字帧"会改工程数据 → 触发重组
    // → InputState 被重建成"上次保存进 state 的文本"（用户刚打的字还没保存进去，是空的）
    // → 输入框里的字就整段消失了。
    // 用 remember { } 之后：整个界面生命周期里只建一次，重组多少次都不会丢。
    // 注意别用 Rachel 的 rememberInputState(text)：它是 remember(text) { ... }，
    // text 一变就会重建，同样会丢（我们这里的 text 只由"生成字帧"按钮更新，但没必要冒险）。
    // ============================================
    val inputState = remember { InputState(state.lyricsText) }   // 只建一次（重组不重建）

    // 【边打字边存回 state】这样别处读 state.lyricsText 永远是最新的，
    // 界面万一被销毁重建（换主题/换布局）也能把用户打的字接回来。
    // 读 inputState.text 本身就会订阅它的变化（Rachel 内部是 Compose 状态）。
    val typed = inputState.text
    LaunchedEffect(typed) {
        // 【实时】一边打字一边重新解析歌词：字帧上的文字是按下标实时取的，
        // 所以这里改完，波形上的字立刻跟着变（时间槽一个都不动）
        state.applyLyrics(typed)
    }

    // ============================================
    // 【外部改了歌词 → 同步回输入框】（导入 QRC / LRC / 音游谱面时走这条）
    // 为什么要这一段：inputState 是 remember 只建一次的（见上面的坑），
    // 所以 TunerState.applyImportedLyrics 把导入的歌词写进 state.lyricsText 之后，
    // 输入框里还是旧内容 —— 用户会以为"导入没成功"（其实字帧和文字都已经载好了）。
    // 【为什么不会和打字打架】打字时 state.lyricsText 与 inputState.text 始终相等
    // （applyLyrics 刚刚同步过），条件不成立就不动它。
    // ============================================
    LaunchedEffect(state.lyricsText) {
        if (inputState.text != state.lyricsText) inputState.text = state.lyricsText
    }

    // ============================================
    // 【mac 观感的面板】用户 2026-10-05："阴影层级区分、部分液态玻璃效果"。
    // GlassSurface = 半透明玻璃底 + 高光描边 + 阴影层级（浮起一层，内容"沉"在它旁边）；
    // 只在 macOS 上有玻璃效果，Windows/Linux 退回不透明的扁平底（外来物不放过去）。
    // ============================================
    GlassSurface(
        modifier = modifier
            .width(Font.scaled(280))            // 固定宽 280dp（原 260：字体放大后要宽一点才装得下同行的字）
            .fillMaxHeight(),                   // 高度占满
        elevation = Elevations.panel,
    ) {
    Column(   // 竖排
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)   // 子元素间距
    ) {
        // 【标题】
        Text("歌词", color = Palette.iconFg, fontSize = Font.title)   // 栏目标题

        // 【输入框】多行文本：粘贴歌词（一行一句）
        // 【为什么要用 weight 而不是固定 8 行】用户要求"歌词框要够长"：
        // 固定行数在窗口拉大/缩小时都不会变，长歌词要来回滚很别扭。
        // weight(1.4f) = 把"标题/按钮/chip 之外剩下的高度"按比例分给输入框，
        // 窗口多大它就多长（配合下面的 chip 区一起分配）。
        // maxLines 给一个大数：让它自己长，滚不滚由 BasicTextField 内部处理。
        // ============================================
        // 【歌词框玻璃化】用户实测（2026-10-05）："并没有透明，你似乎保留了所有不透明元素"。
        // 自动审计（同一界面换背景渲染两次、看哪些像素不变）指认出的最后一块 0% 就在这儿：
        // 框架的 Input 用 `Theme.color.backgroundVariant` 画底（不透明浅色），在暗色玻璃上是一块白板。
        // 框架不让外面换颜色主题（LocalColorTheme 是 internal）；直接给 Input 加 Modifier.alpha
        // **实测无效**（BasicTextField 内部自绘装饰层，不吃外层 alpha）——
        // 所以改用**容器图层**包一层：graphicsLayer 的 alpha 作用于整棵子树 ✓。
        // ============================================
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1.4f)
                .graphicsLayer { alpha = if (MacMaterials.onMac) 0.88f else 1f }
        ) {
        Input(   // Rachel 的多行输入框
            state = inputState,                  // 输入内容存在这个 state 里（外面读它解析歌词）
            hint = "还没有歌词：把歌词粘进来（一行一句），点「生成字帧」",
            maxLines = 200,                      // 行数上限给大：高度由 weight 决定，长歌词自己滚
            minLines = 8,                        // 最少 8 行高（空着也有一块像样的输入区）
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight()                 // 高度由外层 Box（weight）决定
                // ============================================
                // 【歌词框也玻璃化】用户实测（2026-10-05）："并没有透明，你似乎保留了所有不透明元素"。
                // 自动审计（同一界面换背景渲染两次、看哪些像素不变）指认出的最后一块 0% 就在这儿：
                // 框架的 Input 用 `Theme.color.backgroundVariant` 画底（不透明浅色），在暗色玻璃上
                // 就是一块扎眼的白板。框架不让外面换颜色主题（LocalColorTheme 是 internal），
                // 所以这里用 Modifier.alpha 把**整个输入框**（底 + 字）一起调半透明 ——
                // 白底透出后面的暗玻璃 = 磨砂玻璃质感，字仍然清楚（0.9 只压掉一成）。
                // ============================================

                // 【焦点监听】Rachel 的 Input 会把 modifier 直接交给 BasicTextField，
                // 所以这个 onFocusChanged 报的就是"光标在不在歌词框里"
                .onFocusChanged { onFocusChanged(it.isFocused) }
        )
        }   // Box（给歌词框整体加 alpha 的容器图层）

        // 【按钮行】重新解析歌词 + 打开音频
        // 【为什么不再是"生成字帧"】字帧（时间槽）是你在波形上点出来的，不是从歌词生成的：
        // 歌词只提供"文字"，按下标实时贴到时间槽上。文本框每敲一个字就已经实时解析了，
        // 这个按钮是"手动再来一次"的保险（比如输入法粘贴后没刷新时点一下）。
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {   // 按钮排一行
            PrimaryButton(   // 「重新解析歌词」按钮
                text = "重新解析歌词",
                modifier = Modifier.weight(1f),
                onClick = { state.applyLyrics(inputState.text) }
            )
            PrimaryButton(   // 「打开音频」按钮
                text = "打开音频",
                modifier = Modifier.weight(1f),
                onClick = onOpenAudio                          // Swing 文件对话框（TunerScreen 里给）
            )
        }

        // ============================================
        // 【导入歌词/谱面】用户要求："可以直接打开 qrc 载入歌词"、"能解析茶舍音游数据并载入来微调"
        // 一个按钮按扩展名自动分派（.qrc / .lrc / .json / .txt），说明写在按钮上：
        //   · QRC / 音游谱面自带【逐字时间】→ 一把建好整个字帧初稿，之后只需微调
        //   · 音游谱面还自带【简谱 + 八度点】→ 载进来连音高都不用重填
        //   · LRC / TXT 只有歌词文本 → 载入后手动打轴（按钮文案里说明了，免得用户等字帧）
        // ============================================
        PrimaryButton(   // 「导入歌词文件」按钮（QRC/LRC/音游谱面/纯文本）
            text = "导入歌词 / 谱面（QRC·LRC·谱面）",
            modifier = Modifier.fillMaxWidth(),
            onClick = onImportLyrics
        )

        // 【加载 MOD】用户需求（2026-09-25）："我下了一个 mod 下来（文件夹 1201），
        // 直接加载 mod 吧，里面什么都有，有动态歌词（rhyme.rachelres）的就直接预加载上去"。
        // 一个按钮把整个 MOD 工作目录载入：伴奏音频 → 音频源；LRC → 行级时间参考；
        // 琴韵谱面（rhyme）→ 逐字时间 + 简谱 → **直接预加载成字帧**（不用再点捕捉字头）。
        PrimaryButton(
            text = "加载 MOD（文件夹）",
            modifier = Modifier.fillMaxWidth(),
            onClick = onOpenMod
        )

        // ============================================
        // 【工程文件 .rachel】一个按钮把"这首歌 + 我们的打轴结果"存成一个文件；
        // 之后所有修改都保存到它上面（MOD 目录只是只读来源，绝不往里写）。
        //   · 打开：继续之前的工作（音频与打轴数据都在文件里，自包含）
        //   · 导出为：第一次必须走这一步；也是"另存为"
        //   · 保存：⌘/Ctrl+S，写回当前文件（没导出过会提示先导出）
        // ============================================
        PrimaryButton(
            text = "打开 .rachel 工程",
            modifier = Modifier.fillMaxWidth(),
            onClick = onOpenRachel
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryButton(
                text = "导出为 .rachel…",
                modifier = Modifier.weight(1f),
                onClick = onExportRachel
            )
            PrimaryButton(
                text = if (state.currentArchive == null) "保存（未导出）" else "保存",
                modifier = Modifier.weight(1f),
                onClick = onSaveRachel
            )
        }

        // 【自动保存】默认关（用户 2026-10-05："可以设计，但是默认关闭"）：
        // 开了之后"最后一次编辑 2 秒没再动"就自动 ⌘S；没导出过时仍然靠关闭提示兜底
        CheckBox(
            checked = state.autoSave,
            onChecked = { state.setAutoSave(it) },
            text = "自动保存（编辑 2 秒后自动 ⌘S）",
        )

        // 【逐字状态行】每个字一个 chip：未打轴灰 / 已打轴蓝 / 选中橙
        // FlowRow = 自动换行的行（字多时往下一行排）
        // 【为什么要套一层滚动】字多的时候 chip 会很多，不滚的话会把歌词框挤没；
        // 这里给 chip 区一个较小的 weight（0.6），超出高度自己滚，
        // 保证"歌词框永远是长的那一块"（用户要求"歌词框要够长"）。
        Column(
            Modifier
                .fillMaxWidth()
                .weight(0.6f)                       // chip 区只占小头
                .verticalScroll(rememberScrollState())   // 字太多就滚
        ) {
        FlowRow(                                    // FlowRow = 自动换行的横向排列
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),   // 字与字横着隔 4dp
            verticalArrangement = Arrangement.spacedBy(4.dp)      // 换行后行间也隔 4dp
        ) {
            val project = state.project                          // 工程（时间槽 + 歌词字）
            val sr = project.sampleRate                          // 采样率（时间显示要用）
            val frameCount = project.frameCount                  // 已经打了几个时间槽
            val lyricCount = project.lyricCount                  // 歌词一共几个字
            val total = maxOf(frameCount, lyricCount)            // chip 总数 = 两者取大
            for (i in 0 until total) {
                val isFrame = i < frameCount                     // 前段是"时间槽"，后段是"还没打轴的字"
                val text = project.lyricTextAt(i)                // ★ 文字按下标实时取（字帧不存文字）
                val selected = isFrame && i == project.selectedChar
                // chip 底色：选中橙 / 已打轴蓝 / 还没打轴灰
                val bg = when {
                    selected -> Palette.charSelected             // 当前选中的时间槽
                    isFrame -> Palette.charPlaced                // 已经打了轴
                    else -> Palette.charUnplaced                 // 歌词里还没打轴的字
                }
                // chip 上的文字：时间槽显示「字 + 起始时间」；没打轴的字只显示字；
                // 槽比字多时（歌词变短了）显示一个占位符，提醒"这个槽没有对应的字"
                val label = when {
                    isFrame && text.isEmpty() -> "·（无字）"
                    isFrame -> "$text ${formatTime(project.chars[i].startFrame, sr)}"
                    else -> text
                }
                Box(   // 一个 chip
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))   // 圆角 4dp（chip 的形状）
                        .background(bg.copy(alpha = if (selected) 1f else 0.6f))   // 选中的不透明，其余半透明
                        // 【下一个要打的位置】描一圈亮黄边：告诉用户"Alt/Option+左键点波形会在这里加一个槽"
                        .then(
                            if (i == frameCount) Modifier.border(1.dp, Palette.charFlag, RoundedCornerShape(4.dp))
                            else Modifier
                        )
                        .clickable {
                            if (isFrame) {                            // 点时间槽 = 选中 + 跳到它
                                state.selectChar(i)
                                state.seek(project.chars[i].startFrame)
                            }
                        }
                        .padding(horizontal = 6.dp, vertical = 3.dp)
                ) {
                    Text(label, color = Palette.iconFg, fontSize = Font.small)   // 画出来
                }
            }
        }
        }   // ← chip 区（可滚动）结束

        // 【空态提示】一句引导（手稿要求"暂时没有歌词文件"给明确引导）
        if (state.project.chars.isEmpty() && state.project.lyricCount == 0) {   // 空态提示
            Text(   // 引导语
                // 文案按平台生成：macOS 上 Alt 键叫 Option（用户 2026-10-05 指出）——
                // 统一走 Shortcuts.hint，正文里不再硬编某个平台的键名
                Shortcuts.hint(
                    "先把歌词粘到上面的框里（实时生效），然后 Alt+左键点波形：每点一下加一个字帧（单击空白是定位播放条）"
                ),
                color = Palette.iconFg.copy(alpha = 0.5f),
                fontSize = Font.small
            )
        }
    }
    }   // GlassSurface 的内容
}
