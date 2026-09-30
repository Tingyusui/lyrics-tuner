// ============================================
// 【Constants.kt】全局常量：所有"魔法数字"集中放这里，要调只改一处
// object = 单例类：全局只有一份，直接 Constants.xxx 用，不用 new
// ============================================
package tuner

import java.io.File

object Constants {
    // ============================================
    // 【默认音频】启动时自动载入的 FLAC（存在就载，不存在就空态等用户打开）
    // 验证环境事实：这个文件是 40000 Hz / 立体声 / 16bit / 180.28 秒
    //
    // 【为什么不能写绝对路径】这条以前写的是 /home/atlantis/...（开发机上的路径）：
    // 一到 Windows/macOS 就必然找不到文件（还会在不同用户名下失效）。
    // 全平台适配的重点就是"别把某一台机器的路径写进代码" —— 现在改成【相对查找】：
    //   ① 从"程序当前工作目录"开始，往上找 3 层（开发时从 lyrics-tuner/ 启动，
    //      素材在它的上一级；打包分发时素材可以和可执行文件同级）；
    //   ② 再找用户主目录下的 音乐 / Music / Downloads；
    //   ③ 都没有就返回一个"不存在"的路径 → 界面进入空态，提示用户自己打开音频。
    // File 会自动用当前系统的分隔符（/ 或 \），所以这里不需要判断系统。
    // ============================================
    private const val DEFAULT_AUDIO_NAME = "四万秋中古汉语-f.flac"   // 默认素材文件名

    private fun findDefaultAudio(): File {   // 相对查找默认素材：全平台通用，不写死绝对路径
        val name = DEFAULT_AUDIO_NAME
        val cwd = File(System.getProperty("user.dir") ?: ".")   // 当前工作目录
        var dir: File? = cwd   // 从工作目录开始
        repeat(3) {   // 往上找 3 层（项目根 / 工程目录 / 再上一级）
            if (dir != null) {
                val candidate = File(dir, name)
                if (candidate.isFile) return candidate
                dir = dir.parentFile
            }
        }
        val home = File(System.getProperty("user.home") ?: ".")   // 用户主目录
        for (sub in listOf("音乐", "Music", "Downloads", "下载")) {   // 常见的放素材的地方
            val candidate = File(File(home, sub), name)
            if (candidate.isFile) return candidate
        }
        return File(cwd, name)   // 都没有 → 返回不存在的路径，界面走空态引导
    }

    val DEFAULT_AUDIO: File = findDefaultAudio()   // 启动时自动载入的素材（找不到就空态等用户打开）

    // 【手势版本】每次改动鼠标/键盘交互就 +1 —— 启动日志会打出来。
    // 为什么需要它：Compose Hot Reload 不替换 pointerInput 手势协程，用户常以为"改了没生效"；
    // 看日志里的版本号就能确认跑的是不是新代码（当前：单击=无条件定位播放条）。
    // v5（2026-09-25）：手势从 WaveformView 解耦进 WaveformGestures.kt（用户要求"解耦一点"），
    //   Alt+按下与单击共用同一套判定（手抖成拖动时行为不变），语义与 v4 完全一致。
    const val GESTURE_BUILD = 5

    // 【默认音域】没有谱图时钢琴窗可滚动的音高范围（C2~B7）：够宽，不挡正常操作。
    // 有谱图时改用【谱图频段对应的音高范围】（Spectrogram.pitchRange，约 43~96 = G2~C7）——
    // 用户要求"钢琴窗直接不要 mel 谱图之外的部分"，所以那一段之外根本不滚过去。
    val DEFAULT_PITCH_RANGE = 36..107

    // 【默认采样率】40kHz：本工程素材、Gervill 离线渲染、空工程的统一采样率。
    // 为什么集中成一个常量：以前 40000 散在 6 个文件里（UI 兜底、空工程、键盘换算、能力探测…），
    // 谁改了一个别处就悄悄不一致；而且"空态下的时间换算"依赖它，写死魔法数没人知道为什么是这个值。
    const val DEFAULT_SAMPLE_RATE = 40000   // 默认采样率（Hz）：没载入音频时的兜底值 + 空工程初值

    // ============================================
    // 【窗口尺寸】用户要求："窗口大一些，让钢琴窗能显示两个八度，其余 UI 该拉伸拉伸"
    //   初始 1600x1000：比原来（1440x900）宽 160、高 100。
    //   为什么高要给到 1000：钢琴窗要【两个八度 = 24 行】都看得清，每行至少 12~13px，
    //   24 行就要 300px 上下；再加上波形/预览/关键帧/传输条/混音条/状态栏，
    //   900 高的窗口分下来钢琴窗只剩 200 出头，一行 8px，音名都挤在一起。
    //   最小 1200x800：比原来的 1100x720 也抬了一档，保证窗口拉到最小时钢琴窗仍有两行八度的余量。
    // ============================================
    const val WINDOW_WIDTH = 1920   // 初始窗口宽（dp）
    const val WINDOW_HEIGHT = 1080   // 初始窗口高（dp）：给钢琴窗两个八度留够高度
    const val WINDOW_MIN_WIDTH = 1200   // 最小窗口宽（再小布局会挤坏）
    const val WINDOW_MIN_HEIGHT = 800   // 最小窗口高（字体放大后 720 已经不够摆）

