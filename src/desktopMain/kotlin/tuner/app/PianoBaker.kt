// ============================================
// 【PianoBaker.kt】钢琴轨烘焙器：把"简谱音符"离线渲染成 PCM，混进伴奏同一条流
//
// 【为什么要从 TunerState 里拆出来】钢琴轨的失效/去抖/后台渲染是一台自包含的
// 状态机（改谱 → 版本号+1 → 去抖 400ms → 后台渲染 → 版本对上才装上），
// 和"播放/载入/字帧编辑"没有共享任何状态。以前它塞在 TunerState 里，
// 让那个文件涨到 1100+ 行 —— 看"怎么渲染钢琴"要在一堆字帧命令里找。
// 拆出来之后：
//   · TunerState 只剩一行挂载（private val piano = PianoBaker(this)）；
//   · 渲染状态机可以单独阅读、单独测试（不碰界面、不碰音频输出线）；
//   · 以后换渲染后端（比如 Rachel 3.7 的 miniaudio），只动这一个类。
//
// 【与 TunerState 的关系】PianoBaker 持 host 引用 = 组合对象模式：
//   TunerState 是"单一数据源"的主人，PianoBaker 是它内部的专职协作者。
//   host 只暴露内部可见（internal）的最小接口：读工程/播放器、写状态栏、暂停播放。
//   UI 和测试仍然只跟 TunerState 说话（state.pianoState 等转发属性），
//   对外 API 一行没变 —— 这是"内部解耦、对外稳定"。
//
// 【为什么 PianoState 枚举留在 TunerState 里】测试和界面大量引用
//   TunerState.PianoState.READY 这个稳定名字。枚举的位置是 API 的一部分，
//   为了不动这层 API，枚举保留原位，本类只是使用它。
// ============================================
package tuner.app

// 借 Compose 可观察状态（界面上的"钢琴轨 ✓/…/未渲染"指示灯要跟着变）
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// 借渲染器与模型纯函数（音高换算的唯一入口在 model 层）
import tuner.audio.NoteEvent
import tuner.audio.PianoRenderer
import tuner.model.effectiveTransposeAt
import tuner.model.jianpuToMidiPitch

// ============================================
// 【PianoBaker】钢琴轨离线渲染的状态机（详见文件头说明）
// ============================================
class PianoBaker(private val host: TunerState) {

    // 【当前状态】界面上显示"未渲染/渲染中/已就绪/不支持"的指示灯
    var state by mutableStateOf(TunerState.PianoState.IDLE)
        private set

    // 【烘焙开关】关掉就一直走实时 MIDI（测试里用来单独验证兜底那条路）
    var bakeEnabled by mutableStateOf(true)

    // 【版本号三件套】每次"需要重渲"就 revision+1；渲染线程拿旧版本号去渲，
    // 渲完发现版本对不上就丢掉（渲染期间又被编辑了）。渲染是幂等的纯计算，
    // 版本号保证"装上的永远是最新一版"。
    private var revision = 0L                        // 当前"需要的版本"（每次编辑 +1）
    private var renderedRevision = -1L               // 已经渲好的是哪一版（相等 = 不用重渲）
    private var lastEditMs = 0L                      // 最后一次编辑的时刻（去抖用）
    private var renderThread: Thread? = null         // 后台渲染线程（同一时刻只允许一个）

    // ============================================================
    // 【标记钢琴轨失效】所有会改变"该响什么音"的编辑都要调它。
    // 只做三件事：版本号 +1、卸下旧钢琴轨（宁可暂时用实时兜底，也不许放旧音）、记下时刻。
    // 【真正的重渲交给 onTick 去抖触发】——这样连按十下数字键也只会渲一次。
    // ============================================================
    fun invalidate() {
        if (!PianoRenderer.available) {          // 本机不支持离线渲染 → 一直走实时 MIDI
            state = TunerState.PianoState.UNSUPPORTED
            return
        }
        if (!bakeEnabled) {                      // 手动关掉烘焙（测试兜底路径用）
            state = TunerState.PianoState.IDLE
            host.player?.setPianoTrack(null)
            return
        }
        // ============================================================
        // 【播放中改了字帧 → 直接暂停，然后立刻开始渲染】
        // 用户要求："由于实时渲染要高算力，如果在播放的时候修改字帧（添加，删除，拖动（包括移动））
        //           就直接暂停，并开始渲染。"
        //
        // 为什么这么做才对：
        //   · 播放中改动 = 钢琴谱变了 → 原来烘好的钢琴轨立刻作废，只能退回实时 MIDI 兜底；
        //     而实时 MIDI 同时跑"解码播放 + 软合成 + 离线重渲"三条吃 CPU 的活，声音容易卡；
        //   · 打轴时你本来也是在"暂停 → 改 → 听"的循环里，暂停不打断思路，反而更安静；
        //   · 渲染只花零点几秒（离线 50 倍实时），渲完再播就是采样级同步的准声音。
        //
        // 【为什么走 host.pauseForPianoEdit() 而不是 playPause()】playPause 的暂停分支带
        // "播放条回到选中字帧"的行为（那是另一轮单独要的功能）。这里是在拖动过程中被触发的，
        // 把播放线拽走反而会让人丢失"我刚才听到哪了"的位置感，所以只停，不动播放线。
        // ============================================================
        host.pauseForPianoEdit()
        revision++
        lastEditMs = 0L                          // 跳过去抖：立刻开渲（用户要求"并开始渲染"）
        host.player?.setPianoTrack(null)         // 旧钢琴轨立刻作废
        if (state == TunerState.PianoState.READY) state = TunerState.PianoState.IDLE
        schedule()                               // 立刻安排；已有渲染在跑时会自动跳过（只标版本）
    }

