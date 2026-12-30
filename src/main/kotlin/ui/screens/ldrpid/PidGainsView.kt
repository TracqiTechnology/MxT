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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import domain.math.CellEdits
import domain.math.map.Map3d
import domain.model.pidgains.OscillationDetector
import domain.model.pidgains.SteadyGains
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapTable
import ui.components.OriginalAndCalculated
import ui.components.TypedCellActions
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.theme.MxtDimens
import ui.theme.TqTheme
import java.util.Locale

private val PID_CHART_HEIGHT = 280.dp
private val CURVE_CHART_HEIGHT = 180.dp
private val ONE_D_TABLE_HEIGHT = 150.dp
private val TWO_D_TABLE_HEIGHT = 360.dp
private val TWO_D_SIDE_BY_SIDE_WIDTH = 1200.dp
private val STEADY_TABLE_HEIGHT = 200.dp
private val PROGRESS_WIDTH = 200.dp

/** Requested against logged boost, every dynamic gain map in the definition, and (after an oscillation run) steady results. */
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

    if (state.showNoBaselineBanner || state.activeNeedsBaseline) {
        NoBaselineBanner(onOpenMeasured)
        Spacer(Modifier.height(MxtDimens.space3))
    }

    if (state.noClearOscillation) {
        Row(
            Modifier.padding(bottom = MxtDimens.space2).testTag("ldrpid-osc-warning"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2)
        ) {
            StatusDot(StatusKind.Warn)
            Text(OscillationDetector.REFUSED_MESSAGE, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text)
        }
    }

    val entries = state.entries
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(MxtDimens.space5)) {
        if (state.showProgress) LinearProgressIndicator(Modifier.width(PROGRESS_WIDTH))
        state.loadError?.let {
            Text(
                it,
                style = TqTheme.typography.bodySmall,
                color = TqTheme.colors.coral,
                modifier = Modifier.testTag("ldrpid-pid-log-status")
            )
        }
        if (state.tracking.isNotEmpty()) {
            Kicker(display.unit)
            BoostOverRpm(
                state.tracking,
                display,
                Modifier.fillMaxWidth().height(PID_CHART_HEIGHT).testTag("ldrpid-pid-chart")
            )
            Spacer(Modifier.height(MxtDimens.space3))
            ErrorStrip(state.tracking, display)
        }
        val hasOptimizerGain = entries.any { entry ->
            (entry.role == PidGainRole.DYNAMIC_D || entry.role == PidGainRole.DYNAMIC_I || state.is2d(entry.table.second)) &&
                state.method(entry.symbol) != PidGainMethod.FR_SWEEP
        }
        if (!state.holdsOscillationRun && hasOptimizerGain) state.optimizerBlockReason?.let {
            Spacer(Modifier.height(MxtDimens.space2))
            Text(
                it,
                style = TqTheme.typography.bodySmall,
                color = TqTheme.colors.coral,
                modifier = Modifier.testTag("ldrpid-pid-optimizer-block")
            )
        }
        state.optimization?.let { optimization ->
            val diagnosis = optimization.baselineSimulation.diagnosis
            val ilimitSuffix = if (optimization.atIlimitCount > 0) " · ${optimization.atIlimitCount} at I-limit" else ""
            Spacer(Modifier.height(MxtDimens.space2))
            Text(
                String.format(
                    Locale.ROOT,
                    "%d WOT samples · avg |lde| %.0f mbar · peak overshoot %.0f mbar · %d reversals · settle %.0f ms%s",
                    optimization.measuredSamples, diagnosis.avgAbsLde, diagnosis.overshootMagnitude,
                    diagnosis.oscillationCount, diagnosis.convergenceTimeMs, ilimitSuffix
                ),
                style = TqTheme.typography.monoNumbers,
                color = TqTheme.colors.text2,
                modifier = Modifier.testTag("ldrpid-pid-metrics")
            )
            if (entries.any { state.method(it.symbol) == PidGainMethod.OPTIMIZER }) {
                optimization.summaryLines.forEach {
                    Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
                }
            }
        }
    }
    Spacer(Modifier.height(MxtDimens.space3))

    val missing = when {
        !state.binLoaded || state.binReading -> null
        entries.isEmpty() -> state.gain
        !state.hasKfldrl -> "KFLDRL"
        !state.hasKfldimx -> "KFLDIMX"
        else -> null
    }
    if (missing != null) {
        MapNotInDefinition(missing, onOpenSetup)
        if (entries.isNotEmpty()) Spacer(Modifier.height(MxtDimens.space3))
    }

    val oneDEntries = entries.filter { !state.is2d(it.table.second) }
    val twoDEntries = entries.filter { state.is2d(it.table.second) }

    oneDEntries.forEachIndexed { idx, entry ->
        if (idx > 0) Spacer(Modifier.height(MxtDimens.space3))
        OneDGainSection(entry, state, viewModel)
    }

    if (oneDEntries.isNotEmpty() && twoDEntries.isNotEmpty()) {
        Spacer(Modifier.height(MxtDimens.space3))
    }

    when {
        twoDEntries.size == 1 -> {
            TwoDGainFullWidth(twoDEntries.single(), state, viewModel)
        }
        twoDEntries.size >= 2 -> {
            TwoDGainsResponsiveRow(twoDEntries, state, viewModel)
        }
    }

    val steadyResult = state.steadyResult
    if (state.steadyTicked && steadyResult != null && state.holdsOscillationRun) {
        Spacer(Modifier.height(MxtDimens.space3))
        SteadyResultSection(state, steadyResult)
    }
}

