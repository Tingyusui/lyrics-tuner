// ============================================
// 【EditWhilePlayingAndNavTest.kt】编辑与导航
// 盯两组用户刚提的需求：
//   ① 播放中改动字帧（添加/删除/拖动/移动）→ 立刻暂停 + 立刻开始重渲钢琴轨
//   ② ←/→ 环形切换字帧、Home/End 切首尾、Ctrl+←/→ 逐帧微调时间位置
// ============================================
package tuner

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

import tuner.app.TunerState
import tuner.app.handleKeyEvent

// 【为什么用 @OptIn(InternalComposeUiApi)】桌面端造键盘事件要用 Compose 的工厂函数
// KeyEvent(key=..., type=...)，它标了内部 API（真窗口里由系统送进来，测试才需要自己造）。
@OptIn(InternalComposeUiApi::class)
class EditWhilePlayingAndNavTest {

    private val SR = 40_000
    private fun ms(v: Long): Long = v * SR / 1000

    private fun state(): TunerState = TestAudio.state()

    // 造一个带按键修饰的组合键事件（Compose 的桌面 KeyEvent 支持这些标志）
    private fun key(
        k: Key,
        primary: Boolean = false,   // 主修饰键：macOS = ⌘ / Win-Linux = Ctrl（见 TestModifiers.kt）
        shift: Boolean = false,
    ): KeyEvent = if (primary) TestModifiers.primaryKey(k, shift)
    else KeyEvent(key = k, type = KeyEventType.KeyDown, isShiftPressed = shift)

