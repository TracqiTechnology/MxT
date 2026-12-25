package ui.screens.closedloop

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.logs.StoredLog
import data.project.revLabel
import di.rememberClosedLoopViewModel
import domain.model.closedloopfueling.ClosedLoopFuelingCorrection
import domain.port.BinWriteOutcome
import domain.port.ClosedLoopFilterSettings
import kotlinx.coroutines.delay
import org.apache.commons.math3.stat.descriptive.moment.Mean
import ui.components.*
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.components.tq.TqViewPills
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.fueling.Med9MlhfmUnavailable
import ui.screens.fueling.PolynomialFitBandControls
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import ui.theme.chartBlue
import ui.theme.chartGreen
import ui.theme.chartRed
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

@Composable
fun ClosedLoopScreen(
    initialTab: Int = 0,
    initialCorrectionSubTab: Int = 0,
    autoFitDegree: Int? = null,
    viewModel: ClosedLoopViewModel? = null,
) {
    val vm = viewModel ?: rememberClosedLoopViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val tq = TqTheme.colors
    var showFilterDialog by remember { mutableStateOf(false) }
    var showWriteConfirmation by remember { mutableStateOf(false) }

    LaunchedEffect(initialTab) {
        if (initialTab != 0) vm.setInitialTab(initialTab)
    }
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    // Auto-fit for screenshot harness.
    var autoFitDone by remember(autoFitDegree) { mutableStateOf(false) }
    LaunchedEffect(autoFitDegree, state.correction) {
        val correction = state.correction
        if (autoFitDegree != null && !autoFitDone && correction != null && correction.correctedMlhfm.yAxis.isNotEmpty()) {
            autoFitDone = true
            vm.applyAutoFit(autoFitDegree)
        }
    }

    val tabTitles = listOf("MLHFM", "Correction", "Logs")
    val toolLogs = rememberToolLogs(LogTool.CLOSED_LOOP)
    LaunchedEffect(toolLogs?.signature, state.hasMap, state.hasMlhfmCapability) {
        val logs = toolLogs ?: return@LaunchedEffect
        vm.onToolLogsChanged(
            signature = logs.signature,
            files = logs.files,
            label = logs.label,
            hasLogs = logs.logs.isNotEmpty(),
        )
    }

    if (!state.hasMlhfmCapability) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TqViewPills(
                    views = tabTitles.indices.toList(),
                    selected = 0,
                    onSelect = {},
                    label = { tabTitles[it] },
                    enabled = { false },
                    optionTag = { "cl-tab-$it" },
                )
            }
            Med9MlhfmUnavailable("cl-platform-unavailable")
        }
        return
    }

    val bandReason = when {
        !state.binLoaded -> "Load a BIN file to write."
        state.mapError != null -> state.mapError
        !state.hasMap -> "MLHFM is not in this definition"
        else -> null
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Stationary header (#370): controls never share a row with transient loading indicators.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TqViewPills(
                    views = tabTitles.indices.toList(),
                    selected = state.selectedTab.coerceIn(0, tabTitles.lastIndex),
                    onSelect = { vm.selectTab(it) },
                    label = { tabTitles[it] },
                    enabled = { state.isTabEnabled(it) },
                    optionTag = { "cl-tab-$it" },
                )
                TqOutlineButton(
                    text = "Configure Filter",
                    onClick = { showFilterDialog = true },
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("cl-configure-filter"),
                )
            }
            toolLogs?.let { ToolLogsBar(logs = it, facts = null) }
            Box(modifier = Modifier.fillMaxWidth().height(4.dp)) {
                val progress = state.loadProgress
                if (progress != null) {
                    if (progress.total > 0) {
                        LinearProgressIndicator(
                            progress = { (progress.loaded.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }

        PageWithWriteBand(
            modifier = Modifier.weight(1f),
            band = {
                WriteBand(
                    title = "MLHFM",
                    what = "MLHFM",
                    target = writeTarget,
                    onWrite = { showWriteConfirmation = true },
                    enabled = state.canWrite && state.effectiveMlhfm != null,
                    reason = bandReason,
                    status = state.writeOutcome.toWriteStatus(),
                    modifier = Modifier.testTag("cl-write-band"),
                    controls = {
                        PolynomialFitBandControls(
                            prefix = "cl",
                            degreeText = state.polynomialDegreeText,
                            enforceMonotone = state.enforceMonotone,
                            fitEnabled = state.hasCorrection,
                            onDegreeChange = { vm.updatePolynomialDegreeText(it) },
                            onStepDegree = { vm.stepPolynomialDegree(it) },
                            onMonotoneChange = { vm.setEnforceMonotone(it) },
                            onFit = { vm.fitPolynomial(state.polynomialDegreeText, state.enforceMonotone) },
                        )
                    },
                )
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                state.logProblem?.let { problem ->
                    Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = problem,
                            style = TqTheme.typography.bodySmall,
                            color = tq.bad,
                            modifier = Modifier.testTag("cl-log-problem"),
                        )
                    }
                }
                state.skippedNote?.let { note ->
                    Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = note,
                            style = TqTheme.typography.bodySmall,
                            color = tq.text,
                            modifier = Modifier.testTag("cl-skipped-logs"),
                        )
                    }
                }
                state.fitError?.let { msg ->
                    Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = msg,
                            style = TqTheme.typography.bodySmall,
                            color = tq.bad,
                            modifier = Modifier.testTag("cl-fit-error"),
                        )
                    }
                }

                when (state.selectedTab) {
                    0 -> ClosedLoopMlhfmView(
                        state = state,
                        toolLogs = toolLogs,
                        onEdited = { vm.editMlhfm(it) },
                        onMapPasted = { vm.pasteMlhfm(it) },
                        onResetEdited = { vm.resetEditedMlhfm() },
                    )
                    1 -> ClosedLoopCorrectionView(
                        correction = state.correction,
                        initialSubTab = initialCorrectionSubTab,
                    )
                    2 -> ClosedLoopLogsView(
                        state = state,
                        toolLogs = toolLogs,
                    )
                }
            }
        }
    }

    if (showFilterDialog) {
        ClosedLoopFilterDialog(
            initialSettings = state.filterSettings,
            detectedMlofs = state.detectedMlofsKgH,
            onDismiss = { showFilterDialog = false },
            onApply = { updated ->
                vm.updateFilterSettings(updated)
                showFilterDialog = false
            },
        )
    }

    if (showWriteConfirmation) {
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion("MLHFM")) },
            text = { Text("Are you sure you want to write MLHFM to the binary?") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("cl-write-confirm-yes"),
                    onClick = {
                        showWriteConfirmation = false
                        vm.writeMlhfmToDraft()
                    },
                ) {
                    Text("Yes")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) {
                    Text("No")
                }
            },
        )
    }
}

