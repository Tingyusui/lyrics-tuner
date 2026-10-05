# AGENT.md · lyrics-tuner 开发指南

给接手这个项目的 AI / 人：读完这一页就能动手改代码，不踩已知的坑。
更细的架构与不变式看 [docs/工程大纲.md](docs/工程大纲.md)；用户可见行为看 [README.md](README.md)；每轮改动看 [docs/开发日志.md](docs/开发日志.md)。

## 1. 项目

桌面端**歌词打轴器**：把一首歌（FLAC/WAV）的歌词逐字钉到时间轴上，给每个字填简谱（1-7 + 八度点），
按调性换算成绝对音高，钢琴窗显示、播放时发声，导出"伴奏 + 钢琴"混好的 WAV，并打包成生态的 `.rachel` 工程。

技术栈：Kotlin 2.4.0-Beta2 + Compose Multiplatform 1.11.0-rc01 + **Rachel 3.6.1**（`love.yinlin.*`），
单模块 KMP（只有 `desktopMain`）。构建/启动/测试一律 `./run.sh`。

## 2. 规矩

### 2.1 代码风格
- **注释只写非显然的 why 与坑**，不写"这行在做什么"，不写教程、不写轮次八卦。判断标准：
  删掉它，后面的人会不会踩回去？会 → 留（压到一两行）；不会 → 删。
- 用户可见文案、状态栏、测试输出全部中文。
- 界面文案按平台生成修饰键名（`app/Shortcuts.kt`：mac = ⌘/Option，Win-Linux = Ctrl/Alt）。

### 2.2 界面结构（用户 2026-10-05 定，别加回去）
- **顶部只有一行控件**：⏮ ▶/⏸ ⏭ · 时间 · 混音（钢琴/伴奏 音量 + M/S）· 谱图阈值滑块。
  只放"要边听边即时调"的东西。守它的测试：`UiRenderTest.topChromeIsOneThinRowAndNothingIsClipped`（行高 ≤60px、1200 宽不裁）。
- **悬停注释显示在窗口左下角**（状态栏左侧）：`TunerState.hoverHint` + `Modifier.hoverHint(state, "…")`。
- **其余功能一律进顶部菜单栏** `app/NativeMenuBar.kt`（文件/编辑/播放/调性/打轴/视图/帮助）。
  加功能先问：要不要即时响应？不要 → 菜单项，不要在界面上加按钮。
- 左栏只有歌词输入框 + 逐字 chip。帮助页（`ui/HelpPage.kt`，F1 / 菜单）是唯一的说明书。

### 2.3 数据模型不变式（`model/Project.kt`）
- **时间单位是帧**（`Long`，采样帧），永不用秒/浮点。换算只走 `Constants.msToFrames/usToFrames/framesToMs`。
- **字帧是时间槽，文字不绑定**：`CharFrame` 只有时间 + 简谱，**没有 text**；第 i 个槽显示什么字由 `lyricTextAt(i)` 实时取。
- **删除 = 只删那一个，后面整体前移（时间不动）**；插入按时间顺序。
- 顺序不变式 `orderViolation()`：已打轴的是从前到后的前缀、时间递增、未打轴 = -1；每次编辑后 `checkOrder()`。
- `CharFrame`/`TunerProject` 字段必须是 Compose 快照状态（`mutableStateOf`/`mutableStateListOf`），否则"改了数据界面不重画"。

### 2.4 乐理
- 简谱 `1..7` 是**音级**（首调），绝对音高 = 主音 + 音级半音数 + 12×八度点。
- `jianpuToMidiPitch(jianpu, octave, key)` 是唯一入口，**`key` 故意不给默认值**（漏传会静默按 C 调算错）。
- 换调 = 全曲简谱同时移调；`transposeAllOctaves(±1)` = 数字不变、整体平移一个八度。钢琴窗行名永远显示绝对音高。

### 2.5 交互语义（用户定死的，别按"直觉"改）
- **单击任何位置 = 无条件定位播放条**（点在小房子上顺带选中）；**主修饰键+单击** = 只选中（不动播放条）。
  mac 上 `Control+左键` 会被系统翻成右键，而右键 = 删除 → mac 上 Control 整路让位。判定集中在 `app/Shortcuts.kt`。
