// 音频解码：FLAC/WAV → PCM（全曲常驻内存）。AudioSystem 靠 jflac 的 SPI 认出 .flac，
// 再用"格式转换"变成 PCM_SIGNED 就能按字节读采样值 —— 但 jflac 1.5.2 对某些 FLAC 会稳定死循环，
// 所以 FLAC 一律交给子进程三级解码：ffmpeg → afconvert(macOS 自带) → jflac 子进程，120 秒强杀。
package tuner.audio

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioFormat.Encoding.PCM_SIGNED
import javax.sound.sampled.AudioFormat.Encoding.PCM_FLOAT
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import java.io.File

import tuner.Constants

class LoadedAudio(
    val file: File,          // 来源文件（状态栏显示文件名用）
    val format: AudioFormat, // 采样率/位深/声道（播放器要用同样的格式开输出线）
    val frames: Long,        // 总帧数（1 帧 = 一次左右声道采样）
    val pcm: ShortArray,     // 全部采样值（交错排列 L R L R；★ 永远 16bit，见下面的归一说明）
)

class AudioLoadException(message: String, cause: Throwable? = null) : Exception(message, cause)   // 加载失败；message 是给用户看的中文

// 解码 180 秒的 FLAC 实测约 300ms，必须在后台线程跑（TunerState 里用 Coroutines.io {} 包起来）。
fun loadAudio(file: File): LoadedAudio {
    if (!file.exists()) throw AudioLoadException("文件不存在：${file.name}")

    // FLAC 分流到 decodeFlac：jflac 1.5.2 对某些 24bit/48kHz 的 FLAC 会稳定死循环（readNextFrame 找不到帧同步点
    // 也永不 EOF，CPU 全占且看门狗线程打断不了），而 ffmpeg 对同一文件零错误完整解码。
    // ★ 诊断教训：`cmd | head; echo $?` 里的 $? 是 head 的退出码不是 java 的，别被它骗出"独立 java 能解"的结论。
    val isFlac = file.extension.equals("flac", ignoreCase = true) || runCatching {
        file.inputStream().use { s -> s.readNBytes(4) }.contentEquals("fLaC".toByteArray(Charsets.US_ASCII))
    }.getOrDefault(false)
    if (isFlac) return decodeFlac(file)

    // mp3/ogg 没有 SPI → 这里会抛异常，catch 成中文提示。
    val encoded = try {
        AudioSystem.getAudioInputStream(file)
    } catch (e: Exception) {
        throw AudioLoadException("读不了这个文件（只支持 FLAC/WAV）：${file.name}", e)
    }
    return encoded.use {   // use = 用完自动关闭（等价 try-with-resources）
        val srcFormat = it.format

        // ★ 一条流走到黑，目标位深 = 源位深，绝不重开流换位深 —— 这是 1252 卡死 5 分钟的根治：
        // 老实现按位深逐个试、失败就重开第二条流再试，"重开流再转换"会让 jflac 的 readNextFrame 无限自旋
        // （实测 jstack 141 秒 CPU 全在 BadHeaderException.fillInStackTrace 上，close 都拦不住），
        // 而直接 24bit 一条流 500ms 就读完同一个文件；况且 jflac 的转换器只支持"源位深 = 目标位深"，
        // 所以"源位深当目标位深"本来就一次成功，采样值最后统一取高 16 位归一（见下）。
        val bitDepth = srcFormat.sampleSizeInBits.takeIf { it in 16..32 } ?: 16
        val target = AudioFormat(
            PCM_SIGNED,
            srcFormat.sampleRate,
            bitDepth,
            srcFormat.channels,
            srcFormat.channels * bitDepth / 8,
            srcFormat.sampleRate,
            false,   // 小端
        )
        val pcmStream = try {
            AudioSystem.getAudioInputStream(target, it)   // 这个重载 = "转换"（target 是想要的格式）
        } catch (e: Exception) {
            throw AudioLoadException("这个编码转换不成 PCM（$srcFormat）：${e.message}", e)
        }
        val targetFormat = target

    val frameSize = targetFormat.channels * targetFormat.sampleSizeInBits / 8   // 按实际位深算：24bit 立体声 = 6 字节/帧（不能写死 16bit 的 4）
    val stream = pcmStream   // 【手动管理】卡死时要跳过 close（jflac 卡死时 close 也可能卡）
    run {   // 读取段（用 run 块兜住，正常/卡死两条路都从这里出去）
        val bytes = ArrayList<ByteArray>()
        var total = 0L
        val buf = ByteArray(65536)
        // 无进展看门狗：20 秒没推进 = 卡死 → 关流 → 走子进程兜底（FLAC 已在 decodeFlac 分流，这里兜 WAV 等其它流）。
        val progress = longArrayOf(0L)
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
            while (true) {
                if (stuck.get()) { decodeStuck = true; break }
                val n = stream.read(buf)
                if (n <= 0) break
                bytes.add(buf.copyOf(n))            // 注意 copyOf：buf 会被复用
                total += n
                progress[0] = total                 // 喂看门狗（有进展就不触发）
            }
        } catch (e: java.io.IOException) {
            // 看门狗关流后 read 抛 IOException：卡死触发的按卡死处理，否则原样抛。
            if (!stuck.get()) throw AudioLoadException("解码时读流失败：${e.message}", e)
            decodeStuck = true
        } finally {
            stuck.set(true)                         // 正常结束也要停看门狗
            watchdog.interrupt()
        }
        if (decodeStuck) {
            // 不 close 卡住的流：jflac 卡死时 close 也可能卡，泄漏一个句柄比再次卡死强。
            return decodeViaSubprocess(file)
        }

        // 全曲 PCM 常驻内存，超 30 分钟直接拒绝（避免 OOM）。
        val totalFrames = total / frameSize
        val sampleRate = srcFormat.sampleRate.toInt()
        if (totalFrames > Constants.MAX_DURATION_SECONDS * sampleRate) {
            throw AudioLoadException("音频太长（${totalFrames / sampleRate / 60} 分钟），超过 30 分钟上限，请先切片")
        }

        // 字节 → 16bit 采样值：16bit 取两字节、24/32bit 取高 16 位、float 走 IEEE754 → ×32767。
        val bytesPerSample = targetFormat.sampleSizeInBits / 8
        val isFloat = targetFormat.encoding == PCM_FLOAT
        val pcm = ShortArray((total / bytesPerSample).toInt())
        var bi = 0
        var si = 0
        for (chunk in bytes) {
            while (bi + bytesPerSample <= chunk.size) {
                pcm[si] = when {
                    isFloat -> {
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
                bi += bytesPerSample
                si++
            }
            bi = 0                              // 下一块从头读（块边界不会有半字节）
        }

        // ★ 收口：LoadedAudio.format 与 pcm 必须永远一致 = PCM_SIGNED 16bit。
        // 24/32bit 输出线在部分 Linux 混音器/声卡上打不开或表现怪异（用户实测"只有左声道输出纯净的噪音"），
        // 就算开上了，位深不匹配也会把整条数据流错位成白噪音。
        val normalized = AudioFormat(
            PCM_SIGNED,
            srcFormat.sampleRate,       // 采样率跟源一致（48kHz 进来还是 48kHz）
            16,                         // ★ 永远 16bit（与 pcm 数组一致）
            srcFormat.channels,
            srcFormat.channels * 2,     // 一帧 = 声道 × 2 字节
            srcFormat.sampleRate,
            false,                      // 小端
        )
        runCatching { stream.close() }   // 正常读完才关流（卡死路径已在上面 return 走了）
        LoadedAudio(
            file = file,
            format = normalized,
            frames = totalFrames,
            pcm = pcm,
        )
    }
    }   // ← encoded.use 结束（一条流走到黑：只开一条流，绝不为换位深重开）
}

// FLAC 解码入口。ffmpeg 优先：它是系统的成熟解码器，对 jflac 卡死的那些文件零错误完整解码。
private fun decodeFlac(file: File): LoadedAudio {
    // 读 FLAC 头：jflac 只读 metadata 不做帧解码，1252 的卡死发生在帧解码阶段，读头不卡。
    val src = runCatching {
        AudioSystem.getAudioInputStream(file).use { it.format }
    }.getOrNull() ?: throw AudioLoadException("读不了这个 FLAC 的头：${file.name}")
    findFfmpeg()?.let { return decodeViaFfmpeg(file, src, it) }
    findAfconvert()?.let { return decodeViaAfconvert(file, it) }
    return decodeViaSubprocess(file)
}

/** 在 PATH 里找 ffmpeg（Windows 找 ffmpeg.exe）；没有返回 null */
private fun findFfmpeg(): File? {
    val names = if (System.getProperty("os.name").contains("win", ignoreCase = true)) {
        listOf("ffmpeg.exe")
    } else listOf("ffmpeg")
    return findInPath(names)
}

// 找 macOS 自带的 afconvert（/usr/bin/afconvert）。必须加这一层：macOS 默认没有 ffmpeg → 退到 jflac →
// 24bit/48kHz 死循环 → 子进程也卡死 → 120 秒后报"这个 FLAC 解不了"，把"缺解码器"说成了"文件坏"。
// afconvert（CoreAudio）认得 FLAC，实测同一文件 0.36 秒解完（9654085 帧 / 48kHz / 立体声，与源一致）且无需安装。
// 放在 ffmpeg 之后：ffmpeg 路径结果最可预期，afconvert 只是"没装 ffmpeg 时也能用"的兜底。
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

// macOS：afconvert 转成 16bit WAV 再走"WAV 原生读"那条已验证的路 —— afconvert 只能写容器格式（WAVE/AIFF/CAF）、
// 没有 raw PCM 输出，而 WAV 是 AudioSystem 原生支持的（不经过 jflac），后面直接复用 loadAudio 那套成熟逻辑，
// 位深/采样率口径也天然一致。`-d LEI16` 与 decodeViaFfmpeg 的 s16le 口径一致；不写采样率 = 跟源一致。
// ★ 返回时 file 字段必须是**原文件**：状态栏显示、导出 WAV 的落点都跟着它走，不能指向用完就删的临时文件。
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
        // 复用 loadAudio 读 WAV（原生 PCM，不碰 jflac）；注意把 file 换回原文件。
        val decoded = loadAudio(outFile)
        return LoadedAudio(file = file, format = decoded.format, frames = decoded.frames, pcm = decoded.pcm)
    } finally {
        outFile.delete()   // 用完即删：长跑 app 反复加载不积累临时文件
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
    outFile.delete()   // 用完即删（deleteOnExit 只兜崩溃）
    return LoadedAudio(file, normalized, frames, pcm)
}

