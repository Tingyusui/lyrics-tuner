// 覆盖已有 .rachel 前自动备份：滚动保留 2 代（.bak / .bak.1，不进 MOD 目录）。
// 备份失败绝不拦保存——它只是保险，失败原因交给调用方写状态栏。
package tuner.app

import java.io.File

object Backup {

    data class Result(val made: Boolean, val path: File?, val problem: String? = null)

    fun beforeOverwrite(target: File): Result {
        if (!target.isFile || target.length() == 0L) return Result(false, null)
        val bak = File(target.parentFile, target.name + ".bak")
        val bak1 = File(target.parentFile, target.name + ".bak.1")
        return try {
            if (bak.isFile) {
                bak1.delete()
                if (!bak.renameTo(bak1)) {
                    // 改名失败（跨卷/占用）→ 复制顶上，别丢上一版
                    bak.copyTo(bak1, overwrite = true)
                    bak.delete()
                }
            }
            target.copyTo(bak, overwrite = true)
            Result(true, bak)
        } catch (e: Exception) {
            Result(false, null, e.message ?: e.javaClass.simpleName)
        }
    }
}
