package ui.screens.logger

import ui.components.StabilityBadge
import data.model.StabilityLevel
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.theme.TqTheme

/** The heading of a page under Variables, with the way back to the table. */
@Composable
internal fun VariablesSubPageHeader(title: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        TqQuietLink("‹ Variables", onBack, Modifier.testTag("variables-back"))
        Text(title, style = TqTheme.typography.titleLarge, color = TqTheme.colors.text)
        StabilityBadge(StabilityLevel.ALPHA, compact = true)
    }
}

/** A label in front of its picker or field. */
@Composable
internal fun Labelled(label: String, content: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Kicker(label)
        content()
    }
}

/**
 * The foot of an `.ecu` maker: how many variables go into the file, what its header names, and Save.
 * [tag] starts the test tags.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EcuSaveBar(
    tag: String,
    count: Int,
    partNumber: String,
    swNumber: String,
    engineId: String,
    onPartNumber: (String) -> Unit,
    onSwNumber: (String) -> Unit,
    onEngineId: (String) -> Unit,
    canSave: Boolean,
    onSave: () -> Unit,
) {
    @Composable
    fun field(label: String, value: String, onChange: (String) -> Unit, name: String, width: Dp) {
        Labelled(label) {
            TqPillField(value, onChange, Modifier.width(width).semantics { contentDescription = label }.testTag("$tag-$name"))
        }
    }
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${LoggerChannels.grouped(count)} ${if (count == 1) "variable" else "variables"}",
                style = TqTheme.typography.titleMedium, color = TqTheme.colors.text, modifier = Modifier.testTag("$tag-count"),
            )
            field("Part number", partNumber, onPartNumber, "part-number", 180.dp)
            field("SW number", swNumber, onSwNumber, "sw-number", 140.dp)
            field("Engine ID", engineId, onEngineId, "engine-id", 180.dp)
            TqPrimaryButton(
                "Save .ecu + .cfg…", onSave, Modifier.testTag("$tag-save"), enabled = canSave, size = TqButtonSize.MEDIUM,
            )
        }
    }
}
