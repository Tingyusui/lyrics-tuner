// ============================================
// 【AudioPlayer.kt】播放引擎：SourceDataLine 写 PCM + 自己算播放时钟
// 两个本机实测事实决定这里的写法：
//   ① line.getLongFramePosition() 播放中长时间不动 → 播放时钟必须自己算
//   ② write() 会按实时速度阻塞（2 秒数据写了 1963ms）→ 写线程天然"节拍器"
// ============================================
package tuner.audio

import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.AudioSystem
import kotlin.math.min
import kotlin.math.roundToLong

// ============================================
// 【AudioPlayer】一个音频一个实例
// 线程模型：UI 线程只改状态（play/pause/seek），写线程在后台循环写数据
// @Volatile = 告诉 JVM 这个变量会被多线程同时读写，每次都读内存最新值
// ============================================
class AudioPlayer(private val audio: LoadedAudio) {

    // 【输出线】Java Sound 的播放通道；null = 打不开（静音时钟模式）
    private var line: SourceDataLine? = null   // 输出线（Java Sound 的播放通道）；null = 打不开

    // 【静音模式】本机没有物理声卡时 = true：时钟照跑，不出声（功能不残）
    var silentMode: Boolean = false   // 静音时钟模式：没有声卡时时钟照跑，只是不出声
        private set

    // ============================================
    // 【输出线实况】给状态栏显示用：采样率 / 位深 / 声道 / 缓冲毫秒
    // 为什么要显示：Java Sound 报的是"请求的格式"，而系统混音器可能在后面
    // 做重采样（本机实测设备跑 48kHz，素材是 40kHz，中间就有一层转换）。
    // 排查音质问题时，这两个数字能直接告出"问题在软件还是在系统那一层"。
    // ============================================
    val lineInfo: String   // 给状态栏显示的输出线实况
        get() {   // 每次读时现算
            val l = line ?: return "静音时钟"         // 没有输出线 = 静音时钟模式
            val f = l.format   // 输出线的真实格式
            // 缓冲多少毫秒：缓冲字节 / 每帧字节 = 帧数，再除以采样率
            val bufMs = if (f.frameRate > 0) (l.bufferSize / f.frameSize) * 1000 / f.frameRate.toInt() else 0   // 缓冲多少毫秒 = 缓冲字节 / 每帧字节 / 帧率
            return "${f.sampleRate.toInt()}Hz/${f.sampleSizeInBits}bit×${f.channels} · 缓冲${bufMs}ms"   // 如 "40000Hz/16bit×2 · 缓冲93ms"
        }

    // 【播放状态】playing = 是否在播；UI 每 16ms 读一次位置推进播放线
    @Volatile var playing: Boolean = false   // 是否在播（@Volatile：多线程读写要每次都读内存最新值）
        private set

    // 【倍速】0.5 / 0.75 / 1.0（线性插值重采样：变速同时变调，与手稿"0.5x"口径一致）
    @Volatile var speed: Float = 1.0f   // 倍速 0.5 / 0.75 / 1.0

    // ============================================
    // 【音量与静音】用户要求："钢琴和字帧分别的音量调节，还能分开控制静音"
    // 这里的 volume/muted 是【字帧/伴奏】那条线（波形+已打轴的伴奏是同一路输出线）。
    //
    // 【为什么音量用"缩放采样值"实现，而不用 FloatControl 的 MASTER_GAIN】
    //   Java Sound 的增益控制要走混音器，Windows/macOS/Linux 三平台的混音器
    //   对 MASTER_GAIN 的支持参差不齐（有的直接抛 IllegalArgumentException）；
    //   而"把采样值乘一个系数"是纯数学，在哪个平台都一样 —— 跨平台适配选它。
    //
    // 【为什么静音不是"不写数据"】输出线的 write() 同时是节拍器（缓冲满才阻塞）。
    //   静音时如果干脆不写，缓冲会被掏空，恢复音量时会咔哒一声、节拍也乱。
    //   所以静音 = 照常写数据，只是把采样值乘 0（写进去的是数字零 = 真静音）。
    // ============================================
    // @JvmName 加在 setter 上，避开和下面的 fun setVolume(F) 的 JVM 签名冲突
    @Volatile var volume: Float = 1.0f   // 音量 0~1（写数据时按比例缩放采样值）
        @JvmName("setVolumeProperty") set
    @Volatile var muted: Boolean = false   // 静音开关（照常写数据，只是采样值乘 0）
        @JvmName("setMutedProperty") set