- 命中半径 = `min(字形半宽, 与邻居竖线间距的 30%)`（取 50% 会让相邻命中区吞掉空白点击）。
- 波形区分带：上/下沿的**小房子** = 拖动整体移动；中间**波形区** = 擦洗；字帧**左右边缘 6px** = 改边界；**右键** = 删除（要过 `ui/CleanClickGuard` 的"干净点击"判定，防触控板误触）。
- 两个自动功能用**当前谱图阈值**当能量门限（默认 80%，用户实测值）。
- **捕捉字头铺稿**：先按"间隔 > 4 秒"分段 → **名额按每段起音个数比例分配** → 段内等距取目标时刻 → **吸附最近的起音**。
  绝不能"挑最强起音"（全堆到副歌）或"整首等宽划格"（铺到间奏）。**跳过前奏**只砍起点之前（找第一段够厚的，别取最长那段）。
- **音符结尾自动刷新**：非最后一个音符 → 结尾 = 下一个音符起点；主频提前断掉的按断点结束。主频按 `dominantPitchPerColumn` 一次全曲扫描 + 线性查表，别改回逐帧重扫。
- **测调性**走 Krumhansl-Schmuckler，统计**所有超过门限的局部峰**（只取最强格会在和弦上退化）。
- 暂停时选中已打轴字帧 → 播放条回到它起点；播放中编辑 → 自动暂停并重渲钢琴轨。
- 歌词框聚焦时全局快捷键**全部让位**；主修饰键+字母永远不消费。
- 窗口默认**最大化到屏幕工作区**（不是 `WindowPlacement.Fullscreen`），尺寸必须过 `Constants.fitToScreen`。

### 2.6 工程文件 `.rachel`
- **MOD 目录只读**，程序从不往里写；第一次必须"导出为 .rachel"，之后 ⌘S 保存到那个文件。
- 打包器 `lyrics/RachelPackager.kt`：媒体槽位**原样保留**；`animation`/`video` 不装；打轴结果放**自开的 `tuner` 槽位**（`record` 是封面图，别占用）。
- 写入必须是读取的**严格逆过程**（填充字节写 0，可复现），有回写往返测试守着。
- 导出必须 **BASE 五项齐全 + rhyme 必打**（缺的生成占位，见 `lyrics/PlaceholderArt.kt`、`RhymeLyricsWriter.kt`）。
- 打开音频与打开 MOD 都要记媒体来源，否则导出的工程缺音频槽位。
- 每个编辑操作改前先 `pushUndo("干了什么")`（`app/EditHistory.kt`），**快照必须深拷贝**（字段是可变快照状态）。

### 2.7 工程规矩
- 每实现一个功能/修一个 bug → `docs/冒烟测试清单.md` 加一行冒烟项（`SmokeTest.smokeChecklistIsInSync` 会核对测试函数名真实存在）。
- 能力探测必须"真做一次"（如 `PianoRenderer.availableInProcess` 真开流），只查 Class.forName 会误报。
- 不许硬编码绝对路径和魔法数（采样率等进 `Constants`），有测试守着。
- 改手势/键位/渲染类代码后提醒用户**重启 app**（Hot Reload 不替换 `pointerInput` 协程）。
- **app 运行时不许 clean/构建**（JVM 懒加载类会 `NoClassDefFoundError`）：要边开 app 边改代码，改完立刻重启。
- Compose 资源三条配置不能省（`packageOfResClass`/`generateResClass = always`/`publicResClass`），见 `build.gradle.kts`。

## 3. 文件地图

