// AudioIntegrationTest：音频链路集成测试（真解码真 FLAC + 真播放时钟）。
// 与 TunerCoreTest 的分工：那边是纯数学/纯逻辑（毫秒级），这边真的把四万秋.flac 解出来、
// 真的推进播放时钟 —— "音频要能读 flac"这条需求的硬证据不是看截图，是看数字。
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull

import java.io.File
import kotlin.math.abs
import kotlin.test.assertFalse

import tuner.audio.AudioPlayer
import tuner.audio.NoteSynth
import tuner.audio.WaveformPeaks
import tuner.audio.loadAudio

class AudioIntegrationTest {

    // 工程默认素材走 Constants.DEFAULT_AUDIO 的相对查找（工作目录上溯 + 用户主目录常见位置）。
    // ★ 不许写死 /home/atlantis/... —— 换台机器就整套测试找不到素材（踩过）
    private val flacFile = Constants.DEFAULT_AUDIO

    @Test
    fun concurrentDecodesDoNotDeadlock() {
        // 真踩到的坑：jflac 解码器不是线程安全的（内部有静态状态），两个解码同时跑会互相卡死，
        // 现象是状态栏永远停在"正在解码…"。整套测试连跑必现（界面自动载入默认素材 + 测试自己载入撞车）。
        // 修法是 loadAudio 内部一把全局锁排队（FlacLoader.DECODE_LOCK）；这里两个线程同时解码，都必须出结果。
        val results = java.util.Collections.synchronizedList(mutableListOf<String>())
        val threads = (1..2).map { i ->
            Thread {
                runCatching { loadAudio(flacFile) }
                    .onSuccess { results.add("线程$i 成功 ${it.frames} 帧") }
                    .onFailure { results.add("线程$i 失败 ${it.message}") }
            }.apply {
                name = "decode-test-$i"
                isDaemon = true        // 万一真卡死，别拖着测试 JVM 不退出
                start()
            }
        }
        threads.forEach { it.join(60000) }   // 每个线程最多等 60 秒
        assertTrue(threads.none { it.isAlive }, "并发解码卡死了（loadAudio 的排队锁没生效？）")
        assertEquals(2, results.size, "两个解码都应该有结果：$results")
        println("[并发解码] $results")
    }

    @Test
    fun flacDecodesToPcm() {
        // 期望值来自本机实测基线：7211189 帧 / 40000 Hz / 2 声道 / 约 180.28 秒
        assertTrue(flacFile.exists(), "测试素材不存在：${flacFile.path}")

        val loaded = loadAudio(flacFile)

        assertEquals(40000f, loaded.format.sampleRate, "采样率应为 40000 Hz")

        assertEquals(2, loaded.format.channels, "应为双声道")

        // 判编码要用 encoding 比较而不是 format.isSigned —— 后者在 Kotlin 里是 Java 的 isSigned() 方法，
        // 属性式访问不一定可用（踩过）
        assertEquals(16, loaded.format.sampleSizeInBits, "位深应为 16")
        assertEquals(
            javax.sound.sampled.AudioFormat.Encoding.PCM_SIGNED,
            loaded.format.encoding,
            "编码应为 PCM_SIGNED（有符号）",
        )

        // ±1 帧容差：防不同 jflac 版本差一帧
        assertTrue(
            abs(loaded.frames - 7211189L) <= 1L,
            "总帧数应约 7211189，实际 ${loaded.frames}",
        )

        assertEquals(
            (loaded.frames * 2).toInt(), loaded.pcm.size,
            "PCM 长度应为 帧数×声道数",
        )

        val seconds = loaded.frames.toDouble() / loaded.format.sampleRate
        assertTrue(seconds > 180.0 && seconds < 180.6, "时长应约 180.28 秒，实际 $seconds")

        // 内容不是全零（真解出了音频，而不是一段静音占位）；稀疏采样，别把 1400 万个采样全扫一遍
        // 稀疏采样（步长 997），别把 1400 万个采样全扫一遍
        var nonZero = 0
        var i = 0
        while (i < loaded.pcm.size) {
            if (loaded.pcm[i].toInt() != 0) nonZero++
            i += 997
        }
        assertTrue(nonZero > 100, "解出的 PCM 应有大量非零采样，实际 $nonZero")

        println(
            "[FLAC] ${loaded.file.name} → ${loaded.frames} 帧 / " +
                "${loaded.format.sampleRate.toInt()} Hz / ${loaded.format.channels} 声道 / " +
                "%.2f 秒".format(seconds),
        )
    }

