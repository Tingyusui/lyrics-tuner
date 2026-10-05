// FLAC 解码子进程入口。存在的理由：jflac 1.5.2 在 Gradle 测试 worker（Compose 全量 classpath）里解码
// 某些 FLAC（24bit/48kHz）会无限自旋（jstack 实测 74 秒 CPU 全占、找不到帧同步点也不 EOF），
// 而最小 classpath 的独立 JVM 里 500ms 就能读完 —— 环境等价于"独立 java"，是唯一验证过稳定的路径。
// 协议：FlacDecodeCliKt <输入> <输出>；输出 = 16 字节头（sampleRate Int、channels Int、frames Long，大端）
// + 16bit 交织 PCM（小端）；退出码 0 = 成功。输出 16bit 是为了与 FlacLoader 的"统一归一成 16bit"口径一致。
package tuner.audio

import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem

fun main(args: Array<String>) {
    if (args.size < 2) {
        System.err.println("用法：FlacDecodeCli <输入文件> <输出文件>")
        kotlin.system.exitProcess(2)
        return
    }
    val input = File(args[0])
    val output = File(args[1])
    try {
        if (!input.isFile) throw IllegalStateException("输入文件不存在：${input.name}")
        // 与 FlacLoader 同口径：源位深 = 目标位深、一条流走到黑（不重试位深）。
        val enc = AudioSystem.getAudioInputStream(input)
        val src = enc.format
        val bits = src.sampleSizeInBits.takeIf { it in 16..32 } ?: 16
        val target = AudioFormat(
            AudioFormat.Encoding.PCM_SIGNED, src.sampleRate, bits, src.channels,
            src.channels * bits / 8, src.sampleRate, false,
        )
        val pcm = AudioSystem.getAudioInputStream(target, enc)
        System.out.println("[Cli] 转换 OK，开始读（frameSize=${target.channels * target.sampleSizeInBits / 8}）")
        val frameSize = target.channels * target.sampleSizeInBits / 8
        val bytes = ArrayList<ByteArray>()
        var total = 0L
        val buf = ByteArray(65536)
        while (true) {
            val n = pcm.read(buf)
            if (n <= 0) break
            bytes.add(buf.copyOf(n))
            total += n
        }
        val bytesPerSample = target.sampleSizeInBits / 8
        val samples = ShortArray((total / bytesPerSample).toInt())
        var bi = 0
        var si = 0
        for (chunk in bytes) {
            while (bi + bytesPerSample <= chunk.size) {
                samples[si] = when (bytesPerSample) {
                    2 -> (((chunk[bi + 1].toInt()) shl 8) or (chunk[bi].toInt() and 0xFF)).toShort()
                    3 -> (((chunk[bi + 2].toInt()) shl 8) or (chunk[bi + 1].toInt() and 0xFF)).toShort()
                    else -> (((chunk[bi + 3].toInt()) shl 8) or (chunk[bi + 2].toInt() and 0xFF)).toShort()
                }
                bi += bytesPerSample
                si++
            }
            bi = 0
        }
        DataOutputStream(FileOutputStream(output)).use { out ->
            out.writeInt(src.sampleRate.toInt())
            out.writeInt(src.channels)
            out.writeLong(samples.size.toLong() / src.channels)
            for (s in samples) out.writeShort(s.toInt())
        }
        println("[FlacDecodeCli] 解出 ${samples.size / src.channels} 帧 @ ${src.sampleRate.toInt()}Hz × ${src.channels} 声道 → ${output.name}")
        kotlin.system.exitProcess(0)
    } catch (e: Exception) {
        System.err.println("解码失败：${e.message}")
        kotlin.system.exitProcess(1)
    }
}
