// ============================================
// 【TunerCoreTest.kt】核心纯逻辑单元测试
// 为什么要单测：波形/时间轴/歌词解析这些是"算错一点整条轴就废"的地方，
// 而且它们刻意写成了纯函数（不碰 UI、不碰音频设备），所以能直接断言。
// 跑法：./run.sh desktopTest
// ============================================
package tuner

// kotlin.test：Kotlin 官方跨平台断言库；@Test 标记测试方法，assertEquals 断言相等
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// 被测对象：峰值金字塔（波形预压）
import tuner.audio.WaveformPeaks

// 被测对象：时间轴视窗换算
import tuner.model.Timeline

// 被测对象：歌词解析 / 变调取值 / 时间格式化 / 字帧夹取
import tuner.model.CharFrame
import tuner.model.PitchKeyframe
import tuner.model.clampCharFrame
import tuner.model.effectiveTransposeAt
import tuner.model.formatTime
import tuner.model.parseLyrics

// ============================================
// 【测试类】一个类里放全部核心断言；每个 @Test 方法独立跑
// ============================================
import kotlin.test.assertNotNull
import tuner.model.orderViolation
class TunerCoreTest {

    // ============================================
    // 【测试 1】波形峰值金字塔：分级 + 区间查询
    // 构造 1 声道、1000 帧的"递增"假采样：第 i 帧的值就是 i。
    // 这样每块的 min/max 可以手算出来，便于精确断言。
    // ============================================
    @Test
    fun waveformPeaks_buildAndQuery() {
        // ① 造数据：0,1,2,...,999
        val pcm = ShortArray(1000) { i -> i.toShort() }

        // ② 建金字塔：1 声道
        val peaks = WaveformPeaks.build(pcm, channels = 1)

        // ③ 至少有一级（1000 帧 / 256 = 3，够建 0 级）
        assertTrue(peaks.levels.isNotEmpty(), "金字塔不应为空")

        // ④ 0 级块大小固定 256 帧（代码里写死的基准粒度）
        assertEquals(256, peaks.levels.first().blockFrames, "0 级块大小应为 256 帧")

        // ⑤ 查整曲：应聚合出全曲最小值 0 和最大值 999
        val (allMin, allMax) = peaks.query(0L, 1000L)
        assertEquals(0.toShort(), allMin, "全曲最小值应为 0")
        assertEquals(999.toShort(), allMax, "全曲最大值应为 999")

        // ⑥ 只查第 0 块（帧 0..255）：min=0、max=255
        //    注意跨度 256 < 512，挑级别时停在 0 级，正好只覆盖 1 块
        val (b0Min, b0Max) = peaks.query(0L, 256L)
        assertEquals(0.toShort(), b0Min, "第 0 块最小值应为 0")
        assertEquals(255.toShort(), b0Max, "第 0 块最大值应为 255")

        // ⑦ 只查最后一块（帧 768..999）：min=768、max=999
        val (b3Min, b3Max) = peaks.query(768L, 1000L)
        assertEquals(768.toShort(), b3Min, "末块最小值应为 768")
        assertEquals(999.toShort(), b3Max, "末块最大值应为 999")

        // ⑧ 退化区间（end <= start）应返回 (0,0)，不抛异常
        val (zMin, zMax) = peaks.query(500L, 500L)
        assertEquals(0.toShort(), zMin, "空区间 min 应为 0")
        assertEquals(0.toShort(), zMax, "空区间 max 应为 0")
    }

