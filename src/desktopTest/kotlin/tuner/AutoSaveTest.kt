// 自动保存：打开开关 + 有一次编辑 → 2 秒去抖后**确实触发了保存流程**（用状态栏文案变化当可观测信号）。
// 文件写没写对归 RachelSaveTest；这里没有真实媒体槽位、打包会故意拒绝写空槽位，故不碰文件内容。
package tuner

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoSaveTest {

    /** 轮询等到条件成立或超时（别用固定 sleep 把测试写成"碰运气"） */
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
        // 前提：没有 .rachel 时自动保存按设计什么也不做（MOD 是只读来源）
        s.currentArchive = java.io.File.createTempFile("tuner-autosave", ".rachel")
        s.setAutoSave(true)
        assertTrue(s.autoSave, "开关要打开")

        val before = s.statusMessage
        s.placeCharAt(40_000L)
        assertTrue(s.archiveDirty, "编辑后应标记为未保存")
        val afterEdit = s.statusMessage
        println("[自动保存] 编辑后状态栏：$afterEdit")

        // 2 秒定时器 + 保存流程：打包会因缺媒体槽位而失败，但"失败"本身就是"定时器跑了"的证据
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
        Thread.sleep(2_800)
        assertTrue(
            s.statusMessage == afterEdit,
            "★ 关着的时候，编辑后不许自己去保存（默认关是用户要求的；否则就是「我明明关了它却动了我的文件」）",
        )
        assertTrue(s.archiveDirty, "没保存 → 仍然是未保存状态")
        println("[自动保存] 关闭时：编辑后无动作 ✓")
    }
}

// 打开自动保存但还没有工程文件时，必须**当场**说清前提（否则勾亮了什么都不发生，只能以为坏了）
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
