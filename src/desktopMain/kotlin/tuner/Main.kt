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

// 借平台判断：macOS 的 Dock 图标要单独设一次，所以得知道自己在哪个平台
// （框架给的 platform 值，内部按 os.name 判定，不是自己再解析一遍系统信息）
import love.yinlin.platform.Platform
import love.yinlin.platform.platform

// 借平台上下文：全平台统一的单例 PlatformContext.Instance
import love.yinlin.foundation.PlatformContext

// 借懒引用：LazyReference + by 委托，让 app 变量全局可用
// ⚠️ 官方文档写的是 LazyStateReference，是笔误，真名在 love.yinlin.extension 包
import love.yinlin.extension.LazyReference

// 借 AWT 的屏幕信息：用来把"还原尺寸/最小尺寸"夹进屏幕工作区（全平台通用，见下面 workArea）
import java.awt.Dimension
import java.awt.GraphicsEnvironment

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
class TunerApplication : PlatformApplication<TunerApplication>(mApp, PlatformContext.Instance) {   // 整个窗口程序：继承 Rachel 的 PlatformApplication

    // 【属性覆写】窗口标题（框架留的平台配置插槽，不写就是空标题）
    override val title: String = "歌词打轴器 · lyrics-tuner"   // 窗口标题

    // ============================================
    // ============================================
    // 【界面插槽】框架画界面时会调用这个函数 —— 你唯一需要"填空"的地方
    // 真正的界面在 TunerScreen() 里（ui/TunerScreen.kt），这里只负责"接上去"
    @Composable
    override fun Content() {   // 框架画界面时调这里——你唯一要"填空"的地方
        tuner.ui.TunerScreen()   // 真正的界面（ui/TunerScreen.kt）
    }
}

// ============================================
// 【入口】程序从这行开始执行
// fun main() = ... 是"表达式函数体"：函数体只有一行时省略花括号
// TunerApplication().run() 里是框架的一百多行启动代码（窗口创建/渲染循环/
// 事件分发/主题），你永远不用写 —— 这就是"框架"
// ============================================
fun main() {
    // 【第一件事】装崩溃兜底：任何线程的未捕获异常都写进 crash.log
    // （必须在建窗口之前装，否则启动阶段的异常照样没记录）
    tuner.app.CrashGuard.install()
    // 【版本标记】这个项目最大的坑之一是"改了手势却以为没生效"：Compose Hot Reload
    // **不会**替换 pointerInput 里正在跑的手势协程，用户看到的还是旧行为（为这件事报障过三次）。
    // 所以启动时打一行带版本号的日志：确认自己跑的是不是新代码，看这一行最快。
    println("[启动] 手势版本 = ${tuner.Constants.GESTURE_BUILD}（单击=定位播放条；Ctrl+单击=只选中）")
    TunerApplication().run()
}   // 程序入口：建实例并跑起来