@Composable
private fun OneDGainSection(
    entry: PidGainEntry,
    state: PidGainsUiState,
    viewModel: PidGainsViewModel,
) {
    val symbol = entry.symbol
    val current = entry.table.second
    val shown = state.calculated(symbol) ?: current
    val tag = "ldrpid-pid-${symbol.lowercase(Locale.ROOT)}"
    val edits = state.edited[symbol]?.let { typed ->
        CellEdits.between(state.suggested(symbol) ?: current, typed)
    }
    val unit = entry.table.first.zAxis.unit.ifBlank { "%/100hPa" }

    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(MxtDimens.space4)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2)
        ) {
            Kicker(symbol)
            if (state.noLoadStepsFor(symbol)) {
                Text(
                    "No load steps",
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.text3,
                    modifier = Modifier.testTag("ldrpid-pid-no-load-steps")
                )
            }
        }
        val origPts = oneDRpmPoints(current)
        val shownPts = oneDRpmPoints(shown)
        if (origPts.size >= 2) {
            Spacer(Modifier.height(MxtDimens.space2))
            val colors = TqTheme.colors
            val series = buildList {
                add(ChartSeries("Original", origPts, colors.text2, dashed = true))
                if (shownPts.size >= 2) {
                    add(ChartSeries("Calculated", shownPts, colors.violet))
                }
            }
            LineChart(
                series = series,
                xAxisLabel = "rpm",
                yAxisLabel = unit,
                modifier = Modifier.fillMaxWidth().height(CURVE_CHART_HEIGHT).testTag("$tag-chart")
            )
            Spacer(Modifier.height(MxtDimens.space3))
        }
        OriginalAndCalculated(
            name = symbol,
            original = current,
            calculated = shown,
            onEdited = { viewModel.edit(symbol, it) },
            onReset = { viewModel.reset(symbol) }.takeIf { symbol in state.edited },
            tag = tag,
            modifier = Modifier.fillMaxWidth().height(ONE_D_TABLE_HEIGHT),
            onMapPasted = { pasted -> pasteGainMap(symbol, shown, pasted, viewModel) },
            ringed = { row, column -> state.changed(symbol, row, column) },
            edits = edits
        )
    }
}

@Composable
private fun TwoDGainFullWidth(
    entry: PidGainEntry,
    state: PidGainsUiState,
    viewModel: PidGainsViewModel,
) {
    val symbol = entry.symbol
    val current = entry.table.second
    val shown = state.calculated(symbol) ?: current
    val tag = "ldrpid-pid-${symbol.lowercase(Locale.ROOT)}"
    val edits = state.edited[symbol]?.let { typed ->
        CellEdits.between(state.suggested(symbol) ?: current, typed)
    }
    OriginalAndCalculated(
        name = symbol,
        original = current,
        calculated = shown,
        onEdited = { viewModel.edit(symbol, it) },
        onReset = { viewModel.reset(symbol) }.takeIf { symbol in state.edited },
        tag = tag,
        modifier = Modifier.fillMaxWidth().height(TWO_D_TABLE_HEIGHT),
        onMapPasted = { pasted -> pasteGainMap(symbol, shown, pasted, viewModel) },
        ringed = { row, column -> state.changed(symbol, row, column) },
        edits = edits
    )
}

@Composable
private fun TwoDGainsResponsiveRow(
    entries: List<PidGainEntry>,
    state: PidGainsUiState,
    viewModel: PidGainsViewModel,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= TWO_D_SIDE_BY_SIDE_WIDTH) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3)
            ) {
                entries.forEach { entry ->
                    TwoDGainCard(entry, state, viewModel, Modifier.weight(1f))
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space3)) {
                entries.forEach { entry ->
                    TwoDGainFullWidth(entry, state, viewModel)
                }
            }
        }
    }
}

