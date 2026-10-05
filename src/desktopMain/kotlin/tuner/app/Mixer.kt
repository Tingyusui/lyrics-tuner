// ============================================
// 【Mixer.kt】混音的 M（Mute）/ S（Solo）规则 —— 纯函数，可单测
//
// 【用户要求（2026-10-04）】"UI 出现元素重叠，如响度滑条和是否静音。对了，改成 M S 表示 Mute 和 Solo 吧，
// 这个逻辑你要会写，可以上网搜一搜软件 Au 的逻辑。"
//
// 【业界通用规则（DAW/音频工作站，含 Adobe Audition）】
//   ① **M（Mute）**：把这一条线静音。非独占 —— 两条线可以同时静音。
//   ② **S（Solo）**：把"**其它**没 solo 的线"静音；solo 是**非独占**的
//      （多条线可以同时 solo，那几条一起响）。任一条线 solo 之后，整个混音进入"Solo 模式"。
//   ③ **两者同时生效时的优先级**：本工程采用 **Mute 优先**（同一轨既 M 又 S → 仍然静音）——
//      Audition / Pro Tools / Logic 都是这个口径；这样"我明确静音了这条"永远说了算，
//      不会因为顺手点了个 S 就突然出声（意外出声在打轴时最烦人）。
//      （有少数 DAW 取相反口径 —— 这是产品选择，不是对错；这里写明并测死，避免以后改来改去。）
//
// 【为什么写成纯函数】这套规则是"逻辑"，不是界面：把四个开关的任意组合 → 响/不响 的真值表
// 钉在测试里（MixerTest），以后谁改这段都要先过那张表。
// ============================================
package tuner.app

/** 混音的两条线（和界面上两个轨道一一对应） */
enum class MixLine {
    // 【名字跟着实现走】用户 2026-10-05：钢琴这条线已经**不是 MIDI 了** —— 换成了纯 Kotlin 合成器
    // （见 audio/PianoSynth.kt，Gervill 退役）。所以整个工程里 midi* 一律改名 piano*，
    // 枚举也改成 PIANO：名字说错，后来人就会照着错的去改代码。
    PIANO,   // 钢琴（纯 Kotlin 合成器 / 烘焙进播放的钢琴轨）
    AUDIO,   // 原曲 / 伴奏 / 字帧线
}

object Mixer {

    /**
     * 这条线现在**该不该出声**。
     * 规则见文件头：Mute 优先于 Solo；Solo 非独占（任一 solo → 未 solo 的线静音）。
     */
    fun isAudible(
        line: MixLine,
        pianoMuted: Boolean,
        pianoSolo: Boolean,
        audioMuted: Boolean,
        audioSolo: Boolean,
    ): Boolean {
        val muted = if (line == MixLine.PIANO) pianoMuted else audioMuted
        val soloed = if (line == MixLine.PIANO) pianoSolo else audioSolo
        val anySolo = pianoSolo || audioSolo          // 有没有任何一条线在 solo（= 进入 Solo 模式）
        return !muted && (!anySolo || soloed)
    }

    /** 有没有处于 Solo 模式（界面可以据此提示"solo 中"） */
    fun soloActive(pianoSolo: Boolean, audioSolo: Boolean): Boolean = pianoSolo || audioSolo
}
