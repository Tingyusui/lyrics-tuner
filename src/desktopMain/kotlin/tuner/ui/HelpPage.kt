// ============================================
// 【HelpPage.kt】使用帮助（整页）—— 顶栏「帮助 → 使用帮助」（F1）打开
//
// 【用户要求（2026-10-04）】"给所有的操作逻辑做一个帮助页，当然也放在顶栏。那一堆文字就可以去掉了。"
// 以及 "主打简洁 UI，减少界面文字负担，清爽干净但功能全面。"
//
// 【为什么要把帮助做成"整页"而不是右下角一行小字】
//   · 打轴的操作很多（键盘、鼠标手势、混音、工程文件、自动功能），一行字塞不下，塞下了也没人看；
//   · 界面上常驻的说明文字占地方、还随窗口宽度被截断 —— 把它们**集中**到这里，界面就能清爽；
//   · 结构化（分节 + 快捷键单列）比一大段话好查：找"删除"直接看鼠标那节。
//
// 【内容从哪来】不是新编的，是把原来散在界面上的提示（传输条那一长串、左栏底下那两行）
// 全部搬进来，并按平台替换修饰键名（Shortcuts.hint / primaryName / altName）——
// 所以 mac 上看到的是 ⌘ 和 Option，Windows/Linux 上是 Ctrl 和 Alt。
// ============================================
package tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import love.yinlin.compose.ui.text.Text
import tuner.app.Shortcuts

// ============================================
// 【帮助内容】分节 + 条目（键 / 说明）—— 数据与界面分开，测试可以直接验内容
// ============================================
data class HelpEntry(val key: String, val what: String)
data class HelpSection(val title: String, val entries: List<HelpEntry>)

object HelpContent {

    /** 按平台生成（修饰键名走 Shortcuts，所以 mac 显示 ⌘ / Option） */
    fun sections(): List<HelpSection> {
        val primary = Shortcuts.primaryName      // ⌘ 或 Ctrl
        val alt = Shortcuts.altName              // Option 或 Alt
        return listOf(
            HelpSection(
                "播放与定位", listOf(
                    HelpEntry("空格", "播放 / 暂停"),
                    HelpEntry("← / →", "上一个 / 下一个字帧（环形，到底回到开头）"),
                    HelpEntry("Home / End", "跳到开头 / 结尾"),
                    HelpEntry("$primary+← / $primary+→", "微调播放位置 0.5ms（按住 Shift 是 10ms）"),
                    HelpEntry("单击空白", "把播放条定位到那里"),
                )
            ),
            HelpSection(
                "打轴（核心操作）", listOf(
                    HelpEntry("$alt+左键点波形", "每点一下加一个字帧（一个字帧 = 一个音符槽）"),
                    HelpEntry("单击字帧", "定位到它并选中"),
                    HelpEntry("$primary+单击字帧", "只选中，不动播放条"),
                    HelpEntry("拖动字帧边界", "改这个槽的起止时间"),
                    HelpEntry("右键点字帧", "删除它（要「干净地」点：按住别动、松开才算）"),
                    HelpEntry("数字键 1~7", "给选中的字帧填简谱（0 = 休止符）"),
                    HelpEntry("↑ / ↓", "简谱升 / 降八度（加点）"),
                    HelpEntry("$primary+Z", "撤回上一次删除"),
                )
            ),
            HelpSection(
                "波形视图", listOf(
                    HelpEntry("滚轮", "左右平移时间轴"),
                    HelpEntry("$primary+滚轮", "缩放时间轴（以鼠标位置为中心）"),
                    HelpEntry("拖动标尺下沿", "平移；拖动边界改视窗"),
                    HelpEntry("谱图开关", "钢琴窗底下显示音频旋律热力图（跟当前音轨走）"),
                )
            ),
            HelpSection(
                "混音（M / S）", listOf(
                    HelpEntry("M", "Mute：静音这一条线（钢琴 / 伴奏各一个）"),
                    HelpEntry("S", "Solo：只留这一条线，其它线自动静音（可以多条一起 S）"),
                    HelpEntry("M 与 S 同时按下", "以 M 为准 —— 明确静音了就不会意外出声"),
                    HelpEntry("音量滑块", "这条线的音量（钢琴走 MIDI 音量、伴奏走采样缩放，三平台一致）"),
                )
            ),
            HelpSection(
                "工程文件（.rachel）", listOf(
                    HelpEntry("第一次：导出为 .rachel…", "MOD 文件夹是只读来源；要留下打轴成果必须先导出一次"),
                    HelpEntry("$primary+S", "保存到当前 .rachel（还没导出过会提示先导出）"),
                    HelpEntry("Shift+$primary+S", "导出为…（另存为）"),
                    HelpEntry("关闭程序时", "有未保存改动会先问：保存并退出 / 不保存退出 / 取消"),
                    HelpEntry("自动保存", "默认关；打开后「最后一次编辑 2 秒没再动」自动保存一次"),
                    HelpEntry("导出的文件里有什么", "BASE 五项齐全（config/audio/record/background/lyrics）"
                        + " + rhyme 音游配置（我们打的轴）+ tuner（本程序自己的完整工程数据）"),
                )
            ),
            HelpSection(
                "自动功能", listOf(
                    HelpEntry("捕捉字头", "自动在音频起音处建字帧（先粗后细）"),
                    HelpEntry("自动填谱", "按音频音高自动填简谱（人声轨最准）"),
                    HelpEntry("测调性", "自动猜主音（试唱时对不上就先测一下）"),
                    HelpEntry("音轨切换", "原曲 → 纯人声 → 纯伴奏（纯人声 = 原曲 − 伴奏，谱图也跟着变干净）"),
                )
            ),
            HelpSection(
                "出问题了", listOf(
                    HelpEntry("没声音", "先看状态栏是不是「静音时钟」；再检查 M 是不是按下了"),
                    HelpEntry("声音有延迟", "状态栏有缓冲毫秒；换更小的缓冲或换个输出设备"),
                    HelpEntry("界面卡住 / 崩溃", "工作目录下有 crash.log（记录了线程与异常）"),
                    HelpEntry("快捷键没反应", "先点一下波形区（键盘焦点在输入框时，快捷键会让位给打字）"),
                )
            ),
        )
    }

