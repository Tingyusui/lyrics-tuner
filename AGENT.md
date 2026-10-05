# AGENT.md · lyrics-tuner 开发工作指南

> 本文件写给**接下来接手这个项目的 AI（或人）**：读一遍就能动手改代码，不踩已知的坑。
> 目标是让"high 推理"级别的模型也能胜任日常开发 —— 规则都在这里，细节指向具体文件里的注释。
> 更深的"为什么"看 [docs/工程大纲.md](docs/工程大纲.md)；用户可见行为看 [README.md](README.md)。

## 1. 项目是什么（30 秒版）

桌面端**歌词打轴器**：给一首歌（FLAC/WAV）把歌词逐字钉到时间轴上，给每个字填简谱（1-7+八度点），
按调性换算成绝对音高，在钢琴窗显示、播放时发声，最后可一键导出"伴奏+钢琴"混好的 WAV。

技术栈：Kotlin 2.4.0-Beta2 + Compose Multiplatform 1.11.0-rc01 + **Rachel 3.6.1**（`love.yinlin.*`），
单模块 KMP 工程（只有 `desktopMain`），构建见 `build.gradle.kts`，跑测试/启动一律用 `./run.sh`。

## 2. 铁律（违反任何一条都会出问题，按优先级排）

### 2.1 代码风格（用户明确要求，不许打折）
- **每一行代码都要有中文注释，且注释要讲"为什么"**，不是复述代码在做什么。
- 文档、状态栏文案、测试输出全部中文。这是本项目的"牌子"，不是可选风格。

### 2.2 数据模型的核心不变式（`model/Project.kt`，改模型前必读）
- **时间单位是"帧"（`Long`，采样帧），永远不用秒/浮点时间。** 换算只走
  `Constants.msToFrames/usToFrames/framesToMs`（40kHz 下 1ms=40 帧）。
- **字帧是字帧！文字和字帧不绑定**（用户原话）：`CharFrame` 只有时间+简谱，**没有 text 字段**；
  第 i 个槽显示什么字 = `project.lyricTextAt(i)` 实时取。改歌词不动任何时间；删槽不动任何时间。
- **删除 = 只删那一个，后面整体前移一位（时间不动）**；插入 = 按时间顺序插进列表。
- 顺序不变式（`orderViolation()`）：已打轴的字帧必须是从前到后的前缀、时间递增、未打轴 = -1。
  每次编辑后调 `checkOrder()`，测试会随机轰炸验证。
- `CharFrame`/`TunerProject` 的所有字段都是 **Compose 快照状态**（`mutableStateOf`/`mutableStateListOf`），
  否则"改了数据界面不重画"（用户报过两次的 bug）。别改回普通 var/MutableList。

### 2.3 乐理：简谱是首调（`Project.jianpuToMidiPitch`）
- 简谱 `1..7` 是**音级**，不含绝对音高；绝对音高 = 主音(调性) + 音级半音数 + 12×八度点。
- `jianpuToMidiPitch(jianpu, octave, key)` 是**唯一**换算入口（播放、试听、钢琴窗、烘焙全走它）。
- **`key` 参数故意不给默认值**：漏传会悄悄按 C 调算错。凡"漏了必错且无报错"的参数都不给默认值。
- 调性 `key` ∈ 0..11 主音半音数；换调 = 全曲简谱同时移调。钢琴窗行名永远显示**绝对音高**。

### 2.4 交互语义（用户 2026-09-24 定死，别按"直觉"改回去）
- **两个自动功能（捕捉字头 / 自动填谱）用"当前谱图阈值"当能量门限**（默认 80%）：
  用户明确要求过（他把阈值调到 80% 才看得清旋律，说明 80% 以下基本是底噪）。
  阈值拉高会让起音判定偏晚约 30ms（阈值 10% 时是 4~9ms）—— 这是已知取舍，别再"优化"回去。
- **捕捉字头"铺稿"必须按段分配名额、段内等距吸附最近起音**（第二十三/二十四轮定，别改回去）：
  · 绝不能"按强度挑最强起音"：副歌最响，最强起音全堆在副歌 → 第一个字帧铺到一分钟后
    （用户报障"第一个字帧生成到了一分钟后！我点的是 20 秒！"）。
  · 也绝不能"拿整首当一段按时间等宽划格"：间奏那十几秒也会分到名额（字帧铺到间奏上）、
    后半段被摊薄（用户报障"整首歌你只覆盖了前半段，后半段都没有"）。
  · 正确做法（`AutoTune.pickEvenly`）：先按"间隔 > 4 秒"切成段（前奏/间奏天然分段），
    **名额按每段的起音个数按比例分配**；段内在时间上**等距取目标时刻**，
    每个目标**吸附到离它最近的起音**（距离打平取更响的）。
    ★ "取最近"而不是"段内最强"：取最强会让字帧在格内往后漂半格，
    实测 22.31 秒的第一句被铺到 23.83 秒（晚 1.5 秒）。
- **跳过前奏 = 只砍掉起点之前的部分，后面全部保留**（`AutoTune.trimToVocalStart`）：
  从前往后找第一段"够厚"的（段内起音个数 ≥ 4；前奏的零星伴奏凑不满），
  从它的起点一直保留到最后一个起音 —— 主歌/副歌被间奏切成几段都照留。
  ★ 别写回"取最长且最早的那一段"：那会把间奏之后的后半首整段丢掉（实测 257 个起音被丢）。
- **降阈值要盯"早期就有起音"**：数量够还不够 —— 起音可能全堆在副歌。全曲前 25%
  （且不早于 30 秒）内没有起音就继续降阈值（直到 12%）。播放条停在 1s~55% 处时，
  起音只从它之后找（用户先定位到开唱处再点捕捉，起点绝不跑偏）。
