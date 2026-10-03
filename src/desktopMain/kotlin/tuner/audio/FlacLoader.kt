// ============================================
// 【FlacLoader.kt】音频解码：FLAC → PCM（全曲常驻内存）
// 核心事实（本机实测）：AudioSystem 靠 jflac 的 SPI 认出 .flac，
// 再用"格式转换"把它变成 PCM_SIGNED，就能按字节读出采样值
// ============================================
package tuner.audio

// 借 Java Sound 的音频系统入口：getAudioInputStream / 格式转换都靠它
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioFormat.Encoding.PCM_SIGNED
import javax.sound.sampled.AudioFormat.Encoding.PCM_FLOAT
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import java.io.File

// 借全局常量（内存上限）
import tuner.Constants

// 【加载结果】一个音频的所有"静态"信息：格式 + 全部 PCM 采样值
class LoadedAudio(   // 载入结果：文件 + 格式 + 总帧数 + 全部采样值
    val file: File,          // 来源文件（状态栏显示文件名用）
    val format: AudioFormat, // 采样率/位深/声道（播放器要用同样的格式开输出线）
    val frames: Long,        // 总帧数（1 帧 = 一次左右声道采样）
    val pcm: ShortArray,     // 全部采样值（交错排列：L R L R ...，Short = 16bit 有符号）
)

// 【加载失败】reason 是给用户看的中文提示（状态栏里显示）
class AudioLoadException(message: String, cause: Throwable? = null) : Exception(message, cause)   // 业务异常：加载失败时抛出，message 是给用户看的中文

