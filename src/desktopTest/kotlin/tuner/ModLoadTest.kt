// ============================================
// 【ModLoadTest.kt】MOD（工作目录形态）加载测试
//
// 用用户下载的真实 MOD（1201《琉璃》）验证：
//   ① 槽位扫描（config/accompaniment/lyrics/rhyme 都认得）
//   ② 琴韵谱面的【时间语义】★ end = 该音结束时刻相对行起点的偏移（实测更正，见
//      RhymeLyricsParser 文件头）—— 用 1201 的真实数值断言：第一行 start=22773、
//      最后一个音 end=4756 → 行尾 27529ms ≈ 27.53s，与 LRC 下一行 [00:27.34] 吻合；
//      老的"累积时长"语义会把行尾算到 39.5 秒（对不上）。
//   ③ 端到端 openMod：伴奏装状态 + 谱面字帧预加载（用户："直接预加载上去"）
//
// ⚠️ 这个测试依赖工作区里的 1201 文件夹（不是 git 资源）；找不到时跳过相关断言
//    （clone 到别的机器不会红），样例数据的守卫在 LyricsImportTest 里。
// ============================================
package tuner

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import tuner.app.TunerState
import tuner.lyrics.ModLoader
import tuner.lyrics.RhymeLyricsParser

class ModLoadTest {

    // 用户下载的真实 MOD（工作目录形态）；不在时整组测试跳过（不红）
    // ★ 走 TestMods 的相对查找，**不许再写死某台机器的绝对路径**：
    //   写死的代价实测过 —— macOS 上这组测试一直静默跳过，于是"24bit 原曲解不了"
    //   （没装 ffmpeg → 退到死循环的 jflac）这个真 bug 迟迟没被发现。
    private val modDir: File = TestMods.dirOrPlaceholder("1201")
    private fun hasMod(): Boolean = modDir.isDirectory

    // ============================================
    // 【一】槽位扫描：config 的元信息 + 各资源都认得
    // ============================================
    @Test
    fun modScanReadsConfigAndSlots() {
        if (!hasMod()) return
        val mod = ModLoader.load(modDir)
        println("[MOD] id=${mod.id} name=${mod.name} singer=${mod.singer} 副歌=${mod.chorusMs}")
        println("[MOD] 音频=${mod.audioFile?.name} 歌词=${mod.lyricsFile?.name} 谱面=${mod.rhymeFile?.name} 不消费=${mod.skipped}")
        assertEquals("1201", mod.id, "config.rachelres 的 id")
        assertEquals("琉璃", mod.name, "config.rachelres 的歌名")
        assertNotNull(mod.lyricsFile, "应有 LRC 歌词（lyrics.rachelres）")
        assertNotNull(mod.rhymeFile, "应有琴韵谱面（rhyme.rachelres）")
        assertEquals(listOf(66660L, 155900L, 222970L), mod.chorusMs, "副歌时间（毫秒）")
        assertTrue(mod.skipped.containsAll(listOf("record", "background", "animation", "video")), "不消费的槽位要报出来")
    }

    // ============================================
    // 【一·五】★ base.rachel（v5 归档）：没有 audio.rachelres 时从这里解出原曲
    // （用户点名："显然音频要 audio 啊，没有的话，你去找 base.rachel 的解析方法"）
    // 1201 的 base.rachel = 67MB，media 1201 的第一个资源就是 audio（64MB）
    // ============================================
    @Test
    fun baseRachelArchiveYieldsTheOriginalAudio() {
        if (!hasMod()) return
        val mod = ModLoader.load(modDir)
        // 音频来源：audio.rachelres 没有 → 从 base.rachel 归档解出（audioBytes）
        if (mod.audioFile != null) {
            println("[MOD·归档] 有 audio.rachelres（${mod.audioFile.name}），归档路径未启用")
            return
        }
        assertTrue(mod.audioFromArchive, "1201 没有 audio.rachelres → 音频应从 base.rachel 解出")
        val bytes = assertNotNull(mod.audioBytes, "应从 base.rachel 解出 audio 槽位的字节")
        println("[MOD·归档] 从 base.rachel 解出 ${bytes.size / 1024 / 1024}MB 的音频字节")
        // 是合法的 FLAC（v5 归档的 audio 槽位 = 原始音频字节）
        assertEquals("fLaC", String(bytes, 0, 4, Charsets.US_ASCII), "解出的音频应是原始 FLAC 字节（fLaC 魔数）")
        // 直接解码验证（走与播放同一条 loadAudio 路径）
        val tmp = File.createTempFile("tuner-mod-test", ".flac")
        tmp.deleteOnExit()
        tmp.writeBytes(bytes)
        val audio = tuner.audio.loadAudio(tmp)
        println("[MOD·归档] 解码成功：${audio.frames} 帧 @ ${audio.format.sampleRate}Hz ${audio.format.channels} 声道（16bit 归一）")
        assertTrue(audio.frames > audio.format.sampleRate.toInt() * 60, "原曲应超过 1 分钟（实际 ${audio.frames / audio.format.sampleRate.toInt()} 秒）")
        assertEquals(16, audio.format.sampleSizeInBits, "格式必须归一成 16bit（24bit 输出线的坑上一轮修过）")
        tmp.delete()
    }

