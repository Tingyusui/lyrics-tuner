// ============================================
// 【AutoSaveTest.kt】自动保存：**定时器到底会不会触发**（用户 2026-10-05 追问"你自己能看到自动保存吗"）
//
// 【背景】原来只有一条测试守"开关默认关、能开能关"（`autoSaveIsOffByDefaultAndCanBeToggled`）——
//   也就是说：机制在代码里，但**从没有人验证过"编辑 2 秒后真的会去保存"**。
//   这一条就是补这个洞。
//
// 【这条测试能证明什么、不能证明什么（写清楚，免得又变成"我以为"）】
//   能证明：打开自动保存 + 有一次编辑 → **2 秒后确实触发了保存流程**（用状态栏文案变化作为可观测信号）。
//   不能证明：文件被成功写对了 —— 那是 RachelSaveTest 里那批导出/打开测试的职责（各管一段）。
//   为什么不用"文件被重写"当信号：测试里没有真实媒体槽位，打包会**故意拒绝**写空槽位
//   （见 `emptySlotIsRejectedInsteadOfWritingABrokenFile`），所以文件层面的断言在这里必然失败。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoSaveTest {

    /** 等到条件成立或超时；返回是否等到（避免用固定 sleep 把测试写成"碰运气"） */
    private fun waitUntil(timeoutMs: Long = 6_000, stepMs: Long = 100, cond: () -> Boolean): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (cond()) return true
            Thread.sleep(stepMs)
        }
        return cond()
    }

    @Test
    fun theTwoSecondTimerActuallyFiresAfterAnEdit() {
        val s = TestAudio.syntheticState(seconds = 20)
        s.applyLyrics("自动保存")
        // 【前提：必须有保存目标】没有 .rachel 时自动保存**按设计**什么也不做（MOD 是只读来源）
        s.currentArchive = java.io.File.createTempFile("tuner-autosave", ".rachel")
        s.setAutoSave(true)
        assertTrue(s.autoSave, "开关要打开")

        val before = s.statusMessage
        s.placeCharAt(40_000L)                       // 一次编辑 → markEdited → 调度 2 秒后的保存
        assertTrue(s.archiveDirty, "编辑后应标记为未保存")
        val afterEdit = s.statusMessage
        println("[自动保存] 编辑后状态栏：$afterEdit")

        // 2 秒定时器 + 保存流程（打包会因缺媒体槽位而失败，但"失败"本身就是"定时器跑了"的证据）
        val fired = waitUntil { s.statusMessage != afterEdit && s.statusMessage != before }
        println("[自动保存] 等待后状态栏：${s.statusMessage}")
        assertTrue(
            fired,
            "★ 打开自动保存 + 有一次编辑 → 2 秒后必须触发保存流程（状态栏应有变化）。" +
                "现在没变化说明定时器根本没跑 —— 那就是用户报的 bug",
        )
        println("[自动保存] 2 秒定时器确实触发 ✓（状态栏：${s.statusMessage}）")
    }

    @Test
    fun withAutoSaveOffNothingHappensAfterAnEdit() {
        val s = TestAudio.syntheticState(seconds = 20)
        s.applyLyrics("自动保存关")
        s.currentArchive = java.io.File.createTempFile("tuner-autosave-off", ".rachel")
        assertFalse(s.autoSave, "默认必须是关的")
        s.placeCharAt(40_000L)
        val afterEdit = s.statusMessage
        Thread.sleep(2_800)                          // 等过 2 秒
        assertTrue(
            s.statusMessage == afterEdit,
            "★ 关着的时候，编辑后不许自己去保存（默认关是用户要求的；否则就是「我明明关了它却动了我的文件」）",
        )
        assertTrue(s.archiveDirty, "没保存 → 仍然是未保存状态")
        println("[自动保存] 关闭时：编辑后无动作 ✓")
    }
}

// ============================================
// 【顺手补上的一条】打开开关但还没有工程文件时，必须**当场**说清前提
//（否则用户看到勾亮了却什么都不发生，只能以为坏了 —— 用户就是这么问的）
// ============================================
class AutoSaveHintTest {
    @Test
    fun enablingWithoutAnArchiveSaysSoImmediately() {
        val s = TestAudio.syntheticState(seconds = 5)
        s.setAutoSave(true)
        assertTrue(
            s.statusMessage.contains("导出为") && s.statusMessage.contains("自动保存"),
            "★ 没有工程文件时必须当场说明白：${s.statusMessage}",
        )
        println("[自动保存] 无工程文件提示：${s.statusMessage} ✓")
    }
}
