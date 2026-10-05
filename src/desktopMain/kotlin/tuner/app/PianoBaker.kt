// 钢琴轨烘焙器：把简谱音符离线渲染成 PCM，混进伴奏同一条流。
// 状态机：改谱 → revision+1 → 去抖 400ms → 后台渲染 → 版本对上才装上（渲染期间又被编辑就丢掉那一版）。
// PianoState 枚举留在 TunerState 里：TunerState.PianoState.READY 是测试与界面引用的公开 API。
package tuner.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import tuner.audio.NoteEvent
import tuner.audio.PianoRenderer
import tuner.model.effectiveTransposeAt
import tuner.model.jianpuToMidiPitch

class PianoBaker(private val host: TunerState) {

    var state by mutableStateOf(TunerState.PianoState.IDLE)
        private set

    // 关掉烘焙就一直走实时 MIDI（测试里专门验这条兜底路）
    var bakeEnabled by mutableStateOf(true)

    // 版本号：渲染线程拿旧版本号去渲，渲完发现版本对不上就丢掉（渲染期间又被编辑了）
    private var revision = 0L
    private var renderedRevision = -1L
    // 正在渲染的那一版。★ 只有 activeRevision 的线程有权改 state：
    // 过期线程把 state 写回 IDLE 会把后来那一版的 READY 抹掉，而 renderedRevision 已经等于 revision
    // → onTick 的 schedule() 永远提前返回 → 状态灯卡在"未渲染"（SmokeTest S20 偶发红就是这么来的）。
    private var activeRevision = -1L
    private var lastEditMs = 0L
    private var renderThread: Thread? = null

    // 所有会改变"该响什么音"的编辑都要调它：版本号 +1、卸下旧钢琴轨（宁可暂时用实时兜底，也不放旧音）、记时刻；真正的重渲交给 onTick 去抖。
    fun invalidate() {
        if (!PianoRenderer.available) {
            state = TunerState.PianoState.UNSUPPORTED
            return
        }
        if (!bakeEnabled) {
            state = TunerState.PianoState.IDLE
            host.player?.setPianoTrack(null)
            return
        }
        // 播放中改字帧 → 直接暂停再重渲（用户要求）：旧轨作废后只能退回实时 MIDI，和软合成、离线重渲同跑容易卡；
        // 打轴本来就是"暂停 → 改 → 听"的循环。只停、不动播放线（pauseForPianoEdit 不带"播放条回到选中字帧"那条行为）。
        host.pauseForPianoEdit()
        revision++
        lastEditMs = 0L                          // 跳过去抖：立刻开渲（用户要求"并开始渲染"）
        host.player?.setPianoTrack(null)
        if (state == TunerState.PianoState.READY) state = TunerState.PianoState.IDLE
        schedule()
    }

    // 去抖：最后一次编辑之后 400ms 没再动才开始渲染（编辑命令一秒可能被调十几次，一首 3 分钟的歌要几秒）。
    // 音符在 UI 线程收集（project.chars 是 Compose 快照状态），后台只拿一份快照去渲（实测 4 秒的歌 0.1 秒渲完）。
    fun onTick() {
        if (!bakeEnabled || !PianoRenderer.available) return
        if (host.project.totalFrames <= 0L) return
        if (System.currentTimeMillis() - lastEditMs < 400) return
        schedule()
    }

    private fun schedule() {
        // ⚠️ 两道守卫必须放在这里：抽类时守卫曾留在原前置检查里，而 invalidate 直接调 schedule() 就漏了 ——
        // 每次编辑都新起一个渲染线程（几百毫秒~几秒 + 一份 PCM 缓冲），随机编辑测试直接 OOM。同一时刻最多一个渲染线程。
        if (state == TunerState.PianoState.RENDERING) return          // 已经有一个在跑
        if (renderedRevision == revision) return                      // 已经是最新版
        val rev = revision
        val notes = collectNotes()
        val sr = host.project.sampleRate
        val total = host.project.totalFrames
        activeRevision = rev
        state = TunerState.PianoState.RENDERING
        renderThread = Thread({
            val pcm = try {
                PianoRenderer.render(notes, total, sr)
            } catch (_: Throwable) {
                null
            }
            if (rev != activeRevision) {   // 已有更新的渲染接管：state 归它管，这里一个字都不许改
                renderThread = null
                return@Thread
            }
            if (pcm == null) {
                state = TunerState.PianoState.UNSUPPORTED
                renderThread = null
                host.postStatus("钢琴轨渲染失败，已回退实时 MIDI")
                return@Thread
            }
            if (rev != revision) {   // 版本过期且没有接替者：退回 IDLE，让 onTick 重新排一次
                state = TunerState.PianoState.IDLE
                renderThread = null
                return@Thread
            }
            configurePianoMix(pcm)
            renderedRevision = rev
            state = TunerState.PianoState.READY
            renderThread = null
        }, "piano-render").apply { isDaemon = true; start() }
    }

    /** 手动重渲（菜单"重渲钢琴轨"）：跳过去抖，立刻重渲 */
    fun renderNow() {
        if (!PianoRenderer.available) {
            host.postStatus("本机不支持离线渲染（需要 JDK 的 Gervill 拉模式），继续用实时 MIDI")
            state = TunerState.PianoState.UNSUPPORTED
            return
        }
        if (!bakeEnabled) {
            host.postStatus("钢琴轨烘焙被关掉了（实时 MIDI 模式）")
            return
        }
        revision++
        lastEditMs = 0L
        host.player?.setPianoTrack(null)
        // 不无条件清 state：正在渲染时清掉会让 schedule() 以为没人在渲 → 两个渲染线程同时跑
        if (state == TunerState.PianoState.READY) state = TunerState.PianoState.IDLE
        schedule()
        if (state == TunerState.PianoState.RENDERING) host.postStatus("正在离线渲染钢琴轨…")
    }

    // 音高 = 简谱按【调性】换算（首调）+ 变调关键帧，时值 = 槽的 [start, end]；与实时兜底 driveSynth
    // 用的是同一套算法 —— 所以烘焙前后听到的是同一份谱（导出 WAV 也走这里）。
    fun collectNotes(): List<NoteEvent> {
        val out = ArrayList<NoteEvent>(host.project.chars.size)
        for (frame in host.project.chars) {
            if (!frame.isPlaced) continue
            val pitch = jianpuToMidiPitch(frame.jianpu, frame.jianpuOctave, host.project.key) ?: continue
            val transpose = effectiveTransposeAt(host.project.keyframes, frame.startFrame)
            out.add(NoteEvent((pitch + transpose).coerceIn(0, 127), frame.startFrame, frame.endFrame))
        }
        return out
    }

    private fun configurePianoMix(pcm: ShortArray) {
        host.player?.setPianoTrack(pcm)
        host.player?.setPianoVolume(host.pianoVolume)
        host.player?.setPianoMuted(host.pianoMuted)
    }
}
