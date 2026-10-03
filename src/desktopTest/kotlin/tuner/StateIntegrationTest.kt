// ============================================
// 【StateIntegrationTest.kt】TunerState 集成测试：把界面背后那条链路整条走一遍
// 为什么要有这层：单元测试证明"每块零件都对"，但用户看到的是"播放线会不会动、
// 点一下能不能建字帧"。这层测试用的就是 UI 真正调用的那些方法，等于把界面行为
// 变成可断言的数字 —— 比看截图可靠得多（截图还会被别的窗口挡住）。
// 跑法：./run.sh desktopTest
// ============================================
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import tuner.app.TunerState

// ============================================
// 【StateIntegrationTest】状态机级集成
// ============================================
import tuner.model.orderViolation
class StateIntegrationTest {

    private val audioPath = Constants.DEFAULT_AUDIO.absolutePath   // 相对查找，别写死机器路径

    // 等某个条件成立（异步载入要等；超时直接失败，不要假通过）
    // 【默认 120 秒】整套测试串行跑时，有好几个测试都要解码同一个 180 秒的 FLAC，
    // 机器一忙 30 秒就不够（实测：单跑绿、整套跑偶发超时）。给宽一点，别让环境抖动背锅。
    private fun waitUntil(timeoutMs: Long = 120000, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(20)
        }
        // 【超时了别只说"超时"】把当时所有线程的栈打出来：能一眼看出是卡在
        // 解码、卡在声卡输出线、还是卡在主线程调度（实测踩过：好几种卡法长得一样）
        val dump = Thread.getAllStackTraces().entries
            .filter { (t, st) -> t.name.contains("audio", true) || t.name.contains("AWT", true) ||
                t.name.contains("main", true) || st.any { it.className.startsWith("tuner.") } }
            .joinToString("\n") { (t, st) ->
                "  【${t.name}】state=${t.state}\n" + st.take(12).joinToString("\n") { "      $it" }
            }
        throw AssertionError("等待超时：$what\n线程栈：\n$dump")
    }

    // ============================================
    // 【载入并等完】openAudio 是异步的：解码在 IO 线程，回填在主线程。
    // 关键坑：audio/peaks/player/project 是分好几行依次赋值的，
    // 只等 `audio != null` 会在赋值进行到一半时就往下断言（实测踩到：
    // player 还是 null、project.totalFrames 还是 0）。
    // 正确做法是等"整个回填块跑完"——它跑完的标志就是状态栏变成终态文案。
    // ============================================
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

    // ============================================
    // 【测试 1】载入音频 → 状态全部就位（这就是界面启动时自动做的那一步）
    // ============================================
    @Test
    fun openAudioFillsState() {
        // ① 初始是空态（TunerState 刚建出来时）
        val fresh = TunerState()
        assertEquals(null, fresh.audio, "初始不应有音频")
        assertEquals("请打开音频文件（FLAC/WAV）", fresh.statusMessage, "初始提示语")

        // ② 触发载入（界面上"打开音频"和启动自动载入都走这个方法）并等回填完成
        val state = loadAudioState()

        // ③ 音频对象就位
        val audio = assertNotNull(state.audio, "audio 不应为空")
        assertEquals(40000, audio.format.sampleRate.toInt(), "采样率 40000")
        assertEquals(2, audio.format.channels, "双声道")

        // ⑤ 峰值金字塔就位
        assertNotNull(state.peaks, "peaks 不应为空")
        assertTrue(state.peaks!!.levels.isNotEmpty(), "金字塔不该是空的")

        // ⑥ 工程与视窗按新音频重建
        assertEquals(40000, state.project.sampleRate, "工程采样率应同步")
        assertEquals(audio.frames, state.project.totalFrames, "工程总帧数应同步")
        assertEquals(audio.frames, state.timeline.totalFrames, "视窗总帧数应同步")

        // ⑦ 播放器就位（本机实测能开真输出线，silentMode=false）
        val player = assertNotNull(state.player, "player 不应为空")
        assertFalse(state.isPlaying, "刚载入不应是播放中")
        assertEquals(0L, state.position, "刚载入播放位置为 0")

        // ⑧ 状态栏文案（界面底部显示的就是这句）
        assertTrue(state.statusMessage.startsWith("已载入"), "状态栏：${state.statusMessage}")
        assertTrue(state.statusMessage.contains("40000 Hz"), "状态栏应含采样率：${state.statusMessage}")

        println("[状态] ${state.statusMessage}")
        println("[状态] silentMode=${player.silentMode} 总帧数=${audio.frames}")

        player.close()
    }

    // ============================================
    // 【测试 2】播放线会动：playPause → tick 循环 → position 推进 → 再按暂停冻住
    // 这一条就是界面上"空格播放，播放线往前走"的可断言版本
    // ============================================
    @Test
    fun playheadAdvancesThenFreezes() {
        val state = loadAudioState()
        val player = assertNotNull(state.player, "player 不应为空")

        try {
            // ① 按播放
            state.playPause()
            assertTrue(state.isPlaying, "按一次应进入播放中")
            assertTrue(player.playing, "底层播放器也应在播")

            // ② 驱动 UI 那条 tick（界面里 60fps 的循环就是反复调它）
            val start = System.currentTimeMillis()
            while (System.currentTimeMillis() - start < 800) {
                state.tick()
                Thread.sleep(16)          // 模拟 60fps
            }

            val posWhilePlaying = state.position

            // ③ 播放线确实往前走了：800ms @ 40kHz ≈ 32000 帧
            val expect = 40000L * 8 / 10
            assertTrue(
                posWhilePlaying > expect / 3,
                "播放 800ms 后播放线应明显前进，实际 $posWhilePlaying 帧",
            )
            assertTrue(
                posWhilePlaying < expect * 2,
                "播放线不应飞掉，实际 $posWhilePlaying 帧",
            )

            // ④ 再按一次 = 暂停
            state.playPause()
            assertFalse(state.isPlaying, "再按一次应暂停")
            assertFalse(player.playing, "底层播放器也应暂停")

            // ⑤ 暂停后 tick 不再改位置（这是之前修过的 bug：写线程会把位置拉回去）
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

    // ============================================
    // 【测试 3】打轴编辑全链路：歌词 → 建字帧 → 加音符 → 加变调关键帧 → 删除
    // 对应界面上：左栏敲歌词 → 生成字帧 → 波形上点一下 → 钢琴卷帘点音符 → 变调轨点关键帧
    // ============================================
    @Test
    fun editingPipelineWorks() {
        val state = loadAudioState()
        val player = assertNotNull(state.player, "player 不应为空")

        try {
            // ① 输入歌词 → 只解析出"字"（字帧不在这里产生！）
            //    【新模型】字帧 = 时间槽，靠波形上点击创建；文字按下标实时贴上去
            state.applyLyrics("啊——\n你好")
            assertEquals(0, state.project.chars.size, "解析歌词不该产生字帧（用户：文字和字帧不绑定）")
            assertEquals(3, state.project.lyricCount, "应解析出 3 个字（啊/你/好）")
            assertEquals("啊", state.project.lyricTextAt(0), "第一个字")
            assertEquals(3, state.project.lyricSlotsAt(0), "啊—— 应有 3 个音符槽（本身 1 + 连字符 2）")

            // ② 在 1 秒处点一下 → 新建一个时间槽：吸附 10ms → 1000ms @ 40kHz = 40000 帧
            val targetFrame = 40000L
            state.placeCharAt(targetFrame)
            val placed = state.project.chars[0]
            assertTrue(placed.isPlaced, "建完字帧后应为已打轴")
            assertEquals("啊", state.project.lyricTextAt(0), "这个槽上实时显示的字 = 歌词第 1 个字")
            assertEquals(targetFrame, placed.startFrame, "起始帧应吸附到 40000")
            // 默认长度 300ms = 12000 帧
            assertEquals(targetFrame + 12000L, placed.endFrame, "默认长度应为 300ms")

            // ③ 选中它，然后微调（←→ 键走的就是 nudgeChar）
            state.selectChar(0)
            assertEquals(0, state.project.selectedChar, "应选中第 0 个字帧")
            val before = placed.startFrame
            state.nudgeChar(400L)          // 右移 10ms
            assertEquals(before + 400L, placed.startFrame, "右移 10ms 应为 +400 帧")
            state.nudgeChar(-400L)         // 移回来
            assertEquals(before, placed.startFrame, "左移 10ms 应回到原位")

            // ============================================
            // ④【新模型】"音高"不再是独立的音符块，而是字帧上的【简谱】：
            // 给选中的这个槽填 6（la），再按当前调性换算成绝对音高 —— 能换算出来就说明
            // "槽 → 演奏的音"这条链路是通的（钢琴窗显示、播放触发用的都是这一个换算函数）。
            // ============================================
            state.setJianpu(6)                                  // 选中的槽填简谱 6
            assertEquals(6, state.project.chars[0].jianpu, "简谱应写进这个槽")
            assertEquals(
                69, tuner.model.jianpuToMidiPitch(6, 0, state.project.key),
                "C 调下简谱 6 = A4 = MIDI 69（简谱 1=C4=60，6 是第 5 级 +9 个半音）",
            )

            // ⑤ 加变调关键帧：第 0 帧升 2 半音、第 100000 帧降 3 半音
            //    注意 addKeyframeAt 的语义：新关键帧【沿用当前的变调值】，
            //    所以第二个关键帧一加出来就是 2，得再调 delta 才能到 -3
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

            // ⑥ 变调轨要按 frame 升序（effectiveTransposeAt 依赖有序）
            assertTrue(
                state.project.keyframes[0].frame <= state.project.keyframes[1].frame,
                "关键帧应保持按时间升序",
            )

            // ⑦ 删除选中的关键帧
            state.selectKeyframe(1)
            state.deleteSelectedKeyframe()
            assertEquals(1, state.project.keyframes.size, "删完应剩 1 个关键帧")

            // ⑧ 再加两个时间槽，然后删掉第一个：只该少它自己（后面的前移、时间不变）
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

    // ============================================
    // 【测试 4】倍速与跳转：0.5x 影响播放速度、cycleChar 在字帧间跳、seek 定位
    // ============================================
    @Test
    fun speedSeekAndCharCycling() {
        val state = loadAudioState()
        val player = assertNotNull(state.player, "player 不应为空")

        try {
            // ① 默认 1.0x
            assertEquals(1.0f, state.speed, "默认倍速 1.0")

            // ② 切 0.5x：状态与底层播放器都要变
            state.setSpeed(0.5f)
            assertEquals(0.5f, state.speed, "状态倍速应变为 0.5")
            assertEquals(0.5f, player.speed, "播放器倍速应同步为 0.5")

            // ③ 切回 1.0x
            state.setSpeed(1.0f)
            assertEquals(1.0f, player.speed, "播放器倍速应同步回 1.0")

            // ④ 建两个字帧，cycleChar 应在它们之间跳
            state.applyLyrics("甲乙丙")
            state.placeCharAt(40000L)      // 甲 @ 1s
            state.placeCharAt(120000L)     // 乙 @ 3s
            state.selectChar(0)
            val first = state.project.chars[0].startFrame
            val second = state.project.chars[1].startFrame

            // 注意：cycleChar 会顺带 seek 到目标字帧（便于边听边打轴）
            state.cycleChar(1)
            val afterNext = state.position
            state.cycleChar(-1)
            val afterPrev = state.position

            // 两次跳转落点应分别是第二、第一个字帧的起点
            assertTrue(
                afterNext == second || afterNext == first,
                "下一个字帧跳转落点异常：$afterNext（候选 $first/$second）",
            )
            assertTrue(
                afterPrev == first || afterPrev == second,
                "上一个字帧跳转落点异常：$afterPrev",
            )

            // ⑤ seek：直接定位到 5 秒
            state.seek(40000L * 5)
            assertEquals(40000L * 5, state.position, "seek 后位置应精确到 5 秒")
            assertEquals(40000L * 5, player.positionFrames, "底层播放器位置应同步")

            // ⑥ tick 一次把位置同步到显示层
            state.tick()
            assertEquals(40000L * 5, state.position, "tick 后显示位置应一致")

            println("[操作] 跳转落点 next=$afterNext prev=$afterPrev；seek 后 position=${state.position}")
        } finally {
            player.close()
        }
    }

    // ============================================
    // 【测试 5】播放中点波形建字帧（用户实测报障的那条路径）
    // 之前这里崩过：NoClassDefFoundError: tuner.model.CharFrame
    // ——那是"运行期间删了 build/ 目录"导致类加载失败，不是逻辑 bug。
    // 但这条路径（播放中 placeCharAt → seek → 播放器重定位）依然值得钉住：
    // 它同时踩到"写锁 + flush + 重定位"，最容易出竞态。
    // ============================================
    // 【这条测试的语义改过一次，记录一下】
    //   原意：证明"播放中点波形 → 闪退"不是点击路径的锅（当时是运行中 clean 删了 class 文件）。
    //   现在（2026-09-24 用户新要求）：播放中改动字帧 → **按设计直接暂停 + 立刻重渲钢琴轨**。
    //   所以断言从"播放器应仍在播"改成"应已按设计暂停，但播放器还活着、还能继续播" ——
    //   原来要守的东西（不崩、播放器没被搞死）一条都没丢。
    // ============================================
    @Test
    fun placeCharWhilePlayingDoesNotThrow() {
        val state = loadAudioState()
        val player = assertNotNull(state.player, "player 不应为空")
        try {
            // ① 歌词先备好
            state.applyLyrics("播放中点波形测试")

            // ② 开播
            state.playPause()
            assertTrue(state.isPlaying, "应进入播放中")
            val start = System.currentTimeMillis()
            while (System.currentTimeMillis() - start < 400) { state.tick(); Thread.sleep(16) }

            // ③ 播放中连点波形（建字帧 → 内部会 seek → 播放器 flush + 重定位）
            repeat(5) { i ->
                state.placeCharAt(20000L + i * 40000L)
                state.tick()
                Thread.sleep(30)
            }

            // ④ 【新模型】字帧靠点击创建：点 5 次 = 5 个时间槽（歌词 8 个字只影响"显示什么字"）
            assertEquals(5, state.project.chars.size, "点了 5 次应有 5 个字帧")
            assertEquals(5, state.project.chars.count { it.isPlaced }, "这 5 个都该是已打轴的")
            assertEquals(8, state.project.lyricCount, "歌词还是 8 个字")
            assertEquals(null, orderViolation(state.project.chars), "播放中乱点也不能破坏顺序")
            // ★【新规则】播放中改动字帧 → 直接暂停（用户要求："就直接暂停，并开始渲染"）
            assertFalse(state.isPlaying, "改动字帧之后应该已经暂停（新规则）")
            assertFalse(player.playing, "播放器也应停住（别在后台继续写音频、白吃 CPU）")

            // 【播放器还活着】再按一次播放必须能继续推进（没被搞死）
            val posAtPause = state.position
            state.playPause()
            assertTrue(state.isPlaying, "暂停之后还能再播（播放器没坏）")
            val t2 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t2 < 300) { state.tick(); Thread.sleep(16) }
            assertTrue(state.position > posAtPause, "再播之后播放线应继续推进（${posAtPause} → ${state.position}）")
            state.playPause()   // 收尾暂停

            println("[播放中改字帧] 建了 5 个字帧 → 已按设计暂停在 ${posAtPause}，再播能继续到 ${state.position}")
        } finally {
            if (state.isPlaying) state.playPause()   // 收尾：暂停（isPlaying 是 private set）
            player.close()
        }
    }

    // ============================================
    // 【测试 6】崩溃兜底真能抓到未捕获异常
    // 光"装上 handler"不算数，要证明它真的会写文件 + 留摘要
    // ============================================
    @Test
    fun crashGuardWritesReport() {
        // CrashGuard 把日志写在"当前工作目录"下（user.dir + crash.log），
        // 测试进程的工作目录就是工程根 —— 用相对路径写，全平台通用（以前这里硬编码开发机路径）
        val logFile = java.io.File("crash.log")
        logFile.delete()                                   // 先删干净，避免看到旧内容

        tuner.app.CrashGuard.install()
        val handler = assertNotNull(
            Thread.getDefaultUncaughtExceptionHandler(),
            "install 之后应该有全局处理器",
        )
        // 直接调处理器（不去真的制造一个未捕获异常，那样会杀掉测试线程）
        val boom = IllegalStateException("测试用的假崩溃")
        handler.uncaughtException(Thread.currentThread(), boom)

        assertTrue(logFile.exists(), "crash.log 应该被写出来")
        val text = logFile.readText()
        assertTrue(text.contains("测试用的假崩溃"), "报告里应含异常消息")
        assertTrue(text.contains("IllegalStateException"), "报告里应含异常类型")
        assertTrue(text.contains("线程："), "报告里应含线程信息")
        assertTrue(text.contains("Java："), "报告里应含环境信息")

        // 【追加不覆盖】再崩一次，旧报告必须还在（以前 writeText 会把第一次抹掉，
        // 连续崩溃只能看到最后一次 —— 排障线索丢一半，这是修过的 bug）
        handler.uncaughtException(Thread.currentThread(), IllegalStateException("第二次崩溃"))
        val appended = logFile.readText()
        assertTrue(appended.contains("测试用的假崩溃"), "第二次崩溃后，第一次的报告必须还在（追加写，不覆盖）")
        assertTrue(appended.contains("第二次崩溃"), "第二次的报告也要写进去")
        val summary = tuner.app.CrashGuard.lastCrash
        assertNotNull(summary, "应留下给状态栏显示的摘要")
        assertTrue(summary!!.contains("IllegalStateException"), "摘要应含异常类型：$summary")

        println("[崩溃兜底] 报告 ${text.length} 字符（追加后 ${appended.length}），摘要 = $summary")
        logFile.delete()                                   // 测完清掉，别留垃圾
        // 【★ 必须清掉假崩溃】lastCrash 是单例状态：整套测试串行跑时（同一个 JVM），
        // 假崩溃会污染后面所有测试的状态栏断言（实测踩到：后面的测试断言"上限提示"，
        // 却被 tick() 写进了"⚠ IllegalStateException: 第二次崩溃"）
        tuner.app.CrashGuard.clearReportedCrash()
    }

    // ============================================================
    // 【运行期间类文件被替换 → 要说人话】
    // 2026-10-03 实测踩到：一边开着 app、一边跑全量测试（Gradle 重编译会重写 build/libs 的 jar），
    // 用户点「提取纯人声」时抛 NoClassDefFoundError: tuner/audio/VocalIsolator。
    // 这种错看着像"代码坏了"，其实只是 JVM 懒加载类时类文件被换掉了 → 重启 app 即可。
    // 这条测试钉住"它必须被翻译成人话"（状态栏 + crash.log 都要有），
    // 免得以后有人把这段话删了、又让人对着堆栈猜。
    // ============================================================
    @Test
    fun staleClassFailureIsExplainedInPlainChinese() {
        // ① 自己包的类找不到 → 给出"重启 app"的诊断
        val stale = NoClassDefFoundError("tuner/audio/VocalIsolator")
        val diag = assertNotNull(tuner.app.CrashGuard.diagnoseStaleClasses(stale), "tuner.* 的类找不到应被诊断出来")
        assertTrue(diag.contains("重启 app"), "诊断里要给出可操作的动作：$diag")

        // ② 包在 Caused by 里的也算（真实堆栈就是 NoClassDefFoundError → ClassNotFoundException）
        val wrapped = IllegalStateException("外层", ClassNotFoundException("tuner.audio.VocalIsolator"))
        assertNotNull(tuner.app.CrashGuard.diagnoseStaleClasses(wrapped), "Caused by 链里也要能认出来")

        // ③ 别的异常不许硬套这句话（第三方库缺依赖等原因不同，套了会把人带偏）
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

        // ④ 走一遍真的处理器：crash.log 与状态栏摘要里都要出现这句人话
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
    // ================================================================
    // 以下 4 个测试盯的是【顺序不变式】：
    // 用户原话："全部字帧一定是任何时候都是按时序从前到后依次对应歌词的一段前缀的，
    //          中间要是更改了字帧或者歌词，字帧的一段后缀全都得改"
    // 每个测试最后都断言 orderViolation(chars) == null —— 那是"任何时候"的可执行版本。
    // ================================================================

    // 造一个"音频已就位"的状态（共用 TestAudio 的同一份解码结果，不重复解码）
    private fun audioState() = TestAudio.state()

    // ============================================
    // 【测试】不管在哪儿点，时间轴【永远】是从前到后的
    //
    // 【语义变过一次，这里跟着改】用户先前的报障是"我在前面建不了字帧"，他的要求是：
    // "我应该可以在任意位置创建字帧才对"。所以现在的规则是：
    //   · 点在空白处（哪怕比已有的字帧更早）= 在这里【新建】一个槽，按时间插进列表对应位置
    //   · 已有的字帧时间【一个都不动】（列表里前后移位，但时间戳不变）
    // 旧实现是"往后点就追加、往前点就被推到前一个后面"，在新需求下是错的。
    // 不管怎么点，最终必须满足【时间从前到后、互不重叠】这条不变式。
    // ============================================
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

            // ★ 再往回点在 25 秒 —— 用户明确要求这里也能建（旧实现会把它推到 100.3 秒）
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

            // 【新长度规则（2026-09-24 第二十轮）】25s 那个槽的终点已经顶到 100s 的起点
            // （"不是最后一个字帧时，长度延伸到下一个字帧开始之前"），所以两者之间【没有缝隙】了：
            // 再往中间点会被命令层拒绝 —— 这正是"缝隙不足就拒绝"的既有规则，
            // 绝不能为了塞进去而把时间序弄乱。这一步把新规则显式钉住。
            assertTrue(early.endFrame == late.startFrame, "构造条件：前一个应已填满到后一个的起点")
            state.placeCharAt(2_000_000L)
            assertEquals(2, state.project.chars.size, "★ 缝隙被填满后，中间插不进去（拒绝而不是硬塞）")
            assertTrue(
                state.statusMessage.contains("放不下"),
                "状态栏要说明为什么建不了：${state.statusMessage}",
            )
            assertEquals(null, orderViolation(state.project.chars))

            // 往前插（在 10 秒）—— 依然按时间排到最前面，不变式不受影响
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

    // ============================================
    // 【测试】删掉中间一个【已打轴】的字帧 → 后面的字帧整体前移，时间一个都不许变
    // （用户明确要求："你不能删除后面所有字帧，你得全部向前移位"）
    // ============================================
    @Test
    fun deletingMiddleCharShiftsSuffixForwardWithoutLosingTuning() {
        val state = audioState()
        try {
            state.applyLyrics("一二三四五")
            repeat(4) { i -> state.placeCharAt(1_000_000L + i * 500_000L) }   // 前 4 个都打轴
            assertEquals(4, state.project.placedCount, "构造条件：前 4 个都应已打轴")
            val timesBefore = state.project.chars.take(4).map { it.startFrame }
            println("[删中间] 删之前：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" })

            state.deleteChar(1)                  // 删掉中间那个（「二」）

            println("[删中间] 删之后：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" })
            println("[删中间] 状态栏 = ${state.statusMessage}")
            assertEquals(3, state.project.chars.size, "打了 4 个槽、删掉 1 个 → 还剩 3 个")
            // 删掉的那个字帧本身当然没了（4 → 3），关键是【剩下那三个的时间一个都没变】，
            // 而不是"后面三个被打回未打轴"（那样会只剩 1 个已打轴）
            assertEquals(3, state.project.placedCount, "★ 删一个只少一个：后面三个必须还在打轴状态（只是列表里前移）")
            // 【关键】时间和字是两条独立的线：
            //   时间槽：原来的 0/2/3 号槽（1.0s / 2.0s / 2.5s）原样留着
            //   文字  ：歌词第 1/2/3 个字实时贴上去（「一」「二」「三」）—— 这就是"整体向前移位"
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

    // ============================================
    // 【测试】删掉【最后一个】字帧 → 前面的一律不动（列表里不用前移，时间更不许变）
    // ============================================
    @Test
    fun deletingLastFrameKeepsTheRestUntouched() {
        val state = audioState()
        try {
            state.applyLyrics("一二三四五")
            repeat(4) { i -> state.placeCharAt(1_000_000L + i * 500_000L) }
            val times = state.project.chars.map { it.startFrame }

            state.deleteChar(3)                  // 删最后一个槽

            assertEquals(3, state.project.chars.size, "删一个就少一个")
            assertEquals(3, state.project.placedCount, "剩下三个都还在打轴状态")
            assertEquals(times.take(3), state.project.chars.map { it.startFrame }, "前三个的时间必须原样保留")
            assertEquals(null, orderViolation(state.project.chars))
        } finally {
            state.player?.close()
        }
    }

    // ============================================
    // 【测试】改歌词【完全不碰字帧】—— 这正是用户要的模型
    // 用户原话："字帧是字帧！文字和字帧不绑定，你只需要保证实时渲染字帧上的文字就好了！"
    // 所以：不管歌词怎么改（追加/改中间/变短/清空），字帧的数量、时间、简谱、音符
    //      都必须【一个字节都不变】，变的只是"第 i 个槽上显示的字"。
    // ============================================
    @Test
    fun editingLyricsNeverTouchesTheFrames() {
        val state = audioState()
        try {
            state.applyLyrics("一二三四五")
            repeat(3) { i -> state.placeCharAt(1_000_000L + i * 500_000L) }   // 打 3 个槽
            state.selectChar(0); state.setJianpu(5)                            // 给第 1 个槽填个简谱
            val times = state.project.chars.map { it.startFrame }
            val jianpu = state.project.chars.map { it.jianpu }
            val frames = state.project.chars.size
            println("[改词] 打轴后：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" })

            // ① 末尾追加字 → 字帧照样不动，多出来的字等你在波形上继续点
            state.applyLyrics("一二三四五六七")
            assertEquals(frames, state.project.chars.size, "改歌词不许增删字帧")
            assertEquals(times, state.project.chars.map { it.startFrame }, "时间必须一个都不变")
            assertEquals(7, state.project.lyricCount, "歌词变成 7 个字")
            println("[改词] 追加后：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" })

            // ② 改中间那个字 → 第 2 个槽上显示的字实时变成新字（时间/简谱/音符都不动）
            state.applyLyrics("一X三四五六七")
            assertEquals(frames, state.project.chars.size, "改中间也不许动字帧")
            assertEquals(times, state.project.chars.map { it.startFrame }, "时间必须一个都不变")
            assertEquals("X", state.project.lyricTextAt(1), "第 2 个槽上应该实时显示新歌词的字 X")
            assertEquals(jianpu, state.project.chars.map { it.jianpu }, "简谱属于字帧，改歌词不该动它")
            assertEquals(null, orderViolation(state.project.chars))
            println("[改词] 改中间后：" + state.project.chars.mapIndexed { i, c -> "${state.project.lyricTextAt(i)}:${c.startFrame}" } + " 状态栏 = " + state.statusMessage)

            // ③ 歌词变短（只剩两个字）→ 字帧还是不动，多出来的槽显示"没有对应的字"
            state.applyLyrics("一X")
            assertEquals(frames, state.project.chars.size, "歌词变短也不许删字帧（那是用户调出来的时间）")
            assertEquals(times, state.project.chars.map { it.startFrame }, "时间必须一个都不变")
            assertEquals("", state.project.lyricTextAt(2), "第 3 个槽没有对应的字了 → 取到空串")
            assertTrue(state.statusMessage.contains("没有对应的字"), "状态栏要提醒有槽没字：${state.statusMessage}")

            // ④ 歌词清空 → 字帧依然在
            state.applyLyrics("")
            assertEquals(frames, state.project.chars.size, "清空歌词也不许删字帧")
            assertEquals("", state.project.lyricTextAt(0))
            assertEquals(null, orderViolation(state.project.chars))
        } finally {
            state.player?.close()
        }
    }

    // ============================================
    // 【真实音频·整曲覆盖】★ 回归：铺稿必须铺到整首歌，不能只铺前半段
    //
    // 用真实素材实测：80% 阈值下这首歌的起音是"22.3~100.6s(311 个) · 113.9~172.8s(257 个)"
    // 两段（中间有 13 秒间奏）。老版"取最长且最早的一段"把 113.9 秒之后的 257 个起音
    // 全丢了，字帧只铺到 100.6 秒 —— 用户报障"起音是对了，但是整首歌你只覆盖了前半段"。
    // ============================================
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

    // ============================================
    // 【测试】←/→ 微调不许顶穿邻居（顶住了就停住并提示）
    // ============================================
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
