// ============================================
// 【TunerScreen.kt】主界面：布局 + 焦点 + 60fps 时钟 + 打开音频
// 布局（按 2026-09-24 版，四条轨道用 weight 按比例分高度）：
//   传输条（一行）
//   控制条：混音条（🎹/🔊 音量+静音）+ 定调性 12 chip + 钢琴轨状态（一行）
//   ┌──────────┬──────────────────────────┐
//   │ 歌词列    │ 整幅预览（weight 0.45）    │
//   │ (280dp)  │ 细节波形（weight 1.6）     │
//   │          │ 钢琴卷帘（weight 1.9）     │
//   │          │ 变调关键帧（weight 0.55）  │
//   └──────────┴──────────────────────────┘
//   状态栏（一行）
// 高度分配的原理见四轨那段的注释：钢琴窗要装下两个八度（24 行），所以它比例最大。
// ============================================
package tuner.ui

// 借容器：Row/Column/Box/排列方式
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background

// 借状态与副作用
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect

// 借延迟（60fps 时钟用）
import kotlinx.coroutines.delay

// 借焦点与键盘
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.key.onPreviewKeyEvent
// 借指针事件（点轨道 = 把键盘焦点收回根节点）
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
// 字号统一走 Font 表（见 Typography.kt），这里不再直接用 .sp

// 借 Rachel 的文字与输入
import love.yinlin.compose.ui.text.Text

// 借键盘事件处理（KeyBindings 的 handleKeyEvent，文件包在 tuner.app 顶层）
import tuner.Constants
import tuner.app.handleKeyEvent
import tuner.app.TunerState

// 借 Swing 文件对话框（打开音频 / 加载 MOD）
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

// 借 File：MOD 对话框的起始目录要按"上次选过的父目录 / Constants.findModRoot()"来定
import java.io.File

// 借 UI 组件

