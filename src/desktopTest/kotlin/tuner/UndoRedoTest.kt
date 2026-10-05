// ============================================
// 【UndoRedoTest.kt】撤回 / 重做
//
// 【用户要求（2026-10-04）】"做好撤回重做逻辑，要让用户能够用 Z 撤回（mac 是 command，win 是 ctrl，懂我意思）"
//
// 守四件事：
//   ① 每种编辑都能撤回来（建/删/移动/填谱/改调性/关键帧）；
//   ② 重做能把它再做回去，且可反复（撤-重-撤-重）；
//   ③ 撤回后又编辑 → 重做链断掉（标准行为，否则会"重做出一个已被覆盖的状态"）；
//   ④ 快捷键真的接上了：⌘Z / Ctrl+Z 撤回、⇧Z 重做（平台主修饰键由 TestModifiers 给）。
// ============================================
package tuner

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import tuner.app.handleKeyEvent

@OptIn(androidx.compose.ui.InternalComposeUiApi::class)
class UndoRedoTest {

    /** 造一个够用的工程（1 个字帧 + 2 个字） */
    private fun state(): tuner.app.TunerState {
        val s = TestAudio.syntheticState(seconds = 8)
        s.applyLyrics("撤回重做")
        s.placeCharAt(40_000L)
        return s
    }

    @Test
    fun undoRestoresEveryKindOfEdit() {
        // ① 新建字帧 → 撤回
        val s = state()
        val n0 = s.project.chars.size
        s.placeCharAt(120_000L)
        assertEquals(n0 + 1, s.project.chars.size)
        assertTrue(s.undo(), "撤回新建")
        assertEquals(n0, s.project.chars.size, "★ 撤回后字帧数应回到建之前")

        // ② 删除字帧 → 撤回（这就是老的"撤回上一次删除"，现在走同一套历史）
        s.deleteChar(0)
        assertEquals(n0 - 1, s.project.chars.size)
        assertTrue(s.undo())
        assertEquals(n0, s.project.chars.size, "★ 撤回删除应把字帧放回来")

        // ③ 填简谱 → 撤回
        s.selectChar(0)
        s.setJianpu(5)
        assertEquals(5, s.project.chars[0].jianpu)
        assertTrue(s.undo())
        assertEquals(-1, s.project.chars[0].jianpu, "★ 撤回填谱应回到「没填」")

        // ④ 改调性 → 撤回
        val k0 = s.project.key
        s.setKey(7)
        assertEquals(7, s.project.key)
        assertTrue(s.undo())
        assertEquals(k0, s.project.key, "★ 撤回改调性应回原调")

        // ⑤ 移动字帧 → 撤回
        val start0 = s.project.chars[0].startFrame
        s.moveChar(0, start0 + 8000)
        assertEquals(start0 + 8000, s.project.chars[0].startFrame)
        assertTrue(s.undo())
        assertEquals(start0, s.project.chars[0].startFrame, "★ 撤回移动应回原位")
        println("[撤回] 建/删/填谱/改调/移动 —— 五类编辑全部撤回成功")
    }

    @Test
    fun redoBringsTheEditBackAndCanAlternate() {
        val s = state()
        s.selectChar(0)
        s.setJianpu(3)
        s.undo()
        assertEquals(-1, s.project.chars[0].jianpu)
        assertTrue(s.canRedo, "撤回后应该有可重做的")
        assertTrue(s.redo())
        assertEquals(3, s.project.chars[0].jianpu, "★ 重做应把简谱放回来")
        // 反复撤-重-撤-重
        s.undo(); assertEquals(-1, s.project.chars[0].jianpu)
        s.redo(); assertEquals(3, s.project.chars[0].jianpu)
        println("[撤回] 重做 + 反复交替 ✓")
    }

    @Test
    fun newEditAfterUndoClearsTheRedoChain() {
        val s = state()
        s.selectChar(0)
        s.setJianpu(3)
        s.undo()
        assertTrue(s.canRedo)
        s.setJianpu(6)                       // 撤回之后又编辑 → 重做链应断掉
        assertFalse(s.canRedo, "★ 撤后又编辑，重做链必须断（标准行为）")
        assertTrue(s.redo().not(), "重做应无效")
        s.undo()
        assertEquals(-1, s.project.chars[0].jianpu, "★ 撤回仍能回到「填 3 之前」的状态")
        println("[撤回] 撤后新编辑 → 重做链断掉 ✓")
    }

    @Test
    fun undoAndRedoAreSafeWhenNothingToDo() {
        val s = state()
        // 把一个刚建的状态的栈清空不现实（placeCharAt 已经记了一步），所以先撤到底
        var guard = 0
        while (s.undo() && guard++ < 50) { }
        assertFalse(s.canUndo, "撤到底之后不应还有可撤的")
        assertFalse(s.undo(), "★ 没有可撤时 undo() 必须返回 false（不能崩、不能乱改）")
        // 【注意】撤到底之后**重做是对的**：历史被搬到了重做栈里（这正是"反复撤/重"能work的原因）。
        // 我第一版在这里写了 `assertFalse(s.redo() || !s.canUndo)` —— 逻辑本身就自相矛盾（写错了），
        // 现在按正确语义断言：重做能一路做回去，做到底再重做才返回 false。
        assertTrue(s.canRedo, "撤到底时重做栈里应该有东西")
        var redoGuard = 0
        while (s.redo() && redoGuard++ < 50) { }
        assertFalse(s.canRedo, "重做到底之后不应还有可重做的")
        assertFalse(s.redo(), "★ 没有可重做时 redo() 必须返回 false")
        println("[撤回] 空栈安全 ✓（撤到底 ${guard} 步 / 重做到底 ${redoGuard} 步）")
    }

    @Test
    fun primaryZUndoesAndShiftPrimaryZRedoes() {
        // 【平台主修饰键】mac = ⌘ / Win-Linux = Ctrl（TestModifiers 给平台正确的组合）
        val s = state()
        s.selectChar(0)
        s.setJianpu(4)
        assertEquals(4, s.project.chars[0].jianpu)
        // ⌘Z / Ctrl+Z
        val undoKey = TestModifiers.primaryKey(Key.Z, shift = false)
        assertTrue(handleKeyEvent(s, lyricsFocused = false, event = undoKey), "⌘Z 应被我们处理")
        assertEquals(-1, s.project.chars[0].jianpu, "★ ⌘Z 要能撤回")
        // ⇧⌘Z / ⇧Ctrl+Z
        val redoKey = TestModifiers.primaryKey(Key.Z, shift = true)
        assertTrue(handleKeyEvent(s, lyricsFocused = false, event = redoKey), "⇧⌘Z 应被我们处理")
        assertEquals(4, s.project.chars[0].jianpu, "★ ⇧⌘Z 要能重做")
        println("[撤回] ⌘/Ctrl+Z 撤回 ✓ · ⇧+⌘/Ctrl+Z 重做 ✓")
    }
}