    @Test
    fun peaksFromRealAudioHaveDynamics() {
        val loaded = loadAudio(flacFile)
        val peaks = WaveformPeaks.build(loaded.pcm, loaded.format.channels)

        assertTrue(peaks.levels.isNotEmpty(), "金字塔不应为空")

        assertEquals(256, peaks.levels.first().blockFrames, "0 级应为 256 帧/块")

        val blocks = peaks.levels.first().mins.size
        assertTrue(blocks > 20000, "0 级块数应覆盖全曲，实际 $blocks")

        val widths = mutableListOf<Int>()
        for (k in 0 until 6) {
            val center = 40000L * 30 * k
            val (mn, mx) = peaks.query(center, center + 4000)
            widths.add(mx.toInt() - mn.toInt())
        }
        val distinct = widths.toSet().size
        assertTrue(distinct >= 3, "6 个窗口的波形宽度应有差异（实际 $widths）")

        assertTrue(widths.max() > 0, "至少要有一个非静音窗口，实际 $widths")

        println("[峰值] 块数=$blocks 各窗口宽度=$widths （种类=$distinct）")
    }

    @Test
    fun playerClockAdvancesAndPauses() {
        // 本机没有物理声卡时会走"静音时钟"分支 —— 两种模式都必须能推进，否则播放线不动、打轴没法用
        val loaded = loadAudio(flacFile)
        val player = AudioPlayer(loaded)
        try {
            assertEquals(0L, player.positionFrames, "初始位置应为 0")

            println("[播放] silentMode=${player.silentMode}（本机无声卡时应为 true）")

            player.play(0L)
            assertTrue(player.playing, "play 后 playing 应为 true")
            Thread.sleep(600)

            val pos = player.positionFrames
            val expected = 40000L * 6 / 10              // 600ms @ 40kHz = 24000 帧
            assertTrue(pos > expected / 2, "600ms 后位置应明显推进，实际 $pos 帧")
            assertTrue(pos < expected * 2, "600ms 后位置不应飞掉，实际 $pos 帧")

            player.pause()
            assertFalse(player.playing, "pause 后 playing 应为 false")
            val frozen = player.positionFrames
            Thread.sleep(300)
            assertEquals(frozen, player.positionFrames, "暂停期间位置不应变化")

            player.seek(400000L)
            assertEquals(400000L, player.positionFrames, "seek 后位置应精确等于目标帧")

            player.seek(-999L)
            assertEquals(0L, player.positionFrames, "seek 负数应夹到 0")
            player.seek(loaded.frames + 99999L)
            assertEquals(loaded.frames, player.positionFrames, "seek 超尾应夹到总帧数")

            println("[播放] 600ms 后位置=$pos 帧（期望约 $expected 帧），暂停冻结=$frozen")
        } finally {
            player.close()      // 无论断言成功失败都要释放输出线
        }
    }

    @Test
    fun pianoAuditionLineOpensWithoutSpecialJvmFlags() {
        // 2026-10-04 起不再走 MIDI/Gervill：输出线是自己开的 SourceDataLine，
        // 不再需要 -Djava.util.prefs.userRoot / --add-exports 之类的 JVM 参数
        val synth = NoteSynth()

        println("[钢琴] 试听输出线可用=${synth.available}，延迟补偿=${synth.latencyMs}ms（纯 Kotlin 合成，不需要任何 JVM 参数）")

        // 无论可用与否，这些调用都不许抛异常（界面上播放线每 16ms 都会调一次）
        synth.update(0L, emptyList())
        synth.update(1000L, listOf(60 to 0L..2000L, 64 to 500L..1500L))
        synth.update(2000L, emptyList())
        synth.allOff()

        val before = synth.noteOnCount
        synth.previewOn(60)
        if (synth.available) {
            assertTrue(synth.noteOnCount > before, "试听一声应当记一次起音（noteOnCount 要涨）")
            assertEquals(60, synth.lastNoteOnPitch, "记下来的音高应该是刚试听的那个")
            assertTrue(synth.activeVoiceCount() >= 1, "试听时有声部在响")
        }
        synth.previewOff(60)

        synth.setMuted(true)
        val mutedBefore = synth.noteOnCount
        synth.previewOn(64)
        if (synth.available) {
            assertEquals(mutedBefore, synth.noteOnCount, "静音时按试听键不该起声部")
        }
        synth.setMuted(false)

        val realtimeBefore = synth.noteOnCount
        synth.update(1000L, listOf(60 to 0L..2000L))
        if (synth.available) assertTrue(synth.noteOnCount > realtimeBefore, "播放线进入音符区间应起声部")
        synth.update(5000L, emptyList())
        synth.allOff()

        synth.previewOn(-1)
        synth.previewOn(999)
        synth.setVolume(Float.NaN)
        synth.setVolume(-3f)
        synth.close()
        assertNotNull(synth, "NoteSynth 实例不应为 null")
    }
}
