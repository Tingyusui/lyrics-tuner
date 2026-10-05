// PianoTrackTest：钢琴轨离线渲染（烘轨）—— ① 渲染出来的钢琴起振点必须正好落在音符帧上（采样级对齐）
// ② 混进播放流后"音符那一帧"确实有钢琴能量（端到端）③ 编辑之后钢琴轨会失效并自动重渲（不然听到的还是旧谱）。
// 外加一键导出 WAV 的检查。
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

    @Test
    fun offlineRenderIsAvailableOnThisJdk() {
        println("[钢琴轨] 离线渲染可用 = ${PianoRenderer.available}")
        if (!PianoRenderer.available) {
            println("[钢琴轨] 离线渲染不可用（纯 Kotlin 合成器理论上恒可用 —— 见到这句请查 PianoRenderer）")
        }
    }

    @Test
    fun renderedNoteStartsExactlyAtItsFrame() {
        if (!PianoRenderer.available) { println("[钢琴轨] 跳过（本机不支持离线渲染）"); return }
        val total = ms(4000)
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

    @Test
    fun emptyScoreRendersSilenceWithoutFailure() {
        if (!PianoRenderer.available) { println("[钢琴轨] 跳过"); return }
        val pcm = assertNotNull(PianoRenderer.render(emptyList(), ms(1000), SR), "空谱也应返回（空）结果")
        assertEquals(0, pcm.size, "没有音符 → 空钢琴轨")
    }

    @Test
    fun bakedPianoSoundsExactlyAtTheNoteFrame() {
        if (!PianoRenderer.available) { println("[钢琴轨] 跳过（本机不支持离线渲染）"); return }
        val s = TestAudio.syntheticState()   // 不依赖外部素材：这几条只需要"有音频"
        try {
            s.applyLyrics("测")
            s.placeCharAt(ms(1000))
            s.selectChar(0)
            s.setJianpu(1)                             // C 调 1 = C4
            // 【为什么要自己 tick()】渲染是在 tick 里"去抖 400ms 之后"才安排的（真实 app 由 60fps 时钟驱动）；
            // 测试里没有界面时钟，所以要自己推。显式等到 READY，别赌时序。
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

            // renderChunk(起始源帧, 消耗的源帧数, 输出帧数)：speed=1 时后两个参数必须相等，
            // 否则它按"变速"的公式算源位置（写成 40 就变成 100 倍慢放了）
            s.setAudioMuted(true)                      // 只留钢琴，排除伴奏干扰
            val chunk = p.renderChunk(ms(960), 4000L, 4000)   // 从 0.96s 起渲 4000 帧（0.1s）
            val chunkFrames = chunk.size / 4
            fun energy(frameIdx: Int): Int {
                if (frameIdx < 0 || frameIdx >= chunkFrames) return 0
                val i = frameIdx * 4
                val l = ((chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8)).toShort().toInt()
                return kotlin.math.abs(l)
            }
            val before = (0 until 1500).maxOf { energy(it) }          // 音符之前
            val at = (1600 until 2000).maxOf { energy(it) }           // 音符之后 10ms
            println("[钢琴轨] 播放流里：音符前峰值=$before 音符后峰值=$at（钢琴轨=${p.hasPianoTrack}）")
            assertTrue(at > 500, "★ 音符帧之后必须有钢琴声（实测峰值 $at）")
            assertTrue(at > before * 3, "★ 音符之前应该基本安静（前 $before，后 $at）—— 说明声音正好从音符帧开始")
        } finally {
            s.player?.close()
        }
    }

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

    @Test
    fun exportWritesAPlayableWav() {
        val s = TestAudio.syntheticState()   // 不依赖外部素材：这几条只需要"有音频"
        var out: File? = null
        try {
            s.applyLyrics("测")
            s.placeCharAt(ms(1000))
            s.selectChar(0)
            s.setJianpu(1)                             // C 调 1 = C4（绝对音高 60）
            s.setAudioMuted(true)                      // 只留钢琴，方便在导出文件里找它
            out = s.exportMixToWav()
            assertNotNull(out, "导出应成功（状态栏：${s.statusMessage}）")
            assertTrue(out!!.isFile, "导出的文件应存在：${out!!.absolutePath}")

            val ais = javax.sound.sampled.AudioSystem.getAudioInputStream(out)
            println("[导出] ${out!!.name} 格式=${ais.format} 帧数=${ais.frameLength} 状态=${s.statusMessage}")
            assertEquals(2, ais.format.channels, "导出应是立体声（和源一致）")
            assertEquals(40000f, ais.format.sampleRate, "采样率保持 40000")
            assertTrue(ais.frameLength > 0, "导出文件应有内容")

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

    @Test
    fun pureKotlinSynthNeedsNoJvmFlagsAndNoChildProcess() {
        // 【守的是什么】钢琴渲染不再依赖 JDK 内部 API、也没有子进程：以前要 --add-exports（Gervill 在
        // JDK 内部包）、要自己拉子 JVM（IDEA/热重载不传 jvmArgs）、要能力探测+校准+超时回退。
        // 这条用"读工程文件"把它钉住：谁把那套加回来，这里立刻红，而不是等某个平台的用户听不到声音。
        assertTrue(PianoRenderer.available, "纯 Kotlin 合成器应当永远可用")
        assertTrue(PianoRenderer.availableInProcess, "不再区分进程内 / 子进程")
        assertTrue(PianoRenderer.mode().contains("Kotlin"), "渲染方式应写明是 Kotlin 合成器：${PianoRenderer.mode()}")

        val build = java.io.File("build.gradle.kts").readText()
        val offending = build.lines().filter { it.contains("add-exports") && !it.trim().startsWith("//") }
        assertEquals(emptyList(), offending, "不该再出现 --add-exports（钢琴已改纯 Kotlin 合成）")

        assertFalse(
            java.io.File("src/desktopMain/kotlin/tuner/audio/PianoRenderCli.kt").exists(),
            "PianoRenderCli.kt（子 JVM 渲染入口）应该已经删除",
        )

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

    @Test
    fun synthDecaysNeverClipsAndHasNoDcOffset() {
        // 自己写合成器最容易被耳朵发现的三个问题：不衰减（像卡住的风琴）、削顶（和弦爆音）、直流偏移（听感"嗡"）。
        val total = ms(2500)
        val one = assertNotNull(PianoRenderer.render(listOf(NoteEvent(60, 0L, total)), total, SR))
        val headPeak = (0 until ms(100).toInt()).maxOf { kotlin.math.abs(one[it].toInt()) }
        val tailPeak = (ms(2400).toInt() until ms(2500).toInt()).maxOf { kotlin.math.abs(one[it].toInt()) }
        println("[合成器] 峰值：前 100ms = $headPeak，最后 100ms = $tailPeak")
        assertTrue(headPeak > 1000, "起音段应该有声（实际峰值 $headPeak）")
        assertTrue(tailPeak < headPeak / 4, "★ 钢琴音必须衰减：最后 100ms 峰值 $tailPeak 应远小于起音 $headPeak")

        // 不削顶：六个音线性叠加会到 1.8 倍满幅，直接转 16bit 就是硬削顶（破音）。
        // 合成器里做了软限幅（PianoSynth.softLimit）：单音完全保真、和弦被轻轻压住，峰值停在上限之下。
        // ★ 别犯的错：不做软限幅时六音和弦实测峰值 = 32767（削平、破音）。
        val chord = listOf(60, 64, 67, 72, 76, 79).map { NoteEvent(it, 0L, ms(1200)) }
        val mix = assertNotNull(PianoRenderer.render(chord, ms(1200), SR))
        val peak = mix.maxOf { kotlin.math.abs(it.toInt()) }
        println("[合成器] 六音和弦峰值 = $peak（16bit 上限 32767）")
        assertTrue(peak < 32000, "★ 和弦不许削顶（否则会破音）：实际峰值 $peak，应留有余量")

        val mean = mix.sumOf { it.toLong() }.toDouble() / mix.size
        println("[合成器] 和弦直流均值 = ${"%.2f".format(mean)}")
        assertTrue(kotlin.math.abs(mean) < 100.0, "不该有明显直流偏移（实测均值 $mean）")
    }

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
