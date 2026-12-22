package ui.screens.closedloop

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import di.rememberClosedLoopViewModel
import domain.math.CurveFitter
import domain.model.closedloopfueling.ClosedLoopFuelingCorrection
import domain.port.BinWriteOutcome
import domain.port.ClosedLoopFilterSettings
import kotlinx.coroutines.delay
import org.apache.commons.math3.stat.descriptive.moment.Mean
import ui.components.*
import ui.screens.fueling.Med9MlhfmUnavailable
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.ChartBlue
import ui.theme.ChartGreen
import ui.theme.ChartMagenta
import ui.theme.ChartRed
import ui.theme.Primary
import ui.theme.TqTheme
import ui.theme.chartBlue
import ui.theme.chartGreen
import ui.theme.chartRed
import java.awt.Desktop
import java.net.URI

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
    viewModel: ClosedLoopViewModel? = null
) {
    val vm = viewModel ?: rememberClosedLoopViewModel()
    val state by vm.uiState.collectAsState()
    LaunchedEffect(initialTab) {
        if (initialTab != 0) vm.setInitialTab(initialTab)
    }
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    val tabTitles = listOf("ME7 Logs", "MLHFM", "Correction")

    // The open car's logs: forwarded to the ViewModel whenever the revision log signature or map availability changes.
    val toolLogs = rememberToolLogs(LogTool.CLOSED_LOOP)
    LaunchedEffect(toolLogs?.signature, state.hasMap, state.hasMlhfmCapability) {
        val logs = toolLogs ?: return@LaunchedEffect
        vm.onToolLogsChanged(
            signature = logs.signature,
            files = logs.files,
            label = logs.label,
            hasLogs = logs.logs.isNotEmpty()
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxWidth()) {
            PrimaryTabRow(selectedTabIndex = state.selectedTab) {
                tabTitles.forEachIndexed { index, title ->
                    val enabled = state.isTabEnabled(index)
                    Tab(
                        selected = state.selectedTab == index,
                        onClick = { vm.selectTab(index) },
                        enabled = enabled,
                        modifier = Modifier.testTag("cl-tab-$index"),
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

            IconButton(
                onClick = {
                    try {
                        Desktop.getDesktop().browse(URI("https://github.com/TracqiTechnology/MxT#closed-loop-mlhfm"))
                    } catch (_: Exception) { }
                },
                modifier = Modifier.align(Alignment.CenterEnd)
            ) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = "Help",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (!state.hasMlhfmCapability) {
            Med9MlhfmUnavailable("cl-platform-unavailable")
        } else if (!state.hasMap) {
            Text(
                state.mapError ?: "Load a BIN and select its MLHFM map in Setup → Map Definitions.",
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium
            )
        }

        when (state.selectedTab) {
            0 -> ClosedLoopLogsTab(
                state = state,
                toolLogs = toolLogs,
                onApplyFilter = { vm.updateFilterSettings(it) }
            )
            1 -> ClosedLoopMlhfmTab(
                state = state,
                onWriteMlhfm = { vm.writeMlhfmToDraft() }
            )
            2 -> ClosedLoopCorrectionTab(
                state = state,
                initialSubTab = initialCorrectionSubTab,
                autoFitDegree = autoFitDegree,
                onAutoFit = { vm.applyAutoFit(it) },
                onFitPolynomial = { degreeText, monotone -> vm.fitPolynomial(degreeText, monotone) },
                onClearFitError = { vm.clearFitError() },
                onWriteMlhfm = { vm.writeMlhfmToDraft() }
            )
        }
    }
}

// -- ME7 Logs Tab --

@Composable
private fun ClosedLoopLogsTab(
    state: ClosedLoopUiState,
    toolLogs: ToolLogs?,
    onApplyFilter: (ClosedLoopFilterSettings) -> Unit
) {
    val tq = TqTheme.colors
    var showFilterDialog by remember { mutableStateOf(false) }

    val chartSeries = remember(state.derivativePlot, tq) {
        val plot = state.derivativePlot
        if (plot.excludedPoints.isEmpty() && plot.includedPoints.isEmpty()) emptyList()
        else listOf(
            ChartSeries("Excluded Sample", plot.excludedPoints, tq.chartRed, showLine = false, showPoints = true),
            ChartSeries("Included Sample", plot.includedPoints, tq.chartGreen, showLine = false, showPoints = true)
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            ScatterPlot(
                series = chartSeries,
                title = "Derivative",
                xAxisLabel = "MAF Voltage",
                yAxisLabel = "dMAFv/dt"
            )
        }

        // Action bar with prerequisite
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                if (state.hasMlhfmCapability) {
                    PrerequisiteRow(
                        label = "MLHFM map",
                        detail = state.mlhfmMapName ?: "Not configured",
                        met = state.hasMap
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(onClick = { showFilterDialog = true }, modifier = Modifier.testTag("cl-configure-filter")) {
                        Text("Configure Filter")
                    }

                    Spacer(Modifier.width(24.dp))

                    // MED9 has no MLHFM to correct: a car there offers no logs to read here.
                    if (state.hasMlhfmCapability) toolLogs?.let { ToolLogsBar(it) }

                    state.loadProgress?.let { progress ->
                        Spacer(Modifier.width(24.dp))
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            if (progress.total > 0) {
                                Text(
                                    text = "Loading log ${progress.loaded} of ${progress.total}...",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(bottom = 4.dp)
                                )
                                LinearProgressIndicator(
                                    progress = { progress.loaded.toFloat() / progress.total.toFloat() },
                                    modifier = Modifier.width(200.dp)
                                )
                            } else {
                                Text(
                                    text = "Preparing...",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(bottom = 4.dp)
                                )
                                LinearProgressIndicator(modifier = Modifier.width(200.dp))
                            }
                        }
                    }
                }

                state.logProblem?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp).testTag("cl-log-problem")
                    )
                }

                if (state.hasMlhfmCapability && !state.hasMap) {
                    Text(
                        text = "Configure the MLHFM map definition in Setup to load logs.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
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
                onApplyFilter(updated)
                showFilterDialog = false
            }
        )
    }
}

@Composable
private fun ClosedLoopFilterDialog(
    initialSettings: ClosedLoopFilterSettings,
    detectedMlofs: Double = 0.0,
    onDismiss: () -> Unit,
    onApply: (ClosedLoopFilterSettings) -> Unit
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
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-tps")
                )
                ParameterField(
                    value = minRpm,
                    onValueChange = { minRpm = it },
                    label = "Minimum RPM",
                    tooltip = "Minimum engine speed (RPM) to include a sample. Excludes cranking, idle, and low-speed data that would skew the MLHFM correction.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-rpm")
                )
                ParameterField(
                    value = maxDt,
                    onValueChange = { maxDt = it },
                    label = "Max dMAFv/dt",
                    tooltip = "Maximum rate of change of MAF sensor voltage per sample interval. Filters out transient spikes during rapid throttle movements that produce unreliable AFR readings.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-maxdt")
                )
                ParameterField(
                    value = mlofsText,
                    onValueChange = { mlofsText = it },
                    label = "MLOFS Offset (kg/h)",
                    tooltip = "HFM5 zero-flow offset (typically 200 kg/h). Keep 0 when your XDF formula already subtracts 200 (0.1*X - 200); set 200 for raw 0.1*X XDFs so scaling only affects net forward airflow.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-mlofs")
                )
                if (detectedMlofs > 0.0 && (mlofsText.parseDecimalOrNull() ?: 0.0) == 0.0) {
                    Text(
                        "Detected ~200 kg/h MLOFS floor in MLHFM — consider setting MLOFS Offset to 200.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = robustEstimator,
                        onCheckedChange = { robustEstimator = it },
                        modifier = Modifier.testTag("cl-filter-robust")
                    )
                    Text(
                        "Use robust median + linear gap fill",
                        style = MaterialTheme.typography.bodySmall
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
                            useRobustEstimator = robustEstimator
                        )
                    )
                },
                modifier = Modifier.testTag("cl-filter-apply")
            ) { Text("OK") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

// -- Correction Tab --

@Composable
private fun ClosedLoopCorrectionTab(
    state: ClosedLoopUiState,
    initialSubTab: Int = 0,
    autoFitDegree: Int? = null,
    onAutoFit: (Int) -> Unit,
    onFitPolynomial: (String, Boolean) -> Unit,
    onClearFitError: () -> Unit,
    onWriteMlhfm: () -> Unit
) {
    // Above the early return: re-reading a written BIN drops the correction for a moment, so
    // write status, active sub-tab, and polynomial degree must survive the transient null.
    val writeStatus = state.writeOutcome.toWriteStatus()
    var polynomialDegree by remember { mutableStateOf(autoFitDegree ?: 6) }
    var degreeText by remember { mutableStateOf(polynomialDegree.toString()) }
    var correctionSubTab by remember { mutableStateOf(initialSubTab) }

    val correction = state.correction
    if (correction == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No correction data available.")
        }
        return
    }

    // Auto-fit for screenshot harness
    var autoFitDone by remember(autoFitDegree) { mutableStateOf(false) }
    LaunchedEffect(autoFitDegree, correction) {
        if (autoFitDegree != null && !autoFitDone && correction.correctedMlhfm.yAxis.isNotEmpty()) {
            autoFitDone = true
            onAutoFit(autoFitDegree)
        }
    }
    val correctionSubTabs = listOf("AFR Correction %", "dMAFv/dt", "MLHFM")

    var showWriteConfirmation by remember { mutableStateOf(false) }
    val writeTarget = rememberWriteTarget()

    Column(modifier = Modifier.fillMaxSize()) {
        // Sub-tab row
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
                0 -> AfrCorrectionChart(correction)
                1 -> DerivativeChart(correction)
                2 -> CorrectionMlhfmChart(correction)
            }
        }

        // Polynomial fit + write controls
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                if (correctionSubTab == 2) {
                    Text(
                        text = "Polynomial Fit",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )

                    var enforceMonotone by remember { mutableStateOf(false) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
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
                            modifier = Modifier.size(40.dp).testTag("cl-poly-degree-dec")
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
                            modifier = Modifier.width(68.dp).testTag("cl-poly-degree")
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
                            modifier = Modifier.size(40.dp).testTag("cl-poly-degree-inc")
                        ) {
                            Text("+", style = MaterialTheme.typography.titleMedium)
                        }
                        Spacer(Modifier.width(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = enforceMonotone,
                                onCheckedChange = { enforceMonotone = it },
                                modifier = Modifier.testTag("cl-fit-monotone")
                            )
                            Text("Monotone", style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = { onFitPolynomial(degreeText, enforceMonotone) },
                            modifier = Modifier.testTag("cl-fit-mlhfm")
                        ) {
                            Text("Fit MLHFM")
                        }
                    }
                    state.fitError?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 6.dp).testTag("cl-fit-error")
                        )
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                }

                Text(
                    text = "Write to Binary",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                PrerequisiteRow(
                    label = "BIN file",
                    detail = state.binFileName ?: "Not loaded",
                    met = state.binLoaded
                )

                PrerequisiteRow(
                    label = "MLHFM map",
                    detail = state.mlhfmMapName ?: "Not configured",
                    met = state.hasMap
                )

                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { showWriteConfirmation = true },
                        enabled = state.canWrite && writeTarget.isWritable,
                        modifier = Modifier.testTag("cl-correction-write")
                    ) {
                        Text(writeTarget.writeLabel("MLHFM"))
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    WriteStatusLine(
                        status = writeStatus,
                        modifier = Modifier.testTag("mlhfm-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (!state.canWrite) {
                    val message = when {
                        !state.binLoaded && !state.hasMap -> "Load a BIN file and configure the MLHFM map in Setup."
                        !state.binLoaded -> "Load a BIN file to write."
                        else -> "Configure the MLHFM map definition in Setup."
                    }
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }
    }

    if (showWriteConfirmation) {
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion("MLHFM")) },
            text = { Text("Are you sure you want to write the corrected MLHFM to the binary?") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("cl-write-confirm-yes"),
                    onClick = {
                        showWriteConfirmation = false
                        onWriteMlhfm()
                    }
                ) {
                    Text("Yes")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) {
                    Text("No")
                }
            }
        )
    }
}

