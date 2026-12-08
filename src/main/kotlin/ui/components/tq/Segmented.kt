package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

/**
 * Segmented control / sub-tabs (design-system.md, "Segmented / sub-tabs"): pills 36 px high, the
 * active one with a violet 16 % background. A radio group (`Role.RadioButton`); each node carries
 * its [label]. The 36 px pills sit in a 44 px high row so the touch target stays 44 px.
 */
@Composable
fun <T> TqSegmented(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    /** A test tag for each option's pill, when a screen's tests need to press one. */
    optionTag: ((T) -> String)? = null,
) {
    val colors = TqTheme.colors
    Row(
        modifier = modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            Box(
                modifier = (if (optionTag != null) Modifier.testTag(optionTag(option)) else Modifier)
                    .height(44.dp)
                    .padding(vertical = 4.dp)
                    .clip(TqShapes.Pill)
                    .background(if (isSelected) colors.violet.copy(alpha = 0.16f) else Color.Transparent)
                    .selectable(selected = isSelected, role = Role.RadioButton, onClick = { onSelect(option) })
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label(option),
                    style = TqTheme.typography.labelMedium,
                    color = if (isSelected) colors.text else colors.text2,
                    maxLines = 1,
                )
            }
        }
    }
}
