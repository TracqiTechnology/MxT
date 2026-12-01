package ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.parser.xdf.SharedAxisQuery

/**
 * Write-confirmation dialog body. When the write would change an axis other
 * maps share, the affected map names are listed so the user can decide
 * whether to proceed (bug #15).
 */
@Composable
fun SharedAxisConfirmationText(
    baseText: String,
    impacts: List<SharedAxisQuery.SharedAxisImpact>
) {
    if (impacts.isEmpty()) {
        Text(baseText)
        return
    }
    Column {
        Text(baseText)
        Spacer(Modifier.height(8.dp))
        val totalAffected = impacts.sumOf { it.affectedTables.size }
        Text(
            text = "Warning: this write changes " +
                impacts.joinToString(" and ") { "the ${it.axisLabel}-axis" } +
                " stored at an address shared by $totalAffected other map(s). " +
                "Confirming writes the listed maps in the same batch with their " +
                "CURRENT values kept unchanged (not resampled) on the new breakpoints:",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("shared-axis-warning")
        )
        Spacer(Modifier.height(4.dp))
        Column(
            modifier = Modifier
                .heightIn(max = 200.dp)
                .verticalScroll(rememberScrollState())
                .testTag("shared-axis-affected-list")
        ) {
            impacts.forEach { impact ->
                impact.affectedTables.forEach { name ->
                    Text(
                        text = "• $name",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
