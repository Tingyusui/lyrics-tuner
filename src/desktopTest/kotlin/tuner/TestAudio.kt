// ============================================
// 【TestAudio.kt】测试共用的"只解码一次"的音频
//
// 为什么要共用：180 秒的 FLAC 解一次约 300ms + 建峰值金字塔，
// 有十来个测试都要"一份载好音频的状态"。每个测试各解一遍不但慢
// （整套测试从 4 分 25 秒降到 26 秒就是靠这个），
// 还在长命 JVM 里踩到过 jflac 偶发卡住（整套跑必现、单跑全绿）。
//
// 解码是"读文件得到 PCM"，和界面逻辑无关 —— 解一次，之后每个测试只调
// TunerState.installAudio() 装状态。
// 真正端到端的异步载入路径（openAudio）由 StateIntegrationTest 与
// AudioIntegrationTest 守着，覆盖没丢。
// ============================================
package tuner

import java.io.File
import tuner.audio.WavWriter
import tuner.app.TunerState
import tuner.audio.LoadedAudio
import tuner.audio.WaveformPeaks
import tuner.audio.loadAudio

object TestAudio {

    // ============================================
    // 【测试素材的路径】必须和程序运行时用【同一套】相对查找逻辑（Constants.DEFAULT_AUDIO）。
    //
    // 这里以前写的是 "/home/atlantis/ylcsworkplace/四万秋中古汉语-f.flac" —— 开发机上的绝对路径。
    // 后果：把工程拷到 Windows/macOS 或者换个用户名，整套测试第一步就报"文件不存在"，
    // 而"全平台适配"这件事恰恰要求"任何一台机器 clone 下来都能跑测试"。
    // 现在交给 Constants：工作目录往上找 3 层 + 用户主目录的 音乐/Music/Downloads，
    // 三平台通用（File 自动处理路径分隔符）。
    // ============================================
    val file: File = tuner.Constants.DEFAULT_AUDIO   // 和程序运行时同一套相对查找

    // 【为什么"找不到素材"不再放在 init 里】原来这里一进类就 require 素材存在，
    // 结果是：只要碰一下 TestAudio（哪怕只是用 syntheticState() 这种不需要真素材的帮手），
    // 整个类都初始化失败（ExceptionInInitializerError）→ 那些"本来能在任何机器上跑"的用例
    // 也被一起拖红。现在把检查挪到**真正要用真素材**的那一刻（loaded 懒加载里）。
    private fun requireRealAsset() {
        require(file.isFile) {
            "找不到测试素材：${file.absolutePath}\n" +
                "把它放在工程目录、上一级目录，或者 用户主目录/音乐 下；" +
                "文件名必须是 ${file.name}\n" +
                "（不依赖真素材的用例请用 TestAudio.syntheticState()）"
        }
    }

    // 全曲 PCM（懒加载：只有真的用到才解码，也才检查素材在不在）
    val loaded: LoadedAudio by lazy { requireRealAsset(); loadAudio(file) }

    // 峰值金字塔（画波形用）
    val peaks: WaveformPeaks by lazy { WaveformPeaks.build(loaded.pcm, loaded.format.channels) }

    // 造一个"音频已就位"的状态（等价于 openAudio 跑完之后的样子的状态部分）
    fun state(): TunerState = TunerState().also { it.installAudio(loaded, peaks) }

    // ============================================================
    // 【syntheticState】造一个"音频已就位"的状态，但**不依赖任何外部素材**
    //
    // 【为什么要它】钢琴轨的几条端到端用例（烘轨 → 播放流里真的听到 → 导出 WAV → 改音高后失效重渲）
    // 需要的只是"一个有音频的工程"，并不关心音频里是什么（它们都会把伴奏静音，只听钢琴）。
    // 以前它们跟着 TestAudio.state() 一起依赖那个 400MB 的真实素材，于是在任何没放该素材的
    // 机器上**整条端到端链路都没人验**（实测 macOS 上就是 79 条失败里的一片）。
    // 现在改成"临时生成一段 3 秒的轻正弦 WAV"：跑得快（3 秒 vs 整首歌）、到处都能跑。
    // ============================================================
    fun syntheticState(seconds: Int = 3, sampleRate: Int = tuner.Constants.DEFAULT_SAMPLE_RATE): TunerState {
        val tmp = syntheticWav(seconds, sampleRate)
        val loaded = loadAudio(tmp)
        return TunerState().also {
            it.installAudio(loaded, WaveformPeaks.build(loaded.pcm, loaded.format.channels))
        }
    }

    // ============================================================
    // 【syntheticWav】临时生成一段轻正弦 WAV，返回文件本身。
    // 【为什么要单拎出来】有些用例要走**真实路径**：`TunerState.openAudio(路径)` → 解码 → 装状态
    // （比如 .rachel 导出/打开那几条 —— 状态必须知道"音频来源在哪"，才能把音频打进工程文件）。
    // 直接 installAudio 造出来的状态没有媒体来源，导出的 .rachel 会缺音频槽位。
    // ============================================================
    fun syntheticWav(seconds: Int = 3, sampleRate: Int = tuner.Constants.DEFAULT_SAMPLE_RATE): File {
        val frames = seconds * sampleRate
        val pcm = ShortArray(frames * 2)                    // 立体声 16bit
        for (i in 0 until frames) {                         // 220Hz 轻正弦（内容无所谓，只是"有声音"）
            val v = (kotlin.math.sin(2.0 * Math.PI * 220.0 * i / sampleRate) * 3000).toInt().toShort()
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }
        val tmp = File.createTempFile("synthetic-audio", ".wav")
        tmp.deleteOnExit()
        WavWriter.write(tmp, pcm, sampleRate, 2)             // 用工程自己的写 WAV（顺便也验了它）
        return tmp
    }
}
