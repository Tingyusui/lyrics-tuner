// ============================================
// 【SpectrogramTest.kt】旋律谱图（mel 谱图）的测试
// 守三件事：① FFT 算得对（纯音峰值落在正确的频率） ② 时频定位对（什么时候响、响在哪个音）
//          ③ 与钢琴窗的映射对（音高 → 频率格；帧 → 列，含窗中心补偿）
// ============================================
package tuner

import tuner.audio.Spectrogram
import tuner.ui.pitchToBinFloat
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpectrogramTest {

    /** 造一段单声道正弦波（16bit） */
    private fun sine(freq: Double, seconds: Double, sampleRate: Int = 40000): ShortArray {
        val n = (seconds * sampleRate).toInt()
        return ShortArray(n) { i ->
            (sin(2.0 * PI * freq * i / sampleRate) * 20000.0).toInt().toShort()
        }
    }

    // ============================================
    // 【一】FFT 本身：1kHz 纯音的峰值必须落在 1kHz 那根频点上
    // 这是整条链路的地基 —— FFT 写错（位反转/旋转因子/蝶形）这里就会红
    // ============================================
    @Test
    fun fftFindsPureToneFrequency() {
        val n = 4096
        val sr = 40000
        val re = FloatArray(n) { sin(2.0 * PI * 1000.0 * it / sr).toFloat() }   // 1kHz
        val im = FloatArray(n)
        Spectrogram.fft(re, im)

        var best = 0
        var bestMag = 0.0
        for (i in 1 until n / 2) {                                    // 只看前半段（共轭对称）
            val m = sqrt((re[i] * re[i] + im[i] * im[i]).toDouble())
            if (m > bestMag) { bestMag = m; best = i }
        }
        val freq = best.toDouble() * sr / n
        val freqStep = sr.toDouble() / n                              // 9.77Hz
        println("[谱图] FFT 峰值频点 = $best → $freq Hz（分辨率 $freqStep Hz）")
        assertEquals(1000.0, freq, freqStep * 1.5, "1kHz 纯音的峰值应落在 1kHz 附近（实际 $freq Hz）")
    }

    // ============================================
    // 【二】时频定位：前一半静音、后一半 440Hz → 谱图上"后半段的 440Hz 格"要亮，
    // 前半段同一格要暗。这一条同时验证了【时值对应】和【频域对应】。
    // ============================================
    @Test
    fun spectrogramLocatesToneInTimeAndFrequency() {
        val sr = 40000
        val pcm = ShortArray(sr * 2)                                  // 2 秒
        for (i in sr until sr * 2) {                                  // 后 1 秒 = 440Hz（A4）
            pcm[i] = (sin(2.0 * PI * 440.0 * i / sr) * 20000.0).toInt().toShort()
        }
        val spec = assertNotNull(Spectrogram.build(pcm, 1, sr), "2 秒音频应该能算出谱图")

        // 找离 440Hz 最近的频率格
        val bin = (0 until spec.binCount).minByOrNull { abs(spec.binFrequency(it) - 440.0) }!!
        println("[谱图] 440Hz → 第 $bin 格（中心频率 ${"%.1f".format(spec.binFrequency(bin))}Hz）")

        // 1 秒处的列（用的是"帧 → 列"的官方换算，含窗中心补偿）
        val colAtOneSecond = spec.frameToColumn(sr.toLong()).toInt()
        val after = (colAtOneSecond + 5 until minOf(colAtOneSecond + 40, spec.frameCount))
            .map { spec.at(it, bin) }.average()
        val before = (5 until 40).map { spec.at(it, bin) }.average()
        println("[谱图] 该格能量：前半(静音)=${"%.3f".format(before)} 后半(440Hz)=${"%.3f".format(after)}")
        assertTrue(after > 0.5, "后半段 440Hz 应该有明显能量（实际 $after）")
        assertTrue(before < 0.2, "前半段静音不该有能量（实际 $before）")

        // 相邻音（半音关系）在谱图上应该落在不同的格上 —— 这是"能看旋律"的前提
        val g4 = pitchToBinFloat(67)   // G4 = 392Hz
        val a4 = pitchToBinFloat(69)   // A4 = 440Hz
        assertTrue(a4 - g4 >= 1f, "相邻两个全音至少要差一格以上（实际 ${a4 - g4}）")
    }

    // ============================================
    // 【三】太短的音频不做谱图（不报错、返回 null）
    // ============================================
    @Test
    fun tooShortAudioReturnsNull() {
        assertNull(Spectrogram.build(ShortArray(1000), 1, 40000), "短于一个 FFT 窗的音频应返回 null")
        assertNull(Spectrogram.build(ShortArray(0), 2, 40000), "空音频应返回 null")
    }

    // ============================================
    // 【四】音高 → 频率格：对数等宽（每半音固定格数）+ 越界夹取
    // ============================================
    @Test
    fun pitchToBinMappingIsLogarithmic() {
        // A4(69) = 440Hz 应落在"440Hz 在对数轴上的位置"
        val expected = ln(440.0 / Spectrogram.MIN_FREQ_HZ) / ln(Spectrogram.MAX_FREQ_HZ / Spectrogram.MIN_FREQ_HZ) *
            (Spectrogram.BIN_COUNT - 1)
        assertEquals(expected.toFloat(), pitchToBinFloat(69), 0.01f, "A4 应落在 440Hz 对应的格")

        // 每半音等宽（对数轴的必然结果）
        val step1 = pitchToBinFloat(70) - pitchToBinFloat(69)
        val step2 = pitchToBinFloat(81) - pitchToBinFloat(80)
        assertEquals(step1, step2, 1e-4f, "半音间隔必须等宽（否则钢琴窗与谱图对不上）")
        println("[谱图] 每半音 = ${"%.3f".format(step1)} 格")

        // 超出频段的音高被夹到两端
        assertEquals(0f, pitchToBinFloat(20), "太低的音夹到最低格")
        assertEquals((Spectrogram.BIN_COUNT - 1).toFloat(), pitchToBinFloat(120), "太高的音夹到最高格")
    }

    // ============================================
    // 【五】帧 ↔ 列 换算含窗中心补偿（不做补偿整张谱图会偏半个窗长≈51ms）
    // ============================================
    @Test
    fun frameToColumnCompensatesWindowCenter() {
        val spec = assertNotNull(
            Spectrogram.build(sine(440.0, 1.0), 1, 40000),
            "1 秒音频应能算出谱图",
        )
        // 第 0 列的中心 = fftSize/2 帧 → 反算回来必须是 0
        assertEquals(0.0, spec.frameToColumn((Spectrogram.FFT_SIZE / 2).toLong()), 1e-6, "第 0 列的中心帧")
        assertEquals((Spectrogram.FFT_SIZE / 2).toLong(), spec.columnToFrame(0.0), "列 → 帧要能还原")
        // 隔 3 个 hop 的帧 → 列号正好差 3（时间轴是线性的，只差一个固定偏移）
        assertEquals(
            3.0,
            spec.frameToColumn((Spectrogram.FFT_SIZE / 2 + Spectrogram.HOP_FRAMES * 3).toLong()),
            1e-6,
            "差 3 个 hop 应差 3 列",
        )
    }

    // ============================================
    // 【六】接进状态层：载入音频后后台自动算出谱图
    // ============================================
    @Test
    fun stateComputesSpectrogramAfterLoadingAudio() {
        val s = TestAudio.state()
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline && s.spectrogram == null && s.spectrogramLoading) {
            Thread.sleep(100)
        }
        val spec = assertNotNull(s.spectrogram, "载入音频后应该算出谱图（loading=${s.spectrogramLoading}）")
        println("[谱图] 状态层算出：${spec.frameCount} 列 × ${spec.binCount} 格，时长 ${spec.frameCount * spec.hopFrames / 40000}s")
        assertTrue(spec.frameCount > 100, "3 分钟的音频应该有上千列（实际 ${spec.frameCount}）")

        // 开关要能切（用户可能想关掉看干净的钢琴窗）
        assertTrue(s.showSpectrogram, "默认显示谱图")
        s.toggleSpectrogram()
        assertTrue(!s.showSpectrogram, "切一次应该关掉")
        s.toggleSpectrogram()
        assertTrue(s.showSpectrogram, "再切一次应该打开")
    }

    // ============================================
    // 【七】谱图真的画进了钢琴窗：开 / 关 谱图渲染两帧，钢琴窗区域必须有明显差异
    // 这是"钢琴窗半透明、谱图衬在下面"这条用户要求的可执行验收
    // ============================================
    @Test
    fun spectrogramIsPaintedInPianoRoll() {
        val s = TestAudio.state()
        // 等后台把谱图算好（3 分钟音频约 1 秒）
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline && s.spectrogram == null && s.spectrogramLoading) {
            Thread.sleep(100)
        }
        assertNotNull(s.spectrogram, "这个测试需要谱图先算好")
        assertTrue(s.showSpectrogram, "默认应开着谱图")

        val W = 1600
        val H = 1000
        val scene = ImageComposeScene(width = W, height = H, density = Density(1f)) {
            tuner.ui.TunerScreen(state = s)
        }
        // ============================================
        // 【★ 先空转几帧等谱图位图就绪】谱图矩阵（FFT）到位 ≠ 位图到位：
        //   位图是 PianoRollView 的 LaunchedEffect 在后台生成的（几十~两百毫秒）——
        //   基准帧若拍在位图就绪之前，withSpec 里就没有谱图 → 开/关差异只剩零头
        //   （全量跑实测 1612、单独跑 27633 —— 时序不同结果不同，测试就在这抖）。
        //   这里空转 10 帧 × 100ms（约 1 秒，远大于位图生成时间）再拍基准帧。
        // ============================================
        repeat(10) {
            Snapshot.sendApplyNotifications()
            scene.render()
            Thread.sleep(100)
        }
        val withSpec = renderFrame(scene)          // 开着谱图（位图已就绪）
        s.toggleSpectrogram()                      // 关掉谱图
        val without = renderFrame(scene)           // 干净的钢琴窗

        // 逐行统计两帧的差异像素（隔列采样，够用且快）。
        // 【为什么要分上下半屏】开/关谱图也会让"谱图 chip"和状态栏文字变化，
        // 所以整窗都会有差异；真正要证明的是【钢琴窗那块区域】画上了谱图 ——
        // 钢琴窗在窗口的下半屏（四轨里它是第三块），所以单独统计下半屏。
        var totalDiff = 0
        var lowerHalfDiff = 0
        for (y in 0 until H) {
            var d = 0
            for (x in 0 until W step 2) {
                if (rgb(withSpec, x, y) != rgb(without, x, y)) d++
            }
            totalDiff += d
            if (y >= H / 2) lowerHalfDiff += d
        }
        println("[谱图渲染] 开/关谱图的差异像素 = $totalDiff（其中下半屏 $lowerHalfDiff）")

        assertTrue(totalDiff > 2000, "开着谱图时画面应有明显变化（实际差异 $totalDiff 像素）")
        assertTrue(
            lowerHalfDiff > 2000,
            "钢琴窗所在的【下半屏】应出现大片谱图差异（实际 $lowerHalfDiff）—— 说明谱图确实画进了钢琴窗",
        )
        // 收尾：把开关放回默认（后面别的测试可能用同一个状态）
        s.toggleSpectrogram()
    }

    // ============================================
    // 【八】清晰度：帧率与频率格密度（用户要求："帧率要高、分辨率要高、要清晰，这个很重要"）
    // 这条测试就是那条要求的可执行版本 —— 以后谁把参数调粗（比如为了省时间降 hop）就会红。
    // ============================================
    @Test
    fun spectrogramIsHighResolution() {
        val sr = 40000
        val spec = assertNotNull(Spectrogram.build(sine(440.0, 1.0), 1, sr), "1 秒音频应能算出谱图")

        val colsPerSecond = sr.toDouble() / spec.hopFrames
        val octaves = ln(spec.maxFreqHz / spec.minFreqHz) / ln(2.0)
        val binsPerSemitone = (spec.binCount - 1) / (12.0 * octaves)
        val freqRes = sr.toDouble() / spec.fftSize
        println(
            "[谱图] 帧率 = ${"%.0f".format(colsPerSecond)} 列/秒（每列 ${"%.1f".format(spec.hopFrames * 1000.0 / sr)}ms）、" +
                "频率格 = ${spec.binCount}（每半音 ${"%.2f".format(binsPerSemitone)} 格）、" +
                "频率分辨率 = ${"%.2f".format(freqRes)}Hz"
        )

        // ① 时间：帧率 ≥ 150 列/秒（用户要"帧率高"；旧版是 39 列/秒）
        assertTrue(colsPerSecond >= 150.0, "帧率应 ≥150 列/秒（现在 ${"%.0f".format(colsPerSecond)}）")
        // ② 频率：格数 ≥96，且每半音至少 1.5 格（用户要"分辨率高"；旧版是 48 格）
        assertTrue(spec.binCount >= 96, "频率格应 ≥96（现在 ${spec.binCount}）")
        assertTrue(binsPerSemitone >= 1.5, "每半音至少 1.5 格（现在 ${"%.2f".format(binsPerSemitone)}）")
        // ③ 物理分辨率要能分开高音区的半音（G3 = 196Hz，半音间隔约 11.6Hz）
        assertTrue(freqRes < 11.6, "频率分辨率应优于 11.6Hz，否则 G3 以上的半音会糊在一起（现在 $freqRes）")
    }

    // ============================================
    // 【九】阈值可调（用户要求："阈值设高一点，或者创建一个能调阈值的滑块"）
    // 滑块本身在控制条上；这里守数据层：能调、越界夹取、非法值不崩（滑块的拖动会高频调用它）。
    // ============================================
    @Test
    fun thresholdIsAdjustable() {
        val s = TestAudio.state()
        // 【阈值区间 70%~90%】用户实测："每次我都要调到最高 80%" → 默认 80%，行程只在 70%~90%
        assertEquals(
            Spectrogram.DEFAULT_DISPLAY_THRESHOLD, s.spectrogramThreshold,
            "默认阈值应为 0.80（只留最响的部分）",
        )
        assertEquals(0.0f, Spectrogram.MIN_DISPLAY_THRESHOLD, "阈值下限 0%（2026-09-25 用户要求全范围）")
        assertEquals(1.0f, Spectrogram.MAX_DISPLAY_THRESHOLD, "阈值上限 100%")
        s.setSpectrogramThreshold(0.85f)
        assertEquals(0.85f, s.spectrogramThreshold, "区间内的阈值应该能调")
        s.setSpectrogramThreshold(9f)
        assertEquals(Spectrogram.MAX_DISPLAY_THRESHOLD, s.spectrogramThreshold, "超上限应夹到 100%")
        s.setSpectrogramThreshold(-1f)
        assertEquals(Spectrogram.MIN_DISPLAY_THRESHOLD, s.spectrogramThreshold, "低于下限应夹到 0%")
        val last = s.spectrogramThreshold
        s.setSpectrogramThreshold(Float.NaN)
        assertEquals(last, s.spectrogramThreshold, "NaN 不该改动阈值（滑块拖动时的防御）")
        s.setSpectrogramThreshold(Float.POSITIVE_INFINITY)
        assertEquals(last, s.spectrogramThreshold, "Infinity 也不该改动")
        println("[谱图] 阈值可调：默认 ${Spectrogram.DEFAULT_DISPLAY_THRESHOLD}，上限 ${Spectrogram.MAX_DISPLAY_THRESHOLD}")
    }

    // ============================================
    // 【十】换音区时谱图必须"平移"而不是"拉伸"（用户报障点）
    //
    // 用户原话："我怎么往顶上滚你为了覆盖钢琴窗拉伸梅尔谱图啊？一定要对应啊，
    //           梅尔谱图不够宽那说明那部分钢琴窗不需要"
    // 这条测试守住的正是"频域严格对应"：谱图的高度是常量（谱图频段对应的行数 × 行高），
    // 换音区只是把它整体上下平移；音区超出谱图频段时，那部分画布留空。
    // ============================================
    @Test
    fun spectrogramIsNotStretchedWhenScrollingOctaves() {
        val spec = assertNotNull(Spectrogram.build(sine(440.0, 1.0), 1, 40000), "1 秒音频应能算出谱图")
        val rows = 24
        val canvasH = 240f
        val rowH = canvasH / rows

        // ①【高度恒定】不管看哪个音区，谱图占的高度必须一样 —— 一样就说明没被拉伸
        val base = tuner.ui.spectrogramYRange(78, rows, canvasH, spec)
        val baseH = base.second - base.first
        println("[谱图对应] 谱图高度 = ${"%.1f".format(baseH)}px（24 行共 ${canvasH}px，即 ${"%.1f".format(baseH / rowH)} 行）")
        for (top in listOf(30, 50, 65, 78, 90, 100, 120)) {
            val (a, b) = tuner.ui.spectrogramYRange(top, rows, canvasH, spec)
            assertEquals(baseH, b - a, 0.01f, "谱图高度必须与音区无关（topPitch=$top）—— 否则就是被拉伸了")
        }
        // 谱图频段 100~2000Hz 跨 4.32 个八度 ≈ 51.9 行 —— 比 24 行的钢琴窗高，所以默认音区会被铺满
        assertTrue(baseH > canvasH, "谱图（约 52 行高）应该比钢琴窗（24 行）高，现在 ${baseH}px")

        // ②【音高严格对齐】A4(440Hz, MIDI 69) 的行中心，必须落在谱图里 440Hz 对应的位置上
        val (yTop, yBot) = tuner.ui.spectrogramYRange(78, rows, canvasH, spec)
        val yOfA4 = (78 - 69 + 0.5f) * rowH                                  // A4 行的中心 y
        val frac = (yOfA4 - yTop) / (yBot - yTop)                            // 它在谱图里的相对位置
        val pHigh = Spectrogram.pitchOfFrequency(spec.maxFreqHz)
        val pLow = Spectrogram.pitchOfFrequency(spec.minFreqHz)
        val expected = ((pHigh - 69.0) / (pHigh - pLow)).toFloat()
        assertEquals(expected, frac, 0.01f, "A4 行应精确对应谱图里 440Hz 的位置（频域对应）")

        // ③【超出频段就留空】把音区滚到 2000Hz 以上（topPitch=100 时顶行约 2.5kHz）→ 谱图顶边应在画布内出现
        val (yTopHigh, _) = tuner.ui.spectrogramYRange(100, rows, canvasH, spec)
        assertTrue(yTopHigh > 0f, "音区高于谱图最高频时，画布顶部应留空（yTop=$yTopHigh 应 > 0）")
        println("[谱图对应] topPitch=100 时谱图顶边 y=$yTopHigh（画布顶部留空 ${"%.0f".format(yTopHigh)}px）")

        // ④【完全超出视野就不画】滚到很低（topPitch=30）→ 整个谱图在画布上方之外
        val (_, yBotLow) = tuner.ui.spectrogramYRange(30, rows, canvasH, spec)
        assertTrue(yBotLow <= 0f, "谱图完全在视野外时应跳过绘制（yBottom=$yBotLow 应 ≤ 0）")
    }

    // ============================================
    // 【十一】钢琴窗只显示谱图覆盖的音域（用户要求："钢琴窗直接不要 mel 谱图之外的部分"）
    // 谱图只分析 100~2000Hz，那钢琴窗的可滚动音域就夹在这段对应的音高里（约 43~96 = G2~C7）：
    // 滚不过去 → 画面上永远不会出现"一大片没有谱图的空白音区"。
    // ============================================
    @Test
    fun pianoRollIsClampedToSpectrogramPitchRange() {
        val spec = assertNotNull(Spectrogram.build(sine(440.0, 1.0), 1, 40000), "1 秒音频应能算出谱图")
        println("[音域] 谱图音域 = ${spec.pitchRange}（100Hz→${spec.minPitch}，2000Hz→${spec.maxPitch}）")
        assertEquals(43, spec.minPitch, "100Hz 应约等于音高 43（G2）")
        assertEquals(96, spec.maxPitch, "2000Hz 应约等于音高 96（C7）")

        val rows = 24
        assertEquals(96, tuner.ui.clampTopPitch(120, rows, spec.pitchRange), "滚太高要夹回范围上界")
        assertEquals(66, tuner.ui.clampTopPitch(0, rows, spec.pitchRange), "滚太低要夹到 first+rows-1（保证 24 行都在范围内）")
        assertEquals(78, tuner.ui.clampTopPitch(78, rows, spec.pitchRange), "范围内的音区不该被动")
        assertEquals(92, tuner.ui.clampTopPitch(50, rows, 90..92), "范围比行数还窄时应退化到上界（不能把上下界弄颠倒）")

        // 没有谱图时用宽松默认（C2~B7），功能不因谱图缺席而残
        assertEquals(
            tuner.Constants.DEFAULT_PITCH_RANGE, tuner.app.TunerState().visiblePitchRange,
            "没有谱图时用默认音域",
        )
    }

    // ============================================
    // 【十二】八度点调整：音高超出钢琴窗音域 → 拒绝 + 警告（用户要求）
    // 用户原话："那个调整八度的限制音符在钢琴窗之内，超出就提示音警告"
    // ============================================
    @Test
    fun octaveNudgeIsRefusedOutsidePianoRollRange() {
        val s = TestAudio.state()
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline && s.spectrogram == null && s.spectrogramLoading) {
            Thread.sleep(100)
        }
        assertNotNull(s.spectrogram, "这个测试需要谱图先算好（音域范围由它决定）")
        assertEquals(43..96, s.visiblePitchRange, "有谱图时音域应等于谱图频段")

        s.applyLyrics("低")
        s.placeCharAt(40_000L * 2)
        s.selectChar(0)
        s.setJianpu(1)                                   // C 调的 1 = C4(60)
        assertEquals(0, s.project.chars[0].jianpuOctave)

        s.changeJianpuOctave(-1)                         // 60 - 12 = 48 ✓ 在 43..96 内
        assertEquals(-1, s.project.chars[0].jianpuOctave, "低一个八度（48）在音域内，应该允许")

        s.changeJianpuOctave(-1)                         // 60 - 24 = 36 ✗ 小于 43 → 必须拒绝
        assertEquals(-1, s.project.chars[0].jianpuOctave, "★ 超出钢琴窗音域必须拒绝，八度点保持原值")
        assertTrue(s.statusMessage.contains("超出"), "状态栏要给出警告：${s.statusMessage}")
        println("[音域] 八度点越界提示：${s.statusMessage}")
    }

    // ---- 离屏渲染辅助（与 UiRenderTest 同款，这里保持自包含）----
    private fun renderFrame(scene: ImageComposeScene): java.awt.image.BufferedImage {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        val bytes = assertNotNull(scene.render().encodeToData(), "应能渲染").bytes
        return javax.imageio.ImageIO.read(bytes.inputStream())
    }

    private fun rgb(img: java.awt.image.BufferedImage, x: Int, y: Int): Int =
        img.getRGB(x, y) and 0xFFFFFF
}
