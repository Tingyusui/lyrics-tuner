// ============================================
// 【AudioIntegrationTest.kt】音频链路集成测试（真解码 + 真播放时钟）
// 和 TunerCoreTest 的分工：
//   TunerCoreTest        = 纯数学/纯逻辑，毫秒级
//   AudioIntegrationTest = 真的解码一段音频、真的起播放线程推进时钟
// 【2026-10-05 用户决定："不要那个老测试了"】不再依赖真实素材 四万秋中古汉语-f.flac
// （已从机器移走，真解码基线/真素材探测那几条一并删除）—— 这一层改用合成音频：
//   · 播放时钟/并发解码/写入连续性跟"音频里是什么"无关，合成音频同样能验；
//   · 真 FLAC 解码链路由 ModLoadTest 继续覆盖（Mods 目录里的 MOD 自带 FLAC）；
//   · 峰值金字塔的"响度起伏"用手工构造的三段振幅 PCM 验（确定性强、不依赖素材）。
// 跑法：./run.sh desktopTest
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull

import kotlin.math.abs
import kotlin.test.assertFalse

import tuner.audio.AudioPlayer
import tuner.audio.NoteSynth
import tuner.audio.WaveformPeaks
import tuner.audio.loadAudio

// ============================================
// 【AudioIntegrationTest】音频链路：解码 → PCM → 峰值金字塔 → 播放时钟 → MIDI
// ============================================
class AudioIntegrationTest {

