// ============================================
// 【DeleteSafetyTest.kt】误删防护：缩放/手势不再删字帧，删错了还能撤销
//
// 【来源】用户 2026-10-05 报障："我发现缩放这个操作竟然能意外删除字帧"。
// 两处修复各测一组：
//   ① 触发条件（ui/CleanClickGuard.kt）：右键删除必须是一次**干净的点击** ——
//      期间或之前不久有滚动/缩放、或按下滑动过，都不算；
//   ② 兜底（TunerState.undoLastDelete）：⌘/Ctrl+Z 把最近删掉的放回去，
//      但"删除之后又改过工程"时**拒绝**撤销（宁可不撤销，也不许把工程弄乱）。
//
// 时间全部由测试显式传入（守卫不读系统时钟），所以是确定性的。
// ============================================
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

    // ============================================================
    // 【一】守卫的纯逻辑：哪些"右键"算干净
    // ============================================================
    @Test
    fun cleanRightClickIsAccepted() {
        val g = CleanClickGuard()
        g.onPress(x = 100f, y = 50f, secondary = true)
        assertTrue(g.onRelease(nowMs = 10_000, x = 100f, y = 50f), "按下抬起同一处、没有滚动 → 算干净的点击")
    }

    @Test
    fun scrollDuringThePressInvalidatesIt() {
        // ★ 用户报障的场景：正在缩放（滚轮/触控板双指）时冒出来的右键
        val g = CleanClickGuard()
        g.onPress(x = 100f, y = 50f, secondary = true)
        g.onScroll(nowMs = 10_010)                       // 缩放/滚动插进来了
        assertFalse(g.onRelease(nowMs = 10_500, x = 100f, y = 50f), "★ 缩放期间的那次右键不许删东西")
    }

    @Test
    fun rightClickJustAfterScrollingIsIgnored() {
        // 触控板双指轻点（macOS 默认的右键）常常正好发生在一次滚动手势的收尾 —— 这是最危险的一种
        val g = CleanClickGuard()
        g.onScroll(nowMs = 10_000)                       // 刚滚完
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
        g.onPress(x = 100f, y = 50f, secondary = false)   // 左键
        assertFalse(g.onRelease(nowMs = 10_500, x = 100f, y = 50f), "左键不是右键 → 永远不删")
    }

    @Test
    fun releaseWithoutPressIsIgnored() {
        val g = CleanClickGuard()
        assertFalse(g.onRelease(nowMs = 10_000, x = 1f, y = 1f), "没有按下过的抬起 → 什么都不做（不残留状态）")
    }

    // ============================================================
    // 【二】手势层集成：干净的右键才真的删掉字帧
    //   （用合成音频造状态，不依赖那个 400MB 的真实素材）
    // ============================================================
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

        // ① 缩放中的右键：守卫拦下 → 不调用删除
        guard.onPress(x, 1f, secondary = true)
        guard.onScroll(nowMs = 1_000)
        if (guard.onRelease(nowMs = 1_100, x = x, y = 1f)) {
            g.onRightPress(s, x, width, glyphHalfW = 6f)
        }
        assertEquals(1, s.project.chars.size, "★ 缩放期间不该删掉字帧（用户报障的场景）")

        // ② 干净的右键：照旧删掉
        guard.onPress(x, 1f, secondary = true)
        if (guard.onRelease(nowMs = 9_000, x = x, y = 1f)) {
            g.onRightPress(s, x, width, glyphHalfW = 6f)
        }
        assertEquals(0, s.project.chars.size, "干净的右键仍然要能删（原来就有的功能）")
    }

    // ============================================================
    // 【三】撤销删除：误删了能一键放回去
    // ============================================================
    @Test
    fun undoPutsTheDeletedFrameBackExactly() {
        val s = TestAudio.syntheticState()
        s.applyLyrics("一二三")
        s.placeCharAt(40_000L)
        s.selectChar(0)
        s.setJianpu(3)                     // 填个简谱，验证撤销是"原样"回去
        s.placeCharAt(80_000L)             // 第二个字帧
        val framesBefore = s.project.chars.map { it.startFrame to it.endFrame }
        val jianpuBefore = s.project.chars.map { it.jianpu }
        val placedBefore = s.project.placedCount

        s.deleteChar(0)                    // 删掉第一个
        assertEquals(1, s.project.chars.size)
        assertTrue(s.canUndoDelete, "刚删完应该可以撤销")

        assertTrue(s.undoLastDelete(), "撤销应该成功")
        assertEquals(framesBefore, s.project.chars.map { it.startFrame to it.endFrame }, "★ 时间必须原样回来")
        assertEquals(jianpuBefore, s.project.chars.map { it.jianpu }, "★ 简谱也要原样回来")
        assertEquals(placedBefore, s.project.placedCount, "已打轴数量回到删除前")
        // 【语义升级（2026-10-05）】旧行为：撤销过一次就清空（canUndoDelete 变 false，防"反复撤同一个"）。
        // 新行为：历史栈 —— 撤销只是**往回走一步**，栈里可能还有更早的步骤（这正是用户要的"Z 一路撤回"）。
        // 所以这里改守"撤完仍然一致"：再撤一步是撤**更早**的操作（不会把刚才恢复的字帧又弄丢），
        // 撤到底之后才 false。
        assertEquals(2, s.project.chars.size, "撤销后字帧数应与删除前一致")
        // 再往回走一步 = 撤掉「新建第二个字帧」那一步 → 那个字帧本来就不该存在（1 个才对）。
        // ★ 我又把期望值算错了一次（以为"不该弄丢"）—— 历史栈的正确语义就是"撤掉那一步做过的事"。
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
        s.placeCharAt(200_000L)            // 删完之后又改了工程（新增一个字帧）
        // ============================================
        // 【语义升级（2026-10-05，用户要求"要让用户能够用 Z 撤回"）】
        // 旧行为：删完之后只要又改过工程就**拒绝撤销**（一次性快照只能保护"最近一次删除"）。
        // 新行为：真正的历史栈 —— Z **一路往回走**（先撤"新增 200000 那个字帧"，再撤"删除第一个"）。
        // 这条测试因此改成守"LIFO 顺序正确"：每一步撤回都回到它**之前**的状态。
        // ============================================
        assertTrue(s.canUndoDelete, "有历史就该能撤回（历史栈取代了「改过就拒绝」）")
        assertTrue(s.undoLastDelete(), "第一次撤回：撤掉「又新增的那个字帧」")
        // 【期望值要按 LIFO 算】历史里记的是"每一步**之前**的样子"：
        //   新增 200000 那一步之前 = 刚删完第一个（剩 1 个）
        assertEquals(1, s.project.chars.size, "撤回后回到「刚删完第一个」的状态（1 个字帧）")
        assertTrue(s.undoLastDelete(), "第二次撤回：撤掉「删除第一个」")
        assertEquals(2, s.project.chars.size, "★ 再撤一步，被删的字帧回来了（Z 能一路往回走）")
        assertTrue(s.statusMessage.contains("已撤回"), "状态栏要说清撤了什么：${s.statusMessage}")
    }

    @Test
    fun undoWithoutAnyEditIsHarmless() {
        // 【语义升级】原来是"没删过东西 → 撤不了"；现在是历史栈：**一次编辑都没做过**才撤不了。
        // （所以这里刻意不做任何编辑 —— 一编辑就有历史了，那是应该能撤的。）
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

    // ============================================================
    // 【四】键盘入口：主修饰键+Z 触发撤销（macOS = ⌘Z，Win/Linux = Ctrl+Z）
    // ============================================================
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
        // 顺带记一句：这里用的 Offset 只是为了让 import 有用（手势测试里用到）—— 见上面第二条
        assertNotNull(Offset(0f, 0f))
    }
}
