// M（Mute）/ S（Solo）规则：Solo 非独占，任一条 solo → 未 solo 的线全静音；本工程取 Mute 优先
// （Audition / Pro Tools / Logic 同口径：明确静音了就永远说得算）。真值表钉在 MixerTest。
package tuner.app

enum class MixLine {
    // 名字跟着实现走：钢琴线已是纯 Kotlin 合成器（PianoSynth），不再有 MIDI 路径
    PIANO,
    AUDIO,
}

object Mixer {

    fun isAudible(
        line: MixLine,
        pianoMuted: Boolean,
        pianoSolo: Boolean,
        audioMuted: Boolean,
        audioSolo: Boolean,
    ): Boolean {
        val muted = if (line == MixLine.PIANO) pianoMuted else audioMuted
        val soloed = if (line == MixLine.PIANO) pianoSolo else audioSolo
        val anySolo = pianoSolo || audioSolo
        return !muted && (!anySolo || soloed)
    }

    fun soloActive(pianoSolo: Boolean, audioSolo: Boolean): Boolean = pianoSolo || audioSolo
}
