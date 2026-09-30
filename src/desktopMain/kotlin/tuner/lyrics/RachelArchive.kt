// ============================================
// 【RachelArchive.kt】`.rachel` 分发归档（v5）的读取
//
// 【用户需求（2026-09-25）】"显然音频要 audio 啊，没有的话，你去找 base.rachel 的解析方法"
// —— 1201 里没有 audio.rachelres（原曲），只有 base.rachel（部署形态的基础归档，
// 里面装着 config/audio/record/background/lyrics 五项基础资源）。
//
// 【v5 二进制布局】（协议文档：ylcs-docs/docs/tool/mod.md，本机实测 base.rachel 验证过）
//   所有 Int = 4 字节【大端】；字符串 = Int byteLength + UTF-8 bytes
//
//   Archive
//   ├─ magic: Int = 1211
//   ├─ version: Int = 5          ← 解析器要求精确 == 5（没有 v1~v4 迁移）
//   ├─ mediaCount: Int
//   ├─ info: LengthString        ← ModInfo JSON（归档级，只有 author）
//   └─ Media × mediaCount
//      ├─ id: LengthString
//      ├─ resourceCount: Int
//      └─ Resource × resourceCount
//         ├─ type: LengthString  ← config/audio/record/background/lyrics/…
//         ├─ dataLength: Int     ← 真实资源字节数（不含填充）
//         └─ chunkedData         ← 负载以 65536 字节为间隔插 1 个随机字节：
//                                  [≤65536 真实字节][1 随机字节] × times + [余数]
//                                  storedLength = dataLength + floor(dataLength / 65536)
//                                  ★ 长度恰为 65536 整数倍时，最后一个完整块后仍有填充
//
// 【只读】本工程只需要"解出某个槽位的字节"（如 audio）；Preview/Release 那套
//   写入/解包到目录的能力不需要 —— 保持最小实现，读者越简单越不会出 bug。
// ============================================
package tuner.lyrics

import java.io.File
import java.io.RandomAccessFile

// ============================================
// 【RachelMedia】归档里的一首媒体：id + 全部槽位的字节
// ============================================
class RachelMedia(
    val id: String,
    val slots: Map<String, ByteArray>,   // 槽位名（config/audio/...）→ 原始字节
)

object RachelArchive {

    const val MAGIC = 1211
    const val VERSION = 5
    private const val CHUNK = 65536

    // ============================================
    // 【read】读一个 .rachel 归档 → 全部媒体
    // 【逐块解填充】负载按"每 65536 真实字节后跟 1 个随机字节"存储，
    // 读的时候按同一公式把填充丢掉。
    // 【为什么用 RandomAccessFile】归档几十 MB（1201 的 base.rachel = 67MB），
    // 一次性 readBytes 也可以，但按需 seek 读更省内存 —— 尤其只要 audio 一个槽位时。
    // ============================================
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

    // ============================================
    // 【readChunked】读一个"带填充"的资源负载，丢掉填充字节，返回真实字节
    // 精确规则（协议文档）：完整块数量 times = dataLength / 65536，
    // 每个完整块后 1 个随机字节；余数直接写、不追加。
    // ★ 长度恰为 65536 整数倍时最后一个完整块后仍有填充。
    // ============================================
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
