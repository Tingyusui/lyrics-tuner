// ============================================
// 【FlacDecodeCli.kt】FLAC 解码子进程入口
//
// 【为什么存在】jflac 1.5.2 实测 bug：在 Gradle 测试 worker（Compose 全量 classpath）
//   环境里解码某些 FLAC（1252 原曲，24bit/48kHz）时，readNextFrame 会**无限自旋**
//   （jstack 实测 74 秒 CPU 全占、找不到帧同步点也不 EOF）；同一个文件在**最小
//   classpath 的独立 JVM** 里 500ms 就能读完（FlacTest 三次全过的实测数据）。
//   触发条件与 classpath 环境相关且不稳定，与其赌 jflac 不犯病，不如**卡死时
//   拉一个独立子 JVM**（classpath 只挂 jflac 一个 jar）解码 —— 环境等价于
//   "独立 java"，是唯一验证过对 1252 稳定的路径。项目已有"子 JVM 兜底"的先例
//   （PianoRenderCli 对 Gervill 拉模式），这里沿用同一思路。
//
// 【协议】命令行：FlacDecodeCliKt <输入文件> <输出文件>
//   输出 = 简单头（16 字节：sampleRate Int、channels Int、frames Long，大端）
//         + 16bit 交织 PCM（每采样 2 字节小端）
//   退出码 0 = 成功；非 0 = 失败（stderr 有中文说明）。
// 【为什么输出 16bit】与 FlacLoader 的"统一归一成 16bit"口径一致，
//   24bit 源取高 16 位 —— 主进程不需要再做位深处理。
// ============================================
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
        // 与 FlacLoader 同口径：源位深 = 目标位深、一条流走到黑（不重试位深）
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
        // 16bit 归一解包（与 FlacLoader 一致：24bit 取高 16 位）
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
        // 写：16 字节头（大端）+ PCM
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
