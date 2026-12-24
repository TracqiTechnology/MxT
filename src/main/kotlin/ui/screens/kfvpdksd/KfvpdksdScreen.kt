package ui.screens.kfvpdksd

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
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberKfvpdksdViewModel
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.SharedAxisConfirmationText
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme

@Composable
fun KfvpdksdScreen(viewModel: KfvpdksdViewModel? = null) {
    val vm = viewModel ?: rememberKfvpdksdViewModel()
    val state by vm.uiState.collectAsState()
    val tq = TqTheme.colors

    var showMapPicker by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(0) }

    val toolLogs = rememberToolLogs(LogTool.KFVPDKSD)
    val writeTarget = rememberWriteTarget()

    // Drive write-success toast auto-dismiss on Compose's frame clock for deterministic UI tests.
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    val writeStatus = when (val outcome = state.writeOutcome) {
        null -> BinWriteStatus.Idle
        is BinWriteOutcome.Success -> BinWriteStatus.Success
        is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
    }

    val chartSeries = remember(state.boostChartPoints, tq.violet) {
        if (state.boostChartPoints.isEmpty()) emptyList()
        else listOf(
            ChartSeries(
                name = "Boost (PSI)",
                points = state.boostChartPoints,
                color = tq.violet,
                showLine = true,
                showPoints = true,
                showGaps = true
            )
        )
    }

    // Map picker dialog
    if (showMapPicker) {
        MapPickerDialog(
            title = "Select ${state.mapLabel} Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfvpdksdPair?.first,
            onSelected = { vm.selectKfvpdksdMap(it) },
            onDismiss = { showMapPicker = false }
        )
    }

    // Write confirmation dialog. The rescaled ratio axis is shared with KFVPDKSE, which is rewritten with it.
    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = {
                SharedAxisConfirmationText(
                    baseText = pending.baseText,
                    impacts = pending.plan.impacts,
                    listedMapsResampled = pending.plan.listedMapsResampled,
                    listEntries = pending.plan.listEntries
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text(if (pending.plan.impacts.isEmpty()) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }

    // ── Main layout ───────────────────────────────────────────────────
    Column(modifier = Modifier.fillMaxSize()) {
        // ── Tab row ───────────────────────────────────────────────────
        val tabTitles = listOf("Boost Chart", "${state.mapLabel} Table")
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            tabTitles.forEachIndexed { index, title ->
                val enabled = when (index) {
                    1 -> state.outputMap != null
                    else -> true
                }
                Tab(
                    selected = selectedTab == index,
                    onClick = { if (enabled) selectedTab = index },
                    enabled = enabled,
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

        // ── Tab content + action bar (scrolls together on laptop screens when warnings expand) ──
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val contentHeight = maxOf(340.dp, maxHeight - 280.dp)
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                when (selectedTab) {
                    0 -> BoostChartTab(
                        maxPressure = state.maxPressure,
                        inputKfvpdksd = state.inputKfvpdksd,
                        chartSeries = chartSeries,
                        modifier = Modifier.fillMaxWidth().height(contentHeight)
                    )
                    1 -> KfvpdksdTableTab(
                        mapLabel = state.mapLabel,
                        inputKfvpdksd = state.inputKfvpdksd,
                        outputMap = state.outputMap,
                        hasResult = state.hasResult,
                        modifier = Modifier.fillMaxWidth().height(maxOf(380.dp, contentHeight))
                    )
                }

                // Reads the open car's chosen logs whenever the choice changes and the map they are matched to is known.
                LaunchedEffect(vm, toolLogs?.signature, state.kfvpdksdConfigured) {
                    val logs = toolLogs ?: return@LaunchedEffect
                    if (!state.kfvpdksdConfigured || logs.logs.isEmpty()) {
                        vm.clearLogs()
                    } else {
                        vm.loadLogFiles(logs.files, logs.label)
                    }
                }

                // ── Action bar ────────────────────────────────────────────────
                KfvpdksdActionBar(
                    mapLabel = state.mapLabel,
                    kfvpdksdConfigured = state.kfvpdksdConfigured,
                    kfvpdksdMapName = state.kfvpdksdMapName,
                    binLoaded = state.binLoaded,
                    binFileName = state.binFileName,
                    toolLogs = toolLogs,
                    isLoading = state.isLoading,
                    loadProgress = state.loadProgress,
                    logFilePath = state.logFilePath,
                    problem = state.problem,
                    note = state.note,
                    fillNote = state.fillNote,
                    wgdcWarning = state.wgdcWarning,
                    hasWgdcChannel = state.hasWgdcChannel,
                    filterBaseSpringWgdc = state.filterBaseSpringWgdc,
                    onFilterBaseSpringWgdc = { vm.setFilterBaseSpringWgdc(it) },
                    smoothRamp = state.smoothRamp,
                    onSmoothRamp = { vm.setSmoothRamp(it) },
                    canWrite = state.canWrite,
                    writeTarget = writeTarget,
                    writeStatus = writeStatus,
                    onSelectMap = { showMapPicker = true },
                    onWrite = { vm.requestWrite(writeTarget) }
                )
            }
        }
    }
}

// ── Tab: Boost Chart ──────────────────────────────────────────────────

@Composable
private fun BoostChartTab(
    maxPressure: Array<Double>?,
    inputKfvpdksd: Map3d?,
    chartSeries: List<ChartSeries>,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Chart
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            LineChart(
                series = chartSeries,
                title = "Maximum Boost vs RPM",
                xAxisLabel = "RPM",
                yAxisLabel = "Boost (PSI)"
            )
        }

        // Boost data table (1-row)
        if (maxPressure != null && inputKfvpdksd != null) {
            Text(
                "Maximum Boost by RPM (PSI)",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 4.dp)
            )
            val boostData = remember(maxPressure, inputKfvpdksd) {
                val psi = maxPressure.map { it * 0.0145038 }.toTypedArray()
                Map3d(
                    inputKfvpdksd.yAxis,
                    arrayOf(0.0),
                    arrayOf(psi)
                )
            }
            Box(modifier = Modifier.fillMaxWidth().height(80.dp)) {
                MapTable(map = boostData, editable = false)
            }
        }
    }
}

