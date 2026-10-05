// ============================================
// 【StartupArgsHolder.kt】把"要打开的文件"带到界面层（两个来源）
//
// 【为什么要一个 holder】界面（TunerScreen）是框架在 BeginContent/Content 里回调创建的，
// 拿不到 main() 的 args；而"打开 .rachel"这件事必须在界面层做（它要用 TunerState 与 coroutine）。
// 与其把 args 一层层往下传（框架那几层插槽签名不归我们管），不如放一个应用级的盒子。
//
// 【两个来源（创新清单 4.2：双击 .rachel 打开）】
//   ① args：main() 启动时写一次 —— 命令行 --open / 裸路径
//     （Windows/Linux 的 jpackage 文件关联就是走这条路：双击 → 新进程 → 文件路径在参数里）；
//   ② runtimeOpenFiles：**运行中**收到的打开请求 —— macOS 的文件关联走【Apple 事件】，
//     app 已经开着时系统把文件投给 setOpenFileHandler（Main.kt 注册的），此时没有新进程、
//     args 也不会变 —— 所以要一条运行时的队列，界面层用 Compose 状态监视它。
// ============================================
package tuner.app

import androidx.compose.runtime.mutableStateListOf

object StartupArgsHolder {
    /** main() 收到什么就存什么（只写一次；默认空 = 没有参数） */
    @Volatile
    var args: Array<String> = emptyArray()
        private set

    fun set(args: Array<String>) {
        this.args = args.copyOf()   // 拷一份（外部别改到我们的）
    }

    // ============================================
    // 【运行时的打开请求队列】OpenFilesHandler 的回调线程是 AWT 的（不是 Compose 的主线程），
    // 所以写入必须是线程安全的（mutableStateListOf 的写要放主线程 —— 这里用 @Synchronized 排队，
    // 界面层在 Compose 侧监视这条队列再消费）。
    // 用 Compose 状态而不是普通 List：界面层"监视队列变化"依赖它可观察。
    // ============================================
    val runtimeOpenFiles = mutableStateListOf<String>()

    /** 运行中收到一个"要用本程序打开"的文件（OpenFilesHandler 调；线程安全） */
    fun enqueueRuntimeOpen(path: String) {
        synchronized(runtimeOpenFiles) {
            runtimeOpenFiles.add(path)
        }
    }

    /** 界面层消费掉队列（打开完了/打不开都取走，别让同一条被开两次） */
    fun drainRuntimeOpenFiles(): List<String> {
        return synchronized(runtimeOpenFiles) {
            val out = runtimeOpenFiles.toList()
            runtimeOpenFiles.clear()
            out
        }
    }
}
