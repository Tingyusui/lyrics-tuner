// ============================================
// 【KeyInputTest.kt】键盘输入 + "改了数据有没有通知界面重画"
// 用户报障："实测键盘输入无效，没有出现简谱"、"右键删除要及时删除不能等我播放再刷新 ui"。
// 这两个毛病其实是【同一类】：命令执行了，但界面没被通知重画。
// 所以这里两头都测：
//   ① 键盘事件能不能走到命令（handleKeyEvent 链路）
//   ② 命令有没有把 editRevision +1（界面就是靠这个值当重画开关的）
// 【为什么不开窗口】这些是纯逻辑，不需要音频设备/窗口，跑得快；真窗口的端到端
// 验证在 UiRenderTest.keyboardDigitReachesTheScreenEndToEnd。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.KeyEventType
import tuner.app.TunerState
import tuner.app.handleKeyEvent

// 【为什么用 @OptIn(InternalComposeUiApi)】
// 桌面端造一个 Compose 键盘事件要用 Compose 的工厂函数 KeyEvent(key=..., type=...)，
// 它被标成"内部 API"。测试里正好需要这个能力（真窗口里的事件由系统送进来，不用我们造）。
@OptIn(InternalComposeUiApi::class)
class KeyInputTest {

    // 造一个"按下某个键"的 Compose 键盘事件（可带 Shift）
    private fun keyDown(key: Key, shift: Boolean = false): KeyEvent =
        KeyEvent(
            key = key,
            type = KeyEventType.KeyDown,   // 只处理按下（handleKeyEvent 会忽略抬起）
            isShiftPressed = shift,
        )

    // 一个"没有音频、只有歌词"的状态：验证快捷键不依赖音频/播放
    // 【注意新模型】歌词不产生字帧；这里手动往工程里塞一个时间槽 ——
    // 好让"输简谱/加八度点"这类命令有对象可用，同时保持"没有音频也照样能用"这条性质。
    private fun lyricState(text: String): TunerState {
        val s = TunerState()
        s.applyLyrics(text)                                   // 解析歌词（只产生"字"）
        s.project.chars.add(tuner.model.CharFrame(0L, 12000L)) // 手动加一个时间槽（0~300ms）
        s.selectChar(0)
        return s
    }

    // ============================================
    // 【测试 1】没载入音频、没播放，数字键也要能输简谱
    // （以前 handleKeyEvent 第一行就是 "没音频就全部返回 false"，什么都没法干）
    // ============================================
    @Test
    fun digitKeysWorkWithoutAudioOrPlayback() {
        val s = lyricState("简谱")
        assertFalse(s.isPlaying, "这个测试必须在暂停状态跑")
        assertEquals(null, s.audio, "构造条件：故意不载入音频")

        s.selectChar(0)                               // 选中第一个字
        val ok = handleKeyEvent(s, lyricsFocused = false, event = keyDown(Key.Six))
        assertTrue(ok, "数字键应该被处理（返回 true）")
        assertEquals(6, s.project.chars[0].jianpu, "按 6 应该把简谱写进选中的字帧")

        // 小键盘也要认
        handleKeyEvent(s, false, keyDown(Key.NumPad3))
        assertEquals(3, s.project.chars[0].jianpu, "小键盘 3 也应该认")

        // 0 = 休止符
        handleKeyEvent(s, false, keyDown(Key.Zero))
        assertEquals(0, s.project.chars[0].jianpu, "0 = 休止符（不是「没输入」）")

        // Shift+0 = 清空（必须排在"0 = 休止符"之前判断，否则永远清不掉）
        handleKeyEvent(s, false, keyDown(Key.Zero, shift = true))
        assertEquals(-1, s.project.chars[0].jianpu, "Shift+0 应该清空简谱")
    }