- **自动测调性**走 Krumhansl-Schmuckler（12 维音级分布 × 24 个调性模板的皮尔逊相关），
  大小调都返回**主音**（保证"简谱 1 = 主音"）；音级分布必须统计**所有超过门限的局部峰**，
  只取最强格会在和弦上退化（曾被错判成 E 调，有测试守着）。
- **整体八度偏移（transposeAllOctaves ±1）**：所有**已填简谱**的字帧的八度点同时 ±1
  （各自夹 ±JIANPU_OCTAVE_MAX、没填简谱/休止符跳过）。与调性互补：调性 = 按主音重算数字
  （首调），整体八度 = 数字不变、每个音整体平移一个八度。工具行「八度 −1/+1」chip。
- **鼠标要按"小房子 / 波形区"两带来分**（第十六轮定，第二十三轮微调，别按直觉改回去）：
  · 轨道上/下沿的**小房子**（竖线处那个小方框）= 字帧的操作区 → 拖动**整体移动**；
    **主修饰键+单击**小房子 = 只选中（播放条一动不动）
    ★ 主修饰键 = **macOS 的 ⌘ / Win-Linux 的 Ctrl**（用户 2026-10-05 指出 mac 的修饰键语义不同）：
      mac 上 `Control+左键` 会被系统翻成**右键**，而本工程右键 = 删除字帧 —— 所以 mac 上"只选中"必须按 `⌘+单击`，
      并且 **Control 在 mac 上整路让位**（Control+字母是 mac 的 Emacs 式光标键）。判定集中在 `app/Shortcuts.kt`。
  · **单击（任何位置）= 无条件定位播放条**；如果正好点在字帧的小房子上 → **顺带选中**
    （用户为"单击改不了播放条"报障过三次，定位必须无条件成立，这是硬规则）
  · 中间的**波形区**（含字帧之间的时值段）= 时间轴 → 拖动**擦洗**
  · 字帧**左右边缘** 6px = 改边界；**右键**（时值内任意位置）= 删除
  · 单击的命中半径 = `min(字形半宽, 与邻居竖线间距的 30%)` —— 30% 而不是 50%：
    半径取间距一半时相邻命中区**刚好相接、仍无空隙**，点两个房子的正中间照样被吞成选中
    （用户报障"我点的是没有房子的区域！你依旧不改播放条的位置！"的真根因）。
  原因：导入 QRC/谱面后字帧首尾相接，光靠 x 分不出字帧与空白，按 y 分带才能让两个高频操作共存
  （回归测试 `clickSeeksThroughDenseCharFrames`、`SmokeTest.test36`）。
- **音符结尾自动刷新（「结尾吸附」）**：非最后一个音符 → 结尾 = 下一个音符的起点；
  mel 主频提前断掉（开始后 ≥ 120ms、静默 ≥ 80ms）的按断点提前结束；最后一个不动。
  ★ 性能规矩：每列主频由 `AutoTune.dominantPitchPerColumn` **一次全曲扫描**算好，
  之后线性查表 —— 别改回"逐字帧重扫谱图"（成本高一个数量级）。
- **八度连续性检测**：填谱后自动查"比前后邻居**同时**高/低 ≥ 一个八度且同方向"的孤立音
  （`AutoTune.detectOctaveJumps`，只提示不改 —— 人声旋律单侧大跳正常，两侧都偏才是八度标错）。
- **LRC 行级时间 + 逐句铺稿**：`.lrc` 每行时间存 `ImportedLyrics.lineStartsMs`（多时间标签
  的行按标签数展开成多行）→ `TunerState.lyricLineStarts`；有行参考时「捕捉字头」走
  **逐句铺稿**（每句槽数 = 该句字数、句内铺在 [行起点, 下一行起点) 并吸附最近起音），
  行数对不上时退回纯起音路径。见 `AutoTune.distributeByLines`。
