// ============================================
// 【ChartCheckTest.kt】谱面可玩性检查（纯函数，穷举各类毛病）
//
// 守：干净谱面**零误报**（最重要 —— 一个爱叫的检查没人会用）；
//     每一类毛病都能被抓到、带定位、且"致命/建议"分级正确。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import tuner.app.ChartCheck
import tuner.model.CharFrame
import tuner.model.PitchKeyframe

class ChartCheckTest {

    private val total = 4_000_000L   // 100 秒（40kHz）

    private fun f(start: Long, jianpu: Int = 1, oct: Int = 0) =
        CharFrame(startFrame = start, endFrame = start + 8_000, jianpu = jianpu, jianpuOctave = oct)

    @Test
    fun aCleanChartProducesNoIssues() {
        val chars = listOf(f(400_000, 1), f(500_000, 3), f(600_000, 5))
        val issues = ChartCheck.check(chars, emptyList(), total, key = 0)
        assertEquals(emptyList(), issues, "★ 干净谱面必须零误报（爱叫的检查没人会用）")
        assertTrue(ChartCheck.summary(issues).contains("通过"))
        println("[谱面检查] 干净谱面：零误报 ✓")
    }

    @Test
    fun catchesOverlapAndReportsItAsFatal() {
        val chars = listOf(f(500_000), f(500_000))     // 同一位置
        val issues = ChartCheck.check(chars, emptyList(), total, key = 0)
        val overlap = issues.filter { it.code == "OVERLAP" }
        assertEquals(1, overlap.size, "重叠必须抓到")
        assertTrue(overlap.first().fatal, "★ 重叠算致命（游戏会拒）")
        assertTrue(overlap.first().message.contains("重叠"), "文案要说清楚：${overlap.first().message}")
        println("[谱面检查] 重叠 → 致命 ✓")
    }

    @Test
    fun catchesTooShortMissingJianpuAndUnplaced() {
        val chars = listOf(
            CharFrame(startFrame = 100_000, endFrame = 100_300, jianpu = 1),   // 只有 7.5ms
            CharFrame(startFrame = 200_000, endFrame = 208_000, jianpu = -1),  // 没填简谱
            CharFrame(startFrame = -1, endFrame = -1, jianpu = 3),             // 没打轴
        )
        val codes = ChartCheck.check(chars, emptyList(), total, key = 0).map { it.code }
        assertTrue("TOO_SHORT" in codes, "时长过短要抓到：$codes")
        assertTrue("NO_JIANPU" in codes, "已打轴但没简谱要抓到：$codes")
        assertTrue("UNPLACED" in codes, "没打轴的字要抓到：$codes")
        println("[谱面检查] 过短/缺简谱/未打轴 ✓")
    }

    @Test
    fun catchesHugeLeapAndBadJianpu() {
        val chars = listOf(f(100_000, 1, 0), f(200_000, 1, 2))   // 高两个八度 = 24 个半音
        val issues = ChartCheck.check(chars, emptyList(), total, key = 0)
        assertTrue(issues.any { it.code == "BIG_LEAP" }, "跨度 24 半音应提示：${issues.map { it.code }}")
        val bad = ChartCheck.check(listOf(f(100_000, 9)), emptyList(), total, key = 0)
        assertTrue(bad.any { it.code == "BAD_JIANPU" && it.fatal }, "简谱 9 越界且致命")
        println("[谱面检查] 大跨度/非法简谱 ✓")
    }

    @Test
    fun catchesKeyframeAndRangeProblems() {
        val kfs = listOf(PitchKeyframe(100_000, 1), PitchKeyframe(100_000, 2), PitchKeyframe(total + 50_000, 3))
        val chars = listOf(CharFrame(startFrame = total + 10_000, endFrame = total + 20_000, jianpu = 1))
        val codes = ChartCheck.check(chars, kfs, total, key = 0).map { it.code }
        assertTrue("KF_DUPLICATE" in codes, "关键帧同位要提示：$codes")
        assertTrue("KF_OUT_OF_RANGE" in codes, "关键帧超曲长要提示：$codes")
        assertTrue("OUT_OF_RANGE" in codes, "字帧超曲长要提示：$codes")
        println("[谱面检查] 关键帧/越界 ✓")
    }

    @Test
    fun issuesAreSortedFatalFirstAndCarryPositions() {
        val chars = listOf(
            f(100_000, 1, 0),
            f(200_000, 1, 2),          // BIG_LEAP（建议）
            f(200_000, 1, 2),          // OVERLAP（致命）
        )
        val issues = ChartCheck.check(chars, emptyList(), total, key = 0)
        assertTrue(issues.isNotEmpty())
        assertTrue(issues.first().fatal, "★ 致命问题排在最前（用户从上往下改）")
        assertTrue(issues.any { it.charIndex != null }, "能定位的要带上下标（点过去就能改）")
        println("[谱面检查] 排序与定位：${issues.map { it.code }} ✓")
    }
}

// ============================================
// 【状态层】检查只提示、不改工程（打轴是人的判断）
// ============================================
class ChartCheckStateTest {

    @Test
    fun runningTheCheckNeverTouchesTheProject() {
        val s = TestAudio.syntheticState(seconds = 30)
        s.applyLyrics("一二三")
        s.placeCharAt(400_000)
        s.placeCharAt(500_000)
        // 【故意造坏数据】placeCharAt 自己会防重叠（同一位置再点不会加第二个）——
        // 所以这里直接改数据来模拟"从别处导入/手工改坏"的谱面（校验器就是为这种情况存在的）
        s.project.chars[1].startFrame = s.project.chars[0].startFrame
        val before = s.project.chars.map { it.startFrame to it.jianpu }
        val issues = s.checkChart()
        assertTrue(issues.any { it.fatal }, "重叠应被抓成致命：${issues.map { it.code }}")
        assertEquals(before, s.project.chars.map { it.startFrame to it.jianpu }, "★ 检查不许改工程")
        assertTrue(s.statusMessage.contains("谱面检查"), "状态栏要有结论：${s.statusMessage}")
        assertEquals(issues.size, s.chartIssues.size, "结果要留在状态里供界面用")
        println("[谱面检查] 状态层：只提示不改工程 ✓（结论：${s.statusMessage}）")
    }
}
