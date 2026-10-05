// ============================================
// 【PianoTrackTest.kt】钢琴轨离线渲染（烘轨）的测试
//
// 用户要求："能不能做到特别低的延时，就是播放条经过音符瞬间发声…
//           或者如果延时不可控能不能做成一键渲染，把直接先渲染到一个音符文件再发声"
//
// 这里盯三件事：
//   ① 离线渲染出来的钢琴，起振点必须【正好落在音符的帧上】（采样级对齐）
//   ② 混进播放流之后，播放器写出去的音频里"音符那一帧"确实有钢琴能量（端到端）
//   ③ 编辑之后钢琴轨会失效并自动重渲（不然听到的还是旧谱）
// 外加一个导出 WAV 的检查（一键渲染的产物）
// ============================================
package tuner

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import tuner.audio.NoteEvent
import tuner.audio.PianoRenderer
import tuner.audio.WavWriter

class PianoTrackTest {

    private val SR = 40_000
    private fun ms(v: Long): Long = v * SR / 1000

    // 第一个"有声"的采样帧（阈值 200，和渲染器校准用的一致）
    private fun firstLoud(pcm: ShortArray, from: Int = 0, thr: Int = 200): Int {
        for (i in from until pcm.size) if (kotlin.math.abs(pcm[i].toInt()) > thr) return i
        return -1
    }

    // ============================================================
    // 【测试 1】离线渲染能力：本机能不能渲（不能就跳过，不算失败 —— 功能会自动回退实时 MIDI）
    // ============================================================
    @Test
    fun offlineRenderIsAvailableOnThisJdk() {
        println("[钢琴轨] 离线渲染可用 = ${PianoRenderer.available}")
        if (!PianoRenderer.available) {
            // 【注释更新 2026-10-05】这句话原来是"拿不到 Gervill 拉模式就回退实时 MIDI"——
            // 现在钢琴是纯 Kotlin 合成器（audio/PianoSynth.kt），既没有 Gervill 也没有"回退"这回事了。
            println("[钢琴轨] 离线渲染不可用（纯 Kotlin 合成器理论上恒可用 —— 见到这句请查 PianoRenderer）")
        }
    }

    // ============================================================
    // 【测试 2】★ 采样级对齐：一个音在 1.000 秒处，渲染结果里它必须正好从第 40000 帧起振
    // ============================================================
    @Test
    fun renderedNoteStartsExactlyAtItsFrame() {
        if (!PianoRenderer.available) { println("[钢琴轨] 跳过（本机不支持离线渲染）"); return }
        val total = ms(4000)
        // 三个音分别放在 0.5s / 1.5s / 3.0s，音高不同（C4/E5/C6），逐个检查起振点
        val cases = listOf(
            NoteEvent(60, ms(500), ms(800)),
            NoteEvent(76, ms(1500), ms(1800)),
            NoteEvent(84, ms(3000), ms(3300)),
        )
        val pcm = assertNotNull(
            PianoRenderer.render(cases, total, SR),
            "支持离线渲染时不该返回 null",
        )
        assertEquals(total.toInt(), pcm.size, "钢琴轨长度应等于曲子长度（按源帧对齐）")
        for (n in cases) {
            val onset = firstLoud(pcm, from = (n.startFrame - ms(100)).toInt())
            val diff = onset - n.startFrame
            println("[钢琴轨] 音高 ${n.pitch}@${n.startFrame}：起振帧 $onset，差 $diff 帧（${diff * 1000.0 / SR} ms）")
            assertTrue(
                kotlin.math.abs(diff) <= 40,      // 1ms 以内（校准残差 + 不同音高的起振差异）
                "★ 起振点必须落在音符帧上：音高 ${n.pitch} 差 $diff 帧（>${40 * 1000 / SR}ms）",
            )
        }
    }

    // ============================================================
    // 【测试 3】空谱：没有音符时返回空轨（不是失败、不是 null）
    // ============================================================
    @Test
    fun emptyScoreRendersSilenceWithoutFailure() {
        if (!PianoRenderer.available) { println("[钢琴轨] 跳过"); return }
        val pcm = assertNotNull(PianoRenderer.render(emptyList(), ms(1000), SR), "空谱也应返回（空）结果")
        assertEquals(0, pcm.size, "没有音符 → 空钢琴轨")
    }

