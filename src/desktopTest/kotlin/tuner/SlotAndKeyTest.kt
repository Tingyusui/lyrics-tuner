// SlotAndKeyTest：字帧时间槽模型 + 定调性 + 交互语义的验收测试。
// 这些点是用户逐条提的验收要求，集中在一个文件里，改坏了能一眼看出是哪条退化。
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

import tuner.app.TunerState
import tuner.model.CharFrame
import tuner.model.JIANPU_BASE_PITCH
import tuner.model.JIANPU_EMPTY
import tuner.model.KEY_C
import tuner.model.jianpuToMidiPitch
import tuner.model.keyName
import tuner.model.orderViolation
import tuner.model.parseLyrics
import tuner.model.pitchName

class SlotAndKeyTest {

    private val SR = 40_000

    private fun ms(v: Long): Long = v * SR / 1000

    private fun state(): TunerState = TestAudio.state().also { it.player?.close() }

    @Test
    fun canCreateSlotBeforeTheFirstOne() {
        val s = state()
        s.applyLyrics("一二三四")

        s.placeCharAt(ms(5000))
        assertEquals(1, s.project.chars.size)
        assertEquals(ms(5000), s.project.chars[0].startFrame)

        // 用户报障的原话场景：在【已有槽之前】建 —— 新槽要排到时间序第 0 位，原有槽被挤后但时间不变
        s.placeCharAt(ms(1000))
        assertEquals(2, s.project.chars.size, "应该能在已有的槽前面再建一个")
        assertEquals(ms(1000), s.project.chars[0].startFrame, "新建的这个排在时间序的第 0 位")
        assertEquals(ms(5000), s.project.chars[1].startFrame, "原来那个被挤到第 1 位，时间不变")
        assertNull(orderViolation(s.project.chars), "顺序不变式仍要成立（时间从前到后、不重叠）")
        assertEquals(0, s.project.selectedChar, "新建的槽应该被选中")
        println("[建槽] 在前面建成功：${s.project.chars.map { it.startFrame }}")
    }

    @Test
    fun canInsertSlotBetweenTwoSlots() {
        val s = state()
        s.applyLyrics("一二三四五")

        s.placeCharAt(ms(1000))
        s.placeCharAt(ms(9000))
        s.placeCharAt(ms(4000))

        assertEquals(3, s.project.chars.size)
        val starts = s.project.chars.map { it.startFrame }
        assertEquals(listOf(ms(1000), ms(4000), ms(9000)), starts, "必须按时间排好：1s / 4s / 9s")
        assertNull(orderViolation(s.project.chars), "插在中间之后不变式仍要成立")
        // 长度规则：非最后一个字帧，音符长度默认延伸到下一个字帧开始之前
        assertEquals(ms(9000), s.project.chars[1].endFrame, "插入中间时长度应延伸到下一个字帧开始之前")
        println("[建槽] 中间插入成功：$starts")
    }

    @Test
    fun insertingInTheMiddleShiftsLaterTextButNotTime() {
        val s = state()
        s.applyLyrics("一二三四")
        assertEquals(4, s.project.lyricCount, "先确认歌词解析出 4 个字")

        s.placeCharAt(ms(5000))
        s.placeCharAt(ms(9000))
        assertEquals("一", s.project.lyricTextAt(0))
        assertEquals("二", s.project.lyricTextAt(1))

        // ★ 坑：文字与字帧不绑定，文字是按槽下标实时取的 —— 中间插一个槽，
        // 它后面的槽下标整体 +1 → 显示的字整体后移一位，而时间是"删中间一个后面整体前移"的镜像：一个字节都不动
        s.placeCharAt(ms(1000))
        assertEquals("一", s.project.lyricTextAt(0), "新槽接上了歌词第 1 个字")
        assertEquals("二", s.project.lyricTextAt(1), "原来 5s 那个槽现在显示第 2 个字")
        assertEquals("三", s.project.lyricTextAt(2), "原来 9s 那个槽现在显示第 3 个字")
        assertEquals(ms(5000), s.project.chars[1].startFrame, "5s 那个槽的时间没变")
        assertEquals(ms(9000), s.project.chars[2].startFrame, "9s 那个槽的时间没变")
        println("[建槽] 插入后文字按下标实时后移，时间不动")
    }