    /** 纯文本形式（测试/搜索用：把所有条目拼成一段） */
    fun allText(): String = sections().joinToString("\n") { sec ->
        sec.title + "\n" + sec.entries.joinToString("\n") { "${it.key} — ${it.what}" }
    }
}

// ============================================
// 【HelpOverlay】帮助整页：半透明遮罩 + 居中面板 + 分节内容（可滚动）
//   关闭方式：右上角「关闭」、点遮罩空白、Esc / F1（键盘在 KeyBindings 里处理）
// ============================================
@Composable
fun HelpOverlay(onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.laneBg.copy(alpha = 0.86f))       // 遮罩：压暗背景（帮助是"模式"，要专注）
            .clickable(onClick = onClose),                        // 点空白处也能关（不用非得点按钮）
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.72f)                              // 宽一点好读，但不铺满（看得见后面还有界面）
                .fillMaxHeight(0.86f)
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.rulerBg)
                .border(1.dp, Palette.laneBorder, RoundedCornerShape(12.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,                // 无涟漪：面板不是按钮
                    onClick = { },                    // ★ 真正消费掉点击：点面板内部不该把整页帮助关掉
                    //（旧写法 enabled=false 的 clickable 不消费事件 —— 点面板文字会穿透到
                    //  下面那层"点空白关闭"的遮罩上，帮助页整个被误关；这里改成真消费）
                )
                .padding(16.dp),
        ) {
            // 【标题行】标题 + 右上角关闭
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("使用帮助", color = Palette.charSelected, fontSize = Font.title)
                Text(
                    text = "   （按 F1 或 Esc 关闭 · 所有操作都在这里）",
                    color = Palette.iconFg.copy(alpha = 0.6f),
                    fontSize = Font.small,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Palette.laneBg)
                        .border(1.dp, Palette.laneBorder, RoundedCornerShape(6.dp))
                        .clickable(onClick = onClose)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("关闭", color = Palette.iconFg, fontSize = Font.normal)
                }
            }

            // 【分节内容】两列排布：左边键盘/鼠标，右边工程/自动功能 —— 一屏能看完大半
            val sections = HelpContent.sections()
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (sec in sections.take(4)) HelpSectionView(sec)
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (sec in sections.drop(4)) HelpSectionView(sec)
                }
            }
        }
    }
}

/** 一节：橙色小节标题 + 若干「键 → 说明」行 */
@Composable
private fun HelpSectionView(sec: HelpSection) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(sec.title, color = Palette.charSelected, fontSize = Font.normal)
        for (e in sec.entries) {
            Row(verticalAlignment = Alignment.Top) {
                // 键名列固定宽：右边的说明能对齐成一栏，扫读快（比一段话好找）
                Text(
                    text = e.key,
                    color = Palette.note,
                    fontSize = Font.small,
                    modifier = Modifier.width(150.dp),
                )
                Text(e.what, color = Palette.iconFg.copy(alpha = 0.9f), fontSize = Font.small)
            }
        }
    }
}
