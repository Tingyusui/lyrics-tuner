// ============================================
// 【AutoTuneTest.kt】自动打轴 / 自动填谱的测试
//
// 这些算法是"从音频反推谱面"，没法靠人眼看代码判断对不对 —— 所以测试全部用
// **人工合成的音频**（我知道真实的起音在哪、真实音高是什么），拿它当标准答案。
// 这也是这个功能唯一可信的验收方式。
// ============================================
package tuner

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import tuner.app.AutoTune
import tuner.app.TunerState
import tuner.audio.LoadedAudio
import tuner.audio.OnsetDetector
import tuner.audio.Onsets
import tuner.audio.Spectrogram
import tuner.audio.WaveformPeaks
import java.io.File
import javax.sound.sampled.AudioFormat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AutoTuneTest {

    private val SR = 40000

    // ---- 合成工具 ----
    /** 纯正弦（16bit 单声道） */
    private fun tone(freq: Double, seconds: Double, amp: Double = 0.6): ShortArray {
        val n = (seconds * SR).toInt()
        return ShortArray(n) { i -> (sin(2.0 * PI * freq * i / SR) * amp * 32767).toInt().toShort() }
    }

    /**
     * 有节奏的"哒哒哒"：在给定秒数处放 40ms 的正弦爆发（模拟字头），其余静音。
     * 这是起音检测的标准测试信号 —— 每个爆发的位置就是"标准答案"。
     */
    private fun pulses(
        atSeconds: List<Double>,
        totalSeconds: Double,
        freq: Double = 440.0,
        amp: Double = 0.8,
    ): ShortArray {
        val pcm = ShortArray((totalSeconds * SR).toInt())
        for (t in atSeconds) {
            val from = (t * SR).toInt()
            val len = (0.04 * SR).toInt()                       // 40ms
            for (i in from until minOf(from + len, pcm.size)) {
                pcm[i] = (sin(2.0 * PI * freq * (i - from) / SR) * amp * 32767).toInt().toShort()
            }
        }
        return pcm
    }

    /** 依次弹一个大调音阶（全全半全全全半）—— 调性检测的标准测试信号 */
    private fun scale(tonicPitch: Int, secondsPerNote: Double = 0.3): ShortArray {
        val steps = intArrayOf(0, 2, 4, 5, 7, 9, 11)
        val n = (secondsPerNote * SR).toInt()
        val pcm = ShortArray(n * steps.size)
        for ((i, s) in steps.withIndex()) {
            val freq = 440.0 * 2.0.pow((tonicPitch + s - 69) / 12.0)
            for (k in 0 until n) {
                pcm[i * n + k] = (sin(2.0 * PI * freq * k / SR) * 0.8 * 32767).toInt().toShort()
            }
        }
        return pcm
    }

    /** 同时弹几个音（和弦） */
    private fun chord(pitches: List<Int>, seconds: Double): ShortArray {
        val n = (seconds * SR).toInt()
        return ShortArray(n) { i ->
            var v = 0.0
            for (p in pitches) {
                val f = 440.0 * 2.0.pow((p - 69) / 12.0)
                v += sin(2.0 * PI * f * i / SR)
            }
            (v / pitches.size * 0.7 * 32767).toInt().toShort()
        }
    }

    /** 造一个"已装好合成音频"的状态（走 installAudio，谱图随后台线程算） */
    private fun synthState(pcm: ShortArray): TunerState {
        val format = AudioFormat(SR.toFloat(), 16, 1, true, false)
        val loaded = LoadedAudio(File("synth-test.wav"), format, pcm.size.toLong(), pcm)
        val s = TunerState()
        s.installAudio(loaded, WaveformPeaks.build(pcm, 1))
        return s
    }

    /** 等谱图算好（后台线程） */
    private fun awaitSpectrogram(s: TunerState): Spectrogram {
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline && s.spectrogram == null && s.spectrogramLoading) {
            Thread.sleep(20)
        }
        return assertNotNull(s.spectrogram, "合成音频应该能算出谱图")
    }

    // ============================================
    // 【一】起音检测：四个爆发点必须被找出来（这是需求 3 的地基）
    // ============================================
    @Test
    fun onsetDetectionFindsThePulses() {
        val truth = listOf(0.5, 1.0, 1.5, 2.0)
        val spec = assertNotNull(Spectrogram.build(pulses(truth, 3.0), 1, SR))
        val onsets = OnsetDetector.detect(spec, SR)
        val detectedMs = onsets.frames.map { it * 1000 / SR }
        println("[自动打轴] 真实起音(ms) = ${truth.map { (it * 1000).toInt() }}")
        println("[自动打轴] 检出起音(ms) = $detectedMs")

        assertTrue(onsets.size >= truth.size, "四个爆发至少要检出四个（实际 ${onsets.size}）")
        // 每个真实起音附近（±60ms）都要有一个检出点
        for (t in truth) {
            val target = (t * SR).toLong()
            val near = onsets.frames.minByOrNull { abs(it - target) }!!
            val errMs = abs(near - target) * 1000 / SR
            assertTrue(errMs <= 60, "真实起音 ${(t * 1000).toInt()}ms 附近的检出误差应 ≤60ms（实际 ${errMs}ms）")
        }
    }

    // ============================================
    // 【二】把起音分配给字：时间上等距、吸附到最近的起音、区间不重叠、最后一个用默认长度
    // （2026-09-24 修订：老算法"按强度取前 N 个"会把字帧全铺到副歌 —— 用户报障
    //  "第一个字帧生成到了一分钟后"。新算法保证第一个字帧落在真正开唱处。）
    // ============================================
    @Test
    fun distributePicksStrongestAndKeepsOrder() {
        // 弱起音挤在开头（50k~300k）+ 强起音均匀铺在后面（400k~2000k）：要 5 个槽
        val strongFrames = longArrayOf(400_000, 800_000, 1_200_000, 1_600_000, 2_000_000)
        val weakFrames = longArrayOf(50_000, 100_000, 150_000, 200_000, 250_000, 300_000)
        val frames = weakFrames + strongFrames
        val strengths = FloatArray(frames.size) { if (it < weakFrames.size) 0.2f else 0.9f }
        val onsets = Onsets(frames, strengths)

        val ranges = AutoTune.distribute(onsets, slots = 5, totalFrames = 4_000_000L, defaultLenFrames = 12_000L)
        println("[自动打轴] 分配结果 = " + ranges.map { "${it.first}~${it.last}" })
        assertEquals(5, ranges.size, "5 个槽 → 5 段")
        // 整段 [50k, 2000k] 上的 5 个等距目标时刻 = 50k/537.5k/1025k/1512.5k/2000k，
        // 各自吸附到最近的起音 → 50k（就是第一个）/400k/1200k/1600k/2000k。
        // 注意首尾正好压在真实起音上：第一个字帧不会往后漂（用户最在意的就是这一条）。
        assertEquals(
            listOf(50_000L, 400_000L, 1_200_000L, 1_600_000L, 2_000_000L),
            ranges.map { it.first },
            "等距目标 + 吸附最近起音",
        )
        // 不重叠、升序、前 4 段接到下一段起点
        for (i in 0 until ranges.size - 1) {
            // 区间是半开的 [first, last]（LongRange 以 until 生成，last = 终点-1）
            assertEquals(ranges[i + 1].first, ranges[i].last + 1, "第 $i 段应紧接下一段开始")
        }
        assertEquals(strongFrames.last() + 12_000L, ranges.last().last + 1, "最后一段用默认长度")
    }

    // ============================================
    // 【二·五】强起音全堆在副歌时，铺稿也要覆盖主歌 —— 第一个字帧不能落到一分钟后
    // （用户报障："第一个字帧生成到了一分钟后！我点的是 20 秒！"）
    // ============================================
    @Test
    fun distributeSpreadsAcrossVerseAndChorus() {
        // 主歌起音较弱（22s/24s，2 个），副歌起音很强（26s~30s，5 个），要 5 个槽。
        // 旧算法按强度取前 5 → 全选 5 个强起音（26s 起），第一个字帧 = 26s（主歌被跳过）。
        // 新算法按时间分 5 格、格内取最强 → 主歌格子选主歌起音，第一个字帧 = 22s。
        val verse = longArrayOf(22_000L, 24_000L)
        val chorus = longArrayOf(26_000L, 27_000L, 28_000L, 29_000L, 30_000L)
        val onsets = Onsets(
            verse + chorus,
            FloatArray(7) { if (it < 2) 0.2f else 0.95f },
        )
        val ranges = AutoTune.distribute(onsets, slots = 5, totalFrames = 200_000L, defaultLenFrames = 5_000L)
        println("[自动打轴] 均匀铺稿结果 = " + ranges.map { "${it.first}" })
        assertEquals(5, ranges.size, "5 个槽 → 5 段")
        assertEquals(22_000L, ranges.first().first, "★ 第一个字帧必须在主歌开头（不能全铺到副歌去）")
        assertTrue(ranges.map { it.first }.any { it >= 26_000L }, "副歌也要有字帧（均匀覆盖，不是只铺主歌）")
    }

    // ============================================
    // 【三】绝对音高 → 简谱（按调性反推，与 jianpuToMidiPitch 互逆）
    // ============================================
    @Test
    fun midiToJianpuMatchesMusicTheory() {
        // C 调：60=C4=1、67=G4=5、72=C5=高音1、48=C3=低音1、71=B4=7
        assertEquals(1 to 0, AutoTune.midiToJianpu(60, 0), "C 调 60 是 1")
        assertEquals(5 to 0, AutoTune.midiToJianpu(67, 0), "C 调 67 是 5")
        assertEquals(1 to 1, AutoTune.midiToJianpu(72, 0), "C 调 72 是高音 1")
        assertEquals(1 to -1, AutoTune.midiToJianpu(48, 0), "C 调 48 是低音 1")
        assertEquals(7 to 0, AutoTune.midiToJianpu(71, 0), "C 调 71 是 7（不能被判成下一个八度的 1）")
        // A 调（key=9）：69=A4=1
        assertEquals(1 to 0, AutoTune.midiToJianpu(69, 9), "A 调 69 是 1")
        // 与正运算互逆：任何调内音换算过去再换回来必须一致
        for (key in listOf(0, 2, 5, 9, 11)) {
            for (degree in 1..7) {
                for (octave in -1..1) {
                    val pitch = tuner.model.jianpuToMidiPitch(degree, octave, key)!!
                    assertEquals(degree to octave, AutoTune.midiToJianpu(pitch, key), "key=$key 音级=$degree 八度=$octave 应互逆")
                }
            }
        }
    }

    // ============================================
    // 【四】从谱图提取音高段：一个区间里"前半 440Hz、后半 660Hz" → 应该识别出 2 段
    // 这正是"一字多音"的判据（需求 4 的核心）
    // ============================================
    @Test
    fun dominantPitchSegmentsSplitSlurs() {
        // 1 秒：前 0.5 秒 A4(440Hz)，后 0.5 秒 E5(659Hz)
        val pcm = ShortArray(SR)
        for (i in 0 until SR) {
            val f = if (i < SR / 2) 440.0 else 659.0
            pcm[i] = (sin(2.0 * PI * f * i / SR) * 0.6 * 32767).toInt().toShort()
        }
        val spec = assertNotNull(Spectrogram.build(pcm, 1, SR))
        val segs = AutoTune.dominantPitchSegments(spec, 0L, SR.toLong(), SR)
        println("[自动填谱] 音高段 = " + segs.map { "pitch=${it.pitch} ${it.startFrame}~${it.endFrame}" })
        assertTrue(segs.size >= 2, "应该识别出两段（实际 ${segs.size}）")
        assertEquals(69, segs.first().pitch, "前半段是 A4 = MIDI 69")
        assertEquals(76, segs.last().pitch, "后半段是 E5 = MIDI 76")

        // 纯静音区间 → 提取不到音高（返回空）
        val silence = AutoTune.dominantPitchSegments(spec, 0L, SR.toLong(), SR, minEnergy = 1.01f)
        assertTrue(silence.isEmpty(), "把能量门限提到比峰值还高，就不该提取到音高")
    }

    // ============================================
    // 【五】状态层：自动捕捉字头能铺出字帧（需求 3 端到端）
    // ============================================
    @Test
    fun autoCaptureBuildsFrames() {
        val s = synthState(pulses(listOf(0.5, 1.0, 1.5, 2.0), 3.0))
        awaitSpectrogram(s)
        s.applyLyrics("四万秋啊")          // 4 个字
        assertEquals(0, s.project.frameCount, "构造条件：先不打轴")

        s.autoCaptureCharStarts()
        println("[自动打轴] 状态栏 = ${s.statusMessage}")
        println("[自动打轴] 字帧 = " + s.project.chars.map { "${it.startFrame}~${it.endFrame}" })

        assertEquals(4, s.project.frameCount, "4 个字应该铺出 4 个槽")
        assertEquals(null, tuner.model.orderViolation(s.project.chars), "铺完必须满足顺序不变式")
        // 每个字的起点都应该落在某个真实起音附近（±80ms）
        val truth = listOf(0.5, 1.0, 1.5, 2.0).map { (it * SR).toLong() }
        for ((i, ch) in s.project.chars.withIndex()) {
            val nearestErr = truth.minOf { abs(it - ch.startFrame) }
            assertTrue(nearestErr <= SR * 0.08, "第 $i 个字的起点应贴近某个真实起音（误差 ${nearestErr * 1000 / SR}ms）")
        }
        s.player?.close()
    }

    // ============================================
    // 【六】状态层：已经有字帧时，自动捕捉 = 吸附对齐（把偏了的拉回起音上）
    // ============================================
    @Test
    fun autoCaptureSnapsExistingFrames() {
        val s = synthState(pulses(listOf(1.0), 2.0))
        awaitSpectrogram(s)
        s.applyLyrics("一")
        val truth = 40_000L                        // 脉冲在 1.0 秒 = 40000 帧
        s.placeCharAt(truth + 4_800L)              // 故意点偏 +120ms（4800 帧）
        val before = s.project.chars[0].startFrame

        s.autoCaptureCharStarts()
        val after = s.project.chars[0].startFrame
        println("[自动打轴] 吸附：$before → $after（状态栏：${s.statusMessage}）")
        assertTrue(
            abs(after - truth) < abs(before - truth),
            "吸附之后应该更接近真实起音（原本偏差 ${(before - truth) * 1000 / SR}ms，现在 ${(after - truth) * 1000 / SR}ms）",
        )
        s.player?.close()
    }

    // ============================================
    // 【七】状态层：自动填谱（需求 4 端到端）—— C 调下 440Hz 应该填成 6（la）
    // ============================================
    @Test
    fun autoFillPitchWritesJianpu() {
        val s = synthState(tone(440.0, 1.0))
        awaitSpectrogram(s)
        s.applyLyrics("啊")
        s.placeCharAt(4_000L)                     // 0.1 秒 = 4000 帧
        s.resizeChar(0, "end", 36_000L)           // 拉长到 0.9 秒，覆盖整段 A4

        s.autoFillPitchFromSpectrogram()
        println("[自动填谱] 状态栏 = ${s.statusMessage}")
        println("[自动填谱] 字帧 = " + s.project.chars.map { "简谱=${it.jianpu} 八度点=${it.jianpuOctave}" })
        assertEquals("啊", s.project.lyricTextAt(0))
        assertEquals(6, s.project.chars[0].jianpu, "C 调下 440Hz(A4) 是第 6 级 la")
        assertEquals(0, s.project.chars[0].jianpuOctave, "A4 在不带点的中音区")
        s.player?.close()
    }

    // ============================================
    // 【八】状态层：一字多音 → 拆成多字帧 + 自动给歌词补 '-'
    // ============================================
    @Test
    fun autoFillSplitsSlurAndAddsHyphen() {
        // 1 秒：前 0.5 秒 440Hz、后 0.5 秒 659Hz（一个字唱两个音）
        val pcm = ShortArray(SR)
        for (i in 0 until SR) {
            val f = if (i < SR / 2) 440.0 else 659.0
            pcm[i] = (sin(2.0 * PI * f * i / SR) * 0.6 * 32767).toInt().toShort()
        }
        val s = synthState(pcm)
        awaitSpectrogram(s)
        s.applyLyrics("啊")                        // 一个字，没有连字符
        s.placeCharAt(0L)
        s.resizeChar(0, "end", 1_000_000L)

        s.autoFillPitchFromSpectrogram()
        println("[自动填谱] 状态栏 = ${s.statusMessage}")
        println("[自动填谱] 歌词文本 = ${s.lyricsText.replace("\\n", "\\\\n")}")
        println("[自动填谱] 槽 = " + s.project.chars.map { "简谱=${it.jianpu}" })

        assertEquals(2, s.project.frameCount, "一个字唱两个音 → 应拆成 2 个槽")
        assertEquals("啊-", s.lyricsText, "★ 歌词里没有 '-' 也要自动补上（一字多音的占位）")
        assertEquals(1, s.project.lyricCount, "仍然只有 1 个字")
        assertEquals(2, s.project.totalNoteSlots, "这个字占 2 个音符槽")
        assertEquals(6, s.project.chars[0].jianpu, "第一个音 A4 = 6")
        assertEquals(3, s.project.chars[1].jianpu, "第二个音 E5 = 3（mi）")
        // 两个字帧都显示同一个字（槽→字映射）
        assertEquals("啊", s.project.lyricTextAt(0))
        assertEquals("啊", s.project.lyricTextAt(1))
        assertEquals(null, tuner.model.orderViolation(s.project.chars), "拆完仍要满足顺序不变式")
        s.player?.close()
    }
    // ============================================
    // 【九】自动测调性：C/G/F/D 四个大调音阶都要测对（需求："加一个自动分析调性的功能"）
    // ============================================
    @Test
    fun keyDetectionFindsMajorKeys() {
        for ((tonic, expected) in listOf(60 to 0, 67 to 7, 65 to 5, 62 to 2)) {
            val spec = assertNotNull(Spectrogram.build(scale(tonic), 1, SR))
            val guess = assertNotNull(AutoTune.detectKey(spec), "音阶应该能测出调性")
            println(
                "[测调性] 主音 MIDI $tonic → ${tuner.model.keyName(guess.key)}" +
                    "${if (guess.isMinor) "小调" else "大调"}（置信度 ${(guess.confidence * 100).toInt()}%）"
            )
            assertEquals(expected, guess.key, "主音 $tonic 的大调音阶应测出 key=$expected")
        }
    }

    // ============================================
    // 【十】只弹一个三和弦时，结果至少要"合理"（C-E-G 可以是 C 大调/G 大调/A 小调）
    // ============================================
    @Test
    fun keyDetectionIsSaneForTriads() {
        val spec = assertNotNull(Spectrogram.build(chord(listOf(60, 64, 67), 1.5), 1, SR))
        val guess = assertNotNull(AutoTune.detectKey(spec))
        println("[测调性] C-E-G 和弦 → ${tuner.model.keyName(guess.key)}（置信度 ${(guess.confidence * 100).toInt()}%）")
        assertTrue(
            guess.key in setOf(0, 7, 9),
            "C-E-G 只可能是 C 大调 / G 大调 / A 小调之一（实际 key=${guess.key}）",
        )
    }

    // ============================================
    // 【十一】状态层：测调性会把工程调性改掉，并给出可读的说明（G 大调音阶 → G 调）
    // ============================================
    @Test
    fun autoDetectKeySetsProjectKey() {
        val s = synthState(scale(67))            // G 大调音阶
        awaitSpectrogram(s)
        assertEquals(0, s.project.key, "构造条件：初始是 C 调")
        s.autoDetectKey()
        println("[测调性] 状态栏 = ${s.statusMessage}")
        assertEquals(7, s.project.key, "应该把工程调性设成 G 调（7）")
        assertTrue(s.statusMessage.contains("G"), "状态栏要写明测出的调性：${s.statusMessage}")
        s.player?.close()
    }

    // ============================================
    // 【十二】80% 阈值下的自动填谱：C 调 440Hz 仍要填成 6（la）
    // （用户要求"按照 80% 的阈值去做捕捉字头和自动填谱"，这里守的就是那个门限）
    // ============================================
    @Test
    fun autoFillWorksAtEightyPercentThreshold() {
        val s = synthState(tone(440.0, 1.0))
        awaitSpectrogram(s)
        assertEquals(Spectrogram.DEFAULT_DISPLAY_THRESHOLD, s.spectrogramThreshold, "默认阈值应是 80%")
        s.applyLyrics("啊")
        s.placeCharAt(4_000L)
        s.resizeChar(0, "end", 36_000L)
        s.autoFillPitchFromSpectrogram()
        println("[测调性] 80% 阈值下自动填谱：${s.statusMessage}")
        assertEquals(6, s.project.chars[0].jianpu, "80% 阈值下 440Hz 仍应填成 6（la）")
        s.player?.close()
    }

    // ============================================
    // 【十三】有前奏的歌：自动铺稿必须跳过前奏（用户实测"第一句在 22.24 秒才开始"）
    // 这里合成"1 秒静音 + 4 个脉冲"，模拟前奏里一点都不响的情况。
    // ============================================
    @Test
    fun autoCaptureSkipsIntro() {
        val s = synthState(pulses(listOf(1.0, 1.5, 2.0, 2.5), 3.0))
        awaitSpectrogram(s)
        s.applyLyrics("四个字啊")
        s.autoCaptureCharStarts()
        println("[自动打轴] 前奏场景：${s.statusMessage}")
        println("[自动打轴] 字帧 = " + s.project.chars.map { it.startFrame })

        assertEquals(4, s.project.frameCount, "4 个字应该铺 4 个槽")
        val firstStart = s.project.chars[0].startFrame
        assertTrue(
            abs(firstStart - 40_000L) < 6_000L,
            "第一个字应落在 1.0 秒附近（前奏不该被当成字头），实际 ${firstStart} 帧",
        )
        assertTrue(s.statusMessage.contains("第一个字"), "状态栏要报出第一个字的位置：${s.statusMessage}")
        s.player?.close()
    }

    // ============================================
    // 【十四】人声比伴奏轻时：80% 门限检不出，必须自动降门限（不能只铺 1 个字帧）
    //
    // 合成"开头一个很响的持续音（相当于全曲最响的伴奏）+ 后面三个很轻的脉冲（人声）"：
    // 归一化后重音 ≈ 1.0、轻脉冲 ≈ 0.25 —— 只用 80% 门限的话后面三个根本不算"响亮格"。
    // ============================================
    @Test
    fun autoCaptureLowersThresholdWhenVoicesAreQuieterThanPeaks() {
        val pcm = ShortArray((3.0 * SR).toInt())
        // 开头 0.6 秒的持续强音（全曲峰值）
        for (i in 0 until (0.6 * SR).toInt()) {
            pcm[i] = (sin(2.0 * PI * 220.0 * i / SR) * 1.0 * 32767).toInt().toShort()
        }
        // 后面三个很轻的"人声"脉冲
        for ((k, at) in listOf(1.2, 1.7, 2.2).withIndex()) {
            val from = (at * SR).toInt()
            val len = (0.05 * SR).toInt()
            for (i in from until minOf(from + len, pcm.size)) {
                pcm[i] = (sin(2.0 * PI * 440.0 * (i - from) / SR) * 0.25 * 32767).toInt().toShort()
            }
        }
        val s = synthState(pcm)
        awaitSpectrogram(s)
        s.applyLyrics("三个字")            // 3 个字 → 需要 3 个槽
        s.autoCaptureCharStarts()
        println("[自动打轴] 弱人声场景：${s.statusMessage}")
        assertEquals(3, s.project.frameCount, "★ 不能因为人声比伴奏轻就只铺 1 个（应自动降门限）")
        s.player?.close()
    }

    // ============================================
    // 【十五】★ 绝不静默毁掉已有的轴：起音不够铺满时，不许清掉用户已经打好的字帧
    // （用户报障："现在全局就一个字帧，你搞笑呢" —— 旧实现会把原有的轴清掉只剩检出的那几个）
    // ============================================
    @Test
    fun autoCaptureNeverWipesExistingFrames() {
        val s = synthState(pulses(listOf(0.5), 3.0))       // 整首歌只有一个起音（3 秒音频，够放 5 个字帧）
        awaitSpectrogram(s)
        s.applyLyrics("八个字啊啊啊啊啊")                    // 8 个字 → 需要 8 个槽
        // 间隔 20000 帧 = 500ms，比默认字帧长度（300ms = 12000 帧）大，保证 5 个都建得进去
        repeat(5) { i -> s.placeCharAt(10_000L + i * 20_000L) }
        val before = s.project.chars.size
        val timesBefore = s.project.chars.map { it.startFrame }
        assertEquals(5, before, "构造条件：已有 5 个字帧")

        s.autoCaptureCharStarts()
        println("[自动打轴] 保护场景：${s.statusMessage}")
        assertEquals(before, s.project.chars.size, "★ 起音不够时不许清掉已有的轴")
        assertEquals(timesBefore, s.project.chars.map { it.startFrame }, "已有字帧的时间也不许动")
        assertTrue(s.statusMessage.contains("取消"), "状态栏要说明已取消：${s.statusMessage}")
        s.player?.close()
    }

    // ============================================
    // 【十七】副歌比主歌响的歌：捕捉字头铺稿，第一个字帧必须落在主歌开头（约 22 秒）
    // （用户报障："第一个字帧生成到了一分钟后！我点的是 20 秒！" ——
    //   根因：旧算法按强度挑最强的起音，全挑到最响的副歌去了）
    // ============================================
    @Test
    fun autoCaptureFirstFrameLandsOnVerseStart() {
        // 合成 100 秒音频：22s 处 4 个弱主歌起音（幅度 0.25），80s 处 4 个强副歌起音（幅度 1.0）
        val pcm = ShortArray((100.0 * SR).toInt())
        fun putPulse(atSec: Double, amp: Double) {
            val from = (atSec * SR).toInt()
            val len = (0.05 * SR).toInt()
            for (i in from until minOf(from + len, pcm.size)) {
                pcm[i] = (sin(2.0 * PI * 440.0 * (i - from) / SR) * amp * 32767).toInt().toShort()
            }
        }
        for (at in listOf(22.0, 22.6, 23.2, 23.8)) putPulse(at, 0.25)   // 主歌：弱
        for (at in listOf(80.0, 80.6, 81.2, 81.8)) putPulse(at, 1.0)    // 副歌：强
        val s = synthState(pcm)
        awaitSpectrogram(s)
        s.applyLyrics("五六七八")          // 4 个字 → 4 个槽
        s.autoCaptureCharStarts()
        println("[自动打轴] 主副歌强弱场景：${s.statusMessage}")
        println("[自动打轴] 字帧起点 = " + s.project.chars.map { it.startFrame })

        assertEquals(4, s.project.frameCount, "4 个字应铺 4 个槽")
        val first = s.project.chars[0].startFrame
        assertTrue(
            abs(first - (22.0 * SR).toLong()) < 2 * SR,
            "★ 第一个字帧必须在主歌开头 22 秒附近（实际 ${first * 1000 / SR}ms）",
        )
        s.player?.close()
    }

    // ============================================
    // 【十八】★ 整首歌都要铺到：中间有间奏时，后半段的字帧一个都不能少
    // （用户报障："起音是对了，但是整首歌你只覆盖了前半段，后半段都没有" ——
    //   实测他的歌 80% 阈值下起音是"22.3~100.6s(311 个) · 113.9~172.8s(257 个)"两段，
    //   老版"取最长且最早的一段"把 113.9 秒之后的 257 个起音**全丢了**）
    // ============================================
    @Test
    fun autoCaptureCoversWholeSongAcrossInterlude() {
        // 前奏 3 个零星起音（0.5/1.0/1.5s）+ 第一段主歌 20 个（22~24s）
        // + 13 秒间奏 + 副歌 20 个（110~112s），合成 120 秒音频
        val intro = listOf(0.5, 1.0, 1.5)
        val verse = (0 until 20).map { 22.0 + it * 0.1 }
        val chorus = (0 until 20).map { 110.0 + it * 0.1 }
        val s = synthState(pulses(intro + verse + chorus, 120.0))
        awaitSpectrogram(s)
        s.applyLyrics("一二三四五六七八九十")       // 10 个字 → 10 个槽（起音比槽多得多）
        s.autoCaptureCharStarts()
        println("[自动打轴] 间奏场景：${s.statusMessage}")
        println("[自动打轴] 字帧起点 = " + s.project.chars.map { it.startFrame * 1000 / SR })

        assertEquals(10, s.project.frameCount, "10 个字应铺 10 个槽")
        val first = s.project.chars.first().startFrame * 1.0 / SR
        val last = s.project.chars.last().startFrame * 1.0 / SR
        assertTrue(abs(first - 22.0) < 1.5, "第一个字帧应在第一段主歌开头（实际 ${"%.2f".format(first)}s）")
        assertTrue(last > 100.0, "★ 最后一个字帧必须落在后半段（实际 ${"%.2f".format(last)}s）")
        // 前后两段都要有字帧：名额按两段的起音数比例分配（各 20 个 → 各 5 个）
        val inChorus = s.project.chars.count { it.startFrame * 1.0 / SR > 100.0 }
        assertEquals(5, inChorus, "★ 副歌段（100s 之后）必须有字帧，实际 $inChorus 个")
        s.player?.close()
    }

    // ============================================
    // 【十九】音符结尾自动刷新：非最后一个 = 下一个音符的起点；mel 主频提前断了的提前结束
    // （用户 2026-09-25 需求："音符结尾控制也做成自动刷新的"）
    // ============================================
    @Test
    fun snapNoteEndsJoinsNeighbourOrCutsAtMelBreak() {
        // 合成 3 秒：0~1 秒 440Hz（音 A），1.4~2.0 秒 660Hz（音 B）——
        // 第二个字帧（1.0~1.4s 区间）的旋律在 1.0 秒就断了（1.0~1.4 静音）→ 应提前结束
        val pcm = ShortArray(3 * SR)
        for (i in 0 until SR) pcm[i] = (sin(2.0 * PI * 440.0 * i / SR) * 0.8 * 32767).toInt().toShort()
        for (i in (1.4 * SR).toInt() until (2.0 * SR).toInt()) {
            pcm[i] = (sin(2.0 * PI * 660.0 * (i - (1.4 * SR).toInt()) / SR) * 0.8 * 32767).toInt().toShort()
        }
        val s = synthState(pcm)
        val spec = awaitSpectrogram(s)
        val colPitch = AutoTune.dominantPitchPerColumn(spec, 0.2f)
        // 两个字帧：[0.2s, 1.2s]、[1.2s, 2.2s]
        val starts = longArrayOf((0.2 * SR).toLong(), (1.2 * SR).toLong())
        val ends = longArrayOf((1.2 * SR).toLong(), (2.2 * SR).toLong())
        val newEnds = AutoTune.snapNoteEnds(
            starts, ends, colPitch, spec,
            minHoldFrames = (0.12 * SR).toLong(),
            minSilenceFrames = (0.08 * SR).toLong(),
        )
        // ① 第一个字帧：mel 主频在 1.0 秒断掉（0.2~1.0 有声、1.0~1.2 静 200ms ≥ 80ms）
        //    → 提前结束在 1.0 秒附近（而不是默认的 1.2 秒）
        val cut = newEnds[0] * 1.0 / SR
        println("[结尾吸附] 第一帧结尾 = ${"%.2f".format(cut)}s（mel 主频在 1.0s 断）")
        assertTrue(abs(cut - 1.0) < 0.1, "★ 主频断了的音要提前结束（实际 ${"%.2f".format(cut)}s）")
        // ②【"默认 = 下一个音符的起点"的验证】加第三个字帧（2.5s 开口）：
        //    第二帧 [1.2, 2.2] 的主频 1.4~2.0 有声、2.0~2.2 静 200ms ≥ 80ms → 提前结束在 2.0s；
        //    再看第一帧（下一帧 1.2s 开口）：它的主频断点 1.0s 也早于 1.2s → 提前结束 1.0s。
        val starts3 = longArrayOf((0.2 * SR).toLong(), (1.2 * SR).toLong(), (2.5 * SR).toLong())
        val ends3 = longArrayOf((1.2 * SR).toLong(), (2.2 * SR).toLong(), (3.0 * SR).toLong())
        val newEnds3 = AutoTune.snapNoteEnds(
            starts3, ends3, colPitch, spec,
            minHoldFrames = (0.12 * SR).toLong(),
            minSilenceFrames = (0.08 * SR).toLong(),
        )
        // ①·五【非最后一个的"默认 = 下一帧起点"怎么验证】第三个字帧（2.5s 开口）加入后：
        //    第二帧 [1.2, 2.2] 的主频 1.4~2.0 有声、2.0~2.5 静 0.5s ≥ 80ms → 提前结束在 2.0s；
        //    造一个"主频一直响到下一帧开口"的帧来验证默认规则 —— 把第二帧区间改成
        //    [2.0, 2.8]（主频 2.0~2.8 里有 660Hz？没有 —— 2.0 之后全静）。
        //    换个信号：直接用"静音不足"的帧验证 —— 第二帧 [1.3, 1.6]：
        //    主频 1.4~1.6 有声，断点 1.6s 距下一帧起点 1.6s = 0 < 80ms → 不算提前结束，
        //    保持默认（= 下一帧起点 1.6s）。
        val starts4 = longArrayOf((1.3 * SR).toLong(), (1.6 * SR).toLong())
        val ends4 = longArrayOf((1.6 * SR).toLong(), (2.0 * SR).toLong())
        val newEnds4 = AutoTune.snapNoteEnds(
            starts4, ends4, colPitch, spec,
            minHoldFrames = (0.12 * SR).toLong(),
            minSilenceFrames = (0.08 * SR).toLong(),
        )
        assertEquals((1.6 * SR).toLong(), newEnds4[0], "★ 主频没有提前断（静默不足 80ms）→ 结尾 = 下一个音符的起点")
        // 第二个音：mel 主频 1.4~2.0 有声，2.0~2.5 静 0.5s ≥ 80ms → 提前结束在 2.0s
        val cut2 = newEnds3[1] * 1.0 / SR
        assertTrue(abs(cut2 - 2.0) < 0.1, "★ 第二个音的 mel 主频在 2.0s 断 → 提前结束（实际 ${"%.2f".format(cut2)}s）")
        // ③ ★【最后一个字帧的结尾绝不能被改】用户原话："如果这个音符**不是最后一个**"——
        //   最后一个没有"下一个音符"，要保持它自己的结尾（可能被手动拉长过）。
        //   老 bug：最后一个会被改成 start+300ms（手动拉长的尾字帧被悄悄截短）。
        val startsLast = longArrayOf((0.2 * SR).toLong(), (1.0 * SR).toLong())
        val endsLast = longArrayOf((0.6 * SR).toLong(), (2.0 * SR).toLong())   // 最后一个手动拉长到 1 秒
        val newEndsLast = AutoTune.snapNoteEnds(
            startsLast, endsLast, colPitch, spec,
            minHoldFrames = (0.12 * SR).toLong(),
            minSilenceFrames = (0.08 * SR).toLong(),
        )
        assertEquals(endsLast[1], newEndsLast[1], "★ 最后一个字帧的结尾绝不能被自动改掉（老 bug 会改成 start+300ms）")
        s.player?.close()
    }

    // ============================================
    // 【二十】八度连续性检测：一个音比前后邻居同时高/低超过一个八度 → 疑似八度错
    // （用户 2026-09-25 需求："加个连续性检测"）
    // ============================================
    @Test
    fun octaveJumpsAreDetectedBetweenNeighbours() {
        // 旋律 60 → 62 → 64（连续上行）→ 中间一个 84（比两边都高 20+ 半音 = 疑似）→ 65
        val pitches = listOf<Float?>(60f, 62f, 84f, 65f)
        val jumps = AutoTune.detectOctaveJumps(pitches)
        assertEquals(listOf(2), jumps, "★ 第 3 个音（84）比前后都高超过一个八度 → 应检出")
        // 正常旋律（含五度、八度单侧跳）不该误报
        val normal = listOf<Float?>(60f, 67f, 72f, 71f)   // 60→67 五度、67→72 四度（单侧大跳正常）
        assertEquals(emptyList(), AutoTune.detectOctaveJumps(normal), "单侧大跳（旋律正常）不该报")
        // 没音高的槽不参与
        val withNulls = listOf<Float?>(null, 60f, 84f, 65f, null)
        assertEquals(listOf(2), AutoTune.detectOctaveJumps(withNulls), "null 槽跳过，其余照常")
    }

    // ============================================
    // 【二十一】逐句铺稿：LRC 行时间参考 → 每句铺在该句的行时间里（用户 2026-09-25 需求）
    // ============================================
    @Test
    fun distributeByLinesLaysPerLrcLine() {
        // 三句：16.6s / 20.9s / 25.0s 开唱；第一句 2 个槽、第二句 3 个、第三句 1 个
        val lineStarts = listOf((16.6 * SR).toLong(), (20.9 * SR).toLong(), (25.0 * SR).toLong())
        val slotsPerLine = listOf(2, 3, 1)
        // 起音就放在每句的槽位附近（16.6/17.6、20.9/21.6/22.3、25.0）→ 应吸附过去
        val onsets = Onsets(
            listOf(16.6, 17.6, 20.9, 21.6, 22.3, 25.0).map { (it * SR).toLong() }.toLongArray(),
            FloatArray(6) { 0.8f },
        )
        val ranges = AutoTune.distributeByLines(
            lineStarts, slotsPerLine, onsets, totalFrames = 40 * SR.toLong(),
            defaultLineFrames = 4 * SR.toLong(),
        )
        println("[逐句铺稿] " + ranges.map { "${"%.2f".format(it.first * 1.0 / SR)}~${"%.2f".format(it.last * 1.0 / SR)}" })
        assertEquals(6, ranges.size, "2 + 3 + 1 = 6 个槽")
        // 每句的第一槽吸附到该句起点附近的起音
        assertEquals((16.6 * SR).toLong(), ranges[0].first, "第一句第一槽应吸附到 16.6s 的起音")
        assertEquals((20.9 * SR).toLong(), ranges[2].first, "第二句第一槽应吸附到 20.9s 的起音")
        assertEquals((25.0 * SR).toLong(), ranges[5].first, "第三句应吸附到 25.0s 的起音")
        // 不重叠、升序
        for (i in 0 until ranges.size - 1) {
            assertTrue(ranges[i].last <= ranges[i + 1].first, "第 $i 段不许和下一段重叠")
        }
        // 没有起音 → 纯等距（每句区间均分）
        val even = AutoTune.distributeByLines(
            lineStarts, slotsPerLine, null, totalFrames = 40 * SR.toLong(),
            defaultLineFrames = 4 * SR.toLong(),
        )
        assertEquals(6, even.size, "没有起音也能按行时间等距铺满")
        assertEquals((16.6 * SR).toLong(), even[0].first, "无起音时第一槽 = 行起点")
    }

    // ============================================
    // 【二十二】LRC 逐句铺稿端到端：导入 LRC（行时间）→ 捕捉字头 → 字帧铺在每句的行时间里
    // （用户 2026-09-25 需求："到时候解析的是 lrc 文件，这样就有大致句子时间参考了……
    //   这样就是逐句解析了"）
    // ============================================
    @Test
    fun autoCaptureLaysPerLrcLineEndToEnd() {
        // 合成 30 秒音频：16.6s 与 20.9s 两句，每句两个脉冲（人声）
        val s = synthState(pulses(listOf(16.6, 17.6, 20.9, 21.9), 30.0))
        awaitSpectrogram(s)
        val lrc = """
            [00:16.60]第一句歌词啊
            [00:20.90]第二句歌词啊
        """.trimIndent()
        val imported = tuner.lyrics.LyricsImport.parseBytes("test.lrc", lrc.toByteArray(Charsets.UTF_8))
        s.applyImportedLyrics(imported)
        assertEquals(2, s.lyricLineStarts.size, "导入 LRC 后应有 2 行行时间参考")

        s.autoCaptureCharStarts()
        println("[逐句铺稿·端到端] ${s.statusMessage}")
        println("[逐句铺稿·端到端] 字帧起点 = " + s.project.chars.map { "%.2f".format(it.startFrame * 1.0 / SR) })

        // 每句 6 个字 → 每句 6 个槽 → 共 12 个字帧
        assertEquals(12, s.project.frameCount, "2 句 × 6 字 = 12 个字帧")
        val first = s.project.chars[0].startFrame * 1.0 / SR
        val secondLine = s.project.chars[6].startFrame * 1.0 / SR
        assertTrue(abs(first - 16.6) < 0.15, "★ 第一句的第一个字帧应落在 16.6s 附近（实际 ${"%.2f".format(first)}s）")
        assertTrue(abs(secondLine - 20.9) < 0.15, "★ 第二句的第一个字帧应落在 20.9s 附近（实际 ${"%.2f".format(secondLine)}s）")
        assertTrue(s.statusMessage.contains("逐句"), "状态栏要说明是按 LRC 行时间逐句铺的：${s.statusMessage}")
        s.player?.close()
    }

    // ============================================
    // 【十六】找"真正开唱"的位置：前奏的零散起音要被跳过，但【第一段主歌绝不能被跳过】
    // （用户报障："第一段主副歌完全没有字帧 / 第一个字帧生成到了一分钟后" ——
    //   旧的"从前往后找连续点"和"取最长段"都会把第一段主歌整段丢掉）
    // ============================================
    @Test
    fun vocalStartSkipsIntroButKeepsFirstVerse() {
        val sr = SR
        // 前奏：0.3 / 1.2 / 2.4 秒三个零散起音（彼此间隔小，但整段只有 3 个）
        // 第一段主歌：22.0 秒起，每 0.6 秒一个字（8 个，连续）
        val intro = listOf(0.3, 1.2, 2.4)
        val verse = (0 until 8).map { 22.0 + it * 0.6 }
        val all = intro + verse
        val onsets = Onsets(
            all.map { (it * sr).toLong() }.toLongArray(),
            FloatArray(all.size) { 0.8f },
        )
        val trimmed = AutoTune.trimToVocalStart(onsets, sr)
        println("[自动打轴] 起点裁剪：${onsets.size} → ${trimmed.size} 个，起点 ${trimmed.frames.first()} 帧 = ${trimmed.frames.first() / sr} 秒")
        assertEquals(verse.size, trimmed.size, "★ 前奏的 3 个零散起音要被跳过（主歌段起音数最多）")
        assertTrue(
            abs(trimmed.frames.first() - (22.0 * sr).toLong()) < sr / 2,
            "起点应落在第一段主歌的第一句（22 秒）附近，实际 ${trimmed.frames.first() / sr} 秒",
        )

        // 慢歌场景：25 秒起每 3 秒一个字（间隔 < 4 秒阈值）→ 仍算连续的一段，不该被切掉
        val slow = (0 until 6).map { 25.0 + it * 3.0 }
        val slowOnsets = Onsets(slow.map { (it * sr).toLong() }.toLongArray(), FloatArray(slow.size) { 0.5f })
        val slowTrimmed = AutoTune.trimToVocalStart(slowOnsets, sr)
        assertEquals(slow.size, slowTrimmed.size, "慢歌（间隔 3 秒）不该被当成'前奏'切掉")

        // ★ 间奏之后的段落一个都不能丢：第一段主歌 5 个 + 间奏 + 副歌 5 个 →
        //   只砍掉起点之前的前奏，两段都要留着（用户报障"后半段都没有"就是这个）
        val verseA = (0 until 5).map { 22.0 + it * 0.5 }   // 第一段主歌：5 个起音
        val verseB = (0 until 5).map { 80.0 + it * 0.5 }   // 间奏之后的副歌：也是 5 个起音
        val tied = Onsets((verseA + verseB).map { (it * sr).toLong() }.toLongArray(), FloatArray(10) { 0.6f })
        val tiedTrimmed = AutoTune.trimToVocalStart(tied, sr)
        assertTrue(
            abs(tiedTrimmed.frames.first() - (22.0 * sr).toLong()) < sr / 2,
            "★ 起点必须是第一段主歌（不能跳到后面的副歌），实际 ${tiedTrimmed.frames.first() / sr} 秒",
        )
        assertEquals(10, tiedTrimmed.size, "★ 间奏之后的副歌也要保留（5 + 5 = 10 个），不能只留一段")
        assertEquals((82.0 * sr).toLong(), tiedTrimmed.frames.last(), "最后一个起音仍在副歌段（80 + 4×0.5 = 82 秒）")
    }

}