    @Test
    fun refusesWhenGapIsTooSmall() {
        val s = state()
        s.placeCharAt(ms(5000))
        s.placeCharAt(ms(5300))
        assertEquals(2, s.project.chars.size)
        val before = s.project.chars.map { it.startFrame }

        // 缝隙塞不下就拒绝：硬塞会破坏"时间从前到后"
        s.placeCharAt(ms(5150))
        assertEquals(2, s.project.chars.size, "没有空隙时【不许】硬塞第三个槽")
        assertEquals(before, s.project.chars.map { it.startFrame }, "已有的槽一个都不许动")
        assertTrue(
            s.statusMessage.contains("放不下"),
            "状态栏要说清楚为什么没建（现在是：${s.statusMessage}）",
        )
        assertNull(orderViolation(s.project.chars), "拒绝之后不变式当然仍要成立")
        println("[建槽] 缝隙不足时安全拒绝：${s.statusMessage}")
    }

    @Test
    fun pauseJumpsPlayheadToSelectedSlot() {
        val s = state()
        s.applyLyrics("一二三四")
        s.placeCharAt(ms(1000))
        s.placeCharAt(ms(6000))
        s.placeCharAt(ms(11000))
        s.selectChar(1)

        s.seek(ms(20000))
        assertEquals(ms(20000), s.position, "seek 应立刻生效（暂停状态下也要能动）")

        s.playPause()
        assertTrue(s.isPlaying, "应进入播放中")
        s.playPause()

        assertEquals(
            s.project.chars[1].startFrame, s.position,
            "★ 暂停后播放条应回到【选中字帧】的起点（用户要求）",
        )
        assertTrue(
            s.statusMessage.contains("回到选中的第 2 个字帧"),
            "状态栏要说清楚播放条为什么跑了（现在是：${s.statusMessage}）",
        )
        println("[暂停回位] position=${s.position} 选中槽起点=${s.project.chars[1].startFrame}")
    }

    @Test
    fun pauseKeepsPositionWhenSelectionIsUnusable() {
        val s = state()
        s.applyLyrics("一二三")
        s.placeCharAt(ms(1000))

        // 没有选中字帧时，暂停不该挪播放条
        s.selectChar(null)
        s.seek(ms(20000))
        s.playPause(); s.playPause()
        assertEquals(ms(20000), s.position, "没有选中字帧时，暂停不该挪播放条")

        // 没打轴的槽 startFrame = -1，跳过去会飞到曲首，必须挡住
        s.project.chars.add(CharFrame(-1L, -1L))
        s.selectChar(s.project.chars.size - 1)
        s.seek(ms(20000))
        s.playPause(); s.playPause()
        assertEquals(ms(20000), s.position, "★ 选中的是没打轴的槽（-1）时不许跳，否则会飞到曲首")
        println("[暂停回位] 无选中/未打轴两种情形都不动播放条")
    }

    @Test
    fun seekWorksBothWhilePlayingAndWhilePaused() {
        val s = state()
        s.applyLyrics("一二三")
        s.placeCharAt(ms(1000))

        s.seek(ms(3000))
        assertEquals(ms(3000), s.position, "暂停中 seek 要立刻改播放条")

        s.playPause()
        assertTrue(s.isPlaying)
        s.seek(ms(12000))
        assertEquals(ms(12000), s.position, "播放中 seek 同样要立刻改播放条")
        s.playPause()
        assertTrue(!s.isPlaying)
        println("[定位] 播放中/暂停中 seek 都生效")
    }

