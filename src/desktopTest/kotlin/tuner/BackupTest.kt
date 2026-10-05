// 保存前自动备份：首次导出不产生备份、覆盖时上一版完整落到 .bak、
// 连续保存只滚动两代（.bak = 上一版、.bak.1 = 上上版）、备份失败只报告原因而**不拦保存**。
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
        val target = File(dir, "歌曲.rachel")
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
        // 失败要造得可靠：必须占成**非空目录**（只 mkdirs 空目录时 copyTo 竟然会"成功"，测试假通过）
        val bak = File(dir, "歌曲.rachel.bak")
        bak.mkdirs(); File(bak, "占位").writeText("x")
        val r = Backup.beforeOverwrite(target)
        assertFalse(r.made, "这种情形应报告失败（而不是假装备份成功）")
        assertTrue(r.problem != null, "★ 失败必须给出原因，不能静默（用户要知道这次没保住上一版）")
        println("[备份] 失败路径：made=${r.made} problem=${r.problem}")
    }
}