- ★ **工程文件 `.rachel`（导入 → 导出 → 保存，2026-10-05 用户要求）**：
  · **MOD 文件夹只读**：程序**从不**往里写。第一次必须「导出为 .rachel」，之后 `⌘/Ctrl+S` 保存到那个文件；
  · 打包器 `lyrics/RachelPackager.kt`：媒体槽位（audio/accompaniment/config/lyrics/rhyme/background/record）
    **原样保留**（字节级搬，不改），`animation`/`video` 不装（几十 MB、打轴用不到）；
  · ★ **打轴结果放自开的 `tuner` 槽位**（`model/TunerFile.kt`，手写 JSON、`schemaVersion` 管兼容）——
    **不要**塞进生态的 `record`：实测那是**唱片图 WebP**，占了会让 ylcs 当图片读；
  · 写入是读取的**严格逆过程**（填充字节写 0，可复现），有回写往返测试守着：
    真实 `base.rachel`（64MB）读出来再写一遍、读回去逐槽位字节必须一致；
  · 状态层三个字段：`currentArchive`（保存目标）/`archiveDirty`（界面 ● ）/`mediaSourceDir`+`mediaFiles`（媒体来源）；
    **打开音频与打开 MOD 都必须记媒体来源** —— 否则导出的 `.rachel` 缺音频槽位、以后打不开（实测踩过）；
  · ★ **BASE 五项必须齐全 + rhyme 必打**（用户 2026-10-05："base 五项当然要齐全，此外动态歌词
    （也叫音游配置）也当然要打包进去"）：缺的 BASE 槽位**生成占位**（config=官方 MusicInfo 形状、
    lyrics=LRC、record=方形 512 封面、background=9:16 的 720×1280，见 `lyrics/PlaceholderArt.kt`）；
    **rhyme = 我们的打轴结果按生态格式写出**（`lyrics/RhymeLyricsWriter.kt`，与官方
    `RhymeLyricsParser.scaleToJianpu` 互逆：简谱 1..7→scale、高八度点→+7、低八度点→+14、
    一字多音→Slur 数组；没填简谱/休止不写 scale；没打轴的行不进谱面）。
    rhyme 分行全靠**歌词原文**（`lyricsText` 存在 tuner 槽位里）逐行 parseLyrics 分组；
    有"逐行槽数之和 == 字帧槽总数"的分组自检（不一致就改按时间间隙分行，防丢音 —— 实测踩过：
    行内游标没推进导致 379 个音写出 377 个）；
  · ★ **撤回/重做 = 快照栈**（`app/EditHistory.kt`，⌘Z / ⇧⌘Z）：每个编辑操作**在改动之前**调
    `pushUndo("干了什么")`；**快照必须深拷贝** —— `CharFrame`/`PitchKeyframe` 的字段是
    `var … by mutableStateOf`（可变）且不是 data class，浅拷贝会让历史跟着工程一起变（实测踩过）。
    新增编辑操作时别忘了补 `pushUndo`，并在 `UndoRedoTest` 里加一条"这类编辑能撤回"。
  · ★ **不做"有风险的想法"（用户 2026-10-05 决定）**：云同步/在线谱面分享、自动下载 MOD 与谱面、
    内嵌 AI 分离/识别模型、改写用户 MOD 目录 —— 这四类都**不实现**（理由：隐私与版权、外部依赖、
    体积与许可证、破坏"MOD 只读来源"这条铁规矩）。详见 `docs/创新建议.md` 第 5 节（决策记录）。
  · ★ **关软件前必须有保存提示**（用户："最重要的应该是关闭软件要有保存提示"）：
    框架的关闭只有一条路（标题栏关闭按钮 → onExit），在 `TopBar` 覆写里把 onExit 包一层
    `ui/CloseGuard.kt`（样式仍用框架默认栏 DefaultTopBar，一个像素没改）；
    Swing 对话框在 EDT 上直接弹（TopBar 点击就在 EDT）；判定是纯函数（`CloseGuard.plan`，可单测）；
  · ★ **macOS 液态玻璃（分支专属）**：真玻璃 = 窗口背板（AppKit `NSGlassEffectView` /
    `NSVisualEffectView` + `blendingMode = behindWindow`，走 JNA，见 `ui/MacVibrancy.kt`）
    + Compose 侧半透明 scrim（`ui/MacMaterials.kt`：轨道 0.86 / 侧栏 0.72 / 工具条 0.55）
    + 高光边/圆角/阴影（`ui/GlassSurface.kt`）。**不许在 master 加 JNA/玻璃**（用户："master 分支不用做"）。
    ★ **框架自己还有一层不透明的窗口底色**（`Theme.kt`: `background ?: colorTheme.background`，画在圆角裁剪内）——
    mac 上必须 `override val background = Color.Transparent`（框架开成 protected open），否则玻璃被整块盖住
    （现象：只有圆角缝里看得见玻璃）。守卫：`MacGlassTransparencyTest.frameworkWindowBackgroundIsTransparentOnMac`。
    ★ **半透明会叠加**：单层浓度合适 ≠ 最终透明（0.86 叠 0.86 ≈ 0.98 = 看起来不透明，用户实测报障的根因）；
    按"最终叠加结果"定浓度，"画在底之上的一层"用更淡的 tint；改完跑 `MacGlassTransparencyTest`
    （两种背景渲染两遍、逐像素比：换背景不变的像素 = 被不透明元素盖住）当守卫。
    三个实测坑（改这块前必读）：① JNA `Pointer.NULL` 就是 Java null（空指针用 `Pointer.createConstant(0)`）；
    ② AppKit 碰视图层级必须在主线程（AWT-EventQueue 里直接 addSubview 会崩；GCD 主队列在 JBR 下不触发，
    用 `performSelectorOnMainThread:`）；③ 加完子视图还要 `insertSublayer:below:` 把背板排到画布层下面，
    否则玻璃盖在界面上（启动日志会自查图层树）。
  · **自动保存默认关**（用户："可以设计，但是默认关闭"）：`TunerState.autoSave` 默认 false，
    开了之后"最后一次编辑 2 秒没再动"自动 ⌘S（去抖，重写 120MB 归档不能每次编辑都来）。