@Composable
private fun ClosedLoopMlhfmView(
    state: ClosedLoopUiState,
    toolLogs: ToolLogs?,
    onEdited: (domain.math.map.Map3d) -> Unit,
    onMapPasted: (domain.math.map.Map3d) -> String?,
    onResetEdited: () -> Unit,
) {
    val tq = TqTheme.colors
    val nav = LocalNavigationState.current

    if (state.mapError != null) {
        Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
            Text(state.mapError, style = TqTheme.typography.bodyMedium, color = tq.bad)
        }
        return
    }

    if (!state.hasMap) {
        Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("MLHFM is not in this definition", style = TqTheme.typography.bodyMedium, color = tq.text)
                TqOutlineButton(
                    text = "Open Setup",
                    onClick = { nav?.openCarSection(CarSection.Setup) },
                    size = TqButtonSize.SMALL,
                )
            }
        }
        return
    }

    val correction = state.correction
    val effective = state.effectiveMlhfm
    if (correction == null || effective == null) {
        if (state.logProblem == null) {
            val emptyMessage = when {
                toolLogs != null && toolLogs.logs.isEmpty() ->
                    if (toolLogs.available.values.all { it.isEmpty() }) "No logs yet" else "No logs selected"
                else -> "No correction data available."
            }
            Plate(modifier = Modifier.fillMaxWidth()) {
                Text(emptyMessage, style = TqTheme.typography.bodyMedium, color = tq.text2)
            }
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
    val series = remember(correction, state.activeRevisionLabel, tq) {
        buildList {
            add(ChartSeries("In ${state.activeRevisionLabel}", inputPoints, tq.violet, showLine = true, showPoints = false))
            add(ChartSeries("Corrected", correctedPoints, tq.chartRed, showLine = true, showPoints = false))
            if (fitPoints.isNotEmpty()) {
                add(ChartSeries("Fitted", fitPoints, tq.chartBlue, showLine = true, showPoints = false))
            }
        }
    }

    Plate(modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.fillMaxWidth().height(340.dp)) {
            LineChart(
                series = series,
                title = "MLHFM",
                xAxisLabel = "Voltage",
                yAxisLabel = "kg/hr",
            )
        }
    }

    Plate(modifier = Modifier.fillMaxWidth()) {
        OriginalAndCalculated(
            name = "MLHFM",
            original = correction.inputMlhfm,
            calculated = effective,
            onEdited = onEdited,
            onMapPasted = onMapPasted,
            onReset = if (state.editedMlhfm != null) onResetEdited else null,
            tag = "mlhfm",
            modifier = Modifier.fillMaxWidth().height(360.dp),
            ringed = { r, c ->
                val orig = correction.inputMlhfm.zAxis.getOrNull(r)?.getOrNull(c)
                val next = effective.zAxis.getOrNull(r)?.getOrNull(c)
                orig != null && next != null && abs(next - orig) > 1e-4
            },
        )
    }
}

