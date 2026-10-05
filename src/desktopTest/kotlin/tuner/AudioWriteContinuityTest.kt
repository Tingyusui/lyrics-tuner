// 播放内容连续性回归：写线程曾经用**墙钟位置**决定写哪一段源帧，而 write() 只在输出缓冲区满时才阻塞，
// 缓冲区有空间就立刻返回、墙钟几乎没走 → 同一段源帧被反复写进缓冲区（一按播放/一跳转就是刺耳嗡嗡失真）。
// 正确做法是内容驱动：写出去多少，游标（nextSrcFrame）就往前走多少。这里直接开 AudioPlayer 的写日志断言。
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

import java.io.File
import tuner.audio.loadAudio

class AudioWriteContinuityTest {

    private val flac = Constants.DEFAULT_AUDIO   // 相对查找：别写死机器路径

    // 从 0 播放：写出去的每一块必须从上一块的结尾接着写（不重复 = 不失真，不跳帧 = 不丢音）
    @Test
    fun writtenChunksAreStrictlyContiguous() {
        val loaded = loadAudio(flac)
        val player = tuner.audio.AudioPlayer(loaded)
        try {
            player.recordWrites = true
            player.play(0L)
            Thread.sleep(1200)
            player.pause()
            player.recordWrites = false

            val log = player.writeLog.toList()
            assertTrue(log.size >= 5, "应记录到多块写入，实际 ${log.size} 块")
            println("[写入] 共 ${log.size} 块，前 6 块 = " + log.take(6).joinToString { "${it.first}..${it.last + 1}" })

            assertEquals(0L, log.first().first, "第一块应从第 0 帧开始")

            // 核心：后一块的起点必须 == 前一块的终点
            var prevEnd = log.first().first
            var overlaps = 0
            var gaps = 0
            for (r in log) {
                if (r.first < prevEnd) overlaps++
                if (r.first > prevEnd) gaps++
                assertTrue(r.last >= r.first, "块内区间不应为空：$r")
                prevEnd = r.last + 1
            }
            assertEquals(0, overlaps, "有 $overlaps 处内容重复（就是那个失真 bug）")
            assertEquals(0, gaps, "有 $gaps 处内容跳帧")

            // 写入总量应约等于播放时长（1.2 秒 × 40000 帧，含约 0.1 秒缓冲）
            val covered = prevEnd
            val expect = 40000L * 12 / 10
            println("[写入] 总覆盖 $covered 帧，期望约 $expect 帧（含约 0.1 秒缓冲）")
            assertTrue(
                covered > expect / 2 && covered < expect * 2,
                "写入总量异常：$covered 帧",
            )

            println("[写入] 播放位置 = ${player.positionFrames} 帧")
            assertTrue(player.positionFrames > 40000L / 2, "播放位置应明显推进")
        } finally {
            player.close()
        }
    }

    // 跳转后再播：游标必须从新区间重新开始，不能接着旧位置写（"每次 seek 都响一声失真"的直接回归）
    @Test
    fun seekRestartsContentCursor() {
        val loaded = loadAudio(flac)
        val player = tuner.audio.AudioPlayer(loaded)
        try {
            player.play(0L)
            Thread.sleep(300)

            // 必须在**播放中**跳转：seek 内部会 flush + 从新位置重新开播（和界面上拖播放线一致）；
            // 暂停状态下 seek 只是挪位置，不会产生新的写入
            val target = 40000L * 30
            player.recordWrites = true
            player.seek(target)
            Thread.sleep(500)
            player.pause()
            player.recordWrites = false

            val log = player.writeLog.toList()
            assertTrue(log.isNotEmpty(), "跳转后应有写入记录")
            println("[跳转] 目标帧=$target，写入前 3 块 = " + log.take(3).joinToString { "${it.first}..${it.last + 1}" })

            assertEquals(target, log.first().first, "跳转后第一块应从目标帧开始")

            var prevEnd = log.first().first
            for (r in log) {
                assertEquals(prevEnd, r.first, "跳转后仍有内容不连续：$r（上一块结束于 $prevEnd）")
                prevEnd = r.last + 1
            }
        } finally {
            player.close()
        }
    }

    // 把"实际写出去的字节流"重建出来与源 PCM 逐字节比对 —— "送到声卡的数据是不是原样"的硬证据
    // （写日志给源帧区间，renderChunk 用同样参数再渲染一遍；字节序、声道交错、位深全在内）
    @Test
    fun writtenBytesMatchSourcePcmExactly() {
        val loaded = loadAudio(flac)
        val player = tuner.audio.AudioPlayer(loaded)
        try {
            // 从 10 秒处播（避开开头），录 1 秒
            val from = 40000L * 10
            player.recordWrites = true
            player.play(from)
            Thread.sleep(1000)
            player.pause()
            player.recordWrites = false

            val log = player.writeLog.toList()
            assertTrue(log.isNotEmpty(), "应有写入记录")

            val frameSize = loaded.format.frameSize
            val rebuilt = java.io.ByteArrayOutputStream()
            for (r in log) {
                val n = (r.last + 1 - r.first).toInt()
                rebuilt.write(player.renderChunk(r.first, n.toLong(), n))
            }
            val bytes = rebuilt.toByteArray()

            val coveredSrcFrames = log.sumOf { (it.last + 1 - it.first) }
            assertEquals(
                coveredSrcFrames.toInt() * frameSize, bytes.size,
                "重建字节数应等于覆盖帧数×帧长",
            )

            var mismatch = 0
            var firstBad = -1
            var idx = 0
            outer@ for (r in log) {
                var f = r.first
                while (f <= r.last) {
                    for (c in 0 until loaded.format.channels) {
                        val s = loaded.pcm[(f * loaded.format.channels + c).toInt()].toInt()
                        val lo = (s and 0xFF).toByte()
                        val hi = ((s shr 8) and 0xFF).toByte()
                        if (bytes[idx] != lo || bytes[idx + 1] != hi) {
                            if (firstBad < 0) firstBad = idx
                            mismatch++
                        }
                        idx += 2
                    }
                    f++
                }
            }
            println("[字节] 重建 ${bytes.size} 字节，覆盖 $coveredSrcFrames 帧，不一致字节对 $mismatch")
            assertEquals(0, mismatch, "写出去的字节与源 PCM 不一致（首个位置 $firstBad）")

            assertEquals(from, log.first().first, "第一块应从指定起点开始")
        } finally {
            player.close()
        }
    }
}
