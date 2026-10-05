// TunerState 集成测试（openAudioFillsState / editingPipelineWorks …）：整条走界面背后那条
// 链路（用的就是 UI 真正调的那些方法），把界面行为变成可断言的数字（比看截图可靠）。
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import tuner.app.TunerState

import tuner.model.orderViolation
class StateIntegrationTest {

    private val audioPath = Constants.DEFAULT_AUDIO.absolutePath

    // 等条件成立（异步载入必须等；超时直接失败、不许假通过 —— 超时会把线程栈一起打出来）。
    // 120 秒是实测值：整套串行跑时多个测试都要解码同一个 180 秒 FLAC，30 秒在忙机器上会偶发超时。
    private fun waitUntil(timeoutMs: Long = 120000, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(20)
        }
        // 超时别只说"超时"：把线程栈打出来才能分清卡在解码 / 声卡输出线 / 主线程调度
        val dump = Thread.getAllStackTraces().entries
            .filter { (t, st) -> t.name.contains("audio", true) || t.name.contains("AWT", true) ||
                t.name.contains("main", true) || st.any { it.className.startsWith("tuner.") } }
            .joinToString("\n") { (t, st) ->
                "  【${t.name}】state=${t.state}\n" + st.take(12).joinToString("\n") { "      $it" }
            }
        throw AssertionError("等待超时：$what\n线程栈：\n$dump")
    }

    // ★ openAudio 的回填块是分好几行依次赋值的：只等 `audio != null` 会在赋值只做了一半
    // 时就往下断言（实测踩到 player 还是 null、totalFrames 还是 0）→ 必须等状态栏进终态文案。
    private fun loadAudioState(): TunerState {
        val state = TunerState()
        state.openAudio(audioPath)
        waitUntil(what = "音频载入完成（状态栏进入终态）") {
            val msg = state.statusMessage
            (msg.startsWith("已载入") || msg.startsWith("载入失败")) && state.player != null
        }
        if (state.statusMessage.startsWith("载入失败")) {
            throw AssertionError("音频载入失败：${state.statusMessage}")
        }
        return state
    }

    // 载入音频 → 状态全部就位（界面启动时自动做的就是这一步）
    @Test
    fun openAudioFillsState() {
        // 初始是空态
        val fresh = TunerState()
        assertEquals(null, fresh.audio, "初始不应有音频")
        assertEquals("请打开音频文件（FLAC/WAV）", fresh.statusMessage, "初始提示语")

        val state = loadAudioState()

        val audio = assertNotNull(state.audio, "audio 不应为空")
        assertEquals(40000, audio.format.sampleRate.toInt(), "采样率 40000")
        assertEquals(2, audio.format.channels, "双声道")

        assertNotNull(state.peaks, "peaks 不应为空")
        assertTrue(state.peaks!!.levels.isNotEmpty(), "金字塔不该是空的")

        assertEquals(40000, state.project.sampleRate, "工程采样率应同步")
        assertEquals(audio.frames, state.project.totalFrames, "工程总帧数应同步")
        assertEquals(audio.frames, state.timeline.totalFrames, "视窗总帧数应同步")

        val player = assertNotNull(state.player, "player 不应为空")
        assertFalse(state.isPlaying, "刚载入不应是播放中")
        assertEquals(0L, state.position, "刚载入播放位置为 0")

        assertTrue(state.statusMessage.startsWith("已载入"), "状态栏：${state.statusMessage}")
        assertTrue(state.statusMessage.contains("40000 Hz"), "状态栏应含采样率：${state.statusMessage}")

        println("[状态] ${state.statusMessage}")
        println("[状态] silentMode=${player.silentMode} 总帧数=${audio.frames}")

        player.close()
    }

    // 播放线会动："空格播放 → 播放线往前走 → 再按冻住"的可断言版本
    @Test
    fun playheadAdvancesThenFreezes() {
        val state = loadAudioState()
        val player = assertNotNull(state.player, "player 不应为空")

        try {
            state.playPause()
            assertTrue(state.isPlaying, "按一次应进入播放中")
            assertTrue(player.playing, "底层播放器也应在播")

            // 驱动 UI 那条 tick（界面里 60fps 的循环就是反复调它）
            val start = System.currentTimeMillis()
            while (System.currentTimeMillis() - start < 800) {
                state.tick()
                Thread.sleep(16)          // 模拟 60fps
            }

            val posWhilePlaying = state.position

            // 800ms @ 40kHz ≈ 32000 帧：下界证明它动了，上界防"飞掉"
            val expect = 40000L * 8 / 10
            assertTrue(
                posWhilePlaying > expect / 3,
                "播放 800ms 后播放线应明显前进，实际 $posWhilePlaying 帧",
            )
            assertTrue(
                posWhilePlaying < expect * 2,
                "播放线不应飞掉，实际 $posWhilePlaying 帧",
            )

            state.playPause()
            assertFalse(state.isPlaying, "再按一次应暂停")
            assertFalse(player.playing, "底层播放器也应暂停")

            // 暂停后 tick 不许再改位置（老 bug：写线程会把位置拉回去）
            state.tick()
            val frozen = state.position
            val start2 = System.currentTimeMillis()
            while (System.currentTimeMillis() - start2 < 300) {
                state.tick()
                Thread.sleep(16)
            }
            assertEquals(frozen, state.position, "暂停后播放线不应移动")

            println("[播放线] 800ms 后 position=$posWhilePlaying 帧，暂停冻结=$frozen 帧")
        } finally {
            player.close()
        }
    }

    // 打轴编辑全链路：歌词 → 建字帧 → 填简谱 → 加变调关键帧 → 删除
    @Test
    fun editingPipelineWorks() {
        val state = loadAudioState()
        val player = assertNotNull(state.player, "player 不应为空")

        try {
            // ① 输入歌词只解析出"字"：字帧靠波形上点击创建，文字按下标实时贴上去
            state.applyLyrics("啊——\n你好")
            assertEquals(0, state.project.chars.size, "解析歌词不该产生字帧（用户：文字和字帧不绑定）")
            assertEquals(3, state.project.lyricCount, "应解析出 3 个字（啊/你/好）")
            assertEquals("啊", state.project.lyricTextAt(0), "第一个字")
            assertEquals(3, state.project.lyricSlotsAt(0), "啊—— 应有 3 个音符槽（本身 1 + 连字符 2）")

            // 在 1 秒处点一下 → 新建时间槽（吸附 10ms）
            val targetFrame = 40000L
            state.placeCharAt(targetFrame)
            val placed = state.project.chars[0]
            assertTrue(placed.isPlaced, "建完字帧后应为已打轴")
            assertEquals("啊", state.project.lyricTextAt(0), "这个槽上实时显示的字 = 歌词第 1 个字")
            assertEquals(targetFrame, placed.startFrame, "起始帧应吸附到 40000")
            assertEquals(targetFrame + 12000L, placed.endFrame, "默认长度应为 300ms")

            state.selectChar(0)
            assertEquals(0, state.project.selectedChar, "应选中第 0 个字帧")
            val before = placed.startFrame
            state.nudgeChar(400L)          // 右移 10ms
            assertEquals(before + 400L, placed.startFrame, "右移 10ms 应为 +400 帧")
            state.nudgeChar(-400L)         // 移回来
            assertEquals(before, placed.startFrame, "左移 10ms 应回到原位")

            // ④ 音高不是独立音符块，而是字帧上的简谱：填 6 → 按调性换算成绝对音高
            //    （钢琴窗显示、播放触发共用这一个换算函数）
            state.setJianpu(6)
            assertEquals(6, state.project.chars[0].jianpu, "简谱应写进这个槽")
            assertEquals(
                69, tuner.model.jianpuToMidiPitch(6, 0, state.project.key),
                "C 调下简谱 6 = A4 = MIDI 69（简谱 1=C4=60，6 是第 5 级 +9 个半音）",
            )

            // ⑤ addKeyframeAt 的语义是"新关键帧沿用当前变调值"（断言里写的 2 半音就是这个），
            //    所以第二个关键帧要再 changeKeyframe 一次才能到 -3
            state.addKeyframeAt(0L)
            state.changeKeyframe(2)
            assertEquals(1, state.project.keyframes.size, "应有 1 个关键帧")
            assertEquals(0L, state.project.keyframes[0].frame, "关键帧位置")
            assertEquals(2, state.project.keyframes[0].semitone, "应升 2 个半音")

            state.addKeyframeAt(100000L)
            assertEquals(2, state.project.keyframes.size, "应有 2 个关键帧")
            assertEquals(
                2, state.project.keyframes[1].semitone,
                "新关键帧应沿用当前值（2 半音）——这是设计行为，不是 bug",
            )
            state.changeKeyframe(-5)          // 2 + (-5) = -3
            assertEquals(-3, state.project.keyframes[1].semitone, "第二个关键帧应降到 -3")

            assertTrue(
                state.project.keyframes[0].frame <= state.project.keyframes[1].frame,
                "关键帧应保持按时间升序",
            )

            state.selectKeyframe(1)
            state.deleteSelectedKeyframe()
            assertEquals(1, state.project.keyframes.size, "删完应剩 1 个关键帧")

            state.placeCharAt(200_000L)
            state.placeCharAt(400_000L)
            val timesBeforeDelete = state.project.chars.map { it.startFrame }
            state.selectChar(0)
            state.deleteChar(0)
            assertEquals(2, state.project.chars.size, "3 个槽删掉 1 个 → 剩 2 个")
            assertEquals(
                timesBeforeDelete.drop(1), state.project.chars.map { it.startFrame },
                "剩下的两个时间必须原样保留（只是列表前移）",
            )

            println(
                "[编辑] 字帧=${state.project.chars.size} 关键帧=${state.project.keyframes.size} " +
                    "填了简谱的槽=${state.project.chars.count { it.jianpu != tuner.model.JIANPU_EMPTY }} " +
                    "调性=${tuner.model.keyName(state.project.key)}",
            )
        } finally {
            player.close()
        }
    }

    // 倍速与跳转：0.5x 影响播放速度、cycleChar 在字帧间跳、seek 定位
    @Test
    fun speedSeekAndCharCycling() {
        val state = loadAudioState()
        val player = assertNotNull(state.player, "player 不应为空")

        try {
            assertEquals(1.0f, state.speed, "默认倍速 1.0")

            // 切 0.5x：状态与底层播放器都要变
            state.setSpeed(0.5f)
            assertEquals(0.5f, state.speed, "状态倍速应变为 0.5")
            assertEquals(0.5f, player.speed, "播放器倍速应同步为 0.5")

            state.setSpeed(1.0f)
            assertEquals(1.0f, player.speed, "播放器倍速应同步回 1.0")

            state.applyLyrics("甲乙丙")
            state.placeCharAt(40000L)      // 甲 @ 1s
            state.placeCharAt(120000L)     // 乙 @ 3s
            state.selectChar(0)
            val first = state.project.chars[0].startFrame
            val second = state.project.chars[1].startFrame

            // cycleChar 会顺带 seek 到目标字帧（便于边听边打轴）
            state.cycleChar(1)
            val afterNext = state.position
            state.cycleChar(-1)
            val afterPrev = state.position

            // 跳转落点必须正好落在某个字帧起点上（可能被钳在首尾，所以两个候选都接受）
            assertTrue(
                afterNext == second || afterNext == first,
                "下一个字帧跳转落点异常：$afterNext（候选 $first/$second）",
            )
            assertTrue(
                afterPrev == first || afterPrev == second,
                "上一个字帧跳转落点异常：$afterPrev",
            )

            state.seek(40000L * 5)
            assertEquals(40000L * 5, state.position, "seek 后位置应精确到 5 秒")
            assertEquals(40000L * 5, player.positionFrames, "底层播放器位置应同步")

            state.tick()
            assertEquals(40000L * 5, state.position, "tick 后显示位置应一致")

            println("[操作] 跳转落点 next=$afterNext prev=$afterPrev；seek 后 position=${state.position}")
        } finally {
            player.close()
        }
    }

    // ★ 播放中点波形建字帧：这条路径同时踩"写锁 + flush + 播放器重定位"，最容易出竞态。
    // 语义改过：现在播放中改动字帧是【按设计直接暂停 + 立刻重渲钢琴轨】，所以断言是
    // "已按设计暂停，但播放器还活着、还能继续播"（不崩、播放器没被搞死照旧要守）。
    @Test
    fun placeCharWhilePlayingDoesNotThrow() {
        val state = loadAudioState()
        val player = assertNotNull(state.player, "player 不应为空")
        try {
            state.applyLyrics("播放中点波形测试")
            state.playPause()
            assertTrue(state.isPlaying, "应进入播放中")
            val start = System.currentTimeMillis()
            while (System.currentTimeMillis() - start < 400) { state.tick(); Thread.sleep(16) }

            repeat(5) { i ->
                state.placeCharAt(20000L + i * 40000L)
                state.tick()
                Thread.sleep(30)
            }

            assertEquals(5, state.project.chars.size, "点了 5 次应有 5 个字帧")
            assertEquals(5, state.project.chars.count { it.isPlaced }, "这 5 个都该是已打轴的")
            assertEquals(8, state.project.lyricCount, "歌词还是 8 个字")
            assertEquals(null, orderViolation(state.project.chars), "播放中乱点也不能破坏顺序")
            // ★ 播放中改动字帧 → 直接暂停（用户要求"就直接暂停，并开始渲染"）
            assertFalse(state.isPlaying, "改动字帧之后应该已经暂停（新规则）")
            assertFalse(player.playing, "播放器也应停住（别在后台继续写音频、白吃 CPU）")

            val posAtPause = state.position
            state.playPause()
            assertTrue(state.isPlaying, "暂停之后还能再播（播放器没坏）")
            val t2 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t2 < 300) { state.tick(); Thread.sleep(16) }
            assertTrue(state.position > posAtPause, "再播之后播放线应继续推进（${posAtPause} → ${state.position}）")
            state.playPause()

            println("[播放中改字帧] 建了 5 个字帧 → 已按设计暂停在 ${posAtPause}，再播能继续到 ${state.position}")
        } finally {
            if (state.isPlaying) state.playPause()   // 收尾：暂停（isPlaying 是 private set）
            player.close()
        }
    }

    // 崩溃兜底真能抓到未捕获异常：光"装上 handler"不算数，要证明它真会写文件 + 留摘要
    @Test
    fun crashGuardWritesReport() {
        // CrashGuard 把日志写在当前工作目录（user.dir/crash.log）—— 用相对路径，
        // 全平台通用（以前硬编码开发机路径）
        val logFile = java.io.File("crash.log")
        logFile.delete()                                   // 先删干净，避免看到旧内容

        tuner.app.CrashGuard.install()
        val handler = assertNotNull(
            Thread.getDefaultUncaughtExceptionHandler(),
            "install 之后应该有全局处理器",
        )
        // 直接调处理器（真造未捕获异常会杀掉测试线程）
        val boom = IllegalStateException("测试用的假崩溃")
        handler.uncaughtException(Thread.currentThread(), boom)

        assertTrue(logFile.exists(), "crash.log 应该被写出来")
        val text = logFile.readText()
        assertTrue(text.contains("测试用的假崩溃"), "报告里应含异常消息")
        assertTrue(text.contains("IllegalStateException"), "报告里应含异常类型")
        assertTrue(text.contains("线程："), "报告里应含线程信息")
        assertTrue(text.contains("Java："), "报告里应含环境信息")

        // 再崩一次旧报告必须还在（老 bug 的 writeText 会抹掉上次，排障线索丢一半）
        handler.uncaughtException(Thread.currentThread(), IllegalStateException("第二次崩溃"))
        val appended = logFile.readText()
        assertTrue(appended.contains("测试用的假崩溃"), "第二次崩溃后，第一次的报告必须还在（追加写，不覆盖）")
        assertTrue(appended.contains("第二次崩溃"), "第二次的报告也要写进去")
        val summary = tuner.app.CrashGuard.lastCrash
        assertNotNull(summary, "应留下给状态栏显示的摘要")
        assertTrue(summary!!.contains("IllegalStateException"), "摘要应含异常类型：$summary")

        println("[崩溃兜底] 报告 ${text.length} 字符（追加后 ${appended.length}），摘要 = $summary")
        logFile.delete()                                   // 测完清掉，别留垃圾
        // ★ 必须清掉假崩溃：lastCrash 是单例，同一个 JVM 串行跑时会污染后面测试的状态栏断言
        tuner.app.CrashGuard.clearReportedCrash()
    }

    // ★ 运行期间类文件被替换（实测：一边开 app 一边跑全量测试，jar 被重写）会抛
    // NoClassDefFoundError: tuner/*，看着像代码坏了，其实重启 app 即可 ——
    // 这条钉住它必须被翻译成人话（状态栏 + crash.log 都要有），免得有人删了让人对堆栈猜。
    @Test
    fun staleClassFailureIsExplainedInPlainChinese() {
        // tuner.* 的类找不到 → 给出"重启 app"的诊断
        val stale = NoClassDefFoundError("tuner/audio/VocalIsolator")
        val diag = assertNotNull(tuner.app.CrashGuard.diagnoseStaleClasses(stale), "tuner.* 的类找不到应被诊断出来")
        assertTrue(diag.contains("重启 app"), "诊断里要给出可操作的动作：$diag")

        val wrapped = IllegalStateException("外层", ClassNotFoundException("tuner.audio.VocalIsolator"))
        assertNotNull(tuner.app.CrashGuard.diagnoseStaleClasses(wrapped), "Caused by 链里也要能认出来")

        // 别的异常不许硬套这句话（原因不同，套了会把人带偏）
        assertEquals(
            null,
            tuner.app.CrashGuard.diagnoseStaleClasses(IllegalStateException("普通业务错误")),
            "无关异常不该被诊断成'类文件被替换'",
        )
        assertEquals(
            null,
            tuner.app.CrashGuard.diagnoseStaleClasses(NoClassDefFoundError("com/example/Other")),
            "非 tuner.* 的类找不到不归这句话管",
        )

        val logFile = java.io.File("crash.log")
        logFile.delete()
        tuner.app.CrashGuard.install()
        val handler = assertNotNull(Thread.getDefaultUncaughtExceptionHandler(), "install 之后应有处理器")
        handler.uncaughtException(Thread.currentThread(), NoClassDefFoundError("tuner/audio/VocalIsolator"))
        val text = logFile.readText()
        assertTrue(text.contains("【诊断】"), "报告里应有【诊断】段：\n${text.take(400)}")
        assertTrue(text.contains("重启 app"), "报告里应写出该怎么办")
        val summary = assertNotNull(tuner.app.CrashGuard.lastCrash, "状态栏摘要也要给")
        assertTrue(summary.contains("重启 app"), "状态栏摘要也要说人话：$summary")
        println("[崩溃兜底] 类文件被替换的诊断 = $diag / 摘要 = $summary")

        logFile.delete()
        tuner.app.CrashGuard.clearReportedCrash()
    }
    // 以下测试盯的是【顺序不变式】（用户原话：字帧任何时候都是按时序从前到后对应歌词的一段
    // 前缀，中间改了字帧或歌词，后缀全得改）—— 每个测试末尾都断言 orderViolation == null。

    // 造一个"音频已就位"的状态（共用 TestAudio 的同一份解码结果，不重复解码）
    private fun audioState() = TestAudio.state()

    // 不管在哪儿点时间轴都必须从前到后：点在空白处（哪怕更早）= 新建一个槽；已有字帧的时间
    // 一个都不动（旧实现会把它推到前一个后面 —— 用户报障"我在前面建不了字帧"）。
    @Test
    fun placingAlwaysKeepsTimeOrder() {
        val state = audioState()
        try {
            state.applyLyrics("一二三四")

            state.placeCharAt(4_000_000L)       // 先在 100 秒处建一个
            val first = state.project.chars[0]
            val firstStart = first.startFrame
            val firstEnd = first.endFrame
            assertEquals(4_000_000L, firstStart, "第一步应该落在 100 秒处")

            // ★ 往回点在 25 秒 —— 用户明确要求这里也能建（旧实现会把它推到 100.3 秒）
            state.placeCharAt(1_000_000L)
            assertEquals(2, state.project.chars.size, "往回点也应该新建出一个槽")
            val early = state.project.chars[0]
            val late = state.project.chars[1]
            println("[按序] 新槽 ${early.startFrame}~${early.endFrame}，旧槽 ${late.startFrame}~${late.endFrame}")
            assertEquals(1_000_000L, early.startFrame, "新槽就落在点的那个位置（25 秒）")
            assertEquals(firstStart, late.startFrame, "旧槽的时间不许变")
            assertEquals(firstEnd, late.endFrame, "旧槽的长度也不许变")
            assertTrue(early.endFrame <= late.startFrame, "两个槽不许重叠（前者终点 ≤ 后者起点）")
            assertEquals(null, orderViolation(state.project.chars), "放完之后必须满足不变式")

            // ★ 前一个槽的终点已顶到后一个起点（长度延伸到下一个字帧之前）→ 中间没有缝隙，
            // 再往中间点必须被命令层拒绝：绝不许为了塞进去而把时间序弄乱。
            assertTrue(early.endFrame == late.startFrame, "构造条件：前一个应已填满到后一个的起点")
            state.placeCharAt(2_000_000L)
            assertEquals(2, state.project.chars.size, "★ 缝隙被填满后，中间插不进去（拒绝而不是硬塞）")
            assertTrue(
                state.statusMessage.contains("放不下"),
                "状态栏要说明为什么建不了：${state.statusMessage}",
            )
            assertEquals(null, orderViolation(state.project.chars))

            state.placeCharAt(400_000L)
            assertEquals(3, state.project.chars.size)
            val starts = state.project.chars.map { it.startFrame }
            assertEquals(
                listOf(400_000L, 1_000_000L, 4_000_000L), starts,
                "往前插 → 必须插在时间序的最前面（列表按时间排好）",
            )
            assertEquals(null, orderViolation(state.project.chars))
            println("[按序] 三个字帧时间 = $starts，状态栏 = ${state.statusMessage}")
        } finally {
            state.player?.close()
        }
    }

    // 删掉中间一个已打轴的字帧 → 后面的整体前移、时间一个都不许变
    //（用户要求"你不能删除后面所有字帧，你得全部向前移位"）
    @Test
    fun deletingMiddleCharShiftsSuffixForwardWithoutLosingTuning() {
        val state = audioState()
        try {
            state.applyLyrics("一二三四五")
            repeat(4) { i -> state.placeCharAt(1_000_000L + i * 500_000L) }   // 前 4 个都打轴
            assertEquals(4, state.project.placedCount, "构造条件：前 4 个都应已打轴")
            val timesBefore = state.project.chars.take(4).map { it.startFrame }
            println("[删中间] 删之前：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" })

            state.deleteChar(1)                  // 删掉中间那个

            println("[删中间] 删之后：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" })
            println("[删中间] 状态栏 = ${state.statusMessage}")
            assertEquals(3, state.project.chars.size, "打了 4 个槽、删掉 1 个 → 还剩 3 个")
            assertEquals(3, state.project.placedCount, "★ 删一个只少一个：后面三个必须还在打轴状态（只是列表里前移）")
            // 时间和字是两条独立的线：时间槽原样留着，文字按歌词下标实时贴上去
            assertEquals(listOf("一", "二", "三"), state.project.chars.mapIndexed { i, _ -> state.project.lyricTextAt(i) })
            assertEquals(
                listOf(timesBefore[0], timesBefore[2], timesBefore[3]),
                state.project.chars.take(3).map { it.startFrame },
                "★ 后面字帧的时间必须原样保留（只是列表里前移一位）",
            )
            assertEquals(null, orderViolation(state.project.chars), "删完必须满足不变式")
        } finally {
            state.player?.close()
        }
    }

    // 删掉最后一个字帧 → 前面的一律不动（列表不用前移，时间更不许变）
    @Test
    fun deletingLastFrameKeepsTheRestUntouched() {
        val state = audioState()
        try {
            state.applyLyrics("一二三四五")
            repeat(4) { i -> state.placeCharAt(1_000_000L + i * 500_000L) }
            val times = state.project.chars.map { it.startFrame }

            state.deleteChar(3)

            assertEquals(3, state.project.chars.size, "删一个就少一个")
            assertEquals(3, state.project.placedCount, "剩下三个都还在打轴状态")
            assertEquals(times.take(3), state.project.chars.map { it.startFrame }, "前三个的时间必须原样保留")
            assertEquals(null, orderViolation(state.project.chars))
        } finally {
            state.player?.close()
        }
    }

    // ★ 改歌词完全不碰字帧（用户原话"字帧是字帧！文字和字帧不绑定"）：不管追加 / 改中间 /
    // 变短 / 清空，字帧的数量、时间、简谱都必须一个字节都不变，变的只是槽上显示的字。
    @Test
    fun editingLyricsNeverTouchesTheFrames() {
        val state = audioState()
        try {
            state.applyLyrics("一二三四五")
            repeat(3) { i -> state.placeCharAt(1_000_000L + i * 500_000L) }   // 打 3 个槽
            state.selectChar(0); state.setJianpu(5)                            // 给第 1 个槽填简谱
            val times = state.project.chars.map { it.startFrame }
            val jianpu = state.project.chars.map { it.jianpu }
            val frames = state.project.chars.size
            println("[改词] 打轴后：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" })

            state.applyLyrics("一二三四五六七")
            assertEquals(frames, state.project.chars.size, "改歌词不许增删字帧")
            assertEquals(times, state.project.chars.map { it.startFrame }, "时间必须一个都不变")
            assertEquals(7, state.project.lyricCount, "歌词变成 7 个字")
            println("[改词] 追加后：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" })

            state.applyLyrics("一X三四五六七")
            assertEquals(frames, state.project.chars.size, "改中间也不许动字帧")
            assertEquals(times, state.project.chars.map { it.startFrame }, "时间必须一个都不变")
            assertEquals("X", state.project.lyricTextAt(1), "第 2 个槽上应该实时显示新歌词的字 X")
            assertEquals(jianpu, state.project.chars.map { it.jianpu }, "简谱属于字帧，改歌词不该动它")
            assertEquals(null, orderViolation(state.project.chars))
            println("[改词] 改中间后：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" } + " 状态栏 = " + state.statusMessage)

            state.applyLyrics("一X")
            assertEquals(frames, state.project.chars.size, "歌词变短也不许删字帧（那是用户调出来的时间）")
            assertEquals(times, state.project.chars.map { it.startFrame }, "时间必须一个都不变")
            assertEquals("", state.project.lyricTextAt(2), "第 3 个槽没有对应的字了 → 取到空串")
            assertTrue(state.statusMessage.contains("没有对应的字"), "状态栏要提醒有槽没字：${state.statusMessage}")

            state.applyLyrics("")
            assertEquals(frames, state.project.chars.size, "清空歌词也不许删字帧")
            assertEquals("", state.project.lyricTextAt(0))
            assertEquals(null, orderViolation(state.project.chars))
        } finally {
            state.player?.close()
        }
    }

    // ★ 真实音频回归：铺稿必须铺到整首歌。实测这首歌 80% 阈值下的起音分两段
    // "22.3~100.6s(311 个) · 113.9~172.8s(257 个)"（中间 13 秒间奏）；老版"取最长且最早的一段"
    // 把后 257 个全丢了 —— 用户报障"起音是对了，但整首歌只覆盖了前半段"。
    @Test
    fun autoCaptureCoversSecondHalfOfRealSong() {
        val state = loadAudioState()
        try {
            waitUntil(what = "谱图算完") { state.spectrogram != null }
            state.applyLyrics("一二三四五六七八九十".repeat(20))   // 200 个字
            state.autoCaptureCharStarts()
            val sr = state.project.sampleRate
            val starts = state.project.chars.map { it.startFrame * 1.0 / sr }
            println("[整曲覆盖] ${state.statusMessage}")
            println(
                "[整曲覆盖] 字帧 ${starts.size} 个：首 ${"%.1f".format(starts.first())}s" +
                    " 末 ${"%.1f".format(starts.last())}s；100s 之后 ${starts.count { it > 100.0 }} 个"
            )
            assertTrue(starts.first() in 20.0..25.0, "第一句应在 22 秒附近（实际 ${starts.first()}s）")
            assertTrue(starts.count { it > 105.0 } > 0, "★ 间奏之后的后半段必须有字帧")
            assertTrue(starts.last() > 140.0, "★ 最后一个字帧要铺到歌曲后段（实际 ${starts.last()}s）")
        } finally {
            state.player?.close()
        }
    }

    // ←/→ 微调不许顶穿邻居（顶住了就停住并提示）
    @Test
    fun nudgeStopsAtNeighbour() {
        val state = audioState()
        try {
            state.applyLyrics("一二")
            state.placeCharAt(1_000_000L)                 // 第 1 个
            state.placeCharAt(2_000_000L)                 // 第 2 个
            val first = state.project.chars[0]
            val second = state.project.chars[1]

            state.selectChar(0)
            repeat(50) { state.nudgeChar(400_000L) }      // 使劲往右顶 50 次（每次 10 秒）

            println("[顶邻居] 第 1 个 ${first.startFrame}~${first.endFrame}，第 2 个起点 ${second.startFrame}，状态栏 = ${state.statusMessage}")
            assertTrue(
                first.endFrame <= second.startFrame,
                "微调把第 1 个顶进了第 2 个的区间（${first.endFrame} > ${second.startFrame}）",
            )
            assertEquals(null, orderViolation(state.project.chars), "顶住了也必须满足不变式")
            assertTrue(state.statusMessage.contains("顶到"), "顶住邻居时状态栏要给一句提示：${state.statusMessage}")
        } finally {
            state.player?.close()
        }
    }

}
