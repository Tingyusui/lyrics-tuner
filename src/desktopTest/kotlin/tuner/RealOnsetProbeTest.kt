// ============================================
// 【RealOnsetProbeTest.kt】临时探测：用用户的真实音频打印起音分布
// 用途：定位"捕捉字头把第一个字帧铺到一分钟后、而歌 22 秒就开唱"的根因。
// 跑法：./run.sh desktopTest --tests tuner.RealOnsetProbeTest （看 stdout 的【探测】行）
// 这是诊断工具，不是回归测试 —— 用完可以删。
// ============================================
package tuner

import kotlin.test.Test
import tuner.app.AutoTune
import tuner.audio.OnsetDetector
import tuner.audio.Spectrogram
import tuner.audio.loadAudio
import java.io.File

class RealOnsetProbeTest {

    @Test
    fun probeOnsets() {
        val f = File("/home/atlantis/ylcsworkplace/四万秋中古汉语-f.flac")
        val audio = loadAudio(f)
        val sr = audio.format.sampleRate.toInt()
        val spec = Spectrogram.build(audio.pcm, audio.format.channels, sr)!!
        println("【探测】总长 %.2fs，谱图列 %d".format(audio.frames * 1.0 / sr, spec.frameCount))
        for (floor in listOf(0.80f, 0.65f, 0.50f, 0.35f, 0.20f, 0.12f)) {
            val o = OnsetDetector.detect(spec, sr, energyFloor = floor)
            val head = o.frames.take(15).joinToString(" ") { "%.2f".format(it * 1000.0 / sr) }
            println("【探测】阈值 %.2f → %d 个起音 | 前 15 个（秒）: %s".format(floor, o.size, head))
            if (o.size > 0) {
                val t = AutoTune.trimToVocalStart(o, sr)
                println("【探测】  trim 后 %d 个，第一个 %.2fs（最后 %.2fs）".format(
                    t.size, t.frames.first() * 1000.0 / sr, t.frames.last() * 1000.0 / sr))
            }
        }
    }

    // 【诊断】起音在整首歌上的分布 + "连续段"结构
    // 目的：确认 80% 阈值下后半段到底有没有起音（如果有，就是裁剪把它们丢了）
    @Test
    fun probeCoverage() {
        val audio = loadAudio(File("/home/atlantis/ylcsworkplace/四万秋中古汉语-f.flac"))
        val sr = audio.format.sampleRate.toInt()
        val spec = Spectrogram.build(audio.pcm, audio.format.channels, sr)!!
        val durationSec = audio.frames * 1.0 / sr
        println("【探测·覆盖】总长 %.1fs".format(durationSec))
        for (floor in listOf(0.80f, 0.50f, 0.20f)) {
            val o = OnsetDetector.detect(spec, sr, energyFloor = floor)
            // 每 20 秒一桶，看起音落在哪
            val buckets = IntArray((durationSec / 20).toInt() + 1)
            for (f in o.frames) buckets[((f * 1.0 / sr) / 20).toInt().coerceIn(0, buckets.size - 1)]++
            println("【探测·覆盖】阈值 %.2f：共 %d 个起音，首 %.1fs 末 %.1fs".format(
                floor, o.size,
                o.frames.firstOrNull()?.let { it * 1.0 / sr } ?: -1.0,
                o.frames.lastOrNull()?.let { it * 1.0 / sr } ?: -1.0))
            println("【探测·覆盖】  每 20s： " + buckets.mapIndexed { i, c -> "${i * 20}s:$c" }.joinToString(" "))
            // 连续段结构（间隔 > 4 秒就切开）
            val maxGap = sr.toLong() * 4000 / 1000
            var from = 0
            val runs = ArrayList<String>()
            for (i in 1 until o.size) {
                if (o.frames[i] - o.frames[i - 1] > maxGap) {
                    runs.add("%.1f~%.1fs(${i - from}个)".format(o.frames[from] * 1.0 / sr, o.frames[i - 1] * 1.0 / sr))
                    from = i
                }
            }
            if (o.size > 0) runs.add("%.1f~%.1fs(${o.size - from}个)".format(o.frames[from] * 1.0 / sr, o.frames.last() * 1.0 / sr))
            println("【探测·覆盖】  连续段（间隔>4s 切开）： " + runs.joinToString(" · "))
        }
    }

    // 【端到端】真实音频 + 80 字歌词，走 UI 同一条 autoCaptureCharStarts 路径，
    // 打印铺出来的第一个/最后一个字帧时间 —— 验证"第一个字帧必须在 22 秒附近"。
    @Test
    fun probeEndToEndCapture() {
        val audio = loadAudio(File("/home/atlantis/ylcsworkplace/四万秋中古汉语-f.flac"))
        val peaks = tuner.audio.WaveformPeaks.build(audio.pcm, audio.format.channels)
        val s = tuner.app.TunerState().also { it.installAudio(audio, peaks) }
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline && s.spectrogram == null && s.spectrogramLoading) {
            Thread.sleep(20)
        }
        println("【探测·端到端】谱图就绪 = ${s.spectrogram != null}")
        // 歌词长度无关紧要，这里用 80 个字模拟一首完整主歌+副歌
        s.applyLyrics("一二三四五六七八九十".repeat(8))
        s.autoCaptureCharStarts()
        val sr = audio.format.sampleRate.toInt()
        println("【探测·端到端】状态栏：${s.statusMessage}")
        println("【探测·端到端】字帧数 = ${s.project.chars.size}，第一个 = %.2fs，最后一个 = %.2fs".format(
            s.project.chars.first().startFrame * 1000.0 / sr,
            s.project.chars.last().startFrame * 1000.0 / sr))
        s.player?.close()
    }
}
