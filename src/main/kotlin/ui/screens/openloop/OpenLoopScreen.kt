package ui.screens.openloop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberOpenLoopViewModel
import domain.math.CurveFitter
import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopLogMatch
import domain.model.openloopfueling.align.OpenLoopLogMatches
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrection
import domain.port.BinWriteOutcome
import domain.port.OpenLoopFilterSettings
import kotlinx.coroutines.delay
import org.apache.commons.math3.stat.descriptive.moment.Mean
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.InfoTooltip
import ui.components.LineChart
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.ScatterPlot
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.parseDecimalOrNull
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.fueling.Med9MlhfmUnavailable
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.screens.projects.LinkText
import ui.theme.ChartGreen
import ui.theme.ChartMagenta
import ui.theme.ChartRed
import ui.theme.Primary
import ui.theme.TqTheme
import ui.theme.chartBlue
import ui.theme.chartRed

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * Open-Loop MLHFM calibration screen.
 *
 * Pure declarative Compose view backed by [OpenLoopViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests). Contains zero direct calls to `BinParser`,
 * `BinWriter`, `OpenLoopLogParser`, `AfrLogParser`, `MlhfmPreferences`, `ProfileManager`,
 * or `OpenLoopFuelingLogFilterPreferences`.
 */
@Composable
fun OpenLoopScreen(
    initialTab: Int = 0,
    initialLogSubTab: Int = 0,
    initialCorrectionSubTab: Int = 0,
    autoFitDegree: Int? = null,
    viewModel: OpenLoopViewModel? = null
) {
    val vm = viewModel ?: rememberOpenLoopViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    LaunchedEffect(vm, initialTab) {
        if (initialTab != 0) vm.setInitialTab(initialTab)
    }
    LaunchedEffect(state.mlhfmWriteOutcome) {
        if (state.mlhfmWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessMlhfmWriteOutcome()
        }
    }
    LaunchedEffect(state.correctionWriteOutcome) {
        if (state.correctionWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessCorrectionWriteOutcome()
        }
    }

    val me7Logs = rememberToolLogs(LogTool.OPEN_LOOP)
    val afrLogs = rememberToolLogs(LogTool.OPEN_LOOP_AFR)
    LaunchedEffect(me7Logs?.signature) {
        val logs = me7Logs ?: return@LaunchedEffect
        vm.onMe7ToolLogsChanged(logs.signature, logs.files)
    }
    LaunchedEffect(afrLogs?.signature) {
        val logs = afrLogs ?: return@LaunchedEffect
        vm.onAfrToolLogsChanged(logs.signature, logs.files)
    }

    val tabTitles = listOf("ME7 Logs", "MLHFM", "Correction")

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = state.selectedTab) {
            tabTitles.forEachIndexed { index, title ->
                val enabled = state.isTabEnabled(index)
                Tab(
                    selected = state.selectedTab == index,
                    onClick = { vm.selectTab(index) },
                    enabled = enabled,
                    modifier = Modifier.testTag("ol-tab-$index"),
                    text = {
                        Text(
                            title,
                            color = if (enabled) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        )
                    }
                )
            }
        }

        if (!state.hasMlhfmCapability) {
            Med9MlhfmUnavailable("ol-platform-unavailable")
        } else if (!state.hasMap) {
            Text(
                state.mapError ?: "Load a BIN and select its MLHFM map in Setup → Map Definitions.",
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium
            )
        }

        when (state.selectedTab) {
            0 -> OpenLoopLogsTab(
                state = state,
                me7Logs = me7Logs,
                afrLogs = afrLogs,
                onSaveFilter = { vm.saveFilterSettings(it) },
                onOffset = vm::setManualOffset,
                initialLogSubTab = initialLogSubTab
            )
            1 -> OpenLoopMlhfmTab(
                correction = state.correction,
                writeTarget = writeTarget,
                writeStatus = state.mlhfmWriteOutcome.toWriteStatus(),
                onWriteMlhfm = { vm.writeFromMlhfmTab() }
            )
            2 -> OpenLoopCorrectionTab(
                correction = state.correction,
                fitError = state.fitError,
                writeTarget = writeTarget,
                writeStatus = state.correctionWriteOutcome.toWriteStatus(),
                onClearFitError = { vm.clearFitError() },
                onFitPolynomial = { degreeText, enforceMonotone -> vm.fitPolynomial(degreeText, enforceMonotone) },
                onAutoFit = { degree -> vm.autoFitPolynomial(degree) },
                onWriteMlhfm = { vm.writeFromCorrectionTab() },
                initialSubTab = initialCorrectionSubTab,
                autoFitDegree = autoFitDegree
            )
        }
    }
}

