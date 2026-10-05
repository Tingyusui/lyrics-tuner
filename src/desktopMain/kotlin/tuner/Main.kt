// ============================================
// 【Main.kt】应用外壳：Rachel 的固定开局写法
// 整个窗口程序从这里启动；界面在 ui/TunerScreen.kt 里
// ============================================

// 【包声明】本文件住在 tuner 包里（目录 src/desktopMain/kotlin/tuner/ 要一致）
package tuner

// 【导入区】import = "去别人家借东西"，声明后才能用简写

// 借窗口尺寸类：DpSize(宽, 高) 是"设计像素"单位的尺寸
import androidx.compose.ui.unit.DpSize

// 借长度单位 dp：Design Pixel，物理像素按屏幕缩放换算
import androidx.compose.ui.unit.dp

// 借 @Composable 注解：标记"这个函数描述界面"，声明式 UI 的门票
import androidx.compose.runtime.Composable

// 借 LaunchedEffect：组合里"只跑一次"的副作用（这里用来在启动时把窗口最大化）
import androidx.compose.runtime.LaunchedEffect

// 借 withFrameNanos：挂起到"下一帧"（用它保证框架先设好 maximizedBounds，见 BeginContent 的说明）
import androidx.compose.runtime.withFrameNanos

// 借 Rachel 的应用基类：★核心★ 你的应用类必须继承它（框架"反过来调用你"）
import love.yinlin.compose.PlatformApplication

// 借 Rachel 的窗口控制器与默认标题栏：controller 是下游控制窗口的唯一入口；
// DefaultTopBar 是框架自带的那套 —— 本分支在 macOS 上换成自绘的圆点版（ui/MacTopBar.kt），
// master 上则只拿它包一层"关闭前的保存提示"（样式一个像素没改）
import love.yinlin.compose.DefaultTopBar
import love.yinlin.compose.WindowController

// 借平台判断：macOS 的 Dock 图标要单独设一次、标题栏也要分平台，所以得知道自己在哪个平台
// （框架给的 platform 值，内部按 os.name 判定，不是自己再解析一遍系统信息）
import love.yinlin.platform.Platform
import love.yinlin.platform.platform

// 借 Compose 资源类型：框架的 icon 插槽要求 DrawableResource
import org.jetbrains.compose.resources.DrawableResource

// 借本工程自动生成的资源访问器：Res.drawable.app_icon（图标本体在
// src/desktopMain/composeResources/drawable/app_icon.png，包名在 build.gradle.kts 里钉成 tuner.resources）
import tuner.resources.Res
import tuner.resources.app_icon
import tuner.resources.app_icon_mac   // macOS 专用：圆角方形 + 透明边（按平台二选一，见下面 icon 覆写）

// 借平台上下文：全平台统一的单例 PlatformContext.Instance
import love.yinlin.foundation.PlatformContext

// 借懒引用：LazyReference + by 委托，让 app 变量全局可用
// ⚠️ 官方文档写的是 LazyStateReference，是笔误，真名在 love.yinlin.extension 包
import love.yinlin.extension.LazyReference

// 借 AWT 的屏幕信息：用来把"还原尺寸/最小尺寸"夹进屏幕工作区（全平台通用，见下面 workArea）
import java.awt.Dimension
import java.awt.GraphicsEnvironment

// 借 AWT 的 Dock/任务栏图标接口与图片解码：macOS 的 Dock 图标要单独设一次（见 BeginContent）
import java.awt.Taskbar
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

// ============================================
// 【自引用】Rachel 的固定开局三行，照抄即可，每个项目都一样
// ============================================

// ① 先声明"将会有一个 TunerApplication"（此时还没创建，所以叫"懒"引用）
private val mApp = LazyReference<TunerApplication>()   // 全局唯一实例的"懒引用"（Rachel 的 LazyReference：用到才建）

