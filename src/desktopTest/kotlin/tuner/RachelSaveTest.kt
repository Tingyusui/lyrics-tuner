// ============================================
// 【RachelSaveTest.kt】`.rachel` 打包/保存的验证
//
// 三层：
//   ① 归档读写是**严格互逆**的（含 65536 填充规则的边界：正好 64KB、64KB+1、跨多块）
//      —— 并用**真实的 MOD 归档**做回写往返：读出来再写一遍，读回去逐槽位字节比对必须完全一致。
//      这条最有说服力：说明我们的写入器和生态里那个写入器是同一套格式。
//   ② 工程数据（JSON）往返：字帧/简谱/八度点/关键帧/调性/歌词一个字不差。
//   ③ 端到端：造一个工程 → 导出 .rachel → 打开它 → 音频与打轴数据都回来了（含"只有我们能开的文件"的报错）。
//
// 【不依赖那个 400MB 素材】状态用 TestAudio.syntheticState()；真实归档用 TestMods（有 1201/1252 就跑）。
// ============================================
package tuner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tuner.app.TunerState
import tuner.lyrics.LyricsImportException
import tuner.lyrics.RachelArchive
import tuner.lyrics.RachelMedia
import tuner.lyrics.RachelPackager
import tuner.lyrics.RachelSlots
import tuner.model.CharFrame
import tuner.model.PitchKeyframe
import tuner.model.TunerFile
import tuner.model.TunerSettingsDto
import java.io.File

class RachelSaveTest {

    private fun tmp(name: String): File = File.createTempFile(name, ".rachel").also { it.delete() }

    // ============================================================
    // 【一】归档读写互逆（纯字节层面）
    // ============================================================
    @Test
    fun archiveRoundTripIsByteExactIncludingChunkPadding() {
        // 三个尺寸刻意踩边界：小于一块 / 正好一块（填充规则最容易写错的那一档）/ 跨块带余数
        val sizes = listOf(10, 65536, 65537, 200_000)
        val slots = LinkedHashMap<String, ByteArray>()
        sizes.forEachIndexed { i, n ->
            val b = ByteArray(n) { idx -> ((idx * 31 + i) and 0xFF).toByte() }
            slots["slot$i"] = b
        }
        val out = tmp("roundtrip")
        RachelArchive.write(out, listOf(RachelMedia("test-id", slots)))
        val back = RachelArchive.read(out).single()
        assertEquals("test-id", back.id)
        assertEquals(slots.keys, back.slots.keys, "槽位名要对得上")
        for ((k, v) in slots) {
            assertEquals(v.size, back.slots[k]!!.size, "槽位 $k 的长度")
            assertTrue(v.contentEquals(back.slots[k]!!), "槽位 $k 的字节必须完全一致")
        }
        // 文件总长也要能被公式解释：4+4+4 + (4+len(info)) + 每个槽位 (4+len(slot)+4+data+pad)
        println("[存档] $sizes → 文件 ${out.length()} 字节，往返完全一致")
        out.delete()
    }

    @Test
    fun emptySlotIsRejectedInsteadOfWritingABrokenFile() {
        // 协议要求 dataLength > 0；空槽位必须明确报错，而不是写一个读不回来的文件
        val out = tmp("empty")
        assertFailsWith<IllegalArgumentException> {
            RachelArchive.write(out, listOf(RachelMedia("x", mapOf("audio" to ByteArray(0)))))
        }
    }

    // ============================================================
    // 【二】真实 MOD 归档回写往返（有素材才跑）
    //   读 1201 的 base.rachel（含 61MB 原曲）→ 写一遍 → 读回来逐槽位比对
    // ============================================================
    @Test
    fun realModArchiveSurvivesARewrite() {
        val dir = TestMods.dir("1201")
        if (dir == null) { println("[存档] 本机没有 MOD 1201，跳过真实归档回写"); return }
        val base = File(dir, "base.rachel")
        if (!base.isFile) { println("[存档] 1201 没有 base.rachel，跳过"); return }
        val original = RachelArchive.read(base)
        val out = tmp("rewrite-1201")
        val t0 = System.currentTimeMillis()
        RachelArchive.write(out, original)
        val back = RachelArchive.read(out)
        val cost = System.currentTimeMillis() - t0
        assertEquals(original.size, back.size, "媒体数量")
        for ((mi, m) in original.withIndex()) {
            assertEquals(m.id, back[mi].id, "媒体 id")
            assertEquals(m.slots.keys, back[mi].slots.keys, "槽位集合")
            for ((slot, bytes) in m.slots) {
                assertTrue(bytes.contentEquals(back[mi].slots[slot]!!), "槽位 $slot 字节必须一致（${bytes.size} 字节）")
            }
            println("[存档] 回写往返 OK：media=${m.id} 槽位=${m.slots.keys} 各 ${m.slots.values.sumOf { it.size } / 1048576}MB，耗时 ${cost}ms")
        }
        out.delete()
    }