    // 【设音量】夹在 0~1；非法值（负数/超 1/NaN/Infinity）一律拒绝，别让脏数据进来
    fun setVolume(v: Float) {   // 设音量（0~1）
        volume = if (v.isNaN() || v.isInfinite()) volume else v.coerceIn(0f, 1f)
    }

    // 【设静音】true = 静音（写零数据）；false = 恢复
    fun setMuted(m: Boolean) {   // 设静音
        muted = m
    }

    // 【播放位置】当前播放到第几帧（源帧域）；UI 线程读，写线程写
    @Volatile var positionFrames: Long = 0L   // 当前播放位置（源帧域）；UI 线程读、写线程写
        private set

    // 【写线程】daemon = 主程序退出时它自动跟着死，不会卡住进程
    private var writerThread: Thread? = null   // 写线程（daemon：主程序退出它自动跟着死）

    // 【锚点】播放起点：posAtStart = 开始播放时在第几帧，nanosAtStart = 当时的时间戳
    // 播放时钟 = posAtStart + (现在 - nanosAtStart) × 采样率 × 倍速
    @Volatile private var posAtStart: Long = 0L   // 播放起点：开始播时在第几帧
    @Volatile private var nanosAtStart: Long = 0L   // 播放起点：当时的 System.nanoTime()

    // 【写线程已接收帧数】write() 实际收下的帧数（播放位置的"上限夹取"用）
    @Volatile private var writtenFrames: Long = 0L   // 已经写出去的帧数（播放位置的上限夹取用）

    // ============================================
    // 【内容游标】下一个要写出去的源帧
    // 这是播放内容正确性的核心：写出去多少，游标就往前走多少，
    // 绝不重复、绝不回退（重复 = 失真，回退 = 倒带）。
    // 播放位置（positionFrames）另算，那是给界面画播放线用的。
    // ============================================
    @Volatile private var nextSrcFrame: Long = 0L   // 【内容游标】下一个要写的源帧（绝不重复绝不回退）

    // ============================================
    // 【烘焙好的钢琴轨】离线渲染出来的单声道 PCM（第 0 个采样 = 曲子的第 0 帧）
    //
    // 【为什么要它】钢琴声原来是"实时 MIDI"（Gervill 走它自己那条输出线），
    // 和我们这条伴奏输出线是【两条独立的音频流】—— 相对时序由系统混音器决定，
    // 拿不到也测不准，所以"播放线经过音符就发声"做不到（用户提的就是这个问题）。
    // 现在把钢琴【离线渲染】成 PCM，直接在本函数里和伴奏相加：
    // 两者是同一路音频里相邻的采样，对齐误差 = 0 个采样。
    // 这就是 DAW 里的 freeze / bounce（冻结/烘轨）思路。
    //
    // null = 还没渲染好（这时由 TunerState 走实时 MIDI 兜底，功能不残）
    // ============================================
    @Volatile internal var pianoTrack: ShortArray? = null

    // 【钢琴音量/静音】烘焙模式下由这里生效（实时模式下由 NoteSynth 的 CC7/setMute 生效）
    @Volatile private var pianoVolume: Float = 1f
    @Volatile private var pianoMuted: Boolean = false

    // 【写锁】"渲染+写出"与"flush+重定位"互斥：跳转时不许有上一段的残余块落进缓冲区
    private val writeLock = Any()   // 写锁：让"渲染+写出"与"flush+重定位"互斥

