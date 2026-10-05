// 崩溃兜底：任何线程的未捕获异常写进 crash.log，摘要放 lastCrash（状态栏每 tick 读一次）。
// 真实事故：app 运行时跑构建/clean 会换掉 .class，JVM 懒加载到那个类时才抛 NoClassDefFoundError —— 环境型失败，不是代码坏了。
package tuner.app

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CrashGuard {

    @Volatile
    var lastCrash: String? = null
        private set

    /** 清掉已报告的崩溃（测试与会话收尾用）：lastCrash 是单例状态，测试造的假崩溃会污染后面所有状态栏断言。 */
    fun clearReportedCrash() {
        lastCrash = null
    }

    // 路径由系统给：写死绝对路径换台机器/换个系统就写不进去
    private val logFile = File(System.getProperty("user.dir") ?: ".", "crash.log")

    fun install() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val report = buildReport(thread, error)
            // 写不进去也不能再抛，否则递归崩溃
            // 追加写：覆盖式 writeText 会把上一次的崩溃报告抹掉
            try {
                logFile.appendText(report + "\n")
            } catch (_: Throwable) {
                // 磁盘满/没权限：忽略（下面还会打到 stderr）
            }
            System.err.println(report)
            // 环境型失败要说人话，否则状态栏只有一行吓人的 NoClassDefFoundError
            val summary = diagnoseStaleClasses(error)
                ?: "${error::class.simpleName}: ${error.message ?: "(无消息)"}"
            lastCrash = "$summary · 详情见 crash.log".take(160)
            previous?.uncaughtException(thread, error)
        }
    }

    /** 把"运行期间类文件被替换"翻译成人话（纯函数，可单测）；只认 tuner.* —— 第三方库报同样的错另有原因，套这句话会带偏。 */
    fun diagnoseStaleClasses(error: Throwable): String? {
        val chain = generateSequence(error) { it.cause }.toList()   // 连 Caused by 链一起看
        val stale = chain.any { t ->
            (t is NoClassDefFoundError || t is ClassNotFoundException) &&
                (t.message ?: "").replace('/', '.').trim().startsWith("tuner.")
        }
        return if (!stale) null else
            "运行期间类文件被替换了（多半是 app 还开着就跑了构建/clean）→ 重启 app 即可，代码没坏"
    }

    private fun buildReport(thread: Thread, error: Throwable): String {
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        return buildString {
            appendLine("========== lyrics-tuner 崩溃报告 ==========")
            appendLine("时间：$time")
            appendLine("线程：${thread.name}（isDaemon=${thread.isDaemon}）")
            appendLine("异常：${error::class.qualifiedName}")
            appendLine("消息：${error.message}")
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
