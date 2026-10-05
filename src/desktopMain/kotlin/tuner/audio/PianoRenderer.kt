// 钢琴轨离线渲染（纯 Kotlin 合成器，见 PianoSynth.kt）。旧实现为了让 Gervill 的"拉模式"内部 API 跑起来，
// 背了一整套能力探测、起振校准、自己拉子 JVM（PianoRenderCli + --add-exports）的包袱，波形自己算之后全删了。
// 对外 API（available / mode() / render）与语义不变，起振点精确落在音符 startFrame 上。
package tuner.audio

data class NoteEvent(val pitch: Int, val startFrame: Long, val endFrame: Long)   // 钢琴轨上的一个音（时间单位是帧）

object PianoRenderer {

    /** 永远 true —— 纯 Kotlin 合成没有"本机不支持"这回事了；保留是因为调用方一直用它做分支与显示 */
    val available: Boolean get() = true

    val availableInProcess: Boolean get() = true   // 同上（旧实现用它区分"要拉子 JVM 吗"，现在没这个区别）

    /** 状态栏与启动日志会显示它，用来确认跑的确实是新实现 */
    fun mode(): String = "纯 Kotlin 合成器（无 JDK 内部 API）"

    // ★ 必须是**单声道**且长度恰好 = totalFrames：AudioPlayer 逐源帧相加（两个声道共用同一采样）；
    // 空谱返回长度 0（不是 null，旧口径，测试钉着）。签名仍可空是沿袭旧实现（那时渲染真会失败），别改。
    fun render(notes: List<NoteEvent>, totalFrames: Long, sampleRate: Int): ShortArray? {
        if (totalFrames <= 0) return ShortArray(0)
        return PianoSynth.render(notes, totalFrames, sampleRate)
    }
}
