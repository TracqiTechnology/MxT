package ui.screens.fueling

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import data.model.StabilityLevel
import data.project.draft.WriteTarget
import di.rememberFuelingViewModel
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.StabilityBadge
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.krkte.KrkteScreen
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import java.util.Locale

/**
 * Consolidated Fueling screen with tabs for:
 * 1. KRKTE — Fuel injector constant calculator
 * 2. Injector Scaling — KRKTE cross-check, TVUB dead time write, and TEMIN minimum pulse width write
 * 3. FKKVS (ME7/MED9) — 16×16 fuel-system linearization analyzer and write
 */
@Composable
fun FuelingScreen(viewModel: FuelingViewModel? = null) {
    val vm = viewModel ?: rememberFuelingViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    var selectedTab by remember { mutableStateOf(0) }
    val tabTitles = state.tabTitles
    val safeTab = selectedTab.coerceIn(0, tabTitles.lastIndex)

    // Compose-clock auto-dismiss for write-success toasts
    LaunchedEffect(state.tvubWriteOutcome) {
        if (state.tvubWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearTvubSuccessOutcome()
        }
    }
    LaunchedEffect(state.teminWriteOutcome) {
        if (state.teminWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearTeminSuccessOutcome()
        }
    }
    LaunchedEffect(state.fkkvsWriteOutcome) {
        if (state.fkkvsWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearFkkvsSuccessOutcome()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = safeTab) {
            tabTitles.forEachIndexed { index, title ->
                Tab(
                    selected = safeTab == index,
                    onClick = { selectedTab = index },
                    modifier = Modifier.testTag("fueling-tab-${title.lowercase(Locale.ROOT).replace(" ", "-")}"),
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(title)
                            if (title == "FKKVS") {
                                StabilityBadge(StabilityLevel.BETA, compact = true)
                            }
                        }
                    }
                )
            }
        }

        when (safeTab) {
            0 -> KrkteScreen()
            1 -> InjectorScalingTab(state = state, writeTarget = writeTarget, vm = vm)
            2 -> FkkvsTab(state = state, writeTarget = writeTarget, vm = vm)
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }
}

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

// ── Injector Scaling Tab ──────────────────────────────────────────────

