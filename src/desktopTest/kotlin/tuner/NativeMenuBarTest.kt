// 顶部菜单栏：结构 + 加速键 + 动作（headless：Swing 组件构造是纯对象操作，不用真显示器）。
package tuner

import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import tuner.app.NativeMenuBar
import tuner.app.Shortcuts
import tuner.app.TunerState

class NativeMenuBarTest {

    private fun menu(bar: JMenuBar, name: String) =
        (0 until bar.menuCount).map { bar.getMenu(it) }.firstOrNull { it.text == name }

    /** 菜单名 → 项名；菜单名里带 "/" 表示子菜单路径（如 "视图/音轨"） */
    private fun findItem(bar: JMenuBar, path: String, itemLabel: String): JMenuItem? {
        val names = path.split("/")
        var m = menu(bar, names.first()) ?: return null
        for (n in names.drop(1)) {
            m = (0 until m.itemCount).mapNotNull { m.getItem(it) as? javax.swing.JMenu }.firstOrNull { it.text == n } ?: return null
        }
        return (0 until m.itemCount).mapNotNull { m.getItem(it) }.firstOrNull { it.text == itemLabel }
    }

    @Test
    fun menuHasEveryGroupAndMovedInCommand() {
        val bar = NativeMenuBar.build(TunerState())
        assertEquals(
            listOf("文件", "编辑", "播放", "调性", "打轴", "视图", "帮助"),
            (0 until bar.menuCount).map { bar.getMenu(it).text },
            "菜单分组（界面上原来的功能按钮都收进这里了）",
        )
        for (label in listOf("打开音频…", "打开 .rachel 工程…", "加载 MOD 文件夹…", "导入歌词 / 谱面…", "保存", "导出为 .rachel…", "导出 WAV…")) {
            assertNotNull(findItem(bar, "文件", label), "文件菜单缺「$label」")
        }
        assertNotNull(findItem(bar, "编辑", "撤回"))
        assertNotNull(findItem(bar, "编辑", "重做"))
        assertNotNull(findItem(bar, "播放", "播放 / 暂停（空格）"))
        for (s in listOf("0.5", "0.75", "1.0")) assertNotNull(findItem(bar, "播放", "倍速 ${s}x"), "倍速缺 $s")
        // 调性：界面上那 12 个 chip 搬到这里
        for (k in tuner.model.KEY_NAMES.indices) {
            val sharp = tuner.model.KEY_NAMES[k]
            val flat = tuner.model.KEY_NAMES_FLAT[k]
            assertNotNull(findItem(bar, "调性", if (sharp == flat) sharp else "$sharp/$flat"), "调性缺 $sharp")
        }
        assertNotNull(findItem(bar, "调性", "自动测调性"))
        // 打轴：原来界面上的 7 个按钮
        for (label in listOf(
            "捕捉字头（按起音铺初稿 / 已有字帧则吸附对齐）",
            "自动填谱（按旋律谱图填简谱）",
            "结尾吸附（音符结尾 = 下一个音符起点）",
            "整体八度 +1", "整体八度 −1",
            "找重复段（自动检测）", "谱面检查（可玩性）",
        )) {
            assertNotNull(findItem(bar, "打轴", label), "打轴菜单缺「$label」")
        }
        assertNotNull(findItem(bar, "视图", "旋律谱图"))
        for (label in listOf("原曲", "纯人声（原曲 − 伴奏）", "纯伴奏")) {
            assertNotNull(findItem(bar, "视图/音轨", label), "音轨子菜单缺「$label」")
        }
        assertNotNull(findItem(bar, "视图", "钢琴窗八度 +1"))
        assertNotNull(findItem(bar, "视图", "重渲钢琴轨（把钢琴混进播放流）"))
        assertNotNull(findItem(bar, "视图", "自动保存（最后一次编辑 2 秒后保存）"))
        assertNotNull(findItem(bar, "帮助", "使用帮助"))
    }

