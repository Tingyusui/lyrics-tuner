// ============================================
// 【NativeMenuBarTest.kt】顶部菜单栏的验证（headless：不弹真窗，只验结构与动作）
//
// 【为什么可以 headless】JMenuBar/JMenu 的**构建**不依赖显示器（Swing 组件构造是纯对象操作），
// 菜单项的**动作**是我们注入的 lambda —— 所以"菜单里有什么、点了调什么、加速键是什么"全部可测；
// "系统菜单栏装上后长什么样"没法离屏验，那层交给实机（macOS 顶栏）。
//
// 【验什么】
//   ① 菜单结构：文件/编辑/工程/视图四组 + 各菜单项（保存/导入/导出/撤销…）都在；
//   ② 加速键按平台口径：mac=⌘(META)、其他=Ctrl —— 由 AWT 的 menuShortcutKeyMaskEx 决定，
//      测试按真实平台断言（并验 ⇧⌘S 这种带 Shift 的组合）；
//   ③ 点菜单项 → 调的是状态里登记的回调/动作（用假回调验证，不弹真对话框）；
//   ④ 与键盘处理不冲突：⌘S 在菜单里也处理了，但键盘那条路的消费是幂等的（重复保存无害、
//      撤销是一次性的）—— 验证重复触发不会把状态弄坏。
// ============================================
package tuner

import androidx.compose.ui.input.key.Key
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import java.io.File
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import tuner.app.NativeMenuBar
import tuner.app.TunerState

class NativeMenuBarTest {

    /** 从菜单栏里找菜单项（按"菜单名 → 项名"）；找不到返回 null */
    private fun findItem(bar: JMenuBar, menuName: String, itemLabel: String): JMenuItem? {
        for (i in 0 until bar.menuCount) {
            val m = bar.getMenu(i)
            if (m.text == menuName) {
                for (j in 0 until m.itemCount) {
                    val it = m.getItem(j) ?: continue
                    if (it.text == itemLabel) return it
                }
            }
        }
        return null
    }

    @Test
    fun menuHasTheProfessionalFileStructure() {
        val s = TunerState()
        val bar = NativeMenuBar.build(s)
        // 【5 组】用户 2026-10-04："给所有的操作逻辑做一个帮助页，当然也放在顶栏。" → 多了「帮助」
        assertEquals(5, bar.menuCount, "应有 文件/编辑/工程/视图/帮助 五组")
        assertEquals("文件", bar.getMenu(0).text)
        // 保存/导入/导出这些工程动作必须在菜单里（用户："保存啊导入啊这些逻辑做的专业一些"）
        assertNotNull(findItem(bar, "文件", "打开音频…"), "打开音频要在菜单里")
        assertNotNull(findItem(bar, "文件", "打开 .rachel 工程…"), "打开 .rachel 要在菜单里")
        assertNotNull(findItem(bar, "文件", "加载 MOD 文件夹…"), "加载 MOD 要在菜单里")
        assertNotNull(findItem(bar, "文件", "导入歌词 / 谱面…"), "导入歌词要在菜单里")
        assertNotNull(findItem(bar, "文件", "保存"), "★ 保存要在菜单里")
        assertNotNull(findItem(bar, "文件", "导出为 .rachel…"), "导出为 .rachel 要在菜单里")
        assertNotNull(findItem(bar, "文件", "导出 WAV…"), "导出 WAV 要在菜单里")
        assertNotNull(findItem(bar, "编辑", "撤回"), "撤销要在菜单里")
        assertNotNull(findItem(bar, "工程", "测调性"), "测调性要在菜单里")
    }

    @Test
    fun acceleratorsFollowThePlatformShortcutKey() {
        val s = TunerState()
        val bar = NativeMenuBar.build(s)
        val mask = java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx   // mac=⌘ / 其他=Ctrl
        val save = findItem(bar, "文件", "保存")
        assertNotNull(save)
        val ks = save.accelerator
        assertNotNull(ks, "保存必须有加速键")
        // 【按平台断言】mac 上菜单加速键的修饰键是 META（⌘），其他平台是 CTRL —— AWT 自己给的口径
        val expected = if (tuner.app.Shortcuts.primaryIsMeta) KeyEvent.META_DOWN_MASK else KeyEvent.CTRL_DOWN_MASK
        assertTrue(
            (ks.modifiers and expected) != 0,
            "保存的加速键修饰键应含平台主修饰键（实际 ${ks.modifiers}，期望含 $expected）",
        )
        assertEquals(KeyEvent.VK_S, ks.keyCode, "保存 = S")
        // ⇧⌘S：导出为…要带 Shift
        val export = findItem(bar, "文件", "导出为 .rachel…")
        assertNotNull(export?.accelerator)
        assertTrue(
            (export!!.accelerator.modifiers and ActionEvent.SHIFT_MASK) != 0,
            "导出为…的加速键应带 Shift（= ⇧⌘S）",
        )
    }