    // ============================================================
    // 【三】工程数据 JSON 往返
    // ============================================================
    @Test
    fun projectJsonRoundTripKeepsEveryEditableThing() {
        val s = TestAudio.syntheticState()
        s.applyLyrics("一二三四五")
        s.placeCharAt(40_000L)
        s.resizeChar(0, "end", 80_000L)
        s.selectChar(0)
        s.setJianpu(5)
        s.changeJianpuOctave(1)
        s.placeCharAt(200_000L)
        s.selectChar(1)
        s.setJianpu(0)
        s.addKeyframeAt(120_000L)
        s.selectKeyframe(0)
        s.changeKeyframe(-2)
        s.setKey(5)                                   // F 调

        val dto = TunerFile.toDto(s.project, TunerSettingsDto(octave = s.octave, displayThreshold = s.spectrogramThreshold))
        val text = TunerFile.encode(dto)
        val back = TunerFile.decode(text)
        val p = TunerFile.toProject(back)

        assertEquals(s.project.sampleRate, p.sampleRate)
        assertEquals(s.project.totalFrames, p.totalFrames)
        assertEquals(s.project.key, p.key, "调性")
        assertEquals(s.project.chars.size, p.chars.size, "字帧数")
        for (i in s.project.chars.indices) {
            assertEquals(s.project.chars[i].startFrame, p.chars[i].startFrame, "第 $i 个字帧的起始帧")
            assertEquals(s.project.chars[i].endFrame, p.chars[i].endFrame, "第 $i 个字帧的结束帧")
            assertEquals(s.project.chars[i].jianpu, p.chars[i].jianpu, "第 $i 个字帧的简谱")
            assertEquals(s.project.chars[i].jianpuOctave, p.chars[i].jianpuOctave, "第 $i 个字帧的八度点")
        }
        assertEquals(s.project.keyframes.size, p.keyframes.size, "关键帧数")
        assertEquals(s.project.keyframes[0].frame, p.keyframes[0].frame)
        assertEquals(s.project.keyframes[0].semitone, p.keyframes[0].semitone, "变调半音")
        assertEquals(s.project.lyricChars.map { it.text }, p.lyricChars.map { it.text }, "歌词的字")
        assertEquals(s.project.lyricChars.map { it.noteSlots }, p.lyricChars.map { it.noteSlots }, "一字多音的槽数")
        assertEquals(s.octave, back.settings.octave, "钢琴窗八度")
        println("[存档] 工程 JSON 往返 OK：${s.project.chars.size} 字帧 / ${s.project.keyframes.size} 关键帧 / 调性 ${p.key} / ${text.length} 字节")
    }

    @Test
    fun incompleteProjectJsonIsRejectedWithAReadableError() {
        assertFailsWith<IllegalArgumentException> {
            TunerFile.toProject(tuner.model.TunerFileDto(sampleRate = 0, totalFrames = 0, key = 0, chars = emptyList(), keyframes = emptyList(), lyricChars = emptyList()))
        }
    }

