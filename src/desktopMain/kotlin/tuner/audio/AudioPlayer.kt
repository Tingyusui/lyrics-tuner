// 播放引擎：SourceDataLine 写 PCM + 自己算播放时钟。
// line.getLongFramePosition() 播放中长时间不动（时钟必须自己算）；write() 按实时速度阻塞（实测 2 秒数据写了 1963ms）
// → 写线程天然就是节拍器。UI 线程只改状态（play/pause/seek），写线程在后台循环写数据。
package tuner.audio

import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.AudioSystem
import kotlin.math.min
import kotlin.math.roundToLong

class AudioPlayer(private val audio: LoadedAudio) {

    private var line: SourceDataLine? = null   // 输出线；null = 打不开

    var silentMode: Boolean = false   // 没有声卡时 = true：时钟照跑，不出声（功能不残）
        private set

    /** 状态栏显示的输出线实况。Java Sound 报的是"请求的格式"，系统混音器可能在后面重采样
     *  （本机实测设备跑 48kHz、素材 40kHz），这两个数字能直接告出问题在软件还是在系统那一层。 */
    val lineInfo: String
        get() {
            val l = line ?: return "静音时钟"
            val f = l.format
            val bufMs = if (f.frameRate > 0) (l.bufferSize / f.frameSize) * 1000 / f.frameRate.toInt() else 0
            return "${f.sampleRate.toInt()}Hz/${f.sampleSizeInBits}bit×${f.channels} · 缓冲${bufMs}ms"
        }

    @Volatile var playing: Boolean = false
        private set

    @Volatile var speed: Float = 1.0f   // 线性插值重采样 = 变速同时变调（与手稿"0.5x"口径一致）

    // 音量不做 FloatControl.MASTER_GAIN：三平台混音器对它的支持参差不齐（有的直接抛 IllegalArgumentException），
    // "采样值乘一个系数"则哪个平台都一样。静音也不是"不写数据"：write() 同时是节拍器，不写会掏空缓冲、恢复音量时咔哒一声。
    // @JvmName 避开和下面的 fun setVolume(F) 的 JVM 签名冲突。
    @Volatile var volume: Float = 1.0f
        @JvmName("setVolumeProperty") set
    @Volatile var muted: Boolean = false
        @JvmName("setMutedProperty") set

    fun setVolume(v: Float) {   // 非法值（负数/超 1/NaN/Infinity）一律拒绝，别让脏数据进来
        volume = if (v.isNaN() || v.isInfinite()) volume else v.coerceIn(0f, 1f)
    }

    fun setMuted(m: Boolean) {
        muted = m
    }

    @Volatile var positionFrames: Long = 0L   // 当前播放位置（源帧域）；UI 线程读、写线程写
        private set

    private var writerThread: Thread? = null   // daemon：主程序退出它自动跟着死

    // 播放时钟 = posAtStart + (现在 - nanosAtStart) × 采样率 × 倍速。
    @Volatile private var posAtStart: Long = 0L
    @Volatile private var nanosAtStart: Long = 0L
    @Volatile private var writtenFrames: Long = 0L   // 已写出去的帧数（播放位置的上限夹取用）

    // ★ 内容正确性的核心：写出去多少游标就往前走多少，绝不重复（失真）绝不回退（倒带）。
    // positionFrames 是另算的，那只给界面画播放线用。
    @Volatile private var nextSrcFrame: Long = 0L

    // 钢琴原来是实时 MIDI（Gervill 自己的输出线），和伴奏是两条独立音频流，相对时序由系统混音器决定、拿不到也测不准。
    // 离线渲染成 PCM 后与伴奏相加：同一路音频里相邻的采样，对齐误差 = 0 个采样（DAW 的 freeze/bounce 思路）。
    @Volatile internal var pianoTrack: ShortArray? = null   // null = 还没渲染好，由实时 MIDI 兜底
    @Volatile private var pianoVolume: Float = 1f           // 烘焙模式下由这里生效（实时模式由 NoteSynth 的 CC7/setMute）
    @Volatile private var pianoMuted: Boolean = false

    // 跳转时不许有上一段的残余块落进缓冲区，所以"渲染+写出"与"flush+重定位"必须互斥。
    private val writeLock = Any()

    @Volatile internal var recordWrites: Boolean = false   // 测试用：打开就把每次写出的区间记进 writeLog（正常运行零开销）
    internal val writeLog = java.util.Collections.synchronizedList(mutableListOf<LongRange>())

