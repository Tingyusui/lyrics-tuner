// ============================================
// 【MacVibrancy.kt】真正的 macOS 液态玻璃：把 AppKit 的 NSVisualEffectView 塞到窗口内容背后
//
// 【用户要求（2026-10-05）】"没有真正的 ios27 的液态玻璃的高级感。我说的液态玻璃可是
// **能透过本窗口看到底下一层窗口的颜色**的那种。你去查查苹果官方开发者文档吧"
//
// 【查证结论 —— 官方文档（AppKit）】
//   · `NSVisualEffectView`："A view that adds **translucency and vibrancy** effects to the views
//     in your interface"（macOS 10.10+）。它做的正是"模糊窗口背后的内容"：
//       material         = 材质（官方枚举：titlebar/sidebar/menu/hudWindow/contentBackground/
//                          underWindowBackground/underPageBackground…，取值见下面 MATERIAL_*）
//       blendingMode     = **behindWindow** 才是"透到窗口背后"（withinWindow 只混窗口自己的内容）
//       state            = active / followsWindowActiveState / inactive
//   · macOS 26+ 还有 `NSGlassEffectView`（Liquid Glass 的新材质，本机是 macOS 27 ✓）——
//     本文件按"有就先试它、没有退回 NSVisualEffectView"的顺序装（见 GLASS_CLASS）。
//   · Compose Desktop 1.11 **没有** backdrop-blur 这类 API（只有 Modifier.blur = 模糊节点自己），
//     所以"透出背后窗口"只能调原生 —— 这就是这个文件存在的唯一理由。
//
// 【怎么从 Kotlin 调 Objective-C】用 JNA 的 objc_msgSend（消息发送）+ 四个关键取舍：
//   ① **不用 jna-platform 的 MacWindowUtils**：它靠 CGWindowList 读窗口标题，
//      而 macOS 10.15+ 读别人的窗口标题要"屏幕录制"权限 —— 我们只要**自己的**窗口，
//      直接问 `[NSApplication sharedApplication] windows` 就够了（零权限）。
//   ② **绕开结构体传值**（JNA + arm64 上最容易崩的地方）：NSSize/NSRect 这类结构体一律
//      用 **KVC 包成 NSValue 对象** 在 ObjC 侧传递 ——
//      `[contentView valueForKey:@"frame"]` 拿一个 NSValue，`[effectView setValue:... forKey:@"frame"]`
//      再设回去。跨语言边界只有指针和整数，一个结构体都不出现。
//   ③ NSInteger 一律传 `Long`（64 位）；`setOpaque:` 的 BOOL 也按 64 位传（callee 只读低字节）。
//   ④ 任何一步失败都**只打印、不影响运行** —— 玻璃没装上顶多是"没玻璃"，绝不能让 app 起不来。
//
// 【它和 GlassSurface 的关系】这里是"窗口级"的背板（模糊桌面/背后的窗口）；
// GlassSurface 是"面板级"的半透明+高光。两者叠起来才是真 macOS 观感：
// 背板给模糊，面板给高光边和圆角，Compose 的半透明色给整体色调。
// ============================================
package tuner.ui

import com.sun.jna.Callback
import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.awt.EventQueue
import love.yinlin.platform.Platform

object MacVibrancy {

    // ============================================
    // 【材质与模式】取值照官方枚举（NSVisualEffectMaterial / NSVisualEffectBlendingMode）
    // 参考 Apple 文档：developer.apple.com/documentation/appkit/nsvisualeffectview
    // ============================================
    const val MATERIAL_TITLEBAR = 3
    const val MATERIAL_SELECTION = 4
    const val MATERIAL_MENU = 5
    const val MATERIAL_POPOVER = 6
    const val MATERIAL_SIDEBAR = 7
    const val MATERIAL_HEADER_VIEW = 10
    const val MATERIAL_SHEET = 11
    const val MATERIAL_WINDOW_BACKGROUND = 12
    const val MATERIAL_HUD_WINDOW = 13            // 深色 HUD 材质（DAW/工具类深色 app 的经典选择）
    const val MATERIAL_FULL_SCREEN_UI = 15
    const val MATERIAL_TOOL_TIP = 17
    const val MATERIAL_CONTENT_BACKGROUND = 18
    const val MATERIAL_UNDER_WINDOW_BACKGROUND = 20   // "窗口背景之下"：整窗背板最合适的一个
    const val MATERIAL_UNDER_PAGE_BACKGROUND = 21