// -- ME7 Logs Tab --

@Composable
private fun OpenLoopLogsTab(
    state: OpenLoopUiState,
    me7Logs: ToolLogs?,
    afrLogs: ToolLogs?,
    onSaveFilter: (OpenLoopFilterSettings) -> Unit,
    onOffset: (LogPairKey, Double?) -> Unit,
    initialLogSubTab: Int = 0
) {
    var showFilterDialog by remember { mutableStateOf(false) }
    var logSubTab by remember { mutableStateOf(initialLogSubTab) }
    var alignmentPair by remember { mutableStateOf<LogPairKey?>(null) }
    val logSubTabs = listOf("Fueling", "Airflow", "Alignment")

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = logSubTab) {
            logSubTabs.forEachIndexed { index, title ->
                Tab(
                    selected = logSubTab == index,
                    onClick = { logSubTab = index },
                    modifier = Modifier.testTag("ol-log-tab-$index"),
                    text = { Text(title, style = MaterialTheme.typography.bodySmall) }
                )
            }
        }

        if (logSubTab == 2) {
            OpenLoopAlignmentTab(state, alignmentPair, onSelect = { alignmentPair = it }, onOffset = onOffset) {
                LogProblem(state.logProblem, "ol-log-problem")
                LogProblem(state.afrProblem, "ol-afr-log-problem")
                LogBars(me7Logs, afrLogs)
            }
            return@Column
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (logSubTab) {
                0 -> FuelingChart(state.fuelingPlot)
                1 -> AirflowChart(state.airflowPlot)
            }
        }

        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                PrerequisiteRow(
                    label = "ME7 log",
                    detail = state.me7FileNames.summary(),
                    met = state.me7FileNames.isNotEmpty() && state.logProblem == null
                )

                LogProblem(state.logProblem, "ol-log-problem")

                PrerequisiteRow(
                    label = "Zeitronix log",
                    detail = state.afrFileNames.summary(),
                    met = state.afrFileNames.isNotEmpty() && state.afrProblem == null
                )

                LogProblem(state.afrProblem, "ol-afr-log-problem")

                LogMatches(state.matches) { key ->
                    alignmentPair = key
                    logSubTab = 2
                }

                Spacer(modifier = Modifier.height(12.dp))

                LogBars(me7Logs, afrLogs)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { showFilterDialog = true },
                        modifier = Modifier.testTag("ol-configure-filter")
                    ) {
                        Text("Configure Filter")
                    }
                }
            }
        }
    }

    if (showFilterDialog) {
        OpenLoopFilterDialog(
            initial = state.filterSettings,
            onDismiss = { showFilterDialog = false },
            onApply = { updated ->
                onSaveFilter(updated)
                showFilterDialog = false
            }
        )
    }
}

@Composable
private fun LogProblem(problem: String?, tag: String) {
    if (problem == null) return
    Text(
        text = problem,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.testTag(tag)
    )
}

@Composable
private fun LogBars(me7Logs: ToolLogs?, afrLogs: ToolLogs?) {
    if (me7Logs == null && afrLogs == null) return
    Column(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        me7Logs?.let { ToolLogsBar(it) }
        afrLogs?.let { ToolLogsBar(it) }
    }
}

private fun List<String>.summary(): String = when (size) {
    0 -> "Not loaded"
    1 -> single()
    else -> "$size logs"
}