    // ============================================================
    // 【四】端到端：导出 .rachel → 打开它 → 音频与打轴数据都回来
    // ============================================================
    @Test
    fun exportThenOpenRestoresAudioAndTuning() {
        val s = TestAudio.syntheticState(seconds = 10)
        s.applyLyrics("存档测试")
        s.placeCharAt(40_000L)
        s.selectChar(0)
        s.setJianpu(3)
        s.placeCharAt(160_000L)
        s.selectChar(1)
        s.setJianpu(6)
        s.changeJianpuOctave(-1)
        s.setKey(7)

        // 造一份"媒体来源"：把合成音频写成 WAV 当作 audio 槽位
        // （真实使用里这个文件来自 MOD 目录，或上一个 .rachel 解出来的临时文件）
        val synthWav = File.createTempFile("tuner-synth", ".wav")
        synthWav.deleteOnExit()
        // 用状态里的音频重写一份 WAV（保证和工程的时间轴一致）
        val frames = s.project.totalFrames.toInt()
        val pcm = ShortArray(frames * 2)
        for (i in 0 until frames) {                 // 220Hz 轻正弦（内容和 syntheticState 一致即可）
            val v = (kotlin.math.sin(2.0 * Math.PI * 220.0 * i / s.project.sampleRate) * 3000).toInt().toShort()
            pcm[i * 2] = v; pcm[i * 2 + 1] = v
        }
        tuner.audio.WavWriter.write(synthWav, pcm, s.project.sampleRate, 2)

        val out = tmp("exported")
        val dto = TunerFile.toDto(s.project, TunerSettingsDto(octave = s.octave, displayThreshold = s.spectrogramThreshold), songId = "1201", songName = "测试歌")
        RachelPackager.packFromProject(
            mediaId = "1201", info = "{}",
            mediaFiles = mapOf(RachelSlots.AUDIO to synthWav, RachelSlots.CONFIG to configJson()),
            tunerDto = dto, tunerProject = s.project, lyricsText = "存档测试", out = out,
        )
        println("[存档] 导出 → ${out.name}（${out.length() / 1024}KB），槽位=${RachelArchive.read(out).single().slots.keys}")

        // 打开它
        val tempDir = File(System.getProperty("java.io.tmpdir"), "tuner-open-test").apply { mkdirs() }
        val opened = RachelPackager.open(out, tempDir)
        assertEquals("1201", opened.mediaId)
        assertEquals("测试歌", opened.tuner.songName)
        val restored = TunerFile.toProject(opened.tuner)
        assertEquals(s.project.key, restored.key, "调性")
        assertEquals(s.project.chars.size, restored.chars.size, "字帧数")
        assertEquals(s.project.chars.map { it.startFrame }, restored.chars.map { it.startFrame }, "每个字打在哪一帧")
        assertEquals(s.project.chars.map { it.jianpu }, restored.chars.map { it.jianpu }, "简谱")
        assertEquals(s.project.chars.map { it.jianpuOctave }, restored.chars.map { it.jianpuOctave }, "八度点")
        assertTrue(opened.mediaFiles.containsKey(RachelSlots.AUDIO), "音频槽位要落成文件（解码器要用）")
        assertEquals(synthWav.length(), opened.mediaFiles[RachelSlots.AUDIO]!!.length(), "音频字节数应一致")
        // 打开出来的音频能被解码器认出来
        val loadedAudio = tuner.audio.loadAudio(opened.mediaFiles[RachelSlots.AUDIO]!!)
        assertEquals(frames.toLong(), loadedAudio.frames, "解码回来的帧数要和工程的时间轴一致")
        println("[存档] 打开 → 音频 ${loadedAudio.frames} 帧 / ${restored.chars.size} 字帧，全部还原")

        out.delete(); synthWav.delete()
    }

    @Test
    fun openingAFileWithoutOurSlotExplainsWhatToDoInstead() {
        // 只有媒体、没有 `tuner` 槽位（比如别人的归档）→ 必须给一句能照做的话，而不是崩
        val out = tmp("no-tuner-slot")
        RachelArchive.write(out, listOf(RachelMedia("1201", mapOf(RachelSlots.AUDIO to ByteArray(64) { 1 }))))
        val e = assertFailsWith<LyricsImportException> {
            RachelPackager.open(out, File(System.getProperty("java.io.tmpdir"), "tuner-open-test"))
        }
        assertTrue(e.message!!.contains("导出为 .rachel"), "报错要告诉用户下一步怎么做：${e.message}")
        out.delete()
    }

