package ui.screens.kfmirl

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.math.map.Map3d
import ui.components.LabelledCheckbox
import ui.components.MapAxis
import ui.components.OriginalAndCalculated
import ui.components.ParameterField
import ui.components.TimingCharts
import ui.components.tq.TqSegmented
import java.util.Locale

/** What the user does in [KfmirlView]. */
class KfmirlActions(
    val onSelectMap: () -> Unit,
    val onRpmAxisChanged: (Array<Array<Double>>) -> Unit,
    val onLoadsChanged: (Map3d) -> Unit,
    val onReset: () -> Unit,
    val onTargetMaxLoadChange: (String) -> Unit,
    val onScaleLoadZValuesChange: (Boolean) -> Unit
)

/** KFMIRL on the torque page: the inverse of the KFMIOP beside it, whose load requests can be edited. */
@Composable
internal fun KfmirlView(state: KfmirlUiState, actions: KfmirlActions, modifier: Modifier = Modifier) {
    var charts by remember { mutableStateOf(false) }
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            TqSegmented(
                options = listOf(false, true), selected = charts, onSelect = { charts = it },
                label = { if (it) "Charts" else "Tables" }, optionTag = { if (it) "kfmirl-charts" else "kfmirl-tables" }
            )
            Spacer(Modifier.weight(1f))
            Text(
                state.mapName ?: "No Definition Selected",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(onClick = actions.onSelectMap, modifier = Modifier.testTag("kfmirl-select-map")) { Text("Select Map") }
        }
        if (state.isScalar && state.pair != null) ScalarRow(state, actions)
        if (state.rpmAxis.isNotEmpty() && state.rpmAxis[0].isNotEmpty()) {
            Text(
                "${state.label} RPM Axis (Editable)",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            MapAxis(data = state.rpmAxis, editable = true, onDataChanged = actions.onRpmAxisChanged, testTagPrefix = "kfmirl-output-y")
        }
        state.rpmRescale?.takeIf { it.extrapolatedCount > 0 }?.let {
            Text(
                "${it.extrapolatedCount} of ${it.totalCells} cells lie past the old rpm axis: they keep its edge values.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp).testTag("kfmirl-extrapolated")
            )
        }
        val rest = Modifier.fillMaxWidth().weight(1f)
        if (charts) TimingCharts(
            originalMap = state.original,
            calculatedMap = state.output,
            modifier = rest,
            heatmapTitle = "Load Delta (Original − Calculated)",
            sliceTitle = "Load vs RPM at Selected Torques",
            sliceYLabel = "Load (%)",
            contourTitle = "Load Contours"
        ) else OriginalAndCalculated(
            name = state.label,
            original = state.original,
            calculated = state.output,
            onEdited = actions.onLoadsChanged,
            onReset = actions.onReset.takeIf { state.isEdited },
            tag = "kfmirl",
            modifier = rest
        )
    }
}

/** The max load KFMIRL is scaled to where KFMIOP is a single value. */
@Composable
private fun ScalarRow(state: KfmirlUiState, actions: KfmirlActions) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "Max load in the file: ${"%.2f".format(Locale.ROOT, state.maxLoad)} %",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)
        )
        LabelledCheckbox(
            "Scale the loads, keep the torque axis", state.scaleLoadZValues, actions.onScaleLoadZValuesChange, Modifier.testTag("kfmirl-scalar-scale-z")
        )
        ParameterField(
            value = state.targetMaxLoad,
            onValueChange = actions.onTargetMaxLoadChange,
            label = "%",
            tooltip = "The max load ${state.label} is scaled to.",
            readOnly = false,
            textStyle = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(130.dp).testTag("kfmirl-target-max-load")
        )
    }
}