    private val frameRate: Float = audio.format.frameRate       // 采样率（40000）
    private val frameSize: Int = audio.format.frameSize         // 一帧字节数（立体声 16bit = 4）
    private val chunkFrames = 1024                              // 每次写 1024 帧（约 25ms）

    // 本机无物理声卡时 getSourceDataLine 也可能"打开成功"（ALSA default 设备），但保险起见任何失败都转静音时钟。
    init {
        try {
            val l = AudioSystem.getSourceDataLine(audio.format)
            l.open(audio.format, chunkFrames * frameSize * 4)   // 缓冲 4 块（约 100ms）
            l.start()
            line = l
        } catch (e: Exception) {
            silentMode = true
            line = null
        }
        writerThread = Thread({ writerLoop() }, "audio-writer").apply {
            isDaemon = true     // daemon 线程不阻止 JVM 退出
            start()
        }
    }

    private fun writerLoop() {
        while (true) {
            if (!playing) {
                Thread.sleep(10)   // 没在播就小睡，省 CPU（忙等会吃满一个核）
                continue
            }
            val l = line
            if (l == null) {
                // 静音模式：只按实时推时钟，睡一块的时间
                val sleepMs = (chunkFrames / frameRate * 1000 / speed).roundToLong()
                Thread.sleep(sleepMs.coerceAtLeast(1))
                positionFrames = clockFrames()
                nextSrcFrame = positionFrames      // 游标跟着时钟走，切回有输出线时不跳
                continue
            }

            // ★ 内容驱动，不是时钟驱动！这里原来写的是 `val startSrc = clockFrames()`：write() 只在缓冲满时阻塞，
            // 有空间时立刻返回而墙钟几乎没走 → 同一段源帧被反复写进去，一按播放就是刺耳的嗡嗡失真。
            // 拿锁的原因：play()/seek() 的 flush() 清空缓冲区时，卡在 write() 里的写线程手上那块"上一段"残余数据
            // 会在清空之后落进缓冲区，跳转后先响 25ms 旧音频。
            synchronized(writeLock) {
                if (!playing) continue   // 拿锁期间可能刚被暂停，重新确认

                val startSrc = nextSrcFrame
                if (startSrc >= audio.frames) {
                    positionFrames = audio.frames
                    playing = false   // 播到末尾自动停
                    continue
                }
                val srcCount = (chunkFrames * speed).roundToLong().coerceAtLeast(1)   // 变速时源帧数 ≠ 输出帧数

                val out = renderChunk(startSrc, srcCount, chunkFrames)

                val accepted = l.write(out, 0, out.size)   // 缓冲满时这一步阻塞 = 实时节拍器
                val writtenOut = accepted / frameSize
                writtenFrames += writtenOut

                // 变速时 1 个输出帧只消耗 speed 个源帧，所以按"实际写出去的帧数"折算：
                // advance = writtenOut × srcCount / chunkFrames（speed=1 时就是 writtenOut，严格连续）。
                nextSrcFrame = startSrc + writtenOut.toLong() * srcCount / chunkFrames
                if (recordWrites) writeLog.add(startSrc until nextSrcFrame)
            }

            // 播放线以"写出去的帧数"为准（防写线程被卡时时钟飞了）。两道保护都是单测逼出来的：
            // ① 只在还会播时更新，否则 pause() 刚冻住的位置会被改掉；
            // ② 单调不回退 —— pause() 与写线程有竞态：写线程已通过 playing 检查、pause() 冻好位置、
            //    再被这个过期小值覆盖，实测播放线在暂停瞬间向后跳 1500 多帧。
            if (playing) {
                val next = min(clockFrames(), posAtStart + writtenFrames - bufferFrames())
                if (next > positionFrames) positionFrames = next
            }
        }
    }

