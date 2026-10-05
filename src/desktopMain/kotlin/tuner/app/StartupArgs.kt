// 启动参数 `--open <文件>`：认 --open 路径 / --open=路径 / 裸 .rachel 路径（文件关联、拖到图标上这么传）。
package tuner.app

import java.io.File

object StartupArgs {

    const val OPEN_FLAG = "--open"

    fun openPath(args: Array<String>): String? {
        for ((i, a) in args.withIndex()) {
            if (a.startsWith("$OPEN_FLAG=")) {
                val v = a.removePrefix("$OPEN_FLAG=").trim()
                if (v.isNotEmpty()) return v
            }
            if (a == OPEN_FLAG) {
                val v = args.getOrNull(i + 1)?.trim()
                if (!v.isNullOrEmpty() && !v.startsWith("--")) return v
            }
        }
        // 裸路径 = 文件关联/拖到图标上的传法：认第一个 .rachel
        return args.firstOrNull { it.isNotBlank() && !it.startsWith("-") && it.endsWith(EXT, ignoreCase = true) }
    }

    private const val EXT = ".rachel"

    fun looksOpenable(path: String): Boolean {
        val f = File(path)
        return f.isFile && f.name.endsWith(EXT, ignoreCase = true)
    }
}
