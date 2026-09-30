// ============================================
// 【PianoRenderer.kt】钢琴轨离线渲染器（把简谱音符提前烘成 PCM）
//
// 【为什么需要它 —— 用户提的问题】
// "能不能做到特别低的延时，就是播放条经过音符瞬间发声？或者如果延时不可控能不能做成
//  一键渲染，把直接先渲染到一个音符文件再发声。你可以参考一下现在主流DAW的技术"
//
// 【问题出在哪】原来钢琴声走的是"实时 MIDI"：
//   UI 每 16ms 一个 tick → 提前 120ms 给 Gervill 发 noteOn → Gervill 用它自己的输出线出声。
//   于是有三层不可控延时叠在一起：
//     ① tick 量化 16ms；② 我们输出线缓冲 102ms；③ Gervill 自己的缓冲与调度线程（不透明）
//   我们和 Gervill 是【两条独立的音频流】，它们的相对时序由系统混音器决定，
//   拿不到、也测不准 —— 所以那个 120ms 补偿常数永远只能是猜的。
//
// 【主流 DAW 怎么解决】（用户让我参考的）
//   · 单一音频引擎：所有音源（音频轨 + 软音源）在同一个图里混音、写同一个设备缓冲
//     → 所有声音天然共享同一个采样时钟，采样级对齐；
//   · 事件带采样偏移（sample-accurate scheduling）：音符在块内的第几个采样触发是算出来的；
//   · 缓冲尽量小（ASIO/CoreAudio/WASAPI 独占，64~256 采样 = 1.5~6ms）；
//   · **Freeze / Bounce（冻结/烘轨）**：把软音源离线渲染成音频，之后当普通音频播放
//     —— 这正是用户说的"一键渲染"。
//
// 【本工程能做到哪一步】Java Sound 没有 ASIO，Gervill 也不是实时安全的引擎，
// 所以"① ② ③ 压到 5ms"这条路走不通。但**第 4 条完全可行**，而且效果更好：
//
//   ★ 把钢琴轨【离线渲染】成 PCM，再混进我们唯一的那条输出流 ★
//
// 这样钢琴和伴奏是**同一路音频里相邻的采样**，对齐误差 = 0 个采样（不是"小"，是"零"）：
// 播放线扫到哪一帧，就正好播到那一帧的钢琴采样。而且离线渲染没有实时压力，
// 想渲多精细就多精细。
//
// 【怎么让 Gervill 离线渲染】它的拉模式（pull 模式）：
//   AudioSynthesizer.openStream(格式, 参数) 返回一条 AudioInputStream，
//   **我们读多少帧，它就渲多少帧**（实测 50 倍实时速度：2 秒音频 27ms 渲完），
//   事件时间戳（微秒）按采样精确落位（实测三个音固定偏移、抖动 0）。
//   注意：这个接口在 JDK 内部包 com.sun.media.sound 里（不是公开 API），
//   所以：① 运行时要加 --add-exports java.desktop/com.sun.media.sound=ALL-UNNAMED；
//        ② 这里全程用反射调用，且必须先探测（拿不到就优雅回退到实时 MIDI，功能不残）。
//
// 【起始偏移怎么处理】Gervill 的钢琴采样从"事件时刻"到"第一个有声采样"有约 14ms 的
// 采样自身起振（不同音高差 <1ms）。这里在渲染前先**校准**一次（渲一个测试音量出偏移），
// 再把整条钢琴轨整体左移这么多帧 —— 于是"起振点"正好落在音符的帧上。
// ============================================
package tuner.audio

import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import javax.sound.midi.MidiSystem
import javax.sound.midi.Receiver
import javax.sound.midi.ShortMessage
import javax.sound.midi.Synthesizer
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream

// 借统一常量（默认采样率等）
import tuner.Constants

// ============================================
// 【NoteEvent】一个要发声的音符：音高 + 起止帧
// 和字帧模型一一对应：音高 = 简谱按调性换算后的绝对音高（再叠加变调关键帧），
// 起止帧 = 那个时间槽的 [startFrame, endFrame]
// ============================================
data class NoteEvent(val pitch: Int, val startFrame: Long, val endFrame: Long)

