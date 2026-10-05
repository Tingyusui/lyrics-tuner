// TunerCoreTest：核心纯逻辑单测（波形峰值金字塔 / 时间轴 / 歌词解析 / 变调 / 格式化 / 夹取）。
// 这些是"算错一点整条轴就废"的地方，而且刻意写成纯函数（不碰 UI、不碰音频设备），所以能直接断言。
package tuner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

import tuner.audio.WaveformPeaks

import tuner.model.Timeline

import tuner.model.CharFrame
import tuner.model.PitchKeyframe
import tuner.model.clampCharFrame
import tuner.model.effectiveTransposeAt
import tuner.model.formatTime
import tuner.model.parseLyrics

import kotlin.test.assertNotNull
import tuner.model.orderViolation
class TunerCoreTest {

    @Test
    fun waveformPeaks_buildAndQuery() {
        // 构造 1 声道、1000 帧的"递增"假采样：第 i 帧的值 = i，每块的 min/max 都能手算出来
        val pcm = ShortArray(1000) { i -> i.toShort() }

        val peaks = WaveformPeaks.build(pcm, channels = 1)

        assertTrue(peaks.levels.isNotEmpty(), "金字塔不应为空")

        assertEquals(256, peaks.levels.first().blockFrames, "0 级块大小应为 256 帧")

        val (allMin, allMax) = peaks.query(0L, 1000L)
        assertEquals(0.toShort(), allMin, "全曲最小值应为 0")
        assertEquals(999.toShort(), allMax, "全曲最大值应为 999")

        val (b0Min, b0Max) = peaks.query(0L, 256L)
        assertEquals(0.toShort(), b0Min, "第 0 块最小值应为 0")
        assertEquals(255.toShort(), b0Max, "第 0 块最大值应为 255")

        val (b3Min, b3Max) = peaks.query(768L, 1000L)
        assertEquals(768.toShort(), b3Min, "末块最小值应为 768")
        assertEquals(999.toShort(), b3Max, "末块最大值应为 999")

        val (zMin, zMax) = peaks.query(500L, 500L)
        assertEquals(0.toShort(), zMin, "空区间 min 应为 0")
        assertEquals(0.toShort(), zMax, "空区间 max 应为 0")
    }

