package ui.screens.plsol

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberPlsolViewModel
import ui.components.ChartSeries
import ui.components.ColumnParameterField
import ui.components.LineChart
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.ChartGreen
import ui.theme.ChartRed
import ui.theme.Primary

@Composable
fun PlsolScreen(
    initialTab: Int = 0,
    viewModel: PlsolViewModel? = null
) {
    val vm = viewModel ?: rememberPlsolViewModel()
    val state by vm.uiState.collectAsState()

    var selectedTab by remember { mutableStateOf(initialTab) }
    val tabTitles = listOf("Load", "Airflow", "Power")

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

    Column(modifier = Modifier.fillMaxSize()) {
        // Log loading row
        Surface(
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                toolLogs?.let { ToolLogsBar(it) }
                if (state.hack5120) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.extraSmall,
                        modifier = Modifier.testTag("plsol-5120-badge")
                    ) {
                        Text(
                            text = "5120 Mode (2× pressure scaling)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (state.showProgress) {
                    LinearProgressIndicator(
                        progress = {
                            if (state.progressMax > 0) state.progressValue.toFloat() / state.progressMax.toFloat() else 0f
                        },
                        modifier = Modifier.width(200.dp).height(6.dp)
                    )
                }
                state.parseDiagnostics?.let { diag ->
                    if (diag.missingHeaders.isNotEmpty()) {
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "⚠ ${diag.missingHeaders.size} missing header(s)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        state.logProblem?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp).testTag("plsol-log-problem")
            )
        }

        // Missing header diagnostics detail
        state.parseDiagnostics?.let { diag ->
            if (diag.missingHeaders.isNotEmpty()) {
                Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Text("Log Header Diagnostics", style = MaterialTheme.typography.labelMedium)
                        Text(
                            "Matched: ${diag.matchedCount} | Missing: ${diag.missingHeaders.size} | Rows: ${diag.totalRows}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Missing: ${diag.missingHeaders.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // Charts area with tabs
        Column(modifier = Modifier.weight(1f)) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PrimaryScrollableTabRow(
                        selectedTabIndex = selectedTab,
                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                        modifier = Modifier.weight(1f)
                    ) {
                        tabTitles.forEachIndexed { index, title ->
                            Tab(
                                selected = selectedTab == index,
                                onClick = { selectedTab = index },
                                text = { Text(title) }
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp)
                    ) {
                        Text(
                            text = if (state.showMbar) "mbar" else "PSI",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Switch(
                            checked = state.showMbar,
                            onCheckedChange = { vm.setShowMbar(it) }
                        )
                    }
                }
            }

            Box(modifier = Modifier.fillMaxSize().padding(8.dp)) {
                when (selectedTab) {
                    0 -> {
                        val absPoints = if (state.showMbar) state.chartData.absolutePointsMbar else state.chartData.absolutePoints
                        val relPoints = if (state.showMbar) state.chartData.relativePointsMbar else state.chartData.relativePoints
                        val unitLabel = if (state.showMbar) "mbar" else "PSI"
                        val series = mutableListOf(
                            ChartSeries(
                                name = "Requested Absolute",
                                points = absPoints,
                                color = Primary
                            ),
                            ChartSeries(
                                name = "Requested Relative (Boost)",
                                points = relPoints,
                                color = ChartRed
                            )
                        )
                        val activeLogPoints = if (state.showMbar) state.loggedPointsMbar else state.loggedPoints
                        if (activeLogPoints.isNotEmpty()) {
                            series.add(
                                ChartSeries(
                                    name = "Logged (WOT)",
                                    points = activeLogPoints,
                                    color = ChartGreen,
                                    showLine = false,
                                    showPoints = true
                                )
                            )
                        }
                        Column(modifier = Modifier.fillMaxSize()) {
                            val noteText = state.pbrintsNoteText
                            if (noteText != null) {
                                Text(
                                    text = noteText,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error.takeIf { state.pbrintsSource == PbrintsSource.MISSING }
                                        ?: MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(bottom = 4.dp).testTag("plsol-pbrints-chart-note")
                                )
                            }
                            LineChart(
                                series = series,
                                title = "PLSOL",
                                xAxisLabel = "Requested Load",
                                yAxisLabel = unitLabel,
                                modifier = Modifier.fillMaxWidth().weight(1f)
                            )
                        }
                    }
                    1 -> {
                        LineChart(
                            series = listOf(
                                ChartSeries(
                                    name = "Airflow",
                                    points = state.chartData.airflowPoints,
                                    color = Primary
                                )
                            ),
                            title = "Airflow",
                            xAxisLabel = "Requested Load",
                            yAxisLabel = "g/sec"
                        )
                    }
                    2 -> {
                        LineChart(
                            series = listOf(
                                ChartSeries(
                                    name = "Horsepower",
                                    points = state.chartData.horsepowerPoints,
                                    color = Primary
                                )
                            ),
                            title = "Horsepower",
                            xAxisLabel = "Requested Load",
                            yAxisLabel = "bhp"
                        )
                    }
                }
            }
        }

        // Constants panel at bottom
        Surface(
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ColumnParameterField(
                        label = "Barometric Pressure",
                        value = state.barometricPressure,
                        unit = "mbar",
                        tooltip = "Ambient atmospheric pressure. Standard sea level = 1013 mbar. Used as the base reference for all boost/load calculations.",
                        onValueChange = { vm.updateBarometricPressure(it) },
                        modifier = Modifier.weight(1f)
                    )
                    ColumnParameterField(
                        label = "Intake Air Temperature",
                        value = state.intakeAirTemp,
                        unit = "C",
                        tooltip = state.plsolCopy.iatTooltip,
                        onValueChange = { vm.updateIntakeAirTemp(it) },
                        modifier = Modifier.weight(1f)
                    )
                    ColumnParameterField(
                        label = state.plsolCopy.kfurlLabel,
                        value = state.kfurl,
                        unit = "%/hPa",
                        tooltip = state.plsolCopy.kfurlTooltip,
                        onValueChange = { vm.updateKfurl(it) },
                        modifier = Modifier.weight(1f)
                    )
                    if (state.usesAdaptiveVe) {
                        ColumnParameterField(
                            label = "pbrints_w",
                            value = state.pbrints,
                            unit = "hPa",
                            tooltip = "MED17 target residual-gas partial pressure (BGLWM pbrints_w). The MED17 setpoint is psrs_w = rlsol / fupsrls_w + pbrints_w (BGRLSOL, Bild PSRS), so this offsets the whole curve. Filled from the WOT mean of the logged pbrints_w.",
                            onValueChange = { vm.updatePbrints(it) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    ColumnParameterField(
                        label = "Displacement",
                        value = state.displacement,
                        unit = "L",
                        tooltip = "Engine total swept displacement in litres. Used to compute theoretical airflow and horsepower estimates.",
                        onValueChange = { vm.updateDisplacement(it) },
                        modifier = Modifier.weight(1f)
                    )
                    ColumnParameterField(
                        label = "RPM",
                        value = state.maxRpm,
                        unit = "",
                        tooltip = "Maximum RPM used as the upper limit for the airflow and horsepower chart simulations.",
                        onValueChange = { vm.updateMaxRpm(it) },
                        modifier = Modifier.weight(1f)
                    )
                }
                val noteText = state.pbrintsNoteText
                if (noteText != null) {
                    Text(
                        text = noteText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("plsol-pbrints-note")
                    )
                }
            }
        }
    }
}