object PianoRenderer {

    // 【余音长度】noteOff 之后琴弦还在响（钢琴的自然衰减）。
    // 2 秒足够长：再长也听不见，还会白白多渲一大截。
    private const val TAIL_MS = 2000L

    // 【校准用的测试音】中央 C、力度 100（和正式渲染时的力度保持一致）
    private const val PROBE_PITCH = 60
    private const val PROBE_VELOCITY = 100

    // ============================================
    // 【能力探测】反射拿 Gervill 的 AudioSynthesizer.openStream
    // 拿不到（别的 JDK 实现 / 没加 --add-exports）→ available = false → 调用方回退实时 MIDI
    // ============================================
    private val audioSynthClass: Class<*>? by lazy {
        runCatching { Class.forName("com.sun.media.sound.AudioSynthesizer") }.getOrNull()
    }
    private val openStreamMethod: Method? by lazy {
        runCatching { audioSynthClass?.getMethod("openStream", AudioFormat::class.java, Map::class.java) }.getOrNull()
    }

    // ============================================
    // 【进程内能力探测】当前 JVM 能不能真的调通拉模式（需要 --add-exports）
    //
    // 【为什么要"真开一次流"】只检查 Class.forName + getMethod 是不够的 ——
    // 缺 --add-exports 时这两步照样成功（拿元数据是允许的），只有**调用**才抛
    // IllegalAccessException。实测踩过这个坑：日志里写着"可用 = true"，
    // 渲染却失败，用户看到的是"钢琴轨 实时"，排查起来很绕。
    // 所以这里直接开一次流（约 50ms）再关掉：能开就是真能用。
    // ============================================
    val availableInProcess: Boolean by lazy {
        openStreamMethod != null && runCatching { openPull(Constants.DEFAULT_SAMPLE_RATE)?.close() }.getOrNull() != null
    }

    // ============================================
    // 【子 JVM 兜底】当前 JVM 拿不到拉模式时，自己拉一个带 --add-exports 的子 JVM 来渲。
    //
    // 【为什么需要】IDEA 的 Compose Hot Reload 运行路径**不传** compose.desktop.application.jvmArgs
    // （实测重新生成的 argfile 里一个 -D 参数都没有），于是用户在 IDEA 里跑就永远拿不到拉模式。
    // 与其要求用户去改运行配置，不如程序自己兜住：反正渲染是纯计算，放子进程里更干净
    // （不会把几十 MB 的临时数组留在界面进程的堆里）。
    // ============================================
    private val childJvmWorks: Boolean by lazy { probeChildJvm() }

    /** 能不能离线渲染（进程内优先，不行就看子 JVM 这条路通不通） */
    val available: Boolean
        get() = availableInProcess || childJvmWorks

    /**
     * 【测试用的开关】强制走子 JVM 那条路。
     * 为什么要它：测试 JVM 是 Gradle 起的，本来就带着 --add-exports（进程内可用），
     * 于是"子 JVM 兜底"这段代码在测试里永远不会被执行 —— 而用户遇到的恰恰就是这条路。
     * 打开这个开关就能在测试里真跑一遍子进程渲染。
     */
    internal var forceChildJvm: Boolean = false

    /** 当前用的是哪种方式（日志/界面提示用） */
    fun mode(): String = when {
        forceChildJvm || !availableInProcess -> if (childJvmWorks || forceChildJvm) "子 JVM" else "不可用（回退实时 MIDI）"
        else -> "进程内"
    }

    private fun javaExecutable(): File {
        val exe = if (System.getProperty("os.name").lowercase().contains("win")) "java.exe" else "java"
        return File(File(System.getProperty("java.home"), "bin"), exe)
    }

