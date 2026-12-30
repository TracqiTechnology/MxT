package ui.screens.intaketemp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberIntakeTempViewModel
import domain.model.intaketemp.BoostVsIatChartData
import domain.model.intaketemp.IntakeTempKnock
import domain.model.intaketemp.IntakeTempResult
import domain.model.intaketemp.LoadTables
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapCellCommit
import ui.components.MapTable
import ui.components.PageWithWriteBand
import ui.components.TypedCellActions
import ui.components.mapTableHeight
import ui.components.WriteBand
import ui.components.rememberWriteTarget
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.ChartBlue
import ui.theme.Primary
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

private const val HPA_TO_PSI = 0.0145038

private fun fmt(decimals: Int, value: Double): String = String.format(Locale.ROOT, "%.${decimals}f", value)
private fun degrees(c: Double): String = "${fmt(0, c)} °C (${fmt(0, c * 9 / 5 + 32)} °F)"

internal fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * Intake Temp: the logged boost and knock against intake temperature, then the new values of KFTARX, KFTARXZK, LDIATA,
 * FWFTBRTA and KFZWWLNM, written together by one band.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IntakeTempScreen(viewModel: IntakeTempViewModel? = null) {
    val vm = viewModel ?: rememberIntakeTempViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.INTAKE_TEMP)
    val tq = TqTheme.colors

    var showOptions by remember { mutableStateOf(false) }

    LaunchedEffect(vm, toolLogs?.signature) {
        vm.onToolLogsChanged(toolLogs?.files.orEmpty(), toolLogs?.logs.orEmpty().associate { it.file to it.revision })
    }
    LaunchedEffect(state.outcome) {
        if (state.outcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessOutcome()
        }
    }

    PageWithWriteBand(
        band = {
            val names = state.changed.joinToString(" · ") { it.name }
            WriteBand(
                title = names,
                what = state.changed.singleOrNull()?.name ?: "${state.changed.size} maps",
                target = writeTarget,
                enabled = state.canWrite,
                reason = state.writeBlockedReason,
                idle = state.binLoaded && state.validPeakLoad && state.refusal == null && state.result != null && state.changed.isEmpty(),
                pending = state.isAnalyzing,
                status = state.outcome.toWriteStatus(),
                onWrite = { vm.write(writeTarget) },
                modifier = Modifier.testTag("iat-band"),
            )
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ── Header toolbar & options ──────────────────────────────────────
            Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "Intake Temp",
                            style = TqTheme.typography.titleLarge,
                            color = tq.text,
                            modifier = Modifier.testTag("iat-title"),
                        )
                        state.result?.takeIf { it.kftarx != null }?.let {
                            Text(
                                text = "Peak load ${fmt(1, it.peakLoadPct)} %" +
                                    if (state.peakLoadText.isBlank()) ", LDRXN's own" else "",
                                style = TqTheme.typography.monoNumbers,
                                color = tq.text2,
                                modifier = Modifier.testTag("iat-peak-in-use"),
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        toolLogs?.let { ToolLogsBar(logs = it) }
                        TqSegmented(
                            options = listOf(false, true),
                            selected = state.showMbar,
                            onSelect = vm::setShowMbar,
                            label = { if (it) "mbar" else "psi" },
                            optionTag = { if (it) "iat-unit-mbar" else "iat-unit-psi" },
                            modifier = Modifier.testTag("iat-boost-unit"),
                        )
                        TqOutlineButton(
                            text = if (showOptions) "Hide options" else "Options",
                            onClick = { showOptions = !showOptions },
                            size = TqButtonSize.SMALL,
                            modifier = Modifier.testTag("iat-options-toggle"),
                        )
                    }
                }

                if (state.isAnalyzing) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(modifier = Modifier.width(240.dp).height(4.dp).testTag("iat-progress"))
                }

                if (showOptions || !state.validPeakLoad) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = state.peakLoadText,
                        onValueChange = vm::updatePeakLoad,
                        label = { Text("Peak load (%)") },
                        placeholder = { Text("LDRXN's own") },
                        supportingText = {
                            Text(if (state.validPeakLoad) "Empty: LDRXN's own peak" else "Enter a load from 50 to 480 %.")
                        },
                        isError = !state.validPeakLoad,
                        singleLine = true,
                        modifier = Modifier.width(320.dp).testTag("iat-peak"),
                    )
                }

                state.refusal?.let { reason ->
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatusDot(StatusKind.Bad)
                        Text(
                            text = reason,
                            style = TqTheme.typography.bodySmall,
                            color = tq.bad,
                            modifier = Modifier.testTag("iat-note"),
                        )
                    }
                }

                if (state.refusal == null) {
                    for (note in state.result?.notes.orEmpty()) {
                        Text(
                            text = note,
                            style = TqTheme.typography.bodySmall,
                            color = tq.text2,
                            modifier = Modifier.padding(top = 6.dp).testTag("iat-note"),
                        )
                    }
                    state.result?.loads?.let { OverLimits(it) }
                }

                state.failure?.let {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatusDot(StatusKind.Bad)
                        Text(
                            text = "The load could not be worked out: $it",
                            style = TqTheme.typography.bodySmall,
                            color = tq.bad,
                            modifier = Modifier.testTag("iat-failure"),
                        )
                    }
                }
            }

            val result = state.result
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BoostAgainstIatChartPlate(state.boostChart, result, state.showMbar, Modifier.weight(1f))
                KnockAgainstIatChartPlate(result?.knock, Modifier.weight(1f))
            }

            if (result == null) {
                if (state.failure == null && !state.isAnalyzing) {
                    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(24.dp)) {
                        Text(
                            text = "Open a BIN with its definition to see its load by intake temperature.",
                            style = TqTheme.typography.bodyMedium,
                            color = tq.text2,
                        )
                    }
                }
            } else {
                for (map in IntakeTempMap.entries) {
                    MapPlate(map, state, onCommitted = { vm.commitCells(map, it) }, onReset = { vm.reset(map) })
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BoostAgainstIatChartPlate(
    chart: BoostVsIatChartData?,
    result: IntakeTempResult?,
    showMbar: Boolean,
    modifier: Modifier,
) {
    val tq = TqTheme.colors
    Plate(
        modifier = modifier.testTag("iat-boost-chart-panel"),
        contentPadding = PaddingValues(16.dp),
    ) {
        ChartHeading(
            title = "Boost against intake temperature",
            unit = if (showMbar) "mbar over ambient at 4000 rpm" else "psi over ambient at 4000 rpm",
            fit = result?.boostFit?.let { String.format(Locale.ROOT, "%+.1f %% / 10 °C (%d logs)", it.perC * 1000.0, it.logs) },
        )

        val loggedPts = remember(chart, showMbar) {
            if (chart == null) emptyList()
            else if (showMbar) chart.loggedPointsMbar else chart.loggedPointsPsi()
        }
        val curvePts = remember(chart, showMbar) {
            if (chart == null) emptyList()
            else if (showMbar) chart.densityCurveMbar else chart.densityCurvePsi()
        }
        val primaryColor = Primary
        val loggedColor = ChartBlue
        val series = remember(loggedPts, curvePts, primaryColor, loggedColor) {
            buildList {
                if (curvePts.isNotEmpty()) {
                    add(
                        ChartSeries(
                            name = "√ temperature",
                            points = curvePts,
                            color = primaryColor,
                            showLine = true,
                            showPoints = false,
                        )
                    )
                }
                if (loggedPts.isNotEmpty()) {
                    add(
                        ChartSeries(
                            name = "Logged",
                            points = loggedPts,
                            color = loggedColor,
                            showLine = false,
                            showPoints = true,
                        )
                    )
                }
            }
        }

        if (series.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().height(120.dp).testTag("iat-boost-chart-empty"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "No logs yet",
                    style = TqTheme.typography.bodyMedium,
                    color = tq.text3,
                )
            }
        } else {
            Box(modifier = Modifier.fillMaxWidth().height(260.dp).testTag("iat-boost-chart")) {
                LineChart(
                    series = series,
                    xAxisLabel = "°C",
                    yAxisLabel = if (showMbar) "mbar" else "psi",
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/** The heading of a chart: both charts stand side by side, so their titles and plots line up. */
@Composable
private fun ChartHeading(title: String, unit: String, fit: String? = null) {
    val tq = TqTheme.colors
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Text(title, style = TqTheme.typography.titleMedium, color = tq.text, maxLines = 1)
        Text(
            listOfNotNull(unit, fit).joinToString(" · "),
            style = TqTheme.typography.monoNumbers,
            color = tq.text3,
            maxLines = 1,
        )
    }
}

@Composable
private fun KnockAgainstIatChartPlate(knock: IntakeTempKnock?, modifier: Modifier) {
    val tq = TqTheme.colors
    val color = ChartBlue
    Plate(modifier = modifier.testTag("iat-knock-chart-panel"), contentPadding = PaddingValues(16.dp)) {
        ChartHeading(title = "Knock against intake temperature", unit = "degrees of retard")
        val series = remember(knock, color) {
            knock?.points.orEmpty().takeIf { it.isNotEmpty() }
                ?.let { listOf(ChartSeries(name = "Logged", points = it, color = color, showLine = false, showPoints = true)) }
                .orEmpty()
        }
        if (series.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().height(120.dp).testTag("iat-knock-chart-empty"),
                contentAlignment = Alignment.Center,
            ) {
                Text("No logs yet", style = TqTheme.typography.bodyMedium, color = tq.text3)
            }
        } else {
            Box(modifier = Modifier.fillMaxWidth().height(260.dp).testTag("iat-knock-chart")) {
                LineChart(series = series, xAxisLabel = "°C", yAxisLabel = "°", modifier = Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun OverLimits(loads: LoadTables) {
    for (o in loads.overLimit) {
        Text(
            text = "${fmt(0, o.cell.rpm)} rpm, ${degrees(o.cell.iatC)}: ${fmt(1, o.loadPct)} % is over its limit of ${fmt(1, o.limitLoadPct)} % (${o.limit.label}).",
            style = TqTheme.typography.bodySmall,
            color = TqTheme.colors.warn,
            modifier = Modifier.padding(top = 4.dp).testTag("iat-over-limit"),
        )
    }
}

/** The new values of one table, open to typing. A table the definition lacks is named, and the others stay. */
@Composable
private fun MapPlate(
    map: IntakeTempMap,
    state: IntakeTempUiState,
    onCommitted: (List<MapCellCommit>) -> Unit,
    onReset: () -> Unit,
) {
    val tq = TqTheme.colors
    val table = map.of(state.result)
    val changed = table?.changedCells ?: 0
    val typed = state.typedCount(map)

    Plate(
        modifier = Modifier.fillMaxWidth().testTag("iat-panel-${map.name}"),
        contentPadding = PaddingValues(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Kicker(map.name)
            Text(map.title, style = TqTheme.typography.bodySmall, color = tq.text2, modifier = Modifier.weight(1f))
            if (table != null) {
                Text(
                    text = if (changed > 0) "$changed cells change" else "Unchanged",
                    style = TqTheme.typography.monoNumbers,
                    color = if (changed > 0) tq.amber else tq.text3,
                    modifier = Modifier.testTag("iat-changed-${map.name}"),
                )
                TypedCellActions(typed, "iat-${map.name}", onReset.takeIf { typed > 0 })
            }
        }
        if (map == IntakeTempMap.KFZWWLNM && state.result?.knock?.weightMissing == true) {
            Text(
                text = "No FZWWLRLN: all knock stays in KFZW.",
                style = TqTheme.typography.bodySmall,
                color = tq.warn,
                modifier = Modifier.padding(bottom = 8.dp).testTag("iat-no-weight"),
            )
        }
        if (table == null) {
            Text(
                text = state.refusal ?: "${map.name} is not in this definition",
                style = TqTheme.typography.bodyMedium,
                color = tq.text2,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            MapTable(
                map = table.proposed,
                editable = true,
                onCellsCommitted = onCommitted,
                testTagPrefix = "iat-${map.name}",
                decimals = decimalsOf(table),
                ringed = { r, c -> abs(table.proposed.zAxis[r][c] - table.current.zAxis[r][c]) > 1e-6 },
                typed = { r, c -> state.isTyped(map, table.proposed, r, c) },
                modifier = Modifier.fillMaxWidth()
                    .height((mapTableHeight(table.proposed.zAxis.size) + 70.dp).coerceIn(136.dp, 400.dp)),
            )
        }
    }
}