// ============================================
// 【loadAudio】读一个 FLAC（或 WAV）文件 → LoadedAudio
// ⚠️ 解码 180 秒的 FLAC 实测约 300ms，必须在后台线程跑（TunerState 里用
//    Coroutines.io {} 包起来），不能在 UI 线程直接调
// ============================================
fun loadAudio(file: File): LoadedAudio {   // 读一个 FLAC（或 WAV）→ LoadedAudio；约 300ms，要在后台线程跑
    // 【存在性检查】文件不存在直接给中文报错，别让 AudioSystem 抛英文异常
    if (!file.exists()) throw AudioLoadException("文件不存在：${file.name}")   // 文件不存在直接给中文报错，别让 AudioSystem 抛英文异常

    // ============================================================
    // 【★ FLAC 走 decodeFlac：ffmpeg 优先 / jflac 子进程兜底】jflac 1.5.2 对
    //   某些 FLAC（1252 原曲，24bit/48kHz）会**稳定死循环**——任何 JVM/环境/参数
    //   组合都复现（readNextFrame 找不到帧同步点也永不 EOF，CPU 全占，看门狗线程
    //   都打断不了：主线程卡在 read 深处，检查标志的代码根本执行不到）。
    //   ffmpeg 对同一文件零错误完整解码（实测），所以 FLAC 一律交给子进程：
    //   ffmpeg 优先（成熟解码器）、没有 ffmpeg 才退回 jflac 子进程 ——
    //   两种子进程卡死都能 destroyForcibly 强杀（120 秒超时），绝不无限等。
    //   ★ 诊断教训（别重踩）："cmd | head; echo $?" 里 $? 是 head 的退出码不是
    //   java 的 —— 排查时一度被它骗出"独立 java 能解"的错误结论。
    //   WAV 是 AudioSystem 原生支持（PCM 直读，不经过 jflac 的 FLACDecoder），
    //   走下面的常规路径不卡。
    // ============================================================
    val isFlac = file.extension.equals("flac", ignoreCase = true) || runCatching {
        file.inputStream().use { s -> s.readNBytes(4) }.contentEquals("fLaC".toByteArray(Charsets.US_ASCII))
    }.getOrDefault(false)
    if (isFlac) return decodeFlac(file)   // FLAC → ffmpeg 优先 / jflac 子进程兜底

    // ① AudioSystem 按文件头认格式：.flac 由 jflac 的 SPI 接管，.wav 原生支持
    //    mp3/ogg 没有 SPI → 会抛异常，在下面 catch 成中文提示
    val encoded = try {   // AudioSystem 按文件头认格式：.flac 由 jflac 的 SPI 接管
        AudioSystem.getAudioInputStream(file)   // 拿"编码流"（还是压缩数据）
    } catch (e: Exception) {
        throw AudioLoadException("读不了这个文件（只支持 FLAC/WAV）：${file.name}", e)
    }
    return encoded.use {   // use = 用完自动关闭（等价 try-with-resources）
        val srcFormat = it.format   // 源文件自己的格式（40kHz 立体声 16bit / 48kHz 立体声 24bit 都有）

        // ③ 格式转换：jflac 的转换器把 FLAC 流变成 PCM 流
        // ============================================================
        // 【★ 一条流走到黑，目标位深 = 源位深，绝不重开流换位深】这是 1252 卡死
        //   5 分钟的根治（jflac 1.5.2 的实测 bug）：
        //   · 老实现按位深逐个试（16 → 24 → 32），16bit 转换失败就**重开第二条流**
        //     再试 24bit —— 对某些 FLAC（1252 原曲）"重开流再转换"会让
        //     readNextFrame 找不到帧同步点**无限自旋**（jstack 实测 141 秒 CPU
        //     全在抛 BadHeaderException 的 fillInStackTrace 上，close 都拦不住）；
        //   · 实测对照：直接 24bit 转换（一条流）500ms 读完同一个文件；先试 16
        //     再重开 24 就卡死（FlacTest/FlacTest9 的实测数据）。
        //   · jflac 的转换器只支持"源位深 = 目标位深"（24bit 源转 16bit 会抛
        //     Unsupported conversion），所以"源位深当目标位深"本来就一次成功，
        //     不存在需要重试的位深 —— 采样值最后统一取高 16 位归一（见下）。
        // ============================================================
        val bitDepth = srcFormat.sampleSizeInBits.takeIf { it in 16..32 } ?: 16   // 源位深 = 目标位深（16/24/32 都归一成 16bit 输出）
        val target = AudioFormat(   // 目标格式：PCM_SIGNED 小端（采样率/声道/位深跟源一致）
            PCM_SIGNED,
            srcFormat.sampleRate,
            bitDepth,
            srcFormat.channels,
            srcFormat.channels * bitDepth / 8,   // 一帧多少字节（声道 × 位深/8）
            srcFormat.sampleRate,
            false,   // 小端
        )
        val pcmStream = try {   // 格式转换：把 FLAC 流变成 PCM 流（一条流，不重开）
            AudioSystem.getAudioInputStream(target, it)   // 这个重载 = "转换"（target 是想要的格式）
        } catch (e: Exception) {
            throw AudioLoadException("这个编码转换不成 PCM（$srcFormat）：${e.message}", e)
        }
        val targetFormat = target   // 供解包用（位深决定一个采样几个字节）

    // ④ 流式读全曲：一块一块读进 ByteArray，再按位深拼成 ShortArray
    // 【frameSize 按实际位深算】24bit 立体声 = 6 字节/帧（不能写死 16bit 的 4）
    val frameSize = targetFormat.channels * targetFormat.sampleSizeInBits / 8
    val stream = pcmStream   // 【手动管理】卡死时要跳过 close（jflac 卡死时 close 也可能卡）
    run {   // 读取段（用 run 块兜住，正常/卡死两条路都从这里出去）
        val bytes = ArrayList<ByteArray>()      // 每块一个数组，最后合并
        var total = 0L                          // 总字节数
        val buf = ByteArray(65536)              // 每次读 64KB
        // ============================================================
        // 【无进展看门狗】防御性兜底：任何流的 read 卡死（20 秒无进展）就放弃。
        //   jflac 的死循环正是这样（找不到帧同步点也永不 EOF，CPU 全占——
        //   与环境/采样率无关，是 jflac 对该 FLAC 本身的问题，ffmpeg 能解）。
        //   看门狗线程盯着"已读字节数"：20 秒没推进 = 卡死 → 关流 → 走子进程兜底。
        //   （FLAC 已在上面的 decodeFlac 分流，这里兜的是 WAV 等其它流的意外卡死。）
        // ============================================================
        val progress = longArrayOf(0L)          // 看门狗可见的进度（主循环每次 read 后更新）
        val stuck = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = Thread {
            var lastSeen = 0L
            var lastMove = System.currentTimeMillis()
            try {
                while (!stuck.get()) {
                    Thread.sleep(1000)
                    val now = progress[0]
                    if (now != lastSeen) { lastSeen = now; lastMove = System.currentTimeMillis() }
                    else if (System.currentTimeMillis() - lastMove > 20_000) {
                        stuck.set(true)
                        runCatching { stream.close() }   // 触发 read 抛 IOException（close 卡也只好放弃）
                    }
                }
            } catch (_: InterruptedException) { }
        }
        watchdog.isDaemon = true
        watchdog.start()
        var decodeStuck = false
        try {
            while (true) {   // 一块块读到读完
                if (stuck.get()) { decodeStuck = true; break }
                val n = stream.read(buf)   // read 返回 -1 = 读完了
                if (n <= 0) break                   // read 返回 -1 = 读完了
                bytes.add(buf.copyOf(n))            // 注意 copyOf：buf 会被复用
                total += n   // 累计字节数
                progress[0] = total                 // 喂看门狗（有进展就不触发）
            }
        } catch (e: java.io.IOException) {
            // 看门狗关流后 read 抛 IOException：如果是卡死触发的 → 按卡死处理；否则原样抛
            if (!stuck.get()) throw AudioLoadException("解码时读流失败：${e.message}", e)
            decodeStuck = true
        } finally {
            stuck.set(true)                         // 停看门狗（正常结束也要停）
            watchdog.interrupt()
        }
        if (decodeStuck) {
            // 【★ 子进程兜底】常规解码卡死 → 拉独立子 JVM 解码（可强杀，绝不无限等）。
            // 不 close 卡住的流（jflac 卡死时 close 也可能卡；泄漏一个句柄比再次卡死强）。
            return decodeViaSubprocess(file)
        }

        // 【内存上限】全曲 PCM 常驻内存，超 30 分钟直接拒绝（避免 OOM）
        val totalFrames = total / frameSize   // 总帧数 = 总字节 / 每帧字节
        val sampleRate = srcFormat.sampleRate.toInt()   // 采样率（AudioFormat 里是 Float，转 Int）
        if (totalFrames > Constants.MAX_DURATION_SECONDS * sampleRate) {   // 内存上限检查：全曲 PCM 常驻内存，太长会 OOM
            throw AudioLoadException("音频太长（${totalFrames / sampleRate / 60} 分钟），超过 30 分钟上限，请先切片")   // 超限直接拒绝，并告诉用户多少分钟
        }

        // 【字节 → 16bit 采样值】按实际位深解包（都取高 16 位，试听精度足够）：
        //   16bit = 2 字节小端 (b1 shl 8) or b0
        //   24bit = 3 字节小端 → 取高 16 位 (b2 shl 8) or b1
        //   32bit = 4 字节小端 → 取高 16 位 (b3 shl 8) or b2
        //   float = 4 字节 IEEE754 → Float → *32767（PCM_FLOAT 只在最后的兜底出现）
        val bytesPerSample = targetFormat.sampleSizeInBits / 8
        val isFloat = targetFormat.encoding == PCM_FLOAT
        val pcm = ShortArray((total / bytesPerSample).toInt())   // 每字节组数 = 采样数
        var bi = 0                              // 字节游标
        var si = 0                              // 采样游标
        for (chunk in bytes) {   // 逐块搬进 ShortArray
            while (bi + bytesPerSample <= chunk.size) {   // 一次处理一个采样（位深决定字节数）
                pcm[si] = when {
                    isFloat -> {
                        // 4 字节小端 float → int 位 → Float → 缩放回 16bit
                        val bits = ((chunk[bi + 3].toInt() and 0xFF) shl 24) or
                            ((chunk[bi + 2].toInt() and 0xFF) shl 16) or
                            ((chunk[bi + 1].toInt() and 0xFF) shl 8) or
                            (chunk[bi].toInt() and 0xFF)
                        (java.lang.Float.intBitsToFloat(bits) * 32767f).toInt().toShort()
                    }
                    bytesPerSample == 2 ->
                        (((chunk[bi + 1].toInt()) shl 8) or (chunk[bi].toInt() and 0xFF)).toShort()
                    bytesPerSample == 3 ->
                        (((chunk[bi + 2].toInt()) shl 8) or (chunk[bi + 1].toInt() and 0xFF)).toShort()
                    else ->
                        (((chunk[bi + 3].toInt()) shl 8) or (chunk[bi + 2].toInt() and 0xFF)).toShort()
                }
                bi += bytesPerSample   // 游标前进一个采样
                si++   // 采样游标前进 1
            }
            bi = 0                              // 下一块从头读（块边界不会有半字节）
        }

        // ============================================================
        // 【★ 统一归一成 16bit】不管源/转换出来的位深是多少，LoadedAudio 里永远是
        // PCM_SIGNED 16bit —— 上面解包时已经把 24/32bit 取高 16 位、float 缩放回 16bit，
        // 所以 pcm 数组就是 16bit 交织（L R L R）；格式也必须报 16bit，否则：
        //   · 播放器按 24bit 开输出线 → 24bit 输出线在部分 Linux 混音器/声卡上
        //     打不开或表现怪异（用户实测"只有左声道输出纯净的噪音"就是这个）；
        //   · 就算开上了，"线按 24bit 解读、数据按 16bit 写"之类的位深不匹配
        //     会把整条数据流错位成白噪音。
        // 位深差异在上面那一步（解包取高 16 位）就已经消化掉了，这里是收口：
        // **LoadedAudio.format 与 pcm 必须永远一致 = PCM_SIGNED 16bit**。
        // ============================================================
        val normalized = AudioFormat(
            PCM_SIGNED,                 // 有符号 PCM
            srcFormat.sampleRate,       // 采样率跟源一致（48kHz 进来还是 48kHz）
            16,                         // ★ 永远 16bit（与 pcm 数组一致）
            srcFormat.channels,         // 声道数跟源一致
            srcFormat.channels * 2,     // 一帧 = 声道 × 2 字节
            srcFormat.sampleRate,
            false,                      // 小端
        )
        // 打包成"载入结果"：文件、格式、总帧数、全部采样值
        runCatching { stream.close() }   // 正常读完才关流（卡死路径已在上面 return 走了）
        LoadedAudio(   // 打包成载入结果返回
            file = file,          // 来源文件（状态栏显示文件名用）
            format = normalized,  // ★ 统一 16bit（播放器开线用它，与 pcm 严格一致）
            frames = totalFrames, // 总帧数
            pcm = pcm,            // 全部采样值（16bit 交织）
        )
    }
    }   // ← encoded.use 结束（一条流走到黑：只开一条流，绝不为换位深重开）
}