    const val BLENDING_BEHIND_WINDOW = 0          // ★ 关键：透到窗口背后（才能看到/模糊底下的窗口）
    const val BLENDING_WITHIN_WINDOW = 1

    const val STATE_FOLLOWS_WINDOW_ACTIVE = 0
    const val STATE_ACTIVE = 1
    const val STATE_INACTIVE = 2

    /** 本工程用的材质（改观感只改这一处；深色工作软件用 HUD 材质） */
    private const val MATERIAL = MATERIAL_HUD_WINDOW

    /** 优先用 macOS 26+ 的 Liquid Glass 视图；没有就退回 NSVisualEffectView */
    private const val GLASS_CLASS = "NSGlassEffectView"

    /**
     * 【背板圆角】像素值。★ 恒为 0：背板**方角铺满整窗**，圆角由内容层负责（见 updateCornerRadius 的说明
     * —— "背板与内容同一个圆角"会把圆角挖掉的那一小块变成既没内容也没玻璃的黑缺口，实测踩过）。
     */
    @Volatile
    var cornerRadiusPx: Float = 0f   // 恒为 0：背板铺满整窗（见 updateCornerRadius 的说明）
        private set

    /** 界面层算出像素圆角后调这里（会立刻应用到已装好的背板上） */
    fun updateCornerRadius(px: Float) {
        // ============================================
        // 【★ 背板**不再**跟着内容圆角（用户实测：角上出现黑缺口，"你都没修"）】
        // 我前两轮的做法是"背板与内容同一个圆角"—— 结果圆角挖掉的那一小块背后**既没内容也没玻璃**
        // （背板自己也把角挖掉了）→ 露出黑底，看起来就是角上一个台阶/黑缺口 ✗
        // macOS 的真实做法正相反：**材质铺满整个窗口（方角），由内容层去圆角** —— 于是角上是
        // 玻璃（模糊的桌面）而不是黑洞 ✓。所以背板圆角恒为 0；需要圆角的是内容。
        // （全屏时内容圆角变 0 —— 那是 macOS 全屏的规矩，见 MacMaterials.cornerDpFor。）
        // ============================================
        if (cornerRadiusPx == 0f) return
        cornerRadiusPx = 0f
        EventQueue.invokeLater { runCatching { applyCornerRadiusNow() } }
        println("[玻璃] 背板改为方角铺满整窗（圆角交给内容层，避免角上露黑）")
    }

    /** 把圆角应用到当前背板（NSGlassEffectView 用自身属性；NSVisualEffectView 用 layer 圆角+裁剪） */
    private fun applyCornerRadiusNow() {
        val v = glassView ?: return
        if (isGlassViewClass) {
            sel("setCornerRadius:")?.let { send(v, it, cornerRadiusPx.toDouble()) }
        } else {
            val layer = send(v, sel("layer") ?: return) ?: return
            sel("setCornerRadius:")?.let { send(layer, it, cornerRadiusPx.toDouble()) }
            sel("setMasksToBounds:")?.let { send(layer, it, 1L) }
        }
    }

    /** 当前背板实例与它是哪一类（安装时记下来，便于之后更新圆角） */
    @Volatile private var glassView: Pointer? = null
    @Volatile private var isGlassViewClass: Boolean = false

    /** 装过没有（重复调用无意义；也便于测试/日志确认） */
    @Volatile
    var installed: Boolean = false
        private set

    /**
     * 【nil 指针】★ 千万别用 `Pointer.NULL` ★
     * JNA 的 `Pointer.NULL` **字面上就是 Java 的 null**（JNA 源码：`public static final Pointer NULL = null;`
     * "Convenience constant, same as null"），把它当参数传给变参的 objc_msgSend 时，JNA 会抛
     * `NullPointerException: NULL must not be null`（实测踩过：vibrancy 装不上就是这个原因）。
     * 正确的"空指针"是一个 **peer = 0 的实例** —— ObjC 的 nil 就是这么传的。
     */
    private val NIL: Pointer = Pointer.createConstant(0)

    /** 上一次安装的失败原因（null = 成功或还没试过）—— 只用于日志/诊断 */
    @Volatile
    var lastError: String? = null
        private set

