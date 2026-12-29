package ui.screens.ldrpid

import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.math.CellEdits
import domain.math.map.Map3d
import domain.model.pidgains.OscillationDetector
import domain.model.pidgains.SteadyGains
import ui.components.OriginalAndCalculated
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.theme.TqTheme
import java.util.Locale

/** Requested against logged boost, the dynamic gain maps, and (after an oscillation run) the steady-state results. */
@Composable
internal fun PidGainsView(
    state: PidGainsUiState,
    display: BoostDisplay,
    viewModel: PidGainsViewModel,
    onOpenSetup: (() -> Unit)?,
    onOpenMeasured: (() -> Unit)? = null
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

    if (state.showNoBaselineBanner && !state.activeNeedsBaseline) {
        NoBaselineBanner(onOpenMeasured)
        Spacer(Modifier.height(12.dp))
    }

    if (state.noClearOscillation) {
        Row(
            Modifier.padding(bottom = 8.dp).testTag("ldrpid-osc-warning"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatusDot(StatusKind.Warn)
            Text(OscillationDetector.REFUSED_MESSAGE, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text)
        }
    }

    val entries = state.entries
    val active = state.activeEntry
    val symbol = state.gain
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp)) {
        if (entries.isNotEmpty()) {
            TqSegmented(
                options = entries.map { it.symbol },
                selected = symbol,
                onSelect = viewModel::chooseGain,
                label = { it },
                optionTag = { "ldrpid-pid-${it.lowercase(Locale.ROOT)}" },
                modifier = Modifier.testTag("ldrpid-pid-gain-picker")
            )
            Spacer(Modifier.height(12.dp))
        }
        if (state.showProgress) LinearProgressIndicator(Modifier.width(200.dp))
        state.loadError?.let {
            Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.coral, modifier = Modifier.testTag("ldrpid-pid-log-status"))
        }
        if (state.tracking.isNotEmpty()) {
            Kicker(display.unit)
            BoostOverRpm(state.tracking, display, Modifier.fillMaxWidth().height(280.dp).testTag("ldrpid-pid-chart"))
        }
        val hasOptimizerGain = entries.any { entry ->
            (entry.role == PidGainRole.DYNAMIC_D || state.is2d(entry.table.second)) &&
                state.method(entry.symbol) != PidGainMethod.FR_SWEEP
        }
        if (!state.holdsOscillationRun && hasOptimizerGain) state.optimizerBlockReason?.let {
            Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.coral,
                modifier = Modifier.testTag("ldrpid-pid-optimizer-block"))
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
            if (state.method(symbol) == PidGainMethod.OPTIMIZER) {
                optimization.summaryLines.forEach {
                    Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
                }
            }
        }
    }
    Spacer(Modifier.height(12.dp))

    if (state.activeNeedsBaseline) {
        NoBaselineBanner(onOpenMeasured)
        Spacer(Modifier.height(12.dp))
    }

    val current = active?.table?.second
    val missing = when {
        current == null -> symbol
        !state.hasKfldrl -> "KFLDRL"
        !state.hasKfldimx -> "KFLDIMX"
        else -> null
    }
    if (missing != null) MapNotInDefinition(missing, onOpenSetup)
    if (current != null) {
        val fileOnly = state.isFileOnly(symbol)
        OriginalAndCalculated(
            name = symbol,
            original = current,
            calculated = if (fileOnly) null else state.calculated(symbol),
            onEdited = { if (!fileOnly) viewModel.edit(symbol, it) },
            onReset = { viewModel.reset(symbol) }.takeIf { !fileOnly && symbol in state.edited },
            tag = "ldrpid-pid-${symbol.lowercase(Locale.ROOT)}",
            modifier = Modifier.fillMaxWidth().height(360.dp),
            onMapPasted = { pasted ->
                if (fileOnly) return@OriginalAndCalculated null
                val shown = state.calculated(symbol)
                if (shown == null || pasted.zAxis.size != shown.zAxis.size ||
                    pasted.zAxis.firstOrNull()?.size != shown.zAxis.firstOrNull()?.size
                ) {
                    "The pasted map does not have the size of $symbol"
                } else {
                    viewModel.edit(symbol, Map3d(shown.xAxis.clone(), shown.yAxis.clone(), pasted.zAxis))
                    null
                }
            },
            ringed = { row, column -> !fileOnly && state.changed(symbol, row, column) },
            edits = if (fileOnly) null else state.edited[symbol]?.let { typed ->
                state.suggested(symbol)?.let { CellEdits.between(it, typed) }
            }
        )
    }

    val steadyResult = state.steadyResult
    if (state.steadyTicked && steadyResult != null && state.holdsOscillationRun) {
        Spacer(Modifier.height(12.dp))
        SteadyResultSection(state, steadyResult)
    }
}

@Composable
private fun NoBaselineBanner(onOpenMeasured: (() -> Unit)?) {
    Row(
        Modifier.padding(vertical = 4.dp).testTag("ldrpid-pid-no-baseline"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("No 0 % baseline", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text)
        if (onOpenMeasured != null) {
            TqOutlineButton(
                "Open Linearization",
                onOpenMeasured,
                Modifier.testTag("ldrpid-pid-open-measured")
            )
        }
    }
}

@Composable
private fun SteadyResultSection(state: PidGainsUiState, result: SteadyGains.Result) {
    val steadyPDef = state.steadyMaps.steadyP?.first
    val steadyPFile = state.baseSteadyP ?: state.steadyMaps.steadyP?.second
    val steadyIDef = state.steadyMaps.steadyI?.first
    val steadyIFile = state.baseSteadyI ?: state.steadyMaps.steadyI?.second
    if (steadyPDef != null && steadyPFile != null) {
        OriginalAndCalculated(
            name = "${steadyPDef.tableName.trim()} (From the oscillation)",
            original = steadyPFile,
            calculated = SteadyGains.filled(steadyPFile, result.steadyP),
            onEdited = {},
            onReset = null,
            tag = "ldrpid-pid-steady-p",
            modifier = Modifier.fillMaxWidth().height(200.dp),
            ringed = { _, _ -> true }
        )
    }
    if (steadyIDef != null && steadyIFile != null && result.steadyI != null) {
        Spacer(Modifier.height(12.dp))
        OriginalAndCalculated(
            name = "${steadyIDef.tableName.trim()} (From the oscillation)",
            original = steadyIFile,
            calculated = SteadyGains.filled(steadyIFile, result.steadyI!!),
            onEdited = {},
            onReset = null,
            tag = "ldrpid-pid-steady-i",
            modifier = Modifier.fillMaxWidth().height(200.dp),
            ringed = { _, _ -> true }
        )
    }
}