    // ============================================================
    // 【五】导出的文件里，媒体槽位是"原 MOD 的超集"（不是只塞我们自己的数据）
    // ============================================================
    @Test
    fun exportedArchiveKeepsTheOriginalMediaSlots() {
        val dir = TestMods.dir("1252")
        if (dir == null) { println("[存档] 本机没有 MOD 1252，跳过导出测试"); return }
        val out = tmp("pack-1252")
        val t0 = System.currentTimeMillis()
        val dto = tuner.model.TunerFileDto(
            sampleRate = 40_000, totalFrames = 1_000_000, key = 0,
            chars = listOf(tuner.model.TunerCharDto(1000, 2000, jianpu = 1)),
            keyframes = emptyList(), lyricChars = emptyList(),
            songId = "1252", songName = "测试",
        )
        RachelPackager.packFromDir(dir, "1252", dto, tuner.model.TunerProject(40_000, 1_000_000), lyricsText = null, out = out)
        val cost = System.currentTimeMillis() - t0
        val media = RachelArchive.read(out).single()
        println("[存档] 从 1252 导出：${out.length() / 1048576}MB，耗时 ${cost}ms，槽位=${media.slots.keys}")
        assertTrue(media.slots.containsKey(RachelSlots.AUDIO), "原曲要在（audio）")
        assertTrue(media.slots.containsKey(RachelSlots.TUNER), "我们的打轴数据要在（tuner）")
        assertTrue(media.slots.containsKey(RachelSlots.CONFIG), "config 要原样保留")
        assertTrue(media.slots.containsKey(RachelSlots.LYRICS), "lyrics 要原样保留")
        assertTrue(!media.slots.containsKey("video"), "video 几十 MB 且打轴用不到，不装进工程文件")
        // config/lyrics 的字节要与原 MOD 一致（原样保留，不是重新生成）
        val configOnDisk = File(dir, "config.rachelres")
        if (configOnDisk.isFile) {
            assertTrue(configOnDisk.readBytes().contentEquals(media.slots[RachelSlots.CONFIG]!!), "config 必须原样保留")
        }
        out.delete()
    }

    // 【造一份 config JSON】用最小形状即可（打包只当字节搬运，不解析它）
    private fun configJson(): File {
        val f = File.createTempFile("tuner-config", ".json")
        f.deleteOnExit()
        f.writeText("""{"version":"1.0","id":"1201","name":"测试歌","singer":"测试"}""")
        return f
    }

    // ============================================================
    // 【六】状态层流程（用户口述的那条路）：MOD 只能导入 → 第一次必须导出 → 之后保存到那个文件
    // ============================================================
    @Test
    fun saveIsRefusedUntilExportedThenSavesInPlace() {
        val s = openedAudioState(seconds = 5)
        s.applyLyrics("存档")
        s.placeCharAt(40_000L)
        s.selectChar(0)
        s.setJianpu(2)

        // ① 还没导出 → 保存要被拒绝，并告诉用户下一步怎么做（绝不往 MOD 目录写）
        assertNull(s.currentArchive, "刚导入时不该有工程文件")
        assertFalse(s.saveRachel(), "没有工程文件时保存应当失败")
        assertTrue(s.statusMessage.contains("导出"), "状态栏要提示先导出：${s.statusMessage}")

        // ② 导出 → 成为保存目标
        val out = tmp("flow")
        assertTrue(s.exportAsRachel(out), "导出应当成功：${s.statusMessage}")
        assertEquals(out, s.currentArchive)
        assertFalse(s.archiveDirty, "刚导出完 = 与文件一致")

        // ③ 改一笔 → 变脏 → ⌘S 保存（写回同一个文件）
        s.selectChar(0)
        s.setJianpu(7)
        assertTrue(s.archiveDirty, "编辑之后要标记未保存")
        assertTrue(s.saveRachel(), "保存应当成功：${s.statusMessage}")
        assertFalse(s.archiveDirty, "保存完 = 又干净了")

        // ④ 文件里现在是最新数据
        val opened = RachelPackager.open(out, File(System.getProperty("java.io.tmpdir"), "tuner-open-test"))
        assertEquals(7, opened.tuner.chars[0].jianpu, "★ 保存后的文件里应是最新的简谱")
        assertEquals(40_000L, opened.tuner.chars[0].startFrame, "打轴位置")
        println("[存档] 流程 OK：未导出时拒绝保存 → 导出 → 改一笔 → ⌘S 写回 → 文件里是最新数据")
        out.delete()
    }

    @Test
    fun asOpenRachelLoadsAudioAndTuningBack() {
        // 真的走一遍"打开 .rachel"（异步：解码 + 装工程），确认界面状态回来了
        val s = openedAudioState(seconds = 5)
        s.applyLyrics("重开")
        s.placeCharAt(60_000L)
        s.selectChar(0)
        s.setJianpu(4)
        s.setKey(9)
        val out = tmp("reopen")
        assertTrue(s.exportAsRachel(out), s.statusMessage)

        val s2 = TunerState()                              // 另一个干净状态，模拟"重新打开程序"
        s2.openRachel(out.absolutePath)
        val t0 = System.currentTimeMillis()
        while (s2.currentArchive == null && System.currentTimeMillis() - t0 < 20_000) Thread.sleep(50)
        assertEquals(out, s2.currentArchive, "打开后 currentArchive 应指向它：${s2.statusMessage}")
        assertEquals(1, s2.project.chars.size, "字帧数要回来")
        assertEquals(4, s2.project.chars[0].jianpu, "简谱要回来")
        assertEquals(9, s2.project.key, "调性要回来")
        assertFalse(s2.archiveDirty, "刚打开 = 未修改")
        assertTrue(s2.audio != null, "音频也要装好（文件自带）")
        println("[存档] 打开 OK：${s2.statusMessage}")
        out.delete()
    }

