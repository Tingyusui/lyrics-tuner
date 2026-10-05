// ============================================
// 【ChorusCopyTest.kt】副歌复制内核（纯函数）
// 守：平移量算对、简谱照抄、未打轴的跳过、原字帧不动、结果有序、空选区安全。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import tuner.app.ChorusCopy
import tuner.model.CharFrame

class ChorusCopyTest {

    private fun frame(start: Long, end: Long, jianpu: Int = -1, oct: Int = 0) =
        CharFrame(startFrame = start, endFrame = end, jianpu = jianpu, jianpuOctave = oct)

    @Test
    fun shiftsThePickedFramesToTheTarget() {
        // 第一遍副歌：三个字在 10s / 10.5s / 11s；第二遍从 40s 开始
        val chars = listOf(
            frame(400_000, 420_000, jianpu = 1),
            frame(420_000, 440_000, jianpu = 3),
            frame(440_000, 460_000, jianpu = 5, oct = 1),
        )
        val plan = ChorusCopy.plan(chars, 0..2, targetFrame = 1_600_000)   // 40s（40kHz）
        assertEquals(3, plan.count, "三个字都该被复制")
        assertEquals(1_200_000L, plan.offsetFrames, "平移量 = 目标 − 第一个字的起点")
        assertEquals(listOf(1_600_000L, 1_620_000L, 1_640_000L), plan.frames.map { it.startFrame })
        assertEquals(listOf(1, 3, 5), plan.frames.map { it.jianpu }, "★ 副歌旋律一样 → 简谱照抄")
        assertEquals(listOf(0, 0, 1), plan.frames.map { it.jianpuOctave }, "八度点也照抄")
        println("[副歌复制] 平移 ${plan.offsetMs} ms · ${plan.count} 个字 ✓")
    }

    @Test
    fun originalFramesAreNeverTouched() {
        val chars = listOf(frame(100, 200, jianpu = 2), frame(200, 300, jianpu = 4))
        val before = chars.map { it.startFrame to it.endFrame }
        ChorusCopy.plan(chars, 0..1, targetFrame = 900)
        assertEquals(before, chars.map { it.startFrame to it.endFrame }, "★ 这是复制，不是移动：原字帧一个都不许动")
    }

    @Test
    fun unplacedFramesAreSkippedWithACount() {
        val chars = listOf(
            frame(-1, -1, jianpu = 1),          // 还没打轴（startFrame = -1）
            frame(500, 600, jianpu = 3),
            frame(-1, -1, jianpu = 5),
        )
        val plan = ChorusCopy.plan(chars, 0..2, targetFrame = 5_000)
        assertEquals(1, plan.count, "只复制已打轴的")
        assertEquals(2, plan.skippedUnplaced, "★ 跳过的个数要报出来（不能悄悄少复制）")
        println("[副歌复制] 跳过未打轴 ${plan.skippedUnplaced} 个 ✓")
    }

    @Test
    fun emptyOrAllUnplacedIsHarmless() {
        assertEquals(0, ChorusCopy.plan(emptyList(), 0..3, 100).count, "空工程不许崩")
        assertEquals(0, ChorusCopy.plan(listOf(frame(-1, -1)), 0..0, 100).count, "全是未打轴 → 复制不出东西")
        assertEquals(0, ChorusCopy.plan(listOf(frame(10, 20)), 5..9, 100).count, "越界选区 → 空计划（不崩）")
        println("[副歌复制] 空/越界选区安全 ✓")
    }

    @Test
    fun resultIsSortedEvenIfTheSelectionWasNot() {
        val chars = listOf(frame(300, 400), frame(100, 200))       // 故意乱序
        val plan = ChorusCopy.plan(chars, 0..1, targetFrame = 1_000)
        assertTrue(
            plan.frames.map { it.startFrame } == plan.frames.map { it.startFrame }.sorted(),
            "★ 复制结果必须按时间有序（工程依赖这个不变式）",
        )
        println("[副歌复制] 结果有序 ✓")
    }
}

// ============================================
// 【状态层】副歌复制的端到端（用真工程状态，不是纯函数）
// 守：真的多出这些字帧、时间对、**一步可撤**、播放条前没东西时给提示而不是乱改。
// ============================================
class ChorusCopyStateTest {

    private fun state(seconds: Int = 60): tuner.app.TunerState {
        val s = TestAudio.syntheticState(seconds = seconds)
        s.applyLyrics("一二三四五六七八")
        return s
    }

    @Test
    fun copiesTheSegmentToThePlayheadInOneStep() {
        val s = state()
        s.placeCharAt(400_000)          // 10s
        s.placeCharAt(500_000)          // 12.5s
        s.placeCharAt(600_000)          // 15s
        assertEquals(3, s.project.chars.size)
        s.selectChar(0)
        s.seek(2_000_000)             // 播放条放到 50s（第二遍副歌的起点）
        assertTrue(s.copySegmentToPlayhead(), "复制应成功")
        assertEquals(6, s.project.chars.size, "★ 三个字各复制一份")
        val times = s.project.chars.map { it.startFrame }
        // 【期望值我第一版写错了】复制出来的是"第一个字对齐播放条"→ 50s / 52.5s / 55s
        // （偏移 = 2,000,000 − 400,000 = 1,600,000 帧 = 40 秒；我错写成 1.6M/1.7M/1.8M，
        //   那是"40s 处"而不是"50s 处"——测试当场把这个算错抓出来了）
        assertTrue(
            times.containsAll(listOf(2_000_000L, 2_100_000L, 2_200_000L)),
            "★ 复制段第一个字要对齐播放条（50s 起）：$times",
        )
        assertTrue(s.undo(), "★ 整段复制必须能一步撤回")
        assertEquals(3, s.project.chars.size, "撤回后回到复制前")
        println("[副歌复制] 状态层：复制 + 一步撤回 ✓")
    }

    @Test
    fun refusesPolitelyWhenThereIsNothingToCopy() {
        val s = state()
        s.placeCharAt(400_000)
        s.selectChar(0)
        s.seek(100_000)               // 播放条在字帧**之前**
        assertFalse(s.copySegmentToPlayhead(), "取不到任何字帧 → 应拒绝")
        assertEquals(1, s.project.chars.size, "★ 拒绝时不许乱改工程")
        assertTrue(s.statusMessage.contains("副歌复制"), "要在状态栏说清为什么：${s.statusMessage}")
        println("[副歌复制] 状态层：无事可做时拒绝并说明 ✓")
    }
}