// ── Tab: KFVPDKSD Table ───────────────────────────────────────────────

@Composable
private fun KfvpdksdTableTab(
    mapLabel: String = "KFVPDKSD",
    inputKfvpdksd: Map3d?,
    outputMap: Map3d?,
    hasResult: Boolean,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Current KFVPDKSD / KFVPDKLD
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Current $mapLabel",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                if (inputKfvpdksd != null) {
                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        MapTable(map = inputKfvpdksd, editable = false, testTagPrefix = "kfvpdksd-current")
                    }
                } else {
                    Text(
                        "$mapLabel not configured",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Suggested KFVPDKSD / KFVPDKLD
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Suggested $mapLabel",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                if (hasResult && outputMap != null) {
                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        MapTable(map = outputMap, editable = false, testTagPrefix = "kfvpdksd-suggested")
                    }
                } else {
                    Text(
                        "Load log data to generate suggestions",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** The height of the loading line and its progress bar. */
private val LOADING_ROOM = 24.dp

// ── Action Bar ────────────────────────────────────────────────────────

@Composable
private fun KfvpdksdActionBar(
    mapLabel: String = "KFVPDKSD",
    kfvpdksdConfigured: Boolean,
    kfvpdksdMapName: String?,
    binLoaded: Boolean,
    binFileName: String?,
    toolLogs: ToolLogs?,
    isLoading: Boolean,
    loadProgress: Float,
    logFilePath: String,
    problem: String?,
    note: String?,
    fillNote: String?,
    wgdcWarning: String? = null,
    hasWgdcChannel: Boolean = false,
    filterBaseSpringWgdc: Boolean = false,
    onFilterBaseSpringWgdc: (Boolean) -> Unit = {},
    smoothRamp: Boolean = false,
    onSmoothRamp: (Boolean) -> Unit = {},
    canWrite: Boolean,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    onSelectMap: () -> Unit,
    onWrite: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Prerequisites
            PrerequisiteRow(
                label = "$mapLabel map",
                detail = if (kfvpdksdConfigured) kfvpdksdMapName!! else "Not configured",
                met = kfvpdksdConfigured
            )

            PrerequisiteRow(
                label = "BIN file",
                detail = if (binLoaded) binFileName!! else "Not loaded",
                met = binLoaded
            )

            Spacer(modifier = Modifier.height(12.dp))

            if (toolLogs != null) {
                ToolLogsBar(toolLogs)
                Spacer(modifier = Modifier.height(12.dp))
            }

            // Actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(onClick = onSelectMap) {
                    Text("Select Map")
                }

                Spacer(Modifier.width(12.dp))

                Button(
                    onClick = onWrite,
                    enabled = canWrite && writeTarget.isWritable
                ) {
                    Text(writeTarget.writeLabel(mapLabel))
                }

                Spacer(Modifier.width(12.dp))

                WriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("kfvpdksd-write-status")
                )
            }
            WriteTargetNote(writeTarget)

            // Loading progress. The bar sits at the bottom of the screen, so its room is kept while nothing
            // loads: a bar that grows and shrinks moves "Change logs" and "Import" under the pointer.
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(min = LOADING_ROOM),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (isLoading) {
                    Text(
                        text = "Loading logs...",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                    LinearProgressIndicator(
                        progress = { loadProgress },
                        modifier = Modifier.width(300.dp)
                    )
                }
            }

            // Log path
            if (logFilePath != "No Directory Selected") {
                Text(
                    text = logFilePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (problem != null) {
                Text(
                    text = problem,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (fillNote != null) {
                Text(
                    text = fillNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (wgdcWarning != null) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("kfvpdksd-wgdc-warning")
                ) {
                    Text(
                        text = wgdcWarning,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (hasWgdcChannel) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = filterBaseSpringWgdc,
                            onCheckedChange = onFilterBaseSpringWgdc,
                            modifier = Modifier.testTag("kfvpdksd-filter-wgdc")
                        )
                        Text("Base-spring only (WGDC ≤ 5%)", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = smoothRamp,
                        onCheckedChange = onSmoothRamp,
                        modifier = Modifier.testTag("kfvpdksd-smooth-ramp")
                    )
                    Text("Smooth 2-cell transition ramp (PSPVDKUG → 1.0)", style = MaterialTheme.typography.bodySmall)
                }
            }

            if (!kfvpdksdConfigured) {
                Text(
                    text = "Configure the KFVPDKSD map definition in Setup to begin.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

// ── Shared Composables ────────────────────────────────────────────────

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