// ② by 委托：以后代码里写 app 就等价于拿到 TunerApplication 的实例
//    这是框架给的全局访问点——任何文件里都能用 app 拿到你的应用
val app: TunerApplication by mApp   // 方便外部拿这个实例（by mApp = 委托给它）

// ============================================
// 【应用类】整个程序的核心：继承 PlatformApplication = "框架调用你"的约定
// 尖括号里的 TunerApplication 是泛型参数，告诉框架"我这个类就是应用本体"
// ============================================
class TunerApplication(private val startupArgs: Array<String> = emptyArray()) : PlatformApplication<TunerApplication>(mApp, PlatformContext.Instance) {   // 整个窗口程序：继承 Rachel 的 PlatformApplication

    // 【属性覆写】窗口标题（框架留的平台配置插槽，不写就是空标题）
    override val title: String = "歌词打轴器 · lyrics-tuner"   // 窗口标题

    // ============================================
    // 【标题栏分平台】macOS 用左上角三个圆点（ui/MacTopBar.kt），Windows/Linux 用框架默认的那套
    //
    // 【为什么这条分支存在】master 上三平台统一用框架默认标题栏（与 ylcs 主程序一致，用户 2026-10-04 的决定）。
    // 本分支是"给 macOS 单独做一版苹果观感"的实验场，供评审；要合回 master 之前先问清楚要不要打破统一。
    //
    // 【为什么不是"系统原生"那三个点】Rachel 把 `undecorated = true, transparent = true` 写死在
    // PlatformApplication.desktop.kt 里（上游 main 只是换成新 API `WindowDecoration.Undecorated()`），
    // AWT/Compose 都没有"无边框窗口 + 原生红黄绿"的开关 —— 所以这里只能是自绘一套像的
    // （尺寸/间距/颜色/悬停字形/失焦变灰都照 macOS 规格，MacTopBarTest 守着）。
    // 判据用框架给的 platform 值（love.yinlin.platform.platform），不是自己再解析一遍 os.name。
    // ============================================
    @Composable
    // 【关闭前的保存提示】两个平台都要（不分平台 —— 用户："最重要的应该是关闭软件要有保存提示"）：
    // onExit 包一层 CloseGuard；样式仍是各自平台的那套（macOS 自绘圆点 / Win-Linux 框架默认栏）
    override fun TopBar(controller: WindowController, onExit: () -> Unit) {   // 标题栏插槽：框架画顶栏时调这里
        val guarded: () -> Unit = { tuner.ui.CloseGuard.confirmBeforeExit(state, onExit) }
        if (Platform.contains(Platform.MacOS)) tuner.ui.MacTopBar(controller, guarded)   // macOS：左上角红黄绿
        else DefaultTopBar(controller, guarded)   // Windows/Linux：框架默认（右上角最小化/最大化/关闭）
    }

    // ============================================
    // 【应用图标】用户 2026-10-03 报："icon 是不是该改一下？包括 Dock 显示的和左上角显示的。"
    // 查清了原因：框架的 icon 插槽默认是 null，而 WindowController 对 null 的处理是
    // `rememberVectorPainter(Icons.ComposeMultiplatform)` —— 也就是说，在此之前
    // **标题栏和 Dock 上显示的是 Compose Multiplatform 的官方 logo**（不是我们的图标）。
    // 现在换成工程自己的图标（ui 里那个"小房子 + 简谱 1 + 波形"，见 composeResources/drawable/）。
    // 这一处同时喂给两处：框架把它交给 Compose 的 Window(icon=)，标题栏（默认版）也读它。
    // ============================================
    // ============================================
    // 【图标按平台选】用户 2026-10-05："应该在 mac 上做圆角方形透明边去做 mac 的适配，
    // 但在 win 和 linux 上的先不改。"
    //   · macOS  → app_icon_mac.png：内容缩进到 80.5%（Big Sur 图标栅格）+ squircle 圆角 + 四周透明；
    //   · Win/Linux → app_icon.png：方形满幅（沿用原图那种"整块方形"的观感，不动）。
    // 两个文件是同一套画法生成出来的（角色立绘 + 右上角金色小房子 + 青色波形），只是外边形状不同。
    // ============================================
    override val icon: DrawableResource =
        if (Platform.contains(Platform.MacOS)) Res.drawable.app_icon_mac   // macOS：圆角方形 + 透明边
        else Res.drawable.app_icon                                          // Win/Linux：方形满幅（先不改）