    // ============================================================
    // 【七】键盘入口：⌘/Ctrl+S 保存，⇧⌘S 导出为…
    // ============================================================
    @Test
    fun primarySSavesAndShiftSOpensTheExportDialog() {
        val s = openedAudioState(seconds = 5)
        s.applyLyrics("存")
        s.placeCharAt(40_000L)
        val out = tmp("keysave")
        s.exportAsRachel(out)

        // 改一笔 → ⌘S 应当被消费且写回文件
        s.selectChar(0)
        s.setJianpu(1)
        assertTrue(
            tuner.app.handleKeyEvent(s, lyricsFocused = false, event = TestModifiers.primaryKey(androidx.compose.ui.input.key.Key.S)),
            "${TestModifiers.primaryName}+S 是我们的保存键",
        )
        assertFalse(
            s.archiveDirty,
            "⌘S 之后应当是干净的（状态栏：${s.statusMessage} · 保存目标=${s.currentArchive}）",
        )
        val opened = RachelPackager.open(out, File(System.getProperty("java.io.tmpdir"), "tuner-open-test"))
        assertEquals(1, opened.tuner.chars[0].jianpu, "⌘S 真的写进了文件")

        // ⇧⌘S → 走界面登记的"导出为…"回调（而不是直接保存）
        var dialogCalled = false
        s.exportDialog = { dialogCalled = true }
        assertTrue(
            tuner.app.handleKeyEvent(
                s, lyricsFocused = false,
                event = TestModifiers.primaryKey(androidx.compose.ui.input.key.Key.S, shift = true),
            ),
            "⇧${TestModifiers.primaryName}+S 也要被消费",
        )
        assertTrue(dialogCalled, "⇧⌘S 应当弹出/触发导出对话框")
        out.delete()
    }


    // ============================================================
    // 【走真实路径的状态】`openAudio(路径)` → 解码 → 装状态。
    // 【为什么不用 TestAudio.syntheticState()】那条路直接 installAudio，状态不知道"音频来源在哪"，
    // 于是导出 .rachel 时没有音频槽位（实测撞到：导出的文件打不开，报"这个 .rachel 里没有音频"）。
    // 这里走真实入口，顺便把 openAudio 里"记媒体来源"那段也验了。
    // ============================================================
    private fun openedAudioState(seconds: Int = 5): TunerState {
        val s = TunerState()
        s.openAudio(TestAudio.syntheticWav(seconds).absolutePath)
        // 【等"打开完成"的完整信号】不只是 audio != null：openAudio 的收尾块跑在 AWT 的 EDT 上
        // （Dispatchers.Main），里面还要把"保存目标/媒体来源"置好。只等 audio 的话，测试会抢在
        // 收尾块前面往下跑 —— 机器一忙（收尾块落地晚了），那块里的"新音频 → 保存目标作废"
        // 就会清掉测试刚导出的 currentArchive，⌘S 就被拒了（实测偶发过一次）。
        // isLoading = false 是收尾块的最后一步，等它 = 整个打开动作真的完了。
        val t0 = System.currentTimeMillis()
        while ((s.audio == null || s.isLoading) && System.currentTimeMillis() - t0 < 20_000) Thread.sleep(50)
        assertNotNull(s.audio, "合成音频应当能载入：${s.statusMessage}")
        assertFalse(s.isLoading, "打开动作应当已经收尾：${s.statusMessage}")
        return s
    }

