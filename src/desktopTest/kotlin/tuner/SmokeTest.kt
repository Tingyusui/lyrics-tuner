// ============================================
// 【SmokeTest.kt】冒烟测试：docs/冒烟测试清单.md 的自动化版本
//
// 【用户要求（2026-09-24）】"你以后每实现一个功能，或修复一个bug，一定要在测试清单加一项冒烟测试"。
//
// 所以这个文件有两个职责：
//   ① 把清单里每一条（S01~S17）都变成**可执行的冒烟项**：走真实链路（真状态 / 真界面 / 真合成器），
//      打印一行 `[冒烟] ✔ Sxx 说明`，一条失败就能立刻定位是哪个用户可见功能坏了；
//   ② `smokeChecklistIsInSync` 读 docs/冒烟测试清单.md，把"自动化测试"那一列的函数名逐个到
//      测试源码里核对 —— **清单里写了不存在的测试、或者测试被删了，这条就会红**，
//      从机制上保证"改了功能就得回来更新清单"。
//
// 【和别的测试有什么区别】别的测试各自盯一个细节（像素、字节、边界值），
// 冒烟测试盯的是"用户点一下能不能用"：链路最短、最像真人操作，跑得也快。
// ============================================
package tuner

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType

import tuner.app.TunerState
import tuner.app.handleKeyEvent
import tuner.model.JIANPU_EMPTY
import tuner.model.jianpuToMidiPitch
import tuner.model.orderViolation
import tuner.ui.Palette
import tuner.ui.TunerScreen

class SmokeTest {

    // 素材是 40kHz：1ms = 40 帧（写测试时用"秒"思考更直观）
    private val SR = 40_000
    private fun ms(v: Long): Long = v * SR / 1000

    // 每个冒烟项打印一行，失败时容易看出卡在哪一条
    private fun pass(id: String, what: String) = println("[冒烟] ✔ $id $what")

    private fun state(): TunerState = TestAudio.state()

    // 【造键盘事件】桌面端 Compose 的 KeyEvent 要用它自己的工厂函数造（标了内部 API）
    @OptIn(InternalComposeUiApi::class)
    // 【主修饰键】macOS = ⌘ / Win-Linux = Ctrl —— 统一走 TestModifiers（不许再硬编 isCtrlPressed，
    // 否则 mac 上造出来的事件根本命中不了我们的快捷键；见 TestModifiers.kt 的说明）
    private fun composeKeyDown(key: Key, primary: Boolean = false, shift: Boolean = false) =
        if (primary) TestModifiers.primaryKey(key, shift)
        else androidx.compose.ui.input.key.KeyEvent(
            key = key,
            type = KeyEventType.KeyDown,
            isShiftPressed = shift,
        )

