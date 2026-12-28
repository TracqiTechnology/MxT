package ui.components.tq

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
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
 * (#A98BFF) underline, others tq-text-2 (lifting to tq-text on hover). `Role.Tab`, selectable, carries
 * [label]; [trailing] is an optional badge after the label and [status] an optional 6 dp dot after both.
 */
@Composable
fun TqTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    status: TqStepStatus = TqStepStatus.NONE,
) {
    val colors = TqTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()
    val textColor = when {
        !enabled -> colors.text3.copy(alpha = 0.5f)
        selected || isHovered -> colors.text
        else -> colors.text2
    }
    Row(
        modifier = modifier
            .stepStatusSemantics(status)
            .heightIn(min = 44.dp)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Tab,
                onClick = onClick,
            )
            .drawBehind {
                if (selected) {
                    val h = 2.dp.toPx()
                    drawRect(colors.violet, topLeft = Offset(0f, size.height - h), size = Size(size.width, h))
                }
                if (isFocused && enabled) {
                    val strokePx = 2.dp.toPx()
                    val inset = 2.dp.toPx() + strokePx / 2f
                    val radius = 6.dp.toPx()
                    drawRoundRect(
                        color = colors.text,
                        topLeft = Offset(inset, inset),
                        size = Size(size.width - inset * 2f, size.height - inset * 2f),
                        cornerRadius = CornerRadius(radius, radius),
                        style = Stroke(width = strokePx),
                    )
                }
            }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(text = label, style = TqTheme.typography.labelMedium, color = textColor, maxLines = 1)
        trailing?.invoke()
        StepStatusDot(status)
    }
}
