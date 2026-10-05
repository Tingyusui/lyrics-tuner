// ============================================
// 【MacMaterials.kt】macOS 的"材质"层：半透明 scrim + 高光边 + 圆角 + 阴影
//
// 【为什么要有这一层】用户 2026-10-05："没有真正的 ios27 的液态玻璃的高级感。我说的液态玻璃可是
// **能透过本窗口看到底下一层窗口的颜色**的那种。"
//
//   真 macOS 液态玻璃 = 三样东西叠出来的：
//     ① **背板**：AppKit 的 NSVisualEffectView（blendingMode = behindWindow）——
//        模糊窗口背后的内容。这是 ui/MacVibrancy.kt 装的（原生，Compose 做不到）。
//     ② **scrim（本文件）**：压在背板上的半透明色。"玻璃"的配方就是这个 ——
//        完全不透明的色 → 看不到背后（那就不是玻璃）；完全没有色 → 糊成一团看不清字。
//     ③ **高光边 + 圆角 + 阴影**：玻璃的"物理感"（顶亮底暗的边、连续圆角、柔和投影）。
//
// 【平台口径】只在 macOS 上给 alpha；Windows/Linux 拿到的就是不透明的原色（那两平台保持扁平 DAW 风格，
// 用户："这个分支不应该做到蓝框里"、玻璃是"mac 独一份"）。判断集中在 [onMac] 一处。
// ============================================
package tuner.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import love.yinlin.platform.Platform

object MacMaterials {

    /** 是不是 macOS（全工程的"要不要玻璃"只认这一处） */
    val onMac: Boolean get() = Platform.contains(Platform.MacOS)

    // ============================================
    // 【scrim 浓度】照 macOS 深色模式的观感取值：
    //   0xFF = 完全不透明（看不到背后）· 0x00 = 完全透明
    //   轨道内容要"能透出一点"但仍看得清波形 → 0.86 左右；
    //   工具条/状态栏是"玻璃板"，可以更透一点 → 0.55 左右；
    //   歌词面板是侧栏（macOS 侧栏就是半透明材质）→ 0.72 左右。
    // ============================================
    // ★ 关键教训（2026-10-05 用户实测："并没有透明，你似乎保留了所有不透明元素"）★
    // 问题不在"单层有没有透明"，而在**半透明层会叠加**：轨道底 0.86 上面再画卷帘行 0.86，
    // 叠加后 alpha = 1-(1-0.86)(1-0.86) ≈ 0.98 —— 看起来就是完全不透明（采样算出来正是这个数）。
    // 所以浓度必须按"**最终叠加结果**"来定，而不是每一层各自看着合适：
    //   轨道底 0.55（+ 卷帘行 0.30 的 tint）→ 叠加 ≈ 0.69 → 约 31% 透出 ✓
    //   工具条 0.45 → 45% 透出（玻璃板就该更透）· 侧栏 0.60
    // ============================================
    // 【★ 分工（用户 2026-10-05 明确要求）★】
    // 用户原话："① 绿框部分应该不做透明保持工作效率 ② 红框部分应该加强液态玻璃设计，美化 UI"
    //   绿框 = **轨道/内容区**（波形、钢琴卷帘、变调轨、标尺）→ **完全不透明**：
    //     打轴要看清波形和格子，背后透上来的彩色会直接干扰判读 —— 效率优先。
    //   红框 = **界面骨架**（顶栏、传输条、工具行、状态栏、左栏歌词面板）→ 玻璃：
    //     这些地方没有需要像素级判读的内容，透明反而提供"这是原生 mac app"的质感。
    // 这也正是 macOS 自己的做法：**侧栏/工具栏用材质，内容区不透明**。
    // ============================================
    // ============================================
    // 【★ 用户澄清（2026-10-05）："不是玻璃太透！是玻璃在加载时显示在了最上层"】
    //   —— 那个"糊成一片亮灰"的观感是【背板挂载顺序】的问题（已修，见 MacVibrancy 的
    //   "先隐藏再挂载"），不是浓度问题 → 浓度维持原值（0.52/0.66）。
    //   【歌词框做半透明（用户："歌词框可以做半透明的就是液态玻璃UI，注意层级区分就好"）】
    //   左栏回到 sidebar 材质浓度 0.66（半透明液态玻璃）；层级区分 = GlassSurface 的
    //   高光边/发丝线/阴影层级 —— 面板(0.66) vs 顶栏(0.52) 浓度差就是"层级"的一部分。
    // ============================================
    private const val ALPHA_SIDEBAR = 0.66f  // 左栏歌词面板（半透明液态玻璃：sidebar 材质）
    private const val ALPHA_CHROME = 0.52f   // 顶栏/传输条/工具行/状态栏（玻璃板，更透）

