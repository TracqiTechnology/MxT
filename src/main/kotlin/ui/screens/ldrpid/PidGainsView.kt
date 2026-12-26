package ui.screens.ldrpid

import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ui.components.OriginalAndCalculated
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqSegmented
import ui.theme.TqTheme
import java.util.Locale

/** Requested against logged boost, and the gain map the file holds beside the one the logs suggest. */
@Composable
internal fun PidGainsView(
    state: PidGainsUiState,
    display: BoostDisplay,
    viewModel: PidGainsViewModel,
    onOpenSetup: (() -> Unit)?
) {
    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = viewModel::dismissWrite,
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = { TextButton(onClick = { viewModel.confirmWrite() }) { Text("Yes") } },
            dismissButton = { TextButton(onClick = viewModel::dismissWrite) { Text("No") } }
        )
    }

    val gain = state.gain
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp)) {
        TqSegmented(
            options = PidGain.entries,
            selected = gain,
            onSelect = viewModel::chooseGain,
            label = { it.name },
            optionTag = { "ldrpid-pid-${it.name.lowercase()}" },
            modifier = Modifier.testTag("ldrpid-pid-gain-picker")
        )
        Spacer(Modifier.height(12.dp))
        if (state.showProgress) LinearProgressIndicator(Modifier.width(200.dp))
        state.loadError?.let {
            Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.coral, modifier = Modifier.testTag("ldrpid-pid-log-status"))
        }
        if (state.tracking.isNotEmpty()) {
            Kicker(display.unit)
            BoostOverRpm(state.tracking, display, Modifier.fillMaxWidth().height(280.dp).testTag("ldrpid-pid-chart"))
        }
        state.optimization?.let { optimization ->
            val diagnosis = optimization.baselineSimulation.diagnosis
            Spacer(Modifier.height(8.dp))
            Text(
                String.format(
                    Locale.ROOT,
                    "%d WOT samples · avg |lde| %.0f mbar · peak overshoot %.0f mbar · %d reversals · settle %.0f ms",
                    optimization.measuredSamples, diagnosis.avgAbsLde, diagnosis.overshootMagnitude,
                    diagnosis.oscillationCount, diagnosis.convergenceTimeMs
                ),
                style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text2,
                modifier = Modifier.testTag("ldrpid-pid-metrics")
            )
            optimization.summaryLines.forEach {
                Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
            }
        }
    }
    Spacer(Modifier.height(12.dp))

    val current = state.maps[gain]?.second
    val missing = when {
        current == null -> gain.name
        !state.hasKfldrl -> "KFLDRL"
        !state.hasKfldimx -> "KFLDIMX"
        else -> null
    }
    if (missing != null) MapNotInDefinition(missing, onOpenSetup)
    if (current != null) {
        OriginalAndCalculated(
            name = gain.name,
            original = current,
            calculated = state.calculated(gain),
            onEdited = { viewModel.edit(gain, it) },
            onReset = { viewModel.reset(gain) }.takeIf { gain in state.edited },
            tag = "ldrpid-pid-${gain.name.lowercase()}",
            modifier = Modifier.fillMaxWidth().height(360.dp),
            onMapPasted = { pasted ->
                val shown = state.calculated(gain)
                if (shown == null || pasted.zAxis.size != shown.zAxis.size ||
                    pasted.zAxis.firstOrNull()?.size != shown.zAxis.firstOrNull()?.size
                ) {
                    "The pasted map does not have the size of ${gain.name}"
                } else {
                    viewModel.edit(gain, domain.math.map.Map3d(shown.xAxis.clone(), shown.yAxis.clone(), pasted.zAxis))
                    null
                }
            },
            ringed = { row, column -> state.changed(gain, row, column) }
        )
    }
}
