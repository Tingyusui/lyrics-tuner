// 关软件前的"未保存提示"：.rachel 是唯一保存处、MOD 目录只读，攒了一晚上的轴不保存就关会全没。
// 入口只有框架的 onExit（在 TopBar 覆写里包一层，样式仍用 DefaultTopBar，一个像素没改）。
// 点击跑在 Compose 主线程 = AWT 的 EDT，所以这里直接 showOptionDialog 是安全的。
// 已导出 → "保存并退出"；还没导出 → "导出为 .rachel…"（弹完不自动退出，再关一次就干净了）。
package tuner.ui

import javax.swing.JOptionPane
import tuner.app.TunerState

object CloseGuard {

    /** 这次关闭该怎么处理（纯函数，可单测；弹对话框那层很薄） */
    sealed class Plan {
        object ExitNow : Plan()
        /** 已导出过 → 问"保存并退出 / 不保存退出 / 取消" */
        data class AskSave(val fileName: String) : Plan()
        /** 还没导出过 → 问"导出为 .rachel… / 不保存退出 / 取消" */
        object AskExport : Plan()
    }

    fun plan(state: TunerState): Plan = when {
        !state.archiveDirty -> Plan.ExitNow
        state.currentArchive != null -> Plan.AskSave(state.currentArchive!!.name)
        else -> Plan.AskExport
    }

    /** 关闭前确认（在 EDT 上调）；exit = 框架自己的退出动作 */
    fun confirmBeforeExit(state: TunerState, exit: () -> Unit) {
        when (val p = plan(state)) {
            Plan.ExitNow -> exit()
            is Plan.AskSave -> {
                val options = arrayOf("保存并退出", "不保存退出", "取消")
                val choice = JOptionPane.showOptionDialog(
                    null,
                    "有未保存的改动（工程 ${state.currentArchive?.name}）。\n\n要保存到 .rachel 再退出吗？",
                    "未保存的改动",
                    JOptionPane.DEFAULT_OPTION,
                    JOptionPane.WARNING_MESSAGE,
                    null, options, options[0],
                )
                when (choice) {
                    0 -> { state.saveRachel(); exit() }   // 保存是同步的：存完再退
                    1 -> exit()
                    else -> Unit
                }
            }
            is Plan.AskExport -> {
                val options = arrayOf("导出为 .rachel…", "不保存退出", "取消")
                val choice = JOptionPane.showOptionDialog(
                    null,
                    "还没有导出过工程文件（MOD 目录是只读来源，改动不会自动保存）。\n\n" +
                        "要现在导出为 .rachel 吗？\n（导出后程序不会自动退出 —— 再关一次就干净了）",
                    "未保存的改动",
                    JOptionPane.DEFAULT_OPTION,
                    JOptionPane.WARNING_MESSAGE,
                    null, options, options[0],
                )
                when (choice) {
                    0 -> state.exportDialog?.invoke()      // 弹导出对话框（不自动退出）
                    1 -> exit()
                    else -> Unit
                }
            }
        }
    }
}