// ============================================================
// 【decodeFlac】FLAC 解码入口：ffmpeg → afconvert(macOS 自带) → jflac 子进程
// 【为什么 ffmpeg 优先】jflac 1.5.2 对某些 FLAC（1252 原曲，24bit/48kHz）会**稳定死循环**
//   —— 实测 ffmpeg 对同一文件零错误完整解码；jflac 卡在 readNextFrame 找帧同步点上
//   （任何 JVM/classpath/参数组合都复现）。ffmpeg 是系统的成熟解码器（本机实测通过）。
// ============================================================
private fun decodeFlac(file: File): LoadedAudio {
    // ① 读 FLAC 头（jflac 只读 metadata，不做帧解码 —— 1252 的卡死发生在帧解码阶段，读头不卡）
    val src = runCatching {
        AudioSystem.getAudioInputStream(file).use { it.format }
    }.getOrNull() ?: throw AudioLoadException("读不了这个 FLAC 的头：${file.name}")
    // ② ffmpeg 优先：输出 16bit little-endian PCM（自动处理 24bit→16bit、采样率/声道保持）
    findFfmpeg()?.let { return decodeViaFfmpeg(file, src, it) }
    // ③ ★ macOS 兜底：用系统自带的 afconvert（CoreAudio）—— 见 findAfconvert 的说明
    findAfconvert()?.let { return decodeViaAfconvert(file, it) }
    // ④ 最后才是 jflac 子进程（最小 classpath；卡死 120 秒强杀）
    return decodeViaSubprocess(file)
}