    // 把源帧区间 [startSrc, startSrc+srcCount) 渲染成 chunkFrames 帧输出：speed==1 直接拷，
    // 否则线性插值（第 i 个输出帧 = 源里第 startSrc + i×speed 帧附近，两个相邻采样按距离加权平均）。
    internal fun renderChunk(startSrc: Long, srcCount: Long, outFrames: Int): ByteArray {
        val ch = audio.format.channels
        val out = ByteArray(outFrames * frameSize)
        val vol = if (muted) 0f else volume.coerceIn(0f, 1f)
        // 钢琴按同一个"输出帧 ↔ 源帧"映射取样：0.5 倍速听整首歌，钢琴也慢一半、音高一起降（磁带机效果）。
        val pno = pianoTrack                                    // 取一次快照（可能在另一个线程被换掉）
        val pnoVol = if (pianoMuted) 0f else pianoVolume.coerceIn(0f, 1f)
        for (i in 0 until outFrames) {
            val srcPos = startSrc + i.toDouble() * srcCount / outFrames   // 输出第 i 帧对应源里的浮点位置
            val i0 = srcPos.toLong()
            val frac = (srcPos - i0).toFloat()
            for (c in 0 until ch) {
                val s0 = sampleAt(i0, c)
                val s1 = sampleAt(i0 + 1, c)
                var v = (s0 * (1 - frac) + s1 * frac) * vol   // 线性插值 + 音量缩放
                // ★ 混入烘焙钢琴轨：钢琴和伴奏用同一个 srcPos，所以"播放线到哪一帧钢琴就响到哪一帧"是零误差。
                if (pno != null && pnoVol > 0f && i0 >= 0) {
                    val p0 = if (i0 < pno.size) pno[i0.toInt()].toFloat() else 0f
                    val p1 = if (i0 + 1 < pno.size) pno[(i0 + 1).toInt()].toFloat() else 0f
                    v += (p0 * (1 - frac) + p1 * frac) * pnoVol
                }
                val clamped = v.coerceIn(Short.MIN_VALUE.toFloat(), Short.MAX_VALUE.toFloat())   // 夹到 16bit 再取整（防溢出爆音）
                    .roundToLong().toInt().toShort()
                val bi = (i * frameSize) + c * 2   // 交错排列
                out[bi] = (clamped.toInt() and 0xFF).toByte()
                out[bi + 1] = ((clamped.toInt() shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    private fun sampleAt(frame: Long, channel: Int): Float {   // 越界返回 0
        val idx = frame * audio.format.channels + channel
        if (frame < 0 || idx >= audio.pcm.size) return 0f
        return audio.pcm[idx.toInt()].toFloat()
    }

    private fun clockFrames(): Long {   // 播放时钟：锚点帧 + 经过时间 × 采样率 × 倍速
        if (!playing) return positionFrames
        val elapsedNanos = System.nanoTime() - nanosAtStart
        return posAtStart + (elapsedNanos * 1.0e-9 * frameRate * speed).roundToLong()   // nanoTime 是单调时钟，不受系统改时间影响
    }

    fun setPianoTrack(pcm: ShortArray?) {   // 装上烘焙好的钢琴轨（null = 卸下，回退实时 MIDI）
        synchronized(writeLock) { pianoTrack = pcm }   // 和写线程互斥：不许写到一半被换掉
    }

    /** 当前有没有可用的烘焙钢琴轨（测试与状态栏用） */
    val hasPianoTrack: Boolean get() = pianoTrack != null

    fun setPianoVolume(v: Float) {
        pianoVolume = if (v.isFinite()) v.coerceIn(0f, 1f) else 1f   // NaN/越界都夹回合法值
    }

    fun setPianoMuted(m: Boolean) {
        pianoMuted = m
    }

    private fun bufferFrames(): Long = line?.bufferSize?.toLong()?.div(frameSize) ?: 0L   // 缓冲里还没播出去的帧数

    fun play(fromFrame: Long) {
        synchronized(writeLock) {   // 重定位 + 清空缓冲不许和写线程交叉
            posAtStart = fromFrame.coerceIn(0L, audio.frames)
            positionFrames = posAtStart
            nextSrcFrame = posAtStart      // 内容游标回到起点（否则会接着上次的位置写）
            nanosAtStart = System.nanoTime()
            writtenFrames = 0
            if (recordWrites) writeLog.clear()
            val l = line
            if (l != null) {
                l.flush()       // 丢掉缓冲里旧数据（否则旧数据先播）
                l.start()
            }
            playing = true
        }
    }

    fun pause() {
        if (playing) {
            // 先按墙钟算好位置再关闸：关闸后就拿不到了。
            val frozen = clockFrames()
            playing = false         // 写线程不再推进位置（配合回退保护）
            positionFrames = frozen
        }
        // flush 要和写线程互斥，否则会留下"暂停瞬间正在写的那一块"之外的数据。
        synchronized(writeLock) { line?.flush() }
    }

    fun seek(frame: Long) {   // 跳转：停 → 改位置 → 若在播则从新位置重启
        val wasPlaying = playing
        playing = false
        val f = frame.coerceIn(0L, audio.frames)
        positionFrames = f
        if (wasPlaying) play(f)
    }

    fun close() {
        playing = false
        try { line?.drain() } catch (_: Exception) {}   // drain = 把缓冲里剩下的播完再关
        try { line?.close() } catch (_: Exception) {}
        line = null
    }
}