- **加载 MOD（ModLoader + openMod）**：工作目录形态的 `.rachelres` 只是槽位名、内容是
  原始字节（不是加密容器、不是 ZIP，不要去解 v5 二进制 —— 那是 `.rachel` 归档的形态）。
  槽位：config=MusicInfo JSON、accompaniment=伴奏音频、lyrics=LRC 行时间、
  **rhyme=琴韵谱面 → 直接预加载字帧**（用户要求"直接预加载上去"）；
  record/background/animation/video 不消费（报进状态栏）。
  ★ **长音 ≠ 一字多音**（用户指正）：中括号里**前后相同的音阶**（`[3,3]`、`[5,5,5]`）
  表示**长音**（一个音拖长）→ 当**完整单音**处理：一个字帧、简谱 = 那个音、吃下整段时长、
  **歌词不加连字符**。只有音阶**不同**的 Slur（`[5,6,7]`）才拆帧 + 补 '-'。
  （读错的代价：1201 第一行"透"的 `[3,3]` 被拆成 2 槽 + 补 '-' → 后面所有字错位一格。）
  ★ 谱面时间语义（实测 1201 更正，别改回去）：`end` = 该音结束时刻相对**行起点**的偏移
  （第 i 个音 start = lineStart + end(i-1)）——不是"累积时长"（累积会把 1201 第一行行尾
  算到 39.5s；行内偏移 = 27.53s，与 LRC 下一行 27.34s 吻合，有 ModLoadTest 守着）。
  ★ **FLAC 解码 ffmpeg 优先**（jflac 1.5.2 对某些 FLAC——如 1252 原曲——稳定死循环，
    ffmpeg 对同一文件零错误；PATH 找不到 ffmpeg 才退回 jflac 子进程，120 秒强杀绝不无限等）；
    loadAudio 的位深 = **源位深、一条流走到黑**（别加 16→24→32 重试循环）；
    LoadedAudio 永远归一成 PCM_SIGNED 16bit（24bit 输出线在部分 Linux 混音器上是噪音/单声道的根源）。
    ★ 诊断教训：`cmd | head; echo $?` 的 $? 是 head 的退出码不是 java 的 —— 验证子进程
    类命令要看 java 自己的退出码，别被管道骗了（1252 排查时被它带偏一整轮）。
  ★ 音频三级回退（用户点名"显然音频要 audio"）：audio.rachelres → **base.rachel 归档里的
  audio 槽位**（`RachelArchive` v5 读取器：Int 大端 + LengthString + 65KB 块插 1 随机字节，
  storedLength = dataLength + floor(dataLength/65536)）→ accompaniment（伴奏，最后退路）。
  部署形态的 MOD（如 1201）没有 audio.rachelres，原曲就在 base.rachel 里；
  从归档解出的字节写临时文件再走 AudioSystem SPI 解码（deleteOnExit）。
- **纯人声（audioMode：mix/vocal/accomp）**：原曲 − 伴奏 = 人声（`VocalIsolator`，纯函数）。
  ★ 三条实测规矩（别改回去，每条都踩过坑）：
  ① 对齐判据用**归一化互相关**（差值平方和会被振幅差带偏——2 倍响的伴奏实测挑错 546 帧）；
    遍历从 0 开始向两边扩展（纯周期信号的整数周期等值 + 粗搜格点可能不含 0）；
  ② 增益匹配用 **50ms 块 RMS 比值的 25 分位数**（人声是间歇的；整轨 RMS 被人声抬高，
    实测 gain=1.41 应 1.0 → 过减）；
  ③ 采样越界**返回 0 绝不 coerceIn 夹取**（夹取拿边界采样来减，实测前 25ms 残差 0.079）。
  谱图跟着 audioMode 重算（人声谱干净，阈值不必卡 80%）；试听/播放跟着 audioMode 走。
  ★ 异步回填块里 statusMessage 要**先赋值再跑可能失败的后续**（runCatching 包住）——
  否则中途异常会把状态栏永远卡在"正在处理…"（实测踩过）。
- 选中后的编辑目标：数字键=简谱、↑↓=八度点、主修饰键+←→=微调（0.5ms；加 Shift=10ms，见 `Constants.NUDGE_*`）、Delete=删。
  （主修饰键 = macOS 的 ⌘ / Win-Linux 的 Ctrl —— 见 `app/Shortcuts.kt`）
- `←/→`=环形切换选中（**不动播放条**，只滚视图）、`Home/End`=首尾、`Tab`=跳转选中（会 seek）、⏮⏭ chip=跳。
- 暂停时若选中了已打轴的字帧 → 播放条回到它起点（`playPause` 里）。
- **播放中编辑字帧 → 自动暂停 + 立刻重渲钢琴轨**（`PianoBaker.invalidate()` → `pauseForPianoEdit()`，不动播放线）。
- 钢琴窗**只显示不能键盘输入**；点钢琴窗里的块 = 选中对应槽（"跳"类入口，和 chip 一致，会 seek）。
- 歌词框聚焦时全局快捷键**全部让位**（包括 ⌘/Ctrl+A/C/V）；主修饰键+字母永远不消费（保险丝）；
  **macOS 上 Control+任何键也不消费**（那是系统的按词移动/Emacs 光标键）——判定在 `Shortcuts.shouldYieldToSystem`。
- **窗口默认最大化**（用户 2026-10-03 要求："任何平台都改成默认全屏，就是屏幕全填充，不一定要进到
  那个特殊的全屏状态"）：启动时 `controller.toggleMaximize()`（`Main.kt` 的 `BeginContent`，**先等一帧**
  再切 —— 框架的 `Fixup.swingWindowMaximizeBounds` 要先设好 `maximizedBounds`，否则 Windows 上最大化
  会盖住任务栏）。★ **不要改成 `WindowPlacement.Fullscreen`**：独占全屏会盖掉任务栏，而本工程没有
  任何"退出全屏"的快捷键，用户进去就出不来。`Constants.WINDOW_*` 现在的身份是
  "设计基准 / 还原尺寸 / 兜底尺寸"，且都必须过 `Constants.fitToScreen` 夹进屏幕工作区
  （否则 1366×768 的笔记本上一还原就是"比屏幕还大、标题栏够不着"的窗口）。冒烟项 S54。
