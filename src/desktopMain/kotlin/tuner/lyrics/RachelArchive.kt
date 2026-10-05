// `.rachel` 分发归档（v5）的读 + 写（官方文档 rachel-ylcs/ylcs-kmp · ylcs-docs/docs/tool/mod.md，本机 base.rachel 实测过）。
// 布局：Archive = magic:Int=1211 · version:Int=5 · mediaCount:Int · info:LengthString · Media × mediaCount；
//       Media = id:LengthString · resourceCount:Int · Resource × resourceCount；
//       Resource = type:LengthString · dataLength:Int · chunkedData。
// 所有 Int = 4 字节【大端】，字符串 = Int byteLength + UTF-8 bytes。
// ★ chunkedData 每 65536 真实字节后插 1 个随机字节：storedLength = dataLength + floor(dataLength/65536)，
//   长度恰为 65536 整数倍时最后一个完整块后仍有填充。
// 写入是读取的**严格逆过程**，有回写往返测试守着：真实 base.rachel 读出来再写一遍，逐槽位字节必须完全一致。
package tuner.lyrics

import java.io.File
import java.io.RandomAccessFile

// 归档里的一首媒体：id + 全部槽位的字节。
class RachelMedia(
    val id: String,
    val slots: Map<String, ByteArray>,   // 槽位名（config/audio/...）→ 原始字节
)

// 协议里的资源类型（`.rachelres` 的那些名字）—— 写归档时不要拼错。
object RachelSlots {
    const val CONFIG = "config"                  // MusicInfo JSON
    const val AUDIO = "audio"                    // 原曲音频
    const val ACCOMPANIMENT = "accompaniment"    // 伴奏音频（旁路资源，部署形态里在目录里）
    const val LYRICS = "lyrics"                  // LRC 歌词
    const val RHYME = "rhyme"                    // 动态歌词/琴韵谱面
    const val BACKGROUND = "background"          // 背景图
    const val RECORD = "record"                  // 唱片图（注意：不是"打轴记录"！本机实测是 WebP）
    // ★ 本工程自己的槽位（打轴结果 JSON）：不复用 record —— 实测 1201/1252 的 record 是 **WebP 图片**
    //（唱片/碟片图），是"这首歌的媒体"之一，塞打轴数据会破坏生态语义（ylcs 那边会当图片读）。
    const val TUNER = "tuner"
}

object RachelArchive {

    const val MAGIC = 1211
    const val VERSION = 5
    private const val CHUNK = 65536

    // 读一个 .rachel 归档 → 全部媒体。用 RandomAccessFile 是因为归档几十 MB（1201 的 base.rachel = 67MB），
    // 按需 seek 读比一次性 readBytes 省内存（尤其只要 audio 一个槽位时）。
    fun read(file: File): List<RachelMedia> {
        if (!file.isFile) throw LyricsImportException("归档不存在：${file.name}")
        RandomAccessFile(file, "r").use { raf ->
            // ① 头：magic / version / mediaCount
            val magic = readInt(raf)
            if (magic != MAGIC) throw LyricsImportException("这不是 .rachel 归档（magic=$magic，应为 $MAGIC）：${file.name}")
            val version = readInt(raf)
            if (version != VERSION) throw LyricsImportException(".rachel 版本不支持（v$version，本工程只认 v$VERSION）：${file.name}")
            val mediaCount = readInt(raf)
            // ② 归档级 ModInfo JSON（本工程不用它的内容，但要跳过）
            val infoLen = readInt(raf)
            skipFully(raf, infoLen.toLong())

            // ③ 每首媒体：id + 资源
            val out = ArrayList<RachelMedia>(mediaCount.coerceAtMost(64))
            repeat(mediaCount) {
                val idLen = readInt(raf)
                val id = readString(raf, idLen)
                val resourceCount = readInt(raf)
                val slots = HashMap<String, ByteArray>(resourceCount.coerceAtMost(16))
                repeat(resourceCount) {
                    val typeLen = readInt(raf)
                    val type = readString(raf, typeLen)
                    val dataLength = readInt(raf)
                    if (dataLength <= 0) throw LyricsImportException("归档里 $id 的 $type 槽位长度非法（$dataLength）")
                    slots[type] = readChunked(raf, dataLength)
                }
                out.add(RachelMedia(id, slots))
            }
            return out
        }
    }