    /**
     * 【总强度旋钮】`-Dtuner.glass=<0..1>`（或 `-Ptuner.glass=…`，见 build.gradle.kts）。
     * 用户可以直接调一个数看效果，不用我改代码 —— 玻璃这种"口味"问题终归得靠眼睛定。
     * 1.0 = 默认浓度；0.5 = 更透；1.5 = 更实（会 clamp 到 [0,1]）。
     */
    private val strength: Float =
        System.getProperty("tuner.glass")?.toFloatOrNull()?.coerceIn(0f, 2f) ?: 1f

    private fun scaled(alpha: Float): Float = (alpha * strength).coerceIn(0f, 1f)

    /** 【核心助手】mac 上把不透明色变成 scrim（保色相、加透明），其他平台原样返回 */
    fun scrim(color: Color, alpha: Float): Color = if (onMac) color.copy(alpha = alpha) else color

    // ============================================
    // 【三档材质】给界面各处用（名字按"这块在 macOS 上是什么材质"取）
    // ============================================
    /**
     * 轨道/内容区**底**：★ **恒不透明**（用户："绿框部分应该不做透明保持工作效率"）★
     * 波形与格子要绝对清晰，背后透上来的彩色会干扰判读。三个平台行为一致。
     */
    fun track(color: Color): Color = color

    /** 画在轨道底**之上**的一层（卷帘行/交替行）：同样恒不透明（轨道区整体不透） */
    fun tint(color: Color): Color = color

    /** 侧栏/面板：macOS 的 sidebar 材质浓度 */
    fun sidebar(color: Color): Color = scrim(color, scaled(ALPHA_SIDEBAR))

    /** 工具条/状态栏/顶栏：玻璃板浓度（最透） */
    fun chrome(color: Color): Color = scrim(color, scaled(ALPHA_CHROME))

    // ============================================
    // 【玻璃的物理感】高光边 / 内侧反光 / 阴影
    //   照苹果 HIG 的观感：玻璃的边**上亮下暗**（光从上面来），内侧顶部有一道极淡的反光。
    // ============================================
    val rimTop = Color(0x59FFFFFF)       // 上边高光（35% 白）
    val rimBottom = Color(0x0FFFFFFF)    // 下边几乎无光（6% 白）
    val rimSide = Color(0x1FFFFFFF)      // 左右边（12% 白）
    val sheenTop = Color(0x12FFFFFF)     // 内侧顶部反光（7% 白）
    val hairline = Color(0x1FFFFFFF)     // 分隔发丝线（12% 白）

    /** 玻璃面板的圆角：macOS 用**连续圆角**（squircle）；Compose 只有普通圆角，取大一点的半径近似 */
    val cornerPanel = 12

    /** 红框面板的统一圆角（**唯一出处**：顶栏/工具行/左栏/浮层都用它，"每个 box 要衔接好"靠这个） */
    val cornerChrome = cornerPanel

    /**
     * 【发丝分隔线（MAC3）】用户 2026-10-05："红框部分应该加强液态玻璃设计，美化 UI，
     * 每个 box 要衔接好，要美观整洁。"
     * 【为什么需要它】原来红框各条（传输条/混音行/工具行/状态栏）**各画各的半透明底**：
     *   · 相邻两条的边界是"半透明接半透明"的色块突变 —— 看着像几块板子叠在一起（不衔接）；
     *   · 而且两层半透明叠加处颜色更深（叠出"三道杠"）。
     * 现在改成：**整块红框只画一层底**（见 TunerScreen 的 chrome 包裹层），条与条之间用
     * **1px 发丝线**分隔 —— 这正是 macOS 工具栏/侧栏的做法（结构靠线，不靠色块）。
     * 透明度刻意很淡（黑白各一点），在玻璃上只留一条若有若无的界线。
     */
    val separator: Color get() = if (onMac) Color(0x1FFFFFFF) else Color(0x14000000)   // mac: 白 12% / 其他: 黑 8%