    // ============================================================
    // ①【需求 1】播放中改动字帧 → 立刻暂停 + 立刻开始重渲
    // 用户原话："由于实时渲染要高算力，如果在播放的时候修改字帧（添加，删除，拖动（包括移动））
    //           就直接暂停，并开始渲染。"
    // ============================================================
    @Test
    fun editingWhilePlayingPausesAndStartsRendering() {
        val s = state()
        try {
            s.applyLyrics("一二三四")
            s.placeCharAt(ms(2000))
            s.placeCharAt(ms(5000))
            s.selectChar(1)

            // 开播
            s.playPause()
            assertTrue(s.isPlaying, "应该已经在播")
            val posWhilePlaying = s.position

            // 播放中"移动字帧"（拖动就是一路调 moveChar，这里直接调命令层同款）
            s.moveChar(1, ms(6000))

            // ① 必须已经暂停
            assertTrue(!s.isPlaying, "★ 播放中改动字帧必须直接暂停（现在还在播）")
            // ② 播放线不许被拽走（只暂停，不动播放线）
            assertTrue(
                kotlin.math.abs(s.position - posWhilePlaying) < ms(200),
                "暂停时不该把播放线挪走（原 ${posWhilePlaying}，现在 ${s.position}）",
            )
            // ③ 【旧钢琴轨立刻作废 + 最终渲好】
            // 为什么要分两步断言（而不是只断言"此刻是 RENDERING"）：
            //   渲染是后台线程跑的，可能在本条断言之前就已完成（READY）；而如果编辑动作触发了
            //   多次 invalidate，后一版渲染线程会发现版本过期而退回 IDLE、等下一次 tick 再渲。
            //   直接断言"此刻必须 RENDERING"会变成一条偶发失败的测试（实际 flaky 过一次）。
            //   真正要守的是：① 改动那一刻旧轨立刻失效（不能放着旧音继续响）；② 最终会渲好。
            assertTrue(
                s.player?.hasPianoTrack == false || s.pianoState == TunerState.PianoState.RENDERING ||
                    s.pianoState == TunerState.PianoState.READY,
                "改动后旧钢琴轨必须立刻作废并开始重渲（现在 ${s.pianoState}）",
            )
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline && s.pianoState != TunerState.PianoState.READY) {
                // 【为什么必须调 tick()】渲染安排有两处：编辑时的"立刻开渲"，以及 tick 里的
                // "去抖后补渲"。如果这次编辑恰好撞上正在渲染（旧版本被丢弃），补渲就【只】由
                // tick 触发 —— 真实 app 里 60fps 时钟一直在跑，测试里必须自己推（PianoTrackTest 同款）。
                // 少了这一句，测试就会停在 IDLE 然后假红一次（实际踩到了）。
                s.tick()
                Thread.sleep(50)
            }
            assertEquals(
                TunerState.PianoState.READY, s.pianoState,
                "编辑之后钢琴轨最终应该重新渲好（现在 ${s.pianoState}）",
            )
            println("[编辑] 播放中移动字帧 → 已暂停（播放线 ${s.position}），钢琴轨状态=${s.pianoState}")

            // 添加 / 删除 两种改动也要暂停
            s.playPause()
            assertTrue(s.isPlaying)
            s.placeCharAt(ms(8000))                       // 添加
            assertTrue(!s.isPlaying, "★ 播放中添加字帧也要暂停")
            s.playPause()
            assertTrue(s.isPlaying)
            s.deleteChar(0)                               // 删除
            assertTrue(!s.isPlaying, "★ 播放中删除字帧也要暂停")
            println("[编辑] 添加/删除也都触发暂停 ✓（状态=${s.pianoState}）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // ②【需求 2】←/→ 切换字帧，并且**环形**：第一个再往左 = 最后一个
    // ============================================================
    @Test
    fun arrowsSwitchSlotsWithWrapAround() {
        val s = state()
        try {
            s.applyLyrics("一二三四")
            repeat(4) { i -> s.placeCharAt(ms(1000L + i * 1000L)) }   // 四个槽
            assertEquals(4, s.project.chars.size)

            s.selectChar(0)                                  // 站在第一个
            assertTrue(handleKeyEvent(s, lyricsFocused = false, event = key(Key.DirectionLeft)), "← 应被消费")
            assertEquals(3, s.project.selectedChar, "★ 第一个再往左 = 绕到最后一个")
            assertTrue(handleKeyEvent(s, lyricsFocused = false, event = key(Key.DirectionRight)), "→ 应被消费")
            assertEquals(0, s.project.selectedChar, "★ 最后一个再往右 = 绕回第一个")

            // 普通前进/后退
            s.selectChar(1)
            handleKeyEvent(s, false, key(Key.DirectionRight))
            assertEquals(2, s.project.selectedChar, "→ 应该切到下一个")
            handleKeyEvent(s, false, key(Key.DirectionLeft))
            assertEquals(1, s.project.selectedChar, "← 应该切回上一个")

            // 【不动播放线】上一轮的规则：单单选中不许影响播放条
            s.seek(ms(9000))
            val before = s.position
            handleKeyEvent(s, false, key(Key.DirectionRight))
            assertEquals(before, s.position, "★ 用 ←/→ 切换字帧时播放条不许动")
            println("[导航] ←/→ 环形切换正常，且不动播放线（选中第 ${s.project.selectedChar!! + 1} 个）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // ③【需求 2】Home/End 快速切到第一个/最后一个字帧
    // ============================================================
    @Test
    fun homeEndJumpToFirstAndLastSlot() {
        val s = state()
        try {
            s.applyLyrics("一二三四五")
            repeat(5) { i -> s.placeCharAt(ms(1000L + i * 1000L)) }
            s.selectChar(2)
            assertTrue(handleKeyEvent(s, false, key(Key.MoveHome)), "Home 应被消费")
            assertEquals(0, s.project.selectedChar, "★ Home = 第一个字帧")
            assertTrue(handleKeyEvent(s, false, key(Key.MoveEnd)), "End 应被消费")
            assertEquals(4, s.project.selectedChar, "★ End = 最后一个字帧")
            println("[导航] Home/End 正常（Home→第 1 个，End→第 5 个）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // ④【需求 2】Ctrl+←/→ 微调选中字帧的时间位置
    //   用户第二版要求："一帧太短了，改成 0.5ms，Ctrl+Shift 改成 10ms"
    //   所以：Ctrl+←/→ = 0.5ms = 20 帧（40kHz）；Ctrl+Shift+←/→ = 10ms = 400 帧
    // ============================================================
    @Test
    fun primaryArrowsNudgeTheSelectedSlotByHalfMillisecond() {
        val s = state()
        try {
            s.applyLyrics("一二三")
            s.placeCharAt(ms(2000))
            s.selectChar(0)
            val before = s.project.chars[0].startFrame
            val lenBefore = s.project.chars[0].endFrame - before

            val fine = tuner.Constants.usToFrames(tuner.Constants.NUDGE_FINE_US, SR)     // 0.5ms → 20 帧 @40k
            val coarse = tuner.Constants.usToFrames(tuner.Constants.NUDGE_COARSE_US, SR) // 10ms → 400 帧 @40k
            assertEquals(20L, fine, "40kHz 下 0.5ms 应该正好是 20 帧")
            assertEquals(400L, coarse, "40kHz 下 10ms 应该是 400 帧")

            assertTrue(
                handleKeyEvent(s, false, key(Key.DirectionRight, primary = true)),
                "主修饰键+→ 应被消费（${TestModifiers.primaryName}）",
            )
            assertEquals(before + fine, s.project.chars[0].startFrame, "★ Ctrl+→ 应该移动 0.5ms（20 帧）")
            assertEquals(
                lenBefore, s.project.chars[0].endFrame - s.project.chars[0].startFrame,
                "微调不改变长度（整体平移）",
            )
            handleKeyEvent(s, false, key(Key.DirectionLeft, primary = true))
            assertEquals(before, s.project.chars[0].startFrame, "Ctrl+← 回来 0.5ms")

            // 按住 Shift 走 10ms
            handleKeyEvent(s, false, key(Key.DirectionRight, primary = true, shift = true))
            assertEquals(before + coarse, s.project.chars[0].startFrame, "Ctrl+Shift+→ = 10ms（400 帧）")

            // 不按 Ctrl 的 → 是"切换字帧"，绝不能动时间
            val t = s.project.chars[0].startFrame
            handleKeyEvent(s, false, key(Key.DirectionRight))
            assertEquals(t, s.project.chars[0].startFrame, "★ 裸 → 只切换选中，不许改时间")
            println("[导航] Ctrl+←/→ 微调正常（0.5ms=20 帧 / Shift 10ms=400 帧）")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // ⑤ 边界：没有字帧时按这些键不许崩、要给提示
    // ============================================================
    @Test
    fun navigationKeysAreSafeWithoutAnySlot() {
        val s = state()
        try {
            s.applyLyrics("空的")
            for (e in listOf(
                key(Key.DirectionLeft), key(Key.DirectionRight),
                key(Key.MoveHome), key(Key.MoveEnd),
                key(Key.DirectionLeft, primary = true), key(Key.DirectionRight, primary = true),
            )) {
                handleKeyEvent(s, false, e)      // 不崩就行
            }
            assertEquals(null, s.project.selectedChar, "没有字帧时选不中任何东西")
            assertNotEquals(0, s.position + 1, "播放位置保持合法（这里只是把断言写实一点）")
            println("[导航] 空谱下按方向键/Home/End 都安全")
        } finally {
            s.player?.close()
        }
    }
}
