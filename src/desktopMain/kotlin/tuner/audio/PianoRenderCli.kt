// ============================================
// 【PianoRenderCli.kt】离线渲染的"命令行模式"（给主程序当子进程用）
//
// 【为什么需要它 —— 一个真实的坑】
// 离线渲染要调 Gervill 的拉模式接口（com.sun.media.sound.AudioSynthesizer），
// 那在 JDK 内部包里，必须给 JVM 加：--add-exports=java.desktop/com.sun.media.sound=ALL-UNNAMED
//
// 我们已经在 build.gradle.kts 里给 `:run` 和测试加上了这个参数，但是：
//   ★ IDEA 的 Compose Hot Reload 运行路径【完全不传】compose.desktop.application.jvmArgs ★
// （实测：重新生成 build/run/desktopMain/desktopMain.argfile，里面 skiko、prefs、
//   --add-exports 一个都没有）。用户就是这样在 IDEA 里跑，于是"钢琴轨"显示"实时"、功能悄悄降级。
//
// 【解决思路】不去求用户改 IDEA 配置，也不去猜各家启动器怎么传参数 ——
// 主程序发现"当前 JVM 拿不到拉模式"时，**自己再拉一个带参数的子 JVM** 来干这件渲染活：
//   java --add-exports=... -cp <和主程序一样的 classpath> tuner.audio.PianoRenderCli <请求文件> <输出文件>
// 子 JVM 只做纯计算（读请求 → 渲染 → 写 PCM），不碰界面、不碰声卡，
// 所以不管用户是从 IDEA、run.sh、还是双击打包好的程序启动的，这条路都能用。
//
// 【协议】全是纯文本 + 裸 PCM，够简单也够稳：
//   请求文件：第一行 "sampleRate totalFrames noteCount"，之后每行 "pitch startFrame endFrame"
//   输出文件：单声道 16bit 小端裸 PCM（第 0 个采样 = 曲子第 0 帧）
// ============================================
package tuner.audio

import java.io.File

object PianoRenderCli {

    /** 探测模式：只回答"这个 JVM 能不能离线渲染"，给主程序判断子进程这条路通不通 */
    private const val PROBE = "--probe"

    @JvmStatic
    fun main(args: Array<String>) {
        // 【探测模式】主程序用它来验证"子 JVM 这条路可用"（退出码 0 = 可用）
        if (args.isNotEmpty() && args[0] == PROBE) {
            val ok = PianoRenderer.availableInProcess
            println(if (ok) "probe-ok" else "probe-unavailable")
            kotlin.system.exitProcess(if (ok) 0 else 1)
        }

        if (args.size < 2) {
            System.err.println("用法：PianoRenderCli <请求文件> <输出文件>（或 --probe）")
            kotlin.system.exitProcess(2)
        }
        val reqFile = File(args[0])
        val outFile = File(args[1])
        try {
            // ① 读请求
            val lines = reqFile.readLines().filter { it.isNotBlank() }
            val head = lines.first().trim().split(Regex("\\s+"))
            val sampleRate = head[0].toInt()
            val totalFrames = head[1].toLong()
            val notes = ArrayList<NoteEvent>(lines.size - 1)
            for (i in 1 until lines.size) {
                val p = lines[i].trim().split(Regex("\\s+"))
                notes.add(NoteEvent(p[0].toInt(), p[1].toLong(), p[2].toLong()))
            }
            println("[钢琴渲染子进程] 采样率=$sampleRate Hz 总帧=$totalFrames 音符=${notes.size} 个")

            // ② 渲染（这个 JVM 带着 --add-exports，所以拉模式可用）
            val pcm = PianoRenderer.renderInProcess(notes, totalFrames, sampleRate)
            if (pcm == null) {
                System.err.println("[钢琴渲染子进程] 渲染失败（拉模式仍不可用？）")
                kotlin.system.exitProcess(3)
            }

            // ③ 写裸 PCM（16bit 小端单声道）
            outFile.outputStream().buffered().use { o ->
                val buf = ByteArray(pcm.size * 2)
                for (i in pcm.indices) {
                    val v = pcm[i].toInt()
                    buf[i * 2] = (v and 0xFF).toByte()
                    buf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                o.write(buf)
            }
            println("[钢琴渲染子进程] 完成：${pcm.size} 帧 → ${outFile.name}")
        } catch (e: Throwable) {
            System.err.println("[钢琴渲染子进程] 出错：${e::class.simpleName}: ${e.message}")
            kotlin.system.exitProcess(4)
        }
    }
}
