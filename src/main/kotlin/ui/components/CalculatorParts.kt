package ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ui.theme.TqColors
import ui.theme.TqTheme

/** Shades a [MapTable] made of logs by how much there is behind a cell: lime from 5 samples, faint from one, none without. */
internal fun sampleCountColorProvider(counts: Array<IntArray>?, tq: TqColors): ((Int, Int) -> Color?)? {
    if (counts == null) return null
    return { rowIdx, colIdx ->
        val count = counts.getOrNull(rowIdx)?.getOrNull(colIdx) ?: 0
        when {
            count >= 5 -> tq.lime.copy(alpha = 0.25f)
            count >= 1 -> tq.chart[8].copy(alpha = 0.25f)
            else -> null
        }
    }
}

/** A checkbox whose text belongs to it: it can be clicked, and a screen reader reads it. */
@Composable
internal fun LabelledCheckbox(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) = Row(
    modifier.toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange).heightIn(min = 44.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
) {
    Checkbox(checked, onCheckedChange = null, enabled = enabled)
    Text(
        label, style = MaterialTheme.typography.bodySmall,
        color = if (enabled) Color.Unspecified else TqTheme.colors.text3
    )
}

/** One thing a calculator needs, and whether it is there. */
@Composable
internal fun PrerequisiteRow(label: String, detail: String, met: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (met) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (met) "Ready" else "Not ready",
            tint = if (met) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = "$label:", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(120.dp))
        Text(text = detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
