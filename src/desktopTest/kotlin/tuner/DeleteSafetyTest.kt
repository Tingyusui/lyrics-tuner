// 误删防护（用户报障"我发现缩放这个操作竟然能意外删除字帧"）：① 右键删除必须是一次**干净的点击** ——
// 期间或之前不久有滚动/缩放、或按下滑动过，都不算（ui/CleanClickGuard.kt）；
// ② ⌘/Ctrl+Z 走真正的历史栈，能把最近删掉的放回去。时间全由测试显式传入（守卫不读系统时钟），确定性。
package tuner

import androidx.compose.ui.geometry.Offset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import tuner.app.TunerState
import tuner.ui.CleanClickGuard
import tuner.ui.WaveformGestures

class DeleteSafetyTest {

    @Test
    fun cleanRightClickIsAccepted() {
        val g = CleanClickGuard()
        g.onPress(x = 100f, y = 50f, secondary = true)
        assertTrue(g.onRelease(nowMs = 10_000, x = 100f, y = 50f), "按下抬起同一处、没有滚动 → 算干净的点击")
    }

    @Test
    fun scrollDuringThePressInvalidatesIt() {
        // 用户报障的场景：正在缩放时冒出来的右键
        val g = CleanClickGuard()
        g.onPress(x = 100f, y = 50f, secondary = true)
        g.onScroll(nowMs = 10_010)
        assertFalse(g.onRelease(nowMs = 10_500, x = 100f, y = 50f), "★ 缩放期间的那次右键不许删东西")
    }

    @Test
    fun rightClickJustAfterScrollingIsIgnored() {
        // 触控板双指轻点（macOS 默认的右键）常发生在一次滚动手势的收尾 —— 最危险的一种
        val g = CleanClickGuard()
        g.onScroll(nowMs = 10_000)
        g.onPress(x = 100f, y = 50f, secondary = true)
        assertFalse(g.onRelease(nowMs = 10_100, x = 100f, y = 50f), "★ 刚滚完 100ms 内的右键不算（防手势收尾误触）")
    }

    @Test
    fun rightClickWellAfterScrollingIsAccepted() {
        val g = CleanClickGuard()
        g.onScroll(nowMs = 10_000)
        g.onPress(x = 100f, y = 50f, secondary = true)
        assertTrue(g.onRelease(nowMs = 10_900, x = 100f, y = 50f), "滚完很久之后的正常右键仍然要能删")
    }

    @Test
    fun movingDuringThePressInvalidatesIt() {
        val g = CleanClickGuard()
        g.onPress(x = 100f, y = 50f, secondary = true)
        assertFalse(g.onRelease(nowMs = 10_500, x = 130f, y = 50f), "按下后滑动了 30px → 不是点击（是擦洗/拖动）")
    }

    @Test
    fun leftClickNeverDeletes() {
        val g = CleanClickGuard()
        g.onPress(x = 100f, y = 50f, secondary = false)
        assertFalse(g.onRelease(nowMs = 10_500, x = 100f, y = 50f), "左键不是右键 → 永远不删")
    }

    @Test
    fun releaseWithoutPressIsIgnored() {
        val g = CleanClickGuard()
        assertFalse(g.onRelease(nowMs = 10_000, x = 1f, y = 1f), "没有按下过的抬起 → 什么都不做（不残留状态）")
    }

    // 手势层集成：干净的右键才真的删掉字帧（用合成音频造状态，不依赖 400MB 真实素材）
    @Test
    fun cleanRightClickStillDeletesAndScrollDoesNot() {
        val s = TestAudio.syntheticState()
        s.applyLyrics("一二三")
        s.placeCharAt(40_000L)
        s.resizeChar(0, "end", 80_000L)
        val g = WaveformGestures()
        val width = 1000f
        val x = s.timeline.xOf(40_000L, width)
        val guard = CleanClickGuard()

        // 缩放中的右键：守卫拦下 → 不调用删除
        guard.onPress(x, 1f, secondary = true)
        guard.onScroll(nowMs = 1_000)
        if (guard.onRelease(nowMs = 1_100, x = x, y = 1f)) {
            g.onRightPress(s, x, width, glyphHalfW = 6f)
        }
        assertEquals(1, s.project.chars.size, "★ 缩放期间不该删掉字帧（用户报障的场景）")

        // 干净的右键：照旧删掉
        guard.onPress(x, 1f, secondary = true)
        if (guard.onRelease(nowMs = 9_000, x = x, y = 1f)) {
            g.onRightPress(s, x, width, glyphHalfW = 6f)
        }
        assertEquals(0, s.project.chars.size, "干净的右键仍然要能删（原来就有的功能）")
    }

