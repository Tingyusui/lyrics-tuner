// ============================================
// 【Backup.kt】保存前的自动备份（"最怕丢数据"这条创新建议的落地）
//
// 【用户要求（2026-10-05）】"代办中还有什么特性没做都可以补" + 创新清单里"安全的你就做"。
// 这条是清单第 3.2 条：**自动备份与恢复**。工程文件 `.rachel` 里装着几小时的手工打轴，
// 一次误操作/一次崩溃写坏文件就是全部白干 —— 而备份这件事的成本只是一次文件拷贝。
//
// 【策略（刻意保守）】
//   · 只在**覆盖已存在的文件**之前备份（第一次导出没什么可备份的）；
//   · 滚动保留 **2 代**：`x.rachel.bak`（上一版）与 `x.rachel.bak.1`（上上版）；
//   · 备份**失败绝不拦保存**（磁盘满/权限问题）：保存是用户的目标，备份只是保险 ——
//     失败时返回原因，由调用方写进状态栏，让用户知道"这次没保住上一版"。
//   · 不写进 MOD 目录（那条铁规矩：MOD 是只读来源）—— 备份永远在 .rachel 旁边。
// ============================================
package tuner.app

import java.io.File

object Backup {

    /** 备份结果：做了什么（给状态栏用） */
    data class Result(val made: Boolean, val path: File?, val problem: String? = null)

    /**
     * 覆盖 [target] 之前，把它的当前内容留成 `.bak`（并把旧 `.bak` 转成 `.bak.1`）。
     * 纯文件操作，可单独测（BackupTest）。
     */
    fun beforeOverwrite(target: File): Result {
        if (!target.isFile || target.length() == 0L) return Result(false, null)   // 还没东西可备份
        val bak = File(target.parentFile, target.name + ".bak")
        val bak1 = File(target.parentFile, target.name + ".bak.1")
        return try {
            if (bak.isFile) {
                bak1.delete()                       // 只留两代：最老的丢掉
                if (!bak.renameTo(bak1)) {
                    // 改名失败（少见：跨卷/占用）→ 退化成复制，仍然保住上一版
                    bak.copyTo(bak1, overwrite = true)
                    bak.delete()
                }
            }
            target.copyTo(bak, overwrite = true)    // 上一版落盘
            Result(true, bak)
        } catch (e: Exception) {
            Result(false, null, e.message ?: e.javaClass.simpleName)
        }
    }
}