/** One line per ME7 log: its open-loop pulls and the Zeitronix logs recorded with it. */
@Composable
private fun LogMatches(matches: OpenLoopLogMatches, onAlign: (LogPairKey) -> Unit) {
    if (matches.logs.isEmpty()) return
    val tq = TqTheme.colors
    Column(Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
        matches.logs.forEachIndexed { i, log ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    log.describe(),
                    style = TqTheme.typography.bodySmall,
                    color = when {
                        log.measuredPulls > 0 -> tq.ok
                        log.openLoopPulls > 0 && log.widebands.isNotEmpty() -> tq.bad
                        else -> tq.text2
                    },
                    modifier = Modifier.weight(1f, fill = false).testTag("ol-match-$i"),
                )
                log.widebands.firstOrNull()?.let {
                    LinkText(
                        "Align", { onAlign(LogPairKey(log.id, it.id)) },
                        Modifier.testTag("ol-match-align-$i").semantics { role = Role.Button; contentDescription = "Align ${log.name}" },
                    )
                }
            }
        }
    }
}

internal fun OpenLoopLogMatch.describe(): String {
    val pulls = if (openLoopPulls == 1) "1 open-loop pull" else "$openLoopPulls open-loop pulls"
    return "$name: " + when {
        openLoopPulls == 0 -> "no open-loop pulls"
        hasOwnWideband -> "$measuredPulls of $pulls measured by its own wideband"
        measuredPulls > 0 -> "$measuredPulls of $pulls measured by ${measuredBy.joinToString(" and ")}"
        aligned.isNotEmpty() -> "$pulls, none of them in ${aligned.joinToString(" or ") { it.name }}"
        widebands.isNotEmpty() -> "$pulls, no matching Zeitronix log. " + widebands.first().let {
            "${it.name}: ${(it.alignment as LogAlignment.Refused).text}."
        }
        else -> pulls
    }
}

@Composable
private fun FuelingChart(fuelingPlot: OpenLoopFuelingPlot) {
    val tq = TqTheme.colors
    val series = remember(fuelingPlot, tq) {
        buildList {
            for ((_, points) in fuelingPlot.desiredAfrSeries) {
                add(ChartSeries("Desired AFR", points, tq.violet, showLine = true, showPoints = false))
            }
            for ((_, points) in fuelingPlot.actualAfrSeries) {
                add(ChartSeries("Actual AFR", points, tq.chartRed, showLine = true, showPoints = false))
            }
        }
    }

    LineChart(
        series = series,
        title = "Fueling",
        xAxisLabel = "RPM",
        yAxisLabel = "AFR"
    )
}

@Composable
private fun AirflowChart(airflowPlot: OpenLoopAirflowPlot) {
    val tq = TqTheme.colors
    val series = remember(airflowPlot, tq) {
        buildList {
            for ((_, points) in airflowPlot.measuredSeries) {
                add(ChartSeries("Measured airflow", points, tq.violet, showLine = true, showPoints = false))
            }
            for ((_, points) in airflowPlot.estimatedSeries) {
                add(ChartSeries("Estimated airflow", points, tq.chartRed, showLine = true, showPoints = false))
            }
        }
    }

    LineChart(
        series = series,
        title = "Airflow",
        xAxisLabel = "RPM",
        yAxisLabel = "g/sec"
    )
}