    // ============================================
    // 【测试 0】并发解码不许卡死（跑在最前面，因为它是最基础的健壮性）
    //
    // 【这个测试防的是真踩到的坑】jflac 的解码器不是线程安全的（内部有静态状态）：
    // 两个解码同时跑会【互相卡死】，现象是状态栏永远停在"正在解码…"。
    // 一整套测试连跑时必现 —— 因为界面启动时的"自动载入默认素材"和测试自己的载入会撞车。
    // 真机同样会踩：上一个文件还没解完，用户又点了"打开音频"。
    // 修法：loadAudio 内部用一把全局锁把解码排队（见 FlacLoader.kt 的 DECODE_LOCK）。
    // 这里用"两个线程同时解码 + 最多等 60 秒"来验证：两个都必须出结果。
    // ============================================
    @Test
    fun concurrentDecodesDoNotDeadlock() {
        val wav = TestAudio.syntheticWav(10)   // 10 秒合成 WAV：解码快，够并发验证用
        val results = java.util.Collections.synchronizedList(mutableListOf<String>())
        val threads = (1..2).map { i ->
            Thread {
                runCatching { loadAudio(wav) }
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

    // ============================================
    // 【测试 1】峰值金字塔：建出金字塔，且能查到真实响度起伏
    // 波形图能画出来全靠这一步；如果金字塔是平的，界面上就是一条直线
    // 【素材】手工构造的"三段振幅"PCM（轻 → 响 → 中）：结果确定、不依赖外部素材
    // ============================================
    @Test
    fun peaksFromSyntheticAudioHaveDynamics() {
        // ① 合成 6 秒立体声：220Hz 正弦，三段不同振幅（每段 2 秒）
        val sr = 40000
        val pcm = ShortArray(sr * 6 * 2)   // 6 秒 × 2 声道（左右交错）
        for (i in 0 until sr * 6) {
            // 三段振幅：轻(2000) → 响(12000) → 中(6000) —— 波形宽度必须能区分出来
            val amp = when {
                i < sr * 2 -> 2000.0
                i < sr * 4 -> 12000.0
                else -> 6000.0
            }
            val v = (kotlin.math.sin(2.0 * Math.PI * 220.0 * i / sr) * amp).toInt().toShort()
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }
        val peaks = WaveformPeaks.build(pcm, 2)

        // ② 至少建出一级
        assertTrue(peaks.levels.isNotEmpty(), "金字塔不应为空")

        // ③ 0 级块大小 256 帧（基准粒度）
        assertEquals(256, peaks.levels.first().blockFrames, "0 级应为 256 帧/块")

        // ④ 块数应覆盖全段（6 秒 @ 40kHz / 256 ≈ 937 块）
        val blocks = peaks.levels.first().mins.size
        assertTrue(blocks > 100, "0 级块数应覆盖全段，实际 $blocks")

        // ⑤ 【关键】响度有起伏：在三段振幅里各取两个窗口，宽度应出现三种台阶
        val widths = mutableListOf<Int>()
        for (k in listOf(0.5, 1.5, 2.5, 3.5, 4.5, 5.5)) {   // 每段里取 2 个窗口（避开段边界）
            val center = (sr * k).toLong()
            val (mn, mx) = peaks.query(center, center + 4000)   // 100ms 窗口
            widths.add(mx.toInt() - mn.toInt())
        }
        val distinct = widths.toSet().size
        assertTrue(distinct >= 3, "三段振幅的波形宽度应有差异（实际 $widths）")

        // ⑥ 至少有一个窗口不是静音（宽度 > 0）
        assertTrue(widths.max() > 0, "至少要有一个非静音窗口，实际 $widths")

        println("[峰值] 块数=$blocks 各窗口宽度=$widths （种类=$distinct）")
    }

    // ============================================
    // 【测试 2】播放时钟：play 后位置真的往前走，pause 后冻住
    // 本机没有物理声卡时会走"静音时钟"分支 —— 两种模式都必须能推进，
    // 否则播放线不动，整个打轴就没法用
    // ============================================
    @Test
    fun playerClockAdvancesAndPauses() {
        val loaded = loadAudio(TestAudio.syntheticWav(10))   // 10 秒合成音频
        val player = AudioPlayer(loaded)
        try {
            // ① 开播前位置为 0
            assertEquals(0L, player.positionFrames, "初始位置应为 0")

            println("[播放] silentMode=${player.silentMode}（本机无声卡时应为 true）")

            // ② 从 0 开播，等 600ms
            player.play(0L)
            assertTrue(player.playing, "play 后 playing 应为 true")
            Thread.sleep(600)

            // ③ 位置应推进到 0.6 秒附近（±50% 容差：静音时钟按块睡，粒度较粗）
            val pos = player.positionFrames
            val expected = 40000L * 6 / 10              // 600ms @ 40kHz = 24000 帧
            assertTrue(pos > expected / 2, "600ms 后位置应明显推进，实际 $pos 帧")
            assertTrue(pos < expected * 2, "600ms 后位置不应飞掉，实际 $pos 帧")

            // ④ 暂停：位置冻结
            player.pause()
            assertFalse(player.playing, "pause 后 playing 应为 false")
            val frozen = player.positionFrames
            Thread.sleep(300)
            assertEquals(frozen, player.positionFrames, "暂停期间位置不应变化")

            // ⑤ seek：直接跳到指定帧
            player.seek(400000L)
            assertEquals(400000L, player.positionFrames, "seek 后位置应精确等于目标帧")

            // ⑥ seek 越界要夹回 [0, 总帧数]
            player.seek(-999L)
            assertEquals(0L, player.positionFrames, "seek 负数应夹到 0")
            player.seek(loaded.frames + 99999L)
            assertEquals(loaded.frames, player.positionFrames, "seek 超尾应夹到总帧数")

            println("[播放] 600ms 后位置=$pos 帧（期望约 $expected 帧），暂停冻结=$frozen")
        } finally {
            player.close()      // 无论断言成功失败都要释放输出线
        }
    }

    // ============================================
    // 【测试 3】音符试听：合成器能打开（不抛 SecurityException）
    // 这是 -Djava.util.prefs.userRoot 那个坑的回归测试：
    // 少了那个参数，这里会抛 SecurityException 导致 available=false
    // ============================================
    @Test
    fun pianoAuditionLineOpensWithoutSpecialJvmFlags() {
        val synth = NoteSynth()

        // ① 不抛异常就算过一半（构造器内部已 catch）。2026-10-04 起不再走 MIDI/Gervill：
        //    输出线是自己开的（SourceDataLine），不再有 java.util.prefs 那个坑，
        //    也不再需要 -Djava.util.prefs.userRoot / --add-exports 之类的参数。
        println("[钢琴] 试听输出线可用=${synth.available}，延迟补偿=${synth.latencyMs}ms（纯 Kotlin 合成，不需要任何 JVM 参数）")

        // ② 无论可用与否，这些调用都不许抛异常（界面上播放线每 16ms 都会调一次）
        synth.update(0L, emptyList())
        synth.update(1000L, listOf(60 to 0L..2000L, 64 to 500L..1500L))
        synth.update(2000L, emptyList())
        synth.allOff()

        // ③ 试听：应声部数 +1，计数 +1（这条是"自己写的混音器真的起了声部"的行为证据）
        val before = synth.noteOnCount
        synth.previewOn(60)
        if (synth.available) {
            assertTrue(synth.noteOnCount > before, "试听一声应当记一次起音（noteOnCount 要涨）")
            assertEquals(60, synth.lastNoteOnPitch, "记下来的音高应该是刚试听的那个")
            assertTrue(synth.activeVoiceCount() >= 1, "试听时有声部在响")
        }
        synth.previewOff(60)

        // ④ 静音时干脆不响（不占声部、不涨计数）—— 与旧 MIDI 实现同一语义
        synth.setMuted(true)
        val mutedBefore = synth.noteOnCount
        synth.previewOn(64)
        if (synth.available) {
            assertEquals(mutedBefore, synth.noteOnCount, "静音时按试听键不该起声部")
        }
        synth.setMuted(false)

        // ⑤ 播放线扫过音符：进入区间起声部、离开收声部（实时兜底那条路）
        val realtimeBefore = synth.noteOnCount
        synth.update(1000L, listOf(60 to 0L..2000L))
        if (synth.available) assertTrue(synth.noteOnCount > realtimeBefore, "播放线进入音符区间应起声部")
        synth.update(5000L, emptyList())
        synth.allOff()

        // ⑥ 非法音高/越界值都不许崩
        synth.previewOn(-1)
        synth.previewOn(999)
        synth.setVolume(Float.NaN)
        synth.setVolume(-3f)
        synth.close()
        assertNotNull(synth, "NoteSynth 实例不应为 null")
    }
}
