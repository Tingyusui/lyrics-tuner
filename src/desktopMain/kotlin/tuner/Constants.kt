// 全局常量：所有"魔法数字"集中放这里，要调只改一处。
package tuner

import java.io.File

object Constants {
    // 启动时自动载入的素材（存在就载，不存在就空态等用户打开）。
    private const val DEFAULT_AUDIO_NAME = "四万秋中古汉语-f.flac"   // 默认素材文件名

    // ★ 绝不写绝对路径（以前写的是开发机的 /home/atlantis/...，换台机器必然失效）。相对查找：
    // ① 工作目录往上 3 层（开发时素材在上级；分发时和可执行文件同级）② 家目录的 音乐/Music/Downloads
    // ③ 都没有就返回"不存在"的路径 → 界面走空态引导。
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

    // "加载 MOD"的文件对话框起始目录：现在起始目录 = 上次选过的 MOD 的父目录，没有记录时才用这个函数找
    //（裸 JFileChooser 的起始目录由 Swing 决定，用户每次都要一层层点回 ~/Mods）。
    private val MOD_ROOT_NAMES = listOf("Mods", "mods")   // MOD 收容目录的常见名字（macOS 惯例首字母大写）

    // 纯函数才好单测（测试里造两个临时目录即可验证）。顺序：家目录 → 工作目录的 Mods/mods
    //（Linux 老布局把 1201/ 直接放在工程目录里）。都没有 = null。
    fun findModRoot(home: File, cwd: File): File? {   // 纯函数：MOD 收容目录（没有 = null）
        for (base in listOf(home, cwd)) {   // 先看家目录（用户下载后一般放这儿），再看工作目录
            for (name in MOD_ROOT_NAMES) {
                val candidate = File(base, name)
                if (candidate.isDirectory) return candidate
            }
        }
        return null
    }

    /** 真机上用这个：拿系统给的家目录/工作目录去问上面那个纯函数 */
    fun findModRoot(): File? = findModRoot(
        home = File(System.getProperty("user.home") ?: "."),
        cwd = File(System.getProperty("user.dir") ?: "."),
    )

    // 每次改动鼠标/键盘交互就 +1（启动日志会打）。需要它是因为 Compose Hot Reload 不替换 pointerInput 手势协程，
    // 用户常以为"改了没生效"——看日志版本号就能确认跑的是不是新代码。
    const val GESTURE_BUILD = 6

    // 没有谱图时钢琴窗可滚动的音高范围（C2~B7）；有谱图时改用 Spectrogram.pitchRange（约 43~96 = G2~C7），
    // 因为用户要求"钢琴窗直接不要 mel 谱图之外的部分"。
    val DEFAULT_PITCH_RANGE = 36..107

    // 以前 40000 散在 6 个文件里（UI 兜底、空工程、键盘换算、能力探测…），谁改一处别处就悄悄不一致；
    // 而"空态下的时间换算"依赖它，写死魔法数没人知道为什么是这个值。
    const val DEFAULT_SAMPLE_RATE = 40000   // 默认采样率（Hz）：没载入音频时的兜底值 + 空工程初值

    // ★ 这几个值**不是"启动时窗口的实际大小"**：启动即【最大化】（见 Main.kt）。它们的身份是
    // ① 设计基准（离屏渲染测试按它断言版式）② 还原尺寸 ③ 兜底尺寸（拿不到屏幕信息时）。
    // 不干脆写更大是因为屏幕尺寸运行时才知道：写死必然在有些机器上偏小、另一些上超出屏幕。
    const val WINDOW_WIDTH = 1920   // 设计基准/还原宽度（dp）；启动时实际是最大化，见上
    const val WINDOW_HEIGHT = 1080   // 设计基准/还原高度（dp）：给钢琴窗两个八度留够高度
    const val WINDOW_MIN_WIDTH = 1200   // 最小窗口宽（再小布局会挤坏）
    const val WINDOW_MIN_HEIGHT = 800   // 最小窗口高（字体放大后 720 已经不够摆）

