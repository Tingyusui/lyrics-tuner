// 应用外壳：Rachel 的固定开局写法。整个窗口程序从这里启动，界面在 ui/TunerScreen.kt 里。
package tuner

import androidx.compose.ui.unit.DpSize

import androidx.compose.ui.unit.dp

import androidx.compose.runtime.Composable

import androidx.compose.runtime.LaunchedEffect

// withFrameNanos：挂起到"下一帧"（保证框架先设好 maximizedBounds，见 BeginContent）
import androidx.compose.runtime.withFrameNanos

// ★ 应用类必须继承 Rachel 的 PlatformApplication（框架"反过来调用你"）
import love.yinlin.compose.PlatformApplication

// 标题栏按平台分叉：macOS 用框架默认栏（菜单在屏幕顶部系统菜单栏）；Win/Linux 用自绘栏，
// 把菜单内嵌进标题栏（窗口是无边框自绘标题栏，Swing 的 jMenuBar 只能堆在标题栏外面 —— 见 ui/MenuTopBar.kt）
import love.yinlin.compose.DefaultTopBar
import love.yinlin.compose.WindowController

// macOS 的 Dock 图标要单独设一次，所以要知道平台（框架的值，内部按 os.name 判定）
import love.yinlin.platform.Platform
import love.yinlin.platform.platform

import org.jetbrains.compose.resources.DrawableResource

// 框架的 icon 插槽要求 DrawableResource；图标本体在 src/desktopMain/composeResources/drawable/
import tuner.resources.Res
import tuner.resources.app_icon
import tuner.resources.app_icon_mac   // macOS 专用：圆角方形 + 透明边（按平台二选一，见下面 icon 覆写）

import love.yinlin.foundation.PlatformContext

// ⚠️ 官方文档写的 LazyStateReference 是笔误，真名在 love.yinlin.extension 包
import love.yinlin.extension.LazyReference

// AWT 的屏幕信息（把"还原尺寸/最小尺寸"夹进屏幕工作区）与 Dock/任务栏图标
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.Taskbar
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

// Rachel 的固定开局三行：先声明"将会有一个 TunerApplication"（用到才建），再用 by 委托全局访问。
private val mApp = LazyReference<TunerApplication>()   // 全局唯一实例的"懒引用"（Rachel 的 LazyReference：用到才建）

val app: TunerApplication by mApp   // 方便外部拿这个实例（by mApp = 委托给它）

// 整个窗口程序：继承 Rachel 的 PlatformApplication。
class TunerApplication(private val startupArgs: Array<String> = emptyArray()) : PlatformApplication<TunerApplication>(mApp, PlatformContext.Instance) {   // 整个窗口程序：继承 Rachel 的 PlatformApplication

    override val title: String = "歌词打轴器 · lyrics-tuner"   // 窗口标题

    // ★ 必须自己给 icon：框架的 icon 插槽默认 null，而 WindowController 对 null 的处理是
    // rememberVectorPainter(Icons.ComposeMultiplatform) —— 不覆写的话标题栏和 Dock 上就是 Compose 官方 logo。
    // macOS 用 app_icon_mac（Big Sur 栅格 80.5% + squircle 圆角 + 透明边），Win/Linux 用满幅方形的 app_icon。
    override val icon: DrawableResource =
        if (Platform.contains(Platform.MacOS)) Res.drawable.app_icon_mac   // macOS：圆角方形 + 透明边
        else Res.drawable.app_icon                                          // Win/Linux：方形满幅（先不改）

    // 屏幕工作区 = 显示器尺寸 − 任务栏/Dock/菜单栏（用整块屏幕会把窗口铺到任务栏底下、按钮点不着）。
    // runCatching 给无图形环境（headless，跑测试）兜底：拿不到就 null → 退回设计基准尺寸。
    private val workArea: Dimension? = runCatching {   // 屏幕工作区尺寸（拿不到 = null）
        GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds.size
    }.getOrNull()

    // 启动时会立刻最大化，所以这个尺寸的实际身份是"用户点还原之后回到多大"。
    // ★ 必须夹进屏幕工作区：在 1366×768 上写死 1920×1080，一还原就是够不着标题栏的窗口 —— 只能强杀进程。
    override val initSize: DpSize = DpSize(   // 初始窗口尺寸 = 还原尺寸（夹进屏幕）
        Constants.fitToScreen(Constants.WINDOW_WIDTH, workArea?.width ?: 0).dp,
        Constants.fitToScreen(Constants.WINDOW_HEIGHT, workArea?.height ?: 0).dp,
    )

    // 同样夹进屏幕："最小 1200×800"在小屏上等于"必然超出屏幕"，会把窗口钉死成比屏幕还大。
    override val minSize: DpSize = DpSize(   // 最小窗口尺寸（夹进屏幕）
        Constants.fitToScreen(Constants.WINDOW_MIN_WIDTH, workArea?.width ?: 0).dp,
        Constants.fitToScreen(Constants.WINDOW_MIN_HEIGHT, workArea?.height ?: 0).dp,
    )