- **标题栏分平台（本分支）**：macOS 走 `ui/MacTopBar.kt`（红黄绿圆点：12dp、间距 8dp、
  第一个圆心离左边缘 20dp、**悬停才浮现** `× − ⤢`、**失焦变灰**、标题居中），
  Windows/Linux 走 `DefaultTopBar`。分叉在 `Main.kt` 的 `TopBar` 覆写，判据
  `Platform.contains(Platform.MacOS)`。冒烟项 S59，测试 `MacTopBarTest`（3 条）。
  ★ **别再试图拿"系统原生"交通灯**（除非上游改）：Rachel 把
  `undecorated = true, transparent = true` 写死在 `PlatformApplication.desktop.kt` 里
  （上游 main 也只是换成新 API `WindowDecoration.Undecorated()`），AWT/Compose 都没有
  "无边框窗口 + 原生红黄绿"的开关（JBR 的 `apple.awt.fullWindowContent` 只对有装饰的窗口生效）。
  ✅ **真原生已经验证走通**（不改上游）：自己建窗口（`WindowDecoration.SystemDefault`）+ 内容走
  框架的 `ComposedLayout`，硬证据 `window.isUndecorated = false`；开关是
  `-Ptuner.nativeDecoration=true`（默认关）。代价（托盘/深链/收尾/标题栏高度/实验 API）
  见 `docs/macos-native-window.md`。另一条更"正统"的路是让上游把 `decoration` 开放成可覆写属性。
  ⚠️ 本分支是实验场；master 上三平台统一用框架默认栏（用户 2026-10-04 决定）。
- **应用图标**：`Main.kt` 里 `override val icon = Res.drawable.app_icon`。**不覆写的话框架会给
  `Icons.ComposeMultiplatform`** —— 也就是标题栏和 Dock 上显示的是 Compose 官方 logo（改之前就是这样）。
  macOS 的 Dock 图标还要用 `java.awt.Taskbar` 单独设一次（"窗口图标" ≠ "Dock 图标"），见 `Main.kt` 的
  `setDockIconOnMac`。冒烟项 S55。

### 2.5 导入 / 谱图（第十五轮新增，改动前必读）
- **文字与字帧按下标对应**，所以导入时"**每个字都带时间才建字帧**"；只有部分字有时间时
  只载歌词并在状态栏说明（硬建会让后面所有字错位）。导入是**重建**语义（覆盖旧字帧，状态栏报清）。
- **一字多音（"啊——"/音游 Slur）**：一个字占 N 个槽，靠 `LyricChar.noteSlots` +
  `TunerProject.lyricCharIndexAt()` 把槽映射回字；**歌词文本里要有连字符**（`穿--`），
  否则槽数与字数不符、文字错位。加新的导入格式时务必守住这条。
- **QRC 里的 `- — ～ ~` 必须换成 `·`**：本工程把这四个字符当连字符，原样带进来会让前一个字
  白多占一个槽（QrcLyricsParser 里已处理，别删那段）。
- **谱图（Spectrogram）只是可视化辅助**，不参与任何判定/发声；它异步算（后台 FFT），
  算好之前 `spectrogram == null`，UI 必须容忍。
- 移植上游代码要注意**语法版本**：茶舍 main 用了 Kotlin 2.5 的实验"集合字面量"（`[...]`），
  本工程 2.4 要改写成 `intArrayOf(...)`（数值一字不能动）。

### 2.6 工程规矩
- **每实现一个功能/修一个 bug → 在 `docs/冒烟测试清单.md` 加一行冒烟项**（机器检查：`SmokeTest.smokeChecklistIsInSync` 会核对表里的测试名真实存在）。改了测试数量要同步 README/工程大纲里的数字。
- **能力探测必须"真做一次"**（如 `PianoRenderer.availableInProcess` 真开流），只查 Class.forName 会误报。
- 不许硬编码绝对路径（`/home/...`、`C:\...`）和魔法数（采样率等 → `Constants`）；有测试守着。
- **改完手势/键位/渲染类代码要提醒用户重启 app**：Compose Hot Reload 不替换 `pointerInput` 协程、不传 jvmArgs。
- **app 运行时不许 `clean`**（懒加载类会 NoClassDefFoundError，README 有真实事故）。
  ★ **跑测试/构建也一样**：Gradle 会重编译并重写 `build/libs` 下的 jar，正在跑的 app 去懒加载该类时就炸
  （2026-10-03 实测：一边开着 app 一边跑全量测试 → 用户点「提取纯人声」抛 `NoClassDefFoundError: tuner/audio/VocalIsolator`）。
  现在 `CrashGuard.diagnoseStaleClasses` 会把这种错翻译成"重启 app 即可，代码没坏"（状态栏 + crash.log 都有）。
  **要在 app 开着的时候改代码，就改完立刻重启它。**
- 全平台（Win/mac/Linux）适配是硬要求：路径用 `File`、系统差异进 `build.gradle.kts`/`run.sh`。
- **Compose 资源（应用图标）**：图片放 `src/desktopMain/composeResources/drawable/`，
  配置在 `build.gradle.kts` 的 `compose.resources { … }`，**三条都不能省**：
  · `packageOfResClass = "tuner.resources"` —— 不写包名会跟着**工程名**漂（改工程名 → 所有 import 断）；
  · `generateResClass = always` —— 默认的 `auto` 在本工程**判定为不生成**（Res 类不存在，
    所有 `import tuner.resources.Res` 一起 Unresolved reference；这个坑踩过）；
  · `publicResClass = true` —— 否则 desktopMain 之外的代码（测试）用不了 Res。
  桌面端还要显式依赖 `implementation(compose.components.resources)`（离线缓存里有，别去联网下别的版本）。

## 3. 架构与文件地图（改什么去哪个文件）