    @Test
    fun pianoRollBlocksAreDerivedFromSlots() {
        val s = state()
        s.applyLyrics("一二三四")
        s.placeCharAt(ms(1000))
        s.placeCharAt(ms(3000))
        s.placeCharAt(ms(5000))
        s.placeCharAt(ms(7000))

        s.selectChar(0); s.setJianpu(1)
        s.selectChar(1); s.setJianpu(3)
        s.selectChar(2); s.setJianpu(5)
        s.selectChar(3); s.setJianpu(0)

        // 一个槽 = 一个块：块的音高与时间全来自那个槽的简谱（0 = 休止符，换算不出音高）
        val pitches = s.project.chars.map { jianpuToMidiPitch(it.jianpu, it.jianpuOctave, s.project.key) }
        assertEquals(listOf(60, 64, 67, null), pitches, "块的音高必须就是各槽简谱换算出来的音高")

        assertEquals(ms(1000), s.project.chars[0].startFrame)
        assertEquals(ms(1300), s.project.chars[0].endFrame)

        assertNull(jianpuToMidiPitch(0, 0, s.project.key), "休止符（0）必须是 null，不能发声")
        assertNull(jianpuToMidiPitch(-1, 0, s.project.key), "没填（-1）也必须是 null")
        println("[绑定] 槽的简谱 → 绝对音高：$pitches")
    }

    @Test
    fun keySignatureMapsJianpuToDifferentPitches() {
        val s = state()
        assertEquals(KEY_C, s.project.key, "默认必须是 C 调")
        assertEquals("C", keyName(s.project.key))

        val expected = mapOf(
            0 to 60,    // C  调 → C4  = 60
            1 to 61,    // C# 调 → C#4 = 61
            6 to 66,    // Gb 调（= F#）→ F#4 = 66
            9 to 69,    // A  调 → A4  = 69
            5 to 65,    // F  调 → F4  = 65
        )
        for ((k, pitch) in expected) {
            s.setKey(k)
            assertEquals(k, s.project.key, "setKey($k) 之后调性应该是 $k")
            assertEquals(
                pitch, jianpuToMidiPitch(1, 0, s.project.key),
                "简谱 1 在 ${keyName(k)} 调下应换算成 MIDI $pitch",
            )
        }

        // 同一个简谱换调后音高必须不同 —— 这就是"定调性"的实际作用
        s.setKey(0)
        val inC = jianpuToMidiPitch(5, 0, s.project.key)
        s.setKey(9)
        val inA = jianpuToMidiPitch(5, 0, s.project.key)
        assertNotEquals(inC, inA, "换调之后同一个简谱的音高必须变（否则定调性没起作用）")
        println("[定调] 简谱 5：C 调=$inC，A 调=$inA")
    }

    @Test
    fun setKeyClampsAnyInteger() {
        val s = state()
        s.setKey(-7)
        assertEquals(5, s.project.key, "-7 mod 12 应该是 5")
        s.setKey(999)
        assertEquals(3, s.project.key, "999 mod 12 应该是 3")
        s.setKey(12)
        assertEquals(0, s.project.key, "12 mod 12 应该是 0（又回到 C 调）")
        // 调性没变时不该触发重画（界面不用重画）
        val rev = s.editRevision
        s.setKey(0)
        assertEquals(rev, s.editRevision, "调性没变时不该触发重画")
        println("[定调] 负数/超大/重复点击全部安全")
    }

    @Test
    fun pianoRollShowsAbsolutePitchNamesInAnyKey() {
        // 钢琴窗行名 = 绝对音高（A 调下的 1 要显示 "A4"），不是简谱数字；换调时行名跟着换
        val a4 = jianpuToMidiPitch(1, 0, 9)!!
        assertEquals(69, a4)
        assertEquals("A4", pitchName(a4), "A 调下简谱 1 的行名必须是绝对音高 A4")

        // 66 号音既能叫 F#4 也能叫 Gb4；pitchName 统一用降号写法，和调性 chip 上写的 "Gb" 一致
        val gb4 = jianpuToMidiPitch(1, 0, 6)!!
        assertEquals(66, gb4)
        assertEquals("Gb4", pitchName(gb4), "Gb 调下简谱 1 的行名必须是绝对音高（MIDI 66）")

        assertEquals(72, jianpuToMidiPitch(1, 1, 0), "C 调 + 上八度点 → C5 = 72")
        assertEquals(48, jianpuToMidiPitch(1, -1, 0), "C 调 + 下八度点 → C3 = 48")
        assertEquals(60, JIANPU_BASE_PITCH, "简谱基准音高 = 中央 C = MIDI 60")
        println("[绝对音高] A 调 1 → ${pitchName(a4)}，Gb 调 1 → ${pitchName(gb4)}")
    }