    // 【写日志】只有测试会打开：把每次真正写出去的源帧区间记下来，
    // 用来断言"内容严格连续、不重复不跳帧"。正常运行零开销。
    @Volatile internal var recordWrites: Boolean = false   // 测试用：打开就把每次写出的区间记进 writeLog
    internal val writeLog = java.util.Collections.synchronizedList(mutableListOf<LongRange>())   // 写日志（只测试用，正常运行零开销）

    private val frameRate: Float = audio.format.frameRate       // 采样率（40000）
    private val frameSize: Int = audio.format.frameSize         // 一帧字节数（立体声 16bit = 4）
    private val chunkFrames = 1024                              // 每次写 1024 帧（约 25ms）

    // ============================================
    // 【init】开输出线 + 起写线程
    // 本机无物理声卡时 AudioSystem.getSourceDataLine 也可能打开成功
    // （ALSA default 设备），但保险起见：任何失败都转静音时钟模式
    // ============================================
    init {   // 构造：开输出线 + 起写线程
        try {   // 开线可能失败（没设备），失败就静音时钟
            val l = AudioSystem.getSourceDataLine(audio.format)   // 要一条和源格式一样的输出线
            l.open(audio.format, chunkFrames * frameSize * 4)   // 缓冲 4 块（约 100ms）
            l.start()   // 开始播放（线一开就可以写数据了）
            line = l   // 成功
        } catch (e: Exception) {   // 开不了 → 静音时钟模式
            // 开不了输出线 → 静音时钟：功能不残，只是不出声
            silentMode = true   // 标记静音时钟
            line = null   // 没有输出线
        }
        // 写线程：不管有没有输出线都跑（静音模式下只推进时钟，不写数据）
        writerThread = Thread({ writerLoop() }, "audio-writer").apply {   // 起写线程
            isDaemon = true     // daemon 线程不阻止 JVM 退出
            start()   // 启动
        }
    }