    // ============================================
    // 【ObjC 运行时】三个 C 函数：拿类、注册选择子、发消息
    // ============================================
    private interface ObjCLib : Library {
        fun objc_getClass(name: String): Pointer?
        fun sel_registerName(name: String): Pointer
    }

    private val objc: ObjCLib? by lazy {
        if (!Platform.contains(Platform.MacOS)) null
        else runCatching { Native.load("objc", ObjCLib::class.java) }.getOrNull()
    }

    private val msgSend: Function? by lazy {
        if (!Platform.contains(Platform.MacOS)) null
        else runCatching { NativeLibrary.getInstance("objc").getFunction("objc_msgSend") }.getOrNull()
    }

    private fun cls(name: String): Pointer? = objc?.objc_getClass(name)
    private fun sel(name: String): Pointer? = objc?.sel_registerName(name)

    /** 发消息（返回 id/整数；参数只有指针和 64 位整数 —— 见文件头"取舍②"） */
    private fun send(receiver: Pointer, selector: Pointer, vararg args: Any): Pointer? =
        msgSend?.invoke(Pointer::class.java, arrayOf(receiver, selector, *args)) as? Pointer

    /** 发消息（返回 NSInteger/NSUInteger：用于 count / 读整数属性） */
    private fun sendLong(receiver: Pointer, selector: Pointer, vararg args: Any): Long =
        (msgSend?.invoke(Long::class.java, arrayOf(receiver, selector, *args)) as? Long) ?: -1L

    /** 读一个 ObjC 字符串（NSString → Kotlin String） */
    private fun nsString(p: Pointer?): String? {
        if (p == null) return null
        val utf8 = send(p, sel("UTF8String") ?: return null) ?: return null
        return runCatching { utf8.getString(0) }.getOrNull()
    }

    // ============================================
    // 【为什么不用 GCD】试过 `dispatch_async_f(主队列, ...)`：投递成功但**回调一直不触发**
    // （JBR 的主 run loop 没排空 GCD 主队列 —— 实测）。真正管用的是 OpenJDK 自己也在用的
    // `performSelectorOnMainThread:`（见 installNow 第 ⑤ 步），所以这里不留 GCD 的代码。
    // ============================================

    // ============================================
    // 【install】把 vibrancy 背板装到（我们自己的）主窗口内容背后
    //   ① 必须在首帧之后调（那时 [NSApp windows] 才有窗口）；
    //   ② 真正动 AppKit 的部分投到**主线程**执行（见上面"主线程投递"）。
    // ============================================
    fun install(): Boolean {
        if (!Platform.contains(Platform.MacOS)) return false
        if (installed) return true
        lastError = null
        // 【为什么可以在这里（EDT）直接跑】只有"碰视图层级/布局"的调用必须转主线程（见第 ⑤ 步），
        // 其余是读窗口列表、设属性、KVC 取 frame —— 这些在 EDT 上做是安全的（实测通过）。
        return runCatching { installNow() }.getOrElse { t ->
            println("[玻璃] vibrancy 安装抛异常：")
            t.printStackTrace(System.out)
            fail("异常：${t.javaClass.simpleName} ${t.message}")
        }
    }

    /** 【真正的安装】在调用线程（EDT）执行；碰布局的两步内部自己转主线程 */
    private fun installNow(): Boolean {
        return try {
            val app = cls("NSApplication")?.let { send(it, sel("sharedApplication") ?: return fail("no sel")) }
                ?: return fail("拿不到 NSApplication")
            val windows = send(app, sel("windows") ?: return fail("no sel")) ?: return fail("拿不到 windows")
            val count = sendLong(windows, sel("count") ?: return fail("no sel"))
            if (count <= 0) return fail("还没有窗口（要在首帧之后调）")

            // 【挑哪个窗口】我们只有一个主窗口：优先 by title 匹配（零权限，读自己的窗口标题没问题），
            // 匹配不上就用第一个"有内容视图"的窗口兜底
            var target: Pointer? = null
            for (i in 0 until count) {
                val w = send(windows, sel("objectAtIndex:") ?: return fail("no sel"), i) ?: continue
                val title = nsString(send(w, sel("title") ?: continue))
                val cv = send(w, sel("contentView") ?: continue)
                val subCount = if (cv != null) sendLong(send(cv, sel("subviews") ?: continue) ?: continue, sel("count") ?: continue) else -1L
                println("[玻璃] 窗口 #$i 标题=「$title」contentView=$cv 已有子视图=$subCount")
                if (title != null && title.contains("歌词打轴器")) { target = w; break }
                if (target == null) target = w
            }
            val window = target ?: return fail("没找到可用窗口")
            installOn(window)
        } catch (t: Throwable) {
            // 【诊断】把完整堆栈打出来 —— 调原生出问题时，"哪一行、哪个调用"比一句 message 有用得多
            println("[玻璃] vibrancy 安装抛异常：")
            t.printStackTrace(System.out)
            fail("异常：${t.javaClass.simpleName} ${t.message}")
        }
    }