    @Test
    fun windowAndFontScaleMatchTheRequest() {
        // 审美需求没法用像素断言证明好看，但可以把具体数值钉住：谁把窗口改回 900 高、字号改回 11sp，这里就红
        assertEquals(1920, Constants.WINDOW_WIDTH)
        assertEquals(1080, Constants.WINDOW_HEIGHT)
        assertEquals(300, Constants.PIANO_HEIGHT)
        assertTrue(Constants.PIANO_HEIGHT / 24 >= 12, "两个八度 24 行，每行至少 12dp 才看得清音名")

        // 字号：每一项都比原值（10/11/12/13/14）大 2
        assertEquals(12f, tuner.ui.Font.tiny.value)
        assertEquals(13f, tuner.ui.Font.small.value)
        assertEquals(14f, tuner.ui.Font.normal.value)
        assertEquals(15f, tuner.ui.Font.body.value)
        assertEquals(16f, tuner.ui.Font.title.value)

        assertTrue(tuner.ui.Font.scaled(40).value > 40f, "装字的行高必须跟着放大，否则大字被裁掉")
        assertEquals(40f * tuner.ui.Font.SCALE, tuner.ui.Font.scaled(40).value)
        println("[版式] 窗口 ${Constants.WINDOW_WIDTH}x${Constants.WINDOW_HEIGHT}，" +
            "缩放系数 ${tuner.ui.Font.SCALE}，钢琴窗 ${Constants.PIANO_HEIGHT}dp")
    }

    @Test
    fun windowSizeIsClampedIntoTheScreen() {
        // 写死 1920×1080 的还原尺寸/最小尺寸，在 1366×768 笔记本上会生成比屏幕还大的窗口
        // （标题栏够不着 → 只能强杀进程）；本工程要求全平台通用，所以尺寸必须过 fitToScreen。
        // 真开窗口最大化要真屏幕，属于冒烟项。大屏保持设计基准（最大化是启动行为，不该改基准）。
        assertEquals(1920, Constants.fitToScreen(1920, 2560), "屏幕比设计基准大 → 保持设计基准")
        assertEquals(1080, Constants.fitToScreen(1080, 1440), "同上（高）")
        assertEquals(1366, Constants.fitToScreen(1920, 1366), "屏幕比设计基准小 → 夹到屏幕宽")
        assertEquals(728, Constants.fitToScreen(800, 728), "同上（高，工作区已扣掉任务栏）")
        // 拿不到屏幕信息（headless）时原样返回，不许把窗口搞成 0dp
        assertEquals(1920, Constants.fitToScreen(1920, 0), "问不到屏幕 → 退回设计基准")
        assertEquals(800, Constants.fitToScreen(800, -1), "负数同样按'问不到'处理")
        assertTrue(Constants.fitToScreen(1200, 1) >= 1, "夹取结果至少 1dp")
        println("[版式] 屏幕夹取：1920 在 2560 屏 → ${Constants.fitToScreen(1920, 2560)}、" +
            "在 1366 屏 → ${Constants.fitToScreen(1920, 1366)}")
    }

