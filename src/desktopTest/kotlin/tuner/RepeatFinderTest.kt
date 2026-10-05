// ============================================
// 【RepeatFinderTest.kt】自动找重复段（纯函数）
//
// 用**合成包络**测（真音频反而不好构造"确定有重复"的用例）：
//   ① 把一段内容原样复制到后面 → 必须找到那个位移，且置信度很高；
//   ② 纯噪声/无重复 → **不许瞎建议**（置信度低或找到的位移没有意义）；
//   ③ 音量整体放大不影响结论（归一化互相关的意义所在）；
//   ④ 太短的输入、边界位移 → 安全返回 null，不崩。
// ============================================
package tuner

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import tuner.audio.RepeatFinder

class RepeatFinderTest {

    /**
     * 造一段"像音乐"的包络：**非周期**。
     * ★ 第一版我用两个正弦叠加，结果整段是周期性的 —— 宽缓的相关丘处处都高，检测器报了个
     * 87 格（另一个丘的肩）而不是真正的 350 格。教训：**测试信号要像真实素材**，否则测的是噪声。
     * 现在改成"确定性的伪随机起伏 + 段落间的静音缝"（有强有弱、有留白，像唱句）。
     */
    private fun seg(cells: Int, seed: Int): DoubleArray {
        // ★ 用 Kotlin 的 Random(seed)：**不同种子是两个独立的流**。
        //   我前两版用自写 LCG —— 它的"不同种子"其实是**同一条序列的平移**，
        //   于是"两段不同内容"之间天生高度相关（检测器报 228 ✗）。教训：造测试数据别自己搭 PRNG。
        val rnd = kotlin.random.Random(seed)
        return DoubleArray(cells) {
            val noise = rnd.nextDouble()                      // 0~1
            if (noise < 0.18) 0.0 else 0.2 + 0.8 * noise      // 留白也非周期（像唱句换气）
        }
    }

    @Test
    fun findsAnExactRepeatAndSaysItIsConfident() {
        val head = seg(200, 1)
        val fill = seg(150, 7)
        val lag = 350                                  // 重复出现在 350 格之后
        val env = DoubleArray(lag + 200)
        for (i in head.indices) { env[i] = head[i]; env[i + lag] = head[i] }
        for (i in fill.indices) env[200 + i] = fill[i]
        val s = RepeatFinder.find(env, minLagCells = 50)
        assertNotNull(s, "应该找到候选")
        // 【粒度说明】包络是 20ms 一格，±1~2 格（±20~40ms）对"建议一个偏移量"完全够用；
        // 要的是"别指到别的地方去"，不是毫秒级对齐（人要按 ⇧⌘D 之前会听一遍）。
        assertTrue(kotlin.math.abs(s.lagCells - 350L) <= 2, "★ 位移必须落在那个重复位置附近（实际 ${s.lagCells}）")
        assertTrue(s.confidence > 0.95, "原样复制 → 置信度应极高（实际 ${s.confidence}）")
        assertTrue(s.isWorthShowing, "这种强度必须值得给用户看")
        println("[找重复] 原样复制：位移 ${s.lagCells} 格 · 置信度 ${"%.3f".format(s.confidence)} ✓")
    }

    @Test
    fun doesNotSuggestWhenThereIsNoRepeat() {
        // 两段互不相关的内容：不允许给出"值得看"的建议
        val a = seg(300, 2)
        val b = seg(300, 99)                          // 另一段同样"像音乐"但内容不同
        val env = a + b
        val s = RepeatFinder.find(env, minLagCells = 50)
        // 可能找到一个弱相关的位移，但**不许够格当建议**（这就是"别瞎建议"的守门）
        assertTrue(s == null || !s.isWorthShowing, "无重复时不该建议（实际 ${s?.confidence}）")
        println("[找重复] 无重复：${s?.let { "置信度 ${"%.3f".format(it.confidence)}" } ?: "无候选"} → 不推荐 ✓")
    }