    // ============================================================
    // 【八】按官方协议（rachel-ylcs/ylcs-kmp 的 ylcs-docs/docs/tool/mod.md）钉住四件事
    //   官方文档：https://github.com/rachel-ylcs/ylcs-kmp · https://rachel-ylcs.github.io/ylcs-kmp/
    // ============================================================
    @Test
    fun unknownSlotTypesAreNotPackedLikeOfficialMerge() {
        // 官方："Merge …只收集扩展名为 rachelres 且 type 已知、位于 filters 中的文件"
        val dir = File.createTempFile("moddir", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }   // also 返回 File 本身
        File(dir, "config.rachelres").writeText("{}")
        File(dir, "weird-slot.rachelres").writeBytes(ByteArray(32) { 7 })   // 未知 type
        val out = tmp("unknown-type")
        val dto = tuner.model.TunerFileDto(
            sampleRate = 40_000, totalFrames = 1_000, key = 0,
            chars = emptyList(), keyframes = emptyList(), lyricChars = emptyList(),
        )
        RachelPackager.packFromDir(dir, "1201", dto, tuner.model.TunerProject(40_000, 1_000_000), lyricsText = null, out = out)
        val slots = RachelArchive.read(out).single().slots
        assertTrue(slots.containsKey(RachelSlots.CONFIG), "已知 type 要打包")
        assertTrue(!slots.containsKey("weird-slot"), "★ 未知 type 不打包（对齐官方 Merge 的口径）")
        out.delete()
    }

    @Test
    fun mediaIdIsSanitizedLikeTheOfficialConstraint() {
        // 官方："ID 只含字母或数字，这也是跨平台路径最安全的约束"
        assertEquals("1201", RachelPackager.sanitizeMediaId("1201"))
        assertEquals("abc123", RachelPackager.sanitizeMediaId("abc-123"))
        assertEquals("abc123", RachelPackager.sanitizeMediaId("../abc/123"))   // 路径输入 → 净化
        assertEquals("lyricsTuner", RachelPackager.sanitizeMediaId("///"))      // 全非法 → 固定名
        assertEquals("lyricsTuner", RachelPackager.sanitizeMediaId(null))
    }

    @Test
    fun archiveLevelInfoIsTheOfficialModInfoShape() {
        // 官方："归档级 ModInfo 当前只有 author，默认值为'无名'"
        val out = tmp("info")
        RachelArchive.write(out, listOf(RachelMedia("1201", mapOf(RachelSlots.AUDIO to ByteArray(16) { 1 }))), """{"author":"无名"}""")
        // info 在归档里的位置：magic(4)+version(4)+mediaCount(4) 之后（二进制，别当文本读）
        val bytes = out.readBytes()
        var pos = 12
        fun readInt(): Int { val v = ((bytes[pos].toInt() and 0xFF) shl 24) or ((bytes[pos+1].toInt() and 0xFF) shl 16) or ((bytes[pos+2].toInt() and 0xFF) shl 8) or (bytes[pos+3].toInt() and 0xFF); pos += 4; return v }
        val len = readInt()
        val infoText = String(bytes, pos, len, Charsets.UTF_8)
        val info = Json.parseToJsonElement(infoText)
        assertTrue(info is JsonObject && (info as JsonObject)["author"] != null, "info 应是官方 ModInfo 形状（含 author）：$infoText")
        assertEquals("无名", ((info as JsonObject)["author"] as JsonPrimitive).content)
        out.delete()
    }

    @Test
    fun oversizedSlotIsRejectedLikeTheOfficialLimit() {
        // 官方："单资源不应接近/超过 2 GiB"——长度字段是 4 字节 Int，超了会把文件写废
        val big = ByteArray((1 shl 31) - (1 shl 20) + 1) { 0 }   // 恰好超过我们的上限
        val out = tmp("too-big")
        assertFailsWith<IllegalArgumentException> {
            RachelArchive.write(out, listOf(RachelMedia("1201", mapOf(RachelSlots.AUDIO to big))))
        }
    }