    // ============================================
    // 【屏幕工作区】= 当前显示器的尺寸 − 任务栏/Dock/菜单栏（AWT 的 maximumWindowBounds 就是"能摆窗口的区域"）
    // 为什么用"工作区"而不是整块屏幕：整块屏幕会把窗口铺到任务栏底下，按钮被压住点不着。
    // 为什么用 runCatching 兜住：无图形环境（headless，比如纯命令行跑测试）里这个方法会抛异常；
    // 拿不到就返回 null → 后面退回 Constants 里的设计基准尺寸，绝不因为"问不到屏幕"就崩在启动阶段。
    // 只问一次（进程活着的期间屏幕尺寸不会变），所以存成普通 val 就够，不需要可观察状态。
    // ============================================
    private val workArea: Dimension? = runCatching {   // 屏幕工作区尺寸（拿不到 = null）
        GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds.size
    }.getOrNull()

    // 【属性覆写】初始窗口尺寸 —— 注意：启动时会立刻最大化（见下面的 BeginContent），
    // 所以这个尺寸的实际身份是"用户点还原之后回到多大"。它必须夹进屏幕工作区：
    // 在 1366×768 的笔记本上写死 1920×1080，一还原就会得到一个比屏幕还大、
    // 标题栏（连同还原/最大化按钮）够不着的窗口 —— 用户只能强杀进程。
    override val initSize: DpSize = DpSize(   // 初始窗口尺寸 = 还原尺寸（夹进屏幕）
        Constants.fitToScreen(Constants.WINDOW_WIDTH, workArea?.width ?: 0).dp,
        Constants.fitToScreen(Constants.WINDOW_HEIGHT, workArea?.height ?: 0).dp,
    )

    // 【属性覆写】最小窗口尺寸（窗口缩不到比这更小）—— 同样夹进屏幕：
    // "最小 1200×800"在小屏上等于"必然超出屏幕"，那会把窗口钉死成比屏幕还大。
    override val minSize: DpSize = DpSize(   // 最小窗口尺寸（夹进屏幕）
        Constants.fitToScreen(Constants.WINDOW_MIN_WIDTH, workArea?.width ?: 0).dp,
        Constants.fitToScreen(Constants.WINDOW_MIN_HEIGHT, workArea?.height ?: 0).dp,
    )