    // ============================================
    // 【writerLoop】写线程主循环：等播放指令 → 按实时速度写数据
    // ============================================
    private fun writerLoop() {   // 写线程主循环
        while (true) {   // 一直跑
            // 【等待】没在播就小睡 10ms，省 CPU（忙等会吃满一个核）
            if (!playing) {   // 没在播就小睡，省 CPU（忙等会吃满一个核）
                Thread.sleep(10)   // 没在播：小睡 10ms
                continue   // 回到循环开头
            }
            val l = line   // 取当前输出线
            // 【静音模式】没有输出线：只按实时推时钟，睡一块的时间
            if (l == null) {   // 静音模式：按实时睡一块的时间，推时钟
                val sleepMs = (chunkFrames / frameRate * 1000 / speed).roundToLong()   // 写一块本来要多久
                Thread.sleep(sleepMs.coerceAtLeast(1))   // 至少睡 1ms
                positionFrames = clockFrames()   // 位置按时钟走
                nextSrcFrame = positionFrames      // 游标跟着时钟走，切回有输出线时不跳
                continue   // 回到循环开头
            }

            // ============================================
            // 【算这一块要写的源帧区间】—— 内容驱动，不是时钟驱动！
            // ⚠️ 这里原来写的是 `val startSrc = clockFrames()`，是个严重 bug：
            //    write() 只在输出缓冲区满时才阻塞。缓冲区有空间时它立刻返回，
            //    而墙钟几乎没走，于是同一段源帧被反复写进去 —— 缓冲区里塞进 4 份
            //    开头 25ms 的音频，一按播放/一跳转就是一阵刺耳的"嗡嗡"失真。
            //    内容位置必须由"我已经写了多少"决定（nextSrcFrame 游标），
            //    墙钟只用来算界面上的播放线位置。
            //
            // 【为什么要加锁】play()/seek() 里的 flush() 会把输出缓冲区清空。
            //    如果那一刻写线程正卡在 write() 里，它手上那块"上一段"的残余数据
            //    会在清空之后落进缓冲区 —— 跳转后先响 25ms 旧音频。
            //    让"渲染+写出"与"flush+重定位"互斥，这个竞态就没了。
            // ============================================
            synchronized(writeLock) {   // 拿锁：这一段不许被 play/seek 的 flush 打断
                // 拿锁期间可能刚被 pause()：重新确认一次状态，避免白写一块
                if (!playing) continue   // 拿锁期间可能刚被暂停，重新确认

                val startSrc = nextSrcFrame   // 【关键】内容位置由游标决定，不是墙钟
                if (startSrc >= audio.frames) {   // 已经到曲尾
                    // 播到末尾：自动停，位置停在总帧数
                    positionFrames = audio.frames   // 位置停在末尾
                    playing = false   // 自动停
                    continue   // 回到循环开头
                }
                // 源帧区间 = [startSrc, startSrc + 块帧数 × 倍速)
                val srcCount = (chunkFrames * speed).roundToLong().coerceAtLeast(1)   // 这一块要消耗多少源帧（变速时 ≠ 输出帧数）

                // 【渲染这一块】speed==1 直接拷；否则线性插值重采样
                val out = renderChunk(startSrc, srcCount, chunkFrames)   // 渲染成字节

                // 【写出去】write() 在缓冲区满时按实时速度阻塞 —— 节拍器在这一步
                // 返回值 = 实际收下的字节数（正常 = out.size）
                val accepted = l.write(out, 0, out.size)   // 写出去；缓冲满时这一步阻塞 = 实时节拍器
                val writtenOut = accepted / frameSize   // 实际写出去的帧数
                writtenFrames += writtenOut   // 累计

                // 【推进游标】按"实际写出去的输出帧数"折算成源帧推进：
                //   变速时 1 个输出帧只消耗 speed 个源帧，
                //   所以 advance = writtenOut × srcCount / chunkFrames
                //   （speed=1 时就是 writtenOut，严格连续；speed=0.5 时是 writtenOut/2）
                nextSrcFrame = startSrc + writtenOut.toLong() * srcCount / chunkFrames   // 游标按"实际写出去的帧数"折算成源帧推进
                if (recordWrites) writeLog.add(startSrc until nextSrcFrame)   // 测试用记录
            }

            // 【推进播放线】以"写出去的帧数"为准（防写线程被卡时时钟飞了）
            // 两道保护（都是单测逼出来的）：
            //   ① 只有还在播时才更新 —— 否则 pause() 刚冻住的位置会被这里改掉
            //   ② 单调不回退 —— pause() 和写线程有竞态：写线程可能已经通过了 playing
            //      检查，紧接着 pause() 冻好位置，然后这个"过期的小值"覆盖冻结值。
            //      实测这个竞态会让播放线在暂停瞬间向后跳 1500 多帧。
            if (playing) {   // 只有还在播时才更新播放线
                val next = min(clockFrames(), posAtStart + writtenFrames - bufferFrames())   // 取"墙钟"和"已写帧数"的较小值
                if (next > positionFrames) positionFrames = next   // 单调不回退（防暂停瞬间被拉回去）
            }
        }
    }

