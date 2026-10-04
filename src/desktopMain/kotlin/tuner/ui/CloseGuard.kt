// ============================================
// 【CloseGuard.kt】关软件前的"未保存提示"（用户 2026-10-05："最重要的应该是关闭软件要有保存提示"）
//
// 【为什么必须有】工程文件（.rachel）是唯一的保存处，而 MOD 目录是只读来源 ——
// 用户打了一晚上的轴如果没保存就关掉，**全没了**。所以关闭前必须拦下来问一句。
//
// 【在哪儿拦】框架的关闭流程只有一条路：标题栏的关闭按钮 → `onExit`
// （框架把 `onMainWindowClose` = destroyPoolBefore + exitApplication 传进来）。
// 所以在 `TopBar` 覆写里把 onExit 包一层 —— **样式仍用框架默认栏**（DefaultTopBar），
// 一个像素都没改，只是"关闭"这个动作多了确认。
//
// 【对话框必须是 Swing 的、且在 EDT 上】TopBar 的点击跑在 Compose 的主线程 = AWT 的 EDT ✓，
// 所以这里直接 showOptionDialog 是安全的（AWT 的规矩：这类调用要走 EDT）。
//
// 【两种情况】
//   · 已导出（currentArchive != null）：保存并退出 / 不保存退出 / 取消 —— 保存是同步的，存完就退。
//   · 还没导出：导出为 .rachel…（弹出保存对话框，**不自动退出** —— 导完用户再关一次，
//     那时已经是"已导出"状态，会走"保存并退出"）/ 不保存退出 / 取消。
// ============================================
package tuner.ui

import javax.swing.JOptionPane
import tuner.app.TunerState

object CloseGuard {

    /** 【纯函数】这次关闭该怎么处理（可单测；真正弹对话框的那层很薄） */
    sealed class Plan {
        /** 没有未保存的改动 → 直接退 */
        object ExitNow : Plan()
        /** 已导出：有未保存改动 → 问"保存并退出 / 不保存退出 / 取消" */
        data class AskSave(val fileName: String) : Plan()
        /** 还没导出过 → 问"导出为 .rachel… / 不保存退出 / 取消" */
        object AskExport : Plan()
    }

    fun plan(state: TunerState): Plan = when {
        !state.archiveDirty -> Plan.ExitNow                     // 干净 → 直接退
        state.currentArchive != null -> Plan.AskSave(state.currentArchive!!.name)
        else -> Plan.AskExport
    }

    /**
     * 关闭前确认（在 EDT 上调）。
     * @param exit 框架自己的退出动作（destroyPoolBefore + exitApplication —— 原样传进来）
     */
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
                    else -> Unit                          // 取消：留在程序里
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