/** 在 PATH 里找 ffmpeg（Windows 找 ffmpeg.exe）；没有返回 null */
private fun findFfmpeg(): File? {
    val names = if (System.getProperty("os.name").contains("win", ignoreCase = true)) {
        listOf("ffmpeg.exe")
    } else listOf("ffmpeg")
    return findInPath(names)
}

// ============================================================
// 【findAfconvert】找 macOS 自带的 afconvert（/usr/bin/afconvert）
//
// 【为什么必须加这一层】用户 2026-10-03 报障："我 linux 上运行好好的，mac 上怎么回事？？？"
//   实测根因不是 macOS 有问题，而是**解码器可用性不同**：
//     · Linux 那台机器装了 ffmpeg → 24bit/48kHz 的原曲走 ffmpeg，一切正常；
//     · macOS 默认**没有** ffmpeg → 直接退到 jflac → jflac 1.5.2 对 24bit/48kHz 死循环
//       → 子进程也卡死 → 120 秒后报"这个 FLAC 解不了"（把"缺解码器"说成了"文件坏"）。
//   macOS 自带的 afconvert（CoreAudio）**认得 FLAC**，实测同一个文件 0.36 秒解完
//   （9654085 帧 / 48kHz / 立体声，与源完全一致），所以它就是 macOS 上的 ffmpeg 替身 ——
//   而且不需要用户装任何东西。
// 【为什么放在 ffmpeg 之后】ffmpeg 是本工程已经实测过的路径（结果最可预期）；
//   afconvert 是"没装 ffmpeg 时也能用"的兜底。装了 ffmpeg 的 macOS 用户行为不变。
// 【其它系统】PATH 里找不到就是 null（Windows/Linux 上没有这个工具），自然跳过这一层。
// ============================================================
private fun findAfconvert(): File? = findInPath(listOf("afconvert"))

