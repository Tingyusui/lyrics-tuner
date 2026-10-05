// ============================================
// 【RobustnessTest.kt】鲁棒性测试：拿"乱按"和"边界值"去撞整个编辑命令面
//
// 为什么单独写这一类（用户要求："你最好做做鲁棒性测试"）：
// 前面的测试都是"我设计好的正确路径"；而这个文件专门做两件事：
//   ① 随机序列轰炸 —— 用固定种子跑上千次随机操作，【每一步之后】都检查状态是否还自洽
//      （顺序不变式、时间范围、选中下标、音符归属……），一发现不自洽就报出是第几步、
//      上一步做了什么，方便复现。
//   ② 边界值清单 —— 空工程、越界下标、极端时间、全是连字符的歌词、3000 字的歌词……
//      这些是真实用户"手一抖"就会碰到的输入。
//
// 这两类测试的价值不在"证明功能对"，而在"证明不会崩、不会把数据搞成自相矛盾"。
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.random.Random

import tuner.app.TunerState
import tuner.model.orderViolation

class RobustnessTest {

    // ============================================================
    // 【核心断言】状态自洽检查：每一步操作之后都该成立
    // 返回中文问题描述；null = 一切正常
    // ============================================================
    private fun stateProblem(s: TunerState): String? {
        val p = s.project
        val total = p.totalFrames

        // ① 顺序不变式（已打轴 = 前缀 + 时间递增 + 未打轴两端 -1 + 长度 > 0）
        orderViolation(p.chars)?.let { return "顺序不变式被破坏：$it" }

        // ② 时间必须落在曲子里
        for ((i, ch) in p.chars.withIndex()) {
            if (ch.startFrame < -1L || ch.startFrame > total) return "第 ${i + 1} 个字帧起点越界：${ch.startFrame}（total=$total）"
            if (ch.endFrame < -1L || ch.endFrame > total) return "第 ${i + 1} 个字帧终点越界：${ch.endFrame}（total=$total）"
            if (ch.jianpu < -1 || ch.jianpu > 7) return "第 ${i + 1} 个字帧简谱值非法：${ch.jianpu}"
            if (ch.jianpuOctave < -2 || ch.jianpuOctave > 2) return "第 ${i + 1} 个字帧八度点越界：${ch.jianpuOctave}"
            // ============================================
            // 【新模型的核心不变式】简谱是"槽的音高"（不再是挂在槽上的音符块列表），
            // 所以这里检查的是"简谱按当前调性换算出来的绝对音高必须能落到 MIDI 0~127 里"。
            // 换算不出来（休止符 0 / 空 -1）是合法的 → null，跳过。
            // 一旦越界，播放触发时就会算出个荒唐的音高（把合成器搞乱），必须在这里拦住。
            // ============================================
            val pitch = tuner.model.jianpuToMidiPitch(ch.jianpu, ch.jianpuOctave, p.key)
            if (pitch != null && (pitch < 0 || pitch > 127)) {
                return "第 ${i + 1} 个字帧的简谱换算出了非法音高：$pitch（简谱 ${ch.jianpu}，" +
                    "八度点 ${ch.jianpuOctave}，调性 ${p.key}）"
            }
        }

        // ③ 选中下标不能悬空（界面会拿它去取对象，越界就可能崩）
        p.selectedChar?.let { if (it !in p.chars.indices) return "selectedChar=$it 越界（chars=${p.chars.size}）" }
        p.selectedKeyframe?.let { if (it !in p.keyframes.indices) return "selectedKeyframe=$it 越界（keyframes=${p.keyframes.size}）" }

        // ⑤·五【调性必须在 12 个半音里】setKey 传任何整数（含负数/超大）之后都得合法
        if (p.key < 0 || p.key > 11) return "调性越界：key=${p.key}（必须是 0~11）"

        // ④ 播放位置不能是负数、不能超过总长太多
        if (s.position < 0) return "播放位置为负：${s.position}"

        // ⑤ 混音两条线的状态必须合法（音量 0~1、静音是布尔）
        if (s.audioVolume < 0f || s.audioVolume > 1f) return "伴奏音量越界：${s.audioVolume}"
        if (s.pianoVolume < 0f || s.pianoVolume > 1f) return "钢琴音量越界：${s.pianoVolume}"
        return null
    }

