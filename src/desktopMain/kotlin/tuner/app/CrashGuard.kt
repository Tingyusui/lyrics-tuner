// ============================================
// 【CrashGuard.kt】崩溃兜底：把未捕获异常写成文件 + 在状态栏提示
// 为什么需要它（真实事故）：
//   开发时我在 app 运行期间跑了 `./run.sh clean`，把 build/ 里的 .class 删了。
//   JVM 是懒加载类的 —— CharFrame 启动时没被加载，等用户第一次点波形要建字帧时
//   才去加载，结果类文件已经没了，抛 NoClassDefFoundError。
//   异常发生在 AWT 事件线程上，Compose 弹了个错误框然后整个进程就没了，
//   而堆栈只打在 stdout 里 —— 用户那边什么记录都没留下，只能靠猜。
// 所以这里做两件事：
//   ① 任何线程的未捕获异常都写进 crash.log（含完整堆栈 + 环境信息）
//   ② 把摘要放进 lastCrash，界面每个 tick 读一次显示到状态栏
// 注意：这不是"吞掉异常"——堆栈照样打，只是多留一份证据。
// ============================================
package tuner.app

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CrashGuard {

    // 【最近一次崩溃的摘要】界面轮询它（@Volatile：跨线程可见）
    @Volatile
    var lastCrash: String? = null
        private set

    /**
     * 【清掉已报告的崩溃】给测试与会话收尾用。
     * ★ 为什么必须有它：lastCrash 是**单例状态**，"崩溃兜底"的测试会往里写假崩溃；
     *   整套测试串行跑时（同一个 JVM），下一个测试里 tick() 每帧读 lastCrash 并写进
     *   状态栏 —— 测试造的假崩溃会污染后面所有测试的状态栏断言
     *   （实测：jianpuAppearsImmediatelyWhilePaused 断言"上限提示"，却读到
     *   "⚠ IllegalStateException: 第二次崩溃"—— 就是这个污染，已修）。
     */
    fun clearReportedCrash() {
        lastCrash = null
    }

    // 【崩溃日志路径】放在"程序当前工作目录"下，方便直接找到
    // 【为什么不是绝对路径】以前写死了开发机的路径，换台机器/换个系统就会写不进去
    // （全平台适配：路径一律由系统给，File 会自动用 / 或 \）
    private val logFile = File(System.getProperty("user.dir") ?: ".", "crash.log")

    // ============================================
    // 【install】装上全局兜底（程序启动时调一次，越早越好）
    // ============================================
    fun install() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val report = buildReport(thread, error)
            // ① 写文件（写不进去也不能再抛，否则递归崩溃）
            // 【为什么是追加而不是覆盖】以前 writeText 每次崩溃都把上一次的报告抹掉 ——
            // 连续崩两次（比如第一次崩后用户重启又崩）就只能看到最后一次，排障线索丢一半。
            // 追加写：crash.log 按时间顺序保留所有崩溃，每次报告自带分隔横幅。
            try {
                logFile.appendText(report + "\n")
            } catch (_: Throwable) {
                // 磁盘满/没权限：忽略，至少下面还会打到 stderr
            }
            // ② 打到 stderr（保留原有的可观测性）
            System.err.println(report)
            // ③ 给界面留个摘要（状态栏会显示）
            // 【已知的环境型失败要说人话】否则状态栏只有一行吓人的
            // "NoClassDefFoundError: tuner/audio/VocalIsolator"，用户根本不知道该怎么办
            val summary = diagnoseStaleClasses(error)
                ?: "${error::class.simpleName}: ${error.message ?: "(无消息)"}"
            lastCrash = "$summary · 详情见 crash.log".take(160)
            // ④ 调用原来的处理器（保持默认行为，比如打印）
            previous?.uncaughtException(thread, error)
        }
    }

    // ============================================
    // 【diagnoseStaleClasses】把"运行期间类文件被替换"翻译成人话（纯函数，可单测）
    //
    // 为什么需要它：2026-10-03 真踩了一次 —— 一边开着 app，一边跑全量测试（Gradle 会重编译
    // 并重写 build/libs 下的 jar），用户点「提取纯人声」时就撞上：
    //     NoClassDefFoundError: tuner/audio/VocalIsolator
    // 这种报错**看着像代码坏了**（用户第一反应就是"怎么崩了"），实际只是"JVM 懒加载这个类时，
    // 类文件已经被换掉了"—— 本工程的规矩本来就写着"app 运行时不许 clean"
    // （AGENT.md 2.6），而**重编译同样会换掉它们**，这条以前没写明。
    // 所以这里给出"是什么 + 怎么办"，别让人对着堆栈猜。
    //
    // 【为什么只认 tuner.* 开头】第三方库报同样的错另有原因（依赖没下全、jar 损坏、模块路径错），
    // 套用这句话会把人带偏。
    // ============================================
    fun diagnoseStaleClasses(error: Throwable): String? {
        val chain = generateSequence(error) { it.cause }.toList()   // 连 Caused by 链一起看
        val stale = chain.any { t ->
            (t is NoClassDefFoundError || t is ClassNotFoundException) &&
                (t.message ?: "").replace('/', '.').trim().startsWith("tuner.")
        }
        return if (!stale) null else
            "运行期间类文件被替换了（多半是 app 还开着就跑了构建/clean）→ 重启 app 即可，代码没坏"
    }

    // ============================================
    // 【buildReport】拼一份可诊断的报告
    // 堆栈是"是什么错"，下面这些环境信息是"在什么情况下错的"，两者都要
    // ============================================
    private fun buildReport(thread: Thread, error: Throwable): String {
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))          // 完整堆栈（含 Caused by 链）
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        return buildString {
            appendLine("========== lyrics-tuner 崩溃报告 ==========")
            appendLine("时间：$time")
            appendLine("线程：${thread.name}（isDaemon=${thread.isDaemon}）")
            appendLine("异常：${error::class.qualifiedName}")
            appendLine("消息：${error.message}")
            // 【诊断】已知的"环境型"失败在这里说人话：排障的人（包括以后的我）一眼就知道去哪儿
            diagnoseStaleClasses(error)?.let {
                appendLine()
                appendLine("【诊断】$it")
            }
            appendLine()
            appendLine("【环境】")
            appendLine("Java：${System.getProperty("java.version")} @ ${System.getProperty("java.home")}")
            appendLine("系统：${System.getProperty("os.name")} ${System.getProperty("os.version")}")
            appendLine("工作目录：${System.getProperty("user.dir")}")
            appendLine()
            appendLine("【堆栈】")
            appendLine(sw.toString())
        }
    }
}