    // ============================================
    // 【二】★ 琴韵谱面时间语义：end = 行内绝对偏移（用 1201 真实数值断言）
    // ============================================
    @Test
    fun rhymeTimesUseLineRelativeOffsets() {
        if (!hasMod()) return
        val imported = RhymeLyricsParser.parse(File(modDir, "rhyme.rachelres").readText())
        println("[MOD·谱面] ${imported.source} · ${imported.chars.size} 个音")
        // 第一行：text=月亮坠入剔透的寂静的，start=22773
        // 第一个音 "月" end=221 → [22773, 22994]（时长 221ms）
        val first = imported.chars.first()
        assertEquals(22773L, first.startMs, "第一行的第一个音从行起点开始")
        assertEquals(221L, first.durationMs, "★ end=221 是行内偏移 → 时长 = 22994-22773 = 221ms（不是 221ms 之后的累积）")
        assertEquals(1, first.jianpu, "scale=8 → 高音 1（简谱数字 1）")
        assertEquals(1, first.octave, "scale 8..14 = 高音 → 八度点 +1")
        // 第二行（下一句）start=27337?：用 LRC 的行时间交叉验证行尾 ——
        // 第一行 10 个字里 "透" 是 Slur（占 2 个槽）→ 共 11 个槽；
        // 最后一个槽的结束（行内偏移 4756 → 27529ms）应略晚于下一行 LRC 开唱（27340ms）
        val firstLineEnd = imported.chars.take(11).last()
        println("[MOD·谱面] 第一行最后一音结束 ≈ ${firstLineEnd.startMs!! + firstLineEnd.durationMs!!}ms（LRC 下一行 27340ms）")
        assertTrue(
            firstLineEnd.startMs!! + firstLineEnd.durationMs!! in 27000L..29000L,
            "★ 行尾应 ≈27.5s（行内偏移语义）；累积时长语义会算到 39.5s",
        )
        // 时间必须单调不减（乱序防御不破坏单调性）
        var prev = -1L
        for (c in imported.chars) {
            val s = c.startMs!!
            assertTrue(s >= prev, "谱面时间必须单调不减（$s < $prev）")
            prev = s
        }
        // 【长音 ≠ 一字多音】"透"的 scale = [3,3]（前后相同）= 长音 → 一个字帧、
        // 文本不加连字符（用户指正：[a,a] 表示长音，不是一字多音）
        assertTrue(!imported.text.contains("透-"), "★ 长音的字不该补连字符（[3,3] = 长音不是一字多音）：${imported.text.take(30)}")
    }