    // ============================================================
    // 【测试 4】★ 端到端：钢琴混进播放流之后，"音符那一帧"确实有声音
    // 做法：造一个字帧 + 简谱 → 等后台渲染好 → 播放器从音符前一点开始播 →
    //       把写出去的音频按帧对齐取回来，检查音符帧处的能量明显高于音符前。
    // ============================================================
    @Test
    fun bakedPianoSoundsExactlyAtTheNoteFrame() {
        if (!PianoRenderer.available) { println("[钢琴轨] 跳过（本机不支持离线渲染）"); return }
        val s = TestAudio.syntheticState()   // 不依赖外部素材：这几条只需要"有音频"
        try {
            s.applyLyrics("测")
            s.placeCharAt(ms(1000))                    // 1s 处一个槽
            s.selectChar(0)
            s.setJianpu(1)                             // C 调 1 = C4
            // 等后台渲染完成（最多 20 秒）
            // 【为什么要调 tick()】渲染是 tick 里"去抖 400ms 之后"才安排的（真实 app 里就是那个
            // 60fps 时钟在驱动）；测试里没有界面时钟，所以要自己推。
            val t0 = System.currentTimeMillis()
            while (s.pianoState != tuner.app.TunerState.PianoState.READY &&
                System.currentTimeMillis() - t0 < 20_000
            ) { s.tick(); Thread.sleep(50) }
            assertEquals(
                tuner.app.TunerState.PianoState.READY, s.pianoState,
                "钢琴轨应能在几秒内渲染好（现在是 ${s.pianoState}）",
            )
            val p = assertNotNull(s.player, "应有播放器")
            assertTrue(p.hasPianoTrack, "渲染完成后播放器上应挂着钢琴轨")

            // 播放器直接把某一帧起的一段渲染出来（不经过声卡，纯函数级检查）
            s.setAudioMuted(true)                      // 只留钢琴，排除伴奏干扰
            // renderChunk(起始源帧, 消耗的源帧数, 输出帧数)：speed=1 时后两个参数必须相等，
            // 否则它按"变速"的公式算源位置（我第一次写成 40 就变成 100 倍慢放了）
            val chunk = p.renderChunk(ms(960), 4000L, 4000)   // 从 0.96s 起渲 4000 帧（0.1s）
            val chunkFrames = chunk.size / 4
            fun energy(frameIdx: Int): Int {
                if (frameIdx < 0 || frameIdx >= chunkFrames) return 0
                val i = frameIdx * 4
                val l = ((chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8)).toShort().toInt()
                return kotlin.math.abs(l)
            }
            // 音符在 1.000s = 源帧 40000；这一块从 38400 起 → 块内偏移 1600 帧
            val before = (0 until 1500).maxOf { energy(it) }          // 音符之前
            val at = (1600 until 2000).maxOf { energy(it) }           // 音符之后 10ms
            println("[钢琴轨] 播放流里：音符前峰值=$before 音符后峰值=$at（钢琴轨=${p.hasPianoTrack}）")
            assertTrue(at > 500, "★ 音符帧之后必须有钢琴声（实测峰值 $at）")
            assertTrue(at > before * 3, "★ 音符之前应该基本安静（前 $before，后 $at）—— 说明声音正好从音符帧开始")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // 【测试 5】编辑会让钢琴轨失效并自动重渲（不然听到的还是旧谱）
    // ============================================================
    @Test
    fun editingInvalidatesAndRebuildsThePianoTrack() {
        if (!PianoRenderer.available) { println("[钢琴轨] 跳过"); return }
        val s = TestAudio.syntheticState()   // 不依赖外部素材：这几条只需要"有音频"
        try {
            s.applyLyrics("测")
            s.placeCharAt(ms(1000))
            s.selectChar(0)
            s.setJianpu(1)
            fun waitReady(limitMs: Long = 20_000): Boolean {
                val t0 = System.currentTimeMillis()
                while (s.pianoState != tuner.app.TunerState.PianoState.READY &&
                    System.currentTimeMillis() - t0 < limitMs
                ) { s.tick(); Thread.sleep(50) }   // 同上：靠 tick 驱动去抖后的渲染
                return s.pianoState == tuner.app.TunerState.PianoState.READY
            }
            assertTrue(waitReady(), "第一次渲染应能就绪")

            // 改简谱 → 立刻失效（旧钢琴轨被卸下），随后自动重渲
            s.setJianpu(5)
            assertTrue(
                s.pianoState != tuner.app.TunerState.PianoState.READY || s.player?.hasPianoTrack == false,
                "改了音高之后，旧钢琴轨必须立刻作废（不能继续放旧音）",
            )
            assertTrue(waitReady(), "编辑之后应自动重渲并再次就绪")
            println("[钢琴轨] 编辑 → 失效 → 自动重渲，链路正常（状态 ${s.pianoState}）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // 【测试 6】一键渲染：导出的 WAV 能被读回来，长度和格式都对
    // ============================================================
    @Test
    fun exportWritesAPlayableWav() {
        val s = TestAudio.syntheticState()   // 不依赖外部素材：这几条只需要"有音频"
        var out: File? = null
        try {
            s.applyLyrics("测")
            s.placeCharAt(ms(1000))                    // 1s 处放一个音
            s.selectChar(0)
            s.setJianpu(1)                             // C 调 1 = C4（绝对音高 60）
            s.setAudioMuted(true)                      // 只留钢琴，方便在导出文件里找它
            out = s.exportMixToWav()
            assertNotNull(out, "导出应成功（状态栏：${s.statusMessage}）")
            assertTrue(out!!.isFile, "导出的文件应存在：${out!!.absolutePath}")

            // 用 javax.sound 读回来（能被通用播放器认出来 = 格式写对了）
            val ais = javax.sound.sampled.AudioSystem.getAudioInputStream(out)
            println("[导出] ${out!!.name} 格式=${ais.format} 帧数=${ais.frameLength} 状态=${s.statusMessage}")
            assertEquals(2, ais.format.channels, "导出应是立体声（和源一致）")
            assertEquals(40000f, ais.format.sampleRate, "采样率保持 40000")
            assertTrue(ais.frameLength > 0, "导出文件应有内容")

            // ★【钢琴真的烘进文件了吗】把 WAV 读进来，比较"音符帧之前"和"之后"的能量
            if (PianoRenderer.available) {
                val bytes = out!!.readBytes()
                val frameBytes = 4                                  // 立体声 16bit
                fun peak(frame: Int): Int {
                    val i = 44 + frame * frameBytes                 // 44 = WAV 头
                    if (i + 1 >= bytes.size) return 0
                    val v = ((bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8)).toShort().toInt()
                    return kotlin.math.abs(v)
                }
                val noteFrame = ms(1000).toInt()
                val before = (noteFrame - 4000 until noteFrame - 1000).maxOf { peak(it) }
                val after = (noteFrame until noteFrame + 3000).maxOf { peak(it) }
                println("[导出] 文件里：音符前峰值=$before 音符后峰值=$after")
                assertTrue(after > 500, "★ 导出的文件里必须有钢琴声（峰值 $after）")
                assertTrue(after > before * 3, "★ 钢琴声必须从音符帧开始（前 $before 后 $after）")
            }
            ais.close()
        } finally {
            s.player?.close()
            out?.delete()                                  // 测试产物不要留在工作区（28MB 呢）
            println("[导出] 测试产物已清理：${out?.absolutePath}")
        }
    }

    // ============================================================
    // 【测试 6·五】★纯 Kotlin 合成器：钢琴渲染**不再依赖 JDK 内部 API，也没有子进程**
    //
    // 【这条守的是什么】用户 2026-10-04 的判断："依赖 Java 库导致跨平台做得不好，
    // 就要想办法自己搞 Kotlin 的库"。钢琴这条线原来三处痛，全都要 Java 侧兜住：
    //   ① Gervill 拉模式在 JDK 内部包 com.sun.media.sound → 必须 --add-exports；
    //   ② IDEA / 热重载不传 jvmArgs → 必须自己拉子 JVM（PianoRenderCli）；
    //   ③ 能力探测 / 起振校准 / 超时回退一大堆。
    // 现在全没了。这条测试用"读工程文件"的方式把它钉住：以后谁再把 --add-exports 或子进程
    // 那套加回来，这里立刻红 —— 而不是等某个平台上的用户听不到声音才发现。
    // ============================================================
    @Test
    fun pureKotlinSynthNeedsNoJvmFlagsAndNoChildProcess() {
        // ① 渲染能力：永远可用（纯计算，没有"本机不支持"这回事）
        assertTrue(PianoRenderer.available, "纯 Kotlin 合成器应当永远可用")
        assertTrue(PianoRenderer.availableInProcess, "不再区分进程内 / 子进程")
        assertTrue(PianoRenderer.mode().contains("Kotlin"), "渲染方式应写明是 Kotlin 合成器：${PianoRenderer.mode()}")

        // ② 构建脚本里不许再给 JDK 内部 API 开 --add-exports
        val build = java.io.File("build.gradle.kts").readText()
        val offending = build.lines().filter { it.contains("add-exports") && !it.trim().startsWith("//") }
        assertEquals(emptyList(), offending, "不该再出现 --add-exports（钢琴已改纯 Kotlin 合成）")

        // ③ 子 JVM 渲染入口必须已经删掉
        assertFalse(
            java.io.File("src/desktopMain/kotlin/tuner/audio/PianoRenderCli.kt").exists(),
            "PianoRenderCli.kt（子 JVM 渲染入口）应该已经删除",
        )

        // ④ 没有那些参数也照样渲得出、起振照样准（上面三条的"行为证据"）
        val total = ms(3000)
        val notes = listOf(NoteEvent(60, ms(1000), ms(1300)))
        val pcm = assertNotNull(PianoRenderer.render(notes, total, SR), "纯 Kotlin 渲染不该返回 null")
        val onset = firstLoud(pcm, from = (ms(1000) - ms(100)).toInt())
        println("[钢琴轨] 纯 Kotlin 合成：${pcm.size} 帧，起振帧 $onset（期望 ${ms(1000)}），方式 = ${PianoRenderer.mode()}")
        assertTrue(
            kotlin.math.abs(onset - ms(1000)) <= 40,
            "起振点要落在音符帧上（差 ${onset - ms(1000)} 帧）",
        )
    }


    // ============================================================
    // 【测试 7·五】合成器本身的正确性：会衰减、不削顶、没有直流偏移
    // 这几条是"自己写合成器"最容易被忽略、又最容易被耳朵发现的问题：
    //   · 不衰减 → 音符断了以后声音还在（听起来像卡住的风琴）；
    //   · 削顶   → 和弦一起响时爆音（16bit 溢出会翻成反向的尖刺，非常刺耳）；
    //   · 直流偏移 → 波形整体偏上/偏下（听感是"嗡"，还会吃掉动态余量）。
    // ============================================================
    @Test
    fun synthDecaysNeverClipsAndHasNoDcOffset() {
        // ① 衰减：单个音 2.5 秒，前 100ms 的峰值必须显著大于最后 100ms
        val total = ms(2500)
        val one = assertNotNull(PianoRenderer.render(listOf(NoteEvent(60, 0L, total)), total, SR))
        val headPeak = (0 until ms(100).toInt()).maxOf { kotlin.math.abs(one[it].toInt()) }
        val tailPeak = (ms(2400).toInt() until ms(2500).toInt()).maxOf { kotlin.math.abs(one[it].toInt()) }
        println("[合成器] 峰值：前 100ms = $headPeak，最后 100ms = $tailPeak")
        assertTrue(headPeak > 1000, "起音段应该有声（实际峰值 $headPeak）")
        assertTrue(tailPeak < headPeak / 4, "★ 钢琴音必须衰减：最后 100ms 峰值 $tailPeak 应远小于起音 $headPeak")

        // ② 不削顶：六个音同时响（C 大调和弦 + 八度）。
        // 【为什么这条重要】线性叠加会到 1.8 倍满幅，直接转 16bit 就是硬削顶（破音）。
        // 合成器里做了软限幅（见 PianoSynth.softLimit）：单音完全保真，和弦被"轻轻压住"，
        // 峰值停在上限之下 —— 所以这里断言"没有任何采样贴到 16bit 边界"。
        // 【这条测试是怎么来的】第一版就是被它抓出来的：当时六音和弦峰值 = 32767（削平了）。
        val chord = listOf(60, 64, 67, 72, 76, 79).map { NoteEvent(it, 0L, ms(1200)) }
        val mix = assertNotNull(PianoRenderer.render(chord, ms(1200), SR))
        val peak = mix.maxOf { kotlin.math.abs(it.toInt()) }
        println("[合成器] 六音和弦峰值 = $peak（16bit 上限 32767）")
        assertTrue(peak < 32000, "★ 和弦不许削顶（否则会破音）：实际峰值 $peak，应留有余量")

        // ③ 直流偏移：整体均值应接近 0
        val mean = mix.sumOf { it.toLong() }.toDouble() / mix.size
        println("[合成器] 和弦直流均值 = ${"%.2f".format(mean)}")
        assertTrue(kotlin.math.abs(mean) < 100.0, "不该有明显直流偏移（实测均值 $mean）")
    }

    // ============================================================
    // 【测试 7】WavWriter 本身：头部字段写对（字节级检查，不依赖播放器）
    // ============================================================
    @Test
    fun wavHeaderIsCorrect() {
        val tmp = File.createTempFile("wavtest", ".wav")
        try {
            val pcm = ShortArray(1000) { (it % 100).toShort() }
            WavWriter.write(tmp, pcm, 40000, 2)
            val b = tmp.readBytes()
            assertEquals("RIFF", String(b, 0, 4), "RIFF 标识")
            assertEquals("WAVE", String(b, 8, 4), "WAVE 标识")
            assertEquals("fmt ", String(b, 12, 4), "fmt 块")
            assertEquals("data", String(b, 36, 4), "data 块")
            assertEquals(2, b[22].toInt(), "声道数（小端第 1 字节）")
            assertEquals(
                40000,
                (b[24].toInt() and 0xFF) or ((b[25].toInt() and 0xFF) shl 8),   // 小端：两个字节都要先抹成无符号
                "采样率 40000",
            )
            assertEquals(pcm.size * 2, b.size - 44, "数据长度 = 采样数 × 2 字节")
            println("[导出] WAV 头检查通过：${b.size} 字节（含 44 字节头）")
        } finally {
            tmp.delete()
        }
    }
}