    // ============================================
    // 【renderChunk】把源帧区间 [startSrc, startSrc+srcCount) 渲染成 chunkFrames 帧输出
    // speed == 1：直接拷 PCM
    // speed != 1：线性插值（第 i 个输出帧 = 源里第 startSrc + i×speed 帧附近的插值）
    //   插值 = 两个相邻采样按距离加权平均（变速同时变调就是这个原理）
    // 音量：采样值 × volume（0~1）
    // ============================================
    internal fun renderChunk(startSrc: Long, srcCount: Long, outFrames: Int): ByteArray {   // 把源帧区间渲染成字节流（speed==1 原样拷；否则线性插值）
        val ch = audio.format.channels                  // 声道数（2 = 立体声）
        val out = ByteArray(outFrames * frameSize)      // 输出字节数 = 输出帧数 × 每帧字节
        // 音量夹在 0~1；静音 = 乘 0（照常写零数据，节拍不乱 —— 见上面 volume 的注释）
        val vol = if (muted) 0f else volume.coerceIn(0f, 1f)
        // 【钢琴轨】同样按"输出帧 ↔ 源帧"的映射取样：变速时钢琴跟着一起变（这是对的：
        // 0.5 倍速听整首歌，钢琴当然也要慢一半，而且音高一起降 —— 磁带机的效果）
        val pno = pianoTrack                                    // 取一次快照（可能在另一个线程被换掉）
        val pnoVol = if (pianoMuted) 0f else pianoVolume.coerceIn(0f, 1f)
        for (i in 0 until outFrames) {   // 逐输出帧
            // 输出第 i 帧对应源里的浮点位置
            val srcPos = startSrc + i.toDouble() * srcCount / outFrames   // 输出第 i 帧对应源里的浮点位置
            val i0 = srcPos.toLong()                       // 左邻帧
            val frac = (srcPos - i0).toFloat()             // 距左邻帧的比例（0~1）
            for (c in 0 until ch) {   // 逐声道
                val s0 = sampleAt(i0, c)                   // 左邻采样
                val s1 = sampleAt(i0 + 1, c)               // 右邻采样
                // 线性插值：s0×(1-frac) + s1×frac
                var v = (s0 * (1 - frac) + s1 * frac) * vol   // 线性插值 + 音量缩放
                // ============================================
                // 【混入烘焙钢琴轨】★ 采样级对齐的关键就这一行
                // 钢琴和伴奏用的是同一个 srcPos（同一个源帧位置），所以"播放线到哪一帧，
                // 钢琴就响到哪一帧"——不是"小误差"，是零误差（同一路音频里的同一个采样）。
                // ============================================
                if (pno != null && pnoVol > 0f && i0 >= 0) {
                    val p0 = if (i0 < pno.size) pno[i0.toInt()].toFloat() else 0f              // 左邻钢琴采样
                    val p1 = if (i0 + 1 < pno.size) pno[(i0 + 1).toInt()].toFloat() else 0f    // 右邻钢琴采样
                    v += (p0 * (1 - frac) + p1 * frac) * pnoVol                                // 线性插值 + 钢琴音量
                }
                // float → 16bit 小端字节（clamp 防溢出）
                val clamped = v.coerceIn(Short.MIN_VALUE.toFloat(), Short.MAX_VALUE.toFloat())   // 夹到 16bit 范围再取整（防溢出爆音）
                    .roundToLong().toInt().toShort()
                val bi = (i * frameSize) + c * 2   // 写到字节流的哪个位置（交错排列）
                out[bi] = (clamped.toInt() and 0xFF).toByte()          // 低字节
                out[bi + 1] = ((clamped.toInt() shr 8) and 0xFF).toByte() // 高字节
            }
        }
        return out   // 返回字节
    }

    // 【sampleAt】取第 frame 帧第 channel 声道的采样值（越界返回 0 = 静音）
    private fun sampleAt(frame: Long, channel: Int): Float {   // 取某个源帧某个声道的采样值
        val idx = frame * audio.format.channels + channel   // 交错数组里的下标 = 帧号 × 声道数 + 声道
        if (frame < 0 || idx >= audio.pcm.size) return 0f   // 越界返回静音
        return audio.pcm[idx.toInt()].toFloat()   // 转 Float
    }

    // ============================================
    // 【clockFrames】播放时钟（核心）：锚点帧 + 经过时间 × 采样率 × 倍速
    // System.nanoTime() = 单调时钟（不受系统改时间影响），纳秒精度
    // ============================================
    private fun clockFrames(): Long {   // 播放时钟：锚点帧 + 经过时间 × 采样率 × 倍速
        if (!playing) return positionFrames   // 没在播就返回冻结值
        val elapsedNanos = System.nanoTime() - nanosAtStart   // 从锚点到现在过了多少纳秒
        return posAtStart + (elapsedNanos * 1.0e-9 * frameRate * speed).roundToLong()   // 换算成帧（nanoTime 是单调时钟，不受系统改时间影响）
    }