```
src/desktopMain/kotlin/tuner/
├── Main.kt              Rachel 入口 + 应用图标 + 启动参数
├── Constants.kt         全部魔法数与相对路径查找（调参只改这里）
├── model/               纯逻辑（无 UI/音频，直接单测）
│   ├── Project.kt       字帧/歌词/调性/简谱换算/顺序不变式/槽→字映射
│   ├── Timeline.kt      视窗换算：帧↔像素、缩放锚定、平移夹取
│   └── TunerFile.kt     tuner 槽位的手写 JSON（schemaVersion 管兼容）
├── lyrics/              导入/打包（纯逻辑）
│   ├── LyricsImport.kt  统一入口（按扩展名分派）+ ImportedLyrics 模型
│   ├── QrcDecrypter.kt  QRC 解密（逐位移植茶舍）
│   ├── QrcLyricsParser.kt / LrcLyricsParser.kt / RhymeLyricsParser.kt / RhymeLyricsWriter.kt
│   ├── ModLoader.kt     MOD 工作目录（.rachelres 槽位）加载
│   ├── RachelArchive.kt `.rachel` v5 归档的读 + 写
│   └── RachelPackager.kt 工程打包/解包 + 占位资源
├── audio/               Java Sound（不碰 Compose）
│   ├── FlacLoader.kt    FLAC/WAV → PCM（ffmpeg → afconvert → jflac 子进程三级）
│   ├── WaveformPeaks.kt 峰值金字塔 / Spectrogram.kt 自写 FFT 旋律谱图
│   ├── AudioPlayer.kt   播放引擎（写线程 + 内容游标，混入钢琴轨）
│   ├── NoteSynth.kt 实时试听 / PianoRenderer.kt 离线渲染 / PianoRenderCli.kt 子 JVM 入口
│   ├── PianoSynth.kt 纯 Kotlin 钢琴合成器 / VocalIsolator.kt 纯人声 / RepeatFinder.kt 找重复段
│   └── OnsetDetector.kt 起音检测 / WavWriter.kt 导出 WAV
├── app/                 状态与命令层（单一数据源）
│   ├── TunerState.kt    外观：状态字段 + 载入/播放/编辑/导入命令
│   ├── PianoBaker.kt    钢琴轨烘焙状态机（失效→去抖→渲染→装轨）
│   ├── NativeMenuBar.kt 顶部菜单栏（功能都在这儿）
│   ├── Shortcuts.kt 修饰键平台口径 / KeyBindings.kt 全局快捷键
│   ├── EditHistory.kt 撤回重做 / Mixer.kt M·S 真值 / AutoTune.kt 自动打轴与填谱
│   ├── ChorusCopy.kt / ChartCheck.kt / Backup.kt / CloseGuard.kt / CrashGuard.kt / StartupArgs.kt
└── ui/                  纯展示（只读 state、只调命令）
    ├── TunerScreen.kt   根布局 + 60fps 时钟 + 状态栏（悬停注释也画在这）
    ├── TransportBar.kt  顶部那一行（播放/时间/混音/阈值）+ MixerStrip
    ├── Widgets.kt       TransportIcon + Modifier.hoverHint
    ├── LyricsPanel.kt 歌词输入 + 逐字 chip / HelpPage.kt 帮助整页
    ├── Palette.kt 配色 / Typography.kt 字号表 + Font.scaled(dp)
    ├── OverviewStrip.kt / WaveformView.kt / WaveformGestures.kt / CharFrameOverlay.kt / CharGlyph.kt
    ├── PianoRollView.kt / SpectrogramLayer.kt / PitchKeyframeTrack.kt
    └── CleanClickGuard.kt / CloseGuard.kt
```

依赖方向：`ui → app → model`；`app → audio`；`ui/audio/model` 互不依赖。**不许反向依赖。**

## 4. 开发 SOP

1. 改代码：非显然的逻辑优先放 `model`/纯函数层（好测）；加功能先决定"界面还是菜单"（见 2.2）。
2. 加测试：对应测试文件；音频素材用 `TestAudio.syntheticState()`（与真实素材解耦），UI 用 `ImageComposeScene` 离屏渲染。
3. `docs/冒烟测试清单.md` +1 行；`docs/开发日志.md` +1 行。
4. 跑全量：`./run.sh desktopTest`（约 280 用例，1~12 分钟）。全绿才算完。
   ⚠️ 测试素材 `四万秋中古汉语-f.flac` 不在仓库里：放工程目录 / 上一级 / `~/音乐`，否则需要音频的用例会报"找不到测试素材"。
   纯逻辑那批不碰素材，可以单跑：`./run.sh desktopTest --tests 'tuner.SlotAndKeyTest.*'`。
5. 文档同步：只改与本次行为相关的地方，别堆历史。
6. 涉及手势/键位/渲染 → 提醒用户重启 app 再验。

## 5. 常用命令

```bash
./run.sh                    # 启动窗口程序
./run.sh desktopTest        # 全量测试
./run.sh clean              # ⚠️ 先关掉 app
tools/check_comment_only.py # 校验改动是否"只动了注释"（对比 HEAD 去掉注释后的代码）
```

