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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.onFocusChanged   // 监听歌词输入框焦点（打字时全局快捷键让位）
import androidx.compose.ui.unit.dp
// 字号统一走 Font 表（见 Typography.kt），这里不再直接用 .sp
import love.yinlin.compose.ui.icon.Icons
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
    // ============================================
    // 【★ 输入状态改用 TextFieldValue（用户实测界面要优化：白板太扎眼 → 输入框整体自绘）】
    // ⚠️ 必须用 remember 包住！每次重组都新建的话，"生成字帧"等操作触发的重组会把
    // 用户刚打的字冲掉（用户报过"打好歌词后创建一个字帧，textbox 里的东西全消失"）。
    // 【为什么换掉 Rachel 的 Input】它的底板颜色画在框架内部（Theme.color.backgroundVariant，
    // 亮色），而颜色主题不让外面换（LocalColorTheme 是 internal）—— 在我们的深色玻璃界面里
    // 就是一块扎眼的白板（离屏渲染实测采样 242,242,242）。BasicTextField（Compose 基础件）
    // 没有装饰层：底板/文字/光标颜色全部自己定 —— 深色底 + 浅色字，和界面一体。
    // ============================================
    var fieldValue by remember {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(state.lyricsText))
    }

    // ============================================
    // 【外部改了歌词 → 同步回输入框】（导入 QRC / LRC / 音游谱面时走这条）
    // 为什么要这一段：fieldValue 是 remember 只建一次的（见上面的坑），
    // 所以 TunerState.applyImportedLyrics 把导入的歌词写进 state.lyricsText 之后，
    // 输入框里还是旧内容 —— 用户会以为"导入没成功"（其实字帧和文字都已经载好了）。
    // 【为什么不会和打字打架】打字时 state.lyricsText 与 fieldValue.text 始终相等
    // （onValueChange 里刚同步过），条件不成立就不动它。
    // ============================================
    LaunchedEffect(state.lyricsText) {
        if (fieldValue.text != state.lyricsText) {
            fieldValue = fieldValue.copy(text = state.lyricsText)
        }
    }

    // ============================================
    // 【mac 观感的面板】用户 2026-10-05："阴影层级区分、部分液态玻璃效果"。
    // GlassSurface = 半透明玻璃底 + 高光描边 + 阴影层级（浮起一层，内容"沉"在它旁边）；
    // 只在 macOS 上有玻璃效果，Windows/Linux 退回不透明的扁平底（外来物不放过去）。
    // ============================================
    GlassSurface(
        modifier = modifier
            .width(Font.scaled(264))            // 固定宽 264dp（原 280 → 紧凑：给右边轨道区让出空间）
            .fillMaxHeight(),                   // 高度占满
        elevation = Elevations.panel,
        docked = true,          // ★ 停靠面板：直角、不投影（圆角是浮层的语言 —— 见 GlassSurface.docked 的说明）
    ) {
    Column(   // 竖排
        modifier = Modifier
            .fillMaxWidth()
            .padding(6.dp),                                // 紧凑：6dp（原 8）
        verticalArrangement = Arrangement.spacedBy(6.dp)   // 子元素间距（原 8 → 紧凑）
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
        // ============================================
        // 【输入区改成"直角通栏"（用户 2026-10-05 圈出两处圆角问"丑不丑" → 方案 1）】
        // 问题：框架 Input 的底板是 `Theme.shape.v8` 圆角，而且悬停/聚焦会**变色** ——
        //       嵌在面板里就是"一张浮起来的圆角小卡片"，四个角与面板对不齐（用户圈的就是它）✗
        // 改法（不改框架代码）：
        //   ① 传**自定义 colorProvider** 让底板颜色**恒定**（三种交互态都不变）——
        //      这是"同色抹掉圆角"能成立的前提：一变，外面那块同色的直角底就对不上了；
        //   ② 容器铺一块**同色 + 直角（RectangleShape）**的通栏底 → 视觉上输入区就是
        //      "贴满面板宽度的一条"，圆角被同色吃掉 ✓
        //   ③ 颜色比面板略亮一点：输入区照样看得出来（不是彻底融进面板），但没有卡片边。
        // 【顺带撤掉一层半透明】上一轮给输入框加过 0.88 的 alpha 想让它"玻璃化"——
        //   实测那会让白板变成"半透明的浮起卡片"（更难看）；而且半透明就**没法同色**
        //   （底色 = 白 0.88 叠在玻璃上，外面那块不透明同色底必然对不上 → 圆角又露出来）。
        //   所以输入区改为**不透明**：文字区该清清楚楚（打轴时盯着它看）。
        // ============================================
        // 【同色直角底】直接复用框架给输入框画底的那个颜色（Theme.color.backgroundVariant）——
        // 外面铺一块同色的直角底，圆角就被同色吃掉了 ✓（不自己调色，免得和框架的悬停/聚焦色对不上）
        // ============================================
        // 【★ 输入区改深色底板（用户实测截图："黑字看不清"）】
        // 框架给输入框画的底是 `Theme.color.backgroundVariant` —— 在**深色**界面里它居然是**浅色**板 ✗
        // 而文字颜色来自 `Theme.color.onBackground`（为深色界面准备的**浅色**字）→ 浅字浅底，看不清。
        // 上一轮我只把"输入文字"的 style 改成深色 —— **没用**：你看到的那行是**hint（提示文案）**，
        // 它由框架内部用自己的颜色画，不吃 style ✗（我的错：没先渲染看一眼就报"改好了"）。
        // 现在两条都做：① 用 colorProvider 把底板改成**深色**（文字按主题的浅色 → 正常可读）；
        //              ② hint 不再交给框架，自己画（见下面），颜色可控。
        // ============================================
        // ============================================
        // 【★ 输入框本体：BasicTextField 自绘，颜色按平台分（用户："先只修 mac 分支的 UI"）】
        //   · **macOS**：深色底(0xFF1F232B) + 浅色字 —— 和液态玻璃界面一体（修"白板太扎眼"）；
        //   · **Win/Linux**：维持原来的观感（框架 Theme 的浅色底板 + 深色字）—— 那两个平台的
        //     扁平 DAW 风格不动，"mac 独一份"的玻璃观感**不带过去**。
        // 共同的好处：BasicTextField 没有"最小宽度"（框架 Input 的溢出小白块问题随之消失）。
        // 【为什么自己画而不用框架 Input】框架的底板颜色画在框架内部（不让外面换色主题），
        // 且底板是圆角小卡片 —— 与本面板的停靠风格对不齐；BasicTextField 没有装饰层，
        // 底/字/光标/提示全部可控。
        // ============================================
        val onMac = MacMaterials.onMac
        // 【底板】mac = 深色（比 GlassSurface 面板底略亮一点，输入区看得出来、无卡片感）；
        //          其他平台 = 框架给输入框画底的同款色（老观感，一像素没动）
        val inputPlate = if (onMac) Color(0xFF1F232B) else love.yinlin.compose.Theme.color.backgroundVariant
        // 【文字/光标】深底上浅字（iconFg）/ 浅底上深字（老写法 0xFF1B1D22）
        val inputInk = if (onMac) Palette.iconFg else Color(0xFF1B1D22)
        // 【提示文案】mac = 浅灰（深底上清楚）；其他平台 = 深灰（浅底上清楚，老写法）
        val inputHintInk = if (onMac) Palette.iconFg.copy(alpha = 0.45f) else Color(0xFF5A5F6A)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1.4f)
                // 【直角通栏底】平台分色见上面 inputPlate 的说明
                .background(inputPlate, androidx.compose.ui.graphics.RectangleShape)
                // 【发丝线只在 mac】输入区与玻璃面板的界限（结构靠线不靠色差，macOS 工具栏的做法）
                .then(
                    if (onMac) Modifier.border(1.dp, Palette.laneBorder, androidx.compose.ui.graphics.RectangleShape)
                    else Modifier
                )
        ) {
        androidx.compose.foundation.text.BasicTextField(
            value = fieldValue,
            onValueChange = { v ->
                fieldValue = v
                state.applyLyrics(v.text)     // 【实时】边打字边解析：字帧上的文字按下标取，波形上的字立刻跟着变
            },
            textStyle = androidx.compose.ui.text.TextStyle(
                color = inputInk,            // 平台分色（见上面 inputInk 的说明）
                fontSize = Font.body,
            ),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(inputInk),   // 光标与文字同色（深底上深光标看不见）
            maxLines = 200,                      // 行数上限给大：高度由 weight 决定，长歌词自己滚
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight()                 // 高度由外层 Box（weight）决定
                .padding(horizontal = 12.dp, vertical = 10.dp)
                // 【焦点监听】BasicTextField 的 modifier 就是它自己的 ——
                // 这个 onFocusChanged 报的就是"光标在不在歌词框里"（打字时全局快捷键要让位）
                .onFocusChanged { onFocusChanged(it.isFocused) }
        )
        // 【提示文案】只在内容为空时显示（行为与 hint 一致）；颜色按平台分（见上面 inputHintInk）
        if (fieldValue.text.isEmpty()) {
            Text(
                text = "还没有歌词：把歌词粘进来（一行一句），点「生成字帧」",
                color = inputHintInk,
                fontSize = Font.body,
                modifier = Modifier
                    .align(androidx.compose.ui.Alignment.TopStart)
                    .padding(start = 12.dp, top = 10.dp),
            )
        }
        }   // Box（输入区 —— 见上面的说明）

        // ============================================
        // 【工具栏：图标按钮】用户 2026-10-04 报障："歌词框下面的一堆按钮是不是整体看起来很臃肿？
        // ……让界面清爽一点，做到顶部菜单后这些都要简化。可以做一些简易图标按钮来代替这些。"
        // ============================================
        // 【★ 再紧凑一档（2026-10-05："那些臃肿的地方，界面按钮多做优化，布局要紧凑"）】
        //   · 图标按钮与主按钮**并排一行**（原来上下两行 → 现在一行）：主按钮文案缩短
        //     （「导出…」/「保存 ●」—— 完整说法在悬停标签与菜单里），一行省约 40dp 高度；
        //   · 栏目间距 8 → 6、栏内边距 8 → 6 —— 整栏更紧凑，歌词框吃到更多高度。
        //   · "重新解析歌词"已删（实时解析覆盖，见下面历史注释）；全部动作在顶栏菜单里都有。
        // ============================================
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconActionButton(Icons.AudioFile, "打开音频（FLAC/WAV/MP3）", onOpenAudio)
            IconActionButton(Icons.QueueMusic, "导入歌词 / 谱面（QRC·LRC·谱面）", onImportLyrics)
            IconActionButton(Icons.LibraryMusic, "加载 MOD（文件夹，只读来源）", onOpenMod)
            IconActionButton(Icons.Album, "打开 .rachel 工程（继续之前的工作）", onOpenRachel)
            androidx.compose.foundation.layout.Box(Modifier.weight(1f))   // 弹性空隙：主按钮靠右
            // 【主按钮】第一次必须「导出…」（MOD 是只读来源，不导出就没有可写的地方）；
            // 导出过之后它变成「保存」，带 ● 表示有未保存改动 —— 一个按钮说清"现在该干什么"。
            // （文案短一截：完整动作名在悬停标签/顶栏菜单里，按钮只占一行里的窄位）
            PrimaryButton(
                text = if (state.currentArchive == null) "导出…"
                else "保存" + if (state.archiveDirty) " ●" else "",
                onClick = if (state.currentArchive == null) onExportRachel else onSaveRachel,
            )
        }

        // 【自动保存】默认关（用户 2026-10-05："可以设计，但是默认关闭"）：
        // 开了之后"最后一次编辑 2 秒没再动"就自动 ⌘S；没导出过时仍然靠关闭提示兜底
        // ============================================
        // 【★ 文字改浅色（用户发截图："这行字改成浅色"）】CheckBox 的文字走框架 Text，
        // 默认吃 LocalColor（框架主题的**深色**正文）→ 在我们的深色玻璃上是一行黑字（截图里那行）。
        // 框架的 CheckBox 没有给"文字颜色"的参数，但 LocalColor 是公开的 CompositionLocal
        // （love.yinlin.compose.LocalColor，框架 Text 的取色链最后一环：color.takeOrElse{style
        // .takeOrElse{LocalColor.current}}）—— 包一层 CompositionLocalProvider 换成浅色，
        // 只影响这一行（勾选框的底/边/勾的配色不受影响 —— 它们不吃 LocalColor）。
        // ============================================
        androidx.compose.runtime.CompositionLocalProvider(
            love.yinlin.compose.LocalColor provides Palette.iconFg
        ) {
            CheckBox(
                checked = state.autoSave,
                onChecked = { state.setAutoSave(it) },
                text = "自动保存（编辑 2 秒后自动 ⌘S）",
            )
        }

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
                // 【缩短】原来是一长句（用户 2026-10-04："减少界面文字负担"）——
                // 详细步骤都在帮助页里（F1），这里只留"下一步做什么"四个字级别的提示
                "粘歌词到上面 → " + Shortcuts.hint("Alt+左键") + "点波形加字帧　（F1 帮助）",
                color = Palette.iconFg.copy(alpha = 0.5f),
                fontSize = Font.small
            )
        }
    }
    }   // GlassSurface 的内容
}
