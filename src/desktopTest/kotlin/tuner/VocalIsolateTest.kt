// ============================================
// 【VocalIsolateTest.kt】纯人声提取的测试
//
// 【用户需求】"用原曲和伴奏做纯人声试试，这样听得清楚，mel 谱图也干净。"
//
// 【怎么验】合成"原曲 = 人声(440Hz) + 伴奏(220Hz)、伴奏轨 = 伴奏(220Hz)"：
//   · 纯函数：VocalIsolator.extract 出来的人声应只剩 440Hz（220Hz 的伴奏被消掉）——
//     用"提取结果与纯人声信号的差值 RMS"来量化（越小 = 消得越干净）；
//   · 【对齐】伴奏故意偏移 1000 帧（25ms）→ 对齐后仍能消掉（证明对齐生效）；
//   · 【增益匹配】伴奏轨整体响 2 倍（相当于响度归一化过）→ 增益匹配后仍能消掉；
//   · 端到端：MOD 加载（原曲从 base.rachel）→ 提取纯人声 → 谱图用纯人声重算。
// ============================================
package tuner

import java.io.File
import javax.sound.sampled.AudioFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import tuner.app.TunerState
import tuner.audio.LoadedAudio
import tuner.audio.VocalIsolator
import tuner.audio.WaveformPeaks
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class VocalIsolateTest {

    private val SR = 40000

    private fun tone(freq: Double, seconds: Double, amp: Double = 0.5): ShortArray {
        val n = (seconds * SR).toInt()
        return ShortArray(n) { i -> (sin(2.0 * PI * freq * i / SR) * amp * 32767).toInt().toShort() }
    }

    /** 单声道 LoadedAudio */
    private fun mono(pcm: ShortArray): LoadedAudio =
        LoadedAudio(File("synth.wav"), AudioFormat(SR.toFloat(), 16, 1, true, false), pcm.size.toLong(), pcm)

    /** 两段信号的差值 RMS（越小 = 越接近） */
    private fun diffRms(a: ShortArray, b: ShortArray): Double {
        val n = minOf(a.size, b.size)
        var sum = 0.0
        for (i in 0 until n) {
            val d = (a[i] - b[i]).toDouble()
            sum += d * d
        }
        return sqrt(sum / n.coerceAtLeast(1)) / 32768.0
    }

    // ============================================
    // 【一】纯函数：同源混音相减 → 伴奏消掉，人声留下
    // 【信号设计】人声 440Hz 在 0~1.0s 与 1.5~2.0s（中间 0.5s 人声停顿 = 纯伴奏）——
    //   人声停顿是增益匹配（25 分位数）能取到"纯伴奏块"的前提，真实音乐人声本来就有间歇。
    // ============================================
    @Test
    fun extractCancelsAccompaniment() {
        val accomp = tone(220.0, 2.0)                   // 伴奏：220Hz（连续）
        val vocal1 = tone(440.0, 1.0)                   // 人声前半：0~1s
        val song = ShortArray(accomp.size) { i ->       // 原曲 = 人声 + 伴奏（0~1s 有 440Hz）
            val v = if (i < vocal1.size) vocal1[i] else 0
            ((v + accomp[i]).coerceIn(-32768, 32767)).toShort()
        }
        val result = VocalIsolator.extract(mono(song), mono(accomp))
        println("[纯人声] 基线：偏移=${result.offsetFrames} 帧 增益=${"%.2f".format(result.gain)}（应 ≈1.0）")
        assertTrue(result.gain in 0.9f..1.1f, "★ 增益匹配应 ≈1.0（人声停顿处 ratio=1；实际 ${result.gain}）")
        // 提取结果应接近纯人声：后半段（人声停顿）应≈0，前半段应≈440Hz 人声
        var sumVocal = 0.0; var nVocal = 0
        for (i in 0 until vocal1.size) {
            val d = (result.pcm[i] - vocal1[i]).toDouble()
            sumVocal += d * d; nVocal++
        }
        val err = sqrt(sumVocal / nVocal) / 32768.0
        println("[纯人声] 有声段提取误差 RMS = ${"%.4f".format(err)}（人声自身 RMS ≈ 0.35）")
        assertTrue(err < 0.03, "★ 伴奏应被消掉（有声段误差 RMS $err 应 < 0.03）")
        // 停顿段（1~2s）应接近全零（伴奏被完全消掉）
        var sumSil = 0.0
        for (i in SR until result.pcm.size) { val x = result.pcm[i].toDouble() / 32768.0; sumSil += x * x }
        val silRms = sqrt(sumSil / (result.pcm.size - SR))
        println("[纯人声] 停顿段残差 RMS = ${"%.4f".format(silRms)}（应 ≈0）")
        assertTrue(silRms < 0.02, "★ 人声停顿段的残差应 ≈0（伴奏消干净；实际 $silRms）")
    }

    // ============================================
    // 【二】★ 对齐：伴奏延迟 1000 帧（25ms）→ 对齐后仍能消掉
    // 【语义】shifted[i] = accomp[i-1000]（伴奏右移/延迟 1000 帧）：
    //   要从 shifted 里读出 accomp[f]，必须读 shifted[f+1000] → offset = +1000。
    // ============================================
    @Test
    fun extractAlignsShiftedAccompaniment() {
        val accomp = tone(220.0, 2.0)
        val vocal1 = tone(440.0, 1.0)
        val song = ShortArray(accomp.size) { i ->
            val v = if (i < vocal1.size) vocal1[i] else 0
            ((v + accomp[i]).coerceIn(-32768, 32767)).toShort()
        }
        // 伴奏故意延迟 1000 帧（25ms @ 40kHz）：模拟导出时的编码延迟
        val shifted = ShortArray(accomp.size)
        for (i in shifted.indices) {
            val j = i - 1000
            if (j >= 0) shifted[i] = accomp[j]
        }
        val result = VocalIsolator.extract(mono(song), mono(shifted))
        println("[纯人声] 偏移伴奏：偏移=${result.offsetFrames} 帧 增益=${"%.3f".format(result.gain)}（gain 应 ≈1.0）")
        println("[纯人声] 偏移伴奏：检测到的偏移 = ${result.offsetFrames} 帧（±1000 都是对解）")
        // 【为什么 ±1000 都对】220Hz 的 2000 帧 = 恰好 11 个整周期 → offset=+1000 与 -1000
        // 都能让伴奏同相抵消（整数周期等值）；对纯周期测试信号这两个解物理上等价。
        assertTrue(
            kotlin.math.abs(kotlin.math.abs(result.offsetFrames) - 1000) <= 2,
            "★ 应检测到伴奏的 25ms 偏移（实际 ${result.offsetFrames} 帧，期望 ±1000±2）",
        )
        // 【为什么误差窗口取中段】offset=-1000 的解里，原曲前 25ms（f<1000）在伴奏轨里
        // **没有对应数据**（越界 → 不减）—— 那一段的残差是物理边界（那条轨在那里就是没有），
        // 不是算法错误；中段（两条轨都有数据）才是"对齐消伴奏"的真实测量。
        val mid = result.pcm.copyOfRange(2000, vocal1.size - 2000)
        val midVocal = vocal1.copyOfRange(2000, vocal1.size - 2000)
        val err = diffRms(mid, midVocal)
        println("[纯人声] 对齐后中段误差 RMS = ${"%.4f".format(err)}（边界 25ms 是物理损失，不算）")
        assertTrue(err < 0.03, "★ 对齐之后伴奏照样要被消掉（中段误差 RMS $err）")
    }

    // ============================================
    // 【三】★ 增益匹配：伴奏轨响 2 倍（响度归一化过）→ 匹配后仍能消掉
    // ============================================
    @Test
    fun extractMatchesLouderAccompaniment() {
        val accomp = tone(220.0, 2.0)
        val vocal1 = tone(440.0, 1.0)
        val song = ShortArray(accomp.size) { i ->
            val v = if (i < vocal1.size) vocal1[i] else 0
            ((v + accomp[i]).coerceIn(-32768, 32767)).toShort()
        }
        // 伴奏轨整体响 2 倍（夹在 16bit 内）—— 模拟"伴奏被响度归一化抬过"
        val loud = ShortArray(accomp.size) { i -> (accomp[i] * 2).coerceIn(-32768, 32767).toShort() }
        val result = VocalIsolator.extract(mono(song), mono(loud))
        println("[纯人声] 响伴奏：偏移=${result.offsetFrames} 帧 增益 = ${"%.2f".format(result.gain)}（应 ≈ 0.5）")
        assertTrue(result.gain in 0.4f..0.6f, "★ 增益匹配应把 2 倍响的伴奏缩回 0.5（实际 ${result.gain}）")
        val err = diffRms(result.pcm.copyOfRange(0, vocal1.size), vocal1)
        println("[纯人声] 增益匹配后有声段误差 RMS = ${"%.4f".format(err)}（offset=0，无边界损失）")
        assertTrue(err < 0.03, "★ 增益匹配之后伴奏照样要被消掉（误差 RMS $err）")
    }

    // ============================================
    // 【四】端到端：MOD 加载 → 提取纯人声 → 谱图用纯人声重算
    // ============================================
    @Test
    fun modVocalIsolateSwitchesSpectrogram() {
        val modDir = File("/home/atlantis/ylcsworkplace/lyrics-tuner/1201")
        if (!modDir.isDirectory) { println("[纯人声·端到端] 本机没有 1201 MOD（跳过）"); return }
        val s = TunerState()
        s.openMod(modDir.absolutePath)
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline) {
            if (s.statusMessage.contains("已加载 MOD") && !s.isLoading) break
            Thread.sleep(20)
        }
        assertTrue(s.statusMessage.contains("已加载 MOD"), "MOD 应加载成功：${s.statusMessage}")
        assertNotNull(s.accompAudio, "MOD 加载后应有伴奏轨（纯人声的数据源）")
        // ★【波形同步】切换听哪条轨，波形峰值必须跟着换（用户报障"音频波形显示要同步"）：
        // 播放、谱图、波形三条线永远同一条轨 —— 这里断言 peaks 的身份跟着 audioMode 走。
        val mixPeaks = assertNotNull(s.peaks, "加载后应有原曲波形峰值")
        // 触发提取
        s.makeVocalIsolate()
        val deadline2 = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline2 && s.vocalExtracting) Thread.sleep(20)
        println("[纯人声·端到端] ${s.statusMessage}")
        val vocal = assertNotNull(s.vocalAudio, "应提取出纯人声")
        assertEquals("vocal", s.audioMode, "提取完应自动切到人声轨")
        val vocalPeaks = assertNotNull(s.peaks, "人声模式下波形峰值必须就位")
        assertTrue(vocalPeaks !== mixPeaks, "★ 切到人声后波形必须换成人声的峰值（不能再画原曲波形）")
        // 切到伴奏：波形换成伴奏峰值（第三个身份，不能和原曲/人声混用）
        s.setAudioMode("accomp")
        val accompPeaks = assertNotNull(s.peaks, "伴奏模式下波形峰值必须就位")
        assertTrue(accompPeaks !== mixPeaks && accompPeaks !== vocalPeaks, "★ 切到伴奏后波形必须换成伴奏的峰值")
        // 切回原曲：波形回到原曲峰值（缓存没丢）
        s.setAudioMode("mix")
        assertTrue(s.peaks === mixPeaks, "★ 切回原曲后波形必须换回原曲峰值（同一份缓存）")
        // 回到人声，让后续谱图断言在"人声谱"的语义下继续（与老断言一致）
        s.setAudioMode("vocal")
        // 【状态栏不断言文案】提取成功后状态栏可能被"谱图分析/钢琴轨重渲"的异步完成消息
        // 覆盖（它们的回填也在主线程）；提取本身成功的判据就是上面两条（vocal 就位 + 模式切换）。
        // 谱图应切到纯人声（重算后与 vocal 同源）
        val deadline3 = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline3 && s.spectrogramLoading) Thread.sleep(20)
        val spec = assertNotNull(s.spectrogram, "谱图应用纯人声重算")
        // 谱图列数应与人声轨一致（纯人声 = 原曲帧数）
        println("[纯人声·端到端] 人声 ${vocal.frames} 帧，谱图 ${spec.frameCount} 列，状态栏 = ${s.statusMessage}")
        assertTrue(spec.frameCount > 1000, "谱图应基于纯人声重算（${spec.frameCount} 列）")
        s.player?.close()
    }
}