    /**
     * 【窗口圆角（MAC2）】用户 2026-10-05："窗口圆角之外的方尖角仍然存在，不美观。"
     * 这个值必须**和框架裁剪内容用的圆角一致** —— 框架是 `ShapeTheme.Default.v1 = 20.shape`（20dp），
     * 它把内容按 20dp 圆角裁掉；而我们的玻璃背板是**方形**铺满的，于是被裁掉的四个角又被背板填上，
     * 看上去就是"圆角之外还有方尖角" ✗（实测确认：各图层 isOpaque 全是 0，不是图层不透明的问题）。
     * 所以背板也要 20dp 圆角 —— 改框架的 shape 时这里要跟着改（macOS 的窗口圆角观感也确实是这个量级）。
     */
    const val windowCornerDp = 20

    /**
     * 【★ 全屏时圆角必须是 0（用户实测："全屏后仍有直角突出明显"）】
     * macOS 全屏窗口是**直角**的；我们的玻璃背板/内容却一直按 20dp 裁圆角 →
     * 于是窗口的四个直角处"露出没被玻璃盖住的一块"（看起来就是直角突兀地突出来）✗
     * 所以圆角要跟着窗口状态走：**普通窗口 20dp / 全屏 0dp**，而且背板与内容必须**同时**用这个值
     * （否则又是"两层圆角不匹配"）。
     * 纯函数：可测（MacChromePolishTest），也便于以后加"最大化"之类的新状态。
     */
    fun cornerDpFor(fullscreen: Boolean): Int = if (fullscreen) 0 else windowCornerDp

    /**
     * 【★ 最大化 → 内容圆角同步归零（修"最大化/还原后圆角不跟着变"）】
     * 框架在最大化时会**实时**关掉它自己的圆角裁剪（`useRoundedCorner = !controller.maximize`），
     * 窗口本身随之变直角；我们内容的圆角（currentCornerDp）也必须同步归零 ——
     * 否则四个角上会露出"圆角缺口"（用户报障的"直角突出"家族，只是发生在最大化时）。
     * 为什么由 MacTopBar 调：它始终被组合（它就是顶栏）、且拿得到 controller；
     * TunerScreen 只有 state，够不着窗口状态。读 controller.maximize 就订阅了它的变化。
     * 纯函数式写法（可测）：改共享状态并返回同步后的值。
     */
    fun syncCornerForMaximize(maximize: Boolean): Int {
        val want = cornerDpFor(maximize)   // 最大化/全屏 = 0（直角）；普通窗口 = 20dp
        if (currentCornerDp != want) {
            currentCornerDp = want         // ★ 圆角只有一处真相：内容与背板都读它
            println("[圆角] 窗口最大化=$maximize → 内容圆角 ${want}dp")
        }
        return want
    }

    /** 当前窗口圆角（dp）——界面层读它来裁内容；原生背板由 MacVibrancy 同步同一个值 */
    var currentCornerDp by androidx.compose.runtime.mutableStateOf(windowCornerDp)
    val cornerBar = 0                    // 贴边的工具条不需要圆角（窗口自身是方的）

    // ============================================
    // 【窗口底色（框架那层）】★ 这是玻璃被"整块盖住"的真正原因 ★
    // 框架的 Theme.kt 最后一行是：
    //     Box(modifier = Modifier.background(background ?: colorTheme.background)) { content() }
    // 而这一层画在 ComposedLayout 的 `clip(圆角)` **里面** —— 不透明的主题底色，
    // 把背板的模糊整块盖住，只有圆角外那点缝能看到玻璃（用户实测原话："我从左上角圆角漏出来的
    // 看到了。你的玻璃垫在整个不透明的窗口的下方"）。
    // 框架把 Application.background 开成了 `protected open val`（默认 null = 用主题色），
    // 所以我们在应用类里覆写成**全透明**（mac 上）—— 让背板的模糊直接成为窗口的底。
    // 界面的暗色由我们自己的 scrim（轨道/侧栏/工具条三档）提供，不需要框架再铺一层。
    // ============================================
    val windowBackground: Color? get() = if (onMac) Color.Transparent else null

    // ============================================
    // 【阴影层级】真实 macOS 的层次感：越"高"的元素阴影越大越柔
    //   （Compose 的 Modifier.shadow 在 Skiko 上是真实模糊阴影）
    // ============================================
    val elevationTrack = 0
    val elevationPanel = 8
    val elevationChrome = 14
    val elevationFloating = 20
}