    // 撤销删除：误删了能一键放回去（现在是真正的历史栈，Z 能一路往回走）
    @Test
    fun undoPutsTheDeletedFrameBackExactly() {
        val s = TestAudio.syntheticState()
        s.applyLyrics("一二三")
        s.placeCharAt(40_000L)
        s.selectChar(0)
        s.setJianpu(3)                     // 填个简谱：验撤销是"原样"回去
        s.placeCharAt(80_000L)
        val framesBefore = s.project.chars.map { it.startFrame to it.endFrame }
        val jianpuBefore = s.project.chars.map { it.jianpu }
        val placedBefore = s.project.placedCount

        s.deleteChar(0)
        assertEquals(1, s.project.chars.size)
        assertTrue(s.canUndoDelete, "刚删完应该可以撤销")

        assertTrue(s.undoLastDelete(), "撤销应该成功")
        assertEquals(framesBefore, s.project.chars.map { it.startFrame to it.endFrame }, "★ 时间必须原样回来")
        assertEquals(jianpuBefore, s.project.chars.map { it.jianpu }, "★ 简谱也要原样回来")
        assertEquals(placedBefore, s.project.placedCount, "已打轴数量回到删除前")
        // 语义升级：旧行为是"撤销过一次就清空"（防反复撤同一个），现在是历史栈 —— 撤销只是往回走一步，
        // 栈里可能还有更早的步骤；所以撤完仍然一致，再撤一步撤的是**更早**的操作，撤到底才 false。
        assertEquals(2, s.project.chars.size, "撤销后字帧数应与删除前一致")
        // 再往回走一步 = 撤掉「新建第二个字帧」那一步（历史栈的语义就是"撤掉那一步做过的事"）
        s.undoLastDelete()
        assertEquals(1, s.project.chars.size, "撤更早的一步会撤掉那一步建的字帧（历史栈的正确行为）")
        assertTrue(s.statusMessage.contains("已撤回"), "状态栏要说清撤了什么：${s.statusMessage}")
        println("[误删防护] 撤销后：${s.project.chars.map { "${it.startFrame}-${it.endFrame} 简谱${it.jianpu}" }}")
    }

    @Test
    fun undoWalksBackwardsThroughLaterEdits() {
        val s = TestAudio.syntheticState()
        s.applyLyrics("一二三")
        s.placeCharAt(40_000L)
        s.placeCharAt(80_000L)
        s.deleteChar(0)
        s.placeCharAt(200_000L)            // 删完之后又改了工程
        // 语义升级（用户要求"要让用户能够用 Z 撤回"）：旧行为是"删完之后又改过工程就拒绝撤销"
        //（一次性快照只能保护最近一次删除）；现在 Z 一路往回走 —— 这里守 LIFO：每步撤回都回到它之前的状态。
        assertTrue(s.canUndoDelete, "有历史就该能撤回（历史栈取代了「改过就拒绝」）")
        assertTrue(s.undoLastDelete(), "第一次撤回：撤掉「又新增的那个字帧」")
        // 期望值按 LIFO 算：历史记的是"每一步**之前**的样子"——新增 200000 那一步之前 = 刚删完第一个（剩 1 个）
        assertEquals(1, s.project.chars.size, "撤回后回到「刚删完第一个」的状态（1 个字帧）")
        assertTrue(s.undoLastDelete(), "第二次撤回：撤掉「删除第一个」")
        assertEquals(2, s.project.chars.size, "★ 再撤一步，被删的字帧回来了（Z 能一路往回走）")
        assertTrue(s.statusMessage.contains("已撤回"), "状态栏要说清撤了什么：${s.statusMessage}")
    }

    @Test
    fun undoWithoutAnyEditIsHarmless() {
        // 语义升级：原来是"没删过东西 → 撤不了"，现在是历史栈 —— **一次编辑都没做过**才撤不了
        //（所以这里刻意不做任何编辑，一编辑就有历史、那是应该能撤的）
        val s = TestAudio.syntheticState()
        assertFalse(s.canUndoDelete, "刚建好、还没编辑过 → 没有可撤的")
        assertFalse(s.undoLastDelete(), "没有可撤时 → 返回 false（不崩、不乱动）")
        assertNotNull(s.statusMessage, "状态栏要给出反馈")
        assertEquals(0, s.project.chars.size, "工程内容不许被搅乱")
    }

    @Test
    fun undoAlsoWorksForKeyframes() {
        val s = TestAudio.syntheticState()
        s.addKeyframeAt(40_000L)
        assertEquals(1, s.project.keyframes.size)
        s.selectKeyframe(0)
        s.deleteSelectedKeyframe()
        assertEquals(0, s.project.keyframes.size)
        assertTrue(s.canUndoDelete, "关键帧删除也该能撤销")
        assertTrue(s.undoLastDelete(), "撤销关键帧删除")
        assertEquals(1, s.project.keyframes.size, "关键帧放回来了")
        assertEquals(40_000L, s.project.keyframes[0].frame, "帧位置原样回来")
    }

    // 键盘入口：主修饰键+Z 触发撤销（macOS = ⌘Z，Win/Linux = Ctrl+Z）
    @Test
    fun primaryZTriggersUndo() {
        val s = TestAudio.syntheticState()
        s.applyLyrics("一二")
        s.placeCharAt(40_000L)
        s.placeCharAt(80_000L)
        s.deleteChar(0)
        assertEquals(1, s.project.chars.size)

        val consumed = tuner.app.handleKeyEvent(
            s, lyricsFocused = false,
            event = TestModifiers.primaryKey(androidx.compose.ui.input.key.Key.Z),
        )
        assertTrue(consumed, "${TestModifiers.primaryName}+Z 应该被我们消费（撤销删除）")
        assertEquals(2, s.project.chars.size, "★ ${TestModifiers.primaryName}+Z 把删掉的放回来了")
    }

    @Test
    fun undoKeyIsGivenAwayWhileTypingLyrics() {
        val s = TestAudio.syntheticState()
        s.applyLyrics("一二")
        s.placeCharAt(40_000L)
        s.deleteChar(0)
        val consumed = tuner.app.handleKeyEvent(
            s, lyricsFocused = true,   // 光标在歌词框里 → 一个键都不抢
            event = TestModifiers.primaryKey(androidx.compose.ui.input.key.Key.Z),
        )
        assertFalse(consumed, "在歌词框里打字时，撤销键要留给文本框自己")
        assertEquals(0, s.project.chars.size, "我们不该动工程")
        // Offset 仅在下面这条占位断言里用到（手势测试也用它）
        assertNotNull(Offset(0f, 0f))
    }
}
