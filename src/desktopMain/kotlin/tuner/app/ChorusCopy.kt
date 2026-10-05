// ============================================
// 【ChorusCopy.kt】"副歌复制"的纯函数内核（创新清单 1.2 的第一半）
//
// 【用户痛点（来自创新清单）】一首歌里副歌往往重复两到三遍，而每一遍的逐字时间**几乎一样**——
//   现在只能再手工打一遍（一首歌的工作量里有相当大一块是这种重复劳动）。
//
// 【为什么先做"纯函数 + 一键复制"，而不是先做"音频自相似自动找重复段"】
//   自动找重复段要引入 chroma/自相似 DSP，误差与调参空间都大（容易"帮你找错地方"）；
//   而"我已经知道第二遍从哪儿开始，把第一遍的轴平移过来"这件事**完全确定**，
//   收益却是最大的一块。所以先把它做扎实（可测、可撤回），自动检测以后再加。
//
// 【一句话用法】选中第一遍副歌的字帧 → 把播放条放到第二遍副歌的起点 → 按 ⇧⌘D。
//
// 【不变式（由测试守）】
//   · 只复制**已打轴**的字帧（未打轴的没有时间可平移）；
//   · 时间平移量 = 目标帧 − 选区第一个字帧的起始帧（"第一个字的起点对齐到播放条"）；
//   · 复制出的字帧**简谱与八度点照抄**（副歌的旋律是一样的）；
//   · 原字帧**一个都不动**（这是"复制"不是"移动"）；结果按时间排序。
// ============================================
package tuner.app

import tuner.model.CharFrame

object ChorusCopy {

    /** 一次复制的结果（给状态栏说人话用） */
    data class Plan(
        val frames: List<CharFrame>,   // 要新增的字帧（已按时间排序）
        val skippedUnplaced: Int,      // 因为"还没打轴"被跳过的个数
        val offsetFrames: Long,        // 平移了多少帧
    ) {
        val count: Int get() = frames.size
        val offsetMs: Double get() = offsetFrames * 1000.0 / tuner.Constants.DEFAULT_SAMPLE_RATE
    }

    /**
     * 计划"把 [from] 这段字帧复制到 [targetFrame]"。
     * 纯函数：只读输入、返回新对象，不碰工程状态（所以能单独测、也能先预览再确认）。
     */
    fun plan(chars: List<CharFrame>, from: IntRange, targetFrame: Long): Plan {
        val picked = from.filter { it in chars.indices }.map { chars[it] }
        val placed = picked.filter { it.isPlaced }
        val skipped = picked.size - placed.size
        if (placed.isEmpty()) return Plan(emptyList(), skipped, 0L)
        val firstStart = placed.first().startFrame
        val offset = targetFrame - firstStart
        val copies = placed.map { src ->
            // 【逐字段拷贝，不用 copy()】CharFrame 不是 data class（字段是可变状态）—— 见 model/Project.kt
            CharFrame(
                startFrame = src.startFrame + offset,
                endFrame = src.endFrame + offset,
                transposeCache = src.transposeCache,
                jianpu = src.jianpu,                 // 副歌旋律一样 → 简谱照抄
                jianpuOctave = src.jianpuOctave,
            )
        }.sortedBy { it.startFrame }
        return Plan(copies, skipped, offset)
    }
}