## 6. 已知坑速查（详细版在 docs/工程大纲.md）

| 坑 | 一句话 | 守它的测试 |
|---|---|---|
| 写音频靠墙钟 | 内容游标 `nextSrcFrame` 决定写什么，墙钟只算显示位置 | AudioWriteContinuityTest |
| flush 竞态 | play/seek 的 flush 与写线程互斥（`writeLock`） | 同上 |
| 手抖让单击失效 | 落点用按下点 + 5px 抖动过滤 + 空白拖动 = 擦洗 | UiRenderTest / SmokeTest S06 |
| 改了数据不重画 | 模型字段必须 Compose 快照状态 | everyEditBumpsEditRevision |
| 空态打轴堆在 0:00 | 时间轴长度为 0 → `requireTimeline()` 拦 | SmokeTest S02 |
| px 当 dp 用 | 文字层定位必须走 LocalDensity 换算 | UiRenderTest |
| 文本框内容消失 | `InputState` 要 remember 只建一次 | lyricsBoxKeepsItsText |
| 快捷键被输入框吃掉 | 歌词框聚焦时全局快捷键全让位 | KeyInputTest |
| 半透明 / 新绘制层打破颜色探测 | UI 测试按 `Palette` 常量色找组件，改外观先想测试口径 | mainScreenRendersAllFourTracks |
| 谱图异步让画面不确定 | 版式类测试必须先关谱图 | UiRenderTest.loadedState |
| 后台任务变快翻出时序假设 | 异步结果的测试要显式关闭/等待，别赌时序 | SmokeTest.test15 |
| 简谱漏传 key | key 不给默认值，编译期逼你传 | previewSoundRespectsKeySignature |
| 重构抽类丢守卫 | 抽独立类时前置"跳过条件"要跟着搬（PianoBaker 丢 RENDERING 守卫曾 OOM） | randomEditSequenceKeepsTheStateSane |
| macOS 上 MOD 加载失败 | 没有 ffmpeg → 退 afconvert（mac 自带）→ jflac 子进程 | ModLoadTest.mod1252LoadsWithoutAnimation |
| 测试里写死机器路径 | 走 `Constants.DEFAULT_AUDIO` / `TestMods`；写死会让整套静默跳过 | mainSourcesHaveNoHardcodedAbsolutePaths |
| 菜单点击包 invokeLater | 会变异步，测试 `doClick` 的断言会抢跑 | NativeMenuBarTest |

## 7. 上游同步（Rachel 框架）

- 权威上游：仓库 `https://github.com/rachel-ylcs/ylcs-kmp`；文档站 `https://rachel-ylcs.github.io/ylcs-kmp/`。
- MOD / `.rachel` 协议：`ylcs-docs/docs/tool/mod.md`（v5 布局、9 种资源 type、填充公式、ID 约束）。本工程的 `RachelArchive` 按它实现。
- 依赖版本在 `gradle/libs.versions.toml`（Rachel 3.6.1）；升级前查 Maven 最新版与上游提交（main 有未发布提交 ≠ 已发布）。
- 移植过来的：QRC 解密器（`ylcs-app` `util/QrcDecrypter.kt`）、琴韵谱面格式（`ylcs-app` `RhymeLyricsConfig.kt`）、QRC 测试样例（`artifacts/qrc/1001.qrc`）。
- 硬约束：媒体 **ID 只含字母数字**；单资源别接近 2 GiB；填充字节是格式扰动不是水印（我们写 0 以便可复现）；`record` = 方形封面图。
- 系统原生交通灯拿不到：Rachel 把 `undecorated = true, transparent = true` 写死在 `PlatformApplication.desktop.kt`。
  上游若开放成可覆写属性，可换 `WindowDecoration.SystemDefault()`（macOS 分支上那套自绘圆点就能退役）。
- **不做"有风险的想法"**（用户 2026-10-05 决定）：云同步/在线谱面分享、自动下载 MOD 与谱面、内嵌 AI 分离/识别模型、改写用户 MOD 目录。
  理由：隐私与版权、外部依赖、体积与许可证、破坏"MOD 只读来源"。详见 `docs/创新建议.md` 第 5 节。