@Composable
private fun InjectorScalingTab(
    state: FuelingUiState,
    writeTarget: WriteTarget,
    vm: FuelingViewModel
) {
    val scrollState = rememberScrollState()
    val copy = state.fuelingCopy
    val krkteLabel = state.krkteLabel

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // --- Header ---
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Injector Scaling Calculator", style = MaterialTheme.typography.titleMedium)
            }
        }

        // --- Old Injector ---
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Stock Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    ParameterField(
                        value = state.oldFlowRate,
                        onValueChange = { vm.updateOldFlowRate(it) },
                        label = "Flow Rate (cc/min)",
                        tooltip = "Static injector flow rate at the rated fuel pressure (cc/min). Used as the baseline for scaling to new injectors.",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.oldPressure,
                        onValueChange = { vm.updateOldPressure(it) },
                        label = "Fuel Pressure (bar, gauge)",
                        tooltip = copy.ratedPressureTooltip,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.oldOperatingPressure,
                        onValueChange = { vm.updateOldOperatingPressure(it) },
                        label = "Operating Rail (bar, gauge)",
                        tooltip = "Actual operating fuel rail pressure (bar gauge) for the stock setup. Leave blank if running at the rated pressure (e.g. 4.0 bar FPR with 3.0 bar rated injectors).",
                        placeholder = { Text(state.oldPressure.ifBlank { "3.0" }) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.oldDeadTime,
                        onValueChange = { vm.updateOldDeadTime(it) },
                        label = "Dead Time @ 14V (ms)",
                        tooltip = copy.deadTimeTooltip,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // --- New Injector ---
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("New Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    ParameterField(
                        value = state.newFlowRate,
                        onValueChange = { vm.updateNewFlowRate(it) },
                        label = "Flow Rate (cc/min)",
                        tooltip = "Static flow rate of the new/upgraded injectors at their rated pressure. Used to compute the $krkteLabel scaling ratio.",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.newPressure,
                        onValueChange = { vm.updateNewPressure(it) },
                        label = "Fuel Pressure (bar, gauge)",
                        tooltip = "Datasheet test pressure at which the new injector flow rate was measured (typically 3.0 bar gauge).",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.newOperatingPressure,
                        onValueChange = { vm.updateNewOperatingPressure(it) },
                        label = "Operating Rail (bar, gauge)",
                        tooltip = "Actual operating fuel rail pressure (bar gauge) for the new setup (e.g. 4.0 bar FPR on ME7 2.7T). Leave blank if equal to rated pressure.",
                        placeholder = { Text(state.newPressure.ifBlank { "3.0" }) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.newDeadTime,
                        onValueChange = { vm.updateNewDeadTime(it) },
                        label = "Dead Time @ 14V (ms)",
                        tooltip = "Injector opening delay of the new injectors at 14V. Larger injectors often have longer dead times. Used to generate the TVUB compensation table.",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                ParameterField(
                    value = state.newTvubData,
                    onValueChange = { vm.updateNewTvubData(it) },
                    label = "TVUB Voltage Table (optional)",
                    tooltip = "Comma-separated voltage:deadtime pairs for full battery-voltage compensation (e.g. 6.0:2.8, 8.0:1.9, 14.0:0.8). If omitted, TVUB is estimated from the 14V dead time using 1/V scaling.",
                    placeholder = { Text("6.0:2.8, 8.0:1.9, 10.0:1.3, 12.0:1.0, 14.0:0.8, 16.0:0.7") },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Format: voltage:deadtime pairs, comma-separated. " +
                        "If omitted, TVUB is estimated from the 14V dead time using 1/V scaling.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // --- Calculate / Reset Buttons ---
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Button(onClick = { vm.calculateScaling() }) {
                Text("Calculate")
            }
            OutlinedButton(onClick = { vm.resetScaling() }) {
                Text("Reset")
            }
        }

        // --- Error ---
        state.errorMessage?.let { msg ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(msg, modifier = Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }

        // --- Scaling Result ---
        state.scalingResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("$krkteLabel Scaling Result", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                    Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                        StatColumn("Scale Factor", "%.4f".format(Locale.ROOT, result.scaleFactor), large = true)
                        StatColumn("Flow Ratio", "%.4f".format(Locale.ROOT, result.flowRatio))
                        StatColumn("Pressure Correction", "%.4f".format(Locale.ROOT, result.pressureCorrection))
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                    Text("Apply to $krkteLabel:", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "${krkteLabel}_new = ${krkteLabel}_old × %.4f".format(Locale.ROOT, result.scaleFactor),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace
                    )

                    if (result.warnings.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        result.warnings.forEach { warning ->
                            Text("⚠ $warning", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }

        // --- TVUB Result ---
        state.tvubResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TVUB (Dead Time Table)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)

                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text("Voltage (V)", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text("Dead Time (ms)", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    }
                    HorizontalDivider()

                    result.voltageAxis.zip(result.deadTimes.toList()).forEach { (voltage, deadTime) ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                            Text("%.1f".format(Locale.ROOT, voltage), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Text("%.3f".format(Locale.ROOT, deadTime), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                    val tvubDef = state.tvubPair?.first
                    val tvubBinMap = state.tvubPair?.second
                    if (tvubDef != null && tvubBinMap != null) {
                        val nativeAxis = if (tvubBinMap.zAxis.size > 1 && tvubBinMap.zAxis[0].size == 1) {
                            tvubBinMap.yAxis
                        } else tvubBinMap.xAxis
                        Text(
                            "BIN table: ${tvubDef.tableName} (${nativeAxis.size} voltage pts: " +
                                nativeAxis.joinToString(", ") { String.format(Locale.ROOT, "%.1fV", it) } + ")",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Button(
                                onClick = { vm.requestTvubWrite(writeTarget) },
                                enabled = state.binLoaded && state.resampledTvub != null && writeTarget.isWritable,
                                modifier = Modifier.testTag("fueling-write-tvub")
                            ) {
                                Text(writeTarget.writeLabel(tvubDef.tableName))
                            }
                            WriteStatusLine(
                                status = state.tvubWriteOutcome.toWriteStatus(),
                                modifier = Modifier.testTag("fueling-tvub-write-status")
                            )
                        }
                        WriteTargetNote(writeTarget)
                    } else {
                        Text(
                            "Load a BIN/XDF containing TVUB to write directly to the draft.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // --- ME7/MED9 TEMIN / TEMINVA Minimum Pulse-Width Section ---
        if (state.hasTeminCard && (state.teminPair != null || state.currentBinKrkte != null)) {
            val teminRec = state.teminRecommendation
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth().testTag("fueling-temin-card")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TEMIN / TEMINVA (Minimum Effective Pulse Width)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    if (teminRec != null) {
                        Text(
                            String.format(
                                Locale.ROOT,
                                "Estimated idle te: %.3f ms (at %.0f%% load × KRKTE %.5f) · In BIN: TEMIN=%s, TEMINVA=%s · Suggested ≤ %.3f ms",
                                teminRec.estimatedIdleTeMs,
                                teminRec.idleLoadPct,
                                teminRec.krkteMsPerPct,
                                state.currentTeminMs?.let { String.format(Locale.ROOT, "%.3f ms", it) } ?: "—",
                                state.currentTeminVaMs?.let { String.format(Locale.ROOT, "%.3f ms", it) } ?: "—",
                                teminRec.recommendedTeminMs
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                        teminRec.warning?.let { warn ->
                            Text("⚠ $warn", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = state.idleLoadText,
                            onValueChange = { vm.updateIdleLoadText(it) },
                            label = { Text("Idle Load (%)") },
                            modifier = Modifier.width(130.dp),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = state.targetTeminText,
                            onValueChange = { vm.updateTargetTeminText(it) },
                            label = { Text("Target TEMIN (ms)") },
                            modifier = Modifier.width(170.dp).testTag("fueling-temin-input"),
                            singleLine = true
                        )
                        if (teminRec != null) {
                            OutlinedButton(onClick = { vm.applySuggestedTemin() }) {
                                Text("Use Suggested")
                            }
                        }
                        if (state.teminVaPair != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = state.alsoWriteTeminVa,
                                    onCheckedChange = { vm.setAlsoWriteTeminVa(it) }
                                )
                                Text("Also update TEMINVA", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { vm.requestTeminWrite(writeTarget) },
                            enabled = state.binLoaded && state.teminPair != null &&
                                state.parsedTargetTemin != null && writeTarget.isWritable,
                            modifier = Modifier.testTag("fueling-write-temin")
                        ) {
                            Text(writeTarget.writeLabel(if (state.alsoWriteTeminVa && state.teminVaPair != null) "TEMIN + TEMINVA" else "TEMIN"))
                        }
                        WriteStatusLine(
                            status = state.teminWriteOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("fueling-temin-write-status")
                        )
                    }
                    WriteTargetNote(writeTarget)
                }
            }
        }

        Spacer(modifier = Modifier.height(32.dp))
    }
}

// ── ME7 FKKVS 16×16 Fuel-System Linearization Tab ─────────────────────

@Composable
private fun FkkvsTab(
    state: FuelingUiState,
    writeTarget: WriteTarget,
    vm: FuelingViewModel
) {
    val scrollState = rememberScrollState()
    val toolLogs = rememberToolLogs(LogTool.FKKVS)

    LaunchedEffect(vm, toolLogs?.signature, state.fkkvsPair?.second) {
        vm.refreshFkkvsAnalysis(toolLogs?.files.orEmpty())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("FKKVS — Fuel Supply System Linearization (16×16)", style = MaterialTheme.typography.titleMedium)
                    StabilityBadge(StabilityLevel.BETA, compact = true)
                }
                toolLogs?.let { ToolLogsBar(logs = it, facts = null) }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = state.fkkvsMinSamplesText,
                        onValueChange = { vm.updateFkkvsMinSamples(it) },
                        label = { Text("Min Samples/Cell") },
                        modifier = Modifier.width(150.dp),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = state.fkkvsThresholdText,
                        onValueChange = { vm.updateFkkvsThreshold(it) },
                        label = { Text("Threshold (±%)") },
                        modifier = Modifier.width(140.dp),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = state.fkkvsDampingText,
                        onValueChange = { vm.updateFkkvsDamping(it) },
                        label = { Text("Damping (0.1–1.0)") },
                        modifier = Modifier.width(150.dp),
                        singleLine = true
                    )
                }
                if (state.isAnalyzingFkkvs) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                state.fkkvsAnalysis?.warnings?.forEach { note ->
                    Text(
                        note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("fkkvs-summary")
                    )
                }
            }
        }

        if (state.fkkvsPair == null) {
            Text(
                "FKKVS table not found in the active XDF/BIN.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
        } else {
            val baseMap = state.fkkvsPair.second
            val proposed = state.fkkvsAnalysis?.proposedFkkvs
            Row(
                modifier = Modifier.fillMaxWidth().height(420.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Text("FKKVS (Current BIN)", style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.height(4.dp))
                    MapTable(map = baseMap, editable = false, testTagPrefix = "fkkvs-base")
                }
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Text("FKKVS (Proposed)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(4.dp))
                    MapTable(map = proposed ?: baseMap, editable = false, testTagPrefix = "fkkvs-proposed")
                }
            }

            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { vm.requestFkkvsWrite(writeTarget) },
                            enabled = state.binLoaded && proposed != null &&
                                (state.fkkvsAnalysis?.modifiedCells ?: 0) > 0 && writeTarget.isWritable,
                            modifier = Modifier.testTag("fkkvs-write-button")
                        ) {
                            Text(writeTarget.writeLabel("FKKVS (${state.fkkvsAnalysis?.modifiedCells ?: 0} cells)"))
                        }
                        WriteStatusLine(
                            status = state.fkkvsWriteOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("fkkvs-write-status")
                        )
                    }
                    WriteTargetNote(writeTarget)
                }
            }
        }
    }
}

@Composable
private fun StatColumn(label: String, value: String, large: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = if (large) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
