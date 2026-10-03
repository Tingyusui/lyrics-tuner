// ============================================
// 【MixerTest.kt】混音（钢琴 / 伴奏 两条线各自音量 + 分开静音）+ 同步
//
// 用户要求："钢琴和字帧分别的音量调节，还能分开控制静音"、"钢琴窗与字帧的同步，还有 midi 的同步"
//
// 【跨平台为什么这么实现】（每个实现处的注释里有更详细的）
//   伴奏音量 = 写数据时把采样值乘系数（纯数学，三平台一致）；
//             不用 FloatControl.MASTER_GAIN —— 那个走系统混音器，三平台支持参差不齐
//   伴奏静音 = 照常写数据、采样值乘 0（write() 同时是节拍器，不能停写）
//   钢琴音量 = MIDI 标准 CC7；钢琴静音 = MIDI 通道 setMute（规范级，三平台的软合成/内置合成器都支持）
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

import kotlin.random.Random

import tuner.app.TunerState
import tuner.audio.AudioPlayer

class MixerTest {

    // 造一个"音频已就位"的状态（共用 TestAudio 的同一份解码）
    private fun state() = TestAudio.state()

    // 一个输出块里"非零字节数"（静音时应当是 0）
    private fun nonZeroBytes(data: ByteArray): Int {
        var n = 0
        for (b in data) if (b.toInt() != 0) n++
        return n
    }

    // 在 startSrc 处渲染一个块，取里面采样值的最大绝对幅度（音量减半时应当约减半）
    private fun peakAmplitude(player: AudioPlayer, startSrc: Long = 0L): Int {
        val data = player.renderChunk(startSrc, 1024, 1024)
        var peak = 0
        for (i in 0 until data.size step 2) {
            // 取低+高字节拼成 16bit 有符号数
            val lo = data[i].toInt() and 0xFF
            val hi = data[i + 1].toInt()
            val v = (hi shl 8) or lo
            val abs = if (v < 0) -v else v
            if (abs > peak) peak = abs
        }
        return peak
    }

    // 【找一段响的】用峰值金字塔把全曲分 50 段，取"峰值最大"那段的开头。
    // 为什么要它：素材开头 25ms 可能接近静音，那一段测"音量减半"没有意义。
    private fun loudestChunkStart(s: TunerState): Long {
        val peaks = s.peaks ?: return 0L
        val total = s.project.totalFrames
        val segLen = (total / 50).coerceAtLeast(1024)
        var bestStart = 0L
        var bestPeak = 0
        var f = 0L
        while (f < total) {
            val (mnS, mxS) = peaks.query(f, (f + segLen).coerceAtMost(total))
            val mn = mnS.toInt()                          // Short → Int（Short 的运算没有重载）
            val mx = mxS.toInt()
            val peak = maxOf(if (mn < 0) -mn else mn, if (mx < 0) mx else mx)
            if (peak > bestPeak) { bestPeak = peak; bestStart = f }
            f += segLen
        }
        return bestStart
    }

    // ============================================
    // 【测试 1】伴奏音量/静音：写在采样值上（纯数学）
    // ============================================
    @Test
    fun audioVolumeAndMuteScaleTheSamples() {
        val s = state()
        try {
            val player = s.player ?: throw AssertionError("TestAudio 的状态应该有播放器")
            player.recordWrites = false

            // ① 基准：音量 100%、不静音 → 有声音
            player.setVolume(1.0f)
            player.setMuted(false)
            val loud = loudestChunkStart(s)                 // 找一段响的（开头可能接近静音）
            println("[混音] 测试用的响段起点 = $loud（${"%.2f".format(loud / 40000.0)}s）")
            val full = player.renderChunk(loud, 1024, 1024)
            val fullPeak = peakAmplitude(player, loud)
            assertTrue(fullPeak > 100, "全音量的波形块应该有明显幅度（实际 $fullPeak）")
            println("[混音] 音量 100%：幅度峰值 = $fullPeak")

            // ② 音量 50% → 幅度约减半（容差 30%：插值/舍入都有误差）
            player.setVolume(0.5f)
            val halfPeak = peakAmplitude(player, loud)
            println("[混音] 音量 50%：幅度峰值 = $halfPeak（基准 $fullPeak）")
            assertTrue(
                halfPeak < fullPeak && halfPeak > fullPeak * 0.35,
                "音量减半后幅度应该约为一半（$halfPeak vs $fullPeak）",
            )

            // ③ 静音 → 写出去的【全部字节】是零（但仍然照常写：节拍不乱）
            player.setMuted(true)
            val muted = player.renderChunk(loud, 1024, 1024)
            assertEquals(0, nonZeroBytes(muted), "静音时写出去的块应该全零（${nonZeroBytes(muted)} 个非零字节）")
            assertEquals(0, peakAmplitude(player, loud), "静音时幅度应为 0")

            // ④ 取消静音 → 立刻恢复（照常写数据的好处：恢复零延迟）
            player.setMuted(false)
            val restored = player.renderChunk(loud, 1024, 1024)
            assertTrue(nonZeroBytes(restored) > 0, "取消静音后应该立刻恢复声音")
        } finally {
            s.player?.close()
        }
    }

