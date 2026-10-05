// ============================================
// 【LyricsImportTest.kt】歌词/谱面导入的测试
// 覆盖：QRC 解密与解析、LRC 解析、茶舍音游数据（RhymeLyricsConfig）解析、
//       以及"导入 → 工程字帧"的整体链路（时间/简谱/一字多音都要对）
// ============================================
package tuner

import tuner.lyrics.ImportedChar
import tuner.lyrics.ImportedLyrics
import tuner.lyrics.LyricsImport
import tuner.lyrics.QrcDecrypter
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LyricsImportTest {

    // ============================================
    // 【第一关】真实 QRC 能不能解开
    // 样例来自茶舍仓库 artifacts/qrc/1001.qrc（MIT 协议，公开测试数据）
    // 这条测试是"移植正确性"的守门人：DES 表错一个 bit，这里就只会得到 null
    // ============================================
    @Test
    fun qrcDecryptsIntoXml() {
        val f = File("src/desktopTest/resources/qrc/1001.qrc")
        assertTrue(f.isFile, "QRC 测试样例应存在：${f.absolutePath}")
        val xml = QrcDecrypter.decrypt(f.readBytes())
        assertNotNull(xml, "真实 QRC 样例必须能解开（解开失败说明 DES 移植出错了）")

        println("[QRC] 解出 ${xml.length} 字符，开头：")
        println(xml.take(300))

        assertTrue(xml.contains("<QrcInfos>"), "应含 QrcInfos 根节点")
        assertTrue(xml.contains("LyricContent"), "应含 LyricContent 属性")
    }

    // ============================================
    // 【第二关】QRC → 逐字歌词（时间/元信息/过门空槽都要处理对）
    // ============================================
    @Test
    fun qrcImportsPerCharTiming() {
        val f = File("src/desktopTest/resources/qrc/1001.qrc")
        val imported = LyricsImport.parse(f)

        println("[QRC 导入] 来源 = ${imported.source}")
        println("[QRC 导入] 标题=${imported.title} 歌手=${imported.artist} 字数=${imported.chars.size}")
        println("[QRC 导入] 前 8 个字 = " + imported.chars.take(8).joinToString(" ") {
            "${it.text}@${it.startMs}ms+${it.durationMs}"
        })
        println("[QRC 导入] 歌词前 60 字 = ${imported.text.take(60)}")

        // ① 元信息
        assertEquals("七夕", imported.title, "QRC 的 [ti:] 应该是标题")
        assertEquals("银临", imported.artist, "QRC 的 [ar:] 应该是歌手")
        // ② 逐字时间齐全
        assertTrue(imported.hasTiming, "QRC 应该带逐字时间")
        assertEquals(imported.chars.size, imported.timedCharCount, "每个字都应该有时间")
        // ③ 时间是绝对毫秒且单调不减（真实数据的第一行：0,474,948,1422,1896,2370,2844）
        var prev = -1L
        for (c in imported.chars) {
            val s = c.startMs!!
            assertTrue(s >= prev, "字时间必须单调不减：${c.text}@$s 前一个 $prev")
            prev = s
        }
        // ④ 过门/分隔符（空格、"-"）必须被跳过：文本里不该有空格
        assertTrue(!imported.text.contains(' '), "歌词文本里不该混进过门空格：${imported.text.take(40)}")
        // ⑤ 文本与字表逐字对应
        val fromText = imported.text.filter { it != '\n' }
        assertEquals(fromText.length, imported.chars.size, "文本字数应等于字表长度")
        assertEquals(fromText, imported.chars.joinToString("") { it.text }, "文本与字表必须逐字一致")
    }

    // ============================================
    // 【第三关】茶舍音游谱面：简谱/八度点/一字多音（Slur）的映射
    // 样例按上游 RhymeLyricsConfig 的定义构造（见 src/desktopTest/resources/rhyme/sample.json）
    // ============================================
    @Test
    fun rhymeGameChartImportsScalesAndSlurs() {
        val f = File("src/desktopTest/resources/rhyme/sample.json")
        assertTrue(f.isFile, "音游谱面测试样例应存在：${f.absolutePath}")
        val imported = LyricsImport.parse(f)

        println("[音游导入] 来源 = ${imported.source}")
        for (c in imported.chars) {
            println("[音游导入] ${c.text} start=${c.startMs}ms dur=${c.durationMs} 简谱=${c.jianpu} 八度点=${c.octave}")
        }

        // 第一行：万(1) 家(3) 穿[5,6,7] 针(高音1) → 1+1+3+1 = 6 个音
        // 第二行：乞(低音1) 巧(休止0) 心(没写 scale → 未填) 系(低音7) → 4 个音
        assertEquals(13, imported.chars.size, "音符总数（10 个旧音 + 长音行的 3 个；[3,3] 长音算 1 个）")
        assertEquals("万家穿--针\n乞巧心系\n长音啊", imported.text, "歌词文本按 theme 的字符拼接（音阶不同的 Slur 补连字符；长音不加）")

        // 【中音】scale 1..7 → 简谱 1..7、不加点（1 = do）
        assertEquals(1, imported.chars[0].jianpu); assertEquals(0, imported.chars[0].octave)
        assertEquals(3, imported.chars[1].jianpu); assertEquals(0, imported.chars[1].octave)
        // 【Slur 一字多音】"穿" 占 3 个槽、总时长 900ms 均分 300ms，音级 5/6/7
        assertEquals("穿", imported.chars[2].text); assertEquals(5, imported.chars[2].jianpu)
        assertEquals("穿", imported.chars[3].text); assertEquals(6, imported.chars[3].jianpu)
        assertEquals("穿", imported.chars[4].text); assertEquals(7, imported.chars[4].jianpu)
        assertEquals(1800L, imported.chars[2].startMs, "Slur 第一个音从 1000+400+400 开始")
        assertEquals(300L, imported.chars[2].durationMs, "900ms 均分给 3 个音")
        assertEquals(2100L, imported.chars[3].startMs)
        assertEquals(2400L, imported.chars[4].startMs)
        // 【高音】scale 8..14 → 简谱 1..7、高八度点 +1
        assertEquals(1, imported.chars[5].jianpu); assertEquals(1, imported.chars[5].octave)
        // 【低音】scale 15..21 → 简谱 1..7、低八度点 -1
        assertEquals(1, imported.chars[6].jianpu); assertEquals(-1, imported.chars[6].octave)
        // 【休止符】scale 0 → 上游没定义 → 简谱留空（-1），但时间保留
        assertEquals(-1, imported.chars[7].jianpu)
        // 【没写 scale】只当时间槽，简谱留空
        assertEquals(-1, imported.chars[8].jianpu)
        // 【低音 7】scale 21 → 简谱 7、低八度点 -1
        assertEquals(7, imported.chars[9].jianpu); assertEquals(-1, imported.chars[9].octave)

        // 时间必须单调不减
        var prev = -1L
        for (c in imported.chars) {
            val s = c.startMs!!
            assertTrue(s >= prev, "音游数据的时间也要单调不减")
            prev = s
        }

        // ============================================
        // 【★ 长音 ≠ 一字多音】用户指正：[3,3] 前后相同的音阶 = 长音（一个音拖长），
        // 当完整单音处理 —— 一个字帧、简谱 = 那个音、文本不加连字符。
        // ============================================
        // 第三行：长(1) + 音[3,3]（长音！）+ 啊(5) → 3 个字（不是 4 个）
        assertEquals("长音啊", imported.text.split('\n')[2], "长音的行文本不加连字符（3 个字）")
        val longTone = imported.chars.first { it.text == "音" && it.startMs!! >= 9000L }
        assertEquals(9300L, longTone.startMs, "长音从 9000+300 开始")
        assertEquals(600L, longTone.durationMs, "★ 长音吃下整段时长（900~1500ms = 600ms）")
        assertEquals(3, longTone.jianpu, "简谱 = 那个音（scale 3）")
        assertEquals(0, longTone.octave, "中音不加点")
    }

    // ============================================
    // 【★ 长音 ≠ 一字多音】用户指正（2026-09-25）："[a,a] 这种中括号里前后相同的音符
    // 表示长音，不算一字多音，你当成完整单音处理就行"
    //   · [3,3] / [5,5,5]（前后相同）→ 长音：一个字帧、简谱 = 那个音、吃下整段、不加连字符
    //   · [5,6,7] / [3,5]（音阶不同）→ 一字多音：拆帧 + 歌词补 '-'
    // 实测影响：1201 第一行"透"的 [3,3] 原被拆成 2 个槽并补了 '-'，导致后面所有字错位一格。
    // ============================================
    @Test
    fun rhymeLongToneIsSingleNote() {
        val f = File("src/desktopTest/resources/rhyme/sample.json")
        val imported = LyricsImport.parse(f)
        // 样例第三行：长(1) + 音[3,3]（长音）+ 啊(5)
        val longTone = imported.chars.first { it.text == "音" }
        println("[长音] 音：start=${longTone.startMs} dur=${longTone.durationMs} 简谱=${longTone.jianpu} 八度=${longTone.octave}")
        assertEquals(3, longTone.jianpu, "长音的简谱 = 那个音（scale 3）")
        assertEquals(0, longTone.octave, "中音不加点")
        assertEquals(600L, longTone.durationMs, "★ 长音吃下整段时长（300~900 → 600ms），不拆成两个 300ms")
        // 长音的字在文本里只出现一次、**不带连字符**
        val line = imported.text.split('\n')[2]
        assertEquals("长音啊", line, "★ 长音不加连字符（3 个字，不是 4 个）")
        assertTrue(!line.contains("音-"), "长音后面不许出现 '-'：$line")
        // 对照：音阶不同的 Slur（穿 [5,6,7]）仍是一字多音（拆 3 帧 + 连字符）
        val chuanCount = imported.chars.count { it.text == "穿" }
        assertEquals(3, chuanCount, "音阶不同的 Slur 仍要拆成多帧")
        assertTrue(imported.text.contains("穿--"), "音阶不同的 Slur 仍要补连字符")
        // 整行槽数 = 字数（长音不额外占槽）
        assertEquals(3, imported.chars.count { it.startMs!! >= 9000L }, "长音行的槽数 = 字数 = 3")
    }

    // ============================================
    // 【第四关】LRC：载歌词 + 【行级时间参考】（用户 2026-09-25 需求：逐句解析）+ 元信息
    // ============================================
    @Test
    fun lrcImportsTextOnly() {
        val lrc = """
            [ti:七夕]
            [ar:银临]
            [offset:0]
            [00:16.618]万家穿针乞巧心系檀郎
            [00:20.995][01:35.102]丝竹悠扬我对婵娟焚香
            [00:25.000]
        """.trimIndent()
        val imported = LyricsImport.parseBytes("test.lrc", lrc.toByteArray(Charsets.UTF_8))
        println("[LRC 导入] 来源 = ${imported.source} 提示 = ${imported.warning}")
        assertEquals("七夕", imported.title)
        assertEquals("银临", imported.artist)
        // ★ 一行多个时间标签 = 同一句重复唱 → 每个标签展开成一行（行时间才一一对应）
        assertEquals(
            "万家穿针乞巧心系檀郎\n丝竹悠扬我对婵娟焚香\n丝竹悠扬我对婵娟焚香",
            imported.text,
            "多时间标签的行要按标签数展开成多行",
        )
        assertTrue(!imported.hasTiming, "LRC 不带逐字时间（只有行时间）")
        println("[LRC 导入] text 行 = ${imported.text.split('\n').size}，lineStartsMs = ${imported.lineStartsMs}")
        // 【行级时间参考】每行的时间标签都收进来（毫秒，与 text 的行一一对应）
        assertEquals(3, imported.lineStartsMs.size, "应有 3 行时间（多标签行展开成 2 行）")
        assertEquals(16618L, imported.lineStartsMs[0], "第一行 = 16.618s")
        assertEquals(20995L, imported.lineStartsMs[1], "第二行 = 20.995s")
        assertEquals(95102L, imported.lineStartsMs[2], "展开的第三行 = 1:35.102 = 95.102s")
        assertTrue(imported.hasLineTiming, "行时间应可用（逐句铺稿的数据源）")
        assertNotNull(imported.warning, "应提示用户 LRC 只有行级时间")
    }

    // ============================================
    // 【第五关】纯文本 & 编码兜底 & 错误路径
    // ============================================
    @Test
    fun plainTextAndEncodingFallbacks() {
        // 纯文本：跳过空白，保留每行
        val txt = LyricsImport.parseBytes("a.txt", "第一行\n第二 行\n".toByteArray(Charsets.UTF_8))
        assertEquals("第一行\n第二 行\n", txt.text)
        assertEquals("第一行第二行", txt.chars.joinToString("") { it.text })
        assertTrue(!txt.hasTiming)

        // GBK 编码的中文歌词要能读出来（Windows 上大量这种文件）
        val gbk = "[ti:测试]\n[00:01.00]中文歌词\n".toByteArray(charset("GBK"))
        val fromGbk = LyricsImport.parseBytes("b.lrc", gbk)
        assertEquals("中文歌词", fromGbk.text, "GBK 歌词也要能正确解码")

        // 坏文件：不是 JSON 却当成 .json → 给中文报错，不抛原始英文异常
        val err = runCatching { LyricsImport.parseBytes("bad.json", "not json".toByteArray()) }.exceptionOrNull()
        assertNotNull(err, "坏 JSON 应该报错")
        assertTrue(err.message!!.contains("JSON"), "错误信息应是中文说明：${err.message}")

        // 不存在的文件
        val err2 = runCatching { LyricsImport.parse(File("no-such-file.qrc")) }.exceptionOrNull()
        assertNotNull(err2)
        assertTrue(err2.message!!.contains("不存在"), "缺文件要有中文提示：${err2.message}")
    }

    // ============================================
    // 【第六关】QRC 导入到工程：字帧 / 文字 / 顺序 / 播放线
    // 直接调同步入口 applyImportedLyrics（异步包装由 openLyricsFile 负责，另有测试）
    // ============================================
    @Test
    fun qrcImportBuildsFramesAndText() {
        val s = TestAudio.state()
        val imported = LyricsImport.parse(File("src/desktopTest/resources/qrc/1001.qrc"))
        s.applyImportedLyrics(imported)
        println("[导入工程] ${s.statusMessage}")

        // 【注意】测试音频是合成 WAV（90 秒），而 QRC 是 3:46 的《七夕》——
        // 超出音频末尾的字会被丢掉（这是设计要求：字帧必须落在音频里）。
        // 所以这里断言"前 12 个字全都建出来了 + 多出来的部分被明确提示"，而不是全等。
        assertTrue(s.project.frameCount >= 12, "前 12 个字帧必须建出来（现在 ${s.project.frameCount}）")
        assertTrue(s.project.frameCount <= imported.chars.size, "不能凭空多出字帧")
        if (s.project.frameCount < imported.chars.size) {
            assertTrue(
                s.statusMessage.contains("跳过"),
                "有字超出音频被丢掉时，状态栏要说明：${s.statusMessage}",
            )
        }
        assertNull(tuner.model.orderViolation(s.project.chars), "导入后顺序不变式必须成立")

        // 前两个字：七@0ms、夕@474ms（40kHz 下 474ms = 18960 帧）
        assertEquals("七", s.project.lyricTextAt(0))
        assertEquals("夕", s.project.lyricTextAt(1))
        assertEquals(0L, s.project.chars[0].startFrame)
        assertEquals(Constants.msToFrames(474L, s.project.sampleRate), s.project.chars[1].startFrame)

        // 文字与字帧逐字对应（抽查前 12 个）
        for (i in 0 until minOf(12, s.project.frameCount)) {
            assertEquals(imported.chars[i].text, s.project.lyricTextAt(i), "第 $i 个槽显示的字")
        }
        // 选中第一个 + 播放线放到第一个字帧（方便立刻试听核对）
        assertEquals(0, s.project.selectedChar!!)
        assertEquals(s.project.chars[0].startFrame, s.position)
        // 【歌词框也要跟着换】导入会把歌词文本写进 state.lyricsText（歌词面板显示它）——
        // 不写的话用户会以为"导入没成功"（其实字帧都建好了）
        assertTrue(s.lyricsText.startsWith("七夕"), "导入后歌词框内容应换成导入的歌词：${s.lyricsText.take(20)}")
        // QRC 没有简谱 → 槽的简谱应该是空的
        assertEquals(tuner.model.JIANPU_EMPTY, s.project.chars[0].jianpu)
        // 全部字帧都必须落在音频长度内
        assertTrue(
            s.project.chars.all { it.endFrame <= s.project.totalFrames },
            "字帧不许超出音频末尾",
        )
    }

    // ============================================
    // 【第七关】音游谱面导入到工程：简谱/八度点直译 + 一字多音（Slur）不错位
    // ★ 这条是"载入音游数据来微调"的核心保障
    // ============================================
    @Test
    fun rhymeImportMapsScaleAndSlurToFrames() {
        val s = TestAudio.state()
        val imported = LyricsImport.parse(File("src/desktopTest/resources/rhyme/sample.json"))
        s.applyImportedLyrics(imported)
        println("[导入工程] ${s.statusMessage}")

        assertEquals(13, s.project.frameCount, "Slur 要展开成多个音（槽）；长音行 3 个字 3 个槽")
        assertNull(tuner.model.orderViolation(s.project.chars), "导入后顺序不变式必须成立")
        // 简谱/八度点直译（中音不带点、高音 +1、低音 -1）
        assertEquals(1, s.project.chars[0].jianpu); assertEquals(0, s.project.chars[0].jianpuOctave)
        assertEquals(3, s.project.chars[1].jianpu)
        assertEquals(1, s.project.chars[5].jianpu); assertEquals(1, s.project.chars[5].jianpuOctave)    // scale 8 = 高音 1
        assertEquals(1, s.project.chars[6].jianpu); assertEquals(-1, s.project.chars[6].jianpuOctave)   // scale 15 = 低音 1
        assertEquals(7, s.project.chars[9].jianpu); assertEquals(-1, s.project.chars[9].jianpuOctave)   // scale 21 = 低音 7
        // ★ 一字多音："穿" 占 3 个槽（2/3/4），第 5 个槽必须回到"针"（不错位）
        assertEquals("穿", s.project.lyricTextAt(2))
        assertEquals("穿", s.project.lyricTextAt(3))
        assertEquals("穿", s.project.lyricTextAt(4))
        assertEquals("针", s.project.lyricTextAt(5))
        assertEquals("乞", s.project.lyricTextAt(6))
        // 文本里补了连字符 → 8 个字 / 10 个音符槽
        assertEquals(11, s.project.lyricCount, "8 个旧字 + 长音行 3 个字")
        assertEquals(13, s.project.totalNoteSlots, "10 个旧音槽 + 长音行 3 个（[3,3] 长音算 1 个槽）")
        // 时间：穿 的三个音各 300ms（1800/2100/2400ms）
        assertEquals(Constants.msToFrames(1800L, s.project.sampleRate), s.project.chars[2].startFrame)
        assertEquals(Constants.msToFrames(2100L, s.project.sampleRate), s.project.chars[3].startFrame)
        assertEquals(Constants.msToFrames(2400L, s.project.sampleRate), s.project.chars[4].startFrame)
    }

    // ============================================
    // 【第八关】没有音频时导入：只载歌词，不建字帧（并明确告诉用户原因）
    // ============================================
    @Test
    fun importWithoutAudioKeepsLyricsOnly() {
        val s = tuner.app.TunerState()   // 空状态：没有音频
        val imported = LyricsImport.parse(File("src/desktopTest/resources/qrc/1001.qrc"))
        s.applyImportedLyrics(imported)
        println("[无音频导入] ${s.statusMessage}")

        assertTrue(s.project.lyricCount > 300, "歌词文本要载进来")
        assertEquals(0, s.project.frameCount, "时间轴长度是 0，不能建字帧")
        assertTrue(s.statusMessage.contains("音频还没载入"), "状态栏要说清楚：${s.statusMessage}")
    }

    // ============================================
    // 【第九关】只有部分字带时间 → 不建字帧（否则文字会错位）
    // ============================================
    @Test
    fun partialTimingDoesNotBuildFrames() {
        val s = TestAudio.state()
        val partial = ImportedLyrics(
            text = "甲乙丙",
            chars = listOf(
                ImportedChar("甲", startMs = 1000L, durationMs = 300L),
                ImportedChar("乙"),                                  // 没有时间
                ImportedChar("丙", startMs = 2000L, durationMs = 300L),
            ),
            source = "测试用部分时间",
        )
        s.applyImportedLyrics(partial)
        println("[部分时间导入] ${s.statusMessage}")

        assertEquals(0, s.project.frameCount, "部分字有时间时不能建字帧")
        assertTrue(s.statusMessage.contains("错位"), "状态栏要说明为什么不建帧：${s.statusMessage}")
        assertEquals("甲乙丙", s.lyricsText, "歌词文本还是要载进来")
    }

    // ============================================
    // 【第十关】异步入口真的能载入（openLyricsFile 走后台协程）
    // ============================================
    @Test
    fun openLyricsFileLoadsInBackground() {
        val s = TestAudio.state()
        s.openLyricsFile("src/desktopTest/resources/rhyme/sample.json")
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline && s.project.frameCount == 0) Thread.sleep(50)
        println("[异步导入] ${s.statusMessage}")
        assertEquals(13, s.project.frameCount, "异步导入应在 15 秒内完成：${s.statusMessage}")
        assertTrue(!s.isLoading, "导入完成后'处理中'要收掉")
    }
}

