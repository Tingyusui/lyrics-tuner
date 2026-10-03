// ============================================
// 【NativeWindow.kt】"真原生装饰"的可行性验证（本分支实验，只在 macOS 上启用）
//
// 【要解决的问题】macOS 上拿不到系统原生的红黄绿按钮 —— 因为 Rachel 的窗口把
//   `undecorated = true, transparent = true` 写死在 PlatformApplication.desktop.kt 里。
//   自绘一套（ui/MacTopBar.kt）能做到"像"，但永远拿不到系统级行为（Mission Control 窗口预览、
//   ⌥+绿点缩放、贴边分屏、系统 hover 动画）。
//
// 【这条路的思路：不改上游，自己建窗口】框架的 `run()` 不可覆写，但它其实只做三件事：
//   ① 建窗口（Window(undecorated = true, …)）
//   ② 把内容包进 `ComposedLayout`（**public**，Rachel 的整套主题就在里面）
//   ③ 初始化 LazyReference 与 StartupPool（**internal**，外边够不着）
//   而 Compose Desktop 1.11 自己支持 `WindowDecoration.SystemDefault`（= 系统原生标题栏 + 三个圆点）。
//   所以这里：**自己 new 一个 TunerApplication 实例**（构造器是 public），自己建 Window（用
//   SystemDefault 装饰），内容直接调它的 `ComposedLayout { TunerScreen() }` —— 主题照旧生效。
//   关键点：我们**不调用**框架的 TopBar，所以不会出现"原生栏 + 自绘栏"两层标题栏。
//
// 【已验证的小前提】
//   · `app`（框架的全局 LazyReference）在主源码里没有任何地方读 —— 不初始化它不会炸；
//   · `TunerScreen(state = remember { TunerState() })` 可以无参调用；
//   · `CrashGuard` 在 main() 里已经先装好了（和走框架那条路一样）。
//
// 【⚠️ 这是 PoC，不是"直接换掉"】差距清单（验证通过后要逐条评估）：
//   · 框架的托盘（Tray）、深链（DeepLink）、圆角/边框、DragArea 拖拽区、`Fixup` 那两处平台修补
//     （Windows 最大化边界、最小尺寸）都不在这条路上 —— 要么自己补，要么接受欠缺；
//   · 关闭流程从 `exitApplication` 换成框架那套 `destroyPoolBefore()` 的收尾；
//   · 系统标题栏会占掉一条高度（约 28pt），界面整体下移 —— 布局断言（离屏 1920×1080）不受影响，
//     但真机上要给轨道区重新分配高度。
//   所以默认**不启用**：只有显式加 `-Dtuner.nativeDecoration=true`（或 Gradle 的
//   `-Ptuner.nativeDecoration=true`）才会走这条路，方便对比评审。
// ============================================
package tuner.app

// 借 Compose 的窗口 API：application/Window/rememberWindowState/装饰类型
// （WindowDecoration 目前是实验 API，所以下面要 @OptIn —— 这也是这条路"能走但要留意版本"的证据）
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowDecoration
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState

// 借本工程：常量（尺寸基准）、应用类（提供 ComposedLayout）、界面
import tuner.Constants
import tuner.TunerApplication
import tuner.ui.TunerScreen

// 【窗口标题】框架那边的 title 是 protected，这里读不到，所以 PoC 里单独写一份（真要用就提成常量）
private const val NATIVE_WINDOW_TITLE = "歌词打轴器 · lyrics-tuner"

/**
 * 【启用开关】有没有加 `-Dtuner.nativeDecoration=true`（build.gradle.kts 里会用 Gradle 属性转成 JVM 参数）
 * 为什么用开关而不是直接替换：这条路还没验完（见文件头的差距清单），默认必须走原来的框架窗口。
 */
val NATIVE_DECORATION_ENABLED: Boolean = System.getProperty("tuner.nativeDecoration") == "true"

/**
 * 用"系统原生装饰"的窗口跑起整个界面（仅 macOS 实验用）。
 * 和 `TunerApplication().run()` 的区别：窗口由我们建（能指定 SystemDefault 装饰），
 * 内容仍走 Rachel 的 ComposedLayout（主题/CompositionLocal 不变）。
 */
@OptIn(ExperimentalComposeUiApi::class)   // WindowDecoration.SystemDefault 是实验 API（CMP 1.11）
fun runWithNativeDecoration() {
    val app = TunerApplication()   // 自己 new：不走框架的 run()，但仍能借用它的主题包装
    application {
        val windowState = rememberWindowState(
            placement = WindowPlacement.Maximized,                       // 和主分支一致：启动即最大化
            size = DpSize(Constants.WINDOW_WIDTH.dp, Constants.WINDOW_HEIGHT.dp),   // 还原尺寸（设计基准）
        )
        Window(
            onCloseRequest = ::exitApplication,                          // PoC：直接退出（框架那条路还有池收尾）
            title = NATIVE_WINDOW_TITLE,
            state = windowState,
            decoration = WindowDecoration.SystemDefault,                 // ★ 关键一行：系统原生标题栏 + 红黄绿
        ) {
            // 【验证用的一行】把窗口真实的装饰状态打出来：
            //   isUndecorated = false → AWT 窗口是"有装饰"的，也就是说系统标题栏（含红黄绿）真的在；
            //   走框架那条路时这里是 true（undecorated = true 写死）。这是 PoC "成没成"的硬证据。
            androidx.compose.runtime.LaunchedEffect(Unit) {
                println("[启动] 真原生装饰：window.isUndecorated = ${window.isUndecorated}（false 才说明系统标题栏在）")
            }
            // 只包内容：**不**画自绘 TopBar，所以不会出现两层标题栏
            app.ComposedLayout { TunerScreen() }
        }
    }
}