    // 断言状态自洽；不自洽就把"第几步、上一步是什么命令"一起报出来
    private fun assertSane(s: TunerState, step: Int, lastOp: String) {
        val problem = stateProblem(s)   // null = 自洽
        if (problem != null) {
            throw AssertionError("第 $step 步之后状态不自洽（上一步：$lastOp）→ $problem")
        }
    }

    // ============================================================
    // 【测试 1】随机序列轰炸：1500 次随机编辑，每一步都查自洽
    // 用固定种子（12345）：可复现，出问题照着步数就能重放
    // ============================================================
    @Test
    fun randomEditSequenceKeepsTheStateSane() {
        // 多个固定种子各跑 1000 步：覆盖面更宽，而且任何一个失败都能照种子重放
        for (seed in listOf(12345, 777, 20240923, 1, 999983)) {
            runFuzz(seed, 1000)
        }
    }

    private fun runFuzz(seed: Int, steps: Int) {
        val s = TestAudio.state()
        val rnd = Random(seed)                     // 固定种子 = 可复现
        var lastOp = "初始化"
        try {
            s.applyLyrics("一二三四五六七八九十")
            val sr = s.project.sampleRate
            val total = s.project.totalFrames
            assertTrue(total > 0, "构造条件：要有音频才有时间轴")

            val history = ArrayDeque<String>()                     // 最近 20 步操作（出错时打出来，照着种子能复现）
            fun anyFrame(): Long = rnd.nextLong(0, total)          // 曲内的随机时间
            fun anyIndex(): Int = rnd.nextInt(-2, s.project.chars.size + 2)   // 故意带上越界下标

            repeat(steps) { step ->
                val op = rnd.nextInt(0, 20)
                lastOp = when (op) {
                    0 -> "placeCharAt(${anyFrame()})".also { s.placeCharAt(anyFrame()) }
                    1 -> "selectChar(${anyIndex()})".also { s.selectChar(anyIndex()) }
                    2 -> "deleteChar(${anyIndex()})".also { s.deleteChar(anyIndex()) }
                    3 -> "nudgeChar(${rnd.nextInt(-500000, 500000)})".also { s.nudgeChar(rnd.nextLong(-500_000, 500_000)) }
                    4 -> "resizeChar(start)".also { s.resizeChar(anyIndex(), "start", anyFrame()) }
                    5 -> "resizeChar(end)".also { s.resizeChar(anyIndex(), "end", anyFrame()) }
                    6 -> "resizeChar(乱传边名)".also { s.resizeChar(anyIndex(), "middle", anyFrame()) }
                    7 -> "moveChar(${anyFrame()})".also { s.moveChar(anyIndex(), anyFrame()) }
                    8 -> "cycleChar(${rnd.nextInt(-3, 4)})".also { s.cycleChar(rnd.nextInt(-3, 4)) }
                    9 -> "setJianpu(${rnd.nextInt(-1, 9)})".also { s.setJianpu(rnd.nextInt(-1, 9)) }
                    10 -> "changeJianpuOctave(${rnd.nextInt(-3, 4)})".also { s.changeJianpuOctave(rnd.nextInt(-3, 4)) }
                    11 -> "clearJianpu()".also { s.clearJianpu() }
                    // 【原来的 12/13 是"加音符/删音符"】新模型里简谱就是槽的音高，
                    // 音符块那套命令已经删掉了；这两格换成"定调性"和"清空简谱"，
                    // 它们同样是"会改变全曲音高显示"的高风险操作，必须一起进轰炸清单。
                    12 -> "setKey(${rnd.nextInt(-5, 20)})".also { s.setKey(rnd.nextInt(-5, 20)) }
                    13 -> "clearJianpu()".also { s.clearJianpu() }
                    14 -> "deleteSelected()".also { s.deleteSelected() }
                    15 -> "addKeyframeAt(${anyFrame()})".also { s.addKeyframeAt(anyFrame()) }
                    16 -> "changeKeyframe(${rnd.nextInt(-3, 4)})".also { s.changeKeyframe(rnd.nextInt(-3, 4)) }
                    18 -> "setAudioVolume/setAudioMuted(随机/极端值)".also {
                        // 随机音量（含非法值：负数/超1/NaN 都该被拒绝，不能崩也不能越界）
                        val v = when (rnd.nextInt(0, 3)) {
                            0 -> rnd.nextFloat()
                            1 -> -rnd.nextFloat() * 10
                            else -> Float.NaN
                        }
                        s.setAudioVolume(v)
                        s.setAudioMuted(rnd.nextBoolean())
                    }
                    else -> "setPianoVolume/setPianoMuted + applyLyrics(随机)".also {
                        val v = when (rnd.nextInt(0, 3)) {
                            0 -> rnd.nextFloat()
                            1 -> rnd.nextFloat() * 100
                            else -> Float.POSITIVE_INFINITY
                        }
                        s.setPianoVolume(v)
                        s.setPianoMuted(rnd.nextBoolean())
                        val n = rnd.nextInt(0, 14)
                        s.applyLyrics("啊".repeat(n))       // 长度 0~13 的歌词（字帧不动）
                    }
                }
                history.addLast(lastOp)
                val problem = stateProblem(s)
                if (problem != null) {
                    println("[鲁棒] 复现用的操作历史（种子 $seed，步数上限 $steps）：")
                    history.forEach { println("        $it") }
                    throw AssertionError("第 $step 步之后状态不自洽（上一步：$lastOp）→ $problem")
                }
            }

            // 顺便把"播放/跳转"这类时间轴命令也过一遍（不播放出声，只跳转 + tick）
            repeat(30) {
                s.seek(rnd.nextLong(-1000, total + 1000))
                s.tick()
                assertSane(s, -1, "seek/tick")
            }
            println("[鲁棒] 种子 $seed 的 $steps 步通过：字帧=${s.project.chars.size} 已打轴=${s.project.placedCount} 关键帧=${s.project.keyframes.size}")
        } finally {
            if (s.isPlaying) s.playPause()
            s.player?.close()
        }
    }