    // ============================================================
    // 【九】BASE 五项齐全 + rhyme（音游配置）必须打包（用户 2026-10-05 的要求）
    // ============================================================
    @Test
    fun exportFromPlainAudioHasAllFiveBaseSlotsPlusRhyme() {
        // 从"普通音频文件"建的工程没有 config/lyrics/record/background —— 导出时必须生成齐
        val s = openedAudioState(seconds = 8)
        s.applyLyrics(" BASE五项齐全 ")
        s.placeCharAt(40_000L)
        s.selectChar(0)
        s.setJianpu(5)
        s.placeCharAt(120_000L)
        s.selectChar(1)
        s.setJianpu(6)

        val out = tmp("base-complete")
        assertTrue(s.exportAsRachel(out), s.statusMessage)
        val media = RachelArchive.read(out).single()
        println("[存档] 导出槽位 = ${media.slots.keys}")

        // ① BASE 五项都在
        for (t in listOf("config", "audio", "record", "background", "lyrics")) {
            assertTrue(media.slots.containsKey(t), "BASE 槽位 `$t` 必须在（用户要求五项齐全）")
            assertTrue(media.slots[t]!!.isNotEmpty(), "槽位 `$t` 不能是空的（协议要求长度 > 0）")
        }
        assertTrue(media.slots.containsKey(RachelSlots.TUNER), "我们的工程数据要在（tuner）")

        // ② config 是官方 MusicInfo 形状（含 id/name/version）
        val config = Json.parseToJsonElement(media.slots["config"]!!.toString(Charsets.UTF_8))
        assertTrue(config is JsonObject, "config 应是 JSON 对象")
        val cfg = config as JsonObject
        for (k in listOf("version", "author", "id", "name", "singer", "lyricist", "composer", "album")) {
            assertTrue(cfg[k] != null, "MusicInfo.$k 必须在（官方字段全给）")
        }
        val configId = (cfg["id"] as JsonPrimitive).content
        println("[存档] config.id = $configId · state.songId = ${s.songId}")
        // 【按官方口径比】"ID 只含字母或数字" —— 所以 config 里写的是**净化后**的 ID；
        // 状态里的 songId 来自文件名（可能带连字符），两者应该只差净化
        assertEquals(
            tuner.lyrics.RachelPackager.sanitizeMediaId(s.songId), configId,
            "config 里的 ID 应是净化后的媒体 ID；config.id=$configId state.songId=${s.songId}",
        )

        // ③ lyrics 是合法 LRC（含已打轴的逐字时间）
        val lrc = media.slots["lyrics"]!!.toString(Charsets.UTF_8)
        assertTrue(lrc.contains("[ti:"), "LRC 应有标题标签")
        assertTrue(lrc.contains("[00:01.00]"), "LRC 应有已打轴的时间行（1 秒处那个字）")
        println("[存档] LRC 生成 = ${lrc.lines().take(4)}")

        // ④ record 是方形图 / background 是 9:16（官方内容约定）
        val record = javax.imageio.ImageIO.read(media.slots["record"]!!.inputStream())
        assertEquals(512, record.width, "封面应是方形")
        assertEquals(512, record.height)
        val bg = javax.imageio.ImageIO.read(media.slots["background"]!!.inputStream())
        println("[存档] background = ${bg.width}x${bg.height}（比例 ${(bg.width * 16.0 / bg.height).toString().take(5)}:16）")
        assertEquals(720, bg.width, "背景应是 9:16 的 720 宽")
        assertEquals(1280, bg.height, "背景应是 9:16 的 1280 高")

        // ⑤ rhyme 是生态音游配置的形状（id/duration/chorus/lyrics）
        val rhyme = Json.parseToJsonElement(media.slots[RachelSlots.RHYME]!!.toString(Charsets.UTF_8))
        assertTrue(rhyme is JsonObject && (rhyme as JsonObject)["lyrics"] != null, "rhyme 应含 lyrics 数组（官方形状）")
        // 而且能被我们自己的解析器读回来（= 生态能读）
        val back = tuner.lyrics.RhymeLyricsParser.parse(media.slots[RachelSlots.RHYME]!!.toString(Charsets.UTF_8))
        assertTrue(back.chars.isNotEmpty(), "rhyme 应能被解析器读回（逐字时间 + 简谱）")
        assertEquals(5, back.chars.first { it.jianpu != -1 }.jianpu, "rhyme 里应带着我们填的简谱")
        println("[存档] rhyme 往返 OK：${back.chars.size} 个音，第一个音的简谱 = ${back.chars.first { it.jianpu != -1 }.jianpu}")
        out.delete()
    }