    // ============================================
    // 【测试 1·补】逐采样精确查询（深缩放动态加载）：
    // 金字塔最细是 256 帧/块 —— 块里的细峰会把整个块"污染"成一个大值，
    // 深缩放时整块台阶看不出真波形。queryExact 直接扫原始采样，精度到每一帧。
    // 场景：帧 0..999 全静音，只有第 100 帧是一个大尖峰。
    // ============================================
    @Test
    fun waveformPeaks_queryExactMatchesSampleLevel() {
        // ① 造数据：全 0，只有第 100 帧 = 30000（一个藏在块里的瞬态尖峰）
        val pcm = ShortArray(1000)
        pcm[100] = 30000
        val peaks = WaveformPeaks.build(pcm, channels = 1)

        // ② 块口径（老行为）：跨度 < 512 时用 0 级（256 帧/块）——
        //    查 [150,200) 这一段（本来全是 0），整块被第 100 帧的尖峰污染成 max=30000
        val (blockMin, blockMax) = peaks.query(150L, 200L)
        assertEquals(30000.toShort(), blockMax, "块口径会被块内尖峰污染（这正是分辨率不够的病根）")

        // ③ 逐采样口径（新行为）：同一段 [150,200) 全是静音 → (0,0)，与真实采样一致
        val (exMin, exMax) = peaks.queryExact(150L, 200L)
        assertEquals(0.toShort(), exMin, "逐采样：静音段 min 应为 0")
        assertEquals(0.toShort(), exMax, "★ 逐采样：静音段 max 应为 0（块口径会误报 30000）")

        // ④ 精确口径必须真的看到那个尖峰：查 [90,110) → max=30000（采样级分辨率）
        val (spikeMin, spikeMax) = peaks.queryExact(90L, 110L)
        assertEquals(0.toShort(), spikeMin, "尖峰段 min 应为 0")
        assertEquals(30000.toShort(), spikeMax, "★ 逐采样必须精确看到第 100 帧的尖峰")

        // ⑤ 与手工逐帧扫描完全一致（随机区间抽查，证明没有 off-by-one）
        for (trial in 0 until 20) {
            val a = kotlin.random.Random.nextLong(0, 900)
            val b = a + kotlin.random.Random.nextLong(1, 100)
            var mn = Short.MAX_VALUE
            var mx = Short.MIN_VALUE
            for (f in a until b) {
                if (pcm[f.toInt()] < mn) mn = pcm[f.toInt()]
                if (pcm[f.toInt()] > mx) mx = pcm[f.toInt()]
            }
            val (qmn, qmx) = peaks.queryExact(a, b)
            assertEquals(mn, qmn, "区间 [$a,$b) 的精确 min 应等于逐帧扫描")
            assertEquals(mx, qmx, "区间 [$a,$b) 的精确 max 应等于逐帧扫描")
        }
    }

    // ============================================
    // 【测试 2】时间轴：帧 ↔ 像素换算 + 视窗边界
    // 场景：全曲 40000 帧、每像素 40 帧（≈1ms/px）、视窗宽 1000px
    // ============================================
    @Test
    fun timeline_framePixelConversion() {
        val timeline = Timeline(
            startFrame = 0L,
            framesPerPixel = 40.0,
            totalFrames = 40000L,
            minFramesPerPixel = 1.0,
        )

        // ① 视窗跨度 = 1000px × 40 帧/px = 40000 帧（正好整曲一屏）
        assertEquals(40000L, timeline.spanFrames(1000f), "视窗跨度应为 40000 帧")

        // ② 右边缘夹在总帧数内
        assertEquals(40000L, timeline.endFrame(1000f), "右边缘应为 40000 帧")

        // ③ 帧 → 像素：第 400 帧在第 10 像素
        assertEquals(0f, timeline.xOf(0L, 1000f), "第 0 帧应在 x=0")
        assertEquals(10f, timeline.xOf(400L, 1000f), "第 400 帧应在 x=10")

        // ④ 像素 → 帧：第 10 像素对应第 400 帧（与③互逆）
        assertEquals(400L, timeline.frameAt(10f, 1000f), "x=10 应对应第 400 帧")

        // ⑤ 换算越界时夹回 [0, totalFrames]：负 x 夹到 0，超大 x 夹到总帧数
        assertEquals(0L, timeline.frameAt(-100f, 1000f), "负 x 应夹到第 0 帧")
        assertEquals(40000L, timeline.frameAt(99999f, 1000f), "超大 x 应夹到末帧")

        // ⑥ 可见性判断：两端都算可见，超出右边缘 1 帧不可见
        assertTrue(timeline.isVisible(0L, 1000f), "首帧应可见")
        assertTrue(timeline.isVisible(40000L, 1000f), "末帧应可见")
        assertFalse(timeline.isVisible(40001L, 1000f), "末帧之后应不可见")
    }

