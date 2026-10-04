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
        assertFalse(s.canUndoDelete, "撤销过一次之后不能反复撤销同一个")
        println("[误删防护] 撤销后：${s.project.chars.map { "${it.startFrame}-${it.endFrame} 简谱${it.jianpu}" }}")
    }

    @Test
    fun undoRefusesWhenSomethingElseChangedInBetween() {
        val s = TestAudio.syntheticState()
        s.applyLyrics("一二三")
        s.placeCharAt(40_000L)
        s.placeCharAt(80_000L)
        s.deleteChar(0)
        s.placeCharAt(200_000L)            // 删完之后又改了工程（新增一个字帧）
        assertFalse(s.canUndoDelete, "又改过工程 → 不该允许撤销（否则可能破坏顺序不变式）")
        assertFalse(s.undoLastDelete(), "此时撤销应当被拒绝")
        assertTrue(s.statusMessage.contains("撤销不了"), "状态栏要说清为什么撤销不了：${s.statusMessage}")
        assertEquals(2, s.project.chars.size, "工程内容不许被搅乱")
    }

    @Test
    fun undoWithoutAnythingDeletedIsHarmless() {
        val s = TestAudio.syntheticState()
        s.applyLyrics("一")
        s.placeCharAt(40_000L)
        assertFalse(s.undoLastDelete(), "没删过东西 → 返回 false（不崩、不乱动）")
        assertNotNull(s.statusMessage)
        assertEquals(1, s.project.chars.size)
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