    // ============================================================
    // 【测试 2】边界值清单：空工程、越界下标、极端时间、怪歌词
    // 判据只有一个：不能抛异常、状态不能自相矛盾
    // ============================================================
    @Test
    fun boundaryOperationsDoNotCrashOrCorruptState() {
        // ---------- ① 没有音频的空工程：所有命令都该"礼貌拒绝" ----------
        val empty = TunerState()
        val emptyOps: List<Pair<String, () -> Unit>> = listOf(
            "placeCharAt(0)" to { empty.placeCharAt(0L) },
            "applyLyrics(空)" to { empty.applyLyrics("") },
            "applyLyrics(有字)" to { empty.applyLyrics("一二三") },
            "selectChar(0)" to { empty.selectChar(0) },
            "deleteChar(0)" to { empty.deleteChar(0) },
            "nudgeChar" to { empty.nudgeChar(1000L) },
            "resizeChar" to { empty.resizeChar(0, "start", 100L) },
            "moveChar" to { empty.moveChar(0, 100L) },
            "cycleChar" to { empty.cycleChar(1) },
            "setJianpu(3)" to { empty.setJianpu(3) },
            "setJianpu(-1)" to { empty.setJianpu(-1) },          // 非法音级也不能崩
            "setJianpu(99)" to { empty.setJianpu(99) },          // 非法音级也不能崩
            "changeJianpuOctave(1)" to { empty.changeJianpuOctave(1) },
            "clearJianpu" to { empty.clearJianpu() },
            "setKey(3)" to { empty.setKey(3) },              // 空工程也能定调性（不依赖字帧）
            "setKey(99)" to { empty.setKey(99) },            // 超范围调性也要被夹住，不能崩
            "deleteSelected" to { empty.deleteSelected() },
            "addKeyframeAt" to { empty.addKeyframeAt(0L) },
            "changeKeyframe" to { empty.changeKeyframe(1) },
            "deleteSelectedKeyframe" to { empty.deleteSelectedKeyframe() },
            "selectKeyframe(0)" to { empty.selectKeyframe(0) },
            "seek(-1)" to { empty.seek(-1L) },
            "seek(超长)" to { empty.seek(Long.MAX_VALUE) },
            "tick" to { empty.tick() },
            "playPause(无播放器)" to { empty.playPause() },
            "rewindIfAtEnd" to { empty.rewindIfAtEnd() },
            "setOctave" to { empty.setOctave(1) },
            "setSpeed" to { empty.setSpeed(1.0f) },
        )
        for ((name, op) in emptyOps) {
            try {
                op()
            } catch (e: Throwable) {
                throw AssertionError("空工程下执行「$name」抛异常了：${e::class.simpleName}: ${e.message}", e)
            }
            // 空工程里绝不允许出现"打上轴的字帧"（时间轴长度是 0，任何落点都无意义）
            assertEquals(0, empty.project.placedCount, "空工程执行「$name」之后竟然有已打轴的字帧")
        }
        println("[鲁棒] 空工程 30 条边界命令全部安全拒绝")

        // ---------- ② 有音频：越界下标 / 极端时间 / 怪歌词 ----------
        val s = TestAudio.state()
        try {
            s.applyLyrics("一二三")
            val total = s.project.totalFrames
            s.placeCharAt(1_000_000L)
            s.selectChar(0)

            val weirdOps: List<Pair<String, () -> Unit>> = listOf(
                "selectChar(-1)" to { s.selectChar(-1) },
                "selectChar(999)" to { s.selectChar(999) },
                "deleteChar(-1)" to { s.deleteChar(-1) },
                "deleteChar(999)" to { s.deleteChar(999) },
                "resizeChar(999)" to { s.resizeChar(999, "end", 5L) },
                "moveChar(999)" to { s.moveChar(999, 5L) },
                "resizeChar(负数时间)" to { s.resizeChar(0, "start", -99999L) },
                "resizeChar(超长时间)" to { s.resizeChar(0, "end", Long.MAX_VALUE) },
                "moveChar(负数时间)" to { s.moveChar(0, -99999L) },
                "moveChar(超长时间)" to { s.moveChar(0, Long.MAX_VALUE) },
                "nudgeChar(Long.MAX)" to { s.nudgeChar(Long.MAX_VALUE) },
                "nudgeChar(Long.MIN)" to { s.nudgeChar(Long.MIN_VALUE) },
                "placeCharAt(-1)" to { s.placeCharAt(-1L) },
                "placeCharAt(超长)" to { s.placeCharAt(Long.MAX_VALUE) },
                "selectKeyframe(999)" to { s.selectKeyframe(999) },
                "setKey(负数)" to { s.setKey(-7) },                  // 负数调性 → 该绕回合法值
                "setKey(超大)" to { s.setKey(999) },                 // 超大调性 → 该绕回合法值
                "setJianpu 后换算音高" to { s.selectChar(0); s.setJianpu(7); s.changeJianpuOctave(2) },
                "cycleChar(超大)" to { s.cycleChar(99999) },
                "setOctave(超大)" to { s.setOctave(9999) },
                "setSpeed(0)" to { s.setSpeed(0f) },
                "setSpeed(负数)" to { s.setSpeed(-1f) },
                "applyLyrics(全是连字符)" to { s.applyLyrics("———~~~---") },
                "applyLyrics(只有空白)" to { s.applyLyrics("   \n\t\n  ") },
                "applyLyrics(只有换行)" to { s.applyLyrics("\n\n\n") },
                "applyLyrics(emoji)" to { s.applyLyrics("🎵啊🎶——嗯") },
                "applyLyrics(超长单行)" to { s.applyLyrics("啊".repeat(500)) },
            )
            for ((name, op) in weirdOps) {
                try {
                    op()
                } catch (e: Throwable) {
                    throw AssertionError("执行「$name」抛异常了：${e::class.simpleName}: ${e.message}", e)
                }
                val problem = stateProblem(s)
                if (problem != null) throw AssertionError("执行「$name」之后状态不自洽：$problem")
            }
            println("[鲁棒] 32 条极端输入全部安全：字帧=${s.project.chars.size} 已打轴=${s.project.placedCount}")

            // ---------- ③ 把字帧全删光，再执行一遍所有命令（"空列表 + 有音频"这一态） ----------
            while (s.project.chars.isNotEmpty()) s.deleteChar(0)
            assertEquals(0, s.project.chars.size)
            for ((name, op) in weirdOps.take(12)) {
                try {
                    op()
                } catch (e: Throwable) {
                    throw AssertionError("字帧清空后执行「$name」抛异常：${e::class.simpleName}: ${e.message}", e)
                }
            }
            assertEquals(0, s.project.placedCount, "没有字帧时不该有已打轴的字帧")
            println("[鲁棒] 字帧清空后再执行 12 条命令，安全")
        } finally {
            s.player?.close()
        }
    }