    // 必须有它：启动即最大化后窗口不会超屏，但"还原/最小尺寸"是写死的 —— 在 1366×768 的笔记本上一还原
    // 就会得到比屏幕还大、标题栏够不着的窗口（只能强杀进程）。纯函数可单测；拿不到屏幕（<=0）就原样返回。
    fun fitToScreen(desired: Int, screen: Int): Int =   // 想要多大 + 屏幕工作区多大 → 实际能用多大
        if (screen <= 0) desired   // 屏幕信息拿不到（无图形环境）→ 原样用设计基准
        else desired.coerceAtMost(screen).coerceAtLeast(1)   // 否则夹进屏幕内，且至少保留 1dp（0/负数会连窗口都建不出来）

    const val SNAP_MS = 10L   // 打轴吸附粒度：10ms（所有时间都吸到这个网格上）

    const val DEFAULT_CHAR_MS = 300L   // 新建字帧（时间槽）的默认长度 300ms

    const val MIN_SPAN_MS = 8L   // 缩放下限对应的时长（一个像素最少代表 8ms，再放大没意义）

    const val MAX_DURATION_SECONDS = 30 * 60L   // 全曲 PCM 常驻内存，超 30 分钟直接拒绝（避免 OOM）

    const val TICK_MS = 16L   // UI 时钟间隔：16ms ≈ 60fps（播放线靠它推进）

    // ★ 微调步长用微秒定义是因为 0.5ms 不是整数毫秒，用 ms 存会变成 0；微秒是整数，换算成帧也精确。
    const val NUDGE_FINE_US = 500L        // Ctrl+←/→：0.5ms = 500 微秒
    const val NUDGE_COARSE_US = 10_000L   // Ctrl+Shift+←/→：10ms = 10000 微秒

    const val MAX_SEMITONE = 12   // 变调半音数上限 ±12（一个八度）

    // 这几条是"设计参考高度"（真正的高度由父级 weight 分配，见 TunerScreen）。
    const val OVERVIEW_HEIGHT = 56   // 整幅预览条的设计高度（dp；实际高度由父级 weight 分配）
    const val WAVEFORM_HEIGHT = 180   // 细节波形轨的设计高度（dp）
    const val PIANO_HEIGHT = 300   // 钢琴卷帘的设计高度（dp）：两个八度 24 行，一行约 12px
    const val KEYFRAME_HEIGHT = 70   // 变调关键帧轨的设计高度（dp）

    // 不该一上来就把 3 分钟全塞进一屏：那样 300ms 的字帧只有 2 像素宽、字形看不清，而且"没东西可平移"
    // 会被误认为滚轮坏了。30 秒下一个字帧约 12px，看得清也拖得动。
    const val INITIAL_VIEW_SECONDS = 30

    // ★ 必须跟着窗口宽一起改：时间轴像素宽 = 窗口宽 - 左歌词面板宽。以前写死 1440（整个窗口宽），
    // 初始视窗只覆盖全曲 82%，概览条的视口框永远盖不满 —— 看着像没对齐。
    const val INITIAL_TRACK_WIDTH = 1640   // 初始"整曲一屏"按这个像素宽算（= 窗口宽 1920 - 左歌词面板 280）

    // 波形轨顶部那条"刻针区"：在这条上点/拖只挪播放线、不建字帧（否则没法把播放线精确停在字帧正上方）。
    const val RULER_HEIGHT = 21   // 波形标尺带高度（dp）：点/拖这里只挪播放线，不建字帧

    // 帧是全工程的时间单位（Long，无浮点漂移）；40kHz 下 1ms = 40 帧。
    fun msToFrames(ms: Long, sampleRate: Int): Long = ms * sampleRate / 1000   // 毫秒 → 采样帧（全工程的时间单位是帧）

    // 0.5ms 这种"不到一毫秒"的步长必须走这里：先乘采样率再除以 1e6，整数运算不丢精度（40kHz 下 500us = 20 帧）。
    fun usToFrames(us: Long, sampleRate: Int): Long = us * sampleRate / 1_000_000
    fun framesToMs(frames: Long, sampleRate: Int): Long = frames * 1000 / sampleRate   // 采样帧 → 毫秒（只在显示时用）
}