    // ============================================
    // 【默认最大化】用户要求（2026-10-03）："任何平台都改成默认全屏，就是屏幕全填充，
    //   不一定要进到那个特殊的全屏状态"。
    // 所以选【最大化】而不是独占全屏（WindowPlacement.Fullscreen）：
    //   · 最大化 = 填满屏幕工作区，但仍然是普通窗口：任务栏/Dock 还在、能还原、能最小化，
    //     多显示器与系统缩放由系统负责 —— 正是"屏幕全填充但不必进特殊全屏"要的效果；
    //   · 独占全屏会盖掉任务栏，而本工程没有任何"退出全屏"的快捷键，
    //     用户一旦进去只能靠标题栏按钮摸索 —— 风险大于收益，故不采用。
    //
    // 为什么放在 BeginContent、而不是 run() 之前：Rachel 框架在窗口内容的第一个 LaunchedEffect 里
    // 调 Fixup.swingWindowMaximizeBounds 设置 maximizedBounds（修 Windows 上"最大化会盖住任务栏"
    // 的 Swing 老 bug）。那个 LaunchedEffect 声明得比这里早，但"同一次组合里协程谁先跑"不该被依赖
    // —— 所以这里先**等一帧**再最大化，保证 maximizedBounds 已经就位，Windows 上不会闪一下盖住任务栏的窗口。
    //
    // 幂等：只在没最大化时才切（避免和框架自带的最大化按钮/双击标题栏打架）。
    // 还原路径完全沿用框架：标题栏的 CropSquare 按钮、或双击标题栏 → 回到 initSize 的窗口态。
    // ============================================
    @Composable
    override fun BeginContent() {   // 窗口内容开始前的钩子：这里只做"启动即最大化" + macOS 的 Dock 图标
        LaunchedEffect(Unit) {   // 只跑一次（换主题/重画都不会重跑）
            withFrameNanos { }   // 等第一帧过去：让框架先设好 maximizedBounds（Windows 的任务栏修复）
            // 【顶部菜单栏】把"保存/导入/导出"这些工程动作做专业（用户 2026-10-05 的要求）：
            //   macOS → 融进**系统菜单栏**（屏幕顶部，原生 UI，mac 独一份）；
            //   Windows/Linux → 窗口内的 JMenuBar。
            // 必须等首帧：Windows/Linux 那条路要"从窗口列表里找 Compose 窗口"，窗口没建好就找不到。
            tuner.app.NativeMenuBar.install(state)

            // ============================================
            // 【真正的液态玻璃】用户 2026-10-05："没有真正的 ios27 的液态玻璃的高级感。
            // 我说的液态玻璃可是**能透过本窗口看到底下一层窗口的颜色**的那种。"
            // → AppKit 的 NSVisualEffectView（blendingMode = behindWindow）：整窗背板，模糊窗口背后的内容。
            // 必须在首帧之后（那时 NSApp 才有窗口）；装上后 Compose 侧只要用半透明色，背板就透出来。
            // 装上/没装上都会打印一行日志（没装上是"没玻璃"，不影响使用）。
            // ============================================
            tuner.ui.MacVibrancy.install()
            if (!controller.maximize) controller.toggleMaximize()   // 没最大化就最大化（框架自带的切换）
            setDockIconOnMac()   // macOS：Dock 图标要单独设一次（见下面的说明）
            // 启动日志打一行：跟 GESTURE_BUILD 同样的用途 —— 确认跑的确实是新代码（窗口行为肉眼容易看错）
            println(
                "[启动] 平台 = $platform · 窗口默认最大化（屏幕工作区 ${workArea?.width ?: 0}x${workArea?.height ?: 0}，" +
                    "还原尺寸 ${initSize.width.value.toInt()}x${initSize.height.value.toInt()}）· " +
                    "标题栏 = ${if (Platform.contains(Platform.MacOS)) "macOS 圆点（左上角）" else "默认（右上角）"}"
            )
        }
    }

    // ============================================
    // 【macOS 的 Dock 图标】为什么不能只靠 override val icon：
    //   icon 交给 Compose 的 Window(icon=) 之后，落到 AWT 的是"窗口图标"；
    //   而 macOS 的 **Dock 图标是"应用程序图标"**，两者不是一个东西（各平台行为也不统一）。
    //   所以这里按 macOS 的官方途径（java.awt.Taskbar）再显式设一次 —— 用户明确要看 Dock 上的图标。
    // 三个细节：
    //   · 读的是同一份资源（Res.readBytes），不再往仓库里塞第二张图；
    //   · Taskbar 在没这个能力的环境（headless、部分 Linux）会抛异常 → runCatching 兜住，
    //     图标设不上只是不好看，绝不能让程序起不来；
    //   · LaunchedEffect 跑在 Compose 的主调度器上，桌面端就是 AWT 的 EDT，所以这里的
    //     Taskbar 调用天然在 EDT 上（AWT 的规矩：这类调用要走 EDT）。
    // ============================================
    private suspend fun setDockIconOnMac() {
        if (!Platform.contains(Platform.MacOS)) return   // 只有 macOS 需要（也是唯一有 Dock 的平台）
        runCatching {
            // macOS 用 squircle（圆角方形透明边）那一版 —— 和上面 override val icon 的选择保持一致
            val bytes = Res.readBytes("drawable/app_icon_mac.png")   // macOS 的图标资源
            val image = ImageIO.read(ByteArrayInputStream(bytes))
            // isSupported 是【实例方法】（不是静态方法）：先拿到 Taskbar 再问它支不支持设图标
            val taskbar = Taskbar.getTaskbar()
            if (image != null && taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) {
                taskbar.setIconImage(image)   // 设 Dock 图标
            }
        }.onFailure { println("[启动] Dock 图标设置失败（不影响使用）：${it.message}") }
    }