    // 选【最大化】而不是独占全屏：最大化仍填满工作区且是普通窗口（任务栏/Dock 还在、能还原、多显示器与
    // 系统缩放由系统负责）；独占全屏会盖掉任务栏，而本工程没有"退出全屏"的快捷键 —— 风险大于收益。
    // ★ 放在 BeginContent 而不是 run() 之前：框架在窗口内容的第一个 LaunchedEffect 里调
    // Fixup.swingWindowMaximizeBounds（修 Windows"最大化盖住任务栏"的 Swing 老 bug），而"同一次组合里协程
    // 谁先跑"不该被依赖，所以先等一帧再最大化。幂等：只在没最大化时才切（免得和框架的最大化按钮打架）。
    @Composable
    override fun BeginContent() {   // 窗口内容开始前的钩子：这里只做"启动即最大化" + macOS 的 Dock 图标
        LaunchedEffect(Unit) {   // 只跑一次（换主题/重画都不会重跑）
            withFrameNanos { }   // 等第一帧过去：让框架先设好 maximizedBounds（Windows 的任务栏修复）
            // macOS 的系统菜单栏必须等首帧：要"从窗口列表里找 Compose 窗口"，窗口没建好就找不到
            tuner.app.NativeMenuBar.install(state)
            if (!controller.maximize) controller.toggleMaximize()   // 没最大化就最大化（框架自带的切换）
            setDockIconOnMac()   // macOS：Dock 图标要单独设一次（见下面的说明）
            println(
                "[启动] 平台 = $platform · 窗口默认最大化（屏幕工作区 ${workArea?.width ?: 0}x${workArea?.height ?: 0}，" +
                    "还原尺寸 ${initSize.width.value.toInt()}x${initSize.height.value.toInt()}）"
            )
        }
    }

    // 光靠 override val icon 不够：那落到 AWT 的是"窗口图标"，而 macOS 的 **Dock 图标是"应用程序图标"**。
    // 所以按官方途径（java.awt.Taskbar）再设一次。Taskbar 在 headless/部分 Linux 会抛异常 → runCatching 兜住
    //（图标设不上只是不好看，不能让程序起不来）；LaunchedEffect 的调度器在桌面端就是 AWT 的 EDT。
    private suspend fun setDockIconOnMac() {
        if (!Platform.contains(Platform.MacOS)) return   // 只有 macOS 需要（也是唯一有 Dock 的平台）
        runCatching {
            val bytes = Res.readBytes("drawable/app_icon_mac.png")   // 与上面 override val icon 的选择保持一致
            val image = ImageIO.read(ByteArrayInputStream(bytes))
            // isSupported 是【实例方法】（不是静态方法）：先拿到 Taskbar 再问它支不支持设图标
            val taskbar = Taskbar.getTaskbar()
            if (image != null && taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) {
                taskbar.setIconImage(image)   // 设 Dock 图标
            }
        }.onFailure { println("[启动] Dock 图标设置失败（不影响使用）：${it.message}") }
    }

    // 状态放应用级：关闭提示（TopBar 的关闭动作）与界面（Content）都要拿到它。
    // 原来它建在 TunerScreen 的 remember 里，TopBar 那边够不着，关闭提示就没法拦。
    val state = tuner.app.TunerState()

    @Composable
    override fun Content() {   // 框架画界面时调这里——你唯一要"填空"的地方
        tuner.ui.TunerScreen(state)   // 真正的界面（ui/TunerScreen.kt）；状态注入（应用级那一份）
    }

    // 关闭只有框架这一条路（标题栏关闭按钮 → onExit），所以把 onExit 包一层：
    // 有未保存的改动就先问（保存并退出 / 不保存退出 / 取消）。
    // macOS 仍是框架默认栏；Win/Linux 换成内嵌菜单的自绘栏（见 ui/MenuTopBar.kt）。
    @Composable
    override fun TopBar(controller: WindowController, onExit: () -> Unit) {
        if (Platform.contains(Platform.MacOS)) {
            DefaultTopBar(controller, onExit = { tuner.ui.CloseGuard.confirmBeforeExit(state, onExit) })
        } else {
            tuner.ui.MenuTopBar(controller, state, onExit = { tuner.ui.CloseGuard.confirmBeforeExit(state, onExit) })
        }
    }
}

// main 带 args 是为了支持 `--open <文件>`（双击 .rachel 就打开），仍是 JVM 标准入口签名。
fun main(args: Array<String>) {
    // macOS 屏幕顶部系统菜单栏：必须在任何 AWT 类初始化之前设（下面 PlatformAudit 一行就会拉起 Toolkit）。
    // 不设的话 jMenuBar 会渲染在窗口内 —— 那是 Win/Linux 的样式，不是 mac 的。
    if (Platform.contains(Platform.MacOS)) System.setProperty("apple.laf.useScreenMenuBar", "true")
    println("[启动] " + tuner.app.PlatformAudit.describe())   // 一行说清这个平台上哪些能力成立（用户报障时先看这行）
    // 装崩溃兜底必须在建窗口之前，否则启动阶段的异常照样没记录。
    tuner.app.CrashGuard.install()
    tuner.app.StartupArgsHolder.set(args)   // 界面层拿不到 main 的参数，所以存起来给它用
    // ★ 这行是为了"改了手势却以为没生效"：Compose Hot Reload 不会替换 pointerInput 里正在跑的手势协程，
    // 看版本号最快确认跑的是不是新代码（为这件事报障过三次）。修饰键走 Shortcuts 保证 mac 显示 ⌘。
    println(
        "[启动] 手势版本 = ${tuner.Constants.GESTURE_BUILD}" +
            "（单击=定位播放条；${tuner.app.Shortcuts.selectOnlyHint}=只选中）"
    )
    TunerApplication().run()
}   // 程序入口：建实例并跑起来