```
src/desktopMain/kotlin/tuner/
├── Main.kt                   Rachel 入口（LazyReference + PlatformApplication，固定写法，别动）
├── Constants.kt              全部魔法数（窗口/吸附/步长/采样率…）。调参只改这里
├── model/                    ★ 纯逻辑层（无 UI、无音频，直接单测）
│   ├── Project.kt            字帧/歌词/调性/简谱换算/顺序不变式/槽→字映射（核心，改前必读 2.2/2.3）
│   └── Timeline.kt           视窗换算：帧↔像素、缩放锚定、平移夹取
├── lyrics/                   ★ 歌词/谱面导入层（纯逻辑，不需要音频与界面）
│   ├── LyricsImport.kt       统一入口 + ImportedLyrics/ImportedChar 模型（按扩展名分派）
│   ├── QrcDecrypter.kt       QRC 解密（逐位移植茶舍；XOR + 3DES-EDE + zlib）
│   ├── QrcLyricsParser.kt    QRC 的 XML → 逐字时间（含连字符冲突处理）
│   ├── LrcLyricsParser.kt    LRC → 只载歌词文本（它没有逐字时间）
│   ├── RhymeLyricsParser.kt  茶舍音游谱面 RhymeLyricsConfig → 时间+简谱+滑音
│   ├── RachelArchive.kt      `.rachel` v5 归档的**读 + 写**（打包/解包的唯一实现）
│   └── RachelPackager.kt     ★工程文件打包/解包：媒体槽位原样保留 + `tuner` 槽位放打轴结果
├── audio/                    ★ 音频层（Java Sound；不碰 Compose UI）
│   ├── FlacLoader.kt         FLAC/WAV → PCM。★ FLAC 走三级解码：ffmpeg → afconvert(macOS 自带)
│   │                         → jflac 子进程；WAV 走 AudioSystem 原生读。全曲常驻内存，30 分钟上限
│   ├── WaveformPeaks.kt      峰值金字塔（画波形数据源，任意缩放流畅）
│   ├── Spectrogram.kt        旋律谱图：自写 radix-2 FFT + 对数频率分箱（钢琴窗衬底）
│   ├── AudioPlayer.kt        播放引擎：写线程+游标（内容绝不靠墙钟！）+ 混入烘焙钢琴轨
│   ├── NoteSynth.kt          Gervill 实时 MIDI 兜底（延迟补偿、CC7/静音、试听）
│   ├── PianoRenderer.kt      钢琴离线渲染（Gervill 拉模式，反射+校准+子 JVM 兜底）
│   ├── PianoRenderCli.kt     子 JVM 渲染入口（协议：文本请求 → 裸 PCM）
│   └── WavWriter.kt          写标准 16bit WAV（导出用）
├── app/                      ★ 状态与命令层（单一数据源）
│   ├── TunerState.kt         单一数据源外观：状态字段 + 载入/播放/编辑/导入命令
│   ├── PianoBaker.kt         钢琴轨烘焙状态机（失效→去抖400ms→后台渲→装轨；TunerState 的专职协作者）
│   ├── NativeMenuBar.kt      ★顶部菜单栏（macOS 融进系统菜单栏 / Win-Linux 用窗口内 JMenuBar）
│   ├── Shortcuts.kt          ★修饰键的平台口径（主修饰键 = mac 的 ⌘ / Win-Linux 的 Ctrl；纯函数可单测）
│   ├── KeyBindings.kt        全局快捷键（焦点让位、主修饰键白名单、简谱数字键）
│   └── CrashGuard.kt         崩溃兜底：crash.log（追加写）+ 状态栏摘要
└── ui/                       ★ 纯展示层（只读 state、只调命令，不自己存数据）
    ├── TunerScreen.kt        根布局：传输条/控制条/四轨 weight 分配/状态栏 + 60fps tick + 打开音频/导入歌词
    ├── Palette.kt            配色（DAW 风格，集中一处）
    ├── Typography.kt         字号表（"字体+2px"的唯一来源）+ Font.scaled(dp)
    ├── Widgets.kt            TransportIcon（Canvas 图标）+ ToolChip 通用按钮
    ├── TransportBar.kt       传输条 + MixerStrip + KeySignatureStrip（12 调 chip + 钢琴轨灯 + 谱图开关 + 导出WAV）
    ├── LyricsPanel.kt        歌词输入（Rachel Input，remember 只建一次）+ 导入按钮 + 逐字 chip
    ├── OverviewStrip.kt      整幅预览 + 视口矩形（点/拖 = 平移主视窗）
    ├── WaveformView.kt       主波形：绘制+手势（标尺/擦洗/拖动改边界/右键删/5px 手抖过滤）
    ├── CharFrameOverlay.kt   字帧文字标签（Text 叠加层）+ hitChar 命中判定
    ├── CharGlyph.kt          "小房子"字形几何（纯数学，绘制层与文字层共用）
    ├── PianoRollView.kt      钢琴窗：24 行两八度、绝对音高行名、滚轮换音区、点块选中、谱图叠加
    ├── SpectrogramLayer.kt   谱图 → 热力位图 + 音高↔频率格映射 + 一层 drawImage
    ├── PitchKeyframeTrack.kt 变调关键帧阶梯曲线（左键加/竖拖改值/右键删）
    └── MacTopBar.kt     macOS 标题栏：自绘红黄绿三点（本分支专用）
```

依赖方向：`ui → app → model`；`app → audio`；`ui/audio/model` 互不依赖。**永远不许反向依赖**。

## 4. 开发 SOP（每一步都要做，缺一视为没做完）

1. **改代码**：遵守 2.1（中文注释讲 why）；新逻辑优先放 `model` 层纯函数（好测）。
2. **加测试**：对应测试文件（见 README 目录结构），复用 `TestAudio`（全曲只解码一次）；
   UI 验收用 `ImageComposeScene` 离屏渲染（UiRenderTest 模式），别用截屏工具。