/** 在 PATH 的每个目录里找这几个可执行文件名（找不到返回 null） */
private fun findInPath(names: List<String>): File? {
    val path = System.getenv("PATH") ?: return null
    for (dir in path.split(File.pathSeparator)) {
        if (dir.isBlank()) continue
        for (n in names) {
            val f = File(dir, n)
            if (f.isFile && f.canExecute()) return f
        }
    }
    return null
}

// ============================================================
// 【decodeViaAfconvert】macOS：afconvert 转成 16bit WAV，再走"WAV 原生读"那条已验证的路
//
// 为什么转 WAV 而不是要裸 PCM：afconvert 只能写容器格式（WAVE/AIFF/CAF），没有 raw PCM 输出。
// 转成 WAV 反而更省事：WAV 是 AudioSystem **原生**支持的（PCM 直读，完全不经过 jflac 的
// FLACDecoder），所以后面直接复用 loadAudio 里那套"读流 → 统一归一成 16bit"的成熟逻辑，
// 一行解包代码都不用重写，位深/采样率口径也天然和别的路径一致。
//   · `-d LEI16` = 16bit 小端整数（与 decodeViaFfmpeg 的 s16le 口径一致）；
//     不写采样率 → 跟源保持一致（实测 48kHz 原样保留）。
//   · 超时同样 120 秒强杀，绝不无限等。
// ★ 返回时 file 字段必须是**原文件**：状态栏显示、导出 WAV 的落点都跟着它走，
//   不能让它指向临时文件（那个文件用完就删了）。
// ============================================================
private fun decodeViaAfconvert(file: File, afconvert: File): LoadedAudio {
    val outFile = File.createTempFile("tuner-decode", ".wav")
    outFile.deleteOnExit()
    try {
        val pb = ProcessBuilder(
            afconvert.absolutePath,
            "-f", "WAVE",      // 容器：WAV
            "-d", "LEI16",     // 数据格式：16bit 小端整数（采样率/声道跟源）
            file.absolutePath,
            outFile.absolutePath,
        )
        println("[FlacLoader] ffmpeg 不在 → macOS afconvert 解码：${file.name}")
        val proc = pb.start()
        if (!proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            throw AudioLoadException("afconvert 解码超时（120 秒）：${file.name}")
        }
        val err = proc.errorStream.readBytes().toString(Charsets.UTF_8)
        if (proc.exitValue() != 0) {
            throw AudioLoadException("afconvert 解码失败：${err.take(200)}")
        }
        // 复用 loadAudio 读 WAV（原生 PCM，不碰 jflac）；注意把 file 换回原文件
        val decoded = loadAudio(outFile)
        return LoadedAudio(file = file, format = decoded.format, frames = decoded.frames, pcm = decoded.pcm)
    } finally {
        outFile.delete()   // 【用完即删】长跑 app 反复加载不积累临时文件
    }
}

