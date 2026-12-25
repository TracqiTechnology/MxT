package ui.screens.intaketemp

import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberIntakeTempViewModel
import domain.math.map.Map3d
import domain.model.intaketemp.BoostVsIatChartData
import domain.model.intaketemp.ColdLimit
import domain.model.intaketemp.IntakeTempResult
import domain.model.intaketemp.LoadTables
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.BoundedWriteStatusLine
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapTable
import ui.components.WriteBand
import ui.components.rememberWriteTarget
import ui.components.sampleCountColorProvider
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.components.tq.TqViewPills
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.ChartBlue
import ui.theme.Primary
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

private const val HPA_TO_PSI = 0.0145038
private const val SEA_LEVEL_HPA = 1013.0
private val RPM_COLUMN: Dp = 64.dp
private val VALUE_COLUMN: Dp = 150.dp
private val LIMIT_COLUMN: Dp = 150.dp

/** Panel display order matching the operator ruling: KFTARX, LDIATA, FWFTBRTA, KFLDRL. */
private val PANEL_ORDER = listOf(
    IntakeTempMap.KFTARX,
    IntakeTempMap.LDIATA,
    IntakeTempMap.FWFTBRTA,
    IntakeTempMap.KFLDRL,
)

private fun fmt(decimals: Int, value: Double): String = String.format(Locale.ROOT, "%.${decimals}f", value)
private fun degrees(c: Double): String = "${fmt(0, c)} °C (${fmt(0, c * 9 / 5 + 32)} °F)"
private fun request(loadPct: Double, pressure: Double): String = "${fmt(0, loadPct)} %  ${fmt(1, (pressure - SEA_LEVEL_HPA) * HPA_TO_PSI)} psi"

private val HEADER_STATUS_HEIGHT = 20.dp

private fun mapPanelTableHeight(rowCount: Int): Dp =
    (rowCount * 24 + 88).coerceIn(136, 400).dp