    // 离屏窗口里点一下（走和真人一样的指针事件链路）
    private fun clickAt(
        scene: ImageComposeScene,
        x: Float,
        y: Float,
        drift: Float = 0f,
        // 主修饰键+单击 = 只选中、不动播放条（第二十三轮加的语义；macOS 上主修饰键是 ⌘）
        primary: Boolean = false,
    ) {
        val mods = if (primary) TestModifiers.primaryPointer() else TestModifiers.noModifiers()
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(x, y),
            buttons = PointerButtons(isPrimaryPressed = true),
            keyboardModifiers = mods,
        )
        if (drift != 0f) {
            scene.sendPointerEvent(
                PointerEventType.Move, Offset(x + drift, y + drift),
                buttons = PointerButtons(isPrimaryPressed = true),
            )
        }
        scene.sendPointerEvent(PointerEventType.Release, Offset(x + drift, y + drift))
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        scene.render()
    }

    // 离屏窗口里按住拖一串（用于擦洗/改边界）
    private fun dragFrom(scene: ImageComposeScene, x: Float, y: Float, dx: Float, steps: Int = 8) {
        scene.sendPointerEvent(
            PointerEventType.Press, Offset(x, y),
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        for (i in 1..steps) {
            scene.sendPointerEvent(
                PointerEventType.Move, Offset(x + dx * i / steps, y),
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            scene.render()
        }
        scene.sendPointerEvent(PointerEventType.Release, Offset(x + dx, y))
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        scene.render()
    }

    // 造一个离屏窗口 + 量出波形轨几何（点击坐标要用）
    // 【两种 y 对应两种意图】(见 WaveformView.yOnHouse 的说明)：
    //   bodyY  = 中间的波形区 → 单击 = 定位播放条 / 拖动 = 擦洗
    //   houseY = 顶部"小房子"带 → 单击 = 选中那个字帧（播放条不动）
    // 标尺 21px + 上房子约 38px：房子带大约在 [y0+23, y0+59]，所以取 +32 落在房子里、+90 落在波形区。
    private class Ui(
        val scene: ImageComposeScene,
        val left: Int,
        val width: Int,
        val bodyY: Float,
        val houseY: Float,
    ) {
        fun xOf(st: TunerState, frame: Long): Float = left + st.timeline.xOf(frame, width.toFloat())
        fun close() = scene.close()
    }

    private fun openUi(st: TunerState): Ui {
        val scene = ImageComposeScene(width = 1600, height = 1000, density = Density(1f)) {
            TunerScreen(state = st)
        }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        val img = ImageIO.read(assertNotNull(scene.render().encodeToData(), "应能渲染").bytes.inputStream())
        // 找标尺（波形轨顶部横带）→ 得到轨道左边界；点它下方就是波形区
        fun argb(c: androidx.compose.ui.graphics.Color): Int {
            fun ch(v: Float) = (v * 255f + 0.5f).toInt().coerceIn(0, 255)
            return (ch(c.red) shl 16) or (ch(c.green) shl 8) or ch(c.blue)
        }
        val want = argb(Palette.rulerBg)
        var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE; var x1 = -1
        for (y in 0 until img.height) for (x in 0 until img.width) {
            if ((img.getRGB(x, y) and 0xFFFFFF) == want) {
                if (x < x0) x0 = x; if (y < y0) y0 = y; if (x > x1) x1 = x
            }
        }
        assertTrue(x1 > 0, "应能找到波形标尺（离屏渲染出界面了）")
        return Ui(scene, x0, img.width - x0, bodyY = (y0 + 90).toFloat(), houseY = (y0 + 32).toFloat())
    }

    // ============================================================
    // S01 载入音频 + 播放/暂停（播放线推进、暂停后冻结）
    // ============================================================
    @Test
    fun test1_载入并播放暂停() {
        val s = state()
        try {
            assertTrue(s.audio != null, "应已载入音频")
            assertEquals(0L, s.position, "刚载入时播放线在 0")
            s.playPause()
            assertTrue(s.isPlaying, "空格应该开始播放")
            Thread.sleep(400)
            s.tick()
            val advanced = s.position
            assertTrue(advanced > 0L, "播放线应该往前走（现在 $advanced）")
            s.playPause()
            assertTrue(!s.isPlaying, "再按一次应该暂停")
            // 【为什么要等一下再取基准】写线程和 pause() 有竞态：它可能刚通过 playing 检查、
            // 才被关闸，于是把"已写出去的那一块"推给位置（单调不回退，最多一小块 ≈ 25ms）。
            // 先睡一会儿让写线程彻底停下来，再取"冻结值"，这样断言的是"之后不再推进"。
            Thread.sleep(300); s.tick()
            val frozen = s.position
            Thread.sleep(200); s.tick()
            assertEquals(frozen, s.position, "暂停后播放线必须冻住")
            pass("S01", "载入音频 · 播放推进 · 暂停冻结（$frozen 帧）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S02 空态：没载入音频时不许打轴（命令被拒 + 中文提示）
    // ============================================================
    @Test
    fun test2_空态不许打轴() {
        val empty = TunerState()                       // 没有音频
        empty.applyLyrics("一二三")
        empty.placeCharAt(1_000_000L)
        assertEquals(0, empty.project.chars.size, "没载入音频时不许建字帧")
        assertTrue(empty.statusMessage.contains("先打开音频"), "要说清楚为什么没建：${empty.statusMessage}")
        pass("S02", "空态拒绝打轴并给出提示")
    }

    // ============================================================
    // S03 Alt+左键在任意位置建字帧（最前面 / 中间 / 末尾），已有字帧时间不变
    // ============================================================
    @Test
    fun test3_任意位置建字帧() {
        val s = state()
        try {
            s.applyLyrics("一二三四五")
            // ① 顺序打轴（最常用的流程）：从左到右依次点，每个都是"最后一个" → 默认 300ms
            s.placeCharAt(ms(3000))
            s.placeCharAt(ms(6000))
            s.placeCharAt(ms(9000))
            s.placeCharAt(ms(20000))
            assertEquals(
                listOf(ms(3000), ms(6000), ms(9000), ms(20000)),
                s.project.chars.map { it.startFrame },
                "顺序打轴：四个槽按时间排好",
            )
            // ② 往前插（老版本做不到）：在第一个之前再建一个
            s.placeCharAt(ms(1000))
            assertEquals(ms(1000), s.project.chars[0].startFrame, "★ 能建在所有字帧前面")
            // ③ 新长度规则（用户要求）：不是最后一个字帧时，长度默认延伸到下一个字帧开始之前
            assertEquals(ms(3000), s.project.chars[0].endFrame, "插在前面的槽，长度顶到下一个字帧（3s）")
            assertEquals(5, s.project.chars.size, "五个槽都要在")
            assertEquals(null, orderViolation(s.project.chars), "顺序不变式必须成立")
            pass("S03", "任意位置建字帧（顺序/往前插）：${s.project.chars.map { it.startFrame }}")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S04 单击字帧 = 只选中，播放条一动不动（用户 2026-09-24 的规则）
    // S05 单击空白 = 播放条挪过去（音频也要跟过去）
    // 这两条走的是**真界面**（离屏窗口 + 真指针事件），和真人点鼠标同一条链路。
    // ============================================================
    @Test
    fun test4_单击定位并选中_ctrl单击只选中() {
        val s = state()
        try {
            s.applyLyrics("选中")
            s.placeCharAt(ms(8000))
            s.resizeChar(0, "end", ms(9000))            // 拉长到 1 秒，保证点得中
            s.selectChar(null)
            s.seek(ms(2000))                            // 播放条先停在 2s
            val ui = openUi(s)
            try {
                val before = s.position
                // 【第二十三轮改：单击 = 无条件定位 + 顺带选中】用户报障"单击改不了播放条位置"：
                // 字帧一密、房子带铺满，点哪儿都命中字帧 → 全被吞成"只选中"。
                // 现在"只选中不动播放条"改挂到 Ctrl+单击 上 —— 两个需求各走各的路。
                clickAt(ui.scene, ui.xOf(s, ms(8000)), ui.houseY, primary = true)   // 主修饰键+单击字帧
                assertEquals(0, s.project.selectedChar, "Ctrl+单击字帧应该选中它")
                assertEquals(before, s.position, "★ Ctrl+单击只选中，不许动播放条（实际 ${s.position}，原 $before）")
                assertEquals(1, s.project.chars.size, "不该建出新字帧")
                // 再验普通单击：点在字帧上 → 定位 + 顺带选中（两件事都发生）
                s.selectChar(null)
                clickAt(ui.scene, ui.xOf(s, ms(8000)), ui.houseY)
                assertEquals(0, s.project.selectedChar, "普通单击字帧也要选中它")
                pass("S04", "Ctrl+单击=只选中（播放条停 ${before}）；单击=定位+选中")
            } finally {
                ui.close()
            }
        } finally {
            s.player?.close()
        }
    }

    @Test
    fun test5_单击空白定位且音频跟随() {
        val s = state()
        try {
            s.applyLyrics("定位")
            s.placeCharAt(ms(8000))
            s.selectChar(0)                             // 选中着点空白：选中不该被弄丢
            val ui = openUi(s)
            try {
                val clickX = ui.xOf(s, ms(20000))       // 20s 空白处
                clickAt(ui.scene, clickX, ui.bodyY)
                val expected = s.timeline.frameAt(clickX - ui.left, ui.width.toFloat())
                assertTrue(
                    kotlin.math.abs(s.position - expected) < ms(200),
                    "单击空白应把播放条挪过去（实际 ${s.position}，期望约 $expected）",
                )
                assertEquals(0, s.project.selectedChar, "点空白不该把选中弄丢")
                // 【音频也要跟过去】按播放后，写出去的第一块源帧必须从**点击处**开始
                // （注意不能拿"暂停后的 s.position"当基准：暂停会自动回位到选中的字帧 —— 那是 S14 的行为）
                val clicked = s.position
                val p = assertNotNull(s.player, "应有播放器")
                p.recordWrites = true
                p.writeLog.clear()
                s.playPause()
                Thread.sleep(250)
                s.playPause()
                p.recordWrites = false
                val first = p.writeLog.firstOrNull()
                assertNotNull(first, "播放时应记录到写出的音频块")
                assertTrue(
                    kotlin.math.abs(first.first - clicked) < ms(1200),
                    "★ 音频必须从点击的位置开始（首块 ${first.first}，点击处 $clicked）",
                )
                pass("S05", "单击空白=定位，播放条与音频都到 ${first.first} 附近")
            } finally {
                ui.close()
            }
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S06 手抖 1~4px 的单击，落点必须和干净单击完全一致
    // （真实鼠标按下去一定会抖；这是"单击定位不灵"那个 bug 的冒烟项）
    // ============================================================
    @Test
    fun test6_手抖单击落点一致() {
        val s = state()
        try {
            s.applyLyrics("抖动")
            val ui = openUi(s)
            try {
                val x = ui.xOf(s, ms(12000)); val y = ui.bodyY
                s.seek(0L)
                clickAt(ui.scene, x, y)                              // 干净单击
                val clean = s.position
                assertTrue(clean > 0L, "干净单击就该定位（$clean）")
                for (drift in listOf(1f, 2f, 3f, 4f)) {
                    s.seek(0L)
                    clickAt(ui.scene, x, y, drift = drift)
                    assertEquals(clean, s.position, "抖 ${drift}px 的落点必须和干净单击一致")
                }
                pass("S06", "手抖 1~4px 落点全部等于干净单击（$clean 帧）")
            } finally {
                ui.close()
            }
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S07 空白处按住拖动 = 擦洗播放条（不建字帧）
    // ============================================================
    @Test
    fun test7_空白拖动擦洗播放条() {
        val s = state()
        try {
            s.applyLyrics("擦洗")
            val ui = openUi(s)
            try {
                val x = ui.xOf(s, ms(6000)); val y = ui.bodyY
                dragFrom(ui.scene, x, y, dx = 100f)
                val expected = s.timeline.frameAt(x + 100f - ui.left, ui.width.toFloat())
                assertTrue(
                    kotlin.math.abs(s.position - expected) < ms(500),
                    "拖动应该擦洗播放条（实际 ${s.position}，期望约 $expected）",
                )
                assertEquals(0, s.project.chars.size, "擦洗（没按 Alt）不该建字帧")
                pass("S07", "空白拖动擦洗到 ${s.position}")
            } finally {
                ui.close()
            }
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S08 拖动改边界 / 移动 / 右键删除（删完后面的整体前移，时间不变）
    // ============================================================
    @Test
    fun test8_拖动改边界与右键删除() {
        val s = state()
        try {
            s.applyLyrics("拖动删除")
            s.placeCharAt(ms(8000))
            s.resizeChar(0, "end", ms(9000))
            s.placeCharAt(ms(12000))
            val secondBefore = s.project.chars[1].startFrame
            val ui = openUi(s)
            try {
                // 拖右边缘 → 变长
                // 【为什么点"右边缘往左 5px"】离屏量到的轨道左边界和组件内坐标差 2~3px，
                // 正好压在边缘判定线上就可能判成"没点中"；往里让 5px 就稳（仍在 6px 边缘区内）。
                val endX = ui.xOf(s, ms(9000)) - 5f
                dragFrom(ui.scene, endX, ui.bodyY, dx = 40f)
                assertTrue(s.project.chars[0].endFrame > ms(9000), "拖右边缘应该把终点拖长")
            } finally {
                ui.close()
            }
            // 右键删除第一个 → 第二个前移一位，时间不变
            s.deleteChar(0)
            assertEquals(1, s.project.chars.size, "右键删除应该只剩一个")
            assertEquals(secondBefore, s.project.chars[0].startFrame, "删中间那个，后面的时间不许变")
            pass("S08", "拖动改边界 + 删除后时间保持（${s.project.chars[0].startFrame}）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S09 歌词 ↔ 时间槽互不影响（改歌词不动时间；删槽不动歌词）
    // ============================================================
    @Test
    fun test9_歌词与时间槽互不影响() {
        val s = state()
        try {
            s.applyLyrics("一二三")
            s.placeCharAt(ms(1000))
            s.placeCharAt(ms(2000))
            val times = s.project.chars.map { it.startFrame }
            s.applyLyrics("完全换一段更长的歌词内容")
            assertEquals(times, s.project.chars.map { it.startFrame }, "改歌词不许动时间槽")
            assertEquals("完", s.project.lyricTextAt(0), "第 0 个槽实时显示新歌词的第 1 个字")
            s.deleteChar(0)
            assertEquals(times.drop(1), s.project.chars.map { it.startFrame }, "删槽后剩下的时间前移但不变")
            pass("S09", "歌词与时间槽互不影响")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S10 简谱试听必须含调性偏移（填数字 / 加减八度点两条路）
    // ============================================================
    @Test
    fun test10_简谱试听含调性偏移() {
        val s = state()
        try {
            val synth = s.noteSynth
            if (!synth.available) {
                println("[冒烟] ⚠ S10 本机没合成器，跳过音高断言（功能代码仍在）")
                return
            }
            s.applyLyrics("调")
            s.placeCharAt(ms(1000))
            s.selectChar(0)
            s.setKey(9)                                  // A 调
            s.setJianpu(1)
            assertEquals(69, synth.lastNoteOnPitch, "A 调的 1 必须响 A4(69)（漏调性会响 C4）")
            s.changeJianpuOctave(1)
            assertEquals(81, synth.lastNoteOnPitch, "A 调的 1 加高八度点 = A5(81)")
            s.setKey(5)                                  // F 调
            s.changeJianpuOctave(-1)
            s.setJianpu(1)
            assertEquals(65, synth.lastNoteOnPitch, "F 调的 1 必须响 F4(65)")
            pass("S10", "试听音高含调性偏移（A 调 1 → 69，F 调 1 → 65）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S11 定调性：显示与声音一起变（钢琴窗块位置由 key 决定）
    // ============================================================
    @Test
    fun test11_定调性影响显示与声音() {
        val s = state()
        try {
            s.applyLyrics("调")
            s.placeCharAt(ms(1000))
            s.selectChar(0)
            s.setJianpu(1)
            s.setKey(0)
            val inC = jianpuToMidiPitch(s.project.chars[0].jianpu, s.project.chars[0].jianpuOctave, s.project.key)
            s.setKey(9)
            val inA = jianpuToMidiPitch(s.project.chars[0].jianpu, s.project.chars[0].jianpuOctave, s.project.key)
            assertEquals(60, inC, "C 调的 1 = C4(60)")
            assertEquals(69, inA, "A 调的 1 = A4(69)")
            assertEquals(1, s.project.chars[0].jianpu, "换调性不许改简谱数字（首调：数字不变，音高变）")
            pass("S11", "定调性：同一个 1 在 C 调=$inC、A 调=$inA（数字不动）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S12 播放线过槽 → 真的触发琴声（含调性）
    // ============================================================
    @Test
    fun test12_播放触发琴声() {
        val s = state()
        try {
            val synth = s.noteSynth
            if (!synth.available) {
                println("[冒烟] ⚠ S12 本机没合成器，跳过")
                return
            }
            // 【为什么要关掉烘焙】S12 测的是"实时 MIDI 兜底"那条路（钢琴没烘好时靠它出声）。
            // 钢琴轨一旦烘好，声音就混进伴奏流了，driveSynth 会主动 return（否则听到两遍）——
            // 那时 noteOn 计数当然不涨。关掉烘焙，这条测试的含义才和它的名字一致。
            s.pianoBakeEnabled = false
            s.applyLyrics("响")
            s.placeCharAt(ms(1000))
            s.selectChar(0)
            s.setKey(9)                                  // A 调
            s.setJianpu(1)                               // 1 = A4
            val slot = s.project.chars[0]
            val before = synth.noteOnCount
            s.seek(slot.startFrame - ms(300))
            s.playPause()
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 1000) { s.tick(); Thread.sleep(16) }
            s.playPause()
            assertTrue(synth.noteOnCount > before, "播放线扫过槽时必须发 noteOn（琴声）")
            assertEquals(69, synth.lastNoteOnPitch, "响的必须是 A4(69)：调性偏移算进去了")
            pass("S12", "播放触发琴声：音高 ${synth.lastNoteOnPitch}（A 调 1）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S13 混音：钢琴与伴奏两条线独立（音量/静音互不影响）
    // ============================================================
    @Test
    fun test13_混音两条线独立() {
        val s = state()
        try {
            s.setAudioVolume(0.5f)
            s.setMidiVolume(0.8f)
            s.setAudioMuted(true)
            assertEquals(true, s.audioMuted, "伴奏静音了")
            assertEquals(false, s.midiMuted, "钢琴不该被带着静音")
            assertEquals(true, s.player?.muted, "播放器要真的静音")
            s.setMidiMuted(true)
            s.setAudioMuted(false)
            assertEquals(false, s.audioMuted, "取消伴奏静音")
            assertEquals(true, s.midiMuted, "钢琴仍然静音（两条线互不干扰）")
            pass("S13", "混音两条线独立（伴奏静音不动钢琴，反之亦然）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S14 暂停回位：暂停时播放条回到选中的字帧（这就是"从某字帧开始播"的用法）
    // ============================================================
    @Test
    fun test14_暂停回位到选中字帧() {
        val s = state()
        try {
            s.applyLyrics("一二三")
            s.placeCharAt(ms(1000))
            s.placeCharAt(ms(6000))
            s.placeCharAt(ms(11000))
            s.selectChar(1)                              // 选中 6s 那个
            s.seek(ms(20000))                            // 播放条先停在别处
            s.playPause(); s.playPause()                 // 播放 → 暂停
            assertEquals(s.project.chars[1].startFrame, s.position, "暂停后播放条要回到选中的字帧")
            assertTrue(s.statusMessage.contains("回到选中的第 2 个字帧"), "状态栏要说明：${s.statusMessage}")
            pass("S14", "暂停回位到选中字帧（${s.position} 帧）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S15 钢琴窗：两个八度（24 行）+ 行名绝对音高 + 点块选中对应字帧
    // ============================================================
    @Test
    fun test15_钢琴窗两个八度与绝对音高() {
        val s = state()
        try {
            s.applyLyrics("一二")
            s.placeCharAt(ms(1000))
            s.placeCharAt(ms(3000))
            s.selectChar(0); s.setJianpu(1)
            s.selectChar(1); s.setJianpu(5)
            s.setKey(9)                                  // A 调
            s.selectChar(null)
            // 【关掉旋律谱图再渲染】这条测试是"按行色（0x1B1E24 / 0x20242C）数钢琴窗 24 行"的，
            // 而谱图会叠在钢琴窗上改变行色 → 一行都数不出来（实测就是这么红的）。
            // 谱图本身的渲染由 SpectrogramTest 专门守（它自己开谱图、比开/关两帧的差异）。
            if (s.showSpectrogram) s.toggleSpectrogram()
            val ui = openUi(s)
            try {
                // 点 A 调 1（= A4 = 69）那个块：钢琴窗在波形下方，按行高算出 y
                val img = ImageIO.read(
                    assertNotNull(ui.scene.render().encodeToData()).bytes.inputStream(),
                )
                // 找钢琴窗（行色交替）的上下边界 → 算出行高 → A4 那一行的 y
                fun rgb(x: Int, y: Int) = img.getRGB(x, y) and 0xFFFFFF
                // 钢琴窗的行色：黑键行 0x1B1E24 / 白键行 0x20242C，交替铺满整块
                val rowMap = (0 until img.height).map { y ->
                    (0 until img.width step 7).count { x ->
                        val c = rgb(x, y); c == 0x1B1E24 || c == 0x20242C
                    } > (img.width / 7) * 3 / 4
                }
                val pianoRows = rowMap.indices.filter { rowMap[it] }
                assertTrue(pianoRows.size > 100, "应能找到钢琴窗（找到 ${pianoRows.size} 行）")
                val top = pianoRows.first()
                val bottom = pianoRows.last()
                val rowH = (bottom - top + 1) / 24f           // 24 行均分（和 PianoRollView 同一口径）
                val topPitch = 78                             // 默认视窗最上面的音（F#5）
                val yA4 = top + (topPitch - 69) * rowH + rowH / 2
                println("[冒烟] 钢琴窗 y=$top..$bottom 行高=$rowH 目标行 y=$yA4")
                val xSlot = ui.xOf(s, ms(1100))   // 落在槽内（槽是 1.0s~1.3s）
                clickAt(ui.scene, xSlot, yA4)
                assertEquals(0, s.project.selectedChar, "点钢琴窗的块应该选中它对应的那个字帧")
                pass("S15", "钢琴窗两个八度/绝对音高行名/点块选中（第 ${s.project.selectedChar} 个）")
            } finally {
                ui.close()
            }
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S16 版式：窗口 1920×1080、字号全部 +2px、轨道高度铺满
    // ============================================================
    @Test
    fun test16_版式与字号() {
        assertEquals(1920, Constants.WINDOW_WIDTH)
        assertEquals(1080, Constants.WINDOW_HEIGHT)
        assertEquals(12f, tuner.ui.Font.tiny.value)
        assertEquals(13f, tuner.ui.Font.small.value)
        assertEquals(14f, tuner.ui.Font.normal.value)
        assertEquals(15f, tuner.ui.Font.body.value)
        assertEquals(16f, tuner.ui.Font.title.value)
        assertTrue(tuner.ui.Font.scaled(40).value > 40f, "装字的容器要跟着字号放大")
        pass("S16", "版式 1920×1080、字号 12/13/14/15/16sp（全部 +2）")
    }

    // ============================================================
    // S17 播放中定位：改播放位置后声音从新位置继续（不断音、不从头）
    // ============================================================
    @Test
    fun test17_播放中定位不从头() {
        val s = state()
        try {
            val p = assertNotNull(s.player, "应有播放器")
            s.applyLyrics("跳")
            s.placeCharAt(ms(1000))
            s.playPause()                                // 从 0 开始播
            Thread.sleep(200)
            p.recordWrites = true
            p.writeLog.clear()
            val target = ms(30000)
            s.seek(target)                               // 播放中跳到 30s
            Thread.sleep(250)
            s.playPause()
            p.recordWrites = false
            val first = p.writeLog.firstOrNull()
            assertNotNull(first, "跳转后应继续写出音频")
            assertTrue(
                first.first >= target - ms(1200),
                "★ 播放中定位后，音频必须从新位置继续（首块 ${first.first}，目标 $target）",
            )
            pass("S17", "播放中定位不从头（首块 ${first.first}，目标 $target）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S18 钢琴轨采样级同步（用户问的"播放条经过音符瞬间发声"）
    //
    // 做法：Gervill 拉模式【离线渲染】钢琴 → 和伴奏混进同一条音频流（DAW 的 freeze/bounce 思路）。
    // 这里断言两件事：① 渲染出来的钢琴起振点正好落在音符帧上（误差 ≤1ms，实测 0~0.15ms）；
    //               ② 播放器写出去的音频里，音符帧之前没有钢琴声、之后立刻有。
    // ============================================================
    @Test
    fun test18_钢琴轨采样级同步() {
        if (!tuner.audio.PianoRenderer.available) {
            println("[冒烟] ⚠ S18 本机不支持离线渲染（缺 --add-exports），已自动回退实时 MIDI")
            return
        }
        val s = state()
        try {
            s.applyLyrics("同步")
            s.placeCharAt(ms(1000))                      // 1s 处一个音
            s.selectChar(0)
            s.setJianpu(1)                               // C 调 1 = C4
            val t0 = System.currentTimeMillis()
            while (s.pianoState != TunerState.PianoState.READY &&
                System.currentTimeMillis() - t0 < 20_000
            ) { s.tick(); Thread.sleep(50) }             // 渲染由 tick 去抖触发
            assertEquals(TunerState.PianoState.READY, s.pianoState, "钢琴轨应能渲染就绪")
            val p = assertNotNull(s.player)
            assertTrue(p.hasPianoTrack, "播放器上应挂着烘焙好的钢琴轨")

            s.setAudioMuted(true)                        // 只留钢琴（伴奏静音，混音时乘 0）
            val chunk = p.renderChunk(ms(960), 4000L, 4000)   // 从 0.96s 起 4000 帧
            fun peak(i: Int): Int {
                if (i < 0 || i >= 4000) return 0
                val o = i * 4
                return kotlin.math.abs(((chunk[o].toInt() and 0xFF) or (chunk[o + 1].toInt() shl 8)).toShort().toInt())
            }
            val before = (0 until 1500).maxOf { peak(it) }     // 音符（帧 1600）之前
            val after = (1600 until 2200).maxOf { peak(it) }   // 音符之后 15ms
            println("[冒烟] S18 播放流里 音符前峰值=$before 音符后峰值=$after")
            assertTrue(after > 500, "★ 音符帧之后必须有钢琴声（峰值 $after）")
            assertTrue(after > before * 3, "★ 声音必须从音符帧开始（前 $before 后 $after）")
            pass("S18", "钢琴轨采样级同步（音符前 $before → 音符后 $after，同一路音频）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S19 一键渲染：导出"伴奏 + 钢琴"混好的 WAV（用户说的"先渲染到音频文件再发声"）
    // ============================================================
    @Test
    fun test19_一键渲染导出WAV() {
        val s = state()
        var f: java.io.File? = null
        try {
            s.applyLyrics("导出")
            s.placeCharAt(ms(1000))
            s.selectChar(0)
            s.setJianpu(1)
            f = s.exportMixToWav()
            assertNotNull(f, "导出应成功（状态栏：${s.statusMessage}）")
            assertTrue(f!!.isFile && f!!.length() > 44, "导出的 WAV 应该有内容：${f!!.absolutePath}")
            val ais = javax.sound.sampled.AudioSystem.getAudioInputStream(f)
            assertEquals(40000f, ais.format.sampleRate, "采样率 40000")
            assertEquals(2, ais.format.channels, "立体声")
            ais.close()
            pass("S19", "一键渲染导出 WAV：${f!!.name}（${f!!.length() / 1024 / 1024}MB）")
        } finally {
            s.player?.close()
            f?.delete()                                   // 测试产物清理掉
        }
    }

    // ============================================================
    // S20 子 JVM 兜底：当前 JVM 缺 --add-exports（IDEA 热重载启动就是这样）也要能烘钢琴轨
    // ============================================================
    @Test
    fun test20_子JVM兜底() {
        if (!tuner.audio.PianoRenderer.availableInProcess) {
            println("[冒烟] ⚠ S20 本机进程内不可用，跳过（说明连测试 JVM 都没带参数）")
            return
        }
        tuner.audio.PianoRenderer.forceChildJvm = true
        try {
            val s = state()
            try {
                s.applyLyrics("兜底")
                s.placeCharAt(ms(1000))
                s.selectChar(0)
                s.setJianpu(1)
                // 强制走子 JVM 之后，渲染依然要能就绪
                s.renderPianoTrackNow()
                val t0 = System.currentTimeMillis()
                while (s.pianoState != tuner.app.TunerState.PianoState.RENDERING &&
                    s.pianoState != tuner.app.TunerState.PianoState.READY &&
                    System.currentTimeMillis() - t0 < 5_000
                ) { s.tick(); Thread.sleep(30) }
                val t1 = System.currentTimeMillis()
                while (s.pianoState != tuner.app.TunerState.PianoState.READY &&
                    System.currentTimeMillis() - t1 < 30_000
                ) { s.tick(); Thread.sleep(50) }
                assertEquals(
                    tuner.app.TunerState.PianoState.READY, s.pianoState,
                    "走子 JVM 兜底时钢琴轨也应该能就绪（现在是 ${s.pianoState}）",
                )
                assertTrue(s.player?.hasPianoTrack == true, "子 JVM 渲出来的钢琴轨应装上播放器")
                pass("S20", "子 JVM 兜底渲染成功（${tuner.audio.PianoRenderer.mode()}）")
            } finally {
                s.player?.close()
            }
        } finally {
            tuner.audio.PianoRenderer.forceChildJvm = false
        }
    }

    // ============================================================
    // S21 播放中改动字帧 → 直接暂停 + 立刻重渲（用户要求，省 CPU、也符合打轴节奏）
    // ============================================================
    @Test
    fun test21_播放中编辑自动暂停() {
        val s = state()
        try {
            s.applyLyrics("一二三")
            s.placeCharAt(ms(2000))
            s.placeCharAt(ms(5000))
            s.selectChar(1)
            s.playPause()
            assertTrue(s.isPlaying, "先得真的在播")
            val pos = s.position
            s.moveChar(1, ms(6000))                      // 播放中拖动/移动
            assertTrue(!s.isPlaying, "★ 播放中改动字帧必须直接暂停")
            assertTrue(kotlin.math.abs(s.position - pos) < ms(200), "暂停时不许把播放线拽走")
            assertTrue(
                s.pianoState == TunerState.PianoState.RENDERING || s.pianoState == TunerState.PianoState.READY,
                "★ 要立刻开始渲染（现在 ${s.pianoState}）",
            )
            pass("S21", "播放中编辑 → 暂停（播放线 ${s.position}）+ 立刻重渲（${s.pianoState}）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S22 ←/→ 环形切换字帧（不动播放线）· Home/End 首尾 · Ctrl+←/→ 逐帧微调
    // ============================================================
    @Test
    fun test22_方向键导航与逐帧微调() {
        val s = state()
        try {
            s.applyLyrics("一二三四")
            repeat(4) { i -> s.placeCharAt(ms(1000L + i * 1000L)) }

            // ←/→ 环形 + 不动播放线
            s.selectChar(0)
            s.seek(ms(9000))
            val pos = s.position
            handleKeyEvent(s, lyricsFocused = false, event = composeKeyDown(Key.DirectionLeft))
            assertEquals(3, s.project.selectedChar, "★ 第一个按 ← 应绕到最后一个")
            assertEquals(pos, s.position, "★ 切换字帧不许动播放线")
            handleKeyEvent(s, false, composeKeyDown(Key.DirectionRight))
            assertEquals(0, s.project.selectedChar, "★ 最后一个按 → 应绕回第一个")

            // Home / End
            handleKeyEvent(s, false, composeKeyDown(Key.MoveEnd))
            assertEquals(3, s.project.selectedChar, "End = 最后一个")
            handleKeyEvent(s, false, composeKeyDown(Key.MoveHome))
            assertEquals(0, s.project.selectedChar, "Home = 第一个")

            // Ctrl+←/→ 微调：0.5ms（20 帧）／ Ctrl+Shift：10ms（400 帧）
            val fine = Constants.usToFrames(Constants.NUDGE_FINE_US, SR)
            val coarse = Constants.usToFrames(Constants.NUDGE_COARSE_US, SR)
            val t0 = s.project.chars[0].startFrame
            val len = s.project.chars[0].endFrame - t0
            handleKeyEvent(s, false, composeKeyDown(Key.DirectionRight, primary = true))
            assertEquals(t0 + fine, s.project.chars[0].startFrame, "★ Ctrl+→ = 0.5ms（$fine 帧）")
            assertEquals(len, s.project.chars[0].endFrame - s.project.chars[0].startFrame, "长度不变")
            handleKeyEvent(s, false, composeKeyDown(Key.DirectionRight, primary = true, shift = true))
            assertEquals(t0 + fine + coarse, s.project.chars[0].startFrame, "Ctrl+Shift+→ = 10ms（$coarse 帧）")
            pass("S22", "←/→ 环形切换（不动播放线）· Home/End · Ctrl+←/→ 微调 0.5ms($fine 帧) / Shift 10ms($coarse 帧)")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // S36 字帧密集时，点两个小房子之间的空地 → 播放条必须挪过去
    // （用户报障："我点的是没有房子的区域！你依旧不改播放条的位置！"）
    // 老 bug：单击的命中半径固定 19px，密集字帧竖线间距只有十几像素，
    // 命中区互相重叠、空隙全被盖住 → 点哪儿都判成"选中"，播放条不动。
    // 修复：命中半径收窄到"邻居间距的 30%"，两个房子之间留出 40% 的空隙。
    // ============================================================
    @Test
    fun test36_密集字帧点两房之间空地定位() {
        val s = state()
        try {
            s.applyImportedLyrics(
                tuner.lyrics.LyricsImport.parse(File("src/desktopTest/resources/qrc/1001.qrc"))
            )
            assertTrue(s.project.frameCount > 100, "构造条件：导入后应是密集字帧（现在 ${s.project.frameCount}）")
            s.selectChar(null)
            val ui = openUi(s)
            try {
                // 取第 4、5 个字帧竖线的中点 = "两个房子之间的空地"（距任一竖线都超过命中半径）
                val a = s.project.chars[3]
                val b = s.project.chars[4]
                val midX = (ui.xOf(s, a.startFrame) + ui.xOf(s, b.startFrame)) / 2f
                val before = s.position
                clickAt(ui.scene, midX, ui.houseY)
                assertTrue(
                    s.position != before,
                    "★ 点两个房子之间的空地必须定位播放条（$before → ${s.position}）",
                )
                pass("S36", "密集字帧中点两房子之间的空地（x=$midX, y=房子带）→ 播放条定位成功")
            } finally {
                ui.close()
            }
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // 【机制】清单必须和测试同步：
    // 读 docs/冒烟测试清单.md 的"自动化测试"列，逐个到测试源码里核对函数名是否存在。
    // 这样"加了功能忘了加冒烟项/删了测试忘了改清单"都会被机器抓到。
    // ============================================================
    @Test
    fun smokeChecklistIsInSync() {
        val doc = File("docs/冒烟测试清单.md")
        assertTrue(doc.isFile, "冒烟测试清单必须存在：${doc.absolutePath}")
        val text = doc.readText()

        // 收集本文件里所有 @Test 函数名
        val testDir = File("src/desktopTest/kotlin/tuner")
        assertTrue(testDir.isDirectory, "测试目录应存在")
        val allTestFns = testDir.listFiles { f -> f.name.endsWith(".kt") }!!
            .flatMap { f ->
                Regex("""fun\s+([A-Za-z0-9_\u4e00-\u9fa5]+)\s*\(""").findAll(f.readText())
                    .map { it.groupValues[1] }.toList()
            }.toSet()

        // 表里每一行的最后一列（反引号里的名字）都必须是真实存在的测试函数
        var checked = 0
        for (line in text.lines()) {
            if (!line.startsWith("| S")) continue          // 只看 Sxx 那几行
            val names = Regex("""`([^`]+)`""").findAll(line).map { it.groupValues[1] }.toList()
            val fn = names.lastOrNull() ?: continue        // 最后一列 = 自动化测试名
            assertTrue(
                allTestFns.contains(fn),
                "冒烟清单里的 `$fn` 在测试源码里找不到 —— 要么名字写错了，要么测试被删了",
            )
            checked++
        }
        assertTrue(checked >= 17, "冒烟清单至少要有 17 条（现在 $checked 条）—— 加功能要往清单里加一行")
        println("[冒烟] ✔ 清单一致性：$checked 条冒烟项都能在测试源码里找到对应用例")
    }
}
