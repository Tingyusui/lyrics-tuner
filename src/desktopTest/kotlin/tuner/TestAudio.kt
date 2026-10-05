// ============================================
// 【TestAudio.kt】测试共用的"只解码一次"的音频
//
// 【2026-10-05 用户决定："不要那个老测试了"】真实素材 四万秋中古汉语-f.flac 已从机器移走，
// 依赖它的 86 个用例全红（"找不到测试素材"）。从这一轮起**全套测试不再依赖任何真实素材**：
//   · 行为测试（点击/拖动/工程/导入/渲染/写入连续性）跟"音频里是什么歌"无关 ——
//     用【临时生成的合成音频】就能跑，到处可复现，任何机器 clone 下来全量可跑；
//   · "要真实音乐结构"的分段/铺稿/起音逻辑，由 AutoTuneTest 用**手工构造的起音序列**守着
//     （纯合成、零素材依赖），覆盖没有丢；
//   · 真 FLAC 解码链路由 ModLoadTest 继续覆盖（用户 Mods 目录里的 MOD 自带 FLAC，按需存在）。
//
// 为什么要共用一份：解码 + 建峰值金字塔是有成本的，几十个测试各来一遍又慢又容易在
// 长命 JVM 里互相卡（jflac 偶发卡住的历史坑）—— 解一次，之后每个测试只 installAudio 装状态。
// ============================================
package tuner

import java.io.File
import tuner.app.TunerState
import tuner.audio.LoadedAudio
import tuner.audio.WaveformPeaks
import tuner.audio.WavWriter
import tuner.audio.loadAudio

object TestAudio {

    // ============================================
    // 【合成音频的长度】180 秒：与真实素材同长 —— 既有的时间假设（100 秒定位、
    // 500 个轴铺到 164.7 秒、60 秒跳转）全部继续成立，谁都不用改。
    // 40kHz 立体声 16bit ≈ 29MB —— WAV 直读（不用解码）与建峰值金字塔都很快。
    // ============================================
    private const val SYNTH_SECONDS = 180

    // 全曲 PCM（懒加载：整个测试进程只生成/解码一次，所有用例共用同一份）
    val loaded: LoadedAudio by lazy { loadAudio(syntheticWav(SYNTH_SECONDS)) }

    // 峰值金字塔（画波形用）—— 同样只建一次
    val peaks: WaveformPeaks by lazy { WaveformPeaks.build(loaded.pcm, loaded.format.channels) }

    // 造一个"音频已就位"的状态（等价于 openAudio 跑完之后的样子的状态部分）
    fun state(): TunerState = TunerState().also { it.installAudio(loaded, peaks) }

    // ============================================================
    // 【syntheticState】造一个"音频已就位"的状态，但**不依赖任何外部素材**
    //
    // 【为什么要它】有些用例只需要"一个有音频的工程"且要短音频（快）：
    // 钢琴轨端到端（烘轨 → 播放 → 导出）、玻璃审计（渲染两次比像素）等 ——
    // 临时生成一段 3 秒的轻正弦 WAV，跑得快、到处都能跑。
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
    // （比如 .rachel 导出/打开、openAudio 异步链路那几条 —— 状态必须知道"音频来源在哪"）。
    // 直接 installAudio 造出来的状态没有媒体来源，导出的 .rachel 会缺音频槽位。
    // ============================================================
    fun syntheticWav(seconds: Int = 3, sampleRate: Int = tuner.Constants.DEFAULT_SAMPLE_RATE): File {
        val frames = seconds * sampleRate
        var sweepPhase = 0.0                                // 扫频的相位（逐样本累加，见下面的说明）
        val pcm = ShortArray(frames * 2)                    // 立体声 16bit
        for (i in 0 until frames) {
            // ============================================
            // 【谐波 + 扫频的合成音】220Hz 基频 + 440/880/1760 泛音 + 180~1800Hz 慢扫频：
            //   · 波形带要够高（概览条/细节波的青色带 > 10px，版式测试量得出）；
            //   · 谱面要**扫过整个音域**（纯正弦只有几条固定频率线，谱图只画几行细线，
            //     "画进了钢琴窗"那条审计量不出大片差异）—— 扫频让谱面随时间铺满钢琴窗；
            //   · 全部用 sin 叠加 + 相位累加（确定性：同参数两次生成的 PCM 逐采样一致）。
            // ============================================
            val t = i.toDouble() / sampleRate
            val envelope = 0.6 + 0.4 * kotlin.math.sin(2.0 * Math.PI * t / 8.0)   // 慢起伏（0.2~1.0，不静音）
            // 扫频：f(t) = 990 + 810·sin(2πt/30)（30 秒一个来回，180~1800Hz 盖住钢琴窗的音域）
            val sweepHz = 990.0 + 810.0 * kotlin.math.sin(2.0 * Math.PI * t / 30.0)
            sweepPhase += 2.0 * Math.PI * sweepHz / sampleRate
            val v0 = (kotlin.math.sin(2.0 * Math.PI * 220.0 * t) * 8000.0 +
                kotlin.math.sin(2.0 * Math.PI * 440.0 * t) * 4000.0 +
                kotlin.math.sin(2.0 * Math.PI * 880.0 * t) * 2000.0 +
                kotlin.math.sin(2.0 * Math.PI * 1760.0 * t) * 1000.0 +
                kotlin.math.sin(sweepPhase) * 5000.0) * envelope
            val v = (v0 * 1.2).toInt().coerceIn(-32000, 32000).toShort()   // 峰值约 ±27k（不削顶，coerceIn 兜底）
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }
        val tmp = File.createTempFile("synthetic-audio", ".wav")
        tmp.deleteOnExit()
        WavWriter.write(tmp, pcm, sampleRate, 2)             // 用工程自己的写 WAV（顺便也验了它）
        return tmp
    }
}
