package ui.screens.ldrpid

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import domain.math.map.Map3d
import domain.model.ldrpid.FixedDutyMeasurements
import domain.model.ldrpid.FixedDutySweep
import domain.model.ldrpid.OverboostCut
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapTable
import ui.components.sampleCountColorProvider
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.theme.TqTheme

/** The measured boost: how many full-throttle rows there are by duty over rpm, and the picked rpm's curve. */
@Composable
internal fun MeasuredBoostView(
    state: LdrpidUiState,
    display: BoostDisplay,
    onPickRpm: (Int) -> Unit,
    onNonLinearChanged: (Map3d) -> Unit
) {
    val nonLinear = state.nonLinearMap ?: return
    val counts = state.nonLinearSampleCounts ?: return
    val row = state.rpmRow ?: return
    val proposal = state.proposal ?: return
    val pressureUnit = proposal.pressureUnit
    val shownNonLinear = remember(nonLinear, pressureUnit) {
        nonLinear.scaleMeasuredBoost(1.0 / pressureUnit)
    }
    val linear = state.linearMap
    val shownLinear = remember(linear, pressureUnit) {
        linear?.scaleMeasuredBoost(1.0 / pressureUnit)
    }
    val duty = when (val mode = state.bandMode) {
        is FixedDutyBandMode.Next -> mode.duty
        is FixedDutyBandMode.Written -> mode.duty
        is FixedDutyBandMode.Import -> mode.duty
        FixedDutyBandMode.Finish -> null
    }
    val sweepCurve = state.proposal?.sweepCurve
    val held = sweepCurve?.sweep()?.runs.orEmpty()
    val singleRunDuty = held.singleOrNull()?.takeIf { counts.all { cells -> cells.count { it > 0 } <= 1 } }
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            DutyHeatmap(nonLinear, counts, row, duty, sweepCurve, onPickRpm)
            Column(Modifier.weight(1f)) {
                Text(
                    singleRunDuty?.let { "$it % duty" } ?: "${nonLinear.yAxis[row].toInt()} rpm",
                    style = TqTheme.typography.titleMedium, color = TqTheme.colors.text,
                    modifier = Modifier.testTag("ldrpid-picked-rpm")
                )
                BoostCurve(state, display, row, singleRunDuty, Modifier.fillMaxWidth().height(380.dp))
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    // Each table is as tall as its rows: a fixed height cuts the last one off behind a scroll of its own.
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BoostTable("Non-Linear Boost (psi, editable)", Modifier.weight(1f)) {
            MapTable(
                map = shownNonLinear,
                editable = true,
                onMapChanged = { onNonLinearChanged(it.scaleMeasuredBoost(pressureUnit)) },
                testTagPrefix = "ldrpid-nonlinear",
                cellColorProvider = sampleCountColorProvider(counts, TqTheme.colors)
            )
        }
        BoostTable("Linear Boost (psi)", Modifier.weight(1f)) {
            shownLinear?.let { MapTable(map = it, editable = false, testTagPrefix = "ldrpid-linear") }
        }
    }
}

private fun Map3d.scaleMeasuredBoost(factor: Double): Map3d =
    if (factor == 1.0) this else Map3d(xAxis, yAxis, Array(zAxis.size) { row ->
        Array(zAxis[row].size) { col -> zAxis[row][col] * factor }
    })

@Composable
private fun BoostTable(title: String, modifier: Modifier, table: @Composable () -> Unit) =
    Column(modifier) {
        Kicker(title, Modifier.padding(vertical = 6.dp))
        table()
    }

private val HEAT_RPM_WIDTH = 48.dp
private val HEAT_CELL = 20.dp
private val HEAT_TOTAL_WIDTH = 56.dp