    // 【吸附网格】鼠标点击/键盘微调对齐到 10ms（40kHz 下 400 帧）
    const val SNAP_MS = 10L   // 打轴吸附粒度：10ms（所有时间都吸到这个网格上）

    // 【默认时长】波形上 Alt+左键建字帧时默认 300ms 长（新手一次建一个音的音长）
    const val DEFAULT_CHAR_MS = 300L   // 新建字帧（时间槽）的默认长度 300ms

    // 【缩放界限】最细 8ms/像素（逐波形级），最粗 = 整曲一屏
    const val MIN_SPAN_MS = 8L   // 缩放下限对应的时长（一个像素最少代表 8ms，再放大没意义）

    // 【内存上限】超过 30 分钟的音频直接拒绝载入（全曲 PCM 常驻内存）
    const val MAX_DURATION_SECONDS = 30 * 60L   // 全曲 PCM 常驻内存，超 30 分钟直接拒绝（避免 OOM）

    // 【时钟】UI 每 16ms（约 60fps）读一次播放位置并推进播放线
    const val TICK_MS = 16L   // UI 时钟间隔：16ms ≈ 60fps（播放线靠它推进）

    // 【微调】←/→ 键每次微调 10ms，按住 Shift 更精细 1ms；长按靠 KeyEvent 重复
    // 【微调步长】用户定的（2026-09-24）：
    //   Ctrl+←/→      = 0.5ms（听感上"几乎不动"，用来把字帧对齐到齿音/爆破点上）
    //   Ctrl+Shift+←/→ = 10ms（粗调，长按连发时走得快）
    // 【为什么用微秒定义】0.5ms 不是整数毫秒，用 ms 存会变成 0；微秒是整数，换算成帧也精确。
    const val NUDGE_FINE_US = 500L        // Ctrl+←/→：0.5ms = 500 微秒
    const val NUDGE_COARSE_US = 10_000L   // Ctrl+Shift+←/→：10ms = 10000 微秒

    // 【变调】半音范围夹取到 ±12
    const val MAX_SEMITONE = 12   // 变调半音数上限 ±12（一个八度）

    // 【轨道高度】dp（Design Pixel，Compose 的长度单位）
    // 注：这几条现在是"设计参考高度"（真正的分配由父级 weight 决定，见 TunerScreen），
    // 数值跟着"字体 +2px、窗口变大"一起上调了一档。
    const val OVERVIEW_HEIGHT = 56   // 整幅预览条的设计高度（dp；实际高度由父级 weight 分配）
    const val WAVEFORM_HEIGHT = 180   // 细节波形轨的设计高度（dp）
    const val PIANO_HEIGHT = 300   // 钢琴卷帘的设计高度（dp）：两个八度 24 行，一行约 12px
    const val KEYFRAME_HEIGHT = 70   // 变调关键帧轨的设计高度（dp）

    // 【初始显示多少秒】打轴时不该一上来就把 3 分钟全塞进一屏：
    // 那样一个 300ms 的字帧只有 2 像素宽，字形根本看不清，而且"没东西可平移"
    // → 滚轮会被误认为坏了。30 秒下一个字帧约 12px，看得清也拖得动。
    const val INITIAL_VIEW_SECONDS = 30

    // 【初始视窗宽度】px：载入时按"整曲一屏"设初始缩放。
    // 为什么要给常量：时间轴的像素宽度是"窗口宽 - 左歌词面板"，
    // 以前这里写死 1440（整个窗口宽），结果初始视窗只覆盖全曲的 82%，
    // 概览条的视口框也就永远盖不满 —— 看着像没对齐
    // 【跟着窗口一起改】窗口 1600、左歌词面板 280 → 轨道区约 1320，这里就写 1320
    const val INITIAL_TRACK_WIDTH = 1640   // 初始"整曲一屏"按这个像素宽算（= 窗口宽 1920 - 左歌词面板 280；窗口加大要跟着改）

    // 【波形标尺高度】dp：波形轨顶部那条"刻针区"，
    // 在这条上点/拖只挪播放线、不建字帧（否则没法把播放线精确停在字帧正上方）
    // 字体放大后标尺也抬高一点，否则刻度数字顶到边
    const val RULER_HEIGHT = 21   // 波形标尺带高度（dp）：点/拖这里只挪播放线，不建字帧

    // 【ms <-> 帧】40kHz 下 1ms = 40 帧；帧是全工程的时间单位（Long，无浮点漂移）
    fun msToFrames(ms: Long, sampleRate: Int): Long = ms * sampleRate / 1000   // 毫秒 → 采样帧（全工程的时间单位是帧）

    // 【微秒 → 帧】0.5ms 这种"不到一毫秒"的步长必须走这里：
    // 先乘采样率再除以 1e6，整数运算不丢精度（40kHz 下 500us = 20 帧，正好）
    fun usToFrames(us: Long, sampleRate: Int): Long = us * sampleRate / 1_000_000
    fun framesToMs(frames: Long, sampleRate: Int): Long = frames * 1000 / sampleRate   // 采样帧 → 毫秒（只在显示时用）
}