@Composable
private fun OpenLoopFilterDialog(
    initial: OpenLoopFilterSettings,
    onDismiss: () -> Unit,
    onApply: (OpenLoopFilterSettings) -> Unit
) {
    var minTps by remember(initial) { mutableStateOf(initial.minThrottleAngle.toString()) }
    var minRpm by remember(initial) { mutableStateOf(initial.minRpm.toString()) }
    var minMe7Pts by remember(initial) { mutableStateOf(initial.minMe7Points.toString()) }
    var minAfrPts by remember(initial) { mutableStateOf(initial.minAfrPoints.toString()) }
    var maxAfr by remember(initial) { mutableStateOf(initial.maxAfr.toString()) }
    var fuelInjSize by remember(initial) { mutableStateOf(initial.fuelInjectorSize.toString()) }
    var fuelDensity by remember(initial) { mutableStateOf(initial.gasolineGramsPerCubicCentimeter.toString()) }
    var numInjectors by remember(initial) { mutableStateOf(initial.numFuelInjectors.toString()) }
    var stoichAfrText by remember(initial) { mutableStateOf(initial.stoichAfr.toString()) }
    var transportLagText by remember(initial) { mutableStateOf(initial.transportLagMs.toString()) }
    var mlofsText by remember(initial) { mutableStateOf(initial.mlofsKgH.toString()) }
    var tvubText by remember(initial) { mutableStateOf(initial.tvubDeadTimeMs.toString()) }
    var widebandMe75 by remember(initial) { mutableStateOf(initial.widebandMe75Mode) }
    var cleanBinning by remember(initial) { mutableStateOf(initial.cleanBinning) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configure Open Loop Filter") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                ParameterField(
                    value = minTps, onValueChange = { minTps = it },
                    label = "Minimum Throttle Angle",
                    tooltip = "Minimum throttle plate opening angle (%) to include a sample. Use your WOT threshold (e.g. 80%) to isolate full-load data.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-tps")
                )
                ParameterField(
                    value = minRpm, onValueChange = { minRpm = it },
                    label = "Minimum RPM",
                    tooltip = "Minimum engine speed (RPM) to include a sample. Excludes idle and low-speed data that would skew the MLHFM correction.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-rpm")
                )
                ParameterField(
                    value = minMe7Pts, onValueChange = { minMe7Pts = it },
                    label = "Minimum ME7 Points",
                    tooltip = "Minimum number of ME7 log samples required per MLHFM voltage bin before a correction is computed. Increase to reduce noise from sparse bins.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-me7pts")
                )
                ParameterField(
                    value = minAfrPts, onValueChange = { minAfrPts = it },
                    label = "Minimum AFR Points",
                    tooltip = "Minimum number of wideband AFR samples required per bin. Bins with fewer points are excluded to avoid corrections based on sparse data.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-afrpts")
                )
                ParameterField(
                    value = maxAfr, onValueChange = { maxAfr = it },
                    label = "Maximum AFR",
                    tooltip = "AFR readings above this value are excluded as lean spikes or wideband errors. Typical WOT target is 11–13 AFR so values above ~15 are usually invalid.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-maxafr")
                )
                ParameterField(
                    value = fuelInjSize, onValueChange = { fuelInjSize = it },
                    label = "Fuel Injector Size (cc/m)",
                    tooltip = "Static injector flow rate (cc/min) at rated pressure. Used together with fuel density to convert injector pulse width into a fuel mass estimate.",
                    modifier = Modifier.fillMaxWidth()
                )
                ParameterField(
                    value = fuelDensity, onValueChange = { fuelDensity = it },
                    label = "Fuel Density (g/cc)",
                    tooltip = "Mass of fuel per cc (g/cc). Pump gasoline ≈ 0.745 g/cc. Used to convert volumetric injector flow into mass flow for the MLHFM correction.",
                    modifier = Modifier.fillMaxWidth()
                )
                ParameterField(
                    value = numInjectors, onValueChange = { numInjectors = it },
                    label = "Fuel Injectors",
                    tooltip = "Number of fuel injectors. Typically 4 for inline-4, 5 for inline-5, or 6 for V6 (e.g. S4/RS4 2.7T).",
                    modifier = Modifier.fillMaxWidth()
                )
                ParameterField(
                    value = stoichAfrText, onValueChange = { stoichAfrText = it },
                    label = "Stoich AFR (14.7 Gas / 9.77 E85)",
                    tooltip = "Stoichiometric AFR used to convert external wideband AFR to lambda (14.7 for gasoline, 9.765 for E85).",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-stoich")
                )
                ParameterField(
                    value = transportLagText, onValueChange = { transportLagText = it },
                    label = "Wideband Transport Lag (ms)",
                    tooltip = "Exhaust transport delay between cylinder combustion and wideband sensor reading (0 = off, typically 150–250 ms).",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-lag")
                )
                ParameterField(
                    value = mlofsText, onValueChange = { mlofsText = it },
                    label = "MLOFS Offset (kg/h)",
                    tooltip = "HFM5 zero-flow offset (0 when XDF already subtracts 200; 200 for raw 0.1*X XDFs).",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-mlofs")
                )
                ParameterField(
                    value = tvubText, onValueChange = { tvubText = it },
                    label = "Injector Dead Time TVUB (ms)",
                    tooltip = "Dead time subtracted from logged injector pulse width ti_b1 when estimating fuel-based airflow.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-tvub")
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = widebandMe75,
                        onCheckedChange = { widebandMe75 = it },
                        modifier = Modifier.testTag("ol-filter-wideband-me75")
                    )
                    Text("Wideband ME7.5 mode (allow B_lr=1 WOT with lamsoni_w)", style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = cleanBinning,
                        onCheckedChange = { cleanBinning = it },
                        modifier = Modifier.testTag("ol-filter-clean-binning")
                    )
                    Text("Nearest-bin median estimator (no double-binning)", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.testTag("ol-filter-apply"), onClick = {
                val tps = minTps.parseDecimalOrNull()?.takeIf { it in 0.0..100.0 } ?: return@TextButton
                val rpm = minRpm.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                val me7Pts = minMe7Pts.toIntOrNull()?.takeIf { it > 0 } ?: return@TextButton
                val afrPts = minAfrPts.toIntOrNull()?.takeIf { it > 0 } ?: return@TextButton
                val afrMax = maxAfr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val injSize = fuelInjSize.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val density = fuelDensity.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val nInj = numInjectors.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val stoich = stoichAfrText.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val lag = transportLagText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                val mlofs = mlofsText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                val tvub = tvubText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                onApply(
                    OpenLoopFilterSettings(
                        minThrottleAngle = tps,
                        minRpm = rpm,
                        minMe7Points = me7Pts,
                        minAfrPoints = afrPts,
                        maxAfr = afrMax,
                        fuelInjectorSize = injSize,
                        gasolineGramsPerCubicCentimeter = density,
                        numFuelInjectors = nInj,
                        stoichAfr = stoich,
                        transportLagMs = lag,
                        mlofsKgH = mlofs,
                        widebandMe75Mode = widebandMe75,
                        cleanBinning = cleanBinning,
                        tvubDeadTimeMs = tvub
                    )
                )
            }) { Text("OK") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

// -- Correction Tab --

@Composable
private fun OpenLoopCorrectionTab(
    correction: OpenLoopMlhfmCorrection?,
    fitError: String?,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    onClearFitError: () -> Unit,
    onFitPolynomial: (String, Boolean) -> Unit,
    onAutoFit: (Int) -> Unit,
    onWriteMlhfm: () -> Unit,
    initialSubTab: Int = 0,
    autoFitDegree: Int? = null
) {
    // Above the early return: re-reading a written BIN drops the correction for a moment, so
    // active sub-tab and polynomial degree survive the transient null.
    var polynomialDegree by remember { mutableStateOf(autoFitDegree ?: 6) }
    var degreeText by remember { mutableStateOf(polynomialDegree.toString()) }
    var correctionSubTab by remember { mutableStateOf(initialSubTab) }
    var autoFitDone by remember(autoFitDegree) { mutableStateOf(false) }

    if (correction == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No correction data available.")
        }
        return
    }

    LaunchedEffect(autoFitDegree, correction) {
        if (autoFitDegree != null && !autoFitDone && correction.correctedMlhfm.yAxis.isNotEmpty()) {
            autoFitDone = true
            onAutoFit(autoFitDegree)
        }
    }
    val correctionSubTabs = listOf("MLHFM", "AFR Correction %")

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = correctionSubTab) {
            correctionSubTabs.forEachIndexed { index, title ->
                Tab(
                    selected = correctionSubTab == index,
                    onClick = { correctionSubTab = index },
                    text = { Text(title, style = MaterialTheme.typography.bodySmall) }
                )
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (correctionSubTab) {
                0 -> OpenLoopCorrectionMlhfmChart(correction)
                1 -> OpenLoopAfrCorrectionChart(correction)
            }
        }

        if (correctionSubTab == 0) {
            var enforceMonotone by remember { mutableStateOf(false) }
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Polynomial Degree:", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.width(4.dp))
                    InfoTooltip(
                        title = "Polynomial Degree",
                        text = "Degree of the polynomial curve fit applied to the MLHFM correction. Higher values fit more closely but may overfit noise. 5–7 is typical for a smooth result."
                    )
                    Spacer(Modifier.width(8.dp))
                    val currentInt = degreeText.toIntOrNull()
                    OutlinedButton(
                        onClick = {
                            val next = ((currentInt ?: polynomialDegree) - 1).coerceAtLeast(1)
                            degreeText = next.toString()
                            polynomialDegree = next
                            onClearFitError()
                        },
                        enabled = (currentInt ?: polynomialDegree) > 1,
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.size(40.dp).testTag("ol-poly-degree-dec")
                    ) {
                        Text("−", style = MaterialTheme.typography.titleMedium)
                    }
                    Spacer(Modifier.width(6.dp))
                    OutlinedTextField(
                        value = degreeText,
                        onValueChange = {
                            degreeText = it
                            onClearFitError()
                            it.toIntOrNull()?.let { v -> polynomialDegree = v }
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(textAlign = TextAlign.Center),
                        modifier = Modifier.width(68.dp).testTag("ol-poly-degree")
                    )
                    Spacer(Modifier.width(6.dp))
                    OutlinedButton(
                        onClick = {
                            val next = ((currentInt ?: polynomialDegree) + 1)
                                .coerceAtMost(CurveFitter.MAX_POLYNOMIAL_DEGREE)
                            degreeText = next.toString()
                            polynomialDegree = next
                            onClearFitError()
                        },
                        enabled = (currentInt ?: polynomialDegree) < CurveFitter.MAX_POLYNOMIAL_DEGREE,
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.size(40.dp).testTag("ol-poly-degree-inc")
                    ) {
                        Text("+", style = MaterialTheme.typography.titleMedium)
                    }
                    Spacer(Modifier.width(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = enforceMonotone,
                            onCheckedChange = { enforceMonotone = it },
                            modifier = Modifier.testTag("ol-fit-monotone")
                        )
                        Text("Monotone", style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { onFitPolynomial(degreeText, enforceMonotone) },
                        modifier = Modifier.testTag("ol-fit-mlhfm")
                    ) {
                        Text("Fit MLHFM")
                    }
                    Spacer(Modifier.width(16.dp))
                    Button(
                        modifier = Modifier.testTag("ol-correction-mlhfm-write"),
                        enabled = writeTarget.isWritable,
                        onClick = onWriteMlhfm
                    ) {
                        Text(writeTarget.writeLabel("MLHFM"))
                    }
                    Spacer(Modifier.width(12.dp))
                    WriteStatusLine(writeStatus, Modifier.testTag("ol-correction-mlhfm-write-status"))
                    Spacer(Modifier.width(12.dp))
                    WriteTargetNote(writeTarget)
                }
                fitError?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 6.dp).testTag("ol-fit-error")
                    )
                }
            }
        }
    }
}