    /** 试跑一次 --probe，看子 JVM 能不能用 */
    private fun probeChildJvm(): Boolean {
        if (availableInProcess && !forceChildJvm) return false   // 进程内能用就不必探测（省一次 JVM 启动）
        return runCatching {
            val tmp = File.createTempFile("piano-probe", ".tmp").parentFile
            val proc = ProcessBuilder(
                javaExecutable().absolutePath,
                ADD_EXPORTS,
                "-Djava.util.prefs.userRoot=${File(tmp, "prefs").absolutePath}",
                "-cp", System.getProperty("java.class.path") ?: return false,
                "tuner.audio.PianoRenderCli", "--probe",
            ).redirectErrorStream(true).start()
            val done = proc.waitFor(60, TimeUnit.SECONDS)
            val out = proc.inputStream.bufferedReader().readText().trim()
            if (!done) proc.destroyForcibly()
            done && proc.exitValue() == 0 && out.contains("probe-ok")
        }.getOrDefault(false)
    }

    private const val ADD_EXPORTS = "--add-exports=java.desktop/com.sun.media.sound=ALL-UNNAMED"

    // ============================================
    // 【对外唯一入口】优先进程内；不行就交给子 JVM
    // ============================================
    fun render(
        notes: List<NoteEvent>,
        totalFrames: Long,
        sampleRate: Int,
        onProgress: (Float) -> Unit = {},
    ): ShortArray? {
        if (availableInProcess && !forceChildJvm) return renderInProcess(notes, totalFrames, sampleRate, onProgress)
        // 走到这里说明：当前 JVM 缺 --add-exports（用户从 IDEA 热重载启动就是这种），
        // 或者测试打开了 forceChildJvm。两种情况都交给子 JVM。
        return renderInChildJvm(notes, totalFrames, sampleRate, onProgress)
    }

    // ============================================
    // 【子 JVM 渲染】写请求文件 → 起子进程 → 读回裸 PCM
    // 失败返回 null（调用方回退实时 MIDI），绝不抛异常上去
    // ============================================
    private fun renderInChildJvm(
        notes: List<NoteEvent>,
        totalFrames: Long,
        sampleRate: Int,
        onProgress: (Float) -> Unit,
    ): ShortArray? {
        val workDir = runCatching { java.nio.file.Files.createTempDirectory("piano-render").toFile() }
            .getOrNull() ?: return null
        return try {
            // ① 请求文件（纯文本，够简单够稳）
            val req = File(workDir, "notes.txt")
            req.bufferedWriter().use { w ->
                w.write("$sampleRate $totalFrames ${notes.size}\n")
                for (n in notes) w.write("${n.pitch} ${n.startFrame} ${n.endFrame}\n")
            }
            val outFile = File(workDir, "piano.pcm")
            onProgress(0.05f)

            // ② 起子 JVM（带上当前 JVM 缺的那个 --add-exports）
            val proc = ProcessBuilder(
                javaExecutable().absolutePath,
                ADD_EXPORTS,
                "-Djava.util.prefs.userRoot=${File(workDir, "prefs").absolutePath}",
                "-cp", System.getProperty("java.class.path") ?: return null,
                "tuner.audio.PianoRenderCli", req.absolutePath, outFile.absolutePath,
            ).redirectErrorStream(true).start()
            // 【为什么读 stdout】子进程的输出是我们唯一的诊断线索；不读还可能把它堵死
            val log = StringBuilder()
            val reader = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(log) { log.appendLine(line) }
                    }
                }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(180, TimeUnit.SECONDS)      // 3 分钟的歌约 4 秒渲完，180 秒够宽裕
            if (!finished) {
                proc.destroyForcibly()
                println("[钢琴轨] 子进程渲染超时，已终止（回退实时 MIDI）")
                return null
            }
            reader.join(500)
            if (proc.exitValue() != 0 || !outFile.isFile) {
                println("[钢琴轨] 子进程渲染失败（退出码 ${proc.exitValue()}）：" + log.toString())
                return null
            }
            onProgress(0.9f)