    // ============================================================
    // 【onTick 里调的去抖渲染触发】
    // 为什么放在 tick 而不是编辑命令里：编辑命令可能一秒被调十几次（拖边界、连按数字），
    // 每次都重渲太浪费（一首 3 分钟的歌要几秒）。这里要求"最后一次编辑之后 400ms 没再动"
    // 才开始渲染；渲染期间又有编辑 → 渲完发现版本对不上就丢掉，等下一次去抖。
    // 【为什么在 UI 线程收集音符】project.chars 是 Compose 快照状态，读它应该在组合/UI 线程；
    // 后台线程只负责"拿一份快照去渲"（PianoRenderer.render 是纯计算，不碰状态）。
    // 渲染很轻（实测 4 秒的歌 0.1 秒渲完）。
    // ============================================================
    fun onTick() {
        if (!bakeEnabled || !PianoRenderer.available) return
        if (host.project.totalFrames <= 0L) return
        if (System.currentTimeMillis() - lastEditMs < 400) return     // 去抖：还在连续编辑
        schedule()   // RENDERING / 最新版 两道守卫在 schedule() 里统一把关
    }

    // 【真正安排一次渲染】在 UI 线程收集音符快照，扔给后台线程渲
    private fun schedule() {
        // ============================================================
        // 【两道守卫：正在渲染 / 已是最新版 → 不重复起线程】⚠️ 血泪教训：
        // 从 TunerState 原实现搬代码时，这两道守卫原本在 maybeSchedulePianoRender()
        // 的前置检查里，invalidate 走的是同一个入口所以天然被拦；抽成本类后
        // invalidate 直接调 schedule()，守卫一旦漏掉，每次编辑都新起一个渲染线程
        // （渲染要几百毫秒~几秒，连编辑 1000 步 = 1000 个线程 + 1000 份 PCM 缓冲）
        // —— 随机编辑测试 `randomEditSequenceKeepsTheStateSane` 直接 OOM。
        // 所以守卫必须放在 schedule() 里：不管谁调它（编辑失效/去抖 tick/手动按钮），
        // 同一时刻最多一个渲染线程。渲染期间又被编辑 → 渲完那版版本号对不上，自会丢弃。
        // ============================================================
        if (state == TunerState.PianoState.RENDERING) return          // 已经有一个在跑
        if (renderedRevision == revision) return                      // 已经是最新版
        val rev = revision
        val notes = collectNotes()                                    // ★ UI 线程收集
        val sr = host.project.sampleRate
        val total = host.project.totalFrames
        state = TunerState.PianoState.RENDERING
        renderThread = Thread({
            val pcm = try {
                PianoRenderer.render(notes, total, sr)
            } catch (_: Throwable) {
                null
            }
            if (pcm == null) {                                        // 渲染失败 → 回退实时 MIDI
                state = TunerState.PianoState.UNSUPPORTED
                renderThread = null
                host.postStatus("钢琴轨渲染失败，已回退实时 MIDI")
                return@Thread
            }
            if (rev != revision) {                                    // 渲染期间又被编辑 → 丢掉这一版
                state = TunerState.PianoState.IDLE                    // 下一次 tick 会重新安排
                renderThread = null
                return@Thread
            }
            configurePianoMix(pcm)                                    // 装上（同时同步音量/静音）
            renderedRevision = rev
            state = TunerState.PianoState.READY
            renderThread = null
        }, "piano-render").apply { isDaemon = true; start() }
    }

    /** 手动触发一次渲染（界面上"钢琴轨"那个按钮）：跳过去抖，立刻重渲 */
    fun renderNow() {
        if (!PianoRenderer.available) {
            host.postStatus("离线渲染暂不可用，先用实时合成（正常不该走到这里：纯 Kotlin 合成器永远可用）")
            state = TunerState.PianoState.UNSUPPORTED
            return
        }
        if (!bakeEnabled) {
            host.postStatus("钢琴轨烘焙被关掉了（实时 MIDI 模式）")
            return
        }
        revision++
        lastEditMs = 0L                                            // 绕过去抖
        host.player?.setPianoTrack(null)
        state = TunerState.PianoState.IDLE
        schedule()
        if (state == TunerState.PianoState.RENDERING) host.postStatus("正在离线渲染钢琴轨…")
    }

    // ============================================================
    // 【把工程里的音符收集成"要发声的清单"】
    // 音高 = 简谱按【调性】换算（首调！）+ 变调关键帧；时值 = 槽的 [start, end]。
    // 和 driveSynth（实时兜底那条路）用的是同一套算法 —— 所以烘焙前后听到的是同一份谱。
    // 导出 WAV 也用它（见 TunerState.exportMixToWav）。
    // ============================================================
    fun collectNotes(): List<NoteEvent> {
        val out = ArrayList<NoteEvent>(host.project.chars.size)
        for (frame in host.project.chars) {
            if (!frame.isPlaced) continue                              // 没打轴的没有时间，不发声
            val pitch = jianpuToMidiPitch(frame.jianpu, frame.jianpuOctave, host.project.key) ?: continue
            val transpose = effectiveTransposeAt(host.project.keyframes, frame.startFrame)
            out.add(NoteEvent((pitch + transpose).coerceIn(0, 127), frame.startFrame, frame.endFrame))
        }
        return out
    }

    /** 把渲染好的钢琴轨装进播放器，并把当前音量/静音同步过去 */
    private fun configurePianoMix(pcm: ShortArray) {
        host.player?.setPianoTrack(pcm)
        host.player?.setPianoVolume(host.pianoVolume)
        host.player?.setPianoMuted(host.pianoMuted)
    }
}
