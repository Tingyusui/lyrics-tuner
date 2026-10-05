// ============================================
// 【BackupTest.kt】保存前自动备份
//
// 守四件事：
//   ① 第一次导出（文件还不存在）→ 不产生备份；
//   ② 覆盖已有文件 → 上一版内容完整落到 .bak；
//   ③ 连续保存 → 滚动两代（.bak = 上一版、.bak.1 = 上上版），不会无限堆积；
//   ④ 备份失败**不能拦保存** —— 返回原因而不是抛异常。
// ============================================
package tuner

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tuner.app.Backup

class BackupTest {

    private fun tempDir(): File = Files.createTempDirectory("tuner-backup-test").toFile()

    @Test
    fun firstExportHasNothingToBackUp() {
        val dir = tempDir()
        val target = File(dir, "歌曲.rachel")          // 还不存在
        val r = Backup.beforeOverwrite(target)
        assertFalse(r.made, "第一次导出没有上一版可备份")
        assertNull(r.problem, "这不算失败")
        assertFalse(File(dir, "歌曲.rachel.bak").exists(), "不该凭空造出备份文件")
        println("[备份] 首次导出：不产生备份 ✓")
    }

    @Test
    fun overwriteKeepsThePreviousVersion() {
        val dir = tempDir()
        val target = File(dir, "歌曲.rachel")
        target.writeText("第一版内容")
        val r = Backup.beforeOverwrite(target)
        assertTrue(r.made, "应产生备份")
        val bak = File(dir, "歌曲.rachel.bak")
        assertTrue(bak.isFile, "备份文件要在 .rachel 旁边（不是 MOD 目录里）")
        assertEquals("第一版内容", bak.readText(), "★ 备份必须是**上一版**的完整内容")
        // 保存流程继续：写新内容
        target.writeText("第二版内容")
        assertEquals("第二版内容", target.readText())
        assertEquals("第一版内容", bak.readText(), "新内容不该污染备份")
        println("[备份] 覆盖保存：上一版已保住 ✓")
    }

    @Test
    fun rollingKeepsOnlyTwoGenerations() {
        val dir = tempDir()
        val target = File(dir, "歌曲.rachel")
        target.writeText("v1")
        Backup.beforeOverwrite(target); target.writeText("v2")
        Backup.beforeOverwrite(target); target.writeText("v3")
        Backup.beforeOverwrite(target); target.writeText("v4")
        assertEquals("v3", File(dir, "歌曲.rachel.bak").readText(), ".bak = 上一版")
        assertEquals("v2", File(dir, "歌曲.rachel.bak.1").readText(), ".bak.1 = 上上版")
        assertFalse(File(dir, "歌曲.rachel.bak.2").exists(), "★ 只滚动两代，不许无限堆积")
        println("[备份] 滚动两代：.bak=v3 / .bak.1=v2 ✓")
    }

    @Test
    fun backupFailureIsReportedButDoesNotThrow() {
        val dir = tempDir()
        val target = File(dir, "歌曲.rachel")
        target.writeText("内容")
        // 【失败的造法要可靠】把"备份目标"占成一个**非空目录** —— 用文件去覆盖非空目录必然失败
        // （第一版我只 mkdirs 了空目录，Kotlin 的 copyTo 竟然"成功"了，测试假通过）。
        val bak = File(dir, "歌曲.rachel.bak")
        bak.mkdirs(); File(bak, "占位").writeText("x")
        val r = Backup.beforeOverwrite(target)
        assertFalse(r.made, "这种情形应报告失败（而不是假装备份成功）")
        assertTrue(r.problem != null, "★ 失败必须给出原因，不能静默（用户要知道这次没保住上一版）")
        println("[备份] 失败路径：made=${r.made} problem=${r.problem}")
    }
}