    // ============================================
    // 【测试 3】时间轴：缩放锚定 + 平移夹取
    // 手稿要求"Ctrl+滚轮缩放视窗"，关键性质是【鼠标指着的帧缩放前后不变】
    // ============================================
    @Test
    fun timeline_zoomAnchorsAndPanClamps() {
        // 全曲 400000 帧，视窗 1000px → 一屏 40000 帧；初始左边缘 0
        val timeline = Timeline(
            startFrame = 0L,
            framesPerPixel = 40.0,
            totalFrames = 400000L,
            minFramesPerPixel = 1.0,
        )

        // ① 鼠标在 x=500（视窗正中）放大 2 倍
        val anchorX = 500f
        val anchorFrameBefore = timeline.frameAt(anchorX, 1000f)   // = 20000
        timeline.zoomAt(anchorX, factor = 2.0, widthPx = 1000f)

        // ② 每像素帧数 40 → 20（放大 = 每像素代表更少帧）
        assertEquals(20.0, timeline.framesPerPixel, "放大 2 倍后应为 20 帧/像素")

        // ③ 【核心断言】锚点帧缩放后仍停在鼠标 x 处
        val anchorFrameAfter = timeline.frameAt(anchorX, 1000f)
        assertEquals(anchorFrameBefore, anchorFrameAfter, "缩放前后锚点帧必须一致")

        // ④ 平移：滚轮向右 10px → 左边缘前进 10×20 = 200 帧
        val startBeforePan = timeline.startFrame
        timeline.panBy(10f, 1000f)
        assertEquals(startBeforePan + 200L, timeline.startFrame, "右滚 10px 应前进 200 帧")

        // ⑤ 平移夹取：反向狂滚也不会滑到负数
        timeline.panBy(-99999f, 1000f)
        assertEquals(0L, timeline.startFrame, "左边缘不应小于 0")

        // ⑥ 平移夹取：向右狂滚不会让视窗滑出曲尾
        timeline.panBy(99999f, 1000f)
        val maxStart = 400000L - timeline.spanFrames(1000f)
        assertEquals(maxStart, timeline.startFrame, "右边缘不应超出全曲末尾")
    }

    // ============================================
    // 【测试 4】歌词解析：连字符 = 一字多音（手稿核心规则）
    // "啊——" 应解析成【1 个字帧】但带【2 个音符槽】，而不是 3 个字帧
    // ============================================
    @Test
    fun parseLyrics_hyphenMergesIntoNoteSlots() {
        // 【新模型】parseLyrics 返回的是"歌词里的字"（LyricChar），不再是字帧：
        // 连字符给前一个字【加一个音符槽】，自己不产生新字
        val merged = parseLyrics("啊——")
        assertEquals(1, merged.size, "连字符不应单独成字")
        assertEquals("啊", merged[0].text, "字面应保留原字")
        // 【槽数语义】默认 1 槽（这个字本身），每个连字符多 1 槽 → "啊——" = 1 + 2 = 3
        assertEquals(3, merged[0].noteSlots, "两个连字符应让这个字占 3 个音符槽（本身 1 + 连字符 2）")
        assertEquals(1, parseLyrics("啊")[0].noteSlots, "没有连字符就是 1 个槽")

        // ② 半角连字符与波浪号同样生效（手稿四种连字符都要认）
        assertEquals(2, parseLyrics("a-b").size, "a 和 b 应各自成字")
        assertEquals(2, parseLyrics("a-b")[0].noteSlots, "半角连字符应给 a 加 1 槽（1+1=2）")
        assertEquals(2, parseLyrics("a～b")[0].noteSlots, "全角波浪号也要认")
        assertEquals(2, parseLyrics("a~b")[0].noteSlots, "半角波浪号也要认")
        // ③ 行首连字符没意义 → 丢弃（不报错、也不产生字）
        assertEquals(1, parseLyrics("——啊").size, "行首连字符应被丢弃")
        assertEquals(1, parseLyrics("——啊")[0].noteSlots, "被丢弃的连字符不该给谁加槽")
        // ④ 换行/空白照旧：空行跳过、空格当分隔
        assertEquals(5, parseLyrics("一二\n\n三四五").size, "空行跳过，一共 5 个字（一二三四五）")
        assertEquals(2, parseLyrics("一 二").size, "空格当分隔符")
    }