private fun cellDiffers(current: Map3d?, proposed: Map3d?, r: Int, c: Int): Boolean {
    if (current == null || proposed == null) return false
    val a = current.zAxis.getOrNull(r)?.getOrNull(c) ?: return false
    val b = proposed.zAxis.getOrNull(r)?.getOrNull(c) ?: return false
    if (!a.isFinite() || !b.isFinite()) return false
    return abs(a - b) > 1e-6
}

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * Intake Temp (BETA): single scrollable page with the `Boost against intake temperature` chart,
 * the `Load` / `Limits` panel, and four separate map panels (`KFTARX`, `LDIATA`, `FWFTBRTA`,
 * `KFLDRL`), each showing the file's table beside the editable one and its own `WriteBand`.
 * The panels draw the pair themselves: `OriginalAndCalculated` takes no `decimals`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IntakeTempScreen(viewModel: IntakeTempViewModel? = null) {
    val vm = viewModel ?: rememberIntakeTempViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.INTAKE_TEMP)
    val navState = LocalNavigationState.current
    val tq = TqTheme.colors

    var showOptions by remember { mutableStateOf(false) }

    LaunchedEffect(vm, toolLogs?.signature) { vm.onToolLogsChanged(toolLogs?.files.orEmpty()) }
    for (map in IntakeTempMap.entries) {
        val outcome = state.outcomes[map]
        LaunchedEffect(map, outcome) {
            if (outcome is BinWriteOutcome.Success) {
                delay(3000)
                vm.clearSuccessOutcome(map)
            }
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(
                    onClick = { vm.confirmWrite() },
                    modifier = Modifier.testTag("write-confirm-yes"),
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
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

        // ── Panel 1: Boost against intake temperature chart ───────────────
        BoostAgainstIatChartPlate(
            chart = state.boostChart,
            result = state.result,
            showMbar = state.showMbar,
        )

        // ── Panel 2: Load & Limits ────────────────────────────────────────
        val result = state.result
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
            Plate(
                modifier = Modifier.fillMaxWidth().testTag("iat-load-limits-panel"),
                contentPadding = PaddingValues(16.dp),
            ) {
                val activeLoadOrLimits = if (state.selectedView == 5) 5 else 0
                TqViewPills(
                    views = listOf(0, 5),
                    selected = activeLoadOrLimits,
                    onSelect = vm::selectView,
                    label = { if (it == 0) "Load" else "Limits" },
                    optionTag = { "iat-view-$it" },
                    modifier = Modifier.testTag("iat-views").padding(bottom = 10.dp),
                )
                if (activeLoadOrLimits == 0) {
                    LoadView(
                        result = result,
                        target = state.target,
                        edits = state.edits.size,
                        onEdited = vm::editTarget,
                        onReset = vm::resetEdits,
                    )
                } else {
                    LimitsView(result = result)
                }
            }

            // ── Panels 3..6: Four separate map panels, each with original beside calculated + own WriteBand ──
            for (map in PANEL_ORDER) {
                MapPanelPlate(
                    map = map,
                    state = state,
                    writeTarget = writeTarget,
                    onEditMap = { vm.editMap(map, it) },
                    onPasteMap = { vm.pasteMap(map, it) },
                    onResetMap = { vm.resetMapEdit(map) },
                    onWrite = { vm.requestWrite(map, writeTarget) },
                    onOpenSetup = { navState?.openCarSection(CarSection.Setup) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoostAgainstIatChartPlate(
    chart: BoostVsIatChartData?,
    result: IntakeTempResult?,
    showMbar: Boolean,
) {
    val tq = TqTheme.colors
    Plate(
        modifier = Modifier.fillMaxWidth().testTag("iat-boost-chart-panel"),
        contentPadding = PaddingValues(16.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Boost against intake temperature",
                    style = TqTheme.typography.titleMedium,
                    color = tq.text,
                )
                Text(
                    text = if (showMbar) "mbar over ambient at 4000 rpm" else "psi over ambient at 4000 rpm",
                    style = TqTheme.typography.monoNumbers,
                    color = tq.text3,
                )
            }
            result?.boostFit?.let { fit ->
                Text(
                    text = String.format(Locale.ROOT, "%+.1f %% / 10 °C (%d logs)", fit.perC * 1000.0, fit.logs),
                    style = TqTheme.typography.monoNumbers,
                    color = tq.text2,
                )
            }
        }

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

@Composable
private fun LoadView(
    result: IntakeTempResult,
    target: Map3d?,
    edits: Int,
    onEdited: (Map3d) -> Unit,
    onReset: () -> Unit,
) {
    val loads = result.loads
    val tq = TqTheme.colors
    if (loads == null || target == null) {
        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
            Text("There is no load to ask for: see the note above.", style = TqTheme.typography.bodyMedium, color = tq.text2)
        }
        return
    }
    val over = loads.overLimit.mapTo(mutableSetOf()) { target.yAxis.indexOf(it.cell.rpm) to target.xAxis.indexOf(it.cell.iatC) }
    val tableHeight = mapPanelTableHeight(target.zAxis.size)
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Logged load (%)", style = TqTheme.typography.labelMedium, color = tq.text2)
                }
                if (loads.samples.any { row -> row.any { it > 0 } }) {
                    MapTable(
                        map = loads.logged,
                        editable = false,
                        testTagPrefix = "iat-logged",
                        decimals = 1,
                        cellColorProvider = sampleCountColorProvider(loads.samples, tq),
                        modifier = Modifier.fillMaxWidth().height(tableHeight),
                    )
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth().height(tableHeight).testTag("iat-logged-none"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text("No logs yet", style = TqTheme.typography.titleMedium, color = tq.text)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "No full-pedal load logged",
                            style = TqTheme.typography.bodySmall,
                            color = tq.text2,
                        )
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(28.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Load to ask for (%, editable)", style = TqTheme.typography.labelMedium, color = tq.primaryText)
                    if (edits > 0) {
                        TextButton(
                            onClick = onReset,
                            modifier = Modifier.testTag("iat-reset"),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) { Text("Reset $edits by hand") }
                    }
                }
                MapTable(
                    map = target,
                    editable = true,
                    onMapChanged = onEdited,
                    testTagPrefix = "iat-target",
                    decimals = 1,
                    cellColorProvider = { r, c -> if (r to c in over) tq.amber.copy(alpha = 0.25f) else null },
                    modifier = Modifier.fillMaxWidth().height(tableHeight),
                )
            }
        }
        OverLimits(loads)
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

@Composable
private fun LimitsView(result: IntakeTempResult) {
    val kftarx = result.kftarx
    val tq = TqTheme.colors
    if (kftarx == null || result.requests.isEmpty()) {
        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
            Text("There is no load to limit: see the note above.", style = TqTheme.typography.bodyMedium, color = tq.text2)
        }
        return
    }
    val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kftarx.current)
    val temperatures = if (rpmOnX) kftarx.current.yAxis else kftarx.current.xAxis
    val rpms = if (rpmOnX) kftarx.current.xAxis else kftarx.current.yAxis
    val cold = temperatures.indices.filter { temperatures[it] < result.referenceC }
    Column(modifier = Modifier.fillMaxWidth()) {
        Kicker("Full load in ${degrees(result.coldC)} air at sea level", modifier = Modifier.padding(bottom = 8.dp))
        Column(Modifier.horizontalScroll(rememberScrollState()).width(RPM_COLUMN + VALUE_COLUMN * 3 + LIMIT_COLUMN * cold.size)) {
            Row {
                TqTableHeaderCell("RPM", Modifier.width(RPM_COLUMN), numeric = true)
                TqTableHeaderCell("At ${fmt(0, result.referenceC)} °C", Modifier.width(VALUE_COLUMN), numeric = true)
                TqTableHeaderCell("Now", Modifier.width(VALUE_COLUMN), numeric = true)
                TqTableHeaderCell("Proposed", Modifier.width(VALUE_COLUMN), numeric = true)
                cold.forEach { TqTableHeaderCell("Limit, ${fmt(0, temperatures[it])} °C", Modifier.width(LIMIT_COLUMN)) }
            }
            result.requests.forEach { q ->
                TqTableRowDivider()
                Row(Modifier.testTag("iat-request-${fmt(0, q.rpm)}"), verticalAlignment = Alignment.CenterVertically) {
                    TqTableCell(fmt(0, q.rpm), Modifier.width(RPM_COLUMN), numeric = true)
                    TqTableCell(request(q.referenceLoadPct, q.referencePressure), Modifier.width(VALUE_COLUMN), numeric = true)
                    TqTableCell(request(q.coldLoadPct, q.coldPressure), Modifier.width(VALUE_COLUMN), numeric = true)
                    TqTableCell(request(q.proposedColdLoadPct, q.proposedColdPressure), Modifier.width(VALUE_COLUMN), numeric = true)
                    val r = rpms.indexOfFirst { it == q.rpm }
                    cold.forEachIndexed { i, t ->
                        TqTableCell(
                            limitAt(result, rpmOnX, r, t).label,
                            Modifier.width(LIMIT_COLUMN).testTag("iat-limit-${fmt(0, q.rpm)}-$i"),
                        )
                    }
                }
            }
        }
    }
}

private fun limitAt(result: IntakeTempResult, rpmOnX: Boolean, rpm: Int, temperature: Int): ColdLimit =
    if (rpmOnX) result.limits[temperature][rpm] else result.limits[rpm][temperature]

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MapPanelPlate(
    map: IntakeTempMap,
    state: IntakeTempUiState,
    writeTarget: WriteTarget,
    onEditMap: (Map3d) -> Unit,
    onPasteMap: (Map3d) -> String?,
    onResetMap: () -> Unit,
    onWrite: () -> Unit,
    onOpenSetup: () -> Unit,
) {
    val tq = TqTheme.colors
    val table = map.of(state.result)
    val effectiveProposed = state.effectiveProposed(map)
    val changed = state.effectiveChangedCells(map)
    val writeStatus = state.outcomes[map].toWriteStatus()

    Plate(
        modifier = Modifier.fillMaxWidth().testTag("iat-panel-${map.name}"),
        variant = if (map == IntakeTempMap.FWFTBRTA && changed > 0) PlateVariant.Amber else PlateVariant.Normal,
        contentPadding = PaddingValues(16.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Kicker(map.name)
                Text(
                    text = map.title,
                    style = TqTheme.typography.bodySmall,
                    color = tq.text2,
                )
            }
            // The written notice clears itself, so it takes the count's place: nothing below may move when it goes.
            Box(Modifier.height(HEADER_STATUS_HEIGHT), contentAlignment = Alignment.CenterEnd) {
                if (writeStatus == BinWriteStatus.Success) {
                    BoundedWriteStatusLine(
                        status = writeStatus,
                        modifier = Modifier.testTag("iat-write-status-${map.name}"),
                        successText = "${map.name} written",
                    )
                } else {
                    Text(
                        text = if (changed > 0) "$changed cells change" else "Unchanged",
                        style = TqTheme.typography.monoNumbers,
                        color = if (changed > 0) tq.primaryText else tq.text3,
                    )
                }
            }
        }

        if (map == IntakeTempMap.FWFTBRTA && changed > 0) {
            Row(
                modifier = Modifier.padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusDot(StatusKind.Warn)
                Text(
                    text = "Write this map first.",
                    style = TqTheme.typography.bodySmall,
                    color = tq.warn,
                    modifier = Modifier.testTag("iat-write-first"),
                )
            }
        }

        if (table == null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = state.refusal ?: "${map.name} is not in this definition",
                    style = TqTheme.typography.bodyMedium,
                    color = tq.text2,
                )
                if (state.refusal == null) {
                    TqPrimaryButton(
                        text = "Open Setup",
                        onClick = onOpenSetup,
                        size = TqButtonSize.MEDIUM,
                        modifier = Modifier.testTag("iat-open-setup-${map.name}"),
                    )
                }
            }
        } else {
            if (changed == 0) {
                Text(
                    text = table.note,
                    style = TqTheme.typography.bodySmall,
                    color = tq.text2,
                    modifier = Modifier.padding(bottom = 8.dp).testTag("iat-view-note-${map.name}"),
                )
            }
            val decimals = if (table.current.zAxis.all { row -> row.all { it in 0.0..3.0 } }) 4 else 2
            val tableHeight = mapPanelTableHeight(table.current.zAxis.size)
            Row(
                modifier = Modifier.fillMaxWidth().height(tableHeight),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(28.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${map.name} (Original)",
                            style = TqTheme.typography.labelMedium,
                            color = tq.text2,
                        )
                    }
                    MapTable(
                        map = table.current,
                        editable = false,
                        decimals = decimals,
                        testTagPrefix = "iat-${map.name}-original",
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
                Column(Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(28.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${map.name} (Calculated, Editable)",
                            style = TqTheme.typography.labelMedium,
                            color = tq.primaryText,
                        )
                        if (state.isMapEdited(map)) {
                            TextButton(
                                onClick = onResetMap,
                                modifier = Modifier.testTag("iat-${map.name}-reset"),
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) { Text("Reset") }
                        }
                    }
                    if (effectiveProposed != null) {
                        MapTable(
                            map = effectiveProposed,
                            editable = true,
                            decimals = decimals,
                            onMapChanged = onEditMap,
                            onMapPasted = onPasteMap,
                            testTagPrefix = "iat-${map.name}-calculated",
                            ringed = { r, c -> cellDiffers(table.current, effectiveProposed, r, c) },
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                    } else {
                        Text("No data", style = TqTheme.typography.bodySmall, color = tq.text3)
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // A refusal or a failure stays until something is done about it, above the button that caused it.
        if (writeStatus != BinWriteStatus.Idle && writeStatus != BinWriteStatus.Success) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                BoundedWriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("iat-write-status-${map.name}"),
                    successText = "${map.name} written",
                )
            }
        }

        WriteBand(
            title = map.name,
            what = map.name,
            target = writeTarget,
            enabled = state.canWrite(map),
            reason = state.writeBlockedReason(map),
            status = null,
            onWrite = onWrite,
            modifier = Modifier.testTag("iat-band-${map.name}"),
        )
    }
}