    @Test
    fun transposeAllOctavesMovesEveryFilledFrame() {
        val s = state()
        try {
            s.applyLyrics("四个字啊")
            s.placeCharAt(40_000L)
            s.placeCharAt(80_000L)
            s.placeCharAt(120_000L)
            s.placeCharAt(160_000L)
            // 构造条件：前三个填括号里的八度点、第四个不填（没有八度点）
            s.selectChar(0); s.setJianpu(1)
            s.selectChar(1); s.setJianpu(2)
            s.selectChar(2); s.setJianpu(3); s.changeJianpuOctave(1); s.changeJianpuOctave(1)   // +2 = 顶
            assertEquals(2, s.project.chars[2].jianpuOctave, "构造条件：第 3 个字已到 +2")
            assertEquals(JIANPU_EMPTY, s.project.chars[3].jianpu, "构造条件：第 4 个字没填简谱")

            // 所有填了简谱的槽八度点同时 ±1；没填/已到 ±2 的跳过并报数
            s.transposeAllOctaves(1)
            println("[整体八度] ${s.statusMessage}")
            assertEquals(1, s.project.chars[0].jianpuOctave, "★ 第 1 个字 0 → +1")
            assertEquals(1, s.project.chars[1].jianpuOctave, "★ 第 2 个字 0 → +1")
            assertEquals(2, s.project.chars[2].jianpuOctave, "已到 +2 的字不再加（不许越界）")
            assertEquals(JIANPU_EMPTY, s.project.chars[3].jianpu, "没填简谱的字帧跳过")
            assertTrue(s.statusMessage.contains("整体八度+1") && s.statusMessage.contains("已移 2 个"), "状态栏要报移了几个：${s.statusMessage}")

            // 八度偏移 ≠ 改数字：−1 从 +2 回到 +1，简谱数字本身不变
            s.transposeAllOctaves(-1)
            assertEquals(0, s.project.chars[0].jianpuOctave, "★ −1 回到 0")
            assertEquals(1, s.project.chars[2].jianpuOctave, "+2 → +1")
            assertEquals(1, s.project.chars[0].jianpu, "八度偏移不改简谱数字")
            s.player?.close()
        } catch (e: Throwable) {
            throw e
        }
    }

    @Test
    fun previewSoundRespectsKeySignature() {
        val s = state()
        val synth = s.noteSynth
        if (!synth.available) {
            println("[调性试听] 本机没合成器，跳过")
            return
        }
        s.applyLyrics("调")
        s.placeCharAt(ms(1000))

        // ★ 坑：简谱是首调（1 2 3… 只是音级，本身不含绝对音高），必须"主音(调性) + 音级 + 八度点"一起算。
        // 试听这条路曾漏传调性、静默按 C 调算 —— 钢琴窗是对的，只看界面看不出来，一听就露馅。
        // 这里直接断言合成器实际收到的音高。
        s.setKey(9)
        s.selectChar(0)
        s.setJianpu(1)
        assertEquals(69, synth.lastNoteOnPitch, "A 调填 1，试听必须是 A4(69) —— 漏调性就会响成 C4(60)")
        s.changeJianpuOctave(1)
        assertEquals(81, synth.lastNoteOnPitch, "A 调 1 加高八度点 = A5(81)")
        s.changeJianpuOctave(-2)
        assertEquals(57, synth.lastNoteOnPitch, "A 调 1 加低八度点 = A3(57)")

        s.setKey(5)
        s.changeJianpuOctave(1)
        s.setJianpu(1)
        assertEquals(65, synth.lastNoteOnPitch, "F 调填 1，试听必须是 F4(65)")
        s.changeJianpuOctave(1)
        assertEquals(77, synth.lastNoteOnPitch, "F 调 1 加高八度点 = F5(77)")

        s.changeJianpuOctave(-1)
        s.setKey(6)
        s.setJianpu(5)
        assertEquals(73, synth.lastNoteOnPitch, "Gb 调填 5，试听必须是 Db5(73)")
        println("[调性试听] A/F/Gb 调的试听音高都对上了（合成器实际收到的音高）")
    }