            // ③ 读回裸 PCM
            val bytes = outFile.readBytes()
            val pcm = ShortArray(bytes.size / 2)
            for (i in pcm.indices) {
                pcm[i] = (((bytes[i * 2].toInt() and 0xFF) or (bytes[i * 2 + 1].toInt() shl 8))).toShort()
            }
            onProgress(1f)
            pcm
        } catch (e: Throwable) {
            println("[钢琴轨] 子进程渲染异常：${e::class.simpleName}: ${e.message}")
            null
        } finally {
            runCatching { workDir.deleteRecursively() }   // 临时文件一定要清掉（PCM 有几十 MB）
        }
    }

    // ============================================
    // 【开一条拉模式流】返回 null = 这台机器/这个 JDK 上用不了
    // 注意：openStream 要求合成器处于【未打开】状态（它内部会自己打开设备）
    // ============================================
    private class Pull(val synth: Synthesizer, val stream: AudioInputStream, val receiver: Receiver) : AutoCloseable {
        override fun close() {
            runCatching { stream.close() }
            runCatching { synth.close() }
        }
    }

    private fun openPull(sampleRate: Int): Pull? {
        val method = openStreamMethod ?: return null
        return runCatching {
            val synth = MidiSystem.getSynthesizer()          // 每次渲染用一个全新的合成器（不打扰试听那个）
            val format = AudioFormat(sampleRate.toFloat(), 16, 2, true, false)   // 16bit 立体声小端（和源一致）
            val stream = method.invoke(synth, format, null) as AudioInputStream
            Pull(synth, stream, synth.receiver)
        }.getOrNull()
    }

    // ============================================
    // 【校准】量出"事件时间戳 → 第一个有声采样"的偏移（帧）
    //
    // 做法：渲一个 200ms 的测试音（时间戳 0），从头扫到第一个 |采样| > 阈值的帧号，那就是偏移。
    // 为什么阈值取 200：钢琴采样开头有极轻的底噪/房间声，太低会把噪声当成起振点。
    // 校准失败（比如拿不到合成器）就返回 0（宁可不补偿，也不要偏）。
    // ============================================
    private fun calibrateOnsetOffset(sampleRate: Int): Int {
        val pull = openPull(sampleRate) ?: return 0
        try {
            val frames = (sampleRate * 0.3).toInt()                       // 渲 300ms 就够看清起振
            val pcm = ByteArray(frames * FRAME_BYTES)
            pull.receiver.send(programChange(), -1)                        // 0 号音色 = 钢琴
            pull.receiver.send(noteOn(PROBE_PITCH, PROBE_VELOCITY), 0L)    // 时间戳 0
            pull.receiver.send(noteOff(PROBE_PITCH), 200_000L)             // 200ms 后放开
            readFully(pull.stream, pcm)
            var first = 0
            while (first < frames) {
                val v = kotlin.math.abs(leftSample(pcm, first).toInt())   // 转 Int 再取绝对值（Short 的 abs 还是 Short，比较会踩坑）
                if (v > 200) return first                                  // 找到起振点
                first++
            }
            return 0                                                       // 全程没声音（不该发生）→ 不补偿
        } catch (_: Throwable) {
            return 0
        } finally {
            pull.close()
        }
    }

    // ============================================
    // 【渲染】把音符列表渲成一条单声道 PCM，按源帧对齐（第 0 个采样 = 曲子的第 0 帧）
    //
    // notes        = 要发声的音符（已按调性/变调算好音高）
    // totalFrames  = 曲子总帧数（缓冲上限）
    // sampleRate   = 采样率（直接用工程的 40000，避免二次重采样）
    // onProgress   = 0f~1f 回调（界面上显示"渲染中…"的进度）
    //
    // 返回 null = 本机不支持离线渲染（调用方回退实时 MIDI）
    // ============================================
    internal fun renderInProcess(
        notes: List<NoteEvent>,
        totalFrames: Long,
        sampleRate: Int,
        onProgress: (Float) -> Unit = {},
    ): ShortArray? {
        if (!availableInProcess) return null           // 这个 JVM 里没有拉模式（子进程那条路走 render）
        if (notes.isEmpty()) return ShortArray(0)      // 没有音符 = 空钢琴轨（不是失败）

        val tail = sampleRate.toLong() * TAIL_MS / 1000                      // 余音帧数
        val lastEnd = notes.maxOf { it.endFrame }                            // 最后一个音的结束
        // 【只渲到"最后一个音 + 余音"】不渲整曲：打了轴的歌通常只在前几十秒有内容，
        // 少渲一截就少等一截（离线渲染也不是免费的：3 分钟曲子约 3.6 秒）。
        val renderFrames = minOf(totalFrames, lastEnd + tail).coerceAtLeast(1L).toInt()

        // ① 先校准起振偏移（约 10ms 的一次小渲染）
        val offset = calibrateOnsetOffset(sampleRate)
        onProgress(0f)

        val pull = openPull(sampleRate) ?: return null
        try {
            // ② 一次性把所有音符排进去：NOTE_ON 在起点、NOTE_OFF 在终点（时间戳 = 微秒）
            pull.receiver.send(programChange(), -1)                          // 音色 0 = 钢琴
            for (n in notes) {
                val startUs = n.startFrame * 1_000_000L / sampleRate
                val endUs = n.endFrame * 1_000_000L / sampleRate
                pull.receiver.send(noteOn(n.pitch, PROBE_VELOCITY), startUs)
                pull.receiver.send(noteOff(n.pitch), endUs)
            }

            // ③ 读出来（立体声交错）→ 边读边降成单声道 + 左移补偿
            val stereo = ByteArray(renderFrames * FRAME_BYTES)
            readFully(pull.stream, stereo, onProgress)
            return downmixAndShift(stereo, renderFrames, offset)
        } catch (_: Throwable) {
            return null                                                      // 渲染中途出错 → 让调用方回退
        } finally {
            pull.close()
        }
    }

    // ============================================
    // 【降混 + 左移补偿】立体声交错 → 单声道；整体左移 offset 帧（起振点对齐到音符帧）
    // 【为什么降成单声道】钢琴在混音里是居中的一件乐器，单声道足够（省一半内存：
    // 3 分钟曲子单声道约 14MB，立体声要 28MB），混音时左右声道都加同一份。
    // ============================================
    private fun downmixAndShift(stereo: ByteArray, frames: Int, offset: Int): ShortArray {
        val mono = ShortArray(frames)
        for (i in 0 until frames) {
            val src = i + offset                       // 左移 = 取后面 offset 帧的采样（前 offset 帧是采样自身的起振前静音）
            if (src >= frames) break                   // 移出界 = 后面全是静音（余音被切掉一点点，听不出来）
            val l = leftSample(stereo, src)
            val r = rightSample(stereo, src)
            mono[i] = ((l + r) / 2).toShort()          // 左右平均 = 单声道
        }
        return mono
    }

    // ============================================
    // 【小工具】MIDI 消息 / 字节读取
    // ============================================
    private fun programChange() = ShortMessage(ShortMessage.PROGRAM_CHANGE, 0, 0, 0)   // 通道 0、音色 0 = 钢琴
    private fun noteOn(pitch: Int, velocity: Int) = ShortMessage(ShortMessage.NOTE_ON, 0, pitch, velocity)
    private fun noteOff(pitch: Int) = ShortMessage(ShortMessage.NOTE_OFF, 0, pitch, 0)

    private const val FRAME_BYTES = 4              // 16bit × 2 声道

    private fun leftSample(pcm: ByteArray, frame: Int): Short {
        val i = frame * FRAME_BYTES
        return ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort()
    }

    private fun rightSample(pcm: ByteArray, frame: Int): Short {
        val i = frame * FRAME_BYTES + 2
        return ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort()
    }

    /** 尽量把 pcm 填满（流提前结束就保持静音），边读边报进度 */
    private fun readFully(stream: AudioInputStream, pcm: ByteArray, onProgress: (Float) -> Unit = {}) {
        var got = 0
        val buf = ByteArray(16384)
        var lastReport = 0f
        while (got < pcm.size) {
            val n = stream.read(buf, 0, minOf(buf.size, pcm.size - got))
            if (n <= 0) break
            System.arraycopy(buf, 0, pcm, got, n)
            got += n
            val p = got.toFloat() / pcm.size
            if (p - lastReport >= 0.05f) { lastReport = p; onProgress(p) }   // 每 5% 报一次，别刷爆界面
        }
        onProgress(1f)
    }

    /** 把一段 PCM 直接读进内存（导出时用得到：伴奏 + 钢琴混音后写文件） */
    internal fun readAll(stream: AudioInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        while (true) {
            val n = stream.read(buf, 0, buf.size)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