@Composable
private fun AfrCorrectionChart(correction: ClosedLoopFuelingCorrection) {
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

@Composable
private fun DerivativeChart(correction: ClosedLoopFuelingCorrection) {
    val points = remember(correction) {
        correction.filteredVoltageDt.flatMap { (voltage, values) ->
            values.map { voltage to it }
        }
    }
    val series = listOf(
        ChartSeries("dMAFv/dt", points, Primary, showLine = false, showPoints = true)
    )

    ScatterPlot(
        series = series,
        title = "Derivative",
        xAxisLabel = "Voltage",
        yAxisLabel = "dMAFv/dt"
    )
}

@Composable
private fun CorrectionMlhfmChart(correction: ClosedLoopFuelingCorrection) {
    val inputPoints = remember(correction) {
        correction.inputMlhfm.yAxis.indices.map { i ->
            correction.inputMlhfm.yAxis[i] to correction.inputMlhfm.zAxis[i][0]
        }
    }
    val correctedPoints = remember(correction) {
        val mlhfm = correction.fitMlhfm
        if (mlhfm.yAxis.isNotEmpty()) {
            mlhfm.yAxis.indices.map { i ->
                mlhfm.yAxis[i] to mlhfm.zAxis[i][0]
            }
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

        // MapTable for corrected values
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

// -- MLHFM Tab --

@Composable
private fun ClosedLoopMlhfmTab(
    state: ClosedLoopUiState,
    onWriteMlhfm: () -> Unit
) {
    val tq = TqTheme.colors
    // Above the early return: re-reading a written BIN drops the correction for a moment, and the
    // result of that write has to survive it.
    val writeStatus = state.writeOutcome.toWriteStatus()

    val correction = state.correction
    if (correction == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No correction data available.")
        }
        return
    }

    var showWriteConfirmation by remember { mutableStateOf(false) }
    val writeTarget = rememberWriteTarget()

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

    val allSeries = remember(correction) {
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

        // Write to Binary section
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Write to Binary",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                PrerequisiteRow(
                    label = "BIN file",
                    detail = state.binFileName ?: "Not loaded",
                    met = state.binLoaded
                )

                PrerequisiteRow(
                    label = "MLHFM map",
                    detail = state.mlhfmMapName ?: "Not configured",
                    met = state.hasMap
                )

                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { showWriteConfirmation = true },
                        enabled = state.canWrite && writeTarget.isWritable,
                        modifier = Modifier.testTag("cl-mlhfm-write")
                    ) {
                        Text(writeTarget.writeLabel("MLHFM"))
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    WriteStatusLine(
                        status = writeStatus,
                        modifier = Modifier.testTag("mlhfm-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (!state.canWrite) {
                    val message = when {
                        !state.binLoaded && !state.hasMap -> "Load a BIN file and configure the MLHFM map in Setup."
                        !state.binLoaded -> "Load a BIN file to write."
                        else -> "Configure the MLHFM map definition in Setup."
                    }
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }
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
                        onWriteMlhfm()
                    }
                ) {
                    Text("Yes")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) {
                    Text("No")
                }
            }
        )
    }
}

// -- Shared Private Composables --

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
            modifier = Modifier.width(80.dp)
        )

        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