    @Test
    fun loudnessScaleDoesNotChangeTheVerdict() {
        val head = seg(200, 1)
        val lag = 300
        val quiet = DoubleArray(lag + 200)
        for (i in head.indices) { quiet[i] = head[i]; quiet[i + lag] = head[i] }
        val loud = DoubleArray(quiet.size) { quiet[it] * 8.0 }      // 整体放大 8 倍
        val s1 = RepeatFinder.find(quiet, minLagCells = 50)
        val s2 = RepeatFinder.find(loud, minLagCells = 50)
        assertEquals(s1?.lagCells, s2?.lagCells, "★ 音量不该改变「重复在哪」的判断")
        assertTrue(kotlin.math.abs((s1?.confidence ?: 0.0) - (s2?.confidence ?: 1.0)) < 0.02, "置信度也该基本一致")
        println("[找重复] 音量 ×8：结论不变 ✓")
    }

    @Test
    fun degenerateInputsAreSafe() {
        assertEquals(null, RepeatFinder.find(DoubleArray(0)), "空包络 → null")
        assertEquals(null, RepeatFinder.find(DoubleArray(30), minLagCells = 50), "太短 → null")
        val flat = DoubleArray(400) { 0.5 }                        // 死平（静音/纯直流）→ 相关性无意义
        assertEquals(null, RepeatFinder.find(flat, minLagCells = 50), "死平包络 → null（不许给出假建议）")
        println("[找重复] 退化输入安全 ✓")
    }

    // ============================================
    // 【chroma 精度层】它存在的意义：**节奏像但旋律不同**的两段，能量包络会给出高分 ——
    //   chroma（音高轮廓）把这种假阳性的分数压下去，同时**真重复不丢分**。三个用例：
    //   ① 原样复制（能量+旋律都一样）→ chroma 版照样找到正确位移、置信度依旧高；
    //   ② **节奏相同、旋律不同**（包络一样、音高不同）→ chroma 版的分数比能量版**显著压低**；
    //   ③ 退化输入（空/太短/纯静音）→ 安全返回 null 不崩。
    // 【★ 测试信号别再短周期循环】旋律与节奏都用 Random(seed) 生成的不循环序列 ——
    //   文件头记录的教训（"测试信号要像真实素材"）在 PCM 级同样成立：
    //   第一版我用"8 个音循环 × 每音 8 格"→ 整段周期 64 格 → 所有 64 的倍数位移都完全自相关，
    //   能量版报出 lag=492 置信度 1.0 的怪象（那不是假阳性，是信号真的处处重复）。
    // ============================================

    /**
     * 造一段"有音高轮廓的 PCM"：旋律（音级序列）与节奏（振幅序列）都不循环 ——
     * 每个音持续 8 格（160ms，真实人声一个音的量级）。
     * 两段用同一个 amp、不同的 notes，就是"节奏像、旋律不同"。
     */
    private fun pitchedPcm(
        cells: Int,
        notes: List<Int>,
        amp: List<Double>,
        sampleRate: Int = 40_000,
        noteCells: Int = 8,
    ): ShortArray {
        val perCell = (sampleRate * RepeatFinder.HOP_MS / 1000.0).toInt()
        val pcm = ShortArray(cells * perCell)
        for (c in 0 until cells) {
            val semi = notes[(c / noteCells) % notes.size].toDouble()
            val a = amp[(c / noteCells) % amp.size]
            val freq = 220.0 * Math.pow(2.0, semi / 12.0)
            for (i in 0 until perCell) {
                val idx = c * perCell + i
                pcm[idx] = (kotlin.math.sin(2.0 * Math.PI * freq * idx / sampleRate) * a * 12000).toInt().toShort()
            }
        }
        return pcm
    }

    /** 不循环的旋律：Random 生成 n 个音级（0..11） */
    private fun randomMelody(n: Int, seed: Int): List<Int> {
        val rnd = kotlin.random.Random(seed)
        return (0 until n).map { rnd.nextInt(12) }
    }