    // ============================================
    // 【状态放在应用级】整个工程唯一的一份 TunerState：放这里（应用级单例），
    // 让"关闭提示"（TopBar 的关闭动作）与"界面"（Content）都能拿到它 ——
    // 原来它建在 TunerScreen 的 remember 里，TopBar 那边根本够不着，关闭提示就没法拦。
    // ============================================
    val state = tuner.app.TunerState()

    // ============================================
    // 【覆写框架的窗口底色】框架的 Theme 会画一层 `background ?: colorTheme.background`（不透明），
    // 而且画在圆角裁剪**里面** —— 那层把液态玻璃背板整块盖住（用户实测："我从左上角圆角漏出来的
    // 看到了。你的玻璃垫在整个不透明的窗口的下方"）。框架把这里开成了 protected open（默认 null），
    // 所以在 mac 上覆写成**全透明**：背板的模糊直接当窗口的底，暗色由我们自己的 scrim 提供。
    // （非 mac 仍然返回 null = 用框架主题色，那两个平台本来就是不透明的扁平风格。）
    // ============================================
    override val background: androidx.compose.ui.graphics.Color?
        get() = tuner.ui.MacMaterials.windowBackground

    // 供测试/自检读取：框架读的是上面那个 protected 属性，这里只是把同一个值公开一份
    // （玻璃那条链路的正确性有自动化守卫 —— 见 MacGlassTransparencyTest，它要能拿到这个值）
    val windowBackground: androidx.compose.ui.graphics.Color? get() = background

    // 【界面插槽】框架画界面时会调用这个函数 —— 你唯一需要"填空"的地方
    // 真正的界面在 TunerScreen() 里（ui/TunerScreen.kt），这里只负责"接上去"
    @Composable
    override fun Content() {   // 框架画界面时调这里——你唯一要"填空"的地方
        tuner.ui.TunerScreen(state)   // 真正的界面（ui/TunerScreen.kt）；状态注入（应用级那一份）
    }

}

