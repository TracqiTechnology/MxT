package ui.components.tq

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ui.theme.TqTheme

private const val PickerDisabledAlpha = 0.45f

/**
 * Pill picker (`WriteBand`, `Med17FuelTrim`, `ChromeButtons`): displays the current choice in
 * mixed-case mono with a trailing chevron and opens a themed dropdown menu of [options]. The
 * selected option highlights in violet and the one the keyboard is on has a ring; choosing an item invokes
 * [onSelect] and closes the menu. [modifier] goes on the pill: to give the picker a weight, wrap it in a `Box`.
 */
@Composable
fun <T> TqPicker(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: (T) -> String = { it.toString() },
    enabled: Boolean = true,
    size: TqButtonSize = TqButtonSize.MEDIUM,
    optionTag: ((T) -> String)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    TqPicker(
        value = label(selected),
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier,
        enabled = enabled,
        size = size,
    ) {
        options.forEach { option ->
            key(option) {
                PickerOption(
                    text = label(option),
                    selected = option == selected,
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                    modifier = if (optionTag != null) Modifier.testTag(optionTag(option)) else Modifier,
                )
            }
        }
    }
}

/** One menu row: violet when [selected], ringed while the keyboard is on it. */
@Composable
internal fun PickerOption(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val colors = TqTheme.colors
    val shape = RoundedCornerShape(10.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()
    val fill = when {
        selected -> colors.violetFill
        isHovered -> colors.controlHover
        else -> Color.Transparent
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp)
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clip(shape)
            .background(fill)
            // Inside the row: tqFocusRing sits outside its component and would run into the next option.
            .then(if (isFocused) Modifier.border(2.dp, colors.text, shape) else Modifier)
            .pointerHoverIcon(PointerIcon.Hand)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = TqTheme.typography.bodyMedium,
            color = if (selected) colors.text else colors.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Controlled pill picker with custom [menuContent]. Exposes `Role.DropdownList` carrying [value]
 * as its label; blocks opening when [enabled] is false.
 */
@Composable
fun TqPicker(
    value: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: TqButtonSize = TqButtonSize.MEDIUM,
    menuContent: @Composable ColumnScope.() -> Unit,
) {
    val colors = TqTheme.colors
    val spec = size.spec()
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()

    val containerColor = when {
        !enabled -> Color.Transparent
        isPressed -> colors.controlPressed
        isHovered || expanded -> colors.controlHover
        else -> colors.quietFill
    }
    val borderColor = when {
        !enabled -> colors.outlineBorder.copy(alpha = colors.outlineBorder.alpha * PickerDisabledAlpha)
        isPressed || isHovered || expanded -> colors.controlEdgeHover
        else -> colors.outlineBorder
    }
    val textColor = if (enabled) colors.text else colors.text.copy(alpha = PickerDisabledAlpha)
    val chevronColor = if (enabled) colors.text3 else colors.text3.copy(alpha = PickerDisabledAlpha)
    val textStyle = if (size == TqButtonSize.SMALL) {
        TqTheme.typography.labelMedium.copy(fontSize = 11.sp, lineHeight = 14.sp)
    } else {
        TqTheme.typography.labelMedium
    }

    Box {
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
                    role = Role.DropdownList,
                    onClick = { onExpandedChange(!expanded) },
                )
                .padding(horizontal = spec.horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spec.iconGap),
        ) {
            Text(
                text = value,
                style = textStyle,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = chevronColor,
            )
        }
        DropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { onExpandedChange(false) },
            containerColor = colors.plate1,
            border = BorderStroke(1.dp, colors.bandEdge),
        ) {
            val menuFocusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) { menuFocusRequester.requestFocus() }
            Column(
                modifier = Modifier
                    .focusRequester(menuFocusRequester)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                            onExpandedChange(false)
                            true
                        } else {
                            false
                        }
                    },
                content = menuContent,
            )
        }
    }
}