3. **冒烟清单 +1 行**（2.5 铁律），改动记录表 +1 行（日期/轮次/改了什么/新增冒烟项）。
4. **跑全量**：`./run.sh desktopTest`（约 26 秒~2 分钟，264 用例）。全绿才算完。   ⚠️ **测试素材不在仓库里**：`四万秋中古汉语-f.flac` 是大文件，已从 git 索引移除。
4. **跑全量**：`./run.sh desktopTest`（约 26 秒~2 分钟，264 用例）。全绿才算完。
   ⚠️ **测试素材不在仓库里**：`四万秋中古汉语-f.flac` 是大文件，已从 git 索引移除。
   新机器上先把它放到工程目录 / 上一级目录 / `~/音乐`（查找逻辑见 `Constants.DEFAULT_AUDIO`），
   否则需要音频的那批用例会**齐刷刷**报 `找不到测试素材：…`（`TestAudio` 的"早失败"，不是代码坏了）。
   纯逻辑那批不碰素材，可以单跑：`./run.sh desktopTest --tests 'tuner.SlotAndKeyTest.*'`。
5. **文档同步**：README/工程大纲里凡是写了"N 个用例 / S01~Sxx"的地方一起改。
6. **交付提醒**：涉及手势/键位/渲染的改动，告诉用户**重启 app** 再验。

## 5. 常用命令

```bash
./run.sh                  # 启动窗口程序
./run.sh desktopTest      # 全量测试（不窗口）
./run.sh clean            # ⚠️ 先关掉 app！
./offline-install-gradle.sh   # 离线装 Gradle Wrapper（只在换机器时用）
```

## 6. 已知坑速查（详细版在 docs/工程大纲.md 第四章）

| 坑 | 一句话 | 守它的测试 |
|---|---|---|
| 写音频靠墙钟 | 内容游标 `nextSrcFrame` 决定写什么，墙钟只算显示位置 | AudioWriteContinuityTest |
| flush 竞态 | play/seek 的 flush 要和写线程互斥（`writeLock`） | 同上 |
| 暂停后播放线倒退 | 位置更新要"单调不回退"+只在 playing 时更新 | AudioPlayer 注释 |
| 手抖让单击失效 | 落点用按下点（pressX）+ 5px 抖动过滤 + 空白拖动=擦洗 | UiRenderTest / SmokeTest S06 |
| 改了数据不重画 | 模型字段必须 Compose 快照状态；editRevision 做第二道保险 | everyEditBumpsEditRevision |
| 滚轮暂停时没反应 | Timeline 字段是 mutableStateOf + key() 包绘制层 | UiRenderTest |
| 空态打轴堆在 0:00 | 时间轴长度为 0 → `requireTimeline()` 拦 | SmokeTest S02 |
| Hot Reload 不换手势/jvmArgs | 提醒用户重启；钢琴渲染自动子 JVM 兜底 | PianoTrackTest |
| px 当 dp 用 | 文字层定位必须 LocalDensity 换算（125% 缩放会漂） | UiRenderTest |
| 文本框内容消失 | InputState 要 remember 只建一次；焦点时快捷键全让位 | lyricsBoxKeepsItsText… |
| 崩溃日志覆盖写 | 已改追加（crash.log 保留多次崩溃） | crashGuardWritesReport |
| 简谱漏传 key | key 不给默认值，编译期逼你传 | previewSoundRespectsKeySignature |
| 重构抽类时丢守卫条件 | 把一段逻辑抽成独立类时，原函数前置的"跳过条件"要跟着搬（PianoBaker 曾丢 RENDERING 守卫 → 每次编辑新起渲染线程 → OOM，随机编辑测试抓出来的） | randomEditSequenceKeepsTheStateSane |
| 半透明会打破"按颜色探测"的测试 | UI 回归测试按 `Palette` 常量色找组件与数像素；某个大色块一改半透明，实际渲染色就变了（Skia 的 alpha 混合走线性空间）→ 探测全错。要改外观先想测试口径 | mainScreenRendersAllFourTracks |
| 颜色容差不能随便放宽 | `bboxOf/rowCount` 的 tol 放宽到 3，波形轨里的混合色（28,31,39）就会被当成钢琴窗行色 → 轨道几何全错、字形数成 0（本轮踩过） | UiRenderTest 全部 |
| 谱图异步会让画面不确定 | 谱图后台算好前后，钢琴窗像素不同；版式类测试必须先关谱图（`UiRenderTest.loadedState()` 与 `SmokeTest.test15` 里已关） | UiRenderTest.loadedState |
| 新绘制层会打破"按颜色探测"的测试 | 谱图叠上钢琴窗后，`test15` 按行色数 24 行会一行都数不出来 —— 加绘制层时要检查依赖像素的测试 | SmokeTest.test15 |
| 用户可见的"范围"要有唯一口径 | 音域这种限制（钢琴窗能滚到哪、八度点能加到哪）必须由**一个**来源定义（这里是 `TunerState.visiblePitchRange` ← 谱图频段），否则 UI 夹一套、命令层校验另一套，迟早对不上 | pianoRollIsClampedToSpectrogramPitchRange |
| 命中判定要按"意图"分流 | 同一个 hitTest 服务多种操作时（选中/拖动/删除），别用一套判定：单击要严格（否则密集字帧吞掉定位）、拖动/右键要宽松 | clickSeeksThroughDenseCharFrames |
| macOS 上 MOD 加载失败（"解码子进程也超时 120 秒"） | macOS 默认**没有 ffmpeg** → 退到会死循环的 jflac；现在按 ffmpeg → **afconvert（mac 自带）** → jflac 子进程 三级解码 | ModLoadTest.mod1252LoadsWithoutAnimation |
| 测试里写死机器路径 | 一律走 `Constants.DEFAULT_AUDIO` / `TestMods`（相对查找）。写死的后果不是"更慢"，而是**整套测试静默跳过**（macOS 上"24bit 解不了"因此拖了很久才暴露） | 只有 main 源码有守（`mainSourcesHaveNoHardcodedAbsolutePaths`） |
| 后台任务变快会翻出时序假设 | 谱图生成加速后，"渲染时谱图还没算好"这个隐含假设失效 → 原本偶然通过的测试开始失败。异步结果的测试要显式关闭/等待，别赌时序 | SmokeTest.test15 |

