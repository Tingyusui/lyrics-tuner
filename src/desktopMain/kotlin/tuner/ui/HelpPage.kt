// 使用帮助（整页）：顶栏「帮助 → 使用帮助」或 F1 打开。
// 界面上的常驻说明文字都集中到这里 —— 界面上只留图标 + 悬停注释，才不会把打轴的地方挤没。
package tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import love.yinlin.compose.ui.text.Text
import tuner.app.Shortcuts

data class HelpEntry(val key: String, val what: String)
data class HelpSection(val title: String, val entries: List<HelpEntry>)

object HelpContent {

    /** 按平台生成条目（修饰键名走 Shortcuts：mac 显示 ⌘ / Option） */
    fun sections(): List<HelpSection> {
        val primary = Shortcuts.primaryName
        val alt = Shortcuts.altName
        return listOf(
            HelpSection(
                "界面", listOf(
                    HelpEntry("顶部一行", "播放 ⏮ ▶ ⏭ · 时间 · 混音（钢琴/伴奏 音量 + M/S）· 谱图阈值"),
                    HelpEntry("鼠标悬停", "控件是干什么的，写在窗口左下角"),
                    HelpEntry("标题栏菜单", "其余全部功能：文件 / 编辑 / 播放 / 调性 / 打轴 / 视图 / 帮助（macOS 在屏幕顶部菜单栏）"),
                )
            ),
            HelpSection(
                "播放与定位", listOf(
                    HelpEntry("空格", "播放 / 暂停"),
                    HelpEntry("← / →", "上一个 / 下一个字帧（只选中 + 视图滚过去，不动播放条；环形）"),
                    HelpEntry("Tab / ⇧Tab", "下一个 / 上一个字帧（选中并把播放条也带过去；环形）"),
                    HelpEntry("Home / End", "跳到开头 / 结尾"),
                    HelpEntry("$primary+← / $primary+→", "微调选中字帧的时间 0.5ms（按住 Shift 是 10ms）"),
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
                    HelpEntry("Shift+0", "清空选中字帧的简谱"),
                    HelpEntry("Delete / Backspace", "删除选中的字帧（或变调关键帧）"),
                    HelpEntry("+ / −", "选中变调关键帧时，升降 1 个半音"),
                    HelpEntry("$primary+Z", "撤回上一步编辑（⇧$primary+Z 重做）"),
                    HelpEntry("打轴菜单", "捕捉字头 / 自动填谱 / 结尾吸附 / 整体八度 / 找重复段 / 谱面检查"),
                )
            ),
            HelpSection(
                "波形视图", listOf(
                    HelpEntry("滚轮", "左右平移时间轴"),
                    HelpEntry("$primary+滚轮", "缩放时间轴（以鼠标位置为中心）"),
                    HelpEntry("拖动标尺下沿", "平移；拖动边界改视窗"),
                    HelpEntry("视图 → 旋律谱图", "钢琴窗底下显示音频旋律热力图（跟当前音轨走）"),
                    HelpEntry("视图 → 音轨", "原曲 / 纯人声（原曲 − 伴奏）/ 纯伴奏"),
                    HelpEntry("视图 → 钢琴窗八度", "PageUp / PageDown 换音区"),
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
                    HelpEntry("第一次：文件 → 导出为 .rachel…", "MOD 文件夹是只读来源；要留下打轴成果必须先导出一次"),
                    HelpEntry("$primary+S", "保存到当前 .rachel（还没导出过会提示先导出）"),
                    HelpEntry("Shift+$primary+S", "导出为…（另存为）"),
                    HelpEntry("关闭程序时", "有未保存改动会先问：保存并退出 / 不保存退出 / 取消"),
                    HelpEntry("视图 → 自动保存", "默认关；打开后「最后一次编辑 2 秒没再动」自动保存一次"),
                    HelpEntry("导出的文件里有什么", "BASE 五项齐全（config/audio/record/background/lyrics）"
                        + " + rhyme 音游配置（我们打的轴）+ tuner（本程序自己的完整工程数据）"),
                )
            ),
            HelpSection(
                "自动功能", listOf(
                    HelpEntry("捕捉字头", "自动在音频起音处建字帧（先粗后细）"),
                    HelpEntry("自动填谱", "按音频音高自动填简谱（人声轨最准）"),
                    HelpEntry("调性 → 自动测调性", "自动猜主音（试唱时对不上就先测一下）"),
                    HelpEntry("调性", "给整首歌定主音（简谱 1 = 主音）；换调 = 全曲简谱同时移调"),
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

    /** 纯文本形式（测试/搜索用） */
    fun allText(): String = sections().joinToString("\n") { sec ->
        sec.title + "\n" + sec.entries.joinToString("\n") { "${it.key} — ${it.what}" }
    }
}

/** 帮助整页：半透明遮罩 + 居中面板 + 分节内容。点遮罩空白 / 关闭 / Esc / F1 都能关。 */
@Composable
fun HelpOverlay(onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.laneBg.copy(alpha = 0.86f))
            .clickable(onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.72f)
                .fillMaxHeight(0.86f)
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.rulerBg)
                .border(1.dp, Palette.laneBorder, RoundedCornerShape(12.dp))
                .clickable(enabled = false) { }   // 吃掉点击：点面板内部不该关闭
                .padding(16.dp),
        ) {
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

            // 两列排布，一屏能看完大半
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

@Composable
private fun HelpSectionView(sec: HelpSection) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(sec.title, color = Palette.charSelected, fontSize = Font.normal)
        for (e in sec.entries) {
            Row(verticalAlignment = Alignment.Top) {
                // 键名列固定宽：说明对齐成一栏，扫读快
                Text(e.key, color = Palette.note, fontSize = Font.small, modifier = Modifier.width(150.dp))
                Text(e.what, color = Palette.iconFg.copy(alpha = 0.9f), fontSize = Font.small)
            }
        }
    }
}
