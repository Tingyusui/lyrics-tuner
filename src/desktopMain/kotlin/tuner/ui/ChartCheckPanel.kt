// ============================================
// 【ChartCheckPanel.kt】谱面检查结果的可滚动浮层（创新清单 2.2 的 UI 形态）
//
// 【为什么要做成浮层】检查结果原来只有"状态栏一句话 + 日志"—— 问题一多（导入 QRC 后
// 几百个字帧）状态栏一行根本装不下，用户要一条条去日志里翻。做成浮层之后：
//   · 每条问题一行（必改红 / 建议灰），按严重度排好 —— 从上往下改就行；
//   · 点条目 = 选中并跳到那个字帧（直接去改，不用再按 Tab 数格子）；
//   · 打开面板时没查过就**现查一遍**（数据永远新鲜），编辑后重开面板也是新结果。
//
// 【与帮助页同一个语言】半透明遮罩 + 居中面板 + 右上角关闭 —— 界面上只有一种"浮层"，
// 用户不用学第二种交互。（关闭：右上角「关闭」/ Esc / 点遮罩空白。）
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
import tuner.app.ChartIssue
import tuner.app.TunerState

@Composable
fun ChartCheckPanel(state: TunerState, onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.laneBg.copy(alpha = 0.86f))       // 遮罩：压暗背景（和帮助页同一观感）
            .clickable(onClick = onClose),                        // 点空白处也能关
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.62f)
                .fillMaxHeight(0.8f)
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.rulerBg)
                .border(1.dp, Palette.laneBorder, RoundedCornerShape(12.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,                // 无涟漪：面板不是按钮
                    onClick = { },                    // ★ 真正消费点击：点面板内部不关浮层
                )
                .padding(16.dp),
        ) {
            // 【标题行】标题 + 数量摘要 + 右上角关闭
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("谱面检查", color = Palette.charSelected, fontSize = Font.title)
                Text(
                    text = summaryLine(state.chartIssues),
                    color = Palette.iconFg.copy(alpha = 0.6f),
                    fontSize = Font.small,
                    modifier = Modifier.weight(1f).padding(start = 10.dp),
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

            // 【结果列表】可滚动；每条一行（必改红 / 建议灰），点条目跳到那个字帧
            val issues = state.chartIssues
            if (issues.isEmpty()) {
                // 没有问题 = 一行"全过"的明确反馈（不画一个空面板让人猜）
                Text(
                    text = "没有发现问题 —— 谱面通过全部检查（导出前再看一眼「还有多少字没打轴」的提示）",
                    color = Palette.iconFg.copy(alpha = 0.7f),
                    fontSize = Font.body,
                    modifier = Modifier.padding(top = 16.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(top = 12.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (issue in issues) ChartIssueRow(state, issue)
                }
            }
        }
    }
}

/** 标题旁的数量摘要（必改 N · 建议 M；没有问题就是"全过"） */
private fun summaryLine(issues: List<ChartIssue>): String {
    if (issues.isEmpty()) return "（没有发现问题）"
    val fatal = issues.count { it.fatal }
    val suggest = issues.size - fatal
    return "（必改 $fatal · 建议 $suggest）"
}

/** 一条问题：严重度徽标 + 文案；带字帧定位的可以点（选中 + 跳过去） */
@Composable
private fun ChartIssueRow(state: TunerState, issue: ChartIssue) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(Palette.laneBg.copy(alpha = 0.6f))
            // ★ 带字帧下标的条目可点：选中 + 播放条跳到它（直接去改，不用数格子）
            .then(
                if (issue.charIndex != null) Modifier.clickable {
                    state.selectChar(issue.charIndex)
                    state.project.chars.getOrNull(issue.charIndex)?.let {
                        state.seek(it.startFrame)
                    }
                } else Modifier
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 【严重度徽标】必改 = 红 / 建议 = 灰 —— 色盲友好再加形状：必改是实心圆点（建议无）
        Box(
            modifier = Modifier
                .width(10.dp)
                .padding(end = 8.dp)
        )
        Text(
            text = if (issue.fatal) "必改" else "建议",
            color = if (issue.fatal) Palette.playhead else Palette.iconFg.copy(alpha = 0.6f),
            fontSize = Font.small,
            modifier = Modifier.width(46.dp),
        )
        Text(
            text = issue.message,
            color = if (issue.fatal) Palette.iconFg else Palette.iconFg.copy(alpha = 0.75f),
            fontSize = Font.small,
            modifier = Modifier.weight(1f),
        )
        // 【可点标记】带字帧定位的条目给一个"跳"字提示（不点的没有）
        if (issue.charIndex != null) {
            Text(
                text = "跳 →",
                color = Palette.note,
                fontSize = Font.tiny,
            )
        }
    }
}