## 7. 上游同步（Rachel 框架）

- ★ **权威上游（用户 2026-10-05 指定，一切都以它为准）**：
  - 仓库：**`https://github.com/rachel-ylcs/ylcs-kmp`**（银临茶舍 ylcs-kmp，Rachel 框架本体 + ylcs-app + ylcs-docs）
  - **开发向导（官方文档站）**：**`https://rachel-ylcs.github.io/ylcs-kmp/`**
    （快速开始 / 跨平台UI / 客户端引擎 / 服务端引擎 / 模块API合集=Dokka）
  - **MOD/.rachel 协议**：仓库里 `ylcs-docs/docs/tool/mod.md`（raw：
    `https://raw.githubusercontent.com/rachel-ylcs/ylcs-kmp/main/ylcs-docs/docs/tool/mod.md`）
    —— v5 归档布局、9 种资源 type、填充公式、ID 约束、安全导入流程都在这一篇里；
    **本工程的 RachelArchive（读+写）与 RachelPackager 就按它实现，2026-10-05 逐条核对过**
- 依赖版本集中在 `gradle/libs.versions.toml`（Rachel 3.6.1）。**升级依赖前**先查：
  - Maven 最新版：`https://repo1.maven.org/maven2/love/yinlin/compose/app/maven-metadata.xml`
  - 上游提交：`https://github.com/rachel-ylcs/ylcs-kmp`（main 分支的更新≠已发布，发布才影响我们）
- 最近一次核查（2026-09-24）：Maven 最新仍是 **3.6.1**（本项目正在用），无需升级；
  main 分支有未发布提交（Kotlin→2.5.0-Beta1、新增 Linux/macOS miniaudio 音频播放等）。
  其中 **miniaudio 音频**值得关注：若未来发布，可能替代 `AudioPlayer` 的 javax.sound 输出线
  （更低的缓冲延时是用户要过的方向），到那时只动 `audio/AudioPlayer.kt` 一个文件。
- **MOD 协议的几条硬约束（2026-10-05 从官方 mod.md 核出来的，别再猜）**：
  - 媒体 **ID 只含字母或数字**（"跨平台路径最安全的约束"），打包时 ID 从 config 内容读、
    不用目录名 —— 我们的导出前会 `RachelPackager.sanitizeMediaId()` 净化；
  - **单资源不要接近/超过 2 GiB**（长度字段是 4 字节 Int，超了会把文件写废）；
  - 填充字节是 **0..126 的随机 byte**、只是格式扰动（不是加密/水印）；同一输入两次归档不同，
    **资源遍历顺序不可当摘要**。我们写 0（可复现，测试能逐字节比对）；
  - 归档级 `ModInfo` 只有 `author`（默认"无名"），与每首 `MusicInfo.author` 是不同层级；
  - `record` = **方形封面图**（不是"打轴记录"！）——所以我们的打轴结果放自开的 `tuner` 槽位；
  - 官方 Merge "只收集扩展名 rachelres 且 type 已知"的文件；不可信归档的 ID/type 不净化路径
    —— 我们只解协议已知的 type，恶意名字进不了临时文件名。
- **第二个值得盯的上游点：窗口装饰**。`PlatformApplication.desktop.kt` 里
  `undecorated = true, transparent = true` 是写死的，所以 macOS 上拿不到系统原生的红黄绿按钮。
  **若上游哪天把它开放成可覆写的属性**（建议 PR：改成 `protected open val decoration`），
  分支 `feat/macos-native-ui` 上那套自绘圆点就可以直接退役、换成 `WindowDecoration.SystemDefault()`。
- **本轮从上游移植/参考的东西**（升级依赖或对方改格式时，对着这几处核对）：
  | 移植了什么 | 上游路径 | 本工程落点 |
  |---|---|---|
  | QRC 解密器（逐位移植，MIT） | `ylcs-app/mod-manager/src/desktopMain/kotlin/love/yinlin/util/QrcDecrypter.kt` | `lyrics/QrcDecrypter.kt` |
  | QRC 测试样例（《七夕》） | `artifacts/qrc/1001.qrc` | `src/desktopTest/resources/qrc/1001.qrc` |
  | 音游谱面格式（琴韵歌词） | `ylcs-app/mod/src/commonMain/kotlin/love/yinlin/data/music/RhymeLyricsConfig.kt` | `lyrics/RhymeLyricsParser.kt` |
- 升级后必须：全量测试 + 三平台启动脚本抽查 + 冒烟清单改动记录。

## 8. 为什么这样组织（给未来重构者的说明）

- **TunerState 是外观**：1159 行 → 1000 出头，钢琴轨状态机已拆 `PianoBaker`（内部协作者，
  `host` 引用 + internal 小接口）。对外 API（`state.pianoState` 等）是稳定转发，测试零改动。
- **UI 只读不写**：状态全在 state；UI 文件之间不共享数据。加新轨道 = 新 @Composable 文件 + 在 TunerScreen 加 weight。
- **测试是资产**：264 用例覆盖每条用户规则；改行为先看有没有测试钉着，改了行为必须改对应测试。
- **测试是资产**：264 用例覆盖每条用户规则；改行为先看有没有测试钉着，改了行为必须改对应测试。