    /** 不循环的节奏：Random 生成 n 个振幅（18% 概率留白，像唱句换气；与文件头 seg() 同一口径） */
    private fun randomAmp(n: Int, seed: Int): List<Double> {
        val rnd = kotlin.random.Random(seed)
        return (0 until n).map {
            val v = rnd.nextDouble()
            if (v < 0.18) 0.0 else 0.2 + 0.8 * v
        }
    }

    @Test
    fun chromaVersionStillFindsAnExactRepeat() {
        val sampleRate = 40_000
        val perCell = (sampleRate * RepeatFinder.HOP_MS / 1000.0).toInt()
        val melody = randomMelody(38, 11)         // 38 个音 × 8 格 ≈ 300 格（不循环）
        val amp = randomAmp(38, 12)
        val headCells = 200
        val fillCells = 150
        val lagCells = 350                        // 第一遍 [0,200)，中间 150 格别的内容，重复在 [350,550)
        val head = pitchedPcm(headCells, melody, amp, sampleRate)
        val fill = pitchedPcm(fillCells, randomMelody(19, 99), randomAmp(19, 98), sampleRate)
        val pcm = ShortArray((lagCells + headCells) * perCell)
        for (i in head.indices) {
            pcm[i] = head[i]                                   // 第一遍：[0, 200格)
            pcm[i + lagCells * perCell] = head[i]              // 原样复制：[350, 550格)
        }
        for (i in fill.indices) {
            val j = headCells * perCell + i                    // 中间填"别的内容"：[200, 350格)
            if (j < pcm.size) pcm[j] = fill[i]
        }
        val s = RepeatFinder.findWithChroma(pcm, 1, sampleRate, minLagCells = 50)
        assertNotNull(s, "chroma 版应该找到候选")
        assertTrue(kotlin.math.abs(s.lagCells - lagCells) <= 3, "★ 位移必须落在重复位置附近（实际 ${s.lagCells}，期望 $lagCells）")
        assertTrue(s.confidence > 0.9, "★ 原样复制（旋律+节奏都一样）→ 置信度不能被 chroma 层拉低（实际 ${s.confidence}）")
        assertTrue(s.isWorthShowing, "真重复必须值得给用户看")
        println("[找重复·chroma] 真重复：位移 ${s.lagCells} 格（期望 $lagCells）· 置信度 ${"%.3f".format(s.confidence)} ✓")
    }

    @Test
    fun chromaSuppressesSameRhythmDifferentMelody() {
        // ★ 这条就是 chroma 层存在的理由：
        //   两段**节奏完全一样**（amp 相同）、**旋律不同**（整体移高 6 半音）——
        //   能量包络逐格一样 → 能量版在"节奏重复"的位移处给出高分（假阳性）；
        //   chroma 版必须把这个分数**显著压低**（旋律不一样 → 音高轮廓相关性低）。
        val sampleRate = 40_000
        val melodyA = randomMelody(40, 21)                     // 40 音 × 8 格 = 320 格（不循环）
        val amp = randomAmp(40, 22)
        val melodyB = melodyA.map { (it + 6) % 12 }            // 同节奏、整体移高 6 半音（音级分布不同）
        val perCell = (sampleRate * RepeatFinder.HOP_MS / 1000.0).toInt()
        val a = pitchedPcm(320, melodyA, amp, sampleRate)
        val b = pitchedPcm(320, melodyB, amp, sampleRate)
        val pcm = ShortArray(a.size + b.size)
        for (i in a.indices) pcm[i] = a[i]
        for (i in b.indices) pcm[a.size + i] = b[i]
        val rhythmLag = 320                                    // b 的包络 = a 的包络 → 节奏在 320 格处"重复"

        // 【先量能量版】它在节奏重复处（320 格附近）会给出一个高分（假阳性的来源）
        val env = RepeatFinder.envelopeOf(pcm, 1, sampleRate)
        val energySug = RepeatFinder.find(env, minLagCells = 50)
        println("[找重复·chroma] 同节奏/不同旋律：能量版 = ${energySug?.let { "lag=${it.lagCells} 置信度=${"%.3f".format(it.confidence)}" } ?: "无"}")

        // 【核心断言】chroma 版在同一个位移上的分数必须**显著低于**能量版（压低 ≥0.15）
        val s = RepeatFinder.findWithChroma(pcm, 1, sampleRate, minLagCells = 50)
        assertNotNull(s, "chroma 版仍应有候选（只是分数被压低）")
        println("[找重复·chroma] 同节奏/不同旋律：chroma 版 = lag=${s.lagCells} 置信度=${"%.3f".format(s.confidence)}")
        // 找能量版在 chroma 版所选位移附近的分数（同一个 lag 才可比）
        val energyAtSameLag = energySug?.takeIf { kotlin.math.abs(it.lagCells - s.lagCells) <= 10 }?.confidence
            ?: energySug?.confidence ?: 0.0
        assertTrue(
            s.confidence < energyAtSameLag - 0.15,
            "★ chroma 层必须把「旋律不同的假重复」压低（chroma=${s.confidence} vs 能量=$energyAtSameLag）",
        )
        println("[找重复·chroma] 假重复被压低：${"%.3f".format(energyAtSameLag)} → ${"%.3f".format(s.confidence)} ✓")
    }

