// main() 的 args 要带进界面层：框架的 BeginContent/Content 回调拿不到 args，所以放一个进程级、只写一次的盒子。
package tuner.app

object StartupArgsHolder {
    @Volatile
    var args: Array<String> = emptyArray()
        private set

    fun set(args: Array<String>) {
        this.args = args.copyOf()   // 拷一份（外部别改到我们的）
    }
}