    @Test
    fun waveformPeaks_queryExactMatchesSampleLevel() {
        // 金字塔最细是 256 帧/块：块里的细峰会把整个块"污染"成一个大值，深缩放时整块台阶看不出真波形。
        // queryExact 直接扫原始采样，精度到每一帧 —— 场景：全静音，只有第 100 帧是一个大尖峰。
        val pcm = ShortArray(1000)
        pcm[100] = 30000
        val peaks = WaveformPeaks.build(pcm, channels = 1)

        val (blockMin, blockMax) = peaks.query(150L, 200L)
        assertEquals(30000.toShort(), blockMax, "块口径会被块内尖峰污染（这正是分辨率不够的病根）")

        val (exMin, exMax) = peaks.queryExact(150L, 200L)
        assertEquals(0.toShort(), exMin, "逐采样：静音段 min 应为 0")
        assertEquals(0.toShort(), exMax, "★ 逐采样：静音段 max 应为 0（块口径会误报 30000）")

        val (spikeMin, spikeMax) = peaks.queryExact(90L, 110L)
        assertEquals(0.toShort(), spikeMin, "尖峰段 min 应为 0")
        assertEquals(30000.toShort(), spikeMax, "★ 逐采样必须精确看到第 100 帧的尖峰")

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

    @Test
    fun timeline_framePixelConversion() {
        val timeline = Timeline(
            startFrame = 0L,
            framesPerPixel = 40.0,
            totalFrames = 40000L,
            minFramesPerPixel = 1.0,
        )

        assertEquals(40000L, timeline.spanFrames(1000f), "视窗跨度应为 40000 帧")

        assertEquals(40000L, timeline.endFrame(1000f), "右边缘应为 40000 帧")

        assertEquals(0f, timeline.xOf(0L, 1000f), "第 0 帧应在 x=0")
        assertEquals(10f, timeline.xOf(400L, 1000f), "第 400 帧应在 x=10")

        assertEquals(400L, timeline.frameAt(10f, 1000f), "x=10 应对应第 400 帧")

        assertEquals(0L, timeline.frameAt(-100f, 1000f), "负 x 应夹到第 0 帧")
        assertEquals(40000L, timeline.frameAt(99999f, 1000f), "超大 x 应夹到末帧")

        assertTrue(timeline.isVisible(0L, 1000f), "首帧应可见")
        assertTrue(timeline.isVisible(40000L, 1000f), "末帧应可见")
        assertFalse(timeline.isVisible(40001L, 1000f), "末帧之后应不可见")
    }

    @Test
    fun timeline_zoomAnchorsAndPanClamps() {
        val timeline = Timeline(
            startFrame = 0L,
            framesPerPixel = 40.0,
            totalFrames = 400000L,
            minFramesPerPixel = 1.0,
        )

        val anchorX = 500f
        val anchorFrameBefore = timeline.frameAt(anchorX, 1000f)   // = 20000
        timeline.zoomAt(anchorX, factor = 2.0, widthPx = 1000f)

        assertEquals(20.0, timeline.framesPerPixel, "放大 2 倍后应为 20 帧/像素")

        // ★ 核心性质：鼠标指着的那一帧缩放前后必须停在原地
        val anchorFrameAfter = timeline.frameAt(anchorX, 1000f)
        assertEquals(anchorFrameBefore, anchorFrameAfter, "缩放前后锚点帧必须一致")

        val startBeforePan = timeline.startFrame
        timeline.panBy(10f, 1000f)
        assertEquals(startBeforePan + 200L, timeline.startFrame, "右滚 10px 应前进 200 帧")

        // 平移两端都要夹住
        timeline.panBy(-99999f, 1000f)
        assertEquals(0L, timeline.startFrame, "左边缘不应小于 0")

        timeline.panBy(99999f, 1000f)
        val maxStart = 400000L - timeline.spanFrames(1000f)
        assertEquals(maxStart, timeline.startFrame, "右边缘不应超出全曲末尾")
    }

    @Test
    fun parseLyrics_hyphenMergesIntoNoteSlots() {
        // 连字符 = 一字多音：给前一个字加一个音符槽，自己不产生新字（"啊——"不是 3 个字）
        val merged = parseLyrics("啊——")
        assertEquals(1, merged.size, "连字符不应单独成字")
        assertEquals("啊", merged[0].text, "字面应保留原字")
        assertEquals(3, merged[0].noteSlots, "两个连字符应让这个字占 3 个音符槽（本身 1 + 连字符 2）")
        assertEquals(1, parseLyrics("啊")[0].noteSlots, "没有连字符就是 1 个槽")

        assertEquals(2, parseLyrics("a-b").size, "a 和 b 应各自成字")
        assertEquals(2, parseLyrics("a-b")[0].noteSlots, "半角连字符应给 a 加 1 槽（1+1=2）")
        assertEquals(2, parseLyrics("a～b")[0].noteSlots, "全角波浪号也要认")
        assertEquals(2, parseLyrics("a~b")[0].noteSlots, "半角波浪号也要认")
        assertEquals(1, parseLyrics("——啊").size, "行首连字符应被丢弃")
        assertEquals(1, parseLyrics("——啊")[0].noteSlots, "被丢弃的连字符不该给谁加槽")
        assertEquals(5, parseLyrics("一二\n\n三四五").size, "空行跳过，一共 5 个字（一二三四五）")
        assertEquals(2, parseLyrics("一 二").size, "空格当分隔符")
    }

    @Test
    fun effectiveTransposeAt_steppedLookup() {
        // 阶梯语义：关键帧从它那一帧起生效（当帧立刻变），直到下一个关键帧
        assertEquals(0, effectiveTransposeAt(emptyList(), 0L), "无关键帧应为 0")

        val only = listOf(PitchKeyframe(frame = 500L, semitone = 5))
        assertEquals(0, effectiveTransposeAt(only, 100L), "关键帧生效前应为 0")

        val keys = listOf(
            PitchKeyframe(frame = 0L, semitone = 2),
            PitchKeyframe(frame = 1000L, semitone = -3),
        )
        assertEquals(2, effectiveTransposeAt(keys, 0L), "第 0 帧应取 +2")
        assertEquals(2, effectiveTransposeAt(keys, 999L), "切换前一帧应仍是 +2")
        assertEquals(-3, effectiveTransposeAt(keys, 1000L), "切换帧当帧应立刻变 -3")
        assertEquals(-3, effectiveTransposeAt(keys, 99999L), "最后一个关键帧一直有效")
    }

    @Test
    fun formatTime_frameToClock() {
        assertEquals("0:00.000", formatTime(0L, 40000), "第 0 帧应为 0:00.000")

        assertEquals("0:01.000", formatTime(40000L, 40000), "40000 帧应为 0:01.000")

        assertEquals("1:00.000", formatTime(2400000L, 40000), "60 秒应为 1:00.000")

        // ★ 7211189×1000/40000 = 180279ms → 3:00.279（整数除法，别改成四舍五入）
        assertEquals("3:00.279", formatTime(7211189L, 40000), "实测时长应为 3:00.279")

        assertEquals("0:00.025", formatTime(1000L, 40000), "毫秒应补齐 3 位")
    }

    @Test
    fun clampCharFrame_keepsInsideTrack() {
        val negative = CharFrame(startFrame = -50L, endFrame = -80L)
        clampCharFrame(negative, totalFrames = 10000L)
        assertEquals(0L, negative.startFrame, "起点应夹到 0")
        assertEquals(1L, negative.endFrame, "终点应强行撑到至少 1 帧")

        val overflow = CharFrame(startFrame = 99999L, endFrame = 100000L)
        clampCharFrame(overflow, totalFrames = 10000L)
        assertEquals(10000L, overflow.startFrame, "起点应夹回总帧数")
        assertEquals(10000L, overflow.endFrame, "终点应夹回总帧数")

        val normal = CharFrame(startFrame = 100L, endFrame = 500L)
        clampCharFrame(normal, totalFrames = 10000L)
        assertEquals(100L, normal.startFrame, "合法起点不应改变")
        assertEquals(500L, normal.endFrame, "合法终点不应改变")
    }

    @Test
    fun orderViolation_detectsEveryKindOfBreak() {
        // 顺序不变式：已打轴的必须是按时序从前到后、对应歌词一段前缀的字帧。
        // orderViolation 就是这句话的可执行版本（测试拿它当断言，命令实现拿它当自查）。
        val ok = listOf(
            CharFrame(100L, 500L),
            CharFrame(500L, 900L),          // 首尾相接也算合法（end == 下一个 start）
            CharFrame(-1L, -1L),
            CharFrame(-1L, -1L),
        )
        assertEquals(null, orderViolation(ok), "这段应当满足不变式")

        val hole = listOf(
            CharFrame(100L, 500L),
            CharFrame(-1L, -1L),
            CharFrame(900L, 1300L),
        )
        val holeMsg = orderViolation(hole)
        println("[不变式] 有洞 → ${holeMsg}")
        assertNotNull(holeMsg, "已打轴的必须是一段前缀，中间有洞就该被查出来")
        assertTrue(holeMsg!!.contains("前缀"), "原因要说清是前缀被破坏：$holeMsg")

        val reversed = listOf(
            CharFrame(900L, 1300L),
            CharFrame(500L, 800L),
        )
        val revMsg = orderViolation(reversed)
        println("[不变式] 时间倒挂 → ${revMsg}")
        assertNotNull(revMsg, "时间必须从前到后")
        assertTrue(revMsg!!.contains("从前到后"), "原因要说清是时间顺序：$revMsg")

        val half = listOf(CharFrame(100L, -1L))
        assertNotNull(orderViolation(half), "半个打轴状态也要被查出来")
    }

    @Test
    fun mainSourcesHaveNoHardcodedAbsolutePaths() {
        // 全平台适配最容易踩的坑：把开发机路径写进代码（本工程真踩过：默认音频写死 /home/atlantis/...，
        // 一到 Windows 就找不到文件）。这个测试扫一遍主源码，出现 /home/、/Users/、C:\ 之类就失败。
        val root = java.io.File(System.getProperty("user.dir"), "src/desktopMain/kotlin")
        assertTrue(root.isDirectory, "找不到主源码目录：${root.absolutePath}（测试的工作目录应当就是工程根）")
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

    @Test
    fun findModRootLooksInHomeThenWorkingDir() {
        // 找 MOD 收容目录（家目录 → 工作目录两个候选）。
        // 这条测试不依赖开发机的家目录：造两个临时目录就能把所有分支走完
        //（同一条教训：测试里写死机器路径 → 换台机器整组静默跳过）。
        val tmp = java.nio.file.Files.createTempDirectory("tuner-modroot").toFile()
        try {
            val home = java.io.File(tmp, "home").apply { mkdirs() }   // 假装是用户主目录
            val cwd = java.io.File(tmp, "proj").apply { mkdirs() }    // 假装是工作目录

            // 两边都没有 → null（对话框退回 Swing 默认位置，不硬编一个不存在的路径）
            assertEquals(null, Constants.findModRoot(home, cwd), "都没有 Mods 目录时应返回 null")

            val homeMods = java.io.File(home, "Mods").apply { mkdirs() }
            assertEquals(homeMods, Constants.findModRoot(home, cwd), "应优先认家目录的 Mods")

            // ★ 别犯的错：这里不能直接比 File 对象。macOS 默认大小写不敏感，Mods 和 mods 是同一个目录，
            // 查找先试 "Mods" 就命中，返回的路径字符串与期望的 mods "不相等" —— 不是代码错，是断言太死。
            // 所以只断言"找到了、是目录、名字忽略大小写对得上、就在 home 下"。
            homeMods.delete()
            java.io.File(home, "mods").apply { mkdirs() }
            val foundLower = Constants.findModRoot(home, cwd)
            assertTrue(foundLower != null && foundLower.isDirectory, "小写 mods 也要认（实际 $foundLower）")
            assertEquals(home, foundLower.parentFile, "找到的应是 home 下的那个目录")
            assertTrue(foundLower.name.equals("mods", ignoreCase = true), "目录名应是 mods（实际 ${foundLower.name}）")

            // 家目录没有、工作目录有 → 用工作目录的（Linux 老布局把 1201/ 直接扔在工程目录里）
            java.io.File(home, "mods").delete()
            val cwdMods = java.io.File(cwd, "Mods").apply { mkdirs() }
            assertEquals(cwdMods, Constants.findModRoot(home, cwd), "工作目录的 Mods 也要认")

            val real = Constants.findModRoot()
            println("[MOD] 真机查找 MOD 收容目录 = $real")
            assertTrue(real == null || real.isDirectory, "找到的 MOD 收容目录必须真实存在：$real")
        } finally {
            tmp.deleteRecursively()
        }
    }

}
