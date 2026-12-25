package ui.components.tq

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

private const val LinkDisabledAlpha = 0.45f

/**
 * Inline amber text action (ChromeButtons: "Change logs"): mixed-case mono 12 sp SemiBold,
 * brightening on hover, with pressed, unclipped keyboard focus ring, and disabled states.
 * Exposes `Role.Button` and carries [text] as its label.
 */
@Composable
fun TqLink(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = TqTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()

    val color = when {
        !enabled -> colors.primaryText.copy(alpha = LinkDisabledAlpha)
        isPressed -> colors.primaryText.copy(alpha = 0.80f)
        isHovered -> colors.primaryTextHover
        else -> colors.primaryText
    }

    Box(
        modifier = modifier
            .heightIn(min = 24.dp)
            .tqFocusRing(focused = isFocused && enabled, color = colors.text, cornerRadius = 4.dp)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = text,
            style = TqTheme.typography.labelMedium,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Inline grey text action (ChromeButtons: "from Rev. 323"): mixed-case mono 12 sp SemiBold in
 * `text3`, lifting to `text` on hover, with optional subtle underline for inline prose use.
 * Exposes `Role.Button` and carries [text] as its label.
 */
@Composable
fun TqQuietLink(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    underline: Boolean = false,
) {
    val colors = TqTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()

    val color = when {
        !enabled -> colors.text3.copy(alpha = LinkDisabledAlpha)
        isPressed -> colors.text2
        isHovered -> colors.text
        else -> colors.text3
    }
    val underlineColor = colors.ink.copy(alpha = if (enabled) 0.30f else 0.14f)

    Box(
        modifier = modifier
            .heightIn(min = 24.dp)
            .tqFocusRing(focused = isFocused && enabled, color = colors.text, cornerRadius = 4.dp)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = text,
            style = TqTheme.typography.labelMedium,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (underline) {
                Modifier.drawBehind {
                    val stroke = 1.dp.toPx()
                    val y = size.height + 2.dp.toPx()
                    drawLine(underlineColor, Offset(0f, y), Offset(size.width, y), strokeWidth = stroke)
                }
            } else {
                Modifier
            },
        )
    }
}
