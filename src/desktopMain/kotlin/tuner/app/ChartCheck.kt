// 谱面可玩性检查：导出前把能离线查的硬毛病一次列出来（纯函数，可穷举测试）。
// 规则集中在 Rules —— 这些是我们定的"常见可玩性规则"，不是官方规则书；结果只提示，绝不自动改用户的工程。
package tuner.app

import tuner.model.CharFrame
import tuner.model.PitchKeyframe

data class ChartIssue(
    val code: String,          // 机器可读的代号（界面/测试按它断言，不靠文案）
    val message: String,
    val charIndex: Int? = null,
    val fatal: Boolean = false,// true = 多半会被游戏拒绝；false = 建议改
)

object ChartCheck {

    /** 阈值集中在这里（改规则只动这一处） */
    object Rules {
        const val MIN_DURATION_MS = 30L            // 一个字至少 30ms：更短的按不出来（用毫秒，不绑死采样率）
        const val MAX_LEAP_SEMITONES = 12          // 相邻字之间音高跨度上限（一个人声跳 12 度以上多半填错）
        const val MIN_JIANPU = 1                   // 简谱有效范围 1..7（0=休止符单独算）
        const val MAX_JIANPU = 7
    }

    /**
     * 检查整张谱面。`key` 用来把简谱换算成绝对音高（判断音程跨度）；`sampleRate` 用来把帧换算成毫秒
     * （须传工程真实采样率：FlacLoader 不做重采样，44.1k/48k 的音频若按 40k 算，提示的毫秒数全是错的）。
     * 返回的问题**按严重度排序**（fatal 在前），同级按位置先后 —— 用户从上往下改就行。
     */
    fun check(
        chars: List<CharFrame>,
        keyframes: List<PitchKeyframe>,
        totalFrames: Long,
        key: Int,
        sampleRate: Int,
    ): List<ChartIssue> {
        fun ms(frames: Long) = "%.2fs".format(frames / sampleRate.toDouble())
        val issues = ArrayList<ChartIssue>()
        val placed = chars.withIndex().filter { it.value.isPlaced }

        val unplaced = chars.size - placed.size
        if (unplaced > 0) {
            issues += ChartIssue(
                code = "UNPLACED",
                message = "还有 $unplaced 个字没打轴（谱面会缺这些字）",
                fatal = false,
            )
        }

        for (i in 1 until placed.size) {
            val prev = placed[i - 1]; val cur = placed[i]
            if (cur.value.startFrame <= prev.value.startFrame) {
                issues += ChartIssue(
                    code = "OVERLAP",
                    message = "第 ${cur.index + 1} 个字的起点（${ms(cur.value.startFrame)}）不晚于第 " +
                        "${prev.index + 1} 个（${ms(prev.value.startFrame)}）—— 时间重叠或逆序",
                    charIndex = cur.index,
                    fatal = true,
                )
            }
        }

        // 必须单独遍历所有已打轴字帧：写在"相邻配对"循环里会让第一个字帧的时长永远漏检（测试抓出来的真 bug）
        for ((i, c) in placed) {
            val durMs = (c.endFrame - c.startFrame) * 1000 / sampleRate
            if (durMs < Rules.MIN_DURATION_MS) {
                issues += ChartIssue(
                    code = "TOO_SHORT",
                    message = "第 ${i + 1} 个字只有 $durMs ms（少于 ${Rules.MIN_DURATION_MS} ms）—— 游戏里按不出来",
                    charIndex = i,
                    fatal = false,
                )
            }
        }

        for ((i, c) in chars.withIndex()) {
            if (c.jianpu != -1 && (c.jianpu < Rules.MIN_JIANPU || c.jianpu > Rules.MAX_JIANPU) && c.jianpu != 0) {
                issues += ChartIssue(
                    code = "BAD_JIANPU",
                    message = "第 ${i + 1} 个字的简谱是 ${c.jianpu}（只允许 0 休止符或 1-7）",
                    charIndex = i,
                    fatal = true,
                )
            } else if (c.isPlaced && c.jianpu == -1) {
                issues += ChartIssue(
                    code = "NO_JIANPU",
                    message = "第 ${i + 1} 个字已打轴但没填简谱（游戏里没有音高）",
                    charIndex = i,
                    fatal = false,
                )
            }
        }

        // 相邻字的音高跨度：跳 12 个半音以上多半是填错八度点
        var prevPitch: Pair<Int, Int>? = null
        for ((i, c) in chars.withIndex()) {
            if (!c.isPlaced || c.jianpu == -1) continue
            val pitch = tuner.model.jianpuToMidiPitch(c.jianpu, c.jianpuOctave, key) ?: continue
            prevPitch?.let { (pi, pp) ->
                val leap = kotlin.math.abs(pitch - pp)
                if (leap > Rules.MAX_LEAP_SEMITONES) {
                    issues += ChartIssue(
                        code = "BIG_LEAP",
                        message = "第 ${i + 1} 个字比第 ${pi + 1} 个高了 $leap 个半音（超过 ${Rules.MAX_LEAP_SEMITONES}）" +
                            "—— 确认不是填错音区/八度点",
                        charIndex = i,
                        fatal = false,
                    )
                }
            }
            prevPitch = i to pitch
        }

        for ((i, kf) in keyframes.withIndex()) {
            if (kf.frame > totalFrames) {
                issues += ChartIssue(
                    code = "KF_OUT_OF_RANGE",
                    message = "第 ${i + 1} 个变调关键帧在 ${ms(kf.frame)}，已经超出曲长（${ms(totalFrames)}）",
                    fatal = true,
                )
            }
            if (i > 0 && keyframes[i - 1].frame == kf.frame) {
                issues += ChartIssue(
                    code = "KF_DUPLICATE",
                    message = "第 ${i + 1} 个变调关键帧和上一个在同一位置（${ms(kf.frame)}）—— 前一个会被忽略",
                    fatal = false,
                )
            }
        }

        for ((i, c) in chars.withIndex()) {
            if (c.isPlaced && c.startFrame > totalFrames) {
                issues += ChartIssue(
                    code = "OUT_OF_RANGE",
                    message = "第 ${i + 1} 个字的起点（${ms(c.startFrame)}）超出曲长（${ms(totalFrames)}）",
                    charIndex = i,
                    fatal = true,
                )
            }
        }

        return issues.sortedWith(compareByDescending<ChartIssue> { it.fatal }.thenBy { it.charIndex ?: Int.MAX_VALUE })
    }

    fun summary(issues: List<ChartIssue>): String {
        if (issues.isEmpty()) return "谱面检查通过：没有发现问题 ✓"
        val fatal = issues.count { it.fatal }
        val soft = issues.size - fatal
        return buildString {
            append("谱面检查：")
            if (fatal > 0) append("$fatal 个必须先改")
            if (fatal > 0 && soft > 0) append("，")
            if (soft > 0) append("$soft 个建议确认")
            append("（明细见检查面板，Esc 关闭）")
        }
    }
}
