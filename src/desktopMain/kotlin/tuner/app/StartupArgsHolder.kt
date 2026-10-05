// ============================================
// 【StartupArgsHolder.kt】把 main() 收到的命令行参数带到界面层
//
// 【为什么要一个 holder】界面（TunerScreen）是框架在 BeginContent/Content 里回调创建的，
// 拿不到 main() 的 args；而"打开 .rachel"这件事必须在界面层做（它要用 TunerState 与 coroutine）。
// 与其把 args 一层层往下传（框架那几层插槽签名不归我们管），不如放一个应用级只读的盒子：
// 进程启动时写一次、之后只读 —— 简单、不会有两份状态。
// ============================================
package tuner.app

object StartupArgsHolder {
    /** main() 收到什么就存什么（只写一次；默认空 = 没有参数） */
    @Volatile
    var args: Array<String> = emptyArray()
        private set

    fun set(args: Array<String>) {
        this.args = args.copyOf()   // 拷一份（外部别改到我们的）
    }
}
