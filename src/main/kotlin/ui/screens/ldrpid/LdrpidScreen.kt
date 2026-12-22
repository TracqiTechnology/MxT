package ui.screens.ldrpid

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import di.rememberLdrpidViewModel
import domain.math.map.Map3d
import domain.model.ldrpid.LdrpidCalculator
import domain.model.optimizer.PidGainOptimizer
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.BoundedWriteStatusLine
import ui.components.MapAxis
import ui.components.MapTable
import ui.components.PidGainOptimizationCard
import ui.components.SettingsAndComparison
import ui.components.SharedAxisConfirmationText
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.components.tq.UppercaseLabel
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqColors
import ui.theme.TqTheme
import java.util.Locale

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * LDRPID feed-forward boost-control linearization (KFLDRL / KFLDIMX) & PID diagnostics screen.
 *
 * Pure declarative Compose view backed by [LdrpidViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests). Contains zero direct imports of `BinParser`,
 * `BinWriter`, `data.preferences.*`, `EcuModules`, or `CurrentProject`.
 */
@Composable
fun LdrpidScreen(viewModel: LdrpidViewModel? = null) {
    val vm = viewModel ?: rememberLdrpidViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.LDRPID)

    LaunchedEffect(toolLogs?.signature) {
        val logs = toolLogs
        vm.onToolLogsChanged(
            signature = logs?.signature,
            files = logs?.files.orEmpty(),
            label = logs?.label,
            hasLogs = logs != null && logs.logs.isNotEmpty()
        )
    }

    LaunchedEffect(state.writeKfldrlOutcome) {
        if (state.writeKfldrlOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearKfldrlSuccessOutcome()
        }
    }
    LaunchedEffect(state.writeKfldimxOutcome) {
        if (state.writeKfldimxOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearKfldimxSuccessOutcome()
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = {
                when (pending) {
                    is LdrpidPendingWrite.Kfldrl -> Text(pending.message)
                    is LdrpidPendingWrite.Kfldimx -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SharedAxisConfirmationText(
                            baseText = pending.message,
                            impacts = pending.plan.impacts,
                            listedMapsResampled = pending.plan.listedMapsResampled,
                            listEntries = pending.plan.listEntries
                        )
                        pending.axisWarnings.forEach { warning ->
                            Text(
                                warning,
                                modifier = Modifier.testTag("ldrpid-kfldimx-write-axis-warning"),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            },
            confirmButton = {
                val movesOtherMaps = (pending as? LdrpidPendingWrite.Kfldimx)?.plan?.impacts.orEmpty().isNotEmpty()
                TextButton(onClick = { vm.confirmWrite() }) { Text(if (movesOtherMaps) "Write anyway" else "Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }

    val effectiveWriteTarget = state.writeBlockReason?.let { WriteTarget.Refused(it) } ?: writeTarget

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        state.writeBlockReason?.let { reason ->
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth().testTag("ldrpid-platform-unsupported")
            ) {
                Text(
                    reason,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }

        SettingsAndComparison(
            modifier = Modifier.weight(1f),
            minComparisonHeight = 500.dp,
            settings = {
                LdrpidConfigCard(
                    kfldrlName = state.kfldrlPair?.first?.tableName,
                    kfldimxName = state.kfldimxPair?.first?.tableName,
                    logDirName = state.logDirName,
                    showProgress = state.showProgress,
                    progressValue = state.progressValue,
                    progressMax = state.progressMax,
                    logLine = { toolLogs?.let { ToolLogsBar(it, facts = state.ldrpidFacts) } },
                    allowExpandKfldimxAxis = state.allowExpandKfldimxAxis,
                    onAllowExpandKfldimxAxis = { vm.setAllowExpandKfldimxAxis(it) },
                    filterSpoolTransients = state.filterSpoolTransients,
                    onFilterSpoolTransients = { vm.setFilterSpoolTransients(it) },
                    wastegateSpringPsiText = state.wastegateSpringPsiText,
                    onWastegateSpringPsiChanged = { vm.updateWastegateSpringPsi(it) }
                )

                AnimatedVisibility(visible = state.consistencyWarning != null) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = "Warning",
                                tint = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                state.consistencyWarning ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            },
            comparison = {
                LdrpidComparisonArea(
                    modifier = Modifier.fillMaxSize(),
                    selectedTab = state.selectedTab,
                    onTabSelected = { vm.selectTab(it) },
                    nonLinearMap = state.nonLinearMap,
                    linearMap = state.linearMap,
                    kfldrlMap = state.kfldrlMap,
                    kfldimxMap = state.kfldimxMap,
                    kfldimxXAxis = state.kfldimxXAxis,
                    kfldimxAxisNotices = state.kfldimxAxisNotices,
                    kfldimxAxisOptions = state.kfldimxAxisOptions,
                    kfldimxAxisChoice = state.kfldimxAxisChoice,
                    onKfldimxAxisChoice = { vm.chooseKfldimxAxis(it) },
                    onNonLinearChanged = { vm.recomputeFromNonLinear(it) },
                    nonLinearSampleCounts = state.nonLinearSampleCounts,
                    kfldrlSampleCounts = state.kfldrlSampleCounts,
                    kfldimxSampleCounts = state.kfldimxSampleCounts,
                    logDiagnostics = state.logDiagnostics,
                    setpointLine = state.setpointLine,
                    pidOptimization = state.pidOptimization,
                    kfldrq0Pair = state.kfldrq0Pair,
                    kfldrq1Pair = state.kfldrq1Pair,
                    kfldrq2Pair = state.kfldrq2Pair,
                    writeTarget = effectiveWriteTarget,
                    onWritePidGains = vm::writePidGainsBatch,
                    onExportToOptimizer = { vm.exportToOptimizer() }
                )
            }
        )

        LdrpidWriteSection(
            binLoaded = state.binLoaded,
            binFileName = state.binFileName,
            kfldrlConfigured = state.kfldrlConfigured,
            kfldrlName = state.kfldrlPair?.first?.tableName,
            kfldimxConfigured = state.kfldimxConfigured,
            kfldimxName = state.kfldimxPair?.first?.tableName,
            canWriteKfldrl = state.canWriteKfldrlBase && writeTarget.isWritable,
            canWriteKfldimx = state.canWriteKfldimxBase && writeTarget.isWritable,
            writeTarget = writeTarget,
            writeKfldrlStatus = state.writeKfldrlOutcome.toWriteStatus(),
            writeKfldimxStatus = state.writeKfldimxOutcome.toWriteStatus(),
            onWriteKfldrl = { vm.requestWriteKfldrl(writeTarget) },
            onWriteKfldimx = { vm.requestWriteKfldimx(writeTarget) },
            keptRows = state.keptRows
        )
    }
}

// ── Configuration Card ────────────────────────────────────────────────

@Composable
private fun LdrpidConfigCard(
    kfldrlName: String?,
    kfldimxName: String?,
    logDirName: String,
    showProgress: Boolean,
    progressValue: Int,
    progressMax: Int,
    logLine: @Composable () -> Unit,
    allowExpandKfldimxAxis: Boolean = false,
    onAllowExpandKfldimxAxis: (Boolean) -> Unit = {},
    filterSpoolTransients: Boolean = false,
    onFilterSpoolTransients: (Boolean) -> Unit = {},
    wastegateSpringPsiText: String = "",
    onWastegateSpringPsiChanged: (String) -> Unit = {}
) {
    var showOptions by remember { mutableStateOf(false) }
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "LDRPID",
                        style = TqTheme.typography.headlineLarge,
                        color = TqTheme.colors.text,
                        modifier = Modifier.testTag("ldrpid-title")
                    )
                    Text(
                        text = "Feed-forward boost control: wastegate pre-control (KFLDRL) and the PID I-limiter (KFLDIMX).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 12.dp).testTag("ldrpid-subtitle")
                    )
                }
                TqOutlineButton(
                    text = if (showOptions) "Hide options" else "Options",
                    onClick = { showOptions = !showOptions },
                    modifier = Modifier.testTag("ldrpid-options-toggle")
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    PrerequisiteRow(
                        label = "KFLDRL",
                        detail = kfldrlName ?: "Not configured",
                        met = kfldrlName != null
                    )
                    PrerequisiteRow(
                        label = "KFLDIMX",
                        detail = kfldimxName ?: "Not configured",
                        met = kfldimxName != null
                    )
                }

                Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                    logLine()
                    if (showProgress) {
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { if (progressMax > 0) progressValue.toFloat() / progressMax.toFloat() else 0f },
                            modifier = Modifier.width(200.dp).height(6.dp)
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    if (logDirName.startsWith("Error")) Text(
                        text = logDirName,
                        modifier = Modifier.testTag("ldrpid-log-status"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (showOptions) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = allowExpandKfldimxAxis,
                            onCheckedChange = onAllowExpandKfldimxAxis,
                            modifier = Modifier.testTag("ldrpid-expand-kfldimx-axis")
                        )
                        Text(
                            "Expand KFLDIMX axis past stock max",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = filterSpoolTransients,
                            onCheckedChange = onFilterSpoolTransients,
                            modifier = Modifier.testTag("ldrpid-filter-transients")
                        )
                        Text(
                            "Filter spool transients",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedTextField(
                        value = wastegateSpringPsiText,
                        onValueChange = onWastegateSpringPsiChanged,
                        label = { Text("WG Spring (psi)") },
                        placeholder = { Text("Auto") },
                        singleLine = true,
                        modifier = Modifier.width(150.dp).testTag("ldrpid-wg-spring-psi")
                    )
                }
            }
        }
    }
}

// ── Tabbed Comparison Area ────────────────────────────────────────────

private fun sampleCountColorProvider(counts: Array<IntArray>?, tq: TqColors): ((Int, Int) -> Color?)? {
    if (counts == null) return null
    return { rowIdx, colIdx ->
        val count = counts.getOrNull(rowIdx)?.getOrNull(colIdx) ?: 0
        when {
            count >= 5 -> tq.lime.copy(alpha = 0.25f)
            count >= 1 -> tq.chart[8].copy(alpha = 0.25f)
            else -> null
        }
    }
}

@Composable
private fun LdrpidComparisonArea(
    modifier: Modifier = Modifier,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    nonLinearMap: Map3d?,
    linearMap: Map3d?,
    kfldrlMap: Map3d?,
    kfldimxMap: Map3d?,
    kfldimxXAxis: Array<Array<Double>>?,
    kfldimxAxisNotices: List<String> = emptyList(),
    kfldimxAxisOptions: List<String> = emptyList(),
    kfldimxAxisChoice: Int = 0,
    onKfldimxAxisChoice: (Int) -> Unit = {},
    onNonLinearChanged: (Map3d) -> Unit,
    nonLinearSampleCounts: Array<IntArray>? = null,
    kfldrlSampleCounts: Array<IntArray>? = null,
    kfldimxSampleCounts: Array<IntArray>? = null,
    logDiagnostics: List<LdrpidCalculator.LogDiagnosticRow> = emptyList(),
    setpointLine: String? = null,
    pidOptimization: PidGainOptimizer.PidOptimizationResult? = null,
    kfldrq0Pair: Pair<TableDefinition, Map3d>? = null,
    kfldrq1Pair: Pair<TableDefinition, Map3d>? = null,
    kfldrq2Pair: Pair<TableDefinition, Map3d>? = null,
    writeTarget: WriteTarget = WriteTarget.Refused("No draft"),
    onWritePidGains: (List<Pair<TableDefinition, Map3d>>) -> BinWriteOutcome = { BinWriteOutcome.Error("Not wired") },
    onExportToOptimizer: () -> Unit = {}
) {
    Column(modifier = modifier) {
        val views = listOf("Boost tables", "KFLDRL", "KFLDIMX", "PID analysis")
        TqSegmented(
            options = views.indices.toList(),
            selected = selectedTab,
            onSelect = onTabSelected,
            label = { views[it] },
            optionTag = { "ldrpid-view-$it" },
            modifier = Modifier.testTag("ldrpid-views")
        )

        when (selectedTab) {
            0 -> BoostTablesTab(nonLinearMap, linearMap, onNonLinearChanged, Modifier.fillMaxWidth().weight(1f), nonLinearSampleCounts)
            1 -> KfldrlTab(kfldrlMap, Modifier.fillMaxWidth().weight(1f), kfldrlSampleCounts, onExportToOptimizer)
            2 -> KfldimxTab(
                kfldimxMap, kfldimxXAxis, Modifier.fillMaxWidth().weight(1f), kfldimxSampleCounts,
                kfldimxAxisNotices, kfldimxAxisOptions, kfldimxAxisChoice, onKfldimxAxisChoice
            )
            3 -> PidAnalysisTab(
                diagnostics = logDiagnostics,
                setpointLine = setpointLine,
                pidOptimization = pidOptimization,
                kfldrq0Pair = kfldrq0Pair,
                kfldrq1Pair = kfldrq1Pair,
                kfldrq2Pair = kfldrq2Pair,
                writeTarget = writeTarget,
                onWritePidGains = onWritePidGains,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        }
    }
}

@Composable
private fun BoostTablesTab(
    nonLinearMap: Map3d?,
    linearMap: Map3d?,
    onNonLinearChanged: (Map3d) -> Unit,
    modifier: Modifier = Modifier,
    nonLinearSampleCounts: Array<IntArray>? = null
) {
    val tq = TqTheme.colors
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = "Non-Linear Boost (editable)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (nonLinearMap != null && nonLinearMap.zAxis.isNotEmpty()) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = nonLinearMap,
                        editable = true,
                        onMapChanged = { onNonLinearChanged(it) },
                        testTagPrefix = "ldrpid-nonlinear",
                        cellColorProvider = sampleCountColorProvider(nonLinearSampleCounts, tq)
                    )
                }
            } else {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No boost data loaded", style = MaterialTheme.typography.titleSmall)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "Click the load button above to load WOT log data",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = "Linear Boost",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (linearMap != null && linearMap.zAxis.isNotEmpty()) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = linearMap,
                        editable = false,
                        testTagPrefix = "ldrpid-linear"
                    )
                }
            } else {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "Calculated after log load",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun KfldrlTab(
    kfldrlMap: Map3d?,
    modifier: Modifier = Modifier,
    sampleCounts: Array<IntArray>? = null,
    onExportToOptimizer: () -> Unit = {}
) {
    val tq = TqTheme.colors
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "KFLDRL \u2014 Linearized Wastegate Duty Cycle",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            if (kfldrlMap != null && kfldrlMap.zAxis.isNotEmpty()) {
                OutlinedButton(
                    onClick = onExportToOptimizer,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("Export to Optimizer", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (kfldrlMap != null && kfldrlMap.zAxis.isNotEmpty()) {
            Box(modifier = Modifier.fillMaxSize()) {
                MapTable(
                    map = kfldrlMap,
                    editable = false,
                    testTagPrefix = "ldrpid-kfldrl",
                    cellColorProvider = sampleCountColorProvider(sampleCounts, tq)
                )
            }
        } else {
            Text("No map data", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun KfldimxTab(
    kfldimxMap: Map3d?,
    kfldimxXAxis: Array<Array<Double>>?,
    modifier: Modifier = Modifier,
    sampleCounts: Array<IntArray>? = null,
    axisNotices: List<String> = emptyList(),
    axisOptions: List<String> = emptyList(),
    axisChoice: Int = 0,
    onAxisChoice: (Int) -> Unit = {}
) {
    val tq = TqTheme.colors
    Column(modifier = modifier) {
        if (axisNotices.isNotEmpty()) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("ldrpid-kfldimx-axis-notice")
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    for (notice in axisNotices) {
                        Text(
                            notice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Read the load axis as",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    TqSegmented(
                        options = axisOptions.indices.toList(),
                        selected = axisChoice,
                        onSelect = onAxisChoice,
                        label = { axisOptions[it] },
                        optionTag = { "ldrpid-kfldimx-axis-choice-$it" },
                        modifier = Modifier.testTag("ldrpid-kfldimx-axis-choice")
                    )
                }
            }
        }
        if (kfldimxXAxis != null) {
            Surface(
                shape = MaterialTheme.shapes.small,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(
                        text = "KFLDIMX X-Axis (Boost Pressure)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(4.dp))
                    MapAxis(
                        data = kfldimxXAxis,
                        editable = false,
                        testTagPrefix = "ldrpid-kfldimx-x"
                    )
                }
            }
        }

        Text(
            text = "KFLDIMX \u2014 PID I-Regulator Limit",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(vertical = 4.dp)
        )
        if (kfldimxMap != null && kfldimxMap.zAxis.isNotEmpty()) {
            Box(modifier = Modifier.fillMaxSize()) {
                MapTable(
                    map = kfldimxMap,
                    editable = false,
                    testTagPrefix = "ldrpid-kfldimx",
                    cellColorProvider = sampleCountColorProvider(sampleCounts, tq)
                )
            }
        } else {
            Text("No map data", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

// ── PID Analysis Tab ──────────────────────────────────────────────────

@Composable
private fun PidAnalysisTab(
    diagnostics: List<LdrpidCalculator.LogDiagnosticRow>,
    setpointLine: String?,
    pidOptimization: PidGainOptimizer.PidOptimizationResult? = null,
    kfldrq0Pair: Pair<TableDefinition, Map3d>? = null,
    kfldrq1Pair: Pair<TableDefinition, Map3d>? = null,
    kfldrq2Pair: Pair<TableDefinition, Map3d>? = null,
    writeTarget: WriteTarget = WriteTarget.Refused("No draft"),
    onWritePidGains: (List<Pair<TableDefinition, Map3d>>) -> BinWriteOutcome = { BinWriteOutcome.Error("Not wired") },
    modifier: Modifier = Modifier
) {
    val tq = TqTheme.colors
    if (diagnostics.isEmpty()) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Log diagnostics unavailable", style = TqTheme.typography.titleMedium, color = tq.text)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Load WOT log data to inspect measured boost tracking and table coverage",
                    style = TqTheme.typography.bodySmall,
                    color = tq.text2
                )
            }
        }
        return
    }

    Plate(modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()), contentPadding = PaddingValues(16.dp)) {
        Kicker("Measured WOT log diagnostics")
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Measured from these logs' WOT rows (throttle 80 % or more), by RPM. They say nothing about PID stability.",
            style = TqTheme.typography.bodySmall,
            color = tq.text2,
            modifier = Modifier.testTag("ldrpid-pid-note")
        )
        if (setpointLine != null) {
            Text(
                text = setpointLine,
                style = TqTheme.typography.bodySmall,
                color = tq.text2,
                modifier = Modifier.padding(top = 2.dp).testTag("ldrpid-setpoint-source")
            )
        }
        Spacer(Modifier.height(12.dp))

        val headStyle = TqTheme.typography.labelSmall
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for ((title, width) in listOf(
                "RPM" to 64, "WOT rows" to 104, "Duty cells" to 90, "Avg |error|" to 110, "Overshoot" to 110, "Within ±50" to 96
            )) {
                UppercaseLabel(label = title, style = headStyle, color = tq.text3, modifier = Modifier.width(width.dp))
            }
        }
        HorizontalDivider(color = tq.line)

        val numbers = TqTheme.typography.monoNumbers
        for (row in diagnostics) {
            val rpm = row.rpm.toInt()
            val within = row.percentWithinTolerance
            val noError = if (row.sampleCount == 0) "\u2014" else "Not logged"
            val tone = within?.let { withinTone(it) }
            val withinColor = when (tone) {
                null -> tq.text3
                WithinTone.GOOD -> tq.lime
                WithinTone.POOR -> tq.amber
                WithinTone.MIXED -> tq.text
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp).testTag("ldrpid-diagnostic-$rpm"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("$rpm", style = numbers, color = tq.text, modifier = Modifier.width(64.dp).testTag("ldrpid-diagnostic-$rpm-rpm"))
                Text(
                    row.sampleCount.toString(), style = numbers, color = if (row.sampleCount == 0) tq.text3 else tq.text,
                    modifier = Modifier.width(104.dp).testTag("ldrpid-diagnostic-$rpm-samples")
                )
                Text(
                    row.measuredDutyCells.toString(), style = numbers, color = tq.text2,
                    modifier = Modifier.width(90.dp).testTag("ldrpid-diagnostic-$rpm-duty-cells")
                )
                Text(
                    row.averageAbsolutePressureErrorMbar?.let { "%.1f mbar".format(Locale.ROOT, it) } ?: noError,
                    style = numbers, color = if (row.averageAbsolutePressureErrorMbar == null) tq.text3 else tq.text,
                    modifier = Modifier.width(110.dp).testTag("ldrpid-diagnostic-$rpm-avg-error")
                )
                Text(
                    row.maximumOvershootMbar?.let { "%.1f mbar".format(Locale.ROOT, it) } ?: noError,
                    style = numbers, color = if (row.maximumOvershootMbar == null) tq.text3 else tq.text,
                    modifier = Modifier.width(110.dp).testTag("ldrpid-diagnostic-$rpm-overshoot")
                )
                Text(
                    within?.let { withinText(it) } ?: noError,
                    style = numbers, color = withinColor,
                    modifier = Modifier.width(96.dp).testTag("ldrpid-diagnostic-$rpm-within-tolerance")
                        .semantics { tone?.let { stateDescription = it.name.lowercase() } }
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        PidGainOptimizationCard(
            pidOpt = pidOptimization,
            kfldrq0Pair = kfldrq0Pair,
            kfldrq1Pair = kfldrq1Pair,
            kfldrq2Pair = kfldrq2Pair,
            writeTarget = writeTarget,
            onWriteBatch = onWritePidGains,
            testTagPrefix = "ldrpid-pid-opt"
        )
    }
}

// ── Write to Binary Section ───────────────────────────────────────────

@Composable
private fun LdrpidWriteSection(
    binLoaded: Boolean,
    binFileName: String?,
    kfldrlConfigured: Boolean,
    kfldrlName: String?,
    kfldimxConfigured: Boolean,
    kfldimxName: String?,
    canWriteKfldrl: Boolean,
    canWriteKfldimx: Boolean,
    writeTarget: WriteTarget,
    writeKfldrlStatus: BinWriteStatus,
    writeKfldimxStatus: BinWriteStatus,
    onWriteKfldrl: () -> Unit,
    onWriteKfldimx: () -> Unit,
    keptRows: List<Pair<String, String>>
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Write to Binary",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            PrerequisiteRow(label = "BIN file", detail = if (binLoaded) binFileName!! else "Not loaded", met = binLoaded)
            PrerequisiteRow(label = "KFLDRL map", detail = if (kfldrlConfigured) kfldrlName!! else "Not configured", met = kfldrlConfigured)
            PrerequisiteRow(label = "KFLDIMX map", detail = if (kfldimxConfigured) kfldimxName!! else "Not configured", met = kfldimxConfigured)

            for ((tag, note) in keptRows) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp).testTag(tag)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)
            ) {
                TqOutlineButton(
                    text = writeTarget.writeLabel("KFLDIMX"),
                    onClick = onWriteKfldimx,
                    enabled = canWriteKfldimx,
                    modifier = Modifier.testTag("ldrpid-write-kfldimx")
                )
                TqPrimaryButton(
                    text = writeTarget.writeLabel("KFLDRL"),
                    onClick = onWriteKfldrl,
                    enabled = canWriteKfldrl,
                    modifier = Modifier.testTag("ldrpid-write-kfldrl")
                )
            }
            Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                BoundedWriteStatusLine(
                    status = writeKfldimxStatus,
                    modifier = Modifier.testTag("ldrpid-kfldimx-write-status"),
                    successText = "Written"
                )
                BoundedWriteStatusLine(
                    status = writeKfldrlStatus,
                    modifier = Modifier.testTag("ldrpid-kfldrl-write-status"),
                    successText = "Written"
                )
            }

            WriteTargetNote(writeTarget)

            if (!canWriteKfldrl || !canWriteKfldimx) {
                val message = when {
                    !binLoaded -> "Load a BIN file to write."
                    !kfldrlConfigured && !kfldimxConfigured -> "Select KFLDRL and KFLDIMX map definitions in Setup."
                    !kfldrlConfigured -> "Select the KFLDRL map definition in Setup."
                    !kfldimxConfigured -> "Select the KFLDIMX map definition in Setup."
                    else -> if (writeTarget.isWritable) "Load log data to generate maps." else null
                }
                if (message != null) Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun PrerequisiteRow(label: String, detail: String, met: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (met) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (met) "Ready" else "Not ready",
            tint = if (met) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = "$label:", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(120.dp))
        Text(text = detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** How the "Within ±50" share of an rpm row is shown (screens.md section 5). */
internal enum class WithinTone { GOOD, MIXED, POOR }

/** The share as the row shows it: a whole percent. */
internal fun withinText(percent: Double): String = "${shownPercent(percent)}%"

private fun shownPercent(percent: Double): Int = String.format(Locale.ROOT, "%.0f", percent).toInt()

/**
 * Lime ([WithinTone.GOOD]) from 50 %, amber ([WithinTone.POOR]) below 20 %, plain between. Decided on the percent
 * the row shows ([withinText]), so a row that reads "50%" is lime and one that reads "20%" is plain.
 */
internal fun withinTone(percent: Double): WithinTone {
    val shown = shownPercent(percent)
    return when {
        shown >= 50 -> WithinTone.GOOD
        shown < 20 -> WithinTone.POOR
        else -> WithinTone.MIXED
    }
}