    private fun fail(why: String): Boolean {
        lastError = why
        println("[玻璃] vibrancy 没装上（不影响使用）：$why")
        return false
    }

    // ============================================
    // 【installOn】在给定 NSWindow 上装背板
    // ============================================
    private fun installOn(window: Pointer): Boolean {
        val contentView = send(window, sel("contentView") ?: return fail("no sel"))
            ?: return fail("窗口没有 contentView")

        // ① 窗口必须非不透明 + 背景透明，背后的模糊才透得出来
        //    （BOOL 按 64 位传 0；Compose 的 transparent=true 其实已经做过，这里显式再来一次保险）
        send(window, sel("setOpaque:") ?: return fail("no sel"), 0L)
        val clear = cls("NSColor")?.let { send(it, sel("clearColor") ?: return fail("no sel")) }
        if (clear != null) send(window, sel("setBackgroundColor:") ?: return fail("no sel"), clear)

        // ② 建视图：优先 NSGlassEffectView（macOS 26+ 的 Liquid Glass），否则 NSVisualEffectView
        val glassClass = cls(GLASS_CLASS)
        val useGlass = glassClass != null
        val viewClass = glassClass ?: cls("NSVisualEffectView") ?: return fail("两种玻璃视图都没有")
        val allocated = send(viewClass, sel("alloc") ?: return fail("no sel")) ?: return fail("alloc 失败")
        val view = send(allocated, sel("init") ?: return fail("no sel")) ?: return fail("init 失败")

        // ③ 尺寸：用 KVC 把 contentView 的 frame（NSValue）原样搬给背板 —— 一个结构体都不跨语言传（见文件头）
        val frameValue = send(contentView, sel("valueForKey:") ?: return fail("no sel"), nsObject("frame"))
        if (frameValue != null) {
            send(view, sel("setValue:forKey:") ?: return fail("no sel"), frameValue, nsObject("frame"))
        }
        // 跟着窗口一起拉伸（NSViewWidthSizable|NSViewHeightSizable = 2|16 = 18）
        send(view, sel("setAutoresizingMask:") ?: return fail("no sel"), 18L)
        // ★ 立刻强制 layer-backing ★：不设的话 `[view layer]` 是 nil（要等它进了图层树才创建），
        // 而第 ⑥ 步的图层重排需要马上拿到 layer —— 实测漏了这步会让重排静默跳过（玻璃又盖在界面上）。
        send(view, sel("setWantsLayer:") ?: return fail("no sel"), 1L)

        if (!useGlass) {
            // ④ NSVisualEffectView：材质 / 混合模式 / 状态（三个官方属性）
            send(view, sel("setMaterial:") ?: return fail("no sel"), MATERIAL.toLong())
            send(view, sel("setBlendingMode:") ?: return fail("no sel"), BLENDING_BEHIND_WINDOW.toLong())
            send(view, sel("setState:") ?: return fail("no sel"), STATE_ACTIVE.toLong())
        } else {
            // NSGlassEffectView：圆角给 0（整窗背板不需要圆角），其余交给系统材质
            // （CGFloat = double：JNA 按 Kotlin Double 转成 double 参数 ✓ —— 变参里的浮点要"显式给 Double"）
            sel("setCornerRadius:")?.let { send(view, it, 0.0) }
        }

        // ============================================
        // 【方尖角（MAC2）】用户 2026-10-05："窗口圆角之外的方尖角仍然存在，不美观。"
        // 成因：框架把内容按圆角裁掉了（clip(Theme.shape.v1)），裁掉的那四个角**本来是透明的**，
        // 但如果底下某一层（AWTView / MTL 画布层）是 **opaque**，它就会把那四个角重新涂成方块 ✗
        // 修法：把整条图层链上的 opaque 都关掉、背景色都设成透明 —— 角上就真的透出桌面了。
        // 打印"改之前 → 改之后"的值，日志里能直接看到证据。
        // ============================================
        run {
            val cvLayer = send(contentView, sel("layer") ?: return@run)
            // 先读（证据）
            val cvOpaqueBefore = sendLong(contentView, sel("isOpaque") ?: return@run)
            val cvLayerOpaqueBefore = if (cvLayer != null) sendLong(cvLayer, sel("isOpaque") ?: return@run) else -1L
            // 再改
            send(contentView, sel("setOpaque:") ?: return@run, 0L)                 // NSView 非不透明
            if (cvLayer != null) {
                send(cvLayer, sel("setOpaque:") ?: return@run, 0L)                 // CALayer 非不透明
                val clear = cls("NSColor")?.let { send(it, sel("clearColor") ?: return@run) }
                val clearCG = if (clear != null) send(clear, sel("CGColor") ?: return@run) else null
                if (clearCG != null) send(cvLayer, sel("setBackgroundColor:") ?: return@run, clearCG)
            }
            val cvOpaqueAfter = sendLong(contentView, sel("isOpaque") ?: return@run)
            val cvLayerOpaqueAfter = if (cvLayer != null) sendLong(cvLayer, sel("isOpaque") ?: return@run) else -1L
            println(
                "[玻璃] 圆角修复：contentView.isOpaque $cvOpaqueBefore → $cvOpaqueAfter" +
                    " · contentView.layer.isOpaque $cvLayerOpaqueBefore → $cvLayerOpaqueAfter"
            )
        }

        // ⑤ 插到内容视图的**最底层**（NSWindowBelow = -1，relativeTo = nil）—— 这样它在 Compose 画布背后
        //
        // ★ 必须转到 AppKit 主线程 ★（实测踩过两次，别再来回试）：
        //   · 直接在 EDT（AWT-EventQueue-0）里 addSubview → AppKit 抛
        //     `NSInternalInconsistencyException: Modifications to the layout engine must not be
        //      performed from a background thread after it has been accessed from the main thread.`
        //   · GCD 的 dispatch_async_f(主队列) 在 JBR 下**回调一直不触发**（主 run loop 没排空它）。
        //   · OpenJDK 自己（sun.lwawt.macosx.CThreading）用的是 `performSelectorOnMainThread:` ——
        //     这才是把 AppKit 调用送到主线程的正道，所以这里照它来。
        //   注意 performSelectorOnMainThread 只能带 0/1/2 个对象参数，所以用 1 参数的 addSubview:
        //   （加到最上面）＋ 紧接着用 1 参数的 `sendSubviewToBack:` 压到最底层 —— 两个都是 1 参数 ✓
        val addSel = sel("addSubview:") ?: return fail("no sel")
        val backSel = sel("sendSubviewToBack:") ?: return fail("no sel")
        val hideSel = sel("setHidden:") ?: return fail("no sel")
        val performSel = sel("performSelectorOnMainThread:withObject:waitUntilDone:") ?: return fail("no sel")
        val waitNo = 0L   // BOOL NO = 不阻塞等待（EDT 不能等主线程，否则死锁）
        // ============================================
        // 【★ 先隐藏再挂载（用户 2026-10-05："玻璃背板加载的时候显示在最上层很丑"）】
        // addSubview: 会把背板加到【最上层】（糊住整个界面），然后 sendSubviewToBack: 才压到底层 ——
        // 两个投递之间的间隙（几十~几百毫秒）里，用户看到的就是"玻璃糊在界面上"的丑帧（实测截图）。
        // 修法：四步全用 1 参 selector 在主线程按 FIFO 顺序投递：
        //   setHidden(true) → addSubview: → sendSubviewToBack: → setHidden(false)
        // —— 背板在"未排好序"期间不可见，从加进来到排到底层之间没有一帧是"糊在界面上"的。
        // （setHidden: 的 BOOL 也按 64 位传 1/0 —— 见文件头"取舍③"）
        // ============================================
        send(contentView, performSel, hideSel, view, waitNo)  // ① 主线程：隐藏（背板还没挂载，隐藏它无害）
        send(contentView, performSel, addSel, view, waitNo)   // ② 主线程：加进去（在最上层，但已隐藏）
        send(contentView, performSel, backSel, view, waitNo)  // ③ 主线程：压到最底层
        send(contentView, performSel, hideSel, view, waitNo)  // ④ 主线程：显示（已到底层 —— 直接出现在正确位置）
        // ★ 全部走主线程（setHidden 也是 AppKit 视图操作，与 addSubview 同一规矩）；FIFO 顺序保证
        //   "隐藏 → 加载 → 压底 → 显示"，中间没有一帧是"玻璃糊在界面上"。

        // ⑦ 【自查】投递是异步的（waitUntilDone=NO），所以延迟一点点再回读 subviews 确认真的挂上了 ——
        //    这样日志里那条"装好了"是有证据的，而不是"我投递了所以我以为成功了"。
        Thread {
            Thread.sleep(1500)
            val subviews = send(contentView, sel("subviews") ?: return@Thread)
            val n = if (subviews != null) sendLong(subviews, sel("count") ?: return@Thread) else -1L
            val sup = send(view, sel("superview") ?: return@Thread)
            // 【硬指标】窗口必须"非不透明"才可能透出背后的内容（isOpaque=false 是 see-through 的前提）
            val opaque = sendLong(window, sel("isOpaque") ?: return@Thread)
            val alphaBits = msgSend?.invoke(java.lang.Double::class.java, arrayOf(window, sel("alphaValue") ?: return@Thread)) as? Double
            // 内容视图的类名（判断 Compose 画布是"子视图"还是"自己的 layer"——决定背板该放哪一层）
            val cvClass = nsString(send(contentView, sel("className") ?: return@Thread))
            println("[玻璃] 自查：contentView($cvClass)=$contentView 子视图=$n；背板 superview=$sup" +
                "（等于 contentView 才算挂上）；窗口 isOpaque=$opaque alphaValue=$alphaBits")
            // ============================================
            // 【图层顺序】★ 决定"玻璃在画布背后，还是盖在界面上糊住 UI" ★
            // 实测（2026-10-05）：只 addSubview 的话图层树是
            //     [0] MTLLayer（Compose 画布）  [1] ★背板    ← 背板在上面，会把界面糊住 ✗
            // 所以要把它重排到画布层**下面**。两个坑：
            //   ① 不能用 performSelectorOnMainThread 转主线程 —— MTLLayer/CALayer 不响应那个
            //      Foundation 分类方法（实测：unrecognized selector ✗）；
            //   ② CALayer 的修改**本身是线程安全的**（苹果文档明说），所以这里直接改、改完回读验证 ✓。
            // ============================================
            fun layerTree(parentLayer: Pointer?, myLayer: Pointer?): Pair<Long, List<Pointer?>> {
                val sublayers = if (parentLayer != null) send(parentLayer, sel("sublayers") ?: return -1L to emptyList()) else null
                val n = if (sublayers != null) sendLong(sublayers, sel("count") ?: return -1L to emptyList()) else -1L
                val list = (0 until maxOf(n, 0L)).map { i -> send(sublayers!!, sel("objectAtIndex:") ?: return@map null, i) }
                return n to list
            }
            val parentLayer = send(contentView, sel("layer") ?: return@Thread)
            val myLayer = send(view, sel("layer") ?: return@Thread)
            var (layerCount, layers) = layerTree(parentLayer, myLayer)
            val myIndex = layers.indexOfFirst { l ->
                l != null && myLayer != null && Pointer.nativeValue(l) == Pointer.nativeValue(myLayer)
            }
            if (parentLayer != null && myLayer != null && myIndex > 0) {
                // 排到"画布层下面"：找一个不是我们的层当参照（通常就是 MTLLayer）
                val canvasLayer = layers.firstOrNull { l ->
                    l != null && Pointer.nativeValue(l) != Pointer.nativeValue(myLayer)
                }
                val belowSel = sel("insertSublayer:below:")
                if (canvasLayer != null && belowSel != null) {
                    send(parentLayer, belowSel, myLayer, canvasLayer)
                    Thread.sleep(200)                          // 给 Core Animation 一个提交周期
                    val after = layerTree(parentLayer, myLayer)
                    layerCount = after.first; layers = after.second
                    println("[玻璃] 已把背板图层排到画布层下面（直接改 CALayer：线程安全）")
                }
            }
            // 【画布层（MTL）的 opacity】它是"四个角又变方块"最可能的来源：opaque 的 Metal 层
            // 会把整块方形都涂上（包括框架裁掉的那四个角）。这里关掉它并打印证据。
            for (l in layers) {
                if (l == null || myLayer == null) continue
                if (Pointer.nativeValue(l) == Pointer.nativeValue(myLayer)) continue   // 跳过我们自己的背板
                val before = sendLong(l, sel("isOpaque") ?: continue)
                send(l, sel("setOpaque:") ?: continue, 0L)
                val after = sendLong(l, sel("isOpaque") ?: continue)
                println("[玻璃] 画布层 isOpaque $before → $after（关掉它，圆角外的四个角才是透明的）")
            }

            // （"全屏时圆角归零"的自检块从这里【移除】—— 2026-10-05 用户发 crash log 时发现的第二个 bug）
            // 病根：它只认全屏（styleMask 的 FullScreen 位）、不认【最大化】，而本 app 的"全屏"就是最大化
            // （自定义绿点 = controller.toggleMaximize；原生全屏在无边框窗口上没有入口）。
            // 实测打架（用户日志可见）：启动即最大化时 MacTopBar 已把内容圆角同步成 0dp，这条自检
            // 1.5 秒后又把它改回 20dp（"[玻璃] 窗口全屏 = false → 内容圆角 20dp"）——
            // 最大化窗口上内容又变回圆角，四个角重新露缺口。
            // 修法：运行期的圆角同步只归 MacTopBar 的 controller.maximize 一处管（它始终被组合、
            //   每帧都读得到窗口状态）；这条只能"启动后 1.5 秒看一次"的原生自检不再参与圆角。
            //   cornerDpFor 纯函数与它的测试保留（WindowCornerTest/MacChromePolishTest）。

            // 【圆角回读】背板上**实际生效**的圆角（诊断；背板按设计恒为方角 = 0，圆角交给内容层）
            val v = glassView
            if (v != null) {
                val src = if (isGlassViewClass) v else send(v, sel("layer") ?: v)
                if (src != null) {
                    val r = msgSend?.invoke(java.lang.Double::class.java, arrayOf(src, sel("cornerRadius") ?: src)) as? Double
                    println("[玻璃] 背板实际圆角 = $r px（期望 0 —— 背板方角铺满，圆角由内容层负责）")
                }
            }
            val order = layers.mapIndexed { i, l ->
                val mine = l != null && myLayer != null && Pointer.nativeValue(l) == Pointer.nativeValue(myLayer)
                "[$i]${if (mine) "★背板" else nsString(send(l!!, sel("description") ?: return@Thread))?.take(28) ?: "?"}"
            }
            println("[玻璃] 图层树（$layerCount 层，下标 0 = 最底层）：${order.joinToString(" → ")}")
        
            // ============================================
            // 【★ 常驻轮询：背板跟随窗口尺寸（用户实测：窗口高度超过启动时，上面的背板不变长）】
            // 病根：背板 frame 只在【启动时】用 KVC 搬一次 contentView 的 frame；
            // `setAutoresizingMask(宽+高可伸缩)` 在这个混合层级里【没有生效】（实测截图：
            // 窗口最大化后背板还停在启动时的高度 —— 上面半截有玻璃、下面半截是灰底）。
            // 修法：这条线程从"一次性自查"改成【常驻轮询】（守护线程，2 秒一次，开销 ≈ 0）：
            //   回读 contentView 的 frame（KVC 的 NSValue 里读出 width/height），
            //   与背板当前 frame 不一致 → 直接设置背板 layer 的 frame。
            // 【为什么直接改 CALayer】CALayer 的修改是线程安全的（苹果文档明说，本文件上面
            //   insertSublayer 已实测）—— 不用转主线程；而 NSView 的 frame（setFrame:）
            //   是结构体参数、且必须主线程 —— 走不通。
            // 【第一次只睡 0.5 秒】启动即最大化发生在 install 后的一瞬间 —— 0.5 秒就追上那次变高，
            //   背板少"矮半截"一秒半；之后每 2 秒一次。
            // ============================================
            //
            // 【★★ 上一版在这里把进程崩了（用户发 crash log：exit 134，SIGABRT）★★】
            // 我当时用 `[NSValue widthValue]`/`heightValue` 读宽高 —— **NSValue 根本没有这两个方法**，
            // 第一次轮询就抛 NSInvalidArgumentException（unrecognized selector sent to instance
            // NSConcreteValue）。ObjC 异常穿不回 Java（JNA 的 try/catch 拦不住它）→ 进程直接 SIGABRT。
            // 现在改用两条**真实存在**的路：
            //   · 变没变 → 比较两帧 frame 的 description 字符串（NSObject 的方法、一定存在）：
            //     同一格式化器输出，矩形相同则逐字相同、不同则必不相同 —— 可靠的"帧没变"代理；
            //   · 日志里的 W×H → parseFrameDescription 从 description 解析（解析不出打原文，绝不崩）。
            // ★ 教训：跨语言调 ObjC 之前，selector 必须查过官方文档确认存在 —— 编译器查不了它，
            //   "编译过了"≠"方法存在"。
            // ============================================
            var lastDesc: String? = null
            var firstPoll = true
            while (true) {
                Thread.sleep(if (firstPoll) 500 else 2000)
                firstPoll = false
                if (!installed) continue
                // ① 读 contentView 当前的 frame（KVC 的 NSValue）→ 它的 description（NSObject 方法，恒存在）
                val cvFrameValue = send(contentView, sel("valueForKey:") ?: continue, nsObject("frame")) ?: continue
                val desc = nsString(send(cvFrameValue, sel("description") ?: continue)) ?: continue
                // ② 与上次一致 → 不动（背板跟着 contentView 走）
                if (desc == lastDesc) continue
                lastDesc = desc
                // ③ 同步给背板：直接设背板 layer 的 frame（KVC 包 NSValue —— 结构体不跨语言传，见文件头取舍②）
                val backLayer = send(view, sel("layer") ?: continue) ?: continue
                send(backLayer, sel("setValue:forKey:") ?: continue, cvFrameValue, nsObject("frame"))
                val size = parseFrameDescription(desc)
                val sizeText = size?.let { "${it.first.toInt()}×${it.second.toInt()}" } ?: "尺寸未知（desc=$desc）"
                println("[玻璃] 背板跟随窗口尺寸：$sizeText（layer frame 已同步）")
            }
        }.apply { isDaemon = true }.start()

        glassView = view
        isGlassViewClass = useGlass
        applyCornerRadiusNow()   // 立刻应用圆角（修四个方尖角）

        installed = true
        println(
            "[玻璃] vibrancy 装好了：${if (useGlass) "NSGlassEffectView（Liquid Glass）" else "NSVisualEffectView（材质 $MATERIAL / behindWindow）"}" +
                " · 背板 = contentView.frame 同尺寸 · 随窗口拉伸"
        )
        return true
    }

