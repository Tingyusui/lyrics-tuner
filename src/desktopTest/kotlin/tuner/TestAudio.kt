// 测试共用的"只解码一次"的音频：180 秒 FLAC 解一次约 300ms + 建峰值金字塔，十来个测试共用
//（整套测试从 4 分 25 秒降到 26 秒），也避开了长命 JVM 里 jflac 偶发卡住。
// 解码只是"读文件得到 PCM"，与界面无关；端到端异步载入路径由 StateIntegrationTest/AudioIntegrationTest 守。
package tuner

import java.io.File
import tuner.audio.WavWriter
import tuner.app.TunerState
import tuner.audio.LoadedAudio
import tuner.audio.WaveformPeaks
import tuner.audio.loadAudio

object TestAudio {

    // 测试素材必须和程序运行时用**同一套**相对查找（Constants.DEFAULT_AUDIO）：这里以前写死开发机绝对路径，
    // 换台机器/换个用户名就整套报"文件不存在"，而"任何机器 clone 下来都能跑测试"正是全平台适配的要求。
    val file: File = tuner.Constants.DEFAULT_AUDIO

    // "找不到素材"不能放在 init 里：原来一进类就 require，害得只用 syntheticState() 的用例也
    // 跟着 ExceptionInInitializerError 一起红；现在挪到真正要用真素材的那一刻（loaded 懒加载）。
    private fun requireRealAsset() {
        require(file.isFile) {
            "找不到测试素材：${file.absolutePath}\n" +
                "把它放在工程目录、上一级目录，或者 用户主目录/音乐 下；" +
                "文件名必须是 ${file.name}\n" +
                "（不依赖真素材的用例请用 TestAudio.syntheticState()）"
        }
    }

    // 懒加载：真的用到才解码，也才检查素材在不在
    val loaded: LoadedAudio by lazy { requireRealAsset(); loadAudio(file) }

    val peaks: WaveformPeaks by lazy { WaveformPeaks.build(loaded.pcm, loaded.format.channels) }

    // 等价于 openAudio 跑完后的状态
    fun state(): TunerState = TunerState().also { it.installAudio(loaded, peaks) }

    // 不依赖任何外部素材的"音频已就位"状态：钢琴轨的端到端用例（烘轨 → 播放流里真的听到 → 导出 WAV
    // → 改音高后失效重渲）只需要"一个有音频的工程"，并不关心音频里是什么；以前它们跟着真素材一起依赖，
    // 在没放素材的机器上整条端到端链路都没人验。现在临时生成 3 秒轻正弦 WAV：跑得快、到处都能跑。
    fun syntheticState(seconds: Int = 3, sampleRate: Int = tuner.Constants.DEFAULT_SAMPLE_RATE): TunerState {
        val tmp = syntheticWav(seconds, sampleRate)
        val loaded = loadAudio(tmp)
        return TunerState().also {
            it.installAudio(loaded, WaveformPeaks.build(loaded.pcm, loaded.format.channels))
        }
    }

    // 临时生成一段轻正弦 WAV 并返回文件本身：有些用例必须走**真实路径**（`openAudio(路径)` → 解码），
    // 因为直接 installAudio 造出来的状态没有媒体来源，导出的 .rachel 会缺音频槽位。
    fun syntheticWav(seconds: Int = 3, sampleRate: Int = tuner.Constants.DEFAULT_SAMPLE_RATE): File {
        val frames = seconds * sampleRate
        val pcm = ShortArray(frames * 2)                    // 立体声 16bit
        for (i in 0 until frames) {                         // 220Hz 轻正弦：内容无所谓，只要"有声音"
            val v = (kotlin.math.sin(2.0 * Math.PI * 220.0 * i / sampleRate) * 3000).toInt().toShort()
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }
        val tmp = File.createTempFile("synthetic-audio", ".wav")
        tmp.deleteOnExit()
        WavWriter.write(tmp, pcm, sampleRate, 2)             // 顺便也验了工程自己的 WavWriter
        return tmp
    }
}