    // ============================================
    // 【测试 5】变调关键帧：某时刻取"之前最近的半音数"
    // 阶梯语义：关键帧从它那一帧起生效，直到下一个关键帧
    // ============================================
    @Test
    fun effectiveTransposeAt_steppedLookup() {
        // ① 没有关键帧 = 不升不降
        assertEquals(0, effectiveTransposeAt(emptyList(), 0L), "无关键帧应为 0")

        // ② 第一个关键帧之前的时刻还没变调
        val only = listOf(PitchKeyframe(frame = 500L, semitone = 5))
        assertEquals(0, effectiveTransposeAt(only, 100L), "关键帧生效前应为 0")

        // ③ 阶梯查询：0 帧起 +2，1000 帧起 -3
        val keys = listOf(
            PitchKeyframe(frame = 0L, semitone = 2),
            PitchKeyframe(frame = 1000L, semitone = -3),
        )
        assertEquals(2, effectiveTransposeAt(keys, 0L), "第 0 帧应取 +2")
        assertEquals(2, effectiveTransposeAt(keys, 999L), "切换前一帧应仍是 +2")
        assertEquals(-3, effectiveTransposeAt(keys, 1000L), "切换帧当帧应立刻变 -3")
        assertEquals(-3, effectiveTransposeAt(keys, 99999L), "最后一个关键帧一直有效")
    }

    // ============================================
    // 【测试 6】时间格式化：帧 → "m:ss.mmm"
    // 用真实工程数据验证：40000Hz、7211189 帧 ≈ 3:00.279
    // ============================================
    @Test
    fun formatTime_frameToClock() {
        // ① 零点
        assertEquals("0:00.000", formatTime(0L, 40000), "第 0 帧应为 0:00.000")

        // ② 正好 1 秒（40000 帧 @ 40kHz）
        assertEquals("0:01.000", formatTime(40000L, 40000), "40000 帧应为 0:01.000")

        // ③ 正好 1 分（40000×60 帧）
        assertEquals("1:00.000", formatTime(2400000L, 40000), "60 秒应为 1:00.000")

        // ④ 真实素材：四万秋.flac 实测 7211189 帧 @ 40kHz ≈ 180.28 秒
        //    整数除法：7211189×1000/40000 = 180279ms → 3 分 0 秒 279 毫秒
        assertEquals("3:00.279", formatTime(7211189L, 40000), "实测时长应为 3:00.279")

        // ⑤ 毫秒补零：1000 帧 @ 40kHz = 25ms → 要显示成 .025（补足 3 位）
        assertEquals("0:00.025", formatTime(1000L, 40000), "毫秒应补齐 3 位")
    }