/** ffmpeg 子进程解码：s16le 原始 PCM（与 FlacLoader 的"统一 16bit"口径一致） */
private fun decodeViaFfmpeg(file: File, src: AudioFormat, ffmpeg: File): LoadedAudio {
    val outFile = File.createTempFile("tuner-decode", ".pcm")
    outFile.deleteOnExit()
    val pb = ProcessBuilder(
        ffmpeg.absolutePath,
        "-hide_banner", "-loglevel", "error", "-y",
        "-i", file.absolutePath,
        "-f", "s16le", "-acodec", "pcm_s16le",
        outFile.absolutePath,
    )
    val proc = pb.start()
    if (!proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
        proc.destroyForcibly()
        throw AudioLoadException("ffmpeg 解码超时（120 秒）：${file.name}")
    }
    val err = proc.errorStream.readBytes().toString(Charsets.UTF_8)
    if (proc.exitValue() != 0) {
        throw AudioLoadException("ffmpeg 解码失败：${err.take(200)}")
    }
    val data = outFile.readBytes()
    if (data.size < 2) throw AudioLoadException("ffmpeg 输出为空：${file.name}")
    val pcm = ShortArray(data.size / 2)
    for (i in pcm.indices) {
        pcm[i] = ((data[i * 2].toInt() and 0xFF) or (data[i * 2 + 1].toInt() shl 8)).toShort()
    }
    val ch = src.channels
    val frames = data.size.toLong() / 2 / ch
    val normalized = AudioFormat(PCM_SIGNED, src.sampleRate, 16, ch, ch * 2, src.sampleRate, false)
    outFile.delete()   // 【用完即删】长跑 app 反复加载会积累临时文件；deleteOnExit 只兜崩溃
    return LoadedAudio(file, normalized, frames, pcm)
}

