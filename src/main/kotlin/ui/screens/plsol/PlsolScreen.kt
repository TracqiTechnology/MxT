package ui.screens.plsol

import ui.theme.ChartBlue
import ui.components.tq.TqShapes
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqButtonSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import di.rememberPlsolViewModel
import domain.model.load.EngineLoad
import domain.model.plsol.RpmBoostRequestCurve
import ui.components.ChartSeries
import ui.components.ColumnParameterField
import ui.components.PageWithWriteBand
import ui.components.rememberWriteTarget
import ui.components.LineChart
import ui.components.parseDecimalOrNull
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqChip
import ui.components.tq.TqPillField
import ui.components.tq.TqSegmented
import ui.components.tq.TqViewPills
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.ChartGreen
import ui.theme.ChartRed
import ui.theme.Primary
import ui.theme.TqTheme
import java.util.Locale

private const val HPA_TO_PSI = 0.0145038

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlsolScreen(
    initialTab: Int = 0,
    viewModel: PlsolViewModel? = null,
) {
    val vm = viewModel ?: rememberPlsolViewModel()
    val state by vm.uiState.collectAsState()
    val tq = TqTheme.colors

    var selectedPill by remember(initialTab) { mutableStateOf(BoostRequestPill.fromIndex(initialTab)) }

    // The open car's logs: its revision's logs are read as soon as the tab opens (or 5120 mode changes).
    val toolLogs = rememberToolLogs(LogTool.PLSOL)
    val logSignature = toolLogs?.signature
    LaunchedEffect(vm, logSignature, state.hack5120) {
        val logs = toolLogs ?: return@LaunchedEffect
        if (logs.logs.isEmpty()) {
            vm.clearLogs()
        } else {
            vm.loadLogFiles(logs.files, logs.label)
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = vm::dismissWrite,
            shape = TqShapes.Plate,
            containerColor = TqTheme.colors.plate1,
            title = { Text(pending.title, style = TqTheme.typography.titleMedium, color = TqTheme.colors.text) },
            // All ten map switches name forty maps: the list scrolls.
            text = {
                Text(
                    pending.message,
                    style = TqTheme.typography.bodyMedium,
                    color = TqTheme.colors.text2,
                    modifier = Modifier.verticalScroll(rememberScrollState()).testTag("plsol-confirm-message"),
                )
            },
            confirmButton = {
                TqPrimaryButton(
                    "Yes", onClick = vm::confirmWrite, size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("write-confirm-yes"),
                )
            },
            dismissButton = { TqOutlineButton("No", onClick = vm::dismissWrite, size = TqButtonSize.MEDIUM) },
        )
    }

    val target = rememberWriteTarget()
    BoostRequestPage(
        band = state.request?.let { write -> { BoostRequestBand(state, write, target, vm) } },
    ) {
        // ── Top bar: Request / Airflow / Horsepower pills + unit switch (ME7/MED9) + 5120 badge + logs bar ──
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            TqViewPills(
                views = BoostRequestPill.entries,
                selected = selectedPill,
                onSelect = { selectedPill = it },
                label = { it.label },
                optionTag = { "plsol-pill-${it.name}" },
                modifier = Modifier.testTag("plsol-view-pills"),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (!state.usesAdaptiveVe) {
                    TqSegmented(
                        options = listOf(false, true),
                        selected = state.showMbar,
                        onSelect = vm::setShowMbar,
                        label = { if (it) "mbar" else "psi over ambient" },
                        optionTag = { if (it) "plsol-unit-mbar" else "plsol-unit-psi" },
                        modifier = Modifier.testTag("plsol-unit-toggle"),
                    )
                }
                if (state.hack5120) {
                    TqChip(
                        text = "5120",
                        kind = ChipKind.Warn,
                        modifier = Modifier.testTag("plsol-5120-badge"),
                    )
                }
                toolLogs?.let { ToolLogsBar(it) }
            }
        }

        if (state.showProgress) {
            LinearProgressIndicator(
                progress = {
                    if (state.progressMax > 0) state.progressValue.toFloat() / state.progressMax.toFloat() else 0f
                },
                modifier = Modifier.fillMaxWidth().height(4.dp).testTag("plsol-progress"),
            )
        }

        // ── Refusal / header diagnostics ──────────────────────────────────
        state.logProblem?.let { problem ->
            Plate(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusDot(StatusKind.Bad)
                    Text(
                        text = problem,
                        style = TqTheme.typography.bodySmall,
                        color = tq.bad,
                        modifier = Modifier.testTag("plsol-log-problem"),
                    )
                }
            }
        }

        state.skippedNote?.let { note ->
            Plate(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusDot(StatusKind.Warn)
                    Text(
                        text = note,
                        style = TqTheme.typography.bodySmall,
                        color = tq.text,
                        modifier = Modifier.testTag("plsol-skipped-logs"),
                    )
                }
            }
        }

        state.parseDiagnostics?.takeIf { it.missingHeaders.isNotEmpty() }?.let { diag ->
            Plate(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusDot(StatusKind.Warn)
                    Text(
                        text = "Missing headers (${diag.missingHeaders.size}): ${diag.missingHeaders.joinToString(", ")}",
                        style = TqTheme.typography.bodySmall,
                        color = tq.warn,
                    )
                }
            }
        }

        if (state.usesAdaptiveVe) {
            state.request?.let { Ds1RequestPlates(it, vm) }
            Med17BoostRequestBody(
                state = state,
                selectedPill = selectedPill,
                vm = vm,
            )
        } else {
            StaticVeBoostRequestBody(
                state = state,
                selectedPill = selectedPill,
                vm = vm,
            )
        }
    }
}

