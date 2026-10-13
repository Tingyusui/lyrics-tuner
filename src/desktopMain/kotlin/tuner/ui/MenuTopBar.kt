// Win/Linux 的标题栏：框架 DefaultTopBar 的样式 + 标题旁内嵌下拉菜单（VS Code 风格）。
// macOS 不走这里：它的菜单在屏幕顶部系统菜单栏（app/NativeMenuBar.kt 的 Swing 路）。
// 菜单内容三平台共用 app/NativeMenuBar.kt 的 model()；这里只负责"把模型画成 Compose"。
package tuner.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import love.yinlin.compose.Colors
import love.yinlin.compose.DefaultTopBarActions
import love.yinlin.compose.LocalColorVariant
import love.yinlin.compose.Theme
import love.yinlin.compose.WindowController
import love.yinlin.compose.bold
import love.yinlin.compose.ui.container.SurfaceContainer
import love.yinlin.compose.ui.container.ThemeContainer
import love.yinlin.compose.ui.image.Icon
import love.yinlin.compose.ui.text.SimpleEllipsisText
import love.yinlin.compose.ui.text.Text
import tuner.app.MenuEntry
import tuner.app.NativeMenuBar
import tuner.app.TopMenu
import tuner.app.TunerState

// 菜单按钮在框架 DragArea 里：单击开菜单没问题，双击会连带触发"最大化切换"（框架行为，与点标题栏空白一致）。
@Composable
fun MenuTopBar(controller: WindowController, state: TunerState, onExit: () -> Unit) {
    // 与 DefaultTopBar 同一套画法：primaryContainer 纵向渐变 + value9 内边距
    val backgroundColor = Theme.color.primaryContainer
    val bgBrush = remember(backgroundColor) {
        Brush.verticalGradient(colors = listOf(backgroundColor.copy(alpha = 0.75f), backgroundColor))
    }

    ThemeContainer {
        Row(
            modifier = Modifier.fillMaxWidth().background(bgBrush).padding(Theme.padding.value9),
            horizontalArrangement = Arrangement.spacedBy(Theme.padding.h9),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = controller.iconPainter,
                color = Colors.Unspecified,
                modifier = Modifier.size(Theme.size.smallIcon)
            )
            SimpleEllipsisText(text = controller.title, style = Theme.typography.v7.bold)

            // 菜单吃光中间的空余，把窗口按钮挤到最右；勾选态在弹出时读 state（lambda），永远不会停在旧值
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (menu in NativeMenuBar.model(state)) TopMenuButton(menu)
            }

            DefaultTopBarActions(controller, onExit)
        }
    }
}

@Composable
private fun TopMenuButton(menu: TopMenu) {
    var open by remember { mutableStateOf(false) }
    // 弹窗锚在按钮左上角，要加上按钮高度才不会盖住按钮
    var anchorHeight by remember { mutableIntStateOf(0) }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    Box(
        modifier = Modifier
            .onGloballyPositioned { anchorHeight = it.size.height }
            .clip(RoundedCornerShape(6.dp))
            .background(
                if (open || hovered) Theme.color.onContainer.copy(alpha = 0.12f) else Color.Transparent
            )
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = LocalIndication.current) { open = !open }
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(menu.label, style = Theme.typography.v7)
        if (open) {
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, anchorHeight),
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
            ) {
                // 弹窗是"表面"语境：SurfaceContainer 让文字色跟着 onSurface 走（按钮栏是 onContainer 语境）
                SurfaceContainer {
                    Column(
                        modifier = Modifier
                            .width(IntrinsicSize.Max)
                            .heightIn(max = 520.dp)
                            .shadow(12.dp, RoundedCornerShape(8.dp))
                            .background(Theme.color.surface, RoundedCornerShape(8.dp))
                            .border(1.dp, Theme.color.outline.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 4.dp)
                    ) {
                        for (entry in menu.entries) MenuEntryRow(entry, indent = false, close = { open = false })
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuEntryRow(entry: MenuEntry, indent: Boolean, close: () -> Unit) {
    when (entry) {
        is MenuEntry.Action -> ItemRow(null, entry.label, entry.hint, indent) { entry.onClick(); close() }
        is MenuEntry.Check -> ItemRow(if (entry.checked()) "✓" else null, entry.label, null, indent) {
            entry.onToggle(!entry.checked()); close()
        }
        is MenuEntry.Radio -> ItemRow(if (entry.selected()) "●" else null, entry.label, null, indent) {
            entry.onSelect(); close()
        }
        // 子菜单不做真二级弹窗：组标题 + 缩进项（只有"音轨"一处用到，平了反而好读）
        is MenuEntry.SubMenu -> {
            Text(
                entry.label,
                modifier = Modifier.padding(start = 10.dp, top = 4.dp, bottom = 2.dp),
                color = LocalColorVariant.current,
                style = Theme.typography.v8
            )
            for (sub in entry.entries) MenuEntryRow(sub, indent = true, close = close)
        }
        MenuEntry.Separator -> Box(
            Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp)
                .background(Theme.color.outline.copy(alpha = 0.3f))
        )
    }
}

@Composable
private fun ItemRow(indicator: String?, label: String, hint: String?, indent: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .hoverable(interaction)
            .background(if (hovered) Theme.color.primary.copy(alpha = 0.15f) else Color.Transparent)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, onClick = onClick)
            .padding(start = if (indent) 26.dp else 10.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(indicator ?: "", modifier = Modifier.width(16.dp), style = Theme.typography.v7)
        Text(label, modifier = Modifier.weight(1f), style = Theme.typography.v7)
        if (hint != null) {
            Text(hint, modifier = Modifier.padding(start = 24.dp), color = LocalColorVariant.current, style = Theme.typography.v8)
        }
    }
}
