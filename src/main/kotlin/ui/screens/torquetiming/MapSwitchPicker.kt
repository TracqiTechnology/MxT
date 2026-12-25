package ui.screens.torquetiming

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ui.components.tq.TqButtonSize
import ui.components.tq.TqPicker
import ui.theme.TqTheme

/**
 * Private DS1 map-switch multi-select picker matching the shared `ui.components.MapSwitchPicker`
 * signature (`switches, selected, all, onSelect, onAll, allLabel`).
 */
@Composable
internal fun MapSwitchPicker(
    switches: List<Int>,
    selected: Set<Int>,
    all: Boolean,
    onSelect: (Int) -> Unit,
    onAll: (Boolean) -> Unit,
    allLabel: String,
) {
    val colors = TqTheme.colors
    var expanded by remember { mutableStateOf(false) }
    val sortedSelected = remember(selected) { selected.toList().sorted() }
    val pickerLabel = when {
        all -> allLabel
        sortedSelected.isEmpty() -> "Map switch"
        sortedSelected.size == 1 -> "Map switch ${sortedSelected.single()}"
        else -> "Map switches ${sortedSelected.joinToString(", ")}"
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TqPicker(
            value = pickerLabel,
            expanded = expanded,
            onExpandedChange = { expanded = it },
            enabled = !all && switches.isNotEmpty(),
            size = TqButtonSize.MEDIUM,
            modifier = Modifier.testTag("map-switch-picker"),
        ) {
            switches.forEach { sw ->
                val isChecked = sw in selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                        .testTag("map-switch-option-$sw"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = isChecked,
                        onCheckedChange = { onSelect(sw) },
                        colors = CheckboxDefaults.colors(
                            checkedColor = colors.violet,
                            uncheckedColor = colors.text3,
                            checkmarkColor = colors.bg,
                        ),
                    )
                    Text(
                        text = "Map switch $sw",
                        style = TqTheme.typography.bodyMedium,
                        color = if (isChecked) colors.text else colors.text2,
                    )
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.testTag("map-switch-all-toggle"),
        ) {
            Checkbox(
                checked = all,
                onCheckedChange = onAll,
                colors = CheckboxDefaults.colors(
                    checkedColor = colors.violet,
                    uncheckedColor = colors.text3,
                    checkmarkColor = colors.bg,
                ),
            )
            Text(
                text = allLabel,
                style = TqTheme.typography.bodySmall,
                color = colors.text2,
                maxLines = 1,
            )
        }
    }
}