    @Test
    fun menuItemsInvokeTheRegisteredActions() {
        val s = TunerState()
        var audioDialog = false; var rachelDialog = false; var modDialog = false
        var lyricsDialog = false; var wavExport = false
        s.openAudioDialog = { audioDialog = true }
        s.openRachelDialog = { rachelDialog = true }
        s.openModDialog = { modDialog = true }
        s.importLyricsDialog = { lyricsDialog = true }
        s.exportWavDialog = { wavExport = true }
        val bar = NativeMenuBar.build(s)

        fun click(menuName: String, label: String) {
            findItem(bar, menuName, label)!!.doClick()   // doClick 会触发 ActionListener（EDT 上同步执行）
        }
        click("文件", "打开音频…"); assertTrue(audioDialog, "打开音频 → 应弹音频对话框（登记的回调）")
        click("文件", "打开 .rachel 工程…"); assertTrue(rachelDialog, "打开 .rachel → 登记的回调")
        click("文件", "加载 MOD 文件夹…"); assertTrue(modDialog, "加载 MOD → 登记的回调")
        click("文件", "导入歌词 / 谱面…"); assertTrue(lyricsDialog, "导入歌词 → 登记的回调")
        click("文件", "导出 WAV…"); assertTrue(wavExport, "导出 WAV → 登记的回调")
    }

    @Test
    fun saveAndUndoMenuItemsWorkOnRealState() {
        val s = TestAudio.syntheticState(seconds = 5)
        s.applyLyrics("菜单")
        s.placeCharAt(40_000L)
        val out = kotlin.io.path.createTempFile("menu-save", ".rachel").toFile().also { it.delete() }
        s.exportAsRachel(out)

        // 保存：改一笔 → 点菜单"保存" → 文件里是最新数据
        s.selectChar(0)
        s.setJianpu(7)      // 简谱合法值 0..7（9 会被 setJianpu 拒绝 —— 第一次写错值了）
        val bar = NativeMenuBar.build(s)
        findItem(bar, "文件", "保存")!!.doClick()
        assertFalse(s.archiveDirty, "菜单保存后应当是干净的")
        val opened = tuner.lyrics.RachelPackager.open(out, java.io.File(System.getProperty("java.io.tmpdir"), "tuner-open-test"))
        assertEquals(7, opened.tuner.chars[0].jianpu, "★ 菜单里的保存真的写进了文件")

        // 撤销：删一个 → 点菜单"撤销" → 回来了
        s.deleteChar(0)
        assertEquals(0, s.project.chars.size)
        findItem(bar, "编辑", "撤回")!!.doClick()
        assertEquals(1, s.project.chars.size, "★ 菜单里的撤销把删掉的字帧放回来了")
        out.delete()
    }

    @Test
    fun doubleTriggeredSaveAndUndoStayHarmless() {
        // 菜单加速键与键盘处理可能都收到同一个 ⌘S/⌘Z —— 验证重复触发无害
        // （保存重复写一次文件：浪费但无害；撤销是一次性的：第二次是 no-op）
        val s = TestAudio.syntheticState(seconds = 5)
        s.applyLyrics("重复")
        s.placeCharAt(40_000L)
        val out = kotlin.io.path.createTempFile("menu-double", ".rachel").toFile().also { it.delete() }
        assertTrue(s.exportAsRachel(out), "导出应当成功：${s.statusMessage}")
        s.selectChar(0)
        s.setJianpu(2)
        s.saveRachel()
        s.saveRachel()                                  // 再来一次
        assertFalse(s.archiveDirty, "重复保存后应当还是干净的（状态栏：${s.statusMessage} · 目标=${s.currentArchive}）")
        assertEquals(1, s.project.chars.size, "工程内容不许被搅乱（applyLyrics 2 个字 + 1 个字帧）")

        // ============================================
        // 【语义升级（2026-10-05）】原来这里是"一次性快照"：撤销一次就清空，第二次是 no-op。
        // 现在 ⌘Z 背后是**真正的历史栈**（app/EditHistory.kt）—— 第二次撤销撤的是**更早那一步**，
        // 所以"no-op"这条断言不再成立；改守"重复撤销不会把工程弄坏 + 能一路撤回"。
        // ============================================
        s.deleteChar(0)
        assertTrue(s.undoLastDelete(), "第一次撤销成功")
        assertEquals(1, s.project.chars.size, "被删的字帧回来了")
        val before = s.project.chars.size
        s.undoLastDelete()                                  // 再往回走一步（撤更早的编辑）
        assertTrue(s.project.chars.size <= before, "★ 重复撤销不许把工程弄坏（数量只会减不会乱涨）")
        assertTrue(s.statusMessage.isNotEmpty(), "状态栏要有反馈")
        out.delete()
    }

    @Test
    fun menuBarIsBuiltWithoutARealDisplay() {
        // headless 构建本身不该抛（Swing 组件构造是纯对象操作）
        val bar = NativeMenuBar.build(TunerState())
        assertTrue(bar.menuCount > 0, "菜单栏构建成功")
    }
}