    // ============================================
    // 【测试 2】↑/↓ 直接改"高低八度点"（用户明确要求），且夹在 ±2
    // ============================================
    @Test
    fun arrowKeysChangeJianpuOctaveDots() {
        val s = lyricState("八度")
        s.selectChar(0)
        val audioOctaveBefore = s.octave

        handleKeyEvent(s, false, keyDown(Key.DirectionUp))
        assertEquals(1, s.project.chars[0].jianpuOctave, "↑ 应该给选中的字加一个高八度点")
        handleKeyEvent(s, false, keyDown(Key.DirectionUp))
        assertEquals(2, s.project.chars[0].jianpuOctave, "↑ 第二次 = 两个点")
        handleKeyEvent(s, false, keyDown(Key.DirectionUp))
        assertEquals(2, s.project.chars[0].jianpuOctave, "两个点就是上限，再按不变")

        handleKeyEvent(s, false, keyDown(Key.DirectionDown))
        assertEquals(1, s.project.chars[0].jianpuOctave, "↓ 应该减一个点")
        handleKeyEvent(s, false, keyDown(Key.DirectionDown))
        handleKeyEvent(s, false, keyDown(Key.DirectionDown))
        assertEquals(-1, s.project.chars[0].jianpuOctave, "降到 0 再按 ↓ = 低八度点")

        // 【关键】↑/↓ 现在不该再动钢琴卷帘的八度了（那个挪到 PageUp/PageDown）
        assertEquals(audioOctaveBefore, s.octave, "↑/↓ 不应该再改钢琴卷帘八度")
        handleKeyEvent(s, false, keyDown(Key.PageUp))
        assertEquals(audioOctaveBefore + 1, s.octave, "PageUp 才是钢琴卷帘八度 +1")
    }