    @Test
    fun rhymeWriterRoundTripsTheRealChart() {
        // 真实 1201 谱面 → 解析 → 用我们的 writer 写回生态格式 → 再解析 → 数据必须一致
        val dir = TestMods.dir("1201") ?: return
        val rhymeFile = File(dir, "rhyme.rachelres")
        if (!rhymeFile.isFile) { println("[存档] 本机没有 1201 的 rhyme，跳过"); return }
        val first = tuner.lyrics.RhymeLyricsParser.parse(rhymeFile.readText())
        assertTrue(first.chars.isNotEmpty())

        // 用解析结果造一个工程（字帧 = 解析出的逐字时间），再写回生态格式
        val sr = 40_000
        val project = tuner.model.TunerProject(sr, first.durationMs ?: (180_000L * sr / 1000))
        println("[存档] 原谱面里没有时间的音：${first.chars.count { !it.hasTime }} 个")
        for (c in first.chars) {
            if (!c.hasTime) continue
            val start = c.startMs!! * sr / 1000
            val end = start + (c.durationMs ?: 1L) * sr / 1000
            project.chars.add(tuner.model.CharFrame(start, end, jianpu = c.jianpu, jianpuOctave = c.octave))
        }
        val text = tuner.lyrics.RhymeLyricsWriter.serialize(
            project, first.text, first.durationMs, chorus = emptyList(), id = "1201",
        )
        val second = tuner.lyrics.RhymeLyricsParser.parse(text)

        println("[存档] 原谱面解析 ${first.chars.size} 个音；写回后再解析 ${second.chars.size} 个音")
        // 找出丢的位置：逐字对比 text，第一个不一致的下标
        for (i in 0 until minOf(first.chars.size, second.chars.size)) {
            if (first.chars[i].text != second.chars[i].text) { println("[存档] 第 $i 个字开始不一致：原=${first.chars[i].text} 新=${second.chars[i].text}"); break }
        }
        assertEquals(first.chars.size, second.chars.size, "★ 逐字数必须一致（写回后不能丢字/多字）")
        for (i in first.chars.indices) {
            assertEquals(first.chars[i].text, second.chars[i].text, "第 $i 个字的字面")
            assertEquals(first.chars[i].jianpu, second.chars[i].jianpu, "第 $i 个字的简谱")
            assertEquals(first.chars[i].octave, second.chars[i].octave, "第 $i 个字的八度点")
        }
        println("[存档] 真实谱面往返 OK：${first.chars.size} 个字/音，逐字简谱与八度点完全一致")
    }


    // ============================================================
    // 【十】关闭提示的判定（用户 2026-10-05："最重要的应该是关闭软件要有保存提示"）
    //   Swing 对话框那层没法离屏测，但"这次关闭该怎么处理"是纯函数 —— 钉住它。
    // ============================================================
    @Test
    fun closePlanFollowsTheSaveState() {
        val s = openedAudioState(seconds = 5)
        s.applyLyrics("关闭")
        s.placeCharAt(40_000L)
        // ① 还没导出 + 有改动 → 问"导出为 .rachel…"
        assertEquals(tuner.ui.CloseGuard.Plan.AskExport, tuner.ui.CloseGuard.plan(s), "没导出过 → 应提示先导出")
        // ② 导出后干净 → 直接退（不烦人）
        val out = tmp("close")
        assertTrue(s.exportAsRachel(out), s.statusMessage)
        assertEquals(tuner.ui.CloseGuard.Plan.ExitNow, tuner.ui.CloseGuard.plan(s), "刚保存完 → 不该烦人")
        // ③ 改一笔 → 问"保存并退出"
        s.selectChar(0)
        s.setJianpu(3)
        val p = tuner.ui.CloseGuard.plan(s)
        assertTrue(p is tuner.ui.CloseGuard.Plan.AskSave, "有未保存改动 → 应问保存并退出（实际 $p）")
        // ④ "保存并退出"路径：saveRachel 是同步的，存完 dirty 就清了
        assertTrue(s.saveRachel(), s.statusMessage)
        assertEquals(tuner.ui.CloseGuard.Plan.ExitNow, tuner.ui.CloseGuard.plan(s))
        out.delete()
    }

    @Test
    fun cleanCloseDoesNotPrompt() {
        // 干净时确认函数必须**直接退**（不弹窗、不写文件）—— 用假 exit 验证
        val s = openedAudioState(seconds = 5)
        s.applyLyrics("不提示")
        s.placeCharAt(40_000L)
        var exited = false
        // 还没导出 + 有改动 → 会弹窗（测试里不能弹），所以先导出再测"干净关闭"
        val out = tmp("clean")
        s.exportAsRachel(out)
        tuner.ui.CloseGuard.confirmBeforeExit(s) { exited = true }
        assertTrue(exited, "干净关闭应当直接退出（不弹窗）")
        out.delete()
    }

    // ============================================================
    // 【十一】自动保存：默认关（用户："可以设计，但是默认关闭"）
    // ============================================================
    @Test
    fun autoSaveIsOffByDefaultAndCanBeToggled() {
        val s = TestAudio.syntheticState(seconds = 5)
        assertFalse(s.autoSave, "★ 自动保存必须默认关闭（用户要求）")
        s.setAutoSave(true)
        assertTrue(s.autoSave, "开关要能打开")
        s.setAutoSave(false)
        assertFalse(s.autoSave, "开关要能关回去")
    }

}
