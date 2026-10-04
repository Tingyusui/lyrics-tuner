// ============================================
// 【RachelArchive.kt】`.rachel` 分发归档（v5）的读取
//
// 【用户需求（2026-09-25）】"显然音频要 audio 啊，没有的话，你去找 base.rachel 的解析方法"
// —— 1201 里没有 audio.rachelres（原曲），只有 base.rachel（部署形态的基础归档，
// 里面装着 config/audio/record/background/lyrics 五项基础资源）。
//
// 【v5 二进制布局】（协议文档：官方仓库 rachel-ylcs/ylcs-kmp 的
//   ylcs-docs/docs/tool/mod.md —— https://github.com/rachel-ylcs/ylcs-kmp
//   开发向导：https://rachel-ylcs.github.io/ylcs-kmp/ ；本机实测 base.rachel 验证过）
//   读与写用的是同一份布局：下面既是解析规则，也是打包规则。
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
// 【写入（2026-10-05 加）】用户要求："做一下保存逻辑：阅读官方文档，做功能打包导出成 *.rachel。
//   然后所有之后的修改就在该 rachel 文件的基础上。" —— 于是这里补上 v5 的**打包**能力：
//   本工程导出的 `.rachel` 就是"这一首歌 + 我们的打轴结果"，之后保存 = 重写这个文件。
//   写入是读取的**严格逆过程**（同一套填充规则，见下面 writeChunked），并有回写往返测试：
//   把真实的 base.rachel 读出来再写一遍，读回去逐槽位字节比对必须完全一致。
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

// ============================================
// 【槽位名】协议里的资源类型（`.rachelres` 的那些名字）—— 写归档时不要拼错
// ============================================
object RachelSlots {
    const val CONFIG = "config"                  // MusicInfo JSON
    const val AUDIO = "audio"                    // 原曲音频
    const val ACCOMPANIMENT = "accompaniment"    // 伴奏音频（旁路资源，部署形态里在目录里）
    const val LYRICS = "lyrics"                  // LRC 歌词
    const val RHYME = "rhyme"                    // 动态歌词/琴韵谱面
    const val BACKGROUND = "background"          // 背景图
    const val RECORD = "record"                  // 唱片图（注意：不是"打轴记录"！本机实测是 WebP）
    // ★ 本工程自己的槽位：打轴结果（JSON）。
    //   【为什么不复用 record】实测 1201/1252 的 record 槽位是 **WebP 图片**（唱片/碟片图），
    //   是"这首歌的媒体"之一；把打轴数据塞进去会破坏生态语义（ylcs 那边会当成图片读）。
    //   所以自开一个名字明确的槽位，原来的槽位一律**原样保留**。
    const val TUNER = "tuner"
}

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

    // ============================================
    // 【write】把若干媒体写成一个 v5 归档（读取的严格逆过程）
    //
    // 【为什么填充字节写 0】协议里那 1 个字节是"随机填充"，读者的公式只看位置、不看内容
    // （本机实测原归档里就是随机值）。我们写固定的 0 —— 同样合法，但**可复现**
    // （测试能逐字节比对，出问题时 diff 一眼看得出）。
    // ============================================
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
                    // 【官方上限】"单资源不应接近/超过 2 GiB"——长度字段是 4 字节 Int，
                    // 超 2GiB 会把长度写成负数、文件直接废掉，所以在打包时就拦住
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

    // ============================================
    // 【writeChunked】写"带填充"的负载（与 readChunked 的公式一一对应）
    //   每 65536 真实字节后跟 1 个填充字节；★ 恰好整数倍时，最后一块后面也要跟
    //（这两条与读取完全对称，往返测试守着）
    // ============================================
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
