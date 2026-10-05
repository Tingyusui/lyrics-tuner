// 测试用：MOD 工作目录的查找（纯测试辅助）。相对查找、绝不写死谁家的路径 —— 找不到只返回 null，
// 调用方跳过而不是红。曾写死开发机绝对路径，害得整组 MOD 测试在别的机器静默不跑，
// "mac 上 24bit 原曲解不了"（没装 ffmpeg → 退到会死循环的 jflac → 120 秒超时）这条真 bug 一直没被发现。
package tuner

import java.io.File

object TestMods {

    /** 找 MOD 工作目录；找不到返回 null（调用方据此跳过，不要当成失败） */
    fun dir(id: String): File? {
        var base: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(4) {
            val here = base ?: return@repeat
            val candidate = File(here, id)
            if (candidate.isDirectory) return candidate
            base = here.parentFile
        }
        val home = File(System.getProperty("user.home") ?: ".")
        for (sub in listOf("Mods", "mods", "音乐", "Music", "Downloads", "下载")) {
            val candidate = File(File(home, sub), id)
            if (candidate.isDirectory) return candidate
        }
        return null
    }

    /** 找不到就返回一个不存在的占位路径（测试里用 isDirectory 判在不在） */
    fun dirOrPlaceholder(id: String): File = dir(id) ?: File(id)
}