/** The page's scroll, with the write band pinned under it where the page writes. */
@Composable
private fun BoostRequestPage(band: (@Composable () -> Unit)?, content: @Composable ColumnScope.() -> Unit) {
    val body: @Composable ColumnScope.() -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
    if (band != null) {
        PageWithWriteBand(
            band = band,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            content = body,
        )
    } else {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            content = body,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StaticVeBoostRequestBody(
    state: PlsolUiState,
    selectedPill: BoostRequestPill,
    vm: PlsolViewModel,
) {
    val tq = TqTheme.colors
    val activeCurve = state.activeRpmCurve

    // ── Main chart plate ──────────────────────────────────────────────────
    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.rpmCurves.isNotEmpty()) {
                val sourceOptions = state.rpmCurves.keys.toList() + PlsolUiState.BY_LOAD_SOURCE
                TqSegmented(
                    options = sourceOptions,
                    selected = state.activeRequestSource,
                    onSelect = vm::selectRequestSource,
                    label = { it },
                    optionTag = { "plsol-source-${it.lowercase(Locale.ROOT).replace(' ', '-')}" },
                    modifier = Modifier.testTag("plsol-source-toggle"),
                )
            } else {
                Kicker("PLSOL")
            }
            val unitCaption = if (state.showMbar) {
                "mbar over ambient, at ${state.barometricPressure} hPa and ${state.intakeAirTemp} °C"
            } else {
                "psi over ambient, at ${state.barometricPressure} hPa and ${state.intakeAirTemp} °C"
            }
            Text(
                text = when (selectedPill) {
                    BoostRequestPill.REQUEST -> unitCaption
                    BoostRequestPill.AIRFLOW -> "g/s, ${state.displacement} L"
                    BoostRequestPill.HORSEPOWER -> "bhp, ${state.displacement} L"
                },
                style = TqTheme.typography.monoNumbers,
                color = tq.text3,
            )
        }

        Box(modifier = Modifier.fillMaxWidth().height(340.dp)) {
            if (activeCurve != null) {
                StaticVeRpmChart(
                    curve = activeCurve,
                    fileCurve = state.fileCurves[state.activeRequestSource],
                    state = state,
                    selectedPill = selectedPill,
                )
            } else {
                StaticVeLoadChart(
                    state = state,
                    selectedPill = selectedPill,
                )
            }
        }

        state.request?.let { LoadRequestRows(state, it, vm) }
    }

    state.request?.let { LoadRequestPlates(state, it, vm) }

    // ── Parameters + Target Load plate ────────────────────────────────────
    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Kicker("Parameters", modifier = Modifier.padding(bottom = 8.dp))
        // Keep parameter field order Baro, IAT, KFURL, Displacement, RPM first for deterministic traversal.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ColumnParameterField(
                label = "Barometric Pressure",
                value = state.barometricPressure,
                unit = "mbar",
                tooltip = "Ambient atmospheric pressure. Standard sea level = 1013 mbar.",
                onValueChange = vm::updateBarometricPressure,
                modifier = Modifier.width(172.dp),
            )
            ColumnParameterField(
                label = "Intake Air Temperature",
                value = state.intakeAirTemp,
                unit = "C",
                tooltip = state.plsolCopy.iatTooltip,
                onValueChange = vm::updateIntakeAirTemp,
                modifier = Modifier.width(172.dp),
            )
            ColumnParameterField(
                label = state.plsolCopy.kfurlLabel,
                value = state.kfurl,
                unit = "%/hPa",
                tooltip = state.plsolCopy.kfurlTooltip,
                onValueChange = vm::updateKfurl,
                modifier = Modifier.width(172.dp),
            )
            ColumnParameterField(
                label = "Displacement",
                value = state.displacement,
                unit = "L",
                tooltip = "Engine total swept displacement in litres.",
                onValueChange = vm::updateDisplacement,
                modifier = Modifier.width(152.dp),
            )
            ColumnParameterField(
                label = "RPM",
                value = state.maxRpm,
                unit = "",
                tooltip = "Reference engine speed for the load-axis airflow and horsepower curves.",
                onValueChange = vm::updateMaxRpm,
                modifier = Modifier.width(136.dp),
            )
            ColumnParameterField(
                label = "Target Load",
                value = state.targetLoad,
                unit = "%",
                tooltip = "The boost this relative load asks for.",
                onValueChange = vm::updateTargetLoad,
                modifier = Modifier.width(148.dp).testTag("plsol-target-load"),
            )
        }
        val targetAbs = state.targetBoostMbarAbs
        val baro = state.barometricPressure.parseDecimalOrNull() ?: 1013.0
        if (targetAbs != null) {
            val relMbar = targetAbs - baro
            val readout = if (state.showMbar) {
                String.format(Locale.ROOT, "%.0f mbar over ambient (%.0f mbar abs)", relMbar, targetAbs)
            } else {
                String.format(Locale.ROOT, "%.1f psi over ambient (%.0f mbar abs)", relMbar * HPA_TO_PSI, targetAbs)
            }
            Row(
                modifier = Modifier.padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Kicker("Boost for target load")
                Text(
                    text = readout,
                    style = TqTheme.typography.monoNumbers,
                    color = tq.text,
                    modifier = Modifier.testTag("plsol-target-boost"),
                )
            }
        }
    }
}

