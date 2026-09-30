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

    init {
        // 【早失败】素材找不到就直接报清楚（否则会在解码那一层抛一个难懂的异常）
        require(file.isFile) {
            "找不到测试素材：${file.absolutePath}\n" +
                "把它放在工程目录、上一级目录，或者 用户主目录/音乐 下；" +
                "文件名必须是 ${file.name}"
        }
    }

    // 全曲 PCM（懒加载：只有真的用到才解码）
    val loaded: LoadedAudio by lazy { loadAudio(file) }

    // 峰值金字塔（画波形用）
    val peaks: WaveformPeaks by lazy { WaveformPeaks.build(loaded.pcm, loaded.format.channels) }

    // 造一个"音频已就位"的状态（等价于 openAudio 跑完之后的样子的状态部分）
    fun state(): TunerState = TunerState().also { it.installAudio(loaded, peaks) }
}