@Composable
private fun ClosedLoopCorrectionView(
    correction: ClosedLoopFuelingCorrection?,
    initialSubTab: Int = 0,
) {
    val tq = TqTheme.colors
    if (correction == null) {
        Plate(modifier = Modifier.fillMaxWidth()) {
            Text("No correction data available.", style = TqTheme.typography.bodyMedium, color = tq.text2)
        }
        return
    }
    var subTab by remember { mutableStateOf(initialSubTab.coerceIn(0, 1)) }
    val subTabs = listOf("AFR Correction %", "dMAFv/dt")

    Plate(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TqSegmented(
                options = subTabs.indices.toList(),
                selected = subTab,
                onSelect = { subTab = it },
                label = { subTabs[it] },
                optionTag = { "cl-correction-subtab-$it" },
            )
            Box(modifier = Modifier.fillMaxWidth().height(460.dp)) {
                when (subTab) {
                    0 -> AfrCorrectionChart(correction)
                    1 -> DerivativeChart(correction)
                }
            }
        }
    }
}

@Composable
private fun ClosedLoopLogsView(
    state: ClosedLoopUiState,
    toolLogs: ToolLogs?,
) {
    val tq = TqTheme.colors
    val chartSeries = remember(state.derivativePlot, tq) {
        val plot = state.derivativePlot
        if (plot.excludedPoints.isEmpty() && plot.includedPoints.isEmpty()) emptyList()
        else listOf(
            ChartSeries("Excluded Sample", plot.excludedPoints, tq.chartRed, showLine = false, showPoints = true),
            ChartSeries("Included Sample", plot.includedPoints, tq.chartGreen, showLine = false, showPoints = true),
        )
    }

    Plate(modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.fillMaxWidth().height(400.dp)) {
            ScatterPlot(
                series = chartSeries,
                title = "Derivative",
                xAxisLabel = "MAF Voltage",
                yAxisLabel = "dMAFv/dt",
            )
        }
    }

    Plate(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Loaded logs", style = TqTheme.typography.titleMedium, color = tq.text)
            val logs = toolLogs?.logs.orEmpty()
            if (logs.isEmpty()) {
                val emptyMessage = if (toolLogs != null && toolLogs.available.values.any { it.isNotEmpty() }) {
                    "No logs selected"
                } else {
                    "No logs yet"
                }
                Text(emptyMessage, style = TqTheme.typography.bodyMedium, color = tq.text2)
            } else {
                Row(modifier = Modifier.fillMaxWidth()) {
                    TqTableHeaderCell("Revision", modifier = Modifier.width(96.dp))
                    TqTableHeaderCell("File", modifier = Modifier.weight(1f))
                    TqTableHeaderCell("Duration", modifier = Modifier.width(96.dp), numeric = true)
                    TqTableHeaderCell("Rows", modifier = Modifier.width(96.dp), numeric = true)
                }
                TqTableRowDivider()
                logs.forEach { log ->
                    LogSummaryRow(log)
                    TqTableRowDivider()
                }
            }
        }
    }
}

@Composable
private fun LogSummaryRow(log: StoredLog) {
    val duration = log.facts.durationSeconds?.let { seconds ->
        val total = seconds.roundToLong().coerceAtLeast(0L)
        String.format(Locale.ROOT, "%d:%02d", total / 60, total % 60)
    } ?: "—"
    val rows = if (log.facts.rows > 0) String.format(Locale.ROOT, "%,d", log.facts.rows) else "—"
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TqTableCell(revLabel(log.revision), modifier = Modifier.width(96.dp))
        TqTableCell(log.name, modifier = Modifier.weight(1f))
        TqTableCell(duration, modifier = Modifier.width(96.dp), numeric = true)
        TqTableCell(rows, modifier = Modifier.width(96.dp), numeric = true)
    }
}