    @Test
    fun chromaVersionIsSafeOnDegenerateInputs() {
        assertEquals(null, RepeatFinder.findWithChroma(ShortArray(0), 1, 40_000), "空 PCM → null")
        assertEquals(
            null,
            RepeatFinder.findWithChroma(ShortArray(1000), 1, 40_000, minLagCells = 50),
            "太短 → null（一格都凑不齐）",
        )
        // 全零（纯静音）：能量死平 → 无意义，必须安全返回 null 而不是崩
        assertEquals(null, RepeatFinder.findWithChroma(ShortArray(200_000), 1, 40_000), "纯静音 → null")
        println("[找重复·chroma] 退化输入安全 ✓")
    }

    @Test
    fun envelopeAndUnitConversionsRoundTrip() {
        val sr = 40_000
        val frames = sr.toLong()                                    // 1 秒
        val cells = RepeatFinder.framesToCells(frames, sr)
        assertEquals(50, cells, "20ms 一格 → 1 秒 = 50 格")
        assertEquals(frames, RepeatFinder.cellsToFrames(cells.toLong(), sr), "格↔帧换算要能回去")
        // 从 PCM 算包络：1 秒静音 + 1 秒满幅 → 前半格能量≈0，后半格≈1
        val pcm = FloatArray(2 * sr)
        for (i in sr until 2 * sr) pcm[i] = 1.0f
        val env = RepeatFinder.envelopeOf(pcm, channels = 1, sampleRate = sr)
        assertEquals(100, env.size, "2 秒 → 100 格")
        assertTrue(env[10] < 0.01, "静音段能量应接近 0（实际 ${env[10]}）")
        assertTrue(env[75] > 0.9, "满幅段能量应接近 1（实际 ${env[75]}）")
        println("[找重复] 格↔帧换算与包络计算 ✓")
    }
}

// ============================================
// 【状态层】接线：没有音频时给提示；有音频时不崩且给出结论
// （算法本身的正确性由上面的纯函数测试守；这里只守"接线不炸、话说清楚"）
// ============================================
class RepeatSuggestStateTest {

    @Test
    fun withoutAudioItSaysSoInsteadOfCrashing() {
        val s = tuner.app.TunerState()
        assertEquals(null, s.suggestRepeat(), "没有音频 → 不给建议")
        assertTrue(s.statusMessage.contains("先打开音频"), "要明确告诉用户为什么：${s.statusMessage}")
        println("[找重复] 无音频：${s.statusMessage} ✓")
    }

    @Test
    fun withSyntheticAudioItAlwaysReportsSomething() {
        val s = TestAudio.syntheticState(seconds = 30)
        s.suggestRepeat()                     // 合成音频是正弦，重复性很强 —— 报什么都行，就是不许崩
        assertTrue(s.statusMessage.isNotEmpty(), "必须有结论（找到 or 没找到）")
        println("[找重复] 合成音频：${s.statusMessage} ✓")
    }
}