    @Test
    fun acceleratorsFollowThePlatformShortcutKey() {
        val bar = NativeMenuBar.build(TunerState())
        val expected = if (Shortcuts.primaryIsMeta) KeyEvent.META_DOWN_MASK else KeyEvent.CTRL_DOWN_MASK

        val save = findItem(bar, "文件", "保存")
        assertNotNull(save?.accelerator)
        assertTrue((save.accelerator.modifiers and expected) != 0, "保存的修饰键应是平台主修饰键")
        assertEquals(KeyEvent.VK_S, save.accelerator.keyCode)

        val export = findItem(bar, "文件", "导出为 .rachel…")
        assertNotNull(export?.accelerator)
        assertTrue((export.accelerator.modifiers and ActionEvent.SHIFT_MASK) != 0, "导出为… = ⇧⌘S")

        assertEquals(KeyEvent.VK_PAGE_UP, findItem(bar, "视图", "钢琴窗八度 +1")?.accelerator?.keyCode)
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

        fun click(path: String, label: String) = findItem(bar, path, label)!!.doClick()
        click("文件", "打开音频…"); assertTrue(audioDialog)
        click("文件", "打开 .rachel 工程…"); assertTrue(rachelDialog)
        click("文件", "加载 MOD 文件夹…"); assertTrue(modDialog)
        click("文件", "导入歌词 / 谱面…"); assertTrue(lyricsDialog)
        click("文件", "导出 WAV…"); assertTrue(wavExport)
    }

    /** 单选/复选菜单项驱动的是和界面同一份状态 */
    @Test
    fun radioAndCheckItemsDriveTheState() {
        val s = TestAudio.syntheticState(seconds = 5)
        val bar = NativeMenuBar.build(s)

        fun click(path: String, label: String) = findItem(bar, path, label)!!.doClick()
        click("调性", "D"); assertEquals(2, s.project.key, "点「调性 → D」应当定 D 调")
        click("调性", "C#/Db"); assertEquals(1, s.project.key)
        click("播放", "倍速 0.5x"); assertEquals(0.5f, s.speed)
        click("视图", "钢琴窗八度 +1"); assertEquals(5, s.octave)

        val before = s.showSpectrogram
        click("视图", "旋律谱图"); assertTrue(before != s.showSpectrogram, "谱图开关应当真的翻转")
        assertFalse(s.autoSave, "自动保存默认关")
        click("视图", "自动保存（最后一次编辑 2 秒后保存）"); assertTrue(s.autoSave, "菜单里的自动保存应当打开开关")
        click("视图", "自动保存（最后一次编辑 2 秒后保存）"); assertFalse(s.autoSave)
    }

    @Test
    fun saveAndUndoMenuItemsWorkOnRealState() {
        val s = TestAudio.syntheticState(seconds = 5)
        s.applyLyrics("菜单")
        s.placeCharAt(40_000L)
        val out = kotlin.io.path.createTempFile("menu-save", ".rachel").toFile().also { it.delete() }
        s.exportAsRachel(out)

        s.selectChar(0)
        s.setJianpu(7)
        val bar = NativeMenuBar.build(s)
        findItem(bar, "文件", "保存")!!.doClick()
        assertFalse(s.archiveDirty, "菜单保存后应当是干净的")
        val opened = tuner.lyrics.RachelPackager.open(out, java.io.File(System.getProperty("java.io.tmpdir"), "tuner-open-test"))
        assertEquals(7, opened.tuner.chars[0].jianpu, "★ 菜单里的保存真的写进了文件")

        s.deleteChar(0)
        assertEquals(0, s.project.chars.size)
        findItem(bar, "编辑", "撤回")!!.doClick()
        assertEquals(1, s.project.chars.size, "★ 菜单里的撤回把删掉的字帧放回来了")
        out.delete()
    }

    @Test
    fun doubleTriggeredSaveAndUndoStayHarmless() {
        // 菜单加速键与键盘处理可能都收到同一个 ⌘S/⌘Z
        val s = TestAudio.syntheticState(seconds = 5)
        s.applyLyrics("重复")
        s.placeCharAt(40_000L)
        val out = kotlin.io.path.createTempFile("menu-double", ".rachel").toFile().also { it.delete() }
        assertTrue(s.exportAsRachel(out), "导出应当成功：${s.statusMessage}")
        s.selectChar(0)
        s.setJianpu(2)
        s.saveRachel()
        s.saveRachel()
        assertFalse(s.archiveDirty, "重复保存后应当还是干净的")
        assertEquals(1, s.project.chars.size, "工程内容不许被搅乱")

        s.deleteChar(0)
        assertTrue(s.undoLastDelete(), "第一次撤销成功")
        assertEquals(1, s.project.chars.size)
        s.undoLastDelete()
        assertEquals(1, s.project.chars.size, "★ 重复撤销不许把工程弄坏")
        out.delete()
    }

    @Test
    fun menuBarIsBuiltWithoutARealDisplay() {
        val bar = NativeMenuBar.build(TunerState())
        assertTrue(bar.menuCount > 0, "菜单栏构建成功")
    }
}
