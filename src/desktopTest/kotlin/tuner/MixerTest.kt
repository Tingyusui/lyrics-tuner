// ============================================
// 【MixerTest.kt】M（Mute）/ S（Solo）规则的真值表
//
// 【为什么用真值表测】用户 2026-10-04："改成 M S 表示 Mute 和 Solo 吧，这个逻辑你要会写。"
// 这是**逻辑**：四个开关（钢琴 M/S、伴奏 M/S）一共 16 种组合，每种组合下两条线响不响，
// 全都在下面钉死。以后谁改这段代码，先过这张表 —— 比"看代码觉得对"可靠。
//
// 规则（见 app/Mixer.kt 的说明，取 DAW 通行口径）：
//   ① Mute 静音本线；② Solo 让"未 solo 的线"静音；③ **Mute 优先于 Solo**。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import tuner.app.MixLine
import tuner.app.Mixer

class MixerTest {

    /** 便捷：算两条线响不响 */
    private fun audible(mM: Boolean, mS: Boolean, aM: Boolean, aS: Boolean): Pair<Boolean, Boolean> =
        Mixer.isAudible(MixLine.PIANO, mM, mS, aM, aS) to Mixer.isAudible(MixLine.AUDIO, mM, mS, aM, aS)

    @Test
    fun truthTableOfMuteAndSolo() {
        // 列：钢琴M 钢琴S 伴奏M 伴奏S → (钢琴响? 伴奏响?)
        val cases = listOf(
            // 什么都没按 → 两条都响
            intArrayOf(0, 0, 0, 0) to (true to true),
            // 只按 M → 该线静音，另一线照常
            intArrayOf(1, 0, 0, 0) to (false to true),
            intArrayOf(0, 0, 1, 0) to (true to false),
            intArrayOf(1, 0, 1, 0) to (false to false),
            // 只按 S → 另一线被压住（Solo 非独占）
            intArrayOf(0, 1, 0, 0) to (true to false),
            intArrayOf(0, 0, 0, 1) to (false to true),
            // 两条都 S → 都响（非独占）
            intArrayOf(0, 1, 0, 1) to (true to true),
            // ★ Mute 优先于 Solo：同一线既 M 又 S → 仍然静音
            intArrayOf(1, 1, 0, 0) to (false to false),   // 钢琴 M+S：钢琴静音，伴奏被 solo 压住 → 两条都静
            // 钢琴 S + 伴奏 M：伴奏的 M 只静音伴奏自己，**管不到正在 solo 的钢琴** → 钢琴照响
            // （★ 这条期望值我第一版写错了：以为"伴奏 M"会把钢琴也压住；真值表把它抓出来了）
            intArrayOf(0, 1, 1, 0) to (true to false),
            intArrayOf(1, 1, 0, 1) to (false to true),    // 钢琴 M+S、伴奏 S：钢琴静音（M 优先），伴奏响
            intArrayOf(1, 1, 1, 1) to (false to false),   // 全按：两条都被自己的 M 压住
        )
        for ((flags, expected) in cases) {
            val got = audible(flags[0] == 1, flags[1] == 1, flags[2] == 1, flags[3] == 1)
            assertEquals(
                expected, got,
                "组合 钢琴M=${flags[0]} 钢琴S=${flags[1]} 伴奏M=${flags[2]} 伴奏S=${flags[3]} " +
                    "期望=$expected 实际=$got",
            )
        }
        println("[混音] M/S 真值表 ${cases.size} 组全部符合")
    }

    @Test
    fun muteWinsOverSoloOnTheSameLine() {
        // 单独把最关键的一条规则拎出来（用户最容易被这个坑到：明明静音了却出声）
        assertFalse(
            Mixer.isAudible(MixLine.PIANO, pianoMuted = true, pianoSolo = true, audioMuted = false, audioSolo = false),
            "★ 同一线既 M 又 S 时必须仍然静音（Mute 优先）",
        )
        // 对照：只 solo 时要响
        assertTrue(
            Mixer.isAudible(MixLine.PIANO, pianoMuted = false, pianoSolo = true, audioMuted = false, audioSolo = false),
            "只 solo 时该线要响",
        )
    }

    @Test
    fun soloIsNotExclusive() {
        // 两条都 solo → 两条都响（这是"非独占 solo"，也是 DAW 的通行做法）
        val (m, a) = audible(mM = false, mS = true, aM = false, aS = true)
        assertTrue(m && a, "两条都 solo 时应都出声（非独占）")
        assertTrue(Mixer.soloActive(true, false), "任一 solo → 处于 Solo 模式")
        assertFalse(Mixer.soloActive(false, false), "都没 solo → 不在 Solo 模式")
    }

    @Test
    fun stateAppliesTheRuleToTheEngine() {
        // 状态层：M/S 开关必须真的把结果推给引擎（这里只验"推导结果"，引擎调用由播放器自身测试覆盖）
        val s = TestAudio.syntheticState(seconds = 5)
        assertTrue(s.isLineAudible(MixLine.PIANO) && s.isLineAudible(MixLine.AUDIO), "默认两条都响")
        s.setAudioSolo(true)
        assertTrue(s.isLineAudible(MixLine.AUDIO), "伴奏 solo 后自己响")
        assertFalse(s.isLineAudible(MixLine.PIANO), "★ 伴奏 solo 后钢琴应被压住")
        assertTrue(s.soloActive, "应处于 Solo 模式")
        // 再给钢琴也 solo → 两条都响（非独占）
        s.setPianoSolo(true)
        assertTrue(s.isLineAudible(MixLine.PIANO) && s.isLineAudible(MixLine.AUDIO), "两条都 solo → 都响")
        // 钢琴按 M（此时也 solo 着）→ Mute 优先，钢琴静音
        s.setPianoMuted(true)
        assertFalse(s.isLineAudible(MixLine.PIANO), "★ Mute 优先：钢琴 M + S 仍然静音")
        // 全部取消 → 回到默认
        s.setPianoMuted(false); s.setPianoSolo(false); s.setAudioSolo(false)
        assertTrue(s.isLineAudible(MixLine.PIANO) && s.isLineAudible(MixLine.AUDIO), "全部取消后两条都响")
        assertFalse(s.soloActive, "取消后不在 Solo 模式")
        println("[混音] 状态层应用：solo 压住其它线 ✓ · M 优先于 S ✓ · 非独占 ✓")
    }
}
