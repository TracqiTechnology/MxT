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
import ui.theme.TqTheme

/**
 * Pure write-confirmation dialog body for shared-axis writes (bug #15, #133, #217).
 *
 * Renders strictly from [impacts], [listedMapsResampled], and [listEntries] (computed by
 * [domain.model.sharedaxis.SharedAxisWritePlanner] inside ViewModels) with zero legacy
 * `BinParser` / `BinFilePreferences` / `BinWriter` singleton access.
 */
@Composable
internal fun SharedAxisConfirmationText(
    baseText: String,
    impacts: List<SharedAxisQuery.SharedAxisImpact>,
    listedMapsResampled: Boolean,
    listEntries: List<String>? = null,
    /** One line per definition whose tables on a moved axis stay as they are. */
    leftAsIs: List<String> = emptyList()
) {
    if (impacts.isEmpty() && leftAsIs.isEmpty()) {
        Text(baseText)
        return
    }
    Column {
        Text(baseText)
        if (leftAsIs.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = leftAsIs.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("shared-axis-left-as-is")
            )
        }
        if (impacts.isEmpty()) return@Column
        Spacer(Modifier.height(8.dp))
        val totalAffected = impacts.flatMap { it.affectedTables }.distinct().size
        Text(
            text = "Warning: this write changes " +
                impacts.map { "the ${it.axisLabel}-axis" }.distinct().joinToString(" and ") +
                " stored at an address shared by $totalAffected other map(s). " +
                if (listedMapsResampled) {
                    "Confirming includes the listed maps in the same write, resampled onto the new breakpoints:"
                } else {
                    "Confirming does not resample the listed maps:"
                },
            style = MaterialTheme.typography.bodySmall,
            color = TqTheme.colors.bad,
            modifier = Modifier.testTag("shared-axis-warning")
        )
        Spacer(Modifier.height(4.dp))
        Column(
            modifier = Modifier
                .heightIn(max = 200.dp)
                .verticalScroll(rememberScrollState())
                .testTag("shared-axis-affected-list")
        ) {
            val entries = listEntries ?: impacts.flatMap { it.affectedTables }.distinct()
            entries.forEach { name ->
                Text(
                    text = "• $name",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