    // ============================================
    // 【装上/卸下钢琴轨】渲染完成后由 TunerState 调（渲染在后台线程做，装的时候要线程安全）
    // 传 null = 卸下（编辑之后钢琴轨失效，先回到实时 MIDI 兜底）
    // ============================================
    fun setPianoTrack(pcm: ShortArray?) {   // 装上烘焙好的钢琴轨（null = 卸下，回退实时 MIDI）
        synchronized(writeLock) { pianoTrack = pcm }   // 和写线程互斥：不许写到一半被换掉
    }

    /** 当前有没有可用的烘焙钢琴轨（测试与状态栏用） */
    val hasPianoTrack: Boolean get() = pianoTrack != null

    fun setPianoVolume(v: Float) {   // 钢琴音量（0~1）
        pianoVolume = if (v.isFinite()) v.coerceIn(0f, 1f) else 1f   // NaN/越界都夹回合法值
    }

    fun setPianoMuted(m: Boolean) {   // 钢琴静音
        pianoMuted = m
    }

    // 【bufferFrames】输出线缓冲里还没播出去的帧数（夹取上限用）
    private fun bufferFrames(): Long = line?.bufferSize?.toLong()?.div(frameSize) ?: 0L   // 输出线缓冲里还没播出去的帧数

    // ============================================
    // 【play】从 fromFrame 开始播
    // ============================================
    fun play(fromFrame: Long) {   // 从 fromFrame 开始播
        // 拿写锁：保证"重定位 + 清空缓冲"不会和写线程正在写的块交叉
        synchronized(writeLock) {   // 拿写锁：重定位 + 清空缓冲不许和写线程交叉
            posAtStart = fromFrame.coerceIn(0L, audio.frames)   // 起点夹进合法范围
            positionFrames = posAtStart   // 显示位置同步
            nextSrcFrame = posAtStart      // 内容游标回到起点（否则会接着上次的位置写）
            nanosAtStart = System.nanoTime()            // 重新锚定墙钟（时钟从这里重新起算）
            writtenFrames = 0   // 已写帧数归零
            if (recordWrites) writeLog.clear()          // 测试用：清写日志
            val l = line   // 取输出线
            if (l != null) {   // 有输出线才 flush
                l.flush()       // 丢掉缓冲里旧数据（否则旧数据先播）
                l.start()   // 确保线是启动状态
            }
            playing = true   // 置为播放中
        }
    }

    // 【pause】暂停：冻结时钟在当前位置
    fun pause() {   // 暂停：冻结时钟在当前位置
        if (playing) {   // 只在播放中才有意义
            // 先把墙钟位置算出来再关闸：关闸后再算会拿到已经不动的位置
            val frozen = clockFrames()   // 先按墙钟算好位置（关闸后就拿不到了）
            playing = false         // 关闸 → 写线程不再推进位置（配合回退保护）
            positionFrames = frozen // 冻在这个位置
        }
        // flush 要和写线程互斥：否则可能把"暂停瞬间正在写的那一块"之外的数据留下
        synchronized(writeLock) { line?.flush() }   // 清空缓冲（和写线程互斥）
    }

    // 【seek】拖动播放线：停 → 改位置 → 若在播则从新位置重启
    fun seek(frame: Long) {   // 跳转：停 → 改位置 → 若在播则从新位置重启
        val wasPlaying = playing   // 记住原来在不在播
        playing = false                                // 先停（拖动时不要继续写）
        val f = frame.coerceIn(0L, audio.frames)       // 目标位置夹回合法范围
        positionFrames = f   // 显示位置立刻跟上
        if (wasPlaying) play(f)                        // 刚才在播 → 从新位置继续
    }

    // 【close】释放输出线（切歌/退出时调）
    fun close() {   // 释放输出线（切歌/退出时调）
        playing = false                                 // 先停
        try { line?.drain() } catch (_: Exception) {}   // drain = 把缓冲里剩下的播完再关
        try { line?.close() } catch (_: Exception) {}   // 释放设备
        line = null                                     // 置空（静音时钟模式从此生效）
    }
}