/** One row per rpm, one cell per duty, shaded by how many rows of the logs fell into it. A row is picked like a radio. */
@Composable
private fun DutyHeatmap(
    map: Map3d,
    counts: Array<IntArray>,
    picked: Int,
    dutyHighlight: Int?,
    sweepCurve: FixedDutyMeasurements.Curve?,
    onPick: (Int) -> Unit
) {
    val colors = TqTheme.colors
    val small = TqTheme.typography.monoNumbers
    val extraDuty = dutyHighlight?.takeIf { selected -> map.xAxis.none { it.toInt() == selected } }
    val columns = map.xAxis.withIndex().map { it.value to it.index }.toMutableList()
    if (extraDuty != null) columns.add(extraDuty.toDouble() to -1)
    columns.sortBy { it.first }
    val displayedCounts = counts.mapIndexed { row, original ->
        columns.map { (_, column) ->
            if (column >= 0) original[column] else extraDuty?.let { sweepCurve?.runCell(it, row)?.count } ?: 0
        }
    }
    val most = displayedCounts.maxOf { row -> row.maxOrNull() ?: 0 }.coerceAtLeast(1)
    Column(Modifier.testTag("ldrpid-heatmap")) {
        Kicker("WOT rows by duty")
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Spacer(Modifier.width(HEAT_RPM_WIDTH))
            for ((duty, _) in columns) {
                val marked = duty.toInt() == dutyHighlight
                Text(
                    "${duty.toInt()}", style = small, color = colors.text3, textAlign = TextAlign.Center,
                    modifier = Modifier.width(HEAT_CELL).then(
                        if (marked) Modifier.border(1.dp, colors.violet, RoundedCornerShape(4.dp))
                            .testTag("ldrpid-sweep-duty-column")
                        else Modifier
                    ), maxLines = 1
                )
            }
        }
        Column(Modifier.selectableGroup()) {
            for (row in counts.indices) {
                val total = displayedCounts[row].sum()
                val interaction = remember { MutableInteractionSource() }
                val focused by interaction.collectIsFocusedAsState()
                val selected = row == picked
                val rpm = map.yAxis[row].toInt()
                Row(
                    modifier = Modifier
                        .background(if (selected) colors.quietFill else colors.plate2.copy(alpha = 0f), RoundedCornerShape(8.dp))
                        .border(1.dp, if (focused) colors.text else colors.text.copy(alpha = 0f), RoundedCornerShape(8.dp))
                        .selectable(
                            selected = selected, interactionSource = interaction, indication = null,
                            role = Role.RadioButton, onClick = { onPick(row) }
                        )
                        .semantics(mergeDescendants = true) { contentDescription = "$rpm rpm, $total WOT rows" }
                        .testTag("ldrpid-heatmap-row-$row")
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "$rpm", style = small, textAlign = TextAlign.End,
                        color = if (total > 0) colors.text else colors.text3,
                        modifier = Modifier.width(HEAT_RPM_WIDTH).padding(end = 6.dp)
                    )
                    for (count in displayedCounts[row]) {
                        Box(
                            Modifier.size(HEAT_CELL, 18.dp)
                                .background(
                                    if (count == 0) colors.plate2 else colors.violet.copy(alpha = 0.15f + 0.75f * count / most)
                                )
                                .border(1.dp, colors.line)
                        )
                    }
                    Text(
                        if (total > 0) "%,d".format(java.util.Locale.US, total) else "",
                        style = small, color = colors.text2, textAlign = TextAlign.End,
                        modifier = Modifier.width(HEAT_TOTAL_WIDTH).padding(end = 6.dp)
                    )
                }
            }
        }
    }
}

