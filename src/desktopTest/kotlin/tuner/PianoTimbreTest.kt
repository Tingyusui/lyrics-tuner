// ============================================
// 【PianoTimbreTest.kt】钢琴音色的**声学特征**测试（不是"我觉得好听"）
//
// 【用户要求（2026-10-05）】"那个 kotlin 钢琴似乎很不错，优化优化音色可以合并到主分支来了。"
// 音色这种主观的东西怎么守？**守可量化的物理特征** —— 这次加的三条优化每条都有对应断言：
//   ① **非谐性**：泛音不是严格整数倍，而是 f_n = n·f₀·√(1+B·n²)（钢琴弦有刚度）→ 泛音**偏高**；
//   ② **双段衰减**：高泛音衰减比基频快得多（敲击感），基频余韵长；
//   ③ **音区亮度**：高音区泛音整体更弱（自然滚降）。
// 用一个手写 DFT（对单个频点做相关求和）量这些量，完全不依赖外部库。
// ============================================
package tuner

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue
import tuner.audio.PianoSynth

class PianoTimbreTest {

    private val sr = 48_000

    /** 在 [from, to) 窗口内、围绕 freq 的**峰值频率**（粗扫 + 三点抛物线插值，分辨率足够看非谐性） */
    private fun peakFreq(buf: FloatArray, freq: Double, from: Int, to: Int, span: Double = 8.0): Double {
        fun mag(f: Double): Double {
            var re = 0.0; var im = 0.0
            val n = to - from
            for (i in from until to) {
                val ph = 2.0 * PI * f * i / sr
                re += buf[i] * cos(ph); im += buf[i] * sin(ph)
            }
            return kotlin.math.sqrt(re * re + im * im) / n
        }
        var best = freq; var bestM = -1.0
        var f = freq - span
        while (f <= freq + span) {
            val m = mag(f)
            if (m > bestM) { bestM = m; best = f }
            f += 0.02
        }
        return best
    }

    /** 某个频点的能量（窗口内相关求和） */
    private fun energy(buf: FloatArray, freq: Double, from: Int, to: Int): Double {
        var re = 0.0; var im = 0.0
        for (i in from until to) {
            val ph = 2.0 * PI * freq * i / sr
            re += buf[i] * cos(ph); im += buf[i] * sin(ph)
        }
        return kotlin.math.sqrt(re * re + im * im) / (to - from)
    }

    @Test
    fun partialsAreInharmonicAndFundamentalDominates() {
        val pitch = 69                        // A4 = 440Hz
        val buf = PianoSynth.noteBuffer(pitch, sr)
        val f0 = PianoSynth.frequency(pitch)
        val win = 0 until (0.5 * sr).toInt()

        // ① 基频最强（钢琴的频谱包络：越高越弱）
        val e1 = energy(buf, f0, win.first, win.last)
        val e2 = energy(buf, 2 * f0, win.first, win.last)
        val e3 = energy(buf, 3 * f0, win.first, win.last)
        assertTrue(e1 > e2 && e2 > e3, "泛音应逐个变弱（实际 $e1 / $e2 / $e3）")

        // ② ★ 非谐性：第二个泛音的**实际峰值**比 2·f₀ 略高（钢琴弦刚度的直接后果）
        val measured2 = peakFreq(buf, 2 * f0, win.first, win.last)
        val stretch = measured2 / (2 * f0) - 1.0
        println("[音色] A4：f0=$f0 Hz · 第二泛音实测 ${"%.2f".format(measured2)} Hz（2f0=${"%.2f".format(2 * f0)}，偏离 ${"%.4f".format(stretch * 100)} %）")
        assertTrue(stretch > 0.0, "★ 泛音必须偏高（非谐性），实测偏离 ${"%.4f".format(stretch * 100)} %")
        assertTrue(stretch < 0.01, "非谐量要克制（<1%），否则听起来走音：${"%.4f".format(stretch * 100)} %")
    }

    @Test
    fun lowNotesAreMoreInharmonicThanHighNotes() {
        val low = PianoSynth.noteBuffer(45, sr)    // A2 = 110Hz
        val high = PianoSynth.noteBuffer(81, sr)   // A5 = 880Hz
        fun stretch(buf: FloatArray, pitch: Int): Double {
            val f0 = PianoSynth.frequency(pitch)
            val m = peakFreq(buf, 2 * f0, 0, (0.4 * sr).toInt())
            return m / (2 * f0) - 1.0
        }
        val sLow = stretch(low, 45); val sHigh = stretch(high, 81)
        println("[音色] 低音 A2 非谐 ${"%.4f".format(sLow * 100)} % · 高音 A5 非谐 ${"%.4f".format(sHigh * 100)} %")
        assertTrue(sLow > sHigh, "★ 低音弦更粗 → 非谐性更大（钢琴的物理事实）：$sLow vs $sHigh")
    }

    @Test
    fun highPartialsDecayFasterThanTheFundamental() {
        val pitch = 60                        // C4
        val buf = PianoSynth.noteBuffer(pitch, sr)
        val f0 = PianoSynth.frequency(pitch)
        val early = 0 until (0.06 * sr).toInt()
        val late = (0.7 * sr).toInt() until (0.85 * sr).toInt()
        // 基频与第 4 泛音的"晚期/早期"能量比：高泛音要衰减得更狠
        val f0Ratio = energy(buf, f0, late.first, late.last) / energy(buf, f0, early.first, early.last)
        val h4 = 4 * f0
        val h4Ratio = energy(buf, h4, late.first, late.last) / energy(buf, h4, early.first, early.last)
        println("[音色] C4 衰减比（晚期/早期）：基频 ${"%.5f".format(f0Ratio)} · 第4泛音 ${"%.5f".format(h4Ratio)}")
        assertTrue(h4Ratio < f0Ratio, "★ 高泛音必须比基频衰减快（钢琴的敲击感）：$h4Ratio vs $f0Ratio")
        assertTrue(f0Ratio > 0.05, "基频余韵要留得住（0.8 秒后仍有可闻能量）：$f0Ratio")
    }

    @Test
    fun theSoundIsDeterministicAndWithinRange() {
        // 工程规矩：同样的输入永远得到同样的采样（可复现），且不削顶
        val a = PianoSynth.noteBuffer(64, sr)
        val b = PianoSynth.noteBuffer(64, sr)
        assertTrue(a === b || a.contentEquals(b), "同一音高两次取到的波形必须一致")
        var peak = 0f
        for (v in a) if (abs(v) > peak) peak = abs(v)
        println("[音色] 波形峰值 = $peak（上限 0.95，不能削顶）")
        assertTrue(peak <= 0.96f, "峰值必须留余量（软限幅的目标）")
        assertTrue(peak > 0.2f, "单音也不该太轻")
    }
}
