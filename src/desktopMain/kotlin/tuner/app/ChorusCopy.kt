// "副歌复制"内核：把第一遍副歌的轴整体平移到播放条（⇧⌘D）；纯函数，能先预览再确认。
// 不变式：只复制已打轴的字帧；平移量 = 目标帧 − 选区第一个字帧起点；简谱与八度照抄；原字帧一个不动；结果按时间排序。
package tuner.app

import tuner.model.CharFrame

object ChorusCopy {

    data class Plan(
        val frames: List<CharFrame>,
        val skippedUnplaced: Int,
        val offsetFrames: Long,
    ) {
        val count: Int get() = frames.size
        val offsetMs: Double get() = offsetFrames * 1000.0 / tuner.Constants.DEFAULT_SAMPLE_RATE
    }

    /** 纯函数：只读输入、返回新对象，不碰工程状态（能先预览再确认） */
    fun plan(chars: List<CharFrame>, from: IntRange, targetFrame: Long): Plan {
        val picked = from.filter { it in chars.indices }.map { chars[it] }
        val placed = picked.filter { it.isPlaced }
        val skipped = picked.size - placed.size
        if (placed.isEmpty()) return Plan(emptyList(), skipped, 0L)
        val firstStart = placed.first().startFrame
        val offset = targetFrame - firstStart
        val copies = placed.map { src ->
            // CharFrame 不是 data class（字段是可变快照状态）→ 只能逐字段拷，别改成 copy()
            CharFrame(
                startFrame = src.startFrame + offset,
                endFrame = src.endFrame + offset,
                transposeCache = src.transposeCache,
                jianpu = src.jianpu,
                jianpuOctave = src.jianpuOctave,
            )
        }.sortedBy { it.startFrame }
        return Plan(copies, skipped, offset)
    }
}