// ============================================
// 【TunerScreen】主界面
// state 参数可以注入：默认自己 remember 一个（正常运行时），
// 测试里传一个预先载好音频的 state 进来就能离屏渲染截图（UiRenderTest）
// ============================================
@OptIn(ExperimentalComposeUiApi::class)   // onPointerEvent 是桌面实验 API，要显式声明使用
@Composable   // 标记这是个"可组合函数"（Compose 的积木）
fun TunerScreen(state: TunerState = remember { TunerState() }) {   // 主界面；state 可注入（测试用来离屏渲染）

    // 【焦点】根 Box 的焦点请求器（键盘事件收到根上）
    val focusRequester = remember { FocusRequester() }   // 焦点请求器：界面画完把键盘焦点收到根节点

    // ============================================
    // 【窗口圆角（MAC2）】把"框架裁剪内容用的圆角"（MacMaterials.windowCornerDp）按当前 density
    // 换算成像素，交给原生背板 —— 这样四个角才和内容一起是圆的（否则背板是方的，角上露出方尖角）。
    // ============================================
    val densityNow = androidx.compose.ui.platform.LocalDensity.current
    // 【★ 圆角只有一处真相】背板（原生）与内容（Compose）**必须用同一个圆角值**，
    // 否则就是用户看到的"两层圆角不匹配"（背板 20dp、内容方角 → 角上露出背板的一道边）✗
    // 全屏时两者一起变 0（macOS 全屏窗口是直角）——见 MacMaterials.cornerDpFor。
    // 【依赖里带上 currentCornerDp】最大化/还原时圆角会变（MacTopBar 同步），变了要重新通知一次
    androidx.compose.runtime.LaunchedEffect(densityNow, MacMaterials.currentCornerDp) {
        MacVibrancy.updateCornerRadius(with(densityNow) { MacMaterials.currentCornerDp.dp.toPx() })
    }

    // ============================================
    // 【启动参数 --open <文件> + 双击 .rachel（创新清单 4.2）】
    //   · 命令行（--open / 裸路径）：main() → StartupArgsHolder.args → 只做一次；
    //   · macOS 双击 .rachel：走 Apple 事件（Main.kt 注册的 OpenFilesHandler）→
    //     StartupArgsHolder 的【运行时队列】—— app 已开着时没有新进程、args 不变，
    //     所以要一条 Compose 状态的队列，这里监视它、有新请求就打开。
    //   · 两条路共用同一套判定：文件真的存在且是 .rachel 才开；否则只在状态栏说清楚（不弹窗）。
    // ============================================
    // 打开一个路径（两个来源共用：存在才开，否则状态栏说明）
    fun openFromPath(path: String) {
        if (tuner.app.StartupArgs.looksOpenable(path)) state.openRachel(path)
        else state.statusMessage = "文件打不开（不存在或不是 .rachel）：$path"
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val path = tuner.app.StartupArgs.openPath(tuner.app.StartupArgsHolder.args)
        if (path != null) openFromPath(path)
    }
    // 【运行时队列】key = 队列长度：OpenFilesHandler 入队后 size 变化 → 这里被唤醒 → 取走并打开
    // （不取走的话，同一条会留在线程里被反复开；读 size 就订阅了队列的变化）
    androidx.compose.runtime.LaunchedEffect(tuner.app.StartupArgsHolder.runtimeOpenFiles.size) {
        val paths = tuner.app.StartupArgsHolder.drainRuntimeOpenFiles()
        for (p in paths) openFromPath(p)
    }

    // 【歌词框焦点】true = 正在打字（全局快捷键让位）
    var lyricsFocused by remember { mutableStateOf(false) }   // 歌词框是否正在打字（true 时全局快捷键让位）

    // 【启动副作用】① 自动载入默认 FLAC（存在就载） ② 请求键盘焦点
    // 只在还没音频时自动载入 —— 测试注入的 state 已经载好了，不要再覆盖一遍
    LaunchedEffect(Unit) {   // 启动副作用：界面第一次画完时执行一次
        if (state.audio == null && Constants.DEFAULT_AUDIO.exists()) {   // 还没音频且默认素材存在 → 自动载入
            state.openAudio(Constants.DEFAULT_AUDIO.absolutePath)   // 后台解码（约 300ms，界面同时显示"处理中"）
        }
    }

    // 【60fps 时钟】每 16ms 推一次：播放线推进 + MIDI 触发
    LaunchedEffect(Unit) {   // 第二个启动副作用：60fps 时钟
        while (true) {   // 一直跑
            delay(Constants.TICK_MS)   // 等 16ms（≈60fps）
            state.tick()   // 推一次：播放线前进 + MIDI 触发
        }
    }

    // 【打开音频】Swing 文件对话框：必须弹在 AWT 的事件线程上（Swing 的规矩），
    // 选完回调 openAudio 走正常的载入流程
    val onOpenAudio: () -> Unit = {   // "打开音频"按钮的回调
        state.isLoading = true                       // 先给个"处理中"提示
        java.awt.EventQueue.invokeLater {            // invokeLater = 把这件事排进 AWT 事件队列
            val chooser = JFileChooser()   // Swing 的文件选择对话框
            // 只允许选音频文件（对话框里其他文件变灰）
            chooser.fileFilter = FileNameExtensionFilter("音频 (FLAC/WAV)", "flac", "wav")   // 只允许选音频文件
            val result = chooser.showOpenDialog(null)   // 弹出对话框，阻塞到用户选完
            state.isLoading = false                     // 用户取消/选完都要收掉提示
            if (result == JFileChooser.APPROVE_OPTION) {   // APPROVE_OPTION = 用户点了"打开"
                state.openAudio(chooser.selectedFile.absolutePath)   // 用户选好了 → 载入
            }
        }
    }

    // 【导入歌词/谱面】用户要求："可以直接打开 qrc 载入歌词"、"能解析茶舍音游数据格式并载入来微调"。
    // 按扩展名自动分派（.qrc / .lrc / .json 音游谱面 / .txt），解析在后台线程做（见 TunerState.openLyricsFile）。
    val onImportLyrics: () -> Unit = {   // "导入歌词"按钮的回调
        state.isLoading = true                       // 先给个"处理中"提示
        java.awt.EventQueue.invokeLater {            // Swing 对话框必须弹在 AWT 事件线程上
            val chooser = JFileChooser()
            chooser.fileFilter = FileNameExtensionFilter(
                "歌词/谱面 (QRC/LRC/JSON/TXT)",
                *tuner.lyrics.LyricsImport.extensions.toTypedArray(),
            )
            val result = chooser.showOpenDialog(null)
            state.isLoading = false
            if (result == JFileChooser.APPROVE_OPTION) {
                state.openLyricsFile(chooser.selectedFile.absolutePath)   // 后台解密/解析 → 装进工程
            }
        }
    }

    // 【加载 MOD】用户需求（2026-09-25）："我下了一个 mod 下来（文件夹 1201），直接加载 mod"。
    // Swing 的 FOLDER 选择对话框（DIRECTORIES_ONLY）：选完回调 openMod（后台加载）。
    // 【起始目录】用户 2026-10-03："对了，rongjin/Mods 里有 mod" —— MOD 都收在一个固定目录里，
    // 所以对话框不再从"进程工作目录"开局：优先落到**上次选过的 MOD 的父目录**（一眼看到所有兄弟 MOD），
    // 没选过就用 Constants.findModRoot()（家目录的 Mods/、工作目录的 Mods/）。
    var lastModDir by remember { mutableStateOf<File?>(null) }   // 上次选中的 MOD 所在目录（跨多次加载记住）
    val onOpenMod: () -> Unit = {   // "加载 MOD"按钮的回调
        state.isLoading = true
        java.awt.EventQueue.invokeLater {            // Swing 对话框必须弹在 AWT 事件线程上
            val chooser = JFileChooser()
            chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY   // 只允许选文件夹（MOD 是工作目录形态）
            chooser.dialogTitle = "选择 MOD 工作目录（含 .rachelres 资源的文件夹）"
            // 起始目录：上次的父目录 → Constants 找到的 MOD 根 → 都没有就交给 Swing 的默认行为
            (lastModDir ?: Constants.findModRoot())?.let { if (it.isDirectory) chooser.currentDirectory = it }
            val result = chooser.showOpenDialog(null)
            state.isLoading = false
            if (result == JFileChooser.APPROVE_OPTION) {
                // 记住"它的父目录"而不是它自己：下次打开能直接看到 1201 / 1252 这些兄弟目录
                lastModDir = chooser.selectedFile.parentFile ?: chooser.selectedFile
                state.openMod(chooser.selectedFile.absolutePath)   // 后台：伴奏 → LRC → 谱面预加载
            }
        }
    }

    // ============================================
    // 【打开 .rachel 工程】继续之前的工作：文件自带音频与打轴数据（自包含），
    // 打开后所有修改都保存回这个文件（用户 2026-10-05 的要求）。
    // ============================================
    val onOpenRachel: () -> Unit = {
        state.isLoading = true
        java.awt.EventQueue.invokeLater {
            val chooser = JFileChooser()
            chooser.fileSelectionMode = JFileChooser.FILES_ONLY
            chooser.dialogTitle = "打开 .rachel 工程（本程序导出的工程文件）"
            chooser.fileFilter = FileNameExtensionFilter("Rachel 工程 (*.rachel)", "rachel")
            (lastModDir ?: Constants.findModRoot())?.let { if (it.isDirectory) chooser.currentDirectory = it }
            val result = chooser.showOpenDialog(null)
            state.isLoading = false
            if (result == JFileChooser.APPROVE_OPTION) {
                lastModDir = chooser.selectedFile.parentFile
                state.openRachel(chooser.selectedFile.absolutePath)
            }
        }
    }

    // ============================================
    // 【导出为 .rachel…】第一次必须走这一步（MOD 目录只读）；之后它也当"另存为"用
    // ============================================
    val onExportRachel: () -> Unit = {
        java.awt.EventQueue.invokeLater {
            val chooser = JFileChooser()
            chooser.dialogTitle = "导出为 .rachel 工程"
            chooser.fileFilter = FileNameExtensionFilter("Rachel 工程 (*.rachel)", "rachel")
            // 默认文件名：歌名 → id → 工程；都取不到就叫 lyrics-tuner.rachel
            val base = (state.songName ?: state.songId ?: "lyrics-tuner").replace('/', '_')
            chooser.selectedFile = File("$base.rachel")
            (lastModDir ?: Constants.findModRoot())?.let { if (it.isDirectory) chooser.currentDirectory = it }
            val result = chooser.showSaveDialog(null)
            if (result == JFileChooser.APPROVE_OPTION) {
                // 用户可能没打 .rachel 后缀 → 补上（否则文件在系统里认不出来）
                var target = chooser.selectedFile
                if (target.extension != "rachel") target = File(target.parentFile, target.name + ".rachel")
                lastModDir = target.parentFile
                state.exportAsRachel(target)
            }
        }
    }

    // 【保存 ⌘/Ctrl+S】写回当前 .rachel（没导出过时状态栏会提示先导出）
    val onSaveRachel: () -> Unit = { state.saveRachel() }

    // ============================================
    // 【对话框回调登记】对话框属于界面层（Swing），而顶部菜单栏（Main.kt 装的 JMenuBar）
    // 与键盘都要用同一套"动作" —— 所以全部登记到状态上（见 TunerState 的"界面回调"说明）。
    // KeyBindings 只负责"按键 → 调用"，保持键盘处理不依赖 Swing。
    // ============================================
    state.exportDialog = onExportRachel          // 导出为 .rachel…（⇧⌘S / 菜单）
    state.openAudioDialog = onOpenAudio          // 打开音频…（⌘O / 菜单）
    state.openRachelDialog = onOpenRachel        // 打开 .rachel 工程…（菜单）
    state.openModDialog = onOpenMod              // 加载 MOD 文件夹…（菜单）
    state.importLyricsDialog = onImportLyrics    // 导入歌词/谱面…（菜单）
    // 【WAV 导出】按钮上那个"导出 WAV"没有对话框（直接导到工作目录）；菜单里走同一函数
    state.exportWavDialog = { state.exportMixToWav() }

    // 【帮助页】用户 2026-10-04："给所有的操作逻辑做一个帮助页，当然也放在顶栏。
    // 那一堆文字就可以去掉了。" —— 界面上的长提示都搬进 HelpPage.kt，
    // 这里在根布局之上盖一层（打开时才画，平时零开销）。

    // 【根布局】Box：收键盘焦点 + onPreviewKeyEvent（全局快捷键）
    Box(   // 根布局：收键盘焦点
        modifier = Modifier
            .fillMaxSize()
            // 根背景：mac 上给"玻璃板"浓度（背板模糊从这层透出来），其他平台原色
            .background(MacMaterials.chrome(Palette.laneBg))
            // ============================================
            // 【★ 内容与背板用同一条圆角（修"两层圆角不匹配"）】
            // 用户实测截图：角上有两层圆弧、边缘不重合 —— 因为背板（原生，20dp）与内容（Compose，方角）
            // 用了两套几何。现在内容也按 MacMaterials.currentCornerDp 裁：**圆角只有一处真相**，
            // 全屏时它和背板一起变成 0（macOS 全屏窗口本身是直角）。
            // ============================================
            .then(if (MacMaterials.onMac) Modifier.clipCurrentWindowCorner() else Modifier)
            .focusRequester(focusRequester)       // 焦点请求器挂上
            .focusable()                          // 可获得焦点（收键盘的前提）
            .onPreviewKeyEvent { event ->
                // 【全局快捷键】lyricsFocused = true 时在 KeyBindings 里让位
                handleKeyEvent(state, lyricsFocused, event)   // 全局快捷键（含 F1 帮助）
            }
    ) {
        Column(Modifier.fillMaxSize()) {   // 竖着排：传输条 / 主体 / 状态栏
            // ①【传输条】⏮ ▶/⏸ ⏭ | 倍速 | 时间 | 提示
            // ============================================
            // 【红框 = 一整块玻璃（MAC3"每个 box 要衔接好"）】
            // 原来传输条 / 混音行 / 工具行**各画各的半透明底** → 边界是色块突变，两层叠加处还更深，
            // 看上去是"三块板子摞着"。现在：**整块只画一层底**（这一层的 background），
            // 条与条之间用 **1px 发丝线**分隔（macOS 工具栏/侧栏就是这么做的：结构靠线，不靠色）。
            // ============================================
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MacMaterials.chrome(Palette.laneBg))   // ★ 红框唯一的一层底
            ) {
            TransportBar(state)   // ① 传输条

            // ①·五【控制条】左边混音（🎹钢琴 / 🔊伴奏 各自的音量+静音），右边定调性（12 个调）
            Hairline()   // 传输条 ↔ 混音行 之间的发丝线（衔接靠线，不靠色块突变）

            // 【为什么要单独一行】以前混音条挤在传输条那一行里，Row 会把超出的子元素【悄悄裁掉】——
            // 混音条整个看不见（测试用像素计数抓到的）。给它自己一行就再也不会被裁。
            // 【高度也跟着字体放大】用 Font.scaled(38)：紧凑（用户"界面布局要紧凑"）但不裁字
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(Font.scaled(38))            // 固定一行高（随字号一起缩放；原 40 → 紧凑）
                    .padding(horizontal = 8.dp),         // 紧凑：左右各 8dp（原 10）
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically   // 两组件都垂直居中
            ) {
                MixerStrip(state)                       // 左：两条线各自的音量/静音
                Box(Modifier.weight(1f))                // 中间弹性空隙：把调性推到右边
                KeySignatureStrip(state)                // 右：全曲调性（默认 C 调）
            }

            Hairline()   // 混音行 ↔ 工具行

            // ①·六【工具行】用户报"默认窗口再大一点，都要装不下了"：
            // 钢琴轨/导出/人声/谱图/阈值/自动功能以前全挤在调性那一行里，Row 会把
            // 超出的子元素【悄悄裁掉】（用户看不到按钮 = 功能"消失"）。给它们自己一行 +
            // 窗口加大到 1920×1080，两步一起解决。行里也有「八度 ±1」（整体八度偏移）。
            // ============================================
            // 【★ FlowRow 自动换行（用户："界面布局要紧凑，不是全屏的界面不拥挤"）】
            // 单行 Row 装不下时是【悄悄裁掉】（按钮消失 = 功能消失）；FlowRow 装不下时
            // **自动换到下一行** —— 窗口宽就一行（紧凑），窗口窄就两行（还是全看得见），
            // 任何窗口尺寸下按钮都不裁、功能不消失。高度交给内容（换行时自己长高）。
            // ============================================
            androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),   // 紧凑：左右 8dp（原 10）
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(2.dp),
            ) {
                ToolStrip(state)                        // 钢琴轨/导出/人声/谱图/阈值/自动功能/八度±1
            }

            }   // ← 红框 Column 到此结束（主体/状态栏在它外面）

            Hairline()   // 红框 ↔ 主体（这条线把"界面骨架"和"内容区"分开，正是绿框/红框的分界）

            // ②【主体】左歌词列 + 右轨道堆
            Row(Modifier.fillMaxWidth().weight(1f)) {   // ② 主体：左右两栏（weight 吃掉剩余高度）
                // 左：歌词面板（textbox + 生成字帧 + 逐字 chip）
                LyricsPanel(   // 左：歌词面板
                    state = state,
                    onOpenAudio = onOpenAudio,
                    onImportLyrics = onImportLyrics,   // 导入 .qrc / .lrc / 音游谱面
                    onOpenMod = onOpenMod,             // 加载 MOD 文件夹（伴奏+LRC+谱面一把载入）
                    onOpenRachel = onOpenRachel,       // 打开 .rachel 工程（继续之前的工作）
                    onExportRachel = onExportRachel,   // 导出为 .rachel…（第一次必须走这一步，也当另存为）
                    onSaveRachel = onSaveRachel,       // 保存（⌘/Ctrl+S）
                    // 【焦点让位】在歌词框里打字时，全局快捷键（空格/数字/字母键）要让位，
                    // 否则打字会顺手触发"播放/暂停"和"打音符"（这个回调以前根本没接，
                    // lyricsFocused 永远是 false —— 用户在歌词框里打字时快捷键一直在抢键）
                    onFocusChanged = { focused ->
                        lyricsFocused = focused                    // 打字时全局快捷键让位
                        state.onLyricsFocusChanged(focused)        // 状态栏说清楚"为什么没反应"
                    }
                )

                // 右：四条轨道上下叠（共用一个 Timeline）
                Column(   // 右：四条轨道上下叠
                    Modifier
                        .fillMaxHeight()
                        .weight(1f)
                        // 【点轨道 = 把键盘焦点收回根节点】用户实测报"键盘输入无效"：
                        // 在歌词框里打过字之后焦点一直在文本框里，而全局快捷键挂在根 Box 上，
                        // 再加上歌词框会让位，键盘就彻底没反应了。
                        // Initial 阶段（父 → 子）先抢焦点，不影响子节点自己的点击/拖动。
                        .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
                            focusRequester.requestFocus()   // 点轨道区域 = 我要用快捷键了
                        }
                ) {
                    // ============================================
                    // 【高度分配】四条轨道按 weight 分主体的高度。
                    // 用户要求"让钢琴窗能显示两个八度" —— 两个八度 = 24 行，
                    // 每行至少 12~13px 才看得清音名，所以钢琴窗的比例从 1.5 提到 1.9；
                    // 预览条让出一点（0.5→0.45），波形仍是最高那块（主工作区）。
                    // ============================================
                    OverviewStrip(state, Modifier.weight(0.45f))   // 整幅预览（略压一点）
                    WaveformView(state, Modifier.weight(1.6f))   // 细节波形（最高，主工作区）
                    PianoRollView(state, Modifier.weight(1.9f))   // 钢琴窗：两个八度 24 行 + 上下滚轮
                    PitchKeyframeTrack(state, Modifier.weight(0.55f))   // 变调关键帧轨
                }
            }

            // ③【状态栏】文件 · 采样率 · 时长 · 缩放 · 选中字帧 · 设备状态
            StatusBar(state)   // ③ 状态栏
        }

        // 【帮助页】盖在整个界面之上（打开时才画）。放这里 = 它在根 Box 的最后一个子节点，
        // 自然盖住下面所有内容，且不参与下面的布局（零开销）。
        if (state.showHelp) HelpOverlay(onClose = { state.toggleHelp() })

        // 【谱面检查浮层】同一个位置（最后一个子节点 = 自然盖住全部）；打开时才画（零开销）
        if (state.showChartCheck) ChartCheckPanel(state = state, onClose = { state.toggleChartCheck() })
    }

    // 【请求焦点】界面第一次画完就把键盘焦点收到根 Box
    LaunchedEffect(Unit) {   // 界面画完后
        focusRequester.requestFocus()   // 把键盘焦点收到根 Box（否则快捷键不响应）
    }

    // 【释放】界面销毁时关掉音频与合成器（不留后台线程/挂音）
    DisposableEffect(Unit) {   // 界面销毁时
        onDispose {   // 清理
            state.player?.close()   // 关播放器（释放输出线）
            state.noteSynth.close()   // 关 MIDI 合成器（不留挂音）
        }
    }
}

