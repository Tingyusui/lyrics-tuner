// ============================================
// 【SlotAndKeyTest.kt】本轮新需求的行为测试（字帧时间槽模型 + 定调性 + 交互语义）
//
// 这个文件专门盯用户这一轮提的六件事，每件事至少一条测试：
//   ① "我应该可以在任意位置创建字帧才对，我现在无法在字帧前面创建字帧"
//   ② "alt+鼠标左键是创建字帧，鼠标单击是更改播放条位置"（播放与否都要能改）
//   ③ "暂停后如果存在选中字帧，默认把播放条重置到选中字帧处"
//   ④ "钢琴窗上的 note 和字帧是绑定的"（一个槽 = 一个块，音高来自槽的简谱）
//   ⑤ "我应该能给整首歌曲定调性，比如 C#调、Gb调、A调，默认 C调"
//   ⑥ "窗口大一些，让钢琴窗能显示两个八度；所有字体都应该大 2px，UI 对应放大"
//
// 为什么写成独立文件：这些是"用户验收点"，集中在一起，改坏了能一眼看出是哪一条退化。
// ============================================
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

    // 测试用的采样率常量：素材是 40kHz，1ms = 40 帧，读起来直观
    private val SR = 40_000

    // 毫秒 → 帧（测试里全用"秒/毫秒"想事情，换算集中在这里，避免各处写 40000/80000 这种魔数）
    private fun ms(v: Long): Long = v * SR / 1000

    private fun state(): TunerState = TestAudio.state().also { it.player?.close() }   // 不需要真出声

    // ============================================================
    // ①【任意位置建槽】在【第一个槽之前】建 —— 用户报障的原话场景
    // ============================================================
    @Test
    fun canCreateSlotBeforeTheFirstOne() {
        val s = state()
        s.applyLyrics("一二三四")

        s.placeCharAt(ms(5000))                       // 先在 5s 建一个
        assertEquals(1, s.project.chars.size)
        assertEquals(ms(5000), s.project.chars[0].startFrame)

        // ★ 关键：在它【前面】（1s）再建一个
        s.placeCharAt(ms(1000))
        assertEquals(2, s.project.chars.size, "应该能在已有的槽前面再建一个")
        assertEquals(ms(1000), s.project.chars[0].startFrame, "新建的这个排在时间序的第 0 位")
        assertEquals(ms(5000), s.project.chars[1].startFrame, "原来那个被挤到第 1 位，时间不变")
        assertNull(orderViolation(s.project.chars), "顺序不变式仍要成立（时间从前到后、不重叠）")
        // 刚建的那个自动被选中（打轴时接着就能填简谱）
        assertEquals(0, s.project.selectedChar, "新建的槽应该被选中")
        println("[建槽] 在前面建成功：${s.project.chars.map { it.startFrame }}")
    }

    // ============================================================
    // ①【任意位置建槽】插在两个字帧【中间】
    // ============================================================
    @Test
    fun canInsertSlotBetweenTwoSlots() {
        val s = state()
        s.applyLyrics("一二三四五")

        s.placeCharAt(ms(1000))
        s.placeCharAt(ms(9000))
        s.placeCharAt(ms(4000))                       // ★ 插到 1s 和 9s 之间

        assertEquals(3, s.project.chars.size)
        val starts = s.project.chars.map { it.startFrame }
        assertEquals(listOf(ms(1000), ms(4000), ms(9000)), starts, "必须按时间排好：1s / 4s / 9s")
        assertNull(orderViolation(s.project.chars), "插在中间之后不变式仍要成立")
        // 【长度规则（2026-09-24 第二十轮改）】用户要求"如果不是最后一个字帧，
        // 音符长度默认拖到下一个字帧开始之前" → 插在中间时终点直接顶到 9s 那个的起点。
        assertEquals(ms(9000), s.project.chars[1].endFrame, "插入中间时长度应延伸到下一个字帧开始之前")
        println("[建槽] 中间插入成功：$starts")
    }

    // ============================================================
    // ①【插在中间 = 后面的字整体后移一位】—— 这是新模型的必然结果，测试把它钉住
    //
    // 用户的模型："文字和字帧不绑定，只需要保证实时渲染字帧上的文字"。
    // 所以文字是【按下标实时取的】：中间插一个槽，它后面的槽下标 +1 → 显示的字整体后移一位。
    // 时间（打在音频上的位置）一个字节都不动 —— 这正是"删中间一个，后面整体前移"的镜像行为。
    // ============================================================
    @Test
    fun insertingInTheMiddleShiftsLaterTextButNotTime() {
        val s = state()
        s.applyLyrics("一二三四")
        assertEquals(4, s.project.lyricCount, "先确认歌词解析出 4 个字")

        s.placeCharAt(ms(5000))                       // 第 0 个槽 → 显示「一」
        s.placeCharAt(ms(9000))                       // 第 1 个槽 → 显示「二」
        assertEquals("一", s.project.lyricTextAt(0))
        assertEquals("二", s.project.lyricTextAt(1))

        s.placeCharAt(ms(1000))                       // ★ 在最前面插一个
        // 现在：第 0 个 = 1s 的新槽 → 「一」；原来的两个槽变成第 1、2 位 → 「二」「三」
        assertEquals("一", s.project.lyricTextAt(0), "新槽接上了歌词第 1 个字")
        assertEquals("二", s.project.lyricTextAt(1), "原来 5s 那个槽现在显示第 2 个字")
        assertEquals("三", s.project.lyricTextAt(2), "原来 9s 那个槽现在显示第 3 个字")
        // 时间绝对不动（后面跟着串的是"字"，不是"时间"）
        assertEquals(ms(5000), s.project.chars[1].startFrame, "5s 那个槽的时间没变")
        assertEquals(ms(9000), s.project.chars[2].startFrame, "9s 那个槽的时间没变")
        println("[建槽] 插入后文字按下标实时后移，时间不动")
    }

    // ============================================================
    // ①【缝隙塞不下就拒绝】而不是硬塞（硬塞会破坏"时间从前到后"）
    // ============================================================
    @Test
    fun refusesWhenGapIsTooSmall() {
        val s = state()
        s.placeCharAt(ms(5000))                       // 5.0s ~ 5.3s
        s.placeCharAt(ms(5300))                       // 5.3s ~ 5.6s（首尾相接，中间零空隙）
        assertEquals(2, s.project.chars.size)
        val before = s.project.chars.map { it.startFrame }

        s.placeCharAt(ms(5150))                       // ★ 想插到两个字帧中间，但那里没地方了
        assertEquals(2, s.project.chars.size, "没有空隙时【不许】硬塞第三个槽")
        assertEquals(before, s.project.chars.map { it.startFrame }, "已有的槽一个都不许动")
        assertTrue(
            s.statusMessage.contains("放不下"),
            "状态栏要说清楚为什么没建（现在是：${s.statusMessage}）",
        )
        assertNull(orderViolation(s.project.chars), "拒绝之后不变式当然仍要成立")
        println("[建槽] 缝隙不足时安全拒绝：${s.statusMessage}")
    }

    // ============================================================
    // ③【暂停回位】暂停时如果选中的是"真打了轴"的槽 → 播放条拉回它的起点
    // ============================================================
    @Test
    fun pauseJumpsPlayheadToSelectedSlot() {
        val s = state()
        s.applyLyrics("一二三四")
        s.placeCharAt(ms(1000))
        s.placeCharAt(ms(6000))
        s.placeCharAt(ms(11000))
        s.selectChar(1)                               // 选中第 2 个槽（6s）

        s.seek(ms(20000))                             // 先把播放条挪到别处（模拟"听到一半"）
        assertEquals(ms(20000), s.position, "seek 应立刻生效（暂停状态下也要能动）")

        s.playPause()                                 // ▶ 开播
        assertTrue(s.isPlaying, "应进入播放中")
        s.playPause()                                 // ⏸ 暂停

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

    // ============================================================
    // ③【暂停回位】没选中 / 选中的是"没打轴"的槽 → 什么都别做
    //   （没打轴的槽 startFrame = -1，跳过去会飞到曲首，必须挡住）
    // ============================================================
    @Test
    fun pauseKeepsPositionWhenSelectionIsUnusable() {
        val s = state()
        s.applyLyrics("一二三")
        s.placeCharAt(ms(1000))

        // 情形 A：没选中任何槽
        s.selectChar(null)
        s.seek(ms(20000))
        s.playPause(); s.playPause()                  // 开播再暂停
        assertEquals(ms(20000), s.position, "没有选中字帧时，暂停不该挪播放条")

        // 情形 B：手动造一个"没打轴"的槽（startFrame = -1）并选中它
        s.project.chars.add(CharFrame(-1L, -1L))
        s.selectChar(s.project.chars.size - 1)
        s.seek(ms(20000))
        s.playPause(); s.playPause()
        assertEquals(ms(20000), s.position, "★ 选中的是没打轴的槽（-1）时不许跳，否则会飞到曲首")
        println("[暂停回位] 无选中/未打轴两种情形都不动播放条")
    }

    // ============================================================
    // ②【单击定位】播放中和暂停中都要能改播放条位置
    // ============================================================
    @Test
    fun seekWorksBothWhilePlayingAndWhilePaused() {
        val s = state()
        s.applyLyrics("一二三")
        s.placeCharAt(ms(1000))

        // 暂停中
        s.seek(ms(3000))
        assertEquals(ms(3000), s.position, "暂停中 seek 要立刻改播放条")

        // 播放中
        s.playPause()
        assertTrue(s.isPlaying)
        s.seek(ms(12000))
        assertEquals(ms(12000), s.position, "播放中 seek 同样要立刻改播放条")
        s.playPause()
        assertTrue(!s.isPlaying)
        println("[定位] 播放中/暂停中 seek 都生效")
    }

    // ============================================================
    // ④【钢琴窗与字帧绑定】一个槽 = 一个块，块的音高/时间全来自那个槽的简谱
    // ============================================================
    @Test
    fun pianoRollBlocksAreDerivedFromSlots() {
        val s = state()
        s.applyLyrics("一二三四")
        s.placeCharAt(ms(1000))
        s.placeCharAt(ms(3000))
        s.placeCharAt(ms(5000))
        s.placeCharAt(ms(7000))

        // 给四个槽填简谱：1 3 5 0（0 = 休止符，不该有音高）
        s.selectChar(0); s.setJianpu(1)
        s.selectChar(1); s.setJianpu(3)
        s.selectChar(2); s.setJianpu(5)
        s.selectChar(3); s.setJianpu(0)

        // C 调下：1=C4=60、3=E4=64、5=G4=67、0=休止（换算不出来）
        val pitches = s.project.chars.map { jianpuToMidiPitch(it.jianpu, it.jianpuOctave, s.project.key) }
        assertEquals(listOf(60, 64, 67, null), pitches, "块的音高必须就是各槽简谱换算出来的音高")

        // 长度 = 槽的时值（钢琴窗画块的宽度用的就是这个区间）
        assertEquals(ms(1000), s.project.chars[0].startFrame)
        assertEquals(ms(1300), s.project.chars[0].endFrame)

        // 休止符不发声：确认它不会算出一个音高来
        assertNull(jianpuToMidiPitch(0, 0, s.project.key), "休止符（0）必须是 null，不能发声")
        assertNull(jianpuToMidiPitch(-1, 0, s.project.key), "没填（-1）也必须是 null")
        println("[绑定] 槽的简谱 → 绝对音高：$pitches")
    }

    // ============================================================
    // ⑤【定调性】默认 C 调；换调 → 同一份简谱换算出不同的绝对音高
    // ============================================================
    @Test
    fun keySignatureMapsJianpuToDifferentPitches() {
        val s = state()
        assertEquals(KEY_C, s.project.key, "默认必须是 C 调")
        assertEquals("C", keyName(s.project.key))

        // 简谱 1（do）在不同调下的绝对音高 = 主音本身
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

        // 【同一个简谱，换调后音高必须不同】—— 这就是"定调性"的实际作用
        s.setKey(0)
        val inC = jianpuToMidiPitch(5, 0, s.project.key)
        s.setKey(9)
        val inA = jianpuToMidiPitch(5, 0, s.project.key)
        assertNotEquals(inC, inA, "换调之后同一个简谱的音高必须变（否则定调性没起作用）")
        println("[定调] 简谱 5：C 调=$inC，A 调=$inA")
    }

    // ============================================================
    // ⑤【调性输入的鲁棒性】负数/超大都要绕回 0~11，不能崩也不能越界
    // ============================================================
    @Test
    fun setKeyClampsAnyInteger() {
        val s = state()
        s.setKey(-7)                                   // -7 绕回 5（F 调）
        assertEquals(5, s.project.key, "-7 mod 12 应该是 5")
        s.setKey(999)                                  // 999 mod 12 = 3（Eb 调）
        assertEquals(3, s.project.key, "999 mod 12 应该是 3")
        s.setKey(12)                                   // 12 绕回 0
        assertEquals(0, s.project.key, "12 mod 12 应该是 0（又回到 C 调）")
        // 同一个调再点一次：不该报错，也不该把 editRevision 顶上去（界面不用重画）
        val rev = s.editRevision
        s.setKey(0)
        assertEquals(rev, s.editRevision, "调性没变时不该触发重画")
        println("[定调] 负数/超大/重复点击全部安全")
    }

    // ============================================================
    // ⑤⑦【非 C 调显示绝对音高】钢琴窗的行名 = 绝对音高（如 A4 / F#4），不是简谱数字
    // ============================================================
    @Test
    fun pianoRollShowsAbsolutePitchNamesInAnyKey() {
        // A 调下简谱 1 = A4：钢琴窗要显示 "A4"，而不是 "1"
        val a4 = jianpuToMidiPitch(1, 0, 9)!!
        assertEquals(69, a4)
        assertEquals("A4", pitchName(a4), "A 调下简谱 1 的行名必须是绝对音高 A4")
        // 【"绝对"的含义】行名不是"1"这种唱名，而是真实的音名；换调时行名会跟着换

        // Gb（= F#）调下简谱 1 = 同一个键（MIDI 66）
        // 【名字有两套写法】66 号音既可以叫 F#4 也可以叫 Gb4 —— 同一个键、同一个音高。
        // pitchName 统一用带降号的写法（Gb4），和"调性 chip 上写 Gb"是一致的。
        val gb4 = jianpuToMidiPitch(1, 0, 6)!!
        assertEquals(66, gb4)
        assertEquals("Gb4", pitchName(gb4), "Gb 调下简谱 1 的行名必须是绝对音高（MIDI 66）")

        // 八度点也要体现在绝对音高里：简谱 1 加一个高八度点 = 高八度的主音
        assertEquals(72, jianpuToMidiPitch(1, 1, 0), "C 调 + 上八度点 → C5 = 72")
        assertEquals(48, jianpuToMidiPitch(1, -1, 0), "C 调 + 下八度点 → C3 = 48")
        // 基准音高常量必须和"中央 C"一致（钢琴窗默认视窗就是围着它算的）
        assertEquals(60, JIANPU_BASE_PITCH, "简谱基准音高 = 中央 C = MIDI 60")
        println("[绝对音高] A 调 1 → ${pitchName(a4)}，Gb 调 1 → ${pitchName(gb4)}")
    }

    // ============================================================
    // ⑥【窗口与字号】用户要求"窗口大一些，所有字体大 2px，UI 对应放大"
    //   这类"审美需求"没法靠像素断言证明好看，但可以把【具体数值】钉住：
    //   以后谁把窗口改回 900 高、或把字号改回 11sp，这条测试就会红。
    // ============================================================
    @Test
    fun windowAndFontScaleMatchTheRequest() {
        // 窗口：1920x1080（2026-09-25 用户要求加大：原来的 1600×1000 装不下工具行）
        assertEquals(1920, Constants.WINDOW_WIDTH)
        assertEquals(1080, Constants.WINDOW_HEIGHT)
        // 钢琴窗两个八度：设计高度至少 300dp（24 行 → 一行 12px 以上）
        assertEquals(300, Constants.PIANO_HEIGHT)
        assertTrue(Constants.PIANO_HEIGHT / 24 >= 12, "两个八度 24 行，每行至少 12dp 才看得清音名")

        // 字号：每一项都比"原值"大 2（原 10/11/12/13/14 → 12/13/14/15/16）
        assertEquals(12f, tuner.ui.Font.tiny.value)
        assertEquals(13f, tuner.ui.Font.small.value)
        assertEquals(14f, tuner.ui.Font.normal.value)
        assertEquals(15f, tuner.ui.Font.body.value)
        assertEquals(16f, tuner.ui.Font.title.value)

        // 控件高度跟着字号放大（Font.scaled = 乘 SCALE 系数）
        assertTrue(tuner.ui.Font.scaled(40).value > 40f, "装字的行高必须跟着放大，否则大字被裁掉")
        assertEquals(40f * tuner.ui.Font.SCALE, tuner.ui.Font.scaled(40).value)
        println("[版式] 窗口 ${Constants.WINDOW_WIDTH}x${Constants.WINDOW_HEIGHT}，" +
            "缩放系数 ${tuner.ui.Font.SCALE}，钢琴窗 ${Constants.PIANO_HEIGHT}dp")
    }

    // ============================================================
    // ⑦【启动即最大化 + 尺寸夹进屏幕】用户要求（2026-10-03）：
    //   "任何平台都改成默认全屏，就是屏幕全填充，不一定要进到那个特殊的全屏状态"。
    // 这里能自动化的部分：夹取纯函数（真的开窗口最大化要真屏幕，属于冒烟项 S54 的活）。
    // 为什么值得钉住：写死 1920×1080 的"还原尺寸/最小尺寸"在 1366×768 的笔记本上会生成一个
    // 比屏幕还大的窗口（标题栏够不着 → 只能强杀进程），而本工程要求全平台通用。
    // ============================================================
    @Test
    fun windowSizeIsClampedIntoTheScreen() {
        // 大屏（2560 宽）：设计基准尺寸原样用 —— 最大化是启动行为，不该顺手把设计基准也改了
        assertEquals(1920, Constants.fitToScreen(1920, 2560), "屏幕比设计基准大 → 保持设计基准")
        assertEquals(1080, Constants.fitToScreen(1080, 1440), "同上（高）")
        // 小屏（1366×768 笔记本的工作区）：夹到屏幕，绝不超出
        assertEquals(1366, Constants.fitToScreen(1920, 1366), "屏幕比设计基准小 → 夹到屏幕宽")
        assertEquals(728, Constants.fitToScreen(800, 728), "同上（高，工作区已扣掉任务栏）")
        // 拿不到屏幕信息（无图形环境 / headless）：原样返回，不许把窗口搞成 0dp
        assertEquals(1920, Constants.fitToScreen(1920, 0), "问不到屏幕 → 退回设计基准")
        assertEquals(800, Constants.fitToScreen(800, -1), "负数同样按'问不到'处理")
        // 极端输入不许返回 0/负数（那会连窗口都建不出来）
        assertTrue(Constants.fitToScreen(1200, 1) >= 1, "夹取结果至少 1dp")
        println("[版式] 屏幕夹取：1920 在 2560 屏 → ${Constants.fitToScreen(1920, 2560)}、" +
            "在 1366 屏 → ${Constants.fitToScreen(1920, 1366)}")
    }

    // ============================================
    // 【整体八度偏移】用户需求（2026-09-25）："加个整体八度偏移"
    // 所有已填简谱的字帧的八度点同时 ±1；没填简谱/休止符跳过；已到 ±2 的不动并报数。
    // ============================================
    @Test
    fun transposeAllOctavesMovesEveryFilledFrame() {
        val s = state()
        try {
            s.applyLyrics("四个字啊")
            s.placeCharAt(40_000L)
            s.placeCharAt(80_000L)
            s.placeCharAt(120_000L)
            s.placeCharAt(160_000L)
            // 填简谱：0→八度0、1→八度0、2→八度+2（已到顶）、3 不填（没有八度点）
            s.selectChar(0); s.setJianpu(1)
            s.selectChar(1); s.setJianpu(2)
            s.selectChar(2); s.setJianpu(3); s.changeJianpuOctave(1); s.changeJianpuOctave(1)   // +2 = 顶
            assertEquals(2, s.project.chars[2].jianpuOctave, "构造条件：第 3 个字已到 +2")
            assertEquals(JIANPU_EMPTY, s.project.chars[3].jianpu, "构造条件：第 4 个字没填简谱")

            s.transposeAllOctaves(1)
            println("[整体八度] ${s.statusMessage}")
            assertEquals(1, s.project.chars[0].jianpuOctave, "★ 第 1 个字 0 → +1")
            assertEquals(1, s.project.chars[1].jianpuOctave, "★ 第 2 个字 0 → +1")
            assertEquals(2, s.project.chars[2].jianpuOctave, "已到 +2 的字不再加（不许越界）")
            assertEquals(JIANPU_EMPTY, s.project.chars[3].jianpu, "没填简谱的字帧跳过")
            assertTrue(s.statusMessage.contains("整体八度+1") && s.statusMessage.contains("已移 2 个"), "状态栏要报移了几个：${s.statusMessage}")

            // −1 回去：0 → 0；已到 +2 的不动？不——−1 时它从 +2 回到 +1
            s.transposeAllOctaves(-1)
            assertEquals(0, s.project.chars[0].jianpuOctave, "★ −1 回到 0")
            assertEquals(1, s.project.chars[2].jianpuOctave, "+2 → +1")
            // 简谱数字本身不变（八度偏移 ≠ 改数字）
            assertEquals(1, s.project.chars[0].jianpu, "八度偏移不改简谱数字")
            s.player?.close()
        } catch (e: Throwable) {
            // 测试里的 player 可能没 close（构造失败时）
            throw e
        }
    }

    // ============================================================
    // ⑤·补【调性偏移必须进到"真正发声的那条路"】—— 用户报障点
    //
    // 用户原话："简谱是相对音高，你最好去学学乐理，简谱要加上调性偏移的"
    //
    // 背景（乐理）：简谱是【首调】记谱，1 2 3 4 5 6 7 只是音级（do re mi…），
    // **本身不含绝对音高**；要变成能发声的音高，必须"主音（调性）+ 音级 + 八度点"三样一起算。
    // 之前有两处【试听】调用漏传了调性（用了默认的 C 调），于是非 C 调下试听音高是错的 ——
    // 钢琴窗/播放用的是对的，所以只看界面看不出来，一听就露馅。
    // 这条测试直接断言"合成器实际收到的音高"（noteSynth.lastNoteOnPitch）。
    // ============================================================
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

        // A 调：1 = A4 = 69；上八度点 = 81；下八度点 = 57
        s.setKey(9)
        s.selectChar(0)
        s.setJianpu(1)
        assertEquals(69, synth.lastNoteOnPitch, "A 调填 1，试听必须是 A4(69) —— 漏调性就会响成 C4(60)")
        s.changeJianpuOctave(1)
        assertEquals(81, synth.lastNoteOnPitch, "A 调 1 加高八度点 = A5(81)")
        s.changeJianpuOctave(-2)                       // 81 → -1 个点 = 57
        assertEquals(57, synth.lastNoteOnPitch, "A 调 1 加低八度点 = A3(57)")

        // F 调：1 = F4 = 65（换调之后同一个数字又是另一个音）
        s.setKey(5)
        s.changeJianpuOctave(1)                        // 回到不带点
        s.setJianpu(1)
        assertEquals(65, synth.lastNoteOnPitch, "F 调填 1，试听必须是 F4(65)")
        s.changeJianpuOctave(1)
        assertEquals(77, synth.lastNoteOnPitch, "F 调 1 加高八度点 = F5(77)")

        // Gb 调（= F#）：1 = 66；音级 5（sol）= 66+7 = 73（先把上面留下的八度点还原成 0）
        s.changeJianpuOctave(-1)                       // 77 → 65（回到不带点）
        s.setKey(6)
        s.setJianpu(5)
        assertEquals(73, synth.lastNoteOnPitch, "Gb 调填 5，试听必须是 Db5(73)")
        println("[调性试听] A/F/Gb 调的试听音高都对上了（合成器实际收到的音高）")
    }

    // ============================================================
    // ⑤·补【播放触发的那条路也必须带调性】
    // 播放线扫过"填了简谱的槽"时发出的 noteOn 音高，同样要含调性偏移。
    // ============================================================
    @Test
    fun playbackTriggersKeyShiftedPitch() {
        val s = state()
        val synth = s.noteSynth
        if (!synth.available) {
            println("[调性播放] 本机没合成器，跳过")
            return
        }
        s.applyLyrics("调")
        s.placeCharAt(ms(1000))                        // 1s 处一个槽
        s.setKey(9)                                    // A 调
        s.selectChar(0)
        s.setJianpu(1)                                 // 1 = A4 = 69
        val slot = s.project.chars[0]

        s.seek(slot.startFrame - ms(300))              // 提前 300ms 起播
        s.playPause()
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 1200) { s.tick(); Thread.sleep(16) }
        s.playPause()
        println("[调性播放] A 调 1 触发出来的音高 = ${synth.lastNoteOnPitch}（期望 69）")
        assertEquals(69, synth.lastNoteOnPitch, "播放线扫过 A 调的 1，必须触发 A4(69)")
    }

    // ============================================================
    // 收尾自查：新模型下"歌词解析"和"槽"彻底分开（互相不碰）
    // ============================================================
    @Test
    fun lyricsAndSlotsAreIndependent() {
        val s = state()
        s.applyLyrics("啊——嗯")                       // 连字符 = 延音线：给【上一个字】多加音符槽
        // 【注意】连字符本身不是字：它只让上一个字多占几个槽（一字多音）。
        // 所以"啊——嗯"是【2 个字】：啊（3 个槽）+ 嗯（1 个槽）。
        assertEquals(2, s.project.lyricCount, "连字符不产生新字，所以是 2 个字")
        assertEquals(3, s.project.lyricSlotsAt(0), "「啊——」= 1 + 2 个连字符 = 3 个音符槽")
        assertEquals(1, s.project.lyricSlotsAt(1), "「嗯」占 1 个槽")
        assertEquals(0, s.project.chars.size, "解析歌词【不许】产生任何时间槽")

        s.placeCharAt(ms(1000))
        s.placeCharAt(ms(2000))
        val slotsBefore = s.project.chars.map { it.startFrame }
        s.applyLyrics("完全不同的歌词内容")             // 改歌词
        assertEquals(slotsBefore, s.project.chars.map { it.startFrame }, "改歌词不许动时间槽")
        assertEquals(9, s.project.lyricCount, "「完全不同的歌词内容」= 9 个字")
        // 反过来：删槽也不许动歌词
        s.deleteChar(0)
        assertEquals(9, s.project.lyricCount, "删槽不许改歌词")
        println("[独立] 歌词解析 ↔ 时间槽 互不影响")
    }

    // 把一个用不到但需要保证解析器仍正常的断言放这儿（防"歌词解析被误删"）
    @Test
    fun lyricsParserStillWorks() {
        val chars = parseLyrics("四万秋啊——\n中古汉语")
        assertEquals("四", chars.first().text)
        assertEquals(1, chars.first().noteSlots)
        assertTrue(chars.any { it.noteSlots == 3 }, "「啊——」应该占 3 个音符槽")
    }
    // ============================================
    // 【默认长度】用户要求："如果不是最后一个字帧，音符长度默认拖到下一个字帧开始之前"
    // （2026-09-24 第二十轮）
    // ============================================
    @Test
    fun newCharFrameLengthReachesTheNextFrame() {
        val s = state()                                  // 本文件自带的"不出声"状态
        run {
            s.applyLyrics("甲乙丙")
            s.placeCharAt(40_000L * 2)          // 2s：最后建的一个 → 默认 300ms
            s.placeCharAt(40_000L * 8)          // 8s：也是最后一个 → 300ms
            val firstLen = s.project.chars[0].endFrame - s.project.chars[0].startFrame
            assertEquals(tuner.Constants.msToFrames(300L, 40_000), firstLen, "最后一个字帧用默认 300ms")

            s.placeCharAt(40_000L * 4)          // 4s：插在两者中间 → 长度应顶到 8s 那个的起点
            val mid = s.project.chars[1]
            val next = s.project.chars[2]
            println("[默认长度] 中间帧 ${mid.startFrame}~${mid.endFrame}，下一个起点 ${next.startFrame}")
            assertEquals(next.startFrame, mid.endFrame, "★ 不是最后一个字帧时，长度应延伸到下一个字帧开始之前")
            assertNull(tuner.model.orderViolation(s.project.chars), "顺序不变式仍要成立")
        }
    }

}
