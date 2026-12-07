package ui.components.tq

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

/**
 * Tab strip (design-system.md, "Tabs"): a row of [TqTab]s with a bottom hairline (tq-line) that
 * scrolls horizontally. Put [TqTab]s in [content].
 */
@Composable
fun TqTabStrip(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val colors = TqTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .drawBehind {
                drawRect(colors.line, topLeft = Offset(0f, size.height - density), size = Size(size.width, density))
            }
            .horizontalScroll(rememberScrollState())
            .selectableGroup(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
        content = content,
    )
}

/**
 * One tab: mono 12 px 600 label, at least 44 px high; the selected tab is tq-text with a 2 px violet
 * (#A98BFF) underline, others tq-text-2. `Role.Tab`, selectable, carries [label]; [trailing] is
 * an optional badge after the label.
 */
@Composable
fun TqTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = TqTheme.colors
    val textColor = when {
        !enabled -> colors.text3.copy(alpha = 0.5f)
        selected -> colors.text
        else -> colors.text2
    }
    Row(
        modifier = modifier
            .heightIn(min = 44.dp)
            .selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick)
            .drawBehind {
                if (selected) {
                    val h = 2.dp.toPx()
                    drawRect(colors.violet, topLeft = Offset(0f, size.height - h), size = Size(size.width, h))
                }
            }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(text = label, style = TqTheme.typography.labelMedium, color = textColor, maxLines = 1)
        trailing?.invoke()
    }
}