    // ============================================
    // 【测试 7】字帧夹取：起止必须落在 [0, totalFrames] 且长度至少 1 帧
    // ============================================
    @Test
    fun clampCharFrame_keepsInsideTrack() {
        // ① 负数起点被夹到 0，终点早于起点时强行撑到至少 1 帧
        val negative = CharFrame(startFrame = -50L, endFrame = -80L)
        clampCharFrame(negative, totalFrames = 10000L)
        assertEquals(0L, negative.startFrame, "起点应夹到 0")
        assertEquals(1L, negative.endFrame, "终点应强行撑到至少 1 帧")

        // ② 超出曲尾的两端都夹回总帧数
        val overflow = CharFrame(startFrame = 99999L, endFrame = 100000L)
        clampCharFrame(overflow, totalFrames = 10000L)
        assertEquals(10000L, overflow.startFrame, "起点应夹回总帧数")
        assertEquals(10000L, overflow.endFrame, "终点应夹回总帧数")

        // ③ 合法区间原样保留
        val normal = CharFrame(startFrame = 100L, endFrame = 500L)
        clampCharFrame(normal, totalFrames = 10000L)
        assertEquals(100L, normal.startFrame, "合法起点不应改变")
        assertEquals(500L, normal.endFrame, "合法终点不应改变")
    }
    // ============================================
    // 【测试】顺序不变式：检查员 orderViolation()
    // 用户要求："全部字帧一定是任何时候都是按时序从前到后依次对应歌词的一段前缀的"
    // 这个检查员就是这句话的可执行版本（测试拿它当断言，命令实现拿它当自查）
    // ============================================
    @Test
    fun orderViolation_detectsEveryKindOfBreak() {
        // ① 合法的：前两个打了轴、时间递增，后面都没打轴
        val ok = listOf(
            CharFrame(100L, 500L),
            CharFrame(500L, 900L),          // 首尾相接也算合法（end == 下一个 start）
            CharFrame(-1L, -1L),
            CharFrame(-1L, -1L),
        )
        assertEquals(null, orderViolation(ok), "这段应当满足不变式")

        // ② 有一个"洞"：第 3 个没打轴，第 4 个却打了 → 破坏"前缀"性质
        val hole = listOf(
            CharFrame(100L, 500L),
            CharFrame(-1L, -1L),
            CharFrame(900L, 1300L),
        )
        val holeMsg = orderViolation(hole)
        println("[不变式] 有洞 → ${holeMsg}")
        assertNotNull(holeMsg, "已打轴的必须是一段前缀，中间有洞就该被查出来")
        assertTrue(holeMsg!!.contains("前缀"), "原因要说清是前缀被破坏：$holeMsg")

        // ③ 时间倒挂：后一个比前一个还早
        val reversed = listOf(
            CharFrame(900L, 1300L),
            CharFrame(500L, 800L),
        )
        val revMsg = orderViolation(reversed)
        println("[不变式] 时间倒挂 → ${revMsg}")
        assertNotNull(revMsg, "时间必须从前到后")
        assertTrue(revMsg!!.contains("从前到后"), "原因要说清是时间顺序：$revMsg")

        // ④ 半打轴：起点有值、终点还是 -1
        val half = listOf(CharFrame(100L, -1L))
        assertNotNull(orderViolation(half), "半个打轴状态也要被查出来")
    }

    // ============================================
    // 【测试】全平台可移植性：主源码里不许出现写死的绝对路径
    // 用户要求"这个项目一定要做 Mac/Windows/Linux 的全平台适配"。
    // 最容易破坏适配的就是"把开发机的路径写进代码"（本工程真踩过：
    // 默认音频写死 /home/atlantis/...，一到 Windows 就找不到文件）。
    // 这个测试扫一遍主源码：出现 /home/、/Users/、C:\ 之类的路径就失败。
    // 它跑在哪个系统上都一样（纯文本检查），所以能替我们守住这条线。
    // ============================================
    @Test
    fun mainSourcesHaveNoHardcodedAbsolutePaths() {
        val root = java.io.File(System.getProperty("user.dir"), "src/desktopMain/kotlin")
        assertTrue(root.isDirectory, "找不到主源码目录：${root.absolutePath}（测试的工作目录应当就是工程根）")
        // 只查这几种"绝对路径"的写法；注释里的举例（如文档里的 /home/atlantis）不算，
        // 所以先去掉行注释再查 —— 文档里出现开发机路径是为了讲清踩过的坑，是合理的。
        val badPatterns = listOf("/home/", "/Users/", "C:\\\\", "D:\\\\")
        val offenders = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.forEach { f ->
            f.readLines().forEachIndexed { idx, raw ->
                val code = raw.substringBefore("//")            // 去掉行注释后再查
                for (p in badPatterns) {
                    if (code.contains(p)) offenders.add("${f.name}:${idx + 1} → ${raw.trim()}")
                }
            }
        }
        offenders.forEach { println("[可移植性] 写死的路径：$it") }
        assertEquals(emptyList(), offenders, "主源码里不许出现写死的绝对路径（否则换系统就崩）")
    }