@Composable
private fun OpenLoopCorrectionMlhfmChart(correction: OpenLoopMlhfmCorrection) {
    val inputPoints = remember(correction) {
        correction.inputMlhfm.yAxis.indices.map { i ->
            correction.inputMlhfm.yAxis[i] to correction.inputMlhfm.zAxis[i][0]
        }
    }
    val correctedPoints = remember(correction) {
        val mlhfm = correction.fitMlhfm
        if (mlhfm.yAxis.isNotEmpty()) {
            mlhfm.yAxis.indices.map { i -> mlhfm.yAxis[i] to mlhfm.zAxis[i][0] }
        } else {
            correction.correctedMlhfm.yAxis.indices.map { i ->
                correction.correctedMlhfm.yAxis[i] to correction.correctedMlhfm.zAxis[i][0]
            }
        }
    }

    Row(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            LineChart(
                series = listOf(
                    ChartSeries("MLHFM", inputPoints, Primary, showLine = true, showPoints = false),
                    ChartSeries("Corrected MLHFM", correctedPoints, ChartRed, showLine = true, showPoints = false)
                ),
                title = "Corrected MLHFM",
                xAxisLabel = "Voltage",
                yAxisLabel = "kg/hr"
            )
        }

        val displayMlhfm = correction.fitMlhfm.let {
            if (it.yAxis.isNotEmpty()) it else correction.correctedMlhfm
        }
        if (displayMlhfm.zAxis.isNotEmpty()) {
            Box(modifier = Modifier.width(140.dp).fillMaxHeight()) {
                MapTable(map = displayMlhfm, editable = false)
            }
        }
    }
}

