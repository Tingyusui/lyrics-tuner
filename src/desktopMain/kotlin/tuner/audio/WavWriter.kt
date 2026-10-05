// 写标准 WAV 文件（16bit PCM），用于"一键渲染"：伴奏 + 钢琴混成一条音频。
// 自己写而不走 AudioSystem.write：数据是内存里的 ShortArray，包流也行，但 WAV 头只有 44 字节、格式固定，
// 自己写更直观、少一层对象，还保证三平台字节完全一致（写文件是低频操作，无性能顾虑）。
package tuner.audio

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

object WavWriter {

    /** 把交错 PCM 写成一个 WAV 文件（父目录自动创建）；pcm = 交错排列的 16bit 采样（左右左右…）。 */
    fun write(out: File, pcm: ShortArray, sampleRate: Int, channels: Int): File {
        out.parentFile?.mkdirs()                       // 目录不存在就先建（第一次导出时会用到）
        val dataBytes = pcm.size * 2                   // 16bit = 每采样 2 字节
        val byteRate = sampleRate * channels * 2       // 每秒字节数
        val blockAlign = channels * 2                  // 每帧字节数（所有声道加起来）
        BufferedOutputStream(FileOutputStream(out)).use { w ->
            w.write("RIFF".toByteArray())              // 块标识
            w.write(le32(36 + dataBytes))              // 后面还有多少字节（36 = 头剩余部分 + 数据）
            w.write("WAVE".toByteArray())              // 文件类型
            w.write("fmt ".toByteArray())              // 格式块标识
            w.write(le32(16))                          // 格式块长度（PCM 固定 16）
            w.write(le16(1))                           // 编码方式：1 = PCM（线性量化）
            w.write(le16(channels))                    // 声道数
            w.write(le32(sampleRate))                  // 采样率
            w.write(le32(byteRate))                    // 字节率 = 采样率 × 块对齐
            w.write(le16(blockAlign))                  // 块对齐（一帧多少字节）
            w.write(le16(16))                          // 位深 16
            w.write("data".toByteArray())              // 数据块标识
            w.write(le32(dataBytes))                   // 数据长度
            for (s in pcm) {                           // 逐个采样写小端两字节
                w.write(s.toInt() and 0xFF)            // 低字节
                w.write((s.toInt() shr 8) and 0xFF)    // 高字节
            }
        }
        return out
    }

    // WAV 是小端序，Java 的整数是大端，所以要自己拆字节。
    private fun le32(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte(),
    )

    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
}
