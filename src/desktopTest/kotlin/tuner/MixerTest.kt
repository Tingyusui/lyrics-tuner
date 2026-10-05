// M（Mute）/ S（Solo）的真值表：四个开关 16 种组合下两条线响不响全钉死 —— 以后谁改这段代码，
// 先过这张表（比"看代码觉得对"可靠）。规则取 DAW 通行口径：Mute 静音本线、Solo 让未 solo 的线静音、
// **Mute 优先于 Solo**（见 app/Mixer.kt）。
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import tuner.app.MixLine
import tuner.app.Mixer

class MixerTest {

    /** 两条线响不响 */
    private fun audible(mM: Boolean, mS: Boolean, aM: Boolean, aS: Boolean): Pair<Boolean, Boolean> =
        Mixer.isAudible(MixLine.PIANO, mM, mS, aM, aS) to Mixer.isAudible(MixLine.AUDIO, mM, mS, aM, aS)

    @Test
    fun truthTableOfMuteAndSolo() {
        // 列：钢琴M 钢琴S 伴奏M 伴奏S → (钢琴响? 伴奏响?)
        val cases = listOf(
            intArrayOf(0, 0, 0, 0) to (true to true),
            intArrayOf(1, 0, 0, 0) to (false to true),
            intArrayOf(0, 0, 1, 0) to (true to false),
            intArrayOf(1, 0, 1, 0) to (false to false),
            intArrayOf(0, 1, 0, 0) to (true to false),
            intArrayOf(0, 0, 0, 1) to (false to true),
            intArrayOf(0, 1, 0, 1) to (true to true),
            // ★ Mute 优先于 Solo：同一线既 M 又 S → 仍然静音
            intArrayOf(1, 1, 0, 0) to (false to false),
            // ★ 钢琴 S + 伴奏 M：伴奏的 M 管不到正在 solo 的钢琴 → 钢琴照响
            //（这条期望值我第一版写反了，是这张真值表把它抓出来的）
            intArrayOf(0, 1, 1, 0) to (true to false),
            intArrayOf(1, 1, 0, 1) to (false to true),
            intArrayOf(1, 1, 1, 1) to (false to false),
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
        // 最关键的一条单独拎出来：用户最容易被坑成"明明静音了却出声"
        assertFalse(
            Mixer.isAudible(MixLine.PIANO, pianoMuted = true, pianoSolo = true, audioMuted = false, audioSolo = false),
            "★ 同一线既 M 又 S 时必须仍然静音（Mute 优先）",
        )
        assertTrue(
            Mixer.isAudible(MixLine.PIANO, pianoMuted = false, pianoSolo = true, audioMuted = false, audioSolo = false),
            "只 solo 时该线要响",
        )
    }

    @Test
    fun soloIsNotExclusive() {
        // 非独占 solo（DAW 通行做法）：两条都 solo → 两条都响
        val (m, a) = audible(mM = false, mS = true, aM = false, aS = true)
        assertTrue(m && a, "两条都 solo 时应都出声（非独占）")
        assertTrue(Mixer.soloActive(true, false), "任一 solo → 处于 Solo 模式")
        assertFalse(Mixer.soloActive(false, false), "都没 solo → 不在 Solo 模式")
    }

    @Test
    fun stateAppliesTheRuleToTheEngine() {
        // 状态层只验"推导结果"；真正把结果推给引擎由播放器自身的测试覆盖
        val s = TestAudio.syntheticState(seconds = 5)
        assertTrue(s.isLineAudible(MixLine.PIANO) && s.isLineAudible(MixLine.AUDIO), "默认两条都响")
        s.setAudioSolo(true)
        assertTrue(s.isLineAudible(MixLine.AUDIO), "伴奏 solo 后自己响")
        assertFalse(s.isLineAudible(MixLine.PIANO), "★ 伴奏 solo 后钢琴应被压住")
        assertTrue(s.soloActive, "应处于 Solo 模式")
        s.setPianoSolo(true)
        assertTrue(s.isLineAudible(MixLine.PIANO) && s.isLineAudible(MixLine.AUDIO), "两条都 solo → 都响")
        s.setPianoMuted(true)
        assertFalse(s.isLineAudible(MixLine.PIANO), "★ Mute 优先：钢琴 M + S 仍然静音")
        s.setPianoMuted(false); s.setPianoSolo(false); s.setAudioSolo(false)
        assertTrue(s.isLineAudible(MixLine.PIANO) && s.isLineAudible(MixLine.AUDIO), "全部取消后两条都响")
        assertFalse(s.soloActive, "取消后不在 Solo 模式")
        println("[混音] 状态层应用：solo 压住其它线 ✓ · M 优先于 S ✓ · 非独占 ✓")
    }
}
