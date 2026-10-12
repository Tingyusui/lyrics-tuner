// 谱面检查明细面板：statusMessage 一行放不下几十条，检查完把列表摊在这里。
// 只读不改 —— 关掉 / 点空白 / Esc 都只是收起面板，绝不动工程数据。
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
import tuner.app.ChartCheck
import tuner.app.ChartIssue

@Composable
fun ChartReportOverlay(issues: List<ChartIssue>, onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.laneBg.copy(alpha = 0.86f))
            .clickable(onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.62f)
                .fillMaxHeight(0.8f)
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.rulerBg)
                .border(1.dp, Palette.laneBorder, RoundedCornerShape(12.dp))
                .clickable(enabled = false) { }   // 吃掉点击：点面板内部不该关闭
                .padding(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("谱面检查", color = Palette.charSelected, fontSize = Font.title)
                Text(
                    text = "   " + ChartCheck.summary(issues),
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

            if (issues.isEmpty()) {
                Text(
                    "✓ 没有发现问题",
                    color = Palette.note,
                    fontSize = Font.body,
                    modifier = Modifier.padding(top = 24.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (issue in issues) {
                        Row(verticalAlignment = Alignment.Top) {
                            Text(
                                text = if (issue.fatal) "必改" else "建议",
                                color = if (issue.fatal) Palette.issueFatal else Palette.issueSoft,
                                fontSize = Font.small,
                                modifier = Modifier.width(46.dp),
                            )
                            Text(
                                text = issue.message,
                                color = Palette.iconFg.copy(alpha = 0.92f),
                                fontSize = Font.small,
                            )
                        }
                    }
                }
            }
        }
    }
}
