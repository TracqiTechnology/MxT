package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

/** A numeric value bracketed by separately enabled decrement and increment controls. */
@Composable
fun TqStepper(
    value: String,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    decrementEnabled: Boolean,
    incrementEnabled: Boolean,
    modifier: Modifier = Modifier,
    tags: Triple<String, String, String>? = null,
    onValueChange: ((String) -> Unit)? = null,
    controlLabel: String = "value"
) {
    val colors = TqTheme.colors
    val size = TqButtonSize.LARGE.spec()
    val style = TqTheme.typography.monoNumbers.copy(color = colors.text, textAlign = TextAlign.Center)
    Row(
        modifier = modifier.height(size.height)
            .background(colors.quietFill, TqShapes.Pill)
            .border(1.dp, colors.outlineBorder, TqShapes.Pill),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StepButton("−", "Decrease $controlLabel", decrementEnabled, tags?.first, onDecrement)
        val valueModifier = Modifier.width(size.height)
            .then(if (tags == null) Modifier else Modifier.testTag(tags.second))
        if (onValueChange == null) {
            Text(value, modifier = valueModifier, style = style, maxLines = 1)
        } else {
            val interaction = remember { MutableInteractionSource() }
            val focused by interaction.collectIsFocusedAsState()
            BasicTextField(
                value, onValueChange,
                modifier = valueModifier.tqFocusRing(focused, colors.text)
                    .semantics { contentDescription = controlLabel },
                interactionSource = interaction,
                singleLine = true,
                textStyle = style,
                cursorBrush = SolidColor(colors.amber)
            )
        }
        StepButton("+", "Increase $controlLabel", incrementEnabled, tags?.third, onIncrement)
    }
}

@Composable
private fun StepButton(label: String, description: String, enabled: Boolean, tag: String?, onClick: () -> Unit) {
    val colors = TqTheme.colors
    val size = TqButtonSize.LARGE.spec()
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        modifier = Modifier.height(size.height).widthIn(min = size.height)
            .tqFocusRing(focused, colors.text)
            .then(if (hovered && enabled) Modifier.background(colors.plate2, TqShapes.Pill) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, interactionSource = interaction, indication = null, onClick = onClick)
            .semantics { contentDescription = description }
            .then(if (tag == null) Modifier else Modifier.testTag(tag)),
        contentAlignment = Alignment.Center
    ) {
        Text(label, style = TqTheme.typography.titleMedium, color = if (enabled) colors.text else colors.text3)
    }
}