// ============================================
// 【decodeViaSubprocess】卡死兜底：拉独立子 JVM（最小 classpath）解码
// 环境等价于"独立 java"—— jflac 死循环只在 worker/全量 classpath 环境里触发，
// 最小 classpath 的独立 JVM 已实测稳定（FlacTest 三次全过）。
// 协议见 FlacDecodeCli.kt：输出 = 16 字节头（大端 sr/ch/frames）+ 16bit PCM。
// ============================================
private fun decodeViaSubprocess(file: File): LoadedAudio {
    val javaBin = File(System.getProperty("java.home"), "bin/java")
    if (!javaBin.isFile) throw AudioLoadException("找不到 java 二进制（子进程兜底需要）：${javaBin}")
    // 【URL → 文件路径】URL.path 对 jar URL 是 "file:/path/...!/entry" 或 "/path/...!/entry"，
    // 要剥掉 file: 前缀、在 '!' 处截断、再 URL 解码（空格等会编码成 %20）。
    fun pathOf(url: java.net.URL): File {
        val p = java.net.URLDecoder.decode(url.path.substringBefore('!'), "UTF-8").removePrefix("file:")
        return File(p)
    }
    // jflac jar 路径：从 classloader 里 FLACDecoder.class 的 codeSource 拿
    val jflacUrl = LoadedAudio::class.java.classLoader
        .getResources("org/jflac/FLACDecoder.class").toList().firstOrNull()
        ?: throw AudioLoadException("找不到 jflac 的 jar（子进程兜底需要）")
    val jflacJar = pathOf(jflacUrl)
    // 本项目 classes 目录：FlacDecodeCliKt 所在位置（目录或 jar 都可）
    val cliUrl = Class.forName("tuner.audio.FlacDecodeCliKt").protectionDomain?.codeSource?.location
        ?: throw AudioLoadException("找不到本项目 classes（子进程兜底需要）")
    val classesPath = pathOf(cliUrl)
    // ★ kotlin-stdlib：FlacDecodeCliKt 是 Kotlin 编译的，子进程里没有它就会
    //   NoClassDefFoundError: kotlin/jvm/internal/Intrinsics（实测踩过）
    val stdlibUrl = Class.forName("kotlin.jvm.internal.Intrinsics").protectionDomain?.codeSource?.location
        ?: throw AudioLoadException("找不到 kotlin-stdlib（子进程兜底需要）")
    val stdlibJar = pathOf(stdlibUrl)
    val outFile = File.createTempFile("tuner-decode", ".pcm")
    outFile.deleteOnExit()
    val pb = ProcessBuilder(
        javaBin.absolutePath,
        "-cp", listOf(jflacJar.absolutePath, classesPath.absolutePath, stdlibJar.absolutePath)
            .joinToString(File.pathSeparator),
        "tuner.audio.FlacDecodeCliKt",
        file.absolutePath,
        outFile.absolutePath,
    )
    println("[FlacLoader] 常规解码卡死 → 子进程兜底：${pb.command().joinToString(" ")}")
    val proc = pb.start()
    if (!proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
        proc.destroyForcibly()
        // 【报错要说清"是缺解码器"而不是"文件坏"】这个文件本身没问题（ffmpeg/afconvert 都能解），
        // 卡住的是 jflac 1.5.2 自己（24bit/48kHz 会死循环）。所以提示要给出可操作的办法。
        throw AudioLoadException(
            "这个 FLAC 用 jflac 解不了（24bit 大文件会死循环）：装个 ffmpeg 就能解" +
                "（macOS 上会优先用系统自带的 afconvert，找不到它才会走到这里）"
        )
    }
    val err = proc.errorStream.readBytes().toString(Charsets.UTF_8)
    if (proc.exitValue() != 0) {
        throw AudioLoadException("解码子进程失败：${err.take(200)}")
    }
    val data = outFile.readBytes()
    if (data.size < 16) throw AudioLoadException("解码子进程的输出损坏（不足 16 字节头）")
    val buf = java.nio.ByteBuffer.wrap(data)
    val sr = buf.int
    val ch = buf.int
    val frames = buf.long
    val pcm = ShortArray((data.size - 16) / 2)
    for (i in pcm.indices) {
        pcm[i] = ((data[16 + i * 2].toInt() and 0xFF) or (data[16 + i * 2 + 1].toInt() shl 8)).toShort()
    }
    val format = AudioFormat(PCM_SIGNED, sr.toFloat(), 16, ch, ch * 2, sr.toFloat(), false)
    outFile.delete()   // 【用完即删】同 decodeViaFfmpeg（长跑 app 不积累临时文件）
    return LoadedAudio(file, format, frames, pcm)
}