@Composable
private fun StaticVeRpmChart(
    curve: RpmBoostRequestCurve,
    fileCurve: RpmBoostRequestCurve?,
    state: PlsolUiState,
    selectedPill: BoostRequestPill,
) {
    val disp = state.displacement.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 2.7
    when (selectedPill) {
        BoostRequestPill.REQUEST -> {
            val requestPts = if (state.showMbar) curve.boostOverAmbientMbar() else curve.boostOverAmbientPsi()
            val unitLabel = if (state.showMbar) "mbar" else "psi"
            val inRev = state.request?.readLabel ?: "file"
            val muted = TqTheme.colors.text3
            val mostLogged = state.request?.load?.mostLogged.orEmpty()
            val series = buildList {
                if (fileCurve != null) {
                    add(
                        ChartSeries(
                            name = "In $inRev",
                            points = if (state.showMbar) fileCurve.boostOverAmbientMbar()
                            else fileCurve.boostOverAmbientPsi(),
                            color = muted,
                            dashed = true,
                        )
                    )
                }
                add(
                    ChartSeries(
                        name = "Request",
                        points = requestPts,
                        color = Primary,
                        showLine = true,
                        showPoints = true,
                    )
                )
                val rpm = state.request?.load?.proposal?.ldrxn?.curve?.rpm
                if (rpm != null && mostLogged.isNotEmpty()) {
                    add(
                        ChartSeries(
                            name = "Most boost logged",
                            points = mostLogged.toSortedMap().map { (column, mbar) ->
                                rpm[column] to if (state.showMbar) mbar else mbar * HPA_TO_PSI
                            },
                            color = ChartBlue,
                        )
                    )
                }
                if (state.loggedWotRpmPoints.isNotEmpty()) {
                    val logged = state.loggedWotRpmPoints.map { p ->
                        p.rpm to if (state.showMbar) p.boostMbarOverAmbient else p.boostPsiOverAmbient
                    }
                    add(
                        ChartSeries(
                            name = "Logged (WOT)",
                            points = logged,
                            color = ChartGreen,
                            showLine = false,
                            showPoints = true,
                        )
                    )
                }
            }
            LineChart(
                series = series,
                title = "Boost Request",
                xAxisLabel = "RPM",
                yAxisLabel = unitLabel,
                modifier = Modifier.fillMaxSize(),
            )
        }
        BoostRequestPill.AIRFLOW -> {
            val series = buildList {
                add(
                    ChartSeries(
                        name = "Request",
                        points = curve.airflowPoints(),
                        color = Primary,
                        showLine = true,
                        showPoints = true,
                    )
                )
                val loggedAirflow = state.loggedWotRpmPoints.mapNotNull { p ->
                    val gs = p.airflowGs ?: if (p.loadPct > 0.0) {
                        EngineLoad.getAirflow(p.loadPct * 0.01, p.rpm, disp)
                    } else null
                    gs?.let { p.rpm to it }
                }
                if (loggedAirflow.isNotEmpty()) {
                    add(
                        ChartSeries(
                            name = "Logged (WOT)",
                            points = loggedAirflow,
                            color = ChartGreen,
                            showLine = false,
                            showPoints = true,
                        )
                    )
                }
            }
            LineChart(
                series = series,
                title = "Airflow",
                xAxisLabel = "RPM",
                yAxisLabel = "g/s",
                modifier = Modifier.fillMaxSize(),
            )
        }
        BoostRequestPill.HORSEPOWER -> {
            val series = buildList {
                add(
                    ChartSeries(
                        name = "Request",
                        points = curve.horsepowerPoints(),
                        color = Primary,
                        showLine = true,
                        showPoints = true,
                    )
                )
                val loggedHp = state.loggedWotRpmPoints.mapNotNull { p ->
                    val gs = p.airflowGs ?: if (p.loadPct > 0.0) {
                        EngineLoad.getAirflow(p.loadPct * 0.01, p.rpm, disp)
                    } else null
                    gs?.let { p.rpm to (it / 0.75) }
                }
                if (loggedHp.isNotEmpty()) {
                    add(
                        ChartSeries(
                            name = "Logged (WOT)",
                            points = loggedHp,
                            color = ChartGreen,
                            showLine = false,
                            showPoints = true,
                        )
                    )
                }
            }
            LineChart(
                series = series,
                title = "Horsepower",
                xAxisLabel = "RPM",
                yAxisLabel = "bhp",
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun StaticVeLoadChart(
    state: PlsolUiState,
    selectedPill: BoostRequestPill,
) {
    when (selectedPill) {
        BoostRequestPill.REQUEST -> {
            val absPoints = if (state.showMbar) state.chartData.absolutePointsMbar else state.chartData.absolutePoints
            val relPoints = if (state.showMbar) state.chartData.relativePointsMbar else state.chartData.relativePoints
            val unitLabel = if (state.showMbar) "mbar" else "psi"
            val series = mutableListOf(
                ChartSeries(
                    name = "Requested Absolute",
                    points = absPoints,
                    color = Primary,
                ),
                ChartSeries(
                    name = "Requested Relative (Boost)",
                    points = relPoints,
                    color = ChartRed,
                ),
            )
            val activeLogPoints = if (state.showMbar) state.loggedPointsMbar else state.loggedPoints
            if (activeLogPoints.isNotEmpty()) {
                series.add(
                    ChartSeries(
                        name = "Logged (WOT)",
                        points = activeLogPoints,
                        color = ChartGreen,
                        showLine = false,
                        showPoints = true,
                    )
                )
            }
            LineChart(
                series = series,
                title = "PLSOL",
                xAxisLabel = "Requested Load",
                yAxisLabel = unitLabel,
                modifier = Modifier.fillMaxSize(),
            )
        }
        BoostRequestPill.AIRFLOW -> {
            LineChart(
                series = listOf(
                    ChartSeries(
                        name = "Airflow",
                        points = state.chartData.airflowPoints,
                        color = Primary,
                    )
                ),
                title = "Airflow",
                xAxisLabel = "Requested Load",
                yAxisLabel = "g/s",
                modifier = Modifier.fillMaxSize(),
            )
        }
        BoostRequestPill.HORSEPOWER -> {
            LineChart(
                series = listOf(
                    ChartSeries(
                        name = "Horsepower",
                        points = state.chartData.horsepowerPoints,
                        color = Primary,
                    )
                ),
                title = "Horsepower",
                xAxisLabel = "Requested Load",
                yAxisLabel = "bhp",
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** The boost limit's sea-level column over engine speed, as it would be written and as the file has it. */
@Composable
private fun LimitRequestChart(
    curve: RpmBoostRequestCurve,
    state: PlsolUiState,
    selectedPill: BoostRequestPill,
) {
    val points: (RpmBoostRequestCurve) -> List<Pair<Double, Double>> = { of ->
        when (selectedPill) {
            BoostRequestPill.REQUEST -> of.rpmAxis.zip(of.requestedAbsoluteMbar)
            BoostRequestPill.AIRFLOW -> of.airflowPoints()
            BoostRequestPill.HORSEPOWER -> of.horsepowerPoints()
        }.filter { it.second.isFinite() }
    }
    val inFile = state.fileCurves[PlsolUiState.LIMIT_REQUEST]
    LineChart(
        series = listOfNotNull(
            ChartSeries(name = "Requested", points = points(curve), color = Primary),
            inFile?.let {
                ChartSeries(name = "In ${state.request?.readLabel ?: "file"}", points = points(it), color = ChartRed)
            },
            state.loggedLimit?.let(points)?.takeIf { it.isNotEmpty() }?.let {
                ChartSeries(name = "Logged (WOT)", points = it, color = ChartGreen, showLine = false, showPoints = true)
            },
        ),
        title = when (selectedPill) {
            BoostRequestPill.REQUEST -> "Boost limit"
            BoostRequestPill.AIRFLOW -> "Airflow of the limit"
            BoostRequestPill.HORSEPOWER -> "Power of the limit"
        },
        xAxisLabel = "rpm",
        yAxisLabel = when (selectedPill) {
            BoostRequestPill.REQUEST -> "mbar absolute"
            BoostRequestPill.AIRFLOW -> "g/s"
            BoostRequestPill.HORSEPOWER -> "bhp"
        },
        modifier = Modifier.fillMaxSize(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Med17BoostRequestBody(
    state: PlsolUiState,
    selectedPill: BoostRequestPill,
    vm: PlsolViewModel,
) {
    val tq = TqTheme.colors

    // ── Main chart plate (mbar absolute only, Med17BoostRequest artboard) ──
    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        val limit = state.rpmCurves[PlsolUiState.LIMIT_REQUEST]
        val noteText = state.pbrintsNoteText
        // The note is about the curve of boost for the load, which a definition with a limit does not draw.
        if (noteText != null && limit == null && selectedPill == BoostRequestPill.REQUEST) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusDot(
                    if (state.pbrintsSource == PbrintsSource.MISSING) StatusKind.Warn else StatusKind.Ok,
                )
                Text(
                    text = noteText,
                    style = TqTheme.typography.bodySmall,
                    color = if (state.pbrintsSource == PbrintsSource.MISSING) tq.warn else tq.text2,
                    modifier = Modifier.testTag("plsol-pbrints-chart-note"),
                )
            }
        }

        if (limit != null) {
            Box(modifier = Modifier.fillMaxWidth().height(340.dp).testTag("plsol-limit-chart")) {
                LimitRequestChart(limit, state, selectedPill)
            }
        }
        if (limit == null) Box(modifier = Modifier.fillMaxWidth().height(340.dp).testTag("plsol-load-chart")) {
            when (selectedPill) {
                BoostRequestPill.REQUEST -> {
                    val series = buildList {
                        add(
                            ChartSeries(
                                name = "Boost for the load",
                                points = state.chartData.absolutePointsMbar,
                                color = Primary,
                            )
                        )
                        if (state.loggedPointsMbar.isNotEmpty()) {
                            add(
                                ChartSeries(
                                    name = "Logged (WOT)",
                                    points = state.loggedPointsMbar,
                                    color = ChartGreen,
                                    showLine = false,
                                    showPoints = true,
                                )
                            )
                        }
                    }
                    LineChart(
                        series = series,
                        title = "Boost for the load",
                        xAxisLabel = "% load",
                        yAxisLabel = "mbar absolute",
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                BoostRequestPill.AIRFLOW -> {
                    LineChart(
                        series = listOf(
                            ChartSeries(
                                name = "Airflow",
                                points = state.chartData.airflowPoints,
                                color = Primary,
                            )
                        ),
                        title = "Airflow",
                        xAxisLabel = "% load",
                        yAxisLabel = "g/s",
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                BoostRequestPill.HORSEPOWER -> {
                    LineChart(
                        series = listOf(
                            ChartSeries(
                                name = "Horsepower",
                                points = state.chartData.horsepowerPoints,
                                color = Primary,
                            )
                        ),
                        title = "Horsepower",
                        xAxisLabel = "% load",
                        yAxisLabel = "bhp",
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }

    // ── Boost for the target load plate (Med17BoostRequest artboard) ──────
    Plate(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Target Load",
                style = TqTheme.typography.bodyMedium,
                color = tq.text2,
            )
            TqPillField(
                value = state.targetLoad,
                onValueChange = vm::updateTargetLoad,
                modifier = Modifier.width(128.dp).testTag("plsol-target-load"),
            )
            Text(
                text = "%",
                style = TqTheme.typography.monoNumbers,
                color = tq.text3,
            )
            Text(
                text = "→",
                style = TqTheme.typography.bodyMedium,
                color = tq.text3,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Kicker("Boost")
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val boostText = state.targetBoostMbarAbs?.let {
                        String.format(Locale.ROOT, "%,.0f", it)
                    } ?: "—"
                    Text(
                        text = boostText,
                        style = TqTheme.typography.headlineLarge.copy(fontFeatureSettings = "tnum"),
                        color = tq.text,
                        modifier = Modifier.testTag("plsol-target-boost"),
                    )
                    Text(
                        text = "mbar abs",
                        style = TqTheme.typography.monoNumbers,
                        color = tq.text3,
                        modifier = Modifier.padding(bottom = 3.dp),
                    )
                }
            }
        }
    }

    // ── Parameters plate ──────────────────────────────────────────────────
    Plate(
        modifier = Modifier.fillMaxWidth(),
        variant = if (state.pbrintsSource == PbrintsSource.MISSING) PlateVariant.Amber else PlateVariant.Normal,
        contentPadding = PaddingValues(16.dp),
    ) {
        Kicker("Parameters", modifier = Modifier.padding(bottom = 8.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ColumnParameterField(
                label = "Barometric Pressure",
                value = state.barometricPressure,
                unit = "mbar",
                tooltip = "Ambient atmospheric pressure. Standard sea level = 1013 mbar.",
                onValueChange = vm::updateBarometricPressure,
                modifier = Modifier.width(172.dp),
            )
            ColumnParameterField(
                label = "Intake Air Temperature",
                value = state.intakeAirTemp,
                unit = "C",
                tooltip = state.plsolCopy.iatTooltip,
                onValueChange = vm::updateIntakeAirTemp,
                modifier = Modifier.width(172.dp),
            )
            ColumnParameterField(
                label = state.plsolCopy.kfurlLabel,
                value = state.kfurl,
                unit = "%/hPa",
                tooltip = state.plsolCopy.kfurlTooltip,
                onValueChange = vm::updateKfurl,
                modifier = Modifier.width(172.dp),
            )
            ColumnParameterField(
                label = "pbrints_w",
                value = state.pbrints,
                unit = "hPa",
                tooltip = "MED17 target residual-gas partial pressure (BGLWM pbrints_w). psrs_w = rlsol / fupsrls_w + pbrints_w.",
                onValueChange = vm::updatePbrints,
                modifier = Modifier.width(164.dp).testTag("plsol-pbrints"),
            )
            ColumnParameterField(
                label = "Displacement",
                value = state.displacement,
                unit = "L",
                tooltip = "Engine total swept displacement in litres.",
                onValueChange = vm::updateDisplacement,
                modifier = Modifier.width(152.dp),
            )
            ColumnParameterField(
                label = "RPM",
                value = state.maxRpm,
                unit = "",
                tooltip = "Reference engine speed for airflow and horsepower curves.",
                onValueChange = vm::updateMaxRpm,
                modifier = Modifier.width(136.dp),
            )
        }
        state.pbrintsNoteText?.let { noteText ->
            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusDot(
                    if (state.pbrintsSource == PbrintsSource.MISSING) StatusKind.Warn else StatusKind.Ok,
                )
                Text(
                    text = noteText,
                    style = TqTheme.typography.bodySmall,
                    color = if (state.pbrintsSource == PbrintsSource.MISSING) tq.warn else tq.text2,
                    modifier = Modifier.testTag("plsol-pbrints-note"),
                )
            }
        }
    }
}