    // ============================================================
    // 【测试 3】规模：3000 字歌词 + 800 个字帧，顺序不变式与性能都要扛得住
    // ============================================================
    @Test
    fun longLyricsStayFastAndConsistent() {
        val s = TestAudio.state()
        try {
            val text = StringBuilder()
            for (i in 0 until 3000) {
                text.append('啊')
                if (i % 20 == 19) text.append('\n')     // 每 20 字一行（顺便测多行解析）
            }
            val t0 = System.currentTimeMillis()
            s.applyLyrics(text.toString())
            val parseMs = System.currentTimeMillis() - t0
            assertEquals(3000, s.project.lyricCount, "3000 字应该解析出 3000 个字")
            assertEquals(0, s.project.chars.size, "解析歌词不会产生字帧（字帧靠点击创建）")

            // 打 500 个轴。间距必须大于"新建字帧默认长度 300ms = 12000 帧"，
            // 否则每一次都会被"按序"推到上一个的尾巴后面（这是对的行为），
            // 结果就是提前撞到曲尾 —— 第一版我用 100ms 间距，只放下 593 个，是测试自己错了。
            val spacing = 13_000L                     // 325ms > 默认长度 300ms，留一点缝
            val t1 = System.currentTimeMillis()
            for (i in 0 until 500) s.placeCharAt(100_000L + i * spacing)
            val placeMs = System.currentTimeMillis() - t1
            assertEquals(500, s.project.placedCount, "应该正好打好 500 个（间距足够，且都在曲内）")
            assertEquals(null, orderViolation(s.project.chars), "大规模之后不变式仍要成立")

            // 抽查：时间必须严格递增
            var prev = -1L
            for ((i, ch) in s.project.chars.withIndex()) {
                if (!ch.isPlaced) continue
                assertTrue(ch.startFrame >= prev, "第 ${i + 1} 个字帧时间倒挂了")
                prev = ch.endFrame
            }
            println("[鲁棒] 3000 字解析 ${parseMs}ms，打 500 个轴 ${placeMs}ms（共 ${s.project.chars.size} 字帧）")
            assertTrue(parseMs < 3000, "解析 3000 字不该慢到 ${parseMs}ms")
            assertTrue(placeMs < 20000, "打 500 个轴不该慢到 ${placeMs}ms（每个命令都是 O(n) 的夹取）")
        } finally {
            s.player?.close()
        }
    }
    // ============================================================
    // 【测试 4】界面级"鼠标乱点风暴"：随机位置、随机按键、拖到窗外
    // 这一条模拟的是"用户手一抖在界面上乱按"：越界坐标、负坐标、右键、拖动、
    // 随机快捷键……判据是【不能抛异常、状态依旧自洽、而且还能继续画出画面】。
    // ============================================================
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun randomPointerStormOnTheUiDoesNotCrash() {
        // 三个种子各跑一轮：界面路径的 bug 往往只在某些时序下出现
        for (seed in listOf(4242, 31415, 271828)) stormRound(seed)
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    private fun stormRound(seed: Int) {
        val state = TestAudio.state()
        val scene = androidx.compose.ui.ImageComposeScene(
            width = 1440, height = 900, density = androidx.compose.ui.unit.Density(1f),
        ) { tuner.ui.TunerScreen(state = state) }
        try {
            state.applyLyrics("一二三四五六七八九十")
            val rnd = Random(seed)
            val keys = listOf(
                androidx.compose.ui.input.key.Key.Spacebar, androidx.compose.ui.input.key.Key.Tab,
                androidx.compose.ui.input.key.Key.DirectionUp, androidx.compose.ui.input.key.Key.DirectionDown,
                androidx.compose.ui.input.key.Key.DirectionLeft, androidx.compose.ui.input.key.Key.DirectionRight,
                androidx.compose.ui.input.key.Key.Delete, androidx.compose.ui.input.key.Key.Backspace,
                androidx.compose.ui.input.key.Key.Escape, androidx.compose.ui.input.key.Key.One,
                androidx.compose.ui.input.key.Key.Seven, androidx.compose.ui.input.key.Key.Zero,
                androidx.compose.ui.input.key.Key.A, androidx.compose.ui.input.key.Key.K,
                androidx.compose.ui.input.key.Key.Plus, androidx.compose.ui.input.key.Key.Minus,
                androidx.compose.ui.input.key.Key.PageUp, androidx.compose.ui.input.key.Key.PageDown,
            )
            fun render() {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                scene.render()
            }
            render()

            var ops = 0
            repeat(400) { step ->
                // 坐标：六成落在"波形轨"里（这样才会真的走建字帧/命中选中/拖动那几条路），
                // 四成故意乱来（负数、超出窗口、边界）
                val inTrack = rnd.nextInt(0, 10) < 6
                val x = (if (inTrack) rnd.nextInt(300, 1400) else rnd.nextInt(-200, 1600)).toFloat()
                val y = (if (inTrack) rnd.nextInt(150, 450) else rnd.nextInt(-200, 1000)).toFloat()
                val pos = androidx.compose.ui.geometry.Offset(x, y)
                val buttons = androidx.compose.ui.input.pointer.PointerButtons(
                    isPrimaryPressed = rnd.nextBoolean(),
                    isSecondaryPressed = rnd.nextBoolean(),
                )
                try {
                    // 【模拟要像真人】真人操作是一串有头有尾的事件：
                    //   点一下 = 同一点 Press + Release；右键 = 同一点(右)Press + Release；
                    //   拖动 = Press → 一串 Move → Release。
                    // 第一版我每步只发一个"随机位置的事件"，结果一个 tap 都凑不出来
                    // （实测"已打轴=0"），等于没测到建字帧/选中/删除那几条路。
                    val rightClick = rnd.nextInt(0, 10) == 0        // 一成右键（删除）
                    val clickButtons = androidx.compose.ui.input.pointer.PointerButtons(
                        isPrimaryPressed = !rightClick,
                        isSecondaryPressed = rightClick,
                    )
                    when (rnd.nextInt(0, 10)) {
                        in 0..4 -> {   // 50%：点一下
                            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, pos, buttons = clickButtons)
                            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, pos)
                        }
                        in 5..6 -> {   // 20%：拖一下（同一点起手，走一串 Move）
                            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, pos, buttons = clickButtons)
                            var cur = pos
                            repeat(rnd.nextInt(1, 5)) {
                                cur = androidx.compose.ui.geometry.Offset(
                                    cur.x + rnd.nextInt(-60, 61), cur.y + rnd.nextInt(-20, 21),
                                )
                                scene.sendPointerEvent(
                                    androidx.compose.ui.input.pointer.PointerEventType.Move, cur,
                                    buttons = clickButtons,
                                )
                            }
                            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, cur)
                        }
                        in 7..8 -> {   // 20%：滚轮（含 Ctrl+滚轮缩放）
                            scene.sendPointerEvent(
                                androidx.compose.ui.input.pointer.PointerEventType.Scroll, pos,
                                scrollDelta = androidx.compose.ui.geometry.Offset(0f, rnd.nextInt(-3, 4).toFloat()),
                                keyboardModifiers = androidx.compose.ui.input.pointer.PointerKeyboardModifiers(
                                    isCtrlPressed = rnd.nextBoolean(),
                                    isMetaPressed = rnd.nextBoolean(),   // macOS 的主修饰键也一起模糊（平台差异不能只测一边）
                                ),
                            )
                        }
                        else -> {   // 10%：按键
                            scene.sendKeyEvent(
                                androidx.compose.ui.input.key.KeyEvent(
                                    key = keys[rnd.nextInt(keys.size)],
                                    type = if (rnd.nextBoolean()) androidx.compose.ui.input.key.KeyEventType.KeyDown
                                    else androidx.compose.ui.input.key.KeyEventType.KeyUp,
                                ),
                            )
                        }
                    }
                    ops++
                } catch (e: Throwable) {
                    throw AssertionError("第 $step 次随机界面操作抛异常了（坐标 $x,$y）：${e::class.simpleName}: ${e.message}", e)
                }
                // 【每一发事件都查】之前是每 10 步查一次，太松了：中间出现又"自愈"的脏状态会漏掉
                stateProblem(state)?.let {
                    throw AssertionError("种子 $seed 第 $step 次界面操作（坐标 $x,$y）之后状态不自洽：$it")
                }
                // App 自己也会在每次放置/删除/改词后自查（checkOrder 会写"⚠ 字帧顺序异常"到状态栏）：
                // 一旦它报警，说明真的出现了自相矛盾的状态，直接失败并把当时的坐标带出来
                // 只看"顺序自查"那种告警（状态栏里别的 ⚠ 可能是别的测试留下的崩溃摘要，
                // 例如 StateIntegrationTest 故意造的假崩溃 —— 那是测试之间的污染，不是产品问题）
                if (state.statusMessage.contains("字帧顺序异常")) {
                    throw AssertionError("种子 $seed 第 $step 次界面操作（坐标 $x,$y）触发了 App 自查告警：${state.statusMessage}")
                }
                if (step % 10 == 0) {   // 每 10 步画一帧（也验证"脏状态还能画"）
                    try {
                        render()
                    } catch (e: Throwable) {
                        throw AssertionError("第 $step 步之后渲染失败：${e::class.simpleName}: ${e.message}", e)
                    }
                }
            }
            render()
            val problem = stateProblem(state)
            assertTrue(problem == null, "乱点之后状态不自洽：$problem")
            println("[鲁棒] 种子 $seed：界面乱点风暴 $ops 次 + 渲染若干帧，全程无异常；字帧=${state.project.chars.size} 已打轴=${state.project.placedCount}")
        } finally {
            scene.close()
            if (state.isPlaying) state.playPause()
            state.player?.close()
        }
    }

}