    @Test
    fun playbackTriggersKeyShiftedPitch() {
        val s = state()
        val synth = s.noteSynth
        if (!synth.available) {
            println("[调性播放] 本机没合成器，跳过")
            return
        }
        s.applyLyrics("调")
        s.placeCharAt(ms(1000))
        s.setKey(9)
        s.selectChar(0)
        s.setJianpu(1)                                 // 1 = A4 = 69
        val slot = s.project.chars[0]

        // 播放线扫过填了简谱的槽时发出的 noteOn 音高同样要含调性偏移；显式等待，别赌时序
        s.seek(slot.startFrame - ms(300))
        s.playPause()
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 1200) { s.tick(); Thread.sleep(16) }
        s.playPause()
        println("[调性播放] A 调 1 触发出来的音高 = ${synth.lastNoteOnPitch}（期望 69）")
        assertEquals(69, synth.lastNoteOnPitch, "播放线扫过 A 调的 1，必须触发 A4(69)")
    }

    @Test
    fun lyricsAndSlotsAreIndependent() {
        val s = state()
        // 连字符是延音线、本身不是字：只让上一个字多占几个槽。
        // 所以"啊——嗯"是 2 个字：啊（1 + 2 个连字符 = 3 个槽）+ 嗯（1 个槽）。
        s.applyLyrics("啊——嗯")
        assertEquals(2, s.project.lyricCount, "连字符不产生新字，所以是 2 个字")
        assertEquals(3, s.project.lyricSlotsAt(0), "「啊——」= 1 + 2 个连字符 = 3 个音符槽")
        assertEquals(1, s.project.lyricSlotsAt(1), "「嗯」占 1 个槽")
        assertEquals(0, s.project.chars.size, "解析歌词【不许】产生任何时间槽")

        // 歌词解析 ↔ 时间槽彻底分开：改歌词不许动时间槽，删槽也不许动歌词
        s.placeCharAt(ms(1000))
        s.placeCharAt(ms(2000))
        val slotsBefore = s.project.chars.map { it.startFrame }
        s.applyLyrics("完全不同的歌词内容")
        assertEquals(slotsBefore, s.project.chars.map { it.startFrame }, "改歌词不许动时间槽")
        assertEquals(9, s.project.lyricCount, "「完全不同的歌词内容」= 9 个字")
        s.deleteChar(0)
        assertEquals(9, s.project.lyricCount, "删槽不许改歌词")
        println("[独立] 歌词解析 ↔ 时间槽 互不影响")
    }

    @Test
    fun lyricsParserStillWorks() {
        val chars = parseLyrics("四万秋啊——\n中古汉语")
        assertEquals("四", chars.first().text)
        assertEquals(1, chars.first().noteSlots)
        assertTrue(chars.any { it.noteSlots == 3 }, "「啊——」应该占 3 个音符槽")
    }

    @Test
    fun newCharFrameLengthReachesTheNextFrame() {
        val s = state()
        run {
            s.applyLyrics("甲乙丙")
            s.placeCharAt(40_000L * 2)          // 2s：最后建的一个 → 默认 300ms
            s.placeCharAt(40_000L * 8)          // 8s：也是最后一个 → 300ms
            val firstLen = s.project.chars[0].endFrame - s.project.chars[0].startFrame
            assertEquals(tuner.Constants.msToFrames(300L, 40_000), firstLen, "最后一个字帧用默认 300ms")

            // ★ 不是最后一个字帧时，长度应延伸到下一个字帧开始之前（插到中间 → 顶到 8s 那个的起点）
            s.placeCharAt(40_000L * 4)
            val mid = s.project.chars[1]
            val next = s.project.chars[2]
            println("[默认长度] 中间帧 ${mid.startFrame}~${mid.endFrame}，下一个起点 ${next.startFrame}")
            assertEquals(next.startFrame, mid.endFrame, "★ 不是最后一个字帧时，长度应延伸到下一个字帧开始之前")
            assertNull(tuner.model.orderViolation(s.project.chars), "顺序不变式仍要成立")
        }
    }

}