/** Boost over duty at one rpm: what was measured, what a linear wastegate would give, and what was requested. */
@Composable
private fun BoostCurve(state: LdrpidUiState, display: BoostDisplay, row: Int, singleRunDuty: Int?, modifier: Modifier) {
    val colors = TqTheme.colors
    val nonLinear = state.nonLinearMap ?: return
    val linear = state.linearMap ?: return
    val counts = state.nonLinearSampleCounts ?: return
    val proposal = state.proposal ?: return
    val ambients = proposal.measured.nonLinearAmbient.get(row)
    val pressureUnit = proposal.pressureUnit
    fun physicalMbar(boost: Double, ambient: Double) = display.fromRelativeMbar(boost / pressureUnit, ambient / pressureUnit)
    fun physicalPsi(boost: Double, ambient: Double) = display.fromRelativePsi(boost / pressureUnit, ambient / pressureUnit)
    val tracked = state.tracking.firstOrNull { it.rpm == nonLinear.yAxis[row] }?.physicalPressure()

    // The duties the logs hold: the table also fills the ones between and around them, which nothing measured.
    val logged = counts[row].indices.filter { counts[row][it] > 0 }
    val curve = state.proposal?.sweepCurve
    val series = buildList {
        if (singleRunDuty != null && curve != null) {
            val points = curve.rpm.mapIndexedNotNull { index, rpm ->
                curve.cell(singleRunDuty, index)?.let { rpm to physicalMbar(it.boost, it.ambient) }
            }
            add(ChartSeries("Measured", points, colors.violet, showPoints = true))
            val requested = state.tracking.map { it.physicalPressure() }.mapNotNull { trackedRow ->
                val target = trackedRow.requested ?: return@mapNotNull null
                val ambient = trackedRow.ambient ?: return@mapNotNull null
                trackedRow.rpm to display.fromRelativeMbar(target, ambient)
            }
            if (requested.isNotEmpty()) add(ChartSeries("Request", requested, colors.amber, dashed = true))
            return@buildList
        }
        if (logged.isNotEmpty()) {
            val finiteAmbients = logged.filter { ambients.getOrElse(it) { Double.NaN }.isFinite() }
            val rowAmbient = if (finiteAmbients.isNotEmpty()) {
                finiteAmbients.sumOf { ambients[it] * counts[row][it] } / finiteAmbients.sumOf { counts[row][it] }
            } else {
                1013.25 * pressureUnit
            }
            val measured = logged.map { c ->
                val cellAmbient = ambients.getOrElse(c) { Double.NaN }.takeIf { it.isFinite() } ?: rowAmbient
                nonLinear.xAxis[c] to physicalPsi(nonLinear.zAxis[row][c], cellAmbient)
            }
            add(ChartSeries("Measured", measured, colors.violet, showPoints = true))
            val lineCols = linear.zAxis[row].indices.filter { linear.zAxis[row][it].isFinite() && linear.zAxis[row][it] > 0.0 }
            if (lineCols.size >= 2) {
                val line = lineCols.map { c -> linear.xAxis[c] to physicalPsi(linear.zAxis[row][c], rowAmbient) }
                add(ChartSeries("Linear", line, colors.text2, dashed = true))
            }
        }
        val next = state.bandMode as? FixedDutyBandMode.Next
        if (next != null && curve != null) {
            val runsOnly = state.sweep.reach >= 0 && next.duty <= state.sweep.reach + FixedDutySweep.MAX_RUN_GAP
            val anchor = if (runsOnly) state.sweep.reach else state.sweep.highestLogged
            val from = if (runsOnly) curve.runCell(anchor, row) else curve.cell(anchor, row)
            val predicted = OverboostCut.predictedByRpm(
                next.duty, curve.measuredOverAmbient(1.0 / pressureUnit, runsOnly = runsOnly),
                curve.counts(runsOnly = runsOnly), state.sweep
            )[nonLinear.yAxis[row]]
            if (anchor >= 0 && from != null && predicted != null && next.duty > anchor) {
                val start = anchor.toDouble() to physicalMbar(from.boost, from.ambient)
                val end = next.duty.toDouble() to display.fromRelativeMbar(predicted, from.ambient / pressureUnit)
                add(ChartSeries("Next run", listOf(start, end), colors.violet, dashed = true))
            }
        }
        val requested = tracked?.requested
        val ambient = tracked?.ambient
        if (requested != null && ambient != null) {
            val value = display.fromRelativeMbar(requested, ambient)
            add(ChartSeries("Request", nonLinear.xAxis.map { it to value }, colors.amber))
        }
    }
    val corrected = if (state.proposal?.correctedTo20C == true) ", at 20 °C" else ""
    Column(modifier) {
        Kicker(display.unit + corrected, Modifier.padding(top = 4.dp).testTag("ldrpid-chart-unit"))
        LineChart(
            series = series, xAxisLabel = if (singleRunDuty == null) "% duty" else "rpm", yAxisLabel = display.unit,
            modifier = Modifier.fillMaxSize().testTag("ldrpid-chart")
        )
    }
}