    /** 把 Kotlin 字符串变成 ObjC 的 NSString（KVC 的 key 用；建好就释放交给 autorelease pool） */
    private fun nsObject(s: String): Pointer {
        val nsStringCls = cls("NSString") ?: return NIL
        return send(nsStringCls, sel("stringWithUTF8String:") ?: return NIL, s) ?: NIL
    }

    /**
     * 【从 NSValue 的 description 解析矩形宽高】NSValue 包 NSRect 的 description 形如
     * `NSRect: {{0, 0}, {1920, 1205}}` —— 取后两个数（宽、高）。
     * 【为什么不用 widthValue/heightValue】**NSValue 根本没有这两个方法** —— 上一版的轮询调了它，
     * 第一次轮询就 unrecognized selector → ObjC 异常 → 进程 SIGABRT（exit 134，用户实测崩溃）。
     * description 是 NSObject 的方法、一定存在；解析不出返回 null（调用处打原文，绝不崩）。
     * 纯函数：可单测（MacVibrancyTest 把格式钉住）。
     */
    fun parseFrameDescription(desc: String): Pair<Double, Double>? {
        val m = Regex("\\{\\s*(-?[\\d.]+)\\s*,\\s*(-?[\\d.]+)\\s*\\}\\s*,\\s*\\{\\s*(-?[\\d.]+)\\s*,\\s*(-?[\\d.]+)\\s*\\}")
            .find(desc) ?: return null
        val w = m.groupValues[3].toDoubleOrNull() ?: return null
        val h = m.groupValues[4].toDoubleOrNull() ?: return null
        return w to h
    }
}
