package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ui.theme.TqTheme

/** Button and picker pill sizes: 48 dp (pages/dialogs), 38 dp (plates/rows/write band), 28 dp (draft bar). */
enum class TqButtonSize { LARGE, MEDIUM, SMALL }

internal data class TqButtonSpec(
    val height: Dp,
    val horizontalPadding: Dp,
    val minWidth: Dp,
    val iconSize: Dp,
    val iconGap: Dp,
    val textStyle: TextStyle,
)

@Composable
internal fun TqButtonSize.spec(): TqButtonSpec {
    val labelLarge = TqTheme.typography.labelLarge
    return when (this) {
        TqButtonSize.LARGE -> TqButtonSpec(
            height = 48.dp,
            horizontalPadding = 22.dp,
            minWidth = 58.dp,
            iconSize = 18.dp,
            iconGap = 8.dp,
            textStyle = labelLarge,
        )
        TqButtonSize.MEDIUM -> TqButtonSpec(
            height = 38.dp,
            horizontalPadding = 16.dp,
            minWidth = 48.dp,
            iconSize = 16.dp,
            iconGap = 8.dp,
            textStyle = labelLarge,
        )
        TqButtonSize.SMALL -> TqButtonSpec(
            height = 28.dp,
            horizontalPadding = 12.dp,
            minWidth = 36.dp,
            iconSize = 14.dp,
            iconGap = 6.dp,
            textStyle = labelLarge.copy(fontSize = 11.sp, lineHeight = 11.sp, letterSpacing = 1.2.sp),
        )
    }
}

private const val DisabledAlpha = 0.45f

/**
 * Primary button (ChromeButtons): transparent pill with a 1 dp amber outline and uppercase amber label
 * (no filled background or outer glow). Supports [TqButtonSize] (`LARGE` 48 dp, `MEDIUM` 38 dp,
 * `SMALL` 28 dp) while keeping `small = true` mapped to [TqButtonSize.MEDIUM] for existing callers.
 * Exposes `Role.Button` and preserves [text] in source case as its accessibility label.
 */
@Composable
fun TqPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    small: Boolean = false,
    size: TqButtonSize = if (small) TqButtonSize.MEDIUM else TqButtonSize.LARGE,
    leadingIcon: ImageVector? = null,
) {
    val colors = TqTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()

    val containerColor = when {
        !enabled -> Color.Transparent
        isPressed -> colors.primaryPressed
        isHovered -> colors.primaryHover
        else -> Color.Transparent
    }
    val borderColor = when {
        !enabled -> colors.primaryEdge.copy(alpha = colors.primaryEdge.alpha * DisabledAlpha)
        isPressed || isHovered -> colors.primaryText
        else -> colors.primaryEdge
    }
    val contentColor = when {
        !enabled -> colors.primaryText.copy(alpha = DisabledAlpha)
        isPressed || isHovered -> colors.primaryTextHover
        else -> colors.primaryText
    }

    TqPillButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        size = size,
        leadingIcon = leadingIcon,
        interactionSource = interactionSource,
        isFocused = isFocused,
        containerColor = containerColor,
        borderColor = borderColor,
        contentColor = contentColor,
    )
}

/**
 * Secondary / outline button (ChromeButtons): transparent pill with a 1 dp neutral outline and
 * uppercase [ui.theme.TqColors.text] label; same sizes, states and semantics as [TqPrimaryButton].
 */
@Composable
fun TqOutlineButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    small: Boolean = false,
    size: TqButtonSize = if (small) TqButtonSize.MEDIUM else TqButtonSize.LARGE,
    leadingIcon: ImageVector? = null,
) {
    val colors = TqTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()

    val containerColor = when {
        !enabled -> Color.Transparent
        isPressed -> colors.controlPressed
        isHovered -> colors.controlHover
        else -> Color.Transparent
    }
    val borderColor = when {
        !enabled -> colors.outlineBorder.copy(alpha = colors.outlineBorder.alpha * DisabledAlpha)
        isPressed || isHovered -> colors.controlEdgeHover
        else -> colors.outlineBorder
    }
    val contentColor = if (enabled) colors.text else colors.text.copy(alpha = DisabledAlpha)

    TqPillButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        size = size,
        leadingIcon = leadingIcon,
        interactionSource = interactionSource,
        isFocused = isFocused,
        containerColor = containerColor,
        borderColor = borderColor,
        contentColor = contentColor,
    )
}

@Composable
private fun TqPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    size: TqButtonSize,
    leadingIcon: ImageVector?,
    interactionSource: MutableInteractionSource,
    isFocused: Boolean,
    containerColor: Color,
    borderColor: Color,
    contentColor: Color,
) {
    val colors = TqTheme.colors
    val spec = size.spec()
    Row(
        modifier = modifier
            .defaultMinSize(minWidth = spec.minWidth)
            .height(spec.height)
            .tqFocusRing(focused = isFocused && enabled, color = colors.text)
            .clip(TqShapes.Pill)
            .background(containerColor, TqShapes.Pill)
            .border(1.dp, borderColor, TqShapes.Pill)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = spec.horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                modifier = Modifier.size(spec.iconSize),
                tint = contentColor,
            )
            Spacer(Modifier.width(spec.iconGap))
        }
        UppercaseLabel(label = text, style = spec.textStyle, color = contentColor)
    }
}