    // 读一个"带填充"的资源负载并丢掉填充：每 65536 真实字节后跟 1 个随机字节，余数不追加；
    // ★ 恰好整数倍时最后一块后面也有填充（与写侧严格对称）。
    private fun readChunked(raf: RandomAccessFile, dataLength: Int): ByteArray {
        val out = ByteArray(dataLength)
        var written = 0
        var pos = 0
        while (written < dataLength) {
            val real = minOf(CHUNK, dataLength - written)   // 这一块的真实字节数
            readFully(raf, out, pos, real)
            written += real
            pos += real
            if (written < dataLength || written % CHUNK == 0) {
                // 还有余数 → 中间必有填充；或恰好整块边界 → 也有填充
                raf.skipBytes(1)
            }
        }
        return out
    }

    // 把若干媒体写成一个 v5 归档（读取的严格逆过程）。填充字节写固定 0：那 1 个字节是"随机填充"，读者只看位置
    // 不看内容，写 0 同样合法但**可复现**（测试能逐字节比对，出问题 diff 一眼看得出）。
    fun write(file: File, media: List<RachelMedia>, info: String = "{}") {
        require(media.isNotEmpty()) { "归档至少要有一首媒体" }
        file.parentFile?.mkdirs()
        java.io.BufferedOutputStream(java.io.FileOutputStream(file), 1 shl 16).use { out ->
            writeInt(out, MAGIC)
            writeInt(out, VERSION)
            writeInt(out, media.size)
            writeString(out, info)
            for (m in media) {
                writeString(out, m.id)
                writeInt(out, m.slots.size)
                for ((slot, data) in m.slots) {
                    require(data.isNotEmpty()) { "槽位 $slot 是空的：协议要求长度 > 0（空槽位就别写进来）" }
                    // 官方上限"单资源不应接近/超过 2 GiB"：长度字段是 4 字节 Int，超 2GiB 会写成负数、文件直接废掉。
                    require(data.size < (1 shl 31) - (1 shl 20)) {
                        "槽位 $slot 太大（${data.size / 1048576}MB）：官方协议要求单资源不要接近 2GiB"
                    }
                    writeString(out, slot)
                    writeInt(out, data.size)
                    writeChunked(out, data)
                }
            }
        }
    }

    // 写"带填充"的负载（与 readChunked 的公式一一对应）：每 65536 真实字节后跟 1 个填充字节；
    // ★ 恰好整数倍时最后一块后面也要跟（往返测试守着）。
    private fun writeChunked(out: java.io.OutputStream, data: ByteArray) {
        var written = 0
        while (written < data.size) {
            val real = minOf(CHUNK, data.size - written)
            out.write(data, written, real)
            written += real
            if (written < data.size || written % CHUNK == 0) out.write(0)
        }
    }

    private fun writeInt(out: java.io.OutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF); out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF); out.write(v and 0xFF)
    }

    private fun writeString(out: java.io.OutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        writeInt(out, b.size)
        out.write(b)
    }

    private fun readInt(raf: RandomAccessFile): Int {
        val b = ByteArray(4)
        readFully(raf, b, 0, 4)
        return ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
    }

    private fun readString(raf: RandomAccessFile, len: Int): String {
        val b = ByteArray(len)
        readFully(raf, b, 0, len)
        return String(b, Charsets.UTF_8)
    }

    private fun readFully(raf: RandomAccessFile, buf: ByteArray, off: Int, len: Int) {
        var done = 0
        while (done < len) {
            val n = raf.read(buf, off + done, len - done)
            if (n <= 0) throw LyricsImportException("归档在读到一半时结束了（文件损坏？）")
            done += n
        }
    }

    private fun skipFully(raf: RandomAccessFile, n: Long) {
        var left = n
        while (left > 0) {
            val skipped = raf.skipBytes(left.toInt())
            if (skipped <= 0) throw LyricsImportException("归档在读到一半时结束了（文件损坏？）")
            left -= skipped
        }
    }
}
