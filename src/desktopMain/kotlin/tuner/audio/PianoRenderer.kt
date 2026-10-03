// ============================================
// 【PianoRenderer.kt】钢琴轨离线渲染：现在由**纯 Kotlin 合成器**完成（见 PianoSynth.kt）
//
// 【这个文件为什么变得这么短 —— 原来那 404 行去哪了】
//   旧实现为了把 Gervill 的"拉模式"（`com.sun.media.sound.AudioSynthesizer`）用起来，
//   背了一整套跨平台/跨启动方式的包袱：
//     · 能力探测（Class.forName + 真开流）、起振校准（找第一个过门限的采样再对齐）；
//     · 拿不到内部 API 时**自己拉一个子 JVM** 去渲（`PianoRenderCli` + 文本协议 + 临时文件），
//       因为 Compose 热重载 / IDEA 运行配置**不传** `--add-exports`；
//     · 与之配套的 `forceChildJvm`（测试开关）、进程超时、临时文件清理、层层回退……
//   现在钢琴波形是我们自己算的（PianoSynth）：**没有 JDK 内部 API、没有子进程、没有能力探测**，
//   所以上面那一整套连同 `PianoRenderCli.kt`、`--add-exports` JVM 参数一起删掉了 ——
//   这正是用户那句"依赖 Java 库导致跨平台做得不好，就要想办法自己搞 Kotlin 的库"的落点。
//
// 【对外 API 保持原样】PianoBaker / TunerState / 测试继续调这三个：
//   `available` / `mode()` / `render(notes, totalFrames, sampleRate)`；
//   语义也一致：返回 16bit 立体声交织 PCM，**起振点精确落在音符的 startFrame 上（0 采样误差）**。
// ============================================
package tuner.audio

// 【音符事件】钢琴轨上的"一个音"：音高 + 帧区间（全工程的时间单位是帧）
data class NoteEvent(val pitch: Int, val startFrame: Long, val endFrame: Long)

object PianoRenderer {

    /**
     * 【可用】永远 true —— 纯 Kotlin 合成没有"本机不支持"这回事了。
     * 保留这个属性是因为调用方（PianoBaker / TunerState / 状态栏）一直用它做分支与显示。
     */
    val available: Boolean get() = true

    /** 【进程内可用】同上（旧实现用它区分"本进程能渲"还是"得拉子 JVM"，现在没有这个区别了） */
    val availableInProcess: Boolean get() = true

    /** 【渲染方式】状态栏与启动日志会显示它，用来确认跑的确实是新实现 */
    fun mode(): String = "纯 Kotlin 合成器（无 JDK 内部 API）"

    // ============================================
    // 【render】音符清单 → 16bit 立体声 PCM（离线烘轨 / 导出 WAV 用）
    // 【为什么签名仍返回可空】旧实现里"渲染失败"是会发生的（子 JVM 超时、内部 API 拿不到），
    //   调用方与测试都按可空处理；现在不会失败了，但签名保持不变，免得全改一遍。
    // 【单声道 + 长度 = totalFrames】钢琴轨由 AudioPlayer 逐源帧相加（两个声道共用同一个采样），
    //   所以这里必须是单声道且长度恰好等于 totalFrames；空谱返回长度 0（旧口径，测试钉着）。
    // 【采样级同步】起振点写在音符的 startFrame 上，与伴奏在同一个源帧位置相加 → 零误差。
    // ============================================
    fun render(notes: List<NoteEvent>, totalFrames: Long, sampleRate: Int): ShortArray? {
        if (totalFrames <= 0) return ShortArray(0)   // 空工程：返回空数组（不是 null，调用方少一个分支）
        return PianoSynth.render(notes, totalFrames, sampleRate)
    }
}