// ============================================
// 【入口】程序从这行开始执行
// fun main() = ... 是"表达式函数体"：函数体只有一行时省略花括号
// TunerApplication(args).run() 里是框架的一百多行启动代码（窗口创建/渲染循环/
// 事件分发/主题），你永远不用写 —— 这就是"框架"
// ============================================
// 【签名带上 args】为了支持 `--open <文件>`（创新清单 4.2：双击 .rachel 就打开）。
// 原来是无参 main()；改成 `main(args: Array<String>)` 是 JVM 的标准入口签名，启动方式不变。
fun main(args: Array<String>) {
    // ============================================
    // 【最先做的事：macOS 的两个 -D 属性】（分支：菜单融进"蓝框"）
    //   apple.laf.useScreenMenuBar = true → Swing 的 JMenuBar 搬到屏幕顶部（蓝框）
    //   apple.awt.application.name        → 蓝框里 App 菜单显示的名字（从 jar 跑默认是 "MainKt"）
    // ★ 时机是生死线：必须在 **AWT 初始化之前**设置（CrashGuard/建窗口都会初始化 AWT），
    //   晚了就无效 —— 所以放在 main() 的第一行，比崩溃兜底还早。
    // ============================================
    System.setProperty("apple.laf.useScreenMenuBar", "true")
    System.setProperty("apple.awt.application.name", "歌词打轴器")

    // 【第一件事】装崩溃兜底：任何线程的未捕获异常都写进 crash.log
    // （必须在建窗口之前装，否则启动阶段的异常照样没记录）
    tuner.app.CrashGuard.install()
    // 【--open 参数】存起来给界面层用（界面拿不到 main 的参数，见 StartupArgsHolder）
    tuner.app.StartupArgsHolder.set(args)

    // ============================================
    // 【macOS 文件关联的"双击打开"（创新清单 4.2，配合 build.gradle.kts 的 fileAssociations）】
    // macOS 与 Windows/Linux 的机制完全不同：
    //   · Windows/Linux：jpackage 把文件路径当【命令行参数】传给新进程 → 上面 StartupArgsHolder.set(args) 那条路；
    //   · macOS：双击关联文件走【Apple 事件（odoc）】—— app 没开就带参启动（args 那条路也认），
    //     **app 已开着时系统把文件投给 setOpenFileHandler**（此时没有新进程）→
    //     投进 StartupArgsHolder 的运行时队列，界面层监视到就打开。
    // 【时机】必须尽早注册（双击文件冷启动时，事件在启动后立刻到 —— 晚注册会丢文件）。
    // 【为什么不拦 --open】OpenFilesHandler 收到的事件独立于命令行参数，两条路互不干扰。
    // 【runCatching 兜底】无图形环境（headless）里 Desktop.getDesktop() 会抛异常 —— 打开失败
    //     只是没有"双击打开"这个入口，绝不能让程序起不来。
    // ============================================
    if (Platform.contains(Platform.MacOS)) {
        runCatching {
            java.awt.Desktop.getDesktop().setOpenFileHandler { event ->
                // 一个事件可能带多个文件（多选打开），逐个入队
                for (f in event.files) {
                    println("[启动] macOS 打开文件事件：${f.absolutePath}")
                    tuner.app.StartupArgsHolder.enqueueRuntimeOpen(f.absolutePath)
                }
            }
        }.onFailure { println("[启动] OpenFilesHandler 注册失败（双击 .rachel 打不开，不影响其他功能）：${it.message}") }
    }
    // 【实验分支：macOS 真原生装饰】默认不走 —— 只有显式 -Dtuner.nativeDecoration=true 才启用。
    // 走这条路时窗口由我们自己建（系统原生标题栏 + 真正的红黄绿），内容仍包在 Rachel 的主题里，
    // 细节与差距清单见 app/NativeWindow.kt 的文件头。
    if (Platform.contains(Platform.MacOS) && tuner.app.NATIVE_DECORATION_ENABLED) {
        println("[启动] 走【真原生装饰】实验路径（WindowDecoration.SystemDefault）")
        tuner.app.runWithNativeDecoration()
        return
    }
    // 【版本标记】这个项目最大的坑之一是"改了手势却以为没生效"：Compose Hot Reload
    // **不会**替换 pointerInput 里正在跑的手势协程，用户看到的还是旧行为（为这件事报障过三次）。
    // 所以启动时打一行带版本号的日志：确认自己跑的是不是新代码，看这一行最快。
    // 【主修饰键按平台写】macOS 上是 ⌘（用户 2026-10-05 指出 mac 的修饰键语义不同）——
    // 这行是排查"跑的是不是新代码"时第一眼看的日志，写错会把人带偏，所以走 Shortcuts。
    println(
        "[启动] 手势版本 = ${tuner.Constants.GESTURE_BUILD}" +
            "（单击=定位播放条；${tuner.app.Shortcuts.selectOnlyHint}=只选中）"
    )
    TunerApplication().run()
}   // 程序入口：建实例并跑起来