@Composable
private fun OpenLoopAfrCorrectionChart(correction: OpenLoopMlhfmCorrection) {
    val mean = remember { Mean() }

    val rawPoints = remember(correction) {
        correction.correctionsAfrMap.flatMap { (voltage, values) ->
            values.filter { !it.isNaN() }.map { voltage to it }
        }
    }
    val meanLine = remember(correction) {
        correction.meanAfrMap.filter { !it.value.isNaN() }.map { (voltage, value) -> voltage to value }
    }
    val modeLine = remember(correction) {
        correction.modeAfrMap.mapNotNull { (voltage, modes) ->
            if (modes.isEmpty()) null
            else voltage to mean.evaluate(modes, 0, modes.size)
        }
    }
    val correctedLine = remember(correction) {
        correction.correctedAfrMap.filter { !it.value.isNaN() }.map { (voltage, value) -> voltage to value }
    }

    val series = listOf(
        ChartSeries("AFR Corrections %", rawPoints, Primary, showLine = false, showPoints = true),
        ChartSeries("Final AFR Correction %", correctedLine, ChartRed, showLine = true, showPoints = false),
        ChartSeries("Mean AFR Correction %", meanLine, ChartGreen, showLine = true, showPoints = false),
        ChartSeries("Mode AFR Correction %", modeLine, ChartMagenta, showLine = true, showPoints = false)
    )

    ScatterPlot(
        series = series,
        title = "AFR Correction %",
        xAxisLabel = "Voltage",
        yAxisLabel = "Correction %"
    )
}