@Composable
private fun TwoDGainCard(
    entry: PidGainEntry,
    state: PidGainsUiState,
    viewModel: PidGainsViewModel,
    modifier: Modifier = Modifier,
) {
    val symbol = entry.symbol
    val current = entry.table.second
    val shown = state.calculated(symbol) ?: current
    val tag = "ldrpid-pid-${symbol.lowercase(Locale.ROOT)}"
    val edits = state.edited[symbol]?.let { typed ->
        CellEdits.between(state.suggested(symbol) ?: current, typed)
    }
    val onReset = { viewModel.reset(symbol) }.takeIf { symbol in state.edited }
    Plate(modifier, contentPadding = PaddingValues(MxtDimens.space3)) {
        Row(
            Modifier.fillMaxWidth().height(MxtDimens.sizeButtonXs),
            horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                symbol,
                style = TqTheme.typography.monoNumbers,
                color = TqTheme.colors.text,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (edits != null || onReset != null) {
                TypedCellActions(edits?.count ?: 0, tag, onReset)
            }
        }
        Spacer(Modifier.height(MxtDimens.space1))
        Box(Modifier.fillMaxWidth().height(TWO_D_TABLE_HEIGHT)) {
            MapTable(
                map = shown,
                editable = true,
                onMapChanged = { viewModel.edit(symbol, it) },
                onMapPasted = { pasted -> pasteGainMap(symbol, shown, pasted, viewModel) },
                testTagPrefix = "$tag-calculated",
                ringed = { row, column -> state.changed(symbol, row, column) },
                typed = edits?.let { it::isTyped },
            )
        }
    }
}

private fun pasteGainMap(
    symbol: String,
    shown: Map3d,
    pasted: Map3d,
    viewModel: PidGainsViewModel,
): String? =
    if (pasted.zAxis.size != shown.zAxis.size ||
        pasted.zAxis.firstOrNull()?.size != shown.zAxis.firstOrNull()?.size
    ) {
        "The pasted map does not have the size of $symbol"
    } else {
        viewModel.edit(symbol, Map3d(shown.xAxis.clone(), shown.yAxis.clone(), pasted.zAxis))
        null
    }

private fun oneDRpmPoints(map: Map3d): List<Pair<Double, Double>> {
    if (map.zAxis.size == 1 && map.xAxis.size == map.zAxis[0].size && map.xAxis.size >= 2) {
        return map.xAxis.indices.mapNotNull { i ->
            val x = map.xAxis[i]; val y = map.zAxis[0][i]
            if (x.isFinite() && y.isFinite()) x to y else null
        }
    }
    if (map.yAxis.size == map.zAxis.size && map.yAxis.size >= 2 && map.zAxis.all { it.size == 1 }) {
        return map.yAxis.indices.mapNotNull { i ->
            val x = map.yAxis[i]; val y = map.zAxis[i][0]
            if (x.isFinite() && y.isFinite()) x to y else null
        }
    }
    return emptyList()
}

@Composable
private fun NoBaselineBanner(onOpenMeasured: (() -> Unit)?) {
    Row(
        Modifier.padding(vertical = MxtDimens.space1).testTag("ldrpid-pid-no-baseline"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3)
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
        val filledP = SteadyGains.filled(steadyPFile, result.steadyP)
        SteadyOneDOrTable(
            name = "${steadyPDef.tableName.trim()} (From the oscillation)",
            unit = steadyPDef.zAxis.unit.ifBlank { "%/100hPa" },
            original = steadyPFile,
            calculated = filledP,
            tag = "ldrpid-pid-steady-p",
        )
    }
    if (steadyIDef != null && steadyIFile != null && result.steadyI != null) {
        Spacer(Modifier.height(MxtDimens.space3))
        val filledI = SteadyGains.filled(steadyIFile, result.steadyI!!)
        SteadyOneDOrTable(
            name = "${steadyIDef.tableName.trim()} (From the oscillation)",
            unit = steadyIDef.zAxis.unit.ifBlank { "%/100hPa" },
            original = steadyIFile,
            calculated = filledI,
            tag = "ldrpid-pid-steady-i",
        )
    }
}

@Composable
private fun SteadyOneDOrTable(
    name: String,
    unit: String,
    original: Map3d,
    calculated: Map3d,
    tag: String,
) {
    val origPts = oneDRpmPoints(original)
    val calcPts = oneDRpmPoints(calculated)
    if (origPts.size >= 2) {
        Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(MxtDimens.space4)) {
            Kicker(name)
            Spacer(Modifier.height(MxtDimens.space2))
            val colors = TqTheme.colors
            LineChart(
                series = listOf(
                    ChartSeries("Original", origPts, colors.text2, dashed = true),
                    ChartSeries("Calculated", calcPts, colors.violet)
                ),
                xAxisLabel = "rpm",
                yAxisLabel = unit,
                modifier = Modifier.fillMaxWidth().height(CURVE_CHART_HEIGHT).testTag("$tag-chart")
            )
            Spacer(Modifier.height(MxtDimens.space3))
            OriginalAndCalculated(
                name = name,
                original = original,
                calculated = calculated,
                onEdited = {},
                onReset = null,
                tag = tag,
                modifier = Modifier.fillMaxWidth().height(ONE_D_TABLE_HEIGHT),
                ringed = { _, _ -> true }
            )
        }
    } else {
        OriginalAndCalculated(
            name = name,
            original = original,
            calculated = calculated,
            onEdited = {},
            onReset = null,
            tag = tag,
            modifier = Modifier.fillMaxWidth().height(STEADY_TABLE_HEIGHT),
            ringed = { _, _ -> true }
        )
    }
}