// ============================================
// 【StatusBar】状态栏：文件 · 采样率 · 时长 · 设备 · 选中字帧 · 加载中
// ============================================
@Composable
private fun StatusBar(state: TunerState) {   // 状态栏：状态消息 + 设备信息
    val audio = state.audio   // 音频（总帧数/采样率）
    val project = state.project   // 工程（字帧/音符/关键帧）
    // 选中字帧的对象（没选中就是 null）：?.let = 不为 null 才执行里面的
    val selected = project.selectedChar?.let { project.chars.getOrNull(it) }   // 当前选中的字帧对象（没选中就是 null）
    Row(   // 一行横排
        modifier = Modifier
            .fillMaxWidth()
            .height(Font.scaled(22))           // 状态栏固定高（22dp；原 24 → 紧凑）
            .background(MacMaterials.chrome(Palette.laneBg))   // 状态栏：玻璃板浓度（mac 上透出背板）
            .padding(horizontal = 8.dp),      // 左右各 8dp（原 10 → 紧凑）
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically   // 内容垂直居中
    ) {
        // 【状态消息】载入结果/错误/操作反馈
        Text(   // 状态消息（左，占满中间）
            // 状态消息 + 加载中尾巴（isLoading = 解码进行中）
            text = state.statusMessage + if (state.isLoading) " （处理中…）" else "",
            color = Palette.iconFg.copy(alpha = 0.85f),
            fontSize = Font.small,
            modifier = Modifier.weight(1f)     // 占满中间空隙，把设备状态推到右边
        )
        // 【设备状态】静音时钟 / MIDI 试听
        // 【设备状态】输出线实况（采样率/位深/缓冲）+ 试听开关 + 当前八度
        val device = buildString {                     // buildString = 拼字符串的小工具
            if (audio != null) {   // 已载入 → 显示输出线 + 试听开关
                val pl = state.player   // 播放器（读输出线实况）
                // 没有真实输出线 = 静音时钟模式；有则显示采样率/位深/缓冲毫秒
                append(if (pl?.silentMode == true) "静音时钟" else "输出 ${pl?.lineInfo ?: "-"}")   // 静音时钟 or 采样率/位深/缓冲
                append(if (state.noteSynth.available) " · 试听开" else " · 试听关")   // MIDI 是否可用   // 试听开/关
            } else {   // 没载入
                append("未载入音频")                       // 空态提示
            }
            // 【工程文件】用户要求"之后所有修改都在该 rachel 文件的基础上" —— 所以要一眼看到
            // 当前保存目标是谁、有没有未保存的改动（● = 脏；"未导出" = 还没导出过 .rachel）
            append(" · 工程 " + (state.currentArchive?.name ?: "未导出"))
            if (state.archiveDirty) append(" ●")
            append(" · 八度 C${state.octave}")     // 钢琴卷帘当前八度
        }
        Text(   // 设备信息（右）
            // 【等宽】这里的"缓冲85ms"每帧都在变 —— 比例字体下整串会左右抖（和传输条时间同一个病）
            text = device,
            color = Palette.iconFg.copy(alpha = 0.6f),   // 比状态消息再淡一点（次要信息）
            fontSize = Font.small,
            fontFamily = Font.mono
        )
    }

}
// ============================================
// 【Hairline】1px 发丝分隔线（MAC3：红框"每个 box 要衔接好"）
// 为什么不用"两块不同浓度的底色"来分隔：半透明底色相邻会出现色块突变，叠加处还更深（三道杠）✗
// 一条很淡的线就够 —— macOS 的工具栏/侧栏也是这么做的。
// ============================================
@androidx.compose.runtime.Composable
private fun Hairline() {
    androidx.compose.foundation.layout.Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(tuner.ui.MacMaterials.separator)
    )
}

// ============================================
// 【clipCurrentWindowCorner】按"当前窗口圆角"裁内容（见 MacMaterials.currentCornerDp 的说明）
// 抽成一个扩展函数：读 density 需要 @Composable 上下文，写在 modifier 链里会很难读。
// ============================================
@androidx.compose.runtime.Composable
private fun Modifier.clipCurrentWindowCorner(): Modifier {
    val d = androidx.compose.ui.platform.LocalDensity.current
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(
        with(d) { tuner.ui.MacMaterials.currentCornerDp.dp.toPx() }
    )
    return this.clip(shape)
}
