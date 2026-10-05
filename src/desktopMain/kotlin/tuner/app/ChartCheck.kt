// ============================================
// 【ChartCheck.kt】谱面可玩性检查（创新清单 2.2）
//
// 【用户痛点】打轴结果最终要变成游戏能吃的谱面。现在只有"导出→拿去游戏里试→被拒→回来猜"
//   这一条路，来回试错很耗人。这个模块把**可以离线查的硬毛病**一次列出来。
//
// 【★ 诚实声明：这些是我们定的"常见可玩性规则"，不是官方规则书】
//   游戏侧的完整规则不在本工程里（也不该猜）。所以：
//   · 规则全部集中在 `Rules` 里、每条都有 `code` 与"为什么算毛病"的说明；
//   · 检查结果只**提示**、绝不自动改用户的工程（打轴是人的判断）；
//   · 以后拿到官方规则，只需要在这里加/改规则与阈值，界面与测试都不用动。
//
// 【纯函数】只读输入、返回问题列表 —— 不碰状态、不碰文件，所以能穷举测试。
// ============================================
package tuner.app

import tuner.model.CharFrame
import tuner.model.PitchKeyframe

/** 一条检查结果 */
data class ChartIssue(
    val code: String,          // 机器可读的代号（界面/测试按它断言，不靠文案）
    val message: String,       // 给人看的一句话（含具体位置，便于直接去改）
    val charIndex: Int? = null,// 出问题的字帧下标（能定位就带上）
    val fatal: Boolean = false,// true = 多半会被游戏拒绝；false = 建议改
)

object ChartCheck {

    /** 阈值集中在这里（改规则只动这一处） */
    object Rules {
        const val MIN_DURATION_FRAMES = 1_200L     // 一个字至少 30ms（40kHz）：更短的按不出来
        const val MAX_LEAP_SEMITONES = 12          // 相邻字之间音高跨度上限（一个人声跳 12 度以上多半填错）
        const val MIN_JIANPU = 1                   // 简谱有效范围 1..7（0=休止符单独算）
        const val MAX_JIANPU = 7
    }

    /**
     * 检查整张谱面。`key` 用来把简谱换算成绝对音高（判断音程跨度）。
     * 返回的问题**按严重度排序**（fatal 在前），同级按位置先后 —— 用户从上往下改就行。
     */
    fun check(
        chars: List<CharFrame>,
        keyframes: List<PitchKeyframe>,
        totalFrames: Long,
        key: Int,
    ): List<ChartIssue> {
        val issues = ArrayList<ChartIssue>()
        val placed = chars.withIndex().filter { it.value.isPlaced }

        // ① 还没打轴的字（导出的谱面会缺字）
        val unplaced = chars.size - placed.size
        if (unplaced > 0) {
            issues += ChartIssue(
                code = "UNPLACED",
                message = "还有 $unplaced 个字没打轴（谱面会缺这些字）",
                fatal = false,
            )
        }

        // ② 时间必须严格递增：重叠/逆序会让游戏里"上一个字还没结束下一个就来了"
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

        // ③ 时长过短 —— 【★ 必须单独遍历所有已打轴字帧】
        // 原来这个检查写在"相邻配对"循环里（i 从 1 开始），于是**第一个字帧的时长永远不被检查** ✗
        // —— 这是测试 `catchesTooShortMissingJianpuAndUnplaced` 抓出来的真 bug（它把过短的字放在第 0 位）。
        for ((i, c) in placed) {
            val dur = c.endFrame - c.startFrame
            if (dur < Rules.MIN_DURATION_FRAMES) {
                issues += ChartIssue(
                    code = "TOO_SHORT",
                    message = "第 ${i + 1} 个字只有 ${dur * 1000 / 40_000} ms（少于 " +
                        "${Rules.MIN_DURATION_FRAMES * 1000 / 40_000} ms）—— 游戏里按不出来",
                    charIndex = i,
                    fatal = false,
                )
            }
        }

        // ④ 简谱缺失或越界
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

        // ⑤ 音程跨度：相邻已打轴且有音高的字，跨度超过上限多半是填错（不是不可能，但要人确认）
        var prevPitch: Pair<Int, Int>? = null
        for ((i, c) in chars.withIndex()) {
            if (!c.isPlaced || c.jianpu == -1) continue
            // 换算不出音高（休止符 0 / 没填 -1）就跳过这一步 —— 音程检查只对"真有音高"的字有意义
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

        // ⑥ 关键帧：超出曲长 / 位置重复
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

        // ⑦ 字帧超出曲长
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

    /** 一句话汇总（状态栏用）：没问题 / 几个致命几个建议 */
    fun summary(issues: List<ChartIssue>): String {
        if (issues.isEmpty()) return "谱面检查通过：没有发现问题 ✓"
        val fatal = issues.count { it.fatal }
        val soft = issues.size - fatal
        return buildString {
            append("谱面检查：")
            if (fatal > 0) append("$fatal 个必须先改")
            if (fatal > 0 && soft > 0) append("，")
            if (soft > 0) append("$soft 个建议确认")
            append("（详见列表）")
        }
    }

    private fun ms(frames: Long) = "%.2fs".format(frames / 40_000.0)
}
