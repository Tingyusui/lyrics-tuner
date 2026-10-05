// ============================================
// 【AudioWriteContinuityTest.kt】播放内容连续性回归测试
// 针对的 bug：写线程原来用"墙钟位置"决定要写哪一段源帧
//   val startSrc = clockFrames()
// write() 只在输出缓冲区满时才阻塞；缓冲区有空间时立刻返回，墙钟几乎没走，
// 于是同一段源帧被反复写进缓冲区 —— 一按播放/一跳转就是一阵刺耳的嗡嗡失真。
// 正确做法是内容驱动：写出去多少，游标（nextSrcFrame）就往前走多少。
// 这个测试直接打开 AudioPlayer 的写日志，断言写出去的源帧区间严格首尾相接。
// 跑法：./run.sh desktopTest
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

import java.io.File
import tuner.audio.loadAudio

class AudioWriteContinuityTest {

    // 【合成音频（2026-10-05 用户决定："不要那个老测试了"）】不再依赖真实素材 四万秋（已从机器移走）：
    // 写入连续性跟"音频里是什么"无关 —— 用 60 秒合成 WAV（盖过 30 秒的跳转目标再留余量）。
    private val flac by lazy { TestAudio.syntheticWav(60) }

    // ============================================
    // 【测试 1】从 0 播放：写出去的每一块必须从上一块的结尾接着写
    // 不重复（失真）、不跳帧（丢音）
    // ============================================
    @Test
    fun writtenChunksAreStrictlyContiguous() {
        val loaded = loadAudio(flac)
        val player = tuner.audio.AudioPlayer(loaded)
        try {
            player.recordWrites = true
            player.play(0L)
            Thread.sleep(1200)          // 录 1.2 秒的写入
            player.pause()
            player.recordWrites = false

            val log = player.writeLog.toList()
            assertTrue(log.size >= 5, "应记录到多块写入，实际 ${log.size} 块")
            println("[写入] 共 ${log.size} 块，前 6 块 = " + log.take(6).joinToString { "${it.first}..${it.last + 1}" })

            // ① 第一块必须从 0 开始
            assertEquals(0L, log.first().first, "第一块应从第 0 帧开始")

            // ② 【核心断言】严格首尾相接：后一块的起点 == 前一块的终点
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

            // ③ 写出去的总内容量应约等于播放时长（1.2 秒 × 40000 帧）
            val covered = prevEnd
            val expect = 40000L * 12 / 10
            println("[写入] 总覆盖 $covered 帧，期望约 $expect 帧（含约 0.1 秒缓冲）")
            assertTrue(
                covered > expect / 2 && covered < expect * 2,
                "写入总量异常：$covered 帧",
            )

            // ④ 播放线位置应落在合理范围（界面用它画播放线）
            println("[写入] 播放位置 = ${player.positionFrames} 帧")
            assertTrue(player.positionFrames > 40000L / 2, "播放位置应明显推进")
        } finally {
            player.close()
        }
    }

    // ============================================
    // 【测试 2】跳转后再播：游标必须从新区间重新开始，不能接着旧位置写
    // 这是"每次 seek 都响一声失真"的直接回归
    // ============================================
    @Test
    fun seekRestartsContentCursor() {
        val loaded = loadAudio(flac)
        val player = tuner.audio.AudioPlayer(loaded)
        try {
            // 先在 0 处播一会儿
            player.play(0L)
            Thread.sleep(300)

            // 跳到 30 秒（1200000 帧）—— 注意要在【播放中】跳转，
            // 这样 seek 内部会 flush + 从新位置重新开播（和界面上拖播放线一致）；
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

            // ① 第一块必须从跳转目标开始（不是从上次的位置继续）
            assertEquals(target, log.first().first, "跳转后第一块应从目标帧开始")

            // ② 依然要严格连续
            var prevEnd = log.first().first
            for (r in log) {
                assertEquals(prevEnd, r.first, "跳转后仍有内容不连续：$r（上一块结束于 $prevEnd）")
                prevEnd = r.last + 1
            }
        } finally {
            player.close()
        }
    }

    // ============================================
    // 【测试 3】把播放器"实际写出去的字节流"重建出来，与源文件 PCM 逐字节比对
    // 这是"送到声卡的数据是不是原样"的硬证据：
    //   写日志给出每一块写出去的源帧区间，renderChunk 用同样的参数再渲染一遍，
    //   拼起来的字节流必须和源 PCM 完全一致（字节序、声道交错、位深全在内）。
    // ============================================
    @Test
    fun writtenBytesMatchSourcePcmExactly() {
        val loaded = loadAudio(flac)
        val player = tuner.audio.AudioPlayer(loaded)
        try {
            // 从 10 秒处播，避开开头，录 1 秒
            val from = 40000L * 10
            player.recordWrites = true
            player.play(from)
            Thread.sleep(1000)
            player.pause()
            player.recordWrites = false

            val log = player.writeLog.toList()
            assertTrue(log.isNotEmpty(), "应有写入记录")

            // ① 用同样的参数重建字节流
            val frameSize = loaded.format.frameSize
            val rebuilt = java.io.ByteArrayOutputStream()
            for (r in log) {
                val n = (r.last + 1 - r.first).toInt()
                rebuilt.write(player.renderChunk(r.first, n.toLong(), n))
            }
            val bytes = rebuilt.toByteArray()

            // ② 与源 PCM 对应区间逐字节比对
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

            // ③ 内容必须从 from 开始（不是从 0 或别处）
            assertEquals(from, log.first().first, "第一块应从指定起点开始")
        } finally {
            player.close()
        }
    }
}