// 卡死兜底：拉独立子 JVM（最小 classpath）解码 —— jflac 死循环只在 worker/全量 classpath 环境里触发。
// 协议见 FlacDecodeCli.kt：输出 = 16 字节头（大端 sr/ch/frames）+ 16bit PCM。
private fun decodeViaSubprocess(file: File): LoadedAudio {
    val javaBin = File(System.getProperty("java.home"), "bin/java")
    if (!javaBin.isFile) throw AudioLoadException("找不到 java 二进制（子进程兜底需要）：${javaBin}")
    // URL → 文件路径：jar URL 是 "file:/path/...!/entry"，要剥掉 file: 前缀、在 '!' 处截断、再 URL 解码（空格会编码成 %20）。
    fun pathOf(url: java.net.URL): File {
        val p = java.net.URLDecoder.decode(url.path.substringBefore('!'), "UTF-8").removePrefix("file:")
        return File(p)
    }
    // jflac jar 路径：从 classloader 里 FLACDecoder.class 的 codeSource 拿。
    val jflacUrl = LoadedAudio::class.java.classLoader
        .getResources("org/jflac/FLACDecoder.class").toList().firstOrNull()
        ?: throw AudioLoadException("找不到 jflac 的 jar（子进程兜底需要）")
    val jflacJar = pathOf(jflacUrl)
    // 本项目 classes 目录：FlacDecodeCliKt 所在位置（目录或 jar 都可）。
    val cliUrl = Class.forName("tuner.audio.FlacDecodeCliKt").protectionDomain?.codeSource?.location
        ?: throw AudioLoadException("找不到本项目 classes（子进程兜底需要）")
    val classesPath = pathOf(cliUrl)
    // ★ kotlin-stdlib 必须显式带上：FlacDecodeCliKt 是 Kotlin 编译的，子进程里没有它就会
    // NoClassDefFoundError: kotlin/jvm/internal/Intrinsics（实测踩过）。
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
        // 报错要说清"是缺解码器"而不是"文件坏"：文件本身没问题（ffmpeg/afconvert 都能解），卡住的是 jflac 1.5.2。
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
    outFile.delete()   // 用完即删（长跑 app 不积累临时文件）
    return LoadedAudio(file, format, frames, pcm)
}
