// ============================================
// 【StartupArgs.kt】启动参数里的 `--open <文件>`（创新清单 4.2 的前半）
//
// 【为什么值得做（用户："代办中还有什么特性没做都可以补"，创新清单里"安全的你就做"）】
//   现在打开一个工程必须"启动程序 → 点按钮 → 在对话框里找文件"。有了命令行参数之后：
//   · 文件关联（双击 .rachel 打开）就能接上 —— 系统就是把路径当参数传进来的；
//   · 脚本/终端里也能 `lyrics-tuner --open 某首歌.rachel` 直接进工作状态；
//   · 以后做三桌面打包（jpackage 的 file associations）也依赖这个入口。
//
// 【支持的写法（都常见，别让用户猜）】
//   --open 路径        · --open=路径        · 直接给一个 .rachel 路径（文件关联通常这么传）
// 解析是**纯函数**（不碰文件系统），所以可以单独测（StartupArgsTest）；路径是否存在由调用方判断。
// ============================================
package tuner.app

import java.io.File

object StartupArgs {

    const val OPEN_FLAG = "--open"

    /** 从命令行参数里取出"要打开的 .rachel 路径"；没有就返回 null */
    fun openPath(args: Array<String>): String? {
        for ((i, a) in args.withIndex()) {
            // ① --open=path
            if (a.startsWith("$OPEN_FLAG=")) {
                val v = a.removePrefix("$OPEN_FLAG=").trim()
                if (v.isNotEmpty()) return v
            }
            // ② --open path
            if (a == OPEN_FLAG) {
                val v = args.getOrNull(i + 1)?.trim()
                if (!v.isNullOrEmpty() && !v.startsWith("--")) return v
            }
        }
        // ③ 裸路径（文件关联/拖到图标上通常这么传）：认第一个 .rachel
        return args.firstOrNull { it.isNotBlank() && !it.startsWith("-") && it.endsWith(EXT, ignoreCase = true) }
    }

    private const val EXT = ".rachel"

    /** 该路径是不是一个能打开的 .rachel（存在 + 是文件 + 扩展名对）—— 给调用方做最后一道判断 */
    fun looksOpenable(path: String): Boolean {
        val f = File(path)
        return f.isFile && f.name.endsWith(EXT, ignoreCase = true)
    }
}