    // ============================================================
    // 【MOD 收容目录的查找】用户 2026-10-03 提了一句"对了，rongjin/Mods 里有 mod"——
    // 于是"加载 MOD"的文件对话框要能直接落在收容目录上（见 Constants.findModRoot）。
    //
    // 这条测试**不依赖开发机的家目录**：造两个临时目录就能把所有分支走完
    // （同一条教训：测试里写死机器路径 → 换台机器整组静默跳过）。
    // ============================================================
    @Test
    fun findModRootLooksInHomeThenWorkingDir() {
        val tmp = java.nio.file.Files.createTempDirectory("tuner-modroot").toFile()
        try {
            val home = java.io.File(tmp, "home").apply { mkdirs() }   // 假装是用户主目录
            val cwd = java.io.File(tmp, "proj").apply { mkdirs() }    // 假装是工作目录

            // ① 两边都没有 → null（对话框退回 Swing 默认位置，不硬编一个不存在的路径）
            assertEquals(null, Constants.findModRoot(home, cwd), "都没有 Mods 目录时应返回 null")

            // ② 家目录有 Mods（macOS 的惯例写法）→ 找到它
            val homeMods = java.io.File(home, "Mods").apply { mkdirs() }
            assertEquals(homeMods, Constants.findModRoot(home, cwd), "应优先认家目录的 Mods")

            // ③ 家目录只有小写 mods 也认（Linux 上的常见写法）
            //  ★ 这里**不能直接比 File 对象**：macOS 默认是【大小写不敏感】文件系统，
            //    Mods 和 mods 是同一个目录 —— 查找逻辑先试 "Mods" 就命中了，
            //    返回的路径字符串是 Mods、测试期望的是 mods，两者指向同一个目录却"不相等"
            //    （第一版就是这么红的：不是代码错，是断言太死）。
            //    所以只断言"找到了、是目录、名字忽略大小写对得上、就在 home 下"。
            homeMods.delete()
            java.io.File(home, "mods").apply { mkdirs() }
            val foundLower = Constants.findModRoot(home, cwd)
            assertTrue(foundLower != null && foundLower.isDirectory, "小写 mods 也要认（实际 $foundLower）")
            assertEquals(home, foundLower.parentFile, "找到的应是 home 下的那个目录")
            assertTrue(foundLower.name.equals("mods", ignoreCase = true), "目录名应是 mods（实际 ${foundLower.name}）")

            // ④ 家目录没有、工作目录有 → 用工作目录的
            //    （Linux 老布局：1201/ 直接扔在工程目录里，所以工作目录也算候选）
            java.io.File(home, "mods").delete()
            val cwdMods = java.io.File(cwd, "Mods").apply { mkdirs() }
            assertEquals(cwdMods, Constants.findModRoot(home, cwd), "工作目录的 Mods 也要认")

            // ⑤ 真机不变量：找到的目录必须真的存在（拿当前环境问一次）
            val real = Constants.findModRoot()
            println("[MOD] 真机查找 MOD 收容目录 = $real")
            assertTrue(real == null || real.isDirectory, "找到的 MOD 收容目录必须真实存在：$real")
        } finally {
            tmp.deleteRecursively()
        }
    }

}