@Composable
private fun AfrCorrectionChart(correction: ClosedLoopFuelingCorrection) {
    val tq = TqTheme.colors
    val mean = remember { Mean() }

    val rawPoints = remember(correction) {
        correction.correctionsAfrMap.flatMap { (voltage, values) ->
            values.map { voltage to it }
        }
    }
    val meanLine = remember(correction) {
        correction.meanAfrMap.mapNotNull { (voltage, value) ->
            if (value.isNaN()) null else voltage to value
        }
    }
    val modeLine = remember(correction) {
        correction.modeAfrMap.mapNotNull { (voltage, modes) ->
            if (modes.isEmpty()) null
            else {
                val value = mean.evaluate(modes, 0, modes.size)
                if (value.isNaN()) null else voltage to value
            }
        }
    }
    val correctedLine = remember(correction) {
        correction.correctedAfrMap.map { (voltage, value) -> voltage to value }
    }

    val series = listOf(
        ChartSeries("AFR Corrections %", rawPoints, tq.violet, showLine = false, showPoints = true),
        ChartSeries("Final AFR Correction %", correctedLine, tq.chartRed, showLine = true, showPoints = false),
        ChartSeries("Mean AFR Correction %", meanLine, tq.chartGreen, showLine = true, showPoints = false),
        ChartSeries("Mode AFR Correction %", modeLine, tq.chart[6], showLine = true, showPoints = false),
    )

    ScatterPlot(
        series = series,
        title = "AFR Correction %",
        xAxisLabel = "Voltage",
        yAxisLabel = "Correction %",
    )
}

@Composable
private fun DerivativeChart(correction: ClosedLoopFuelingCorrection) {
    val tq = TqTheme.colors
    val points = remember(correction) {
        correction.filteredVoltageDt.flatMap { (voltage, values) ->
            values.map { voltage to it }
        }
    }
    val series = listOf(
        ChartSeries("dMAFv/dt", points, tq.violet, showLine = false, showPoints = true),
    )

    ScatterPlot(
        series = series,
        title = "Derivative",
        xAxisLabel = "Voltage",
        yAxisLabel = "dMAFv/dt",
    )
}

@Composable
private fun ClosedLoopFilterDialog(
    initialSettings: ClosedLoopFilterSettings,
    detectedMlofs: Double = 0.0,
    onDismiss: () -> Unit,
    onApply: (ClosedLoopFilterSettings) -> Unit,
) {
    var minTps by remember(initialSettings) { mutableStateOf(initialSettings.minThrottleAngle.toString()) }
    var minRpm by remember(initialSettings) { mutableStateOf(initialSettings.minRpm.toString()) }
    var maxDt by remember(initialSettings) { mutableStateOf(initialSettings.maxDerivative.toString()) }
    var mlofsText by remember(initialSettings) { mutableStateOf(initialSettings.mlofsKgH.toString()) }
    var robustEstimator by remember(initialSettings) { mutableStateOf(initialSettings.useRobustEstimator) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configure Closed Loop Filter") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ParameterField(
                    value = minTps,
                    onValueChange = { minTps = it },
                    label = "Minimum Throttle Angle",
                    tooltip = "Minimum throttle plate opening angle (%) to include a log sample. Filters out idle and light-load data — set to your WOT or part-throttle threshold.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-tps"),
                )
                ParameterField(
                    value = minRpm,
                    onValueChange = { minRpm = it },
                    label = "Minimum RPM",
                    tooltip = "Minimum engine speed (RPM) to include a sample. Excludes cranking, idle, and low-speed data that would skew the MLHFM correction.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-rpm"),
                )
                ParameterField(
                    value = maxDt,
                    onValueChange = { maxDt = it },
                    label = "Max dMAFv/dt",
                    tooltip = "Maximum rate of change of MAF sensor voltage per sample interval. Filters out transient spikes during rapid throttle movements that produce unreliable AFR readings.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-maxdt"),
                )
                ParameterField(
                    value = mlofsText,
                    onValueChange = { mlofsText = it },
                    label = "MLOFS Offset (kg/h)",
                    tooltip = "HFM5 zero-flow offset (typically 200 kg/h). Keep 0 when your XDF formula already subtracts 200 (0.1*X - 200); set 200 for raw 0.1*X XDFs so scaling only affects net forward airflow.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-mlofs"),
                )
                if (detectedMlofs > 0.0 && (mlofsText.parseDecimalOrNull() ?: 0.0) == 0.0) {
                    Text(
                        "Detected ~200 kg/h MLOFS floor in MLHFM — consider setting MLOFS Offset to 200.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = robustEstimator,
                        onCheckedChange = { robustEstimator = it },
                        modifier = Modifier.testTag("cl-filter-robust"),
                    )
                    Text(
                        "Use robust median + linear gap fill",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val tps = minTps.parseDecimalOrNull()?.takeIf { it in 0.0..100.0 } ?: return@TextButton
                    val rpm = minRpm.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                    val dt = maxDt.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                    val mlofs = mlofsText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                    onApply(
                        ClosedLoopFilterSettings(
                            minThrottleAngle = tps,
                            minRpm = rpm,
                            maxDerivative = dt,
                            mlofsKgH = mlofs,
                            useRobustEstimator = robustEstimator,
                        ),
                    )
                },
                modifier = Modifier.testTag("cl-filter-apply"),
            ) { Text("OK") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