// -- MLHFM Tab --

@Composable
private fun OpenLoopMlhfmTab(
    correction: OpenLoopMlhfmCorrection?,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    onWriteMlhfm: () -> Unit
) {
    val tq = TqTheme.colors

    if (correction == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No correction data available.")
        }
        return
    }

    val inputPoints = remember(correction) {
        correction.inputMlhfm.yAxis.indices.map { i ->
            correction.inputMlhfm.yAxis[i] to correction.inputMlhfm.zAxis[i][0]
        }
    }
    val correctedPoints = remember(correction) {
        correction.correctedMlhfm.yAxis.indices.map { i ->
            correction.correctedMlhfm.yAxis[i] to correction.correctedMlhfm.zAxis[i][0]
        }
    }
    val fitPoints = remember(correction) {
        if (correction.fitMlhfm.yAxis.isNotEmpty()) {
            correction.fitMlhfm.yAxis.indices.map { i ->
                correction.fitMlhfm.yAxis[i] to correction.fitMlhfm.zAxis[i][0]
            }
        } else emptyList()
    }

    val allSeries = remember(correction, tq) {
        buildList {
            add(ChartSeries("Original MLHFM", inputPoints, tq.violet, showLine = true, showPoints = false))
            add(ChartSeries("Corrected MLHFM", correctedPoints, tq.chartRed, showLine = true, showPoints = false))
            if (fitPoints.isNotEmpty()) {
                add(ChartSeries("Fitted MLHFM", fitPoints, tq.chartBlue, showLine = true, showPoints = false))
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                LineChart(
                    series = allSeries,
                    title = "MLHFM",
                    xAxisLabel = "Voltage",
                    yAxisLabel = "kg/hr"
                )
            }

            val displayMlhfm = correction.fitMlhfm.let {
                if (it.yAxis.isNotEmpty()) it else correction.correctedMlhfm
            }
            if (displayMlhfm.zAxis.isNotEmpty()) {
                Box(modifier = Modifier.width(140.dp).fillMaxHeight()) {
                    MapTable(map = displayMlhfm, editable = false)
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                modifier = Modifier.testTag("ol-mlhfm-write"),
                enabled = writeTarget.isWritable,
                onClick = onWriteMlhfm
            ) {
                Text(writeTarget.writeLabel("MLHFM"))
            }
            Spacer(Modifier.width(12.dp))
            WriteStatusLine(writeStatus, Modifier.testTag("ol-mlhfm-write-status"))
            Spacer(Modifier.width(12.dp))
            WriteTargetNote(writeTarget)
        }
    }
}

@Composable
private fun PrerequisiteRow(label: String, detail: String, met: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (met) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (met) "Ready" else "Not ready",
            tint = if (met) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )

        Spacer(modifier = Modifier.width(8.dp))

        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(100.dp)
        )

        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
