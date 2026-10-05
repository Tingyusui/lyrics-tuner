// 全界面字号唯一来源：所有"为了放字而定的高度"都要走 Font.scaled(dp)，否则字大了容器还是原高、字被裁掉。
package tuner.ui

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object Font {
    val tiny = 12.sp
    val small = 13.sp
    val normal = 14.sp
    val body = 15.sp
    val title = 16.sp

    // 字号是 1.2 倍，但界面里还夹着滑块/按钮/图标，整体 1.15 倍最稳妥
    const val SCALE = 1.15f

    fun scaled(dp: Int): androidx.compose.ui.unit.Dp =
        (dp * SCALE).dp

    // 会随时间变化的数字必须用它：比例字体下"1"比"8"窄，时间每变一帧整行宽度就变，右边元素一起抖
    val mono = androidx.compose.ui.text.font.FontFamily.Monospace

    /** 启动自检日志用 */
    const val monoName = "Monospace（三平台通用族，各系统自行映射）"
}