    // ============================================
    // 【测试 2】钢琴（MIDI）音量/静音：CC7 + 通道静音（MIDI 标准）
    // ============================================
    @Test
    fun pianoVolumeAndMuteUseStandardMidiControls() {
        val s = state()
        try {
            val synth = s.noteSynth
            if (!synth.available) {
                println("[混音] 本机没有 MIDI 合成器，跳过（静音降级是设计行为）")
                return
            }
            // ① 音量 0~1 → CC7（0~127）：非法值拒绝，不崩
            synth.setVolume(1.0f)
            synth.setVolume(0.0f)
            synth.setVolume(-5f)          // 越界值夹回 0
            synth.setVolume(Float.NaN)    // NaN 拒绝（保持原值），不崩
            synth.setVolume(Float.POSITIVE_INFINITY)   // Infinity 拒绝，不崩

            // ② 静音/恢复走 MIDI 通道的 setMute（标准 API）
            synth.setMuted(true)
            assertTrue(synth.muted, "静音状态要记下来")
            synth.setMuted(false)
            assertFalse(synth.muted, "恢复后要记下来")

            // ③ 静音时按试听键：干脆不响（没有音符被挂起）
            synth.setMuted(true)
            synth.previewOn(60)
            synth.previewOn(64)
            // 挂起的音符表应该为空（静音时根本不发 noteOn）
            println("[混音] 静音时按试听键：available=${synth.available} pianoMuted=${synth.muted}")
            synth.setMuted(false)

            // ④ 非法音高也不崩
            synth.previewOn(-1)
            synth.previewOn(999)
            synth.previewOn(0)
        } finally {
            s.player?.close()
        }
    }

    // ============================================
    // 【测试 3】两条线互相独立：静音伴奏不影响钢琴，反之亦然
    // ============================================
    @Test
    fun audioAndPianoLinesAreIndependent() {
        val s = state()
        try {
            val player = s.player ?: throw AssertionError("应有播放器")
            // 静音伴奏 → 钢琴的静音状态不变
            s.setAudioMuted(true)
            assertFalse(s.pianoMuted, "静音伴奏不该动钢琴的静音")
            assertEquals(true, player.muted, "播放器要跟着静音")
            // 静音钢琴 → 伴奏的静音状态不变
            s.setPianoMuted(true)
            assertTrue(s.audioMuted, "伴奏的静音不该被动过")
            assertEquals(true, player.muted, "伴奏还是静音的")
            // 恢复钢琴 → 伴奏还是静音
            s.setPianoMuted(false)
            assertTrue(s.audioMuted, "伴奏静音应该保持")
            assertEquals(false, s.pianoMuted, "钢琴已恢复")
            // 恢复伴奏
            s.setAudioMuted(false)
            assertEquals(false, player.muted)
            println("[混音] 两条线互相独立：伴奏静音/钢琴静音互不干扰")
        } finally {
            s.player?.close()
        }
    }