    // ============================================
    // 【测试 3】每一种"改数据"的操作都必须把 editRevision 顶上去
    // 界面把这个值当 key 用：它不变，界面就不会重画（=用户看到的"删了没反应"）
    // ============================================
    @Test
    fun everyEditBumpsEditRevision() {
        // 用"音频已就位"的状态：放置字帧/加音符/加关键帧都要落在时间轴上，
        // 没有音频时 requireTimeline() 会拒绝（那是另一条测试管的）
        val s = TestAudio.state()
        s.applyLyrics("改数据")
        var rev = s.editRevision

        // 小工具：执行一个操作，断言版本号必须变大
        fun mustBump(name: String, block: () -> Unit) {
            val before = s.editRevision
            block()
            val after = s.editRevision
            println("[重画开关] $name：editRevision $before → $after")
            assertTrue(after > before, "「$name」没有把 editRevision 顶上去 → 界面不会重画")
            rev = after
        }

        mustBump("放置字帧") { s.placeCharAt(40000L) }
        mustBump("选中字帧") { s.selectChar(0) }
        mustBump("微调字帧") { s.nudgeChar(4000L) }
        mustBump("改字帧边界") { s.resizeChar(0, "end", 40000L * 2) }
        mustBump("移动字帧") { s.moveChar(0, 40000L * 3) }
        mustBump("切换字帧") { s.cycleChar(1) }
        mustBump("写简谱") { s.setJianpu(5) }
        mustBump("加八度点") { s.changeJianpuOctave(1) }
        mustBump("清空简谱") { s.clearJianpu() }
        mustBump("删字帧") { s.deleteChar(0) }

        // 调性 / 关键帧那几条也走一遍
        mustBump("放置字帧2") { s.placeCharAt(40000L * 4) }
        mustBump("定调性") { s.setKey(3) }              // 新模型：全曲调性（Eb 调）
        mustBump("换回 C 调") { s.setKey(0) }
        mustBump("加变调关键帧") { s.addKeyframeAt(0L) }
        mustBump("选中关键帧") { s.selectKeyframe(0) }
        mustBump("改变调") { s.changeKeyframe(2) }
        mustBump("删变调关键帧") { s.deleteSelectedKeyframe() }
        mustBump("重新生成字帧") { s.applyLyrics("重来一次") }

        assertTrue(rev > 0, "整轮操作下来 editRevision 必须一直增长")
    }
    // ============================================
    // 【测试】光标在歌词框里时，全局快捷键一个都不许抢
    // 用户报障："textbox 就用不了，什么全选、复制、粘贴都用不了"
    // 根因：以前 Ctrl 组合照旧走全局分支，Ctrl+A 掉进"钢琴键位"被当成"打一个 C 音"消费掉了，
    //       文本框根本收不到 → Ctrl+A/C/V/X/Z 全失效。
    // ============================================
    @Test
    fun lyricsBoxOwnsEveryKeyWhileTyping() {
        val s = TestAudio.state()
        s.applyLyrics("一二三")
        s.project.chars.add(tuner.model.CharFrame(0L, 12000L))   // 新模型：字帧要自己建（这里手动加一个）
        s.selectChar(0)

        // 造一个带"主修饰键"的按键事件（macOS = ⌘ / Win-Linux = Ctrl，见 TestModifiers.kt）
        fun primaryKey(key: Key): KeyEvent = TestModifiers.primaryKey(key)

        val keys = listOf(
            Key.A, Key.C, Key.V, Key.X, Key.Z,          // 全选/复制/粘贴/剪切/撤销
            Key.S, Key.D, Key.F,                        // 会被误当成钢琴键位的字母
            Key.DirectionLeft, Key.DirectionRight,      // 文本框里是"按词移动光标"
        )
        for (k in keys) {
            val consumed = handleKeyEvent(s, lyricsFocused = true, event = primaryKey(k))
            assertFalse(consumed, "歌词框打字时不应该抢 Ctrl+$k（否则文本框的全选/复制/粘贴就废了）")
        }
        // 普通键（字母/空格/数字）同样要让位
        for (k in listOf(Key.A, Key.Spacebar, Key.One, Key.Tab)) {
            assertFalse(
                handleKeyEvent(s, lyricsFocused = true, event = keyDown(k)),
                "歌词框打字时不应该抢 $k",
            )
        }

        // 【不能有副作用】上面那一堆键一个简谱都不该打出来
        // （新模型里字母键已经完全不参与输入了：A-K 的"钢琴键位"是上一版的东西，已删除）
        val filled = s.project.chars.count { it.jianpu != tuner.model.JIANPU_EMPTY }
        println("[焦点让位] 打字状态下按了一堆键之后：填了简谱的槽=$filled，播放中=${s.isPlaying}，简谱=${s.project.chars[0].jianpu}")
        assertEquals(0, filled, "打字时按字母键不该往字帧里写简谱")
        assertFalse(s.isPlaying, "打字时空格不该把播放打开")

        // 【保险丝】就算焦点状态没同步（lyricsFocused = false），主修饰键+字母也不许抢
        // （macOS 上是 ⌘A/C/V/X，Win/Linux 上是 Ctrl+A/C/V/X —— 见 TestModifiers）
        // ★ Key.Z 不在清单里：⌘/Ctrl+Z 是我们自己的【撤回】快捷键（第五十一轮，用户要求"用 Z 撤回"）；
        // ★ Key.S 也不在：⌘/Ctrl+S 是我们自己的【保存】快捷键（第四十五轮，⌘S = 保存到当前 .rachel）。
        //   这两个都是"不在打字状态时该被我们消费"的功能键 —— 老断言"永远让位"写于它们之前，已过期。
        for (k in listOf(Key.A, Key.C, Key.V, Key.X, Key.F)) {
            assertFalse(
                handleKeyEvent(s, lyricsFocused = false, event = primaryKey(k)),
                "${TestModifiers.primaryName}+$k 属于文本编辑/系统，任何时候都不该被我们消费",
            )
        }
        // 而我们自己的"主修饰键+方向键"仍然要灵
        assertTrue(
            handleKeyEvent(s, lyricsFocused = false, event = primaryKey(Key.DirectionRight)),
            "${TestModifiers.primaryName}+→ 是我们的快捷键（微调选中字帧），没在打字时要生效",
        )

        // 反过来：光标不在歌词框里时，快捷键该灵还是灵（别为了修 bug 把功能关掉）
        s.selectChar(0)   // 简谱是写给"选中的字帧"的，先选一个
        assertTrue(handleKeyEvent(s, lyricsFocused = false, event = keyDown(Key.One)), "没在打字时数字键要能输简谱")
        assertEquals(1, s.project.chars[0].jianpu, "数字键应该写进简谱")

        // 【⌘/Ctrl+Z = 撤回 / ⌘/Ctrl+S = 保存】（放在最后：它们会真的改工程状态）
        // 不在打字状态时这两个是我们的快捷键，必须消费（前面 applyLyrics 推过撤回栈，撤回必成功）
        val revBefore = s.editRevision
        assertTrue(handleKeyEvent(s, lyricsFocused = false, event = primaryKey(Key.Z)), "⌘/Ctrl+Z 是撤回快捷键，不在打字状态时要消费")
        assertTrue(s.editRevision != revBefore || s.project.lyricCount != 3, "⌘/Ctrl+Z 应该真的撤回了一次（改歌词入栈过）")
        assertTrue(handleKeyEvent(s, lyricsFocused = false, event = primaryKey(Key.S)), "⌘/Ctrl+S 是保存快捷键，不在打字状态时要消费")
        s.player?.close()
    }

}
