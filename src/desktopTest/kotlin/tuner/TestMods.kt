// ============================================
// 【TestMods.kt】测试用：MOD 工作目录的查找（纯测试辅助，不是被测代码）
//
// 【为什么需要它】ModLoadTest 里原来写的是开发机上的绝对路径
//   （/home/atlantis/ylcsworkplace/lyrics-tuner/1201）——
//   换一台机器就是"本机没有 MOD（跳过）"，于是**整组 MOD 测试静默不跑**。
//   代价是实测出来的：macOS 上"24bit 原曲解不了"这个真 bug
//   （mac 没装 ffmpeg → 退到会死循环的 jflac → 120 秒超时），
//   就是因为这条覆盖在 mac 上从来没跑过，一直没被发现。
//   所以必须让它在**任何机器**上都能找到 MOD（找不到也只是跳过，不红）。
//
// 查找顺序（和 Constants.DEFAULT_AUDIO 同一个思路：相对查找，绝不写死谁家的路径）：
//   ① 当前工作目录往上的 1~3 层里的 <id>/      —— 工程目录里放 1201/，或工程上一级放
//   ② 当前工作目录里的 <id>/
//   ③ 用户主目录下这几个常见位置里的 <id>/      —— Mods / mods / 音乐 / Music / Downloads / 下载
// ============================================
package tuner

import java.io.File

object TestMods {

    /** 找 MOD 工作目录；找不到返回 null（调用方据此跳过，不要当成失败） */
    fun dir(id: String): File? {
        // ① 从当前工作目录往上找 3 层 + 当前目录本身
        var base: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(4) {
            val here = base ?: return@repeat
            val candidate = File(here, id)
            if (candidate.isDirectory) return candidate
            base = here.parentFile
        }
        // ② 用户主目录下的常见位置
        val home = File(System.getProperty("user.home") ?: ".")
        for (sub in listOf("Mods", "mods", "音乐", "Music", "Downloads", "下载")) {
            val candidate = File(File(home, sub), id)
            if (candidate.isDirectory) return candidate
        }
        return null
    }

    /** 找得到就返回目录，找不到返回一个"不存在的占位路径"（测试里用 isDirectory 判在不在） */
    fun dirOrPlaceholder(id: String): File = dir(id) ?: File(id)
}
