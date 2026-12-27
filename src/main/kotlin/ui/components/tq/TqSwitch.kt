package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ui.theme.MxtDimens
import ui.theme.TqTheme

/** A controlled on/off setting. Its containing field supplies the accessible label. */
@Composable
fun TqSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    changed: Boolean = false,
) {
    val colors = TqTheme.colors
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    val pressed by interactions.collectIsPressedAsState()
    val track = when {
        checked -> colors.violetFill
        enabled && pressed -> colors.controlPressed
        enabled && hovered -> colors.controlHover
        else -> colors.quietFill
    }
    val edge = when {
        changed -> colors.cellChanged
        enabled && (hovered || pressed) -> colors.controlEdgeHover
        else -> colors.outlineBorder
    }
    val thumb = when {
        !checked -> colors.text3
        colors.isDark -> colors.violet
        else -> colors.signalEdge.compositeOver(colors.plate1)
    }
    Box(
        modifier = modifier
            .size(MxtDimens.sizeTab)
            .alpha(if (enabled) 1f else 0.45f)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                interactionSource = interactions,
                indication = null,
                onValueChange = onCheckedChange,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(MxtDimens.sizeTab, MxtDimens.sizeChip)
                .tqFocusRing(focused = enabled && focused, color = colors.text)
                .background(track, TqShapes.Pill)
                .border(1.dp, edge, TqShapes.Pill)
                .padding(horizontal = 3.dp),
            contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(Modifier.size(MxtDimens.sizeCheck).background(thumb, TqShapes.Pill))
        }
    }
}