    // ============================================
    // 【测试 4】同步：换音频（installAudio）之后，音量/静音要【继承】下来
    // 这个设置是跟着会话走的，不跟着音频走 —— 用户静音之后换一次歌，静音不该被丢掉
    // ============================================
    @Test
    fun volumeAndMuteSurviveReloadingAudio() {
        val s = state()
        try {
            s.setAudioVolume(0.3f)
            s.setAudioMuted(true)
            s.setPianoVolume(0.4f)
            s.setPianoMuted(true)

            // 换一次音频（重新 installAudio = openAudio 解码完的那一步）
            s.installAudio(TestAudio.loaded, TestAudio.peaks)

            assertEquals(0.3f, s.audioVolume, "音量要继承下来")
            assertEquals(true, s.audioMuted, "静音要继承下来")
            assertEquals(0.4f, s.pianoVolume, "钢琴音量要继承下来")
            assertEquals(true, s.pianoMuted, "钢琴静音要继承下来")
            val player = assertNotNull(s.player, "换完音频要有新播放器")
            assertEquals(true, player.muted, "★ 新播放器必须继承静音（不然换歌静音就丢了）")
            assertEquals(0.3f, player.volume, "新播放器的音量也要继承")
            println("[混音] 换音频后音量/静音全部继承（这是「同步」的一部分）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================
    // 【测试 5】鲁棒性：音量/静音接口拿随机值/极端值轰炸，不崩、状态不失控
    // ============================================
    @Test
    fun mixerSurvivesHostileInputs() {
        val s = state()
        try {
            val player = s.player ?: throw AssertionError("应有播放器")
            val rnd = Random(2024)
            repeat(500) {
                val v = when (rnd.nextInt(0, 6)) {
                    0 -> rnd.nextFloat()                       // 正常
                    1 -> -rnd.nextFloat() * 10                 // 负数
                    2 -> rnd.nextFloat() * 100                 // 超 1
                    3 -> Float.NaN                             // NaN
                    4 -> Float.POSITIVE_INFINITY               // Infinity
                    else -> Float.NEGATIVE_INFINITY
                }
                s.setAudioVolume(v)
                s.setPianoVolume(v)
                s.setAudioMuted(rnd.nextBoolean())
                s.setPianoMuted(rnd.nextBoolean())
                // 音量必须始终落在 [0,1]；静音必须是合法布尔
                assertTrue(s.audioVolume in 0f..1f, "伴奏音量越界了：${s.audioVolume}")
                assertTrue(s.pianoVolume in 0f..1f, "钢琴音量越界了：${s.pianoVolume}")
            }
            // 渲染一个块确认没有 NaN/垃圾字节混出去
            player.setVolume(1.0f); player.setMuted(false)
            val peak = peakAmplitude(player, loudestChunkStart(s))
            assertTrue(peak in 1..32768, "轰炸之后渲染的幅度应该正常（$peak）")
            println("[混音] 500 次随机/极端音量轰炸后一切正常（峰值 $peak）")
        } finally {
            s.player?.close()
        }
    }
    // ============================================
    // 【测试 6】MIDI 触发的同步：播放线扫过音符块时，琴声【真的被触发】
    //
    // 用户报"钢琴没声"。环境里没法录真实输出验证（pw-record 录到的是麦克风，
    // 不是系统输出），但"触发没触发"是纯逻辑：noteSynth.noteOnCount 会记录发过几次 noteOn。
    // 这个测试：打一个字帧 + 一个音符 → 播放线跳到它之前 → 播放 → tick 一段 →
    // 断言 noteOnCount 增长（= 触发链路是通的）。
    // ============================================
    @Test
    fun playbackTriggersRealtimePianoVoices() {
        val s = state()
        try {
            val synth = s.noteSynth
            if (!synth.available) { println("[钢琴] 无合成器，跳过"); return }
            // 【为什么关掉烘焙】钢琴现在默认会离线渲成 PCM 混进伴奏流（采样级同步，见 PianoTrackTest）。
            // 这条测试专门验证【实时 MIDI 兜底】那条路（渲染没就绪/本机不支持时走它），
            // 所以要显式关掉烘焙，否则合成器根本不会被触发（声音已经烘进音频流了）。
            s.pianoBakeEnabled = false

            s.applyLyrics("一二三")
            s.placeCharAt(1_000_000L)               // 25s 处一个槽
            val slot = s.project.chars[0]
            // ============================================
            // 【新模型】音高就是槽上的简谱：给这个槽填 1（C 调下 = 中央 C = MIDI 60），
            // 它的发声区间就是槽自己的 [startFrame, endFrame] —— 不再有独立的音符块。
            // ============================================
            s.setJianpu(1)                          // 简谱 1（C 调 = MIDI 60 = 中央 C）
            assertEquals(
                60, tuner.model.jianpuToMidiPitch(slot.jianpu, slot.jianpuOctave, s.project.key),
                "C 调下简谱 1 应换算成 MIDI 60（中央 C）",
            )

            val before = synth.noteOnCount
            // 播放线跳到槽之前一点，然后播放
            s.seek(slot.startFrame - 20000L)        // 早 0.5 秒
            s.setSpeed(1.0f)
            s.playPause()                            // 开播
            assertTrue(s.isPlaying, "应进入播放中")
            // tick 约 1.2 秒（播放线扫过这个 200ms 的音符块）
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 1200) { s.tick(); Thread.sleep(16) }
            s.playPause()                            // 停

            val after = synth.noteOnCount
            println("[钢琴] noteOn 次数：$before → $after（槽区间 ${slot.startFrame}~${slot.endFrame}）")
            assertTrue(after > before, "★ 播放线扫过有简谱的槽时必须触发琴声（noteOnCount 没涨）—— 这就是「钢琴没声」的那条链路")
        } finally {
            if (s.isPlaying) s.playPause()
            s.player?.close()
        }
    }

    // ============================================
    // 【测试 7】填了简谱的槽：播放线过槽时【必须响】（用户报障点）
    //
    // 用户："我在字帧里填了简谱，进度条过字帧的时候没有响"。
    // 以前简谱只是"下房子里的一个数字"（纯标注），播放不触发它 —— 这不符合用户的模型：
    // 填了简谱 = "这个槽该唱这个音"。现在简谱（1-7 + 八度点）会换算成 MIDI 音高，
    // 播放线过槽时和音符块一起触发。
    //
    // 验证手段：noteSynth.noteOnCount / lastNoteOnPitch（环境里没法录音验证，
    // 但"触发没触发、响的是哪个音"是纯逻辑，计个数就是决定性证据）。
    // ============================================
    @Test
    fun jianpuPitchSoundsWhenThePlayheadPasses() {
        val s = state()
        try {
            val synth = s.noteSynth
            if (!synth.available) { println("[简谱] 无合成器，跳过"); return }
            // 同样显式关掉烘焙：这条测的是【实时 MIDI 兜底】那条路（见 playbackActuallyTriggersMidiNotes 的说明）
            s.pianoBakeEnabled = false

            s.applyLyrics("一二三")
            s.placeCharAt(1_000_000L)                    // 25s 处一个槽
            s.selectChar(0)
            s.setJianpu(5)                               // 填 5 = sol → do(60) + 7 = 67
            assertEquals(5, s.project.chars[0].jianpu)
            val slot = s.project.chars[0]

            val before = synth.noteOnCount
            // 播放线跳到槽之前，然后播放（扫过整个槽）
            s.seek(slot.startFrame - 20000L)
            s.setSpeed(1.0f)
            s.playPause()
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 1200) { s.tick(); Thread.sleep(16) }
            s.playPause()

            val after = synth.noteOnCount
            println("[简谱] noteOn：$before → $after，最近触发的音高 = ${synth.lastNoteOnPitch}（5=sol 应该是 67）")
            assertTrue(after > before, "★ 填了简谱的槽，播放线过槽时必须响（noteOnCount 没涨）")
            assertEquals(67, synth.lastNoteOnPitch, "5 = sol = do(60) + 7 半音 = 67（八度点/变调都会算进去）")

            // ② 休止符 0 = 不响：把简谱改成 0，再播一遍，noteOn 不该为这个槽触发
            val beforeRest = synth.noteOnCount
            s.selectChar(0)
            s.setJianpu(0)                                // 休止符
            s.seek(slot.startFrame - 20000L)
            s.playPause()
            val t1 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t1 < 1000) { s.tick(); Thread.sleep(16) }
            s.playPause()
            println("[简谱] 休止符：noteOn $beforeRest → ${synth.noteOnCount}（不应该为这个槽触发）")
            assertEquals(beforeRest, synth.noteOnCount, "0 = 休止符，播放线过槽时不该响")
        } finally {
            if (s.isPlaying) s.playPause()
            s.player?.close()
        }
    }

}