    // ============================================
    // 【三】端到端 openMod：伴奏装状态 + 谱面字帧直接预加载（用户："直接预加载上去"）
    // ============================================
    @Test
    fun openModInstallsAudioAndPreloadsChart() {
        if (!hasMod()) return
        val s = TunerState()
        s.openMod(modDir.absolutePath)
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline) {
            val msg = s.statusMessage
            if ((msg.contains("已加载 MOD") || msg.contains("加载失败")) && !s.isLoading) break
            Thread.sleep(20)
        }
        println("[MOD·端到端] ${s.statusMessage}")
        assertTrue(s.statusMessage.contains("已加载 MOD"), "MOD 应加载成功：${s.statusMessage}")
        val audio = assertNotNull(s.audio, "伴奏音频应已装进状态")
        println("[MOD·端到端] 音频 ${audio.frames} 帧 @ ${audio.format.sampleRate}Hz")
        // 谱面字帧已预加载（1201 谱面 39 行 / 约 700+ 个音）
        assertTrue(s.project.frameCount > 100, "★ 谱面字帧应直接预加载（现在 ${s.project.frameCount} 个）")
        // 第一个字帧落在第一句（22.773s 附近，与 LRC/谱面一致）
        val first = s.project.chars.first()
        val sr = s.project.sampleRate
        val firstSec = first.startFrame * 1.0 / sr
        println("[MOD·端到端] 第一个字帧 ${"%.2f".format(firstSec)}s（应 ≈22.77s）")
        assertTrue(abs(firstSec - 22.773) < 0.2, "★ 第一个字帧应在第一句 22.773s 附近（实际 ${firstSec}s）")
        assertTrue(first.jianpu == 1 && first.jianpuOctave == 1, "第一个字 '月' scale=8 → 高音 1（简谱 1 + 高八度点）")
        s.player?.close()
    }

    // ============================================
    // 【四】★ 24bit FLAC 的声音必须正确（用户报障"只有左声道输出纯净的噪音"）
    //
    // 病根：LoadedAudio.format 报了 24bit（PCM_SIGNED 24bit）—— 24bit 输出线在部分
    // Linux 混音器上打不开/表现怪异，就算开上了"线按 24bit 解读、数据按 16bit 写"
    // 之类的位深不匹配会把整条流错位成白噪音。修法：LoadedAudio 永远归一成
    // PCM_SIGNED 16bit（24/32bit 在解包那一步取高 16 位消化掉），播放器开线 16bit。
    //
    // 这里用真实伴奏验证：解码出的 PCM 按 16bit 交织，左右声道的 RMS 都应落在
    // "合理音频"的区间（不是静音 0、也不是白噪音的满幅），且左右都有内容（不是单声道）。
    // ============================================
    @Test
    fun flac24BitDecodesToProperStereo16Bit() {
        if (!hasMod()) return
        val audio = tuner.audio.loadAudio(File(modDir, "accompaniment.rachelres"))
        // ★ 格式必须归一成 16bit（播放器开线用的就是它）
        assertEquals(16, audio.format.sampleSizeInBits, "LoadedAudio 必须归一成 16bit（24bit 输出线在部分 Linux 上是噪音/单声道的根源）")
        println("[24bit] format = ${audio.format}")
        // 取前 2 秒：左右声道分开算 RMS
        val ch = audio.format.channels
        val n = (audio.format.sampleRate.toInt() * 2).coerceAtMost(audio.pcm.size / ch)
        fun rms(channel: Int): Double {
            var sum = 0.0
            var count = 0
            var i = channel
            while (i < n * ch) {
                val v = audio.pcm[i].toDouble() / 32768.0
                sum += v * v
                count++
                i += ch
            }
            return kotlin.math.sqrt(sum / count)
        }
        val l = rms(0)
        val r = rms(1)
        println("[24bit] 前 2 秒：L RMS=${"%.4f".format(l)} R RMS=${"%.4f".format(r)}（都应落在 0.005~0.5 区间 = 合理音频）")
        // 不是静音：前奏开头很轻但不是 0
        assertTrue(l > 0.001 && r > 0.001, "★ 左右声道都必须有内容（L=$l R=$r）—— 单声道/静音 = 位深没归一对")
        // 不是白噪音：伴奏开头的 RMS 不会顶满（白噪音会接近 0.5+）
        assertTrue(l < 0.5 && r < 0.5, "★ RMS 应落在合理音频区间（白噪音/位深错位会顶满）")
    }

    private fun abs(v: Double) = kotlin.math.abs(v)

// ============================================
// 【五】★ 1252《眉南边》端到端：缺 animation 也能加载、24bit 原曲必须能解码
// （用户报障"1252 加载不出来"—— 根因是 jflac 1.5.2 对这个 FLAC 死循环，
//   与缺 animation.rachelres 无关；现在 FLAC 按 ffmpeg → macOS afconvert → jflac 子进程
//   三级解码。这条用例就是"macOS 上 afconvert 那一级"的守护神：它红 = 用户在 mac 上装不了 MOD）
// ============================================
@Test
    fun mod1252LoadsWithoutAnimation() {
    val dir = TestMods.dirOrPlaceholder("1252")
    if (!dir.isDirectory) { println("[1252] 本机没有 1252 MOD（跳过）"); return }
    val s = TunerState()
    s.openMod(dir.absolutePath)
    val deadline = System.currentTimeMillis() + 120_000
    while (System.currentTimeMillis() < deadline) {
        if ((s.statusMessage.contains("已加载 MOD") || s.statusMessage.contains("失败")) && !s.isLoading) break
        Thread.sleep(20)
    }
    println("[1252] ${s.statusMessage}")
    assertTrue(s.statusMessage.contains("已加载 MOD"), "★ 缺 animation 的 MOD 也要能加载：${s.statusMessage}")
    val audio = assertNotNull(s.audio, "原曲应装进状态（ffmpeg 或 macOS 的 afconvert 解码）")
    assertEquals(48000f, audio.format.sampleRate, "1252 原曲是 48kHz")
    println("[1252] 原曲 ${audio.frames} 帧 @ ${audio.format.sampleRate}Hz ${audio.format.channels} 声道")
    assertTrue(audio.frames > audio.format.sampleRate * 60, "原曲应超过 1 分钟")
    // 谱面直接预加载（用户："一定是解析 rhyme.rachelres 来做预加载"）
    assertTrue(s.project.frameCount > 100, "★ 谱面字帧应直接预加载（现在 ${s.project.frameCount} 个）")
    val first = s.project.chars.first()
    val firstSec = first.startFrame * 1.0 / s.project.sampleRate
    println("[1252] 第一个字帧 ${"%.2f".format(firstSec)}s（应 ≈1.96s）")
    assertTrue(abs(firstSec - 1.96) < 0.3, "★ 第一个字帧应在谱面第一音 1.96s 附近（实际 ${firstSec}s）")
    assertEquals(6, first.jianpu, "第一个字 '去' scale=6 → 简谱 6")
    s.player?.close()
}

}
