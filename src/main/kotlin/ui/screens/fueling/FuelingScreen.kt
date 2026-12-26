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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import ui.components.InfoTooltip
import ui.components.MapTable
import ui.components.OriginalAndCalculated
import ui.components.PageWithWriteBand
import ui.components.ParameterField
import ui.components.StabilityBadge
import ui.components.WriteBand
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.sampleCountColorProvider
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqViewPills
import ui.components.writeLabel
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.krkte.KrkteScreen
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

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

    if (state.hasDualInjection) {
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
    } else {
        val toolLogs = rememberToolLogs(LogTool.FKKVS)
        val fkkvsTabActive = tabTitles.getOrNull(safeTab) == "FKKVS"

        LaunchedEffect(vm, fkkvsTabActive, toolLogs?.signature, state.fkkvsPair?.second) {
            if (fkkvsTabActive) {
                vm.refreshFkkvsAnalysis(toolLogs?.files.orEmpty())
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TqViewPills(
                    views = tabTitles.indices.toList(),
                    selected = safeTab,
                    onSelect = { selectedTab = it },
                    label = { tabTitles[it] },
                    trailing = { index ->
                        if (tabTitles[index] == "FKKVS") {
                            StabilityBadge(StabilityLevel.BETA, compact = true)
                        }
                    },
                    optionTag = { index ->
                        when (index) {
                            0 -> if (state.usesFgat0) "fueling-tab-fgat0"
                            else "fueling-tab-${tabTitles[0].lowercase(Locale.ROOT)}"
                            1 -> "fueling-tab-injector-scaling"
                            else -> "fueling-tab-${tabTitles[index].lowercase(Locale.ROOT).replace(" ", "-")}"
                        }
                    },
                )
                if (fkkvsTabActive && toolLogs != null) {
                    Spacer(Modifier.width(16.dp))
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        ToolLogsBar(logs = toolLogs, facts = null)
                    }
                }
            }

            when (safeTab) {
                0 -> KrkteScreen()
                1 -> TqInjectorScalingView(state = state, writeTarget = writeTarget, vm = vm)
                2 -> TqFkkvsView(state = state, writeTarget = writeTarget, toolLogs = toolLogs, vm = vm)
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

// ── TracQi Design System Views (ME7, MED9, Motronic) ─────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TqInjectorScalingView(
    state: FuelingUiState,
    writeTarget: WriteTarget,
    vm: FuelingViewModel,
) {
    val scrollState = rememberScrollState()
    val copy = state.fuelingCopy
    val krkteLabel = state.krkteLabel
    val tq = TqTheme.colors
    val nav = LocalNavigationState.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        state.currentBinFgat0?.let { fgat0 ->
            Plate(modifier = Modifier.fillMaxWidth()) {
                TqStatColumn(
                    label = state.primaryTabLabel,
                    value = String.format(Locale.ROOT, "%.6f", fgat0),
                    large = true,
                    valueModifier = Modifier.testTag("fgat0-bin-value"),
                )
            }
        }

        Plate(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Stock Injector", style = TqTheme.typography.titleMedium, color = tq.text)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    // The fields stay level when one label wraps.
                    itemVerticalAlignment = Alignment.Bottom,
                ) {
                    TqScalingField(
                        value = state.oldFlowRate,
                        onValueChange = { vm.updateOldFlowRate(it) },
                        label = "Flow Rate (cc/min)",
                        tooltip = "Static injector flow rate at the rated fuel pressure (cc/min). Used as the baseline for scaling to new injectors.",
                        modifier = Modifier.weight(1f).widthIn(min = 180.dp),
                    )
                    TqScalingField(
                        value = state.oldPressure,
                        onValueChange = { vm.updateOldPressure(it) },
                        label = "Fuel Pressure (bar, gauge)",
                        tooltip = copy.ratedPressureTooltip,
                        modifier = Modifier.weight(1f).widthIn(min = 180.dp),
                    )
                    TqScalingField(
                        value = state.oldOperatingPressure,
                        onValueChange = { vm.updateOldOperatingPressure(it) },
                        label = "Operating Rail (bar, gauge)",
                        tooltip = "Actual operating fuel rail pressure (bar gauge) for the stock setup. Leave blank if running at the rated pressure (e.g. 4.0 bar FPR with 3.0 bar rated injectors).",
                        placeholder = state.oldPressure.ifBlank { "3.0" },
                        modifier = Modifier.weight(1f).widthIn(min = 180.dp),
                    )
                    TqScalingField(
                        value = state.oldDeadTime,
                        onValueChange = { vm.updateOldDeadTime(it) },
                        label = "Dead Time @ 14V (ms)",
                        tooltip = copy.deadTimeTooltip,
                        modifier = Modifier.weight(1f).widthIn(min = 180.dp),
                    )
                }
            }
        }

        Plate(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("New Injector", style = TqTheme.typography.titleMedium, color = tq.text)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    // The fields stay level when one label wraps.
                    itemVerticalAlignment = Alignment.Bottom,
                ) {
                    TqScalingField(
                        value = state.newFlowRate,
                        onValueChange = { vm.updateNewFlowRate(it) },
                        label = "Flow Rate (cc/min)",
                        tooltip = "Static flow rate of the new/upgraded injectors at their rated pressure. Used to compute the $krkteLabel scaling ratio.",
                        modifier = Modifier.weight(1f).widthIn(min = 180.dp),
                    )
                    TqScalingField(
                        value = state.newPressure,
                        onValueChange = { vm.updateNewPressure(it) },
                        label = "Fuel Pressure (bar, gauge)",
                        tooltip = "Datasheet test pressure at which the new injector flow rate was measured (typically 3.0 bar gauge).",
                        modifier = Modifier.weight(1f).widthIn(min = 180.dp),
                    )
                    TqScalingField(
                        value = state.newOperatingPressure,
                        onValueChange = { vm.updateNewOperatingPressure(it) },
                        label = "Operating Rail (bar, gauge)",
                        tooltip = "Actual operating fuel rail pressure (bar gauge) for the new setup (e.g. 4.0 bar FPR on ME7 2.7T). Leave blank if equal to rated pressure.",
                        placeholder = state.newPressure.ifBlank { "3.0" },
                        modifier = Modifier.weight(1f).widthIn(min = 180.dp),
                    )
                    TqScalingField(
                        value = state.newDeadTime,
                        onValueChange = { vm.updateNewDeadTime(it) },
                        label = "Dead Time @ 14V (ms)",
                        tooltip = "Injector opening delay of the new injectors at 14V. Larger injectors often have longer dead times. Used to generate the TVUB compensation table.",
                        modifier = Modifier.weight(1f).widthIn(min = 180.dp),
                    )
                }
                TqScalingField(
                    value = state.newTvubData,
                    onValueChange = { vm.updateNewTvubData(it) },
                    label = "TVUB Voltage Table (optional)",
                    tooltip = "Comma-separated voltage:deadtime pairs for full battery-voltage compensation (e.g. 6.0:2.8, 8.0:1.9, 14.0:0.8). If omitted, TVUB is estimated from the 14V dead time using 1/V scaling.",
                    placeholder = "6.0:2.8, 8.0:1.9, 10.0:1.3, 12.0:1.0, 14.0:0.8, 16.0:0.7",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TqPrimaryButton(
                text = "Calculate",
                onClick = { vm.calculateScaling() },
                size = TqButtonSize.MEDIUM,
            )
            TqOutlineButton(
                text = "Reset",
                onClick = { vm.resetScaling() },
                size = TqButtonSize.MEDIUM,
            )
        }

        state.errorMessage?.let { msg ->
            Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
                Text(msg, style = TqTheme.typography.bodyMedium, color = tq.bad)
            }
        }

        state.scalingResult?.let { result ->
            Plate(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("$krkteLabel Scaling Result", style = TqTheme.typography.titleMedium, color = tq.text)
                    Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                        TqStatColumn("Scale Factor", "%.4f".format(Locale.ROOT, result.scaleFactor), large = true)
                        TqStatColumn("Flow Ratio", "%.4f".format(Locale.ROOT, result.flowRatio))
                        TqStatColumn("Pressure Correction", "%.4f".format(Locale.ROOT, result.pressureCorrection))
                    }
                    HorizontalDivider(color = tq.line)
                    Text(
                        "${krkteLabel}_new = ${krkteLabel}_old × %.4f".format(Locale.ROOT, result.scaleFactor),
                        style = TqTheme.typography.monoNumbers,
                        color = tq.text,
                    )
                    if (result.warnings.isNotEmpty()) {
                        HorizontalDivider(color = tq.line)
                        result.warnings.forEach { warning ->
                            Text("⚠ $warning", style = TqTheme.typography.bodySmall, color = tq.bad)
                        }
                    }
                }
            }
        }

        state.tvubResult?.let { result ->
            Plate(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TVUB (Dead Time Table)", style = TqTheme.typography.titleMedium, color = tq.text)
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text("Voltage (V)", style = TqTheme.typography.labelSmall, color = tq.text3, modifier = Modifier.weight(1f))
                        Text("Dead Time (ms)", style = TqTheme.typography.labelSmall, color = tq.text3, modifier = Modifier.weight(1f))
                    }
                    HorizontalDivider(color = tq.line)
                    result.voltageAxis.zip(result.deadTimes.toList()).forEach { (voltage, deadTime) ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Text("%.1f".format(Locale.ROOT, voltage), style = TqTheme.typography.monoNumbers, color = tq.text, modifier = Modifier.weight(1f))
                            Text("%.3f".format(Locale.ROOT, deadTime), style = TqTheme.typography.monoNumbers, color = tq.text, modifier = Modifier.weight(1f))
                        }
                    }
                    HorizontalDivider(color = tq.line)
                    val tvubDef = state.tvubPair?.first
                    val tvubBinMap = state.tvubPair?.second
                    if (tvubDef != null && tvubBinMap != null) {
                        val nativeAxis = if (tvubBinMap.zAxis.size > 1 && tvubBinMap.zAxis[0].size == 1) {
                            tvubBinMap.yAxis
                        } else tvubBinMap.xAxis
                        Text(
                            "BIN table: ${tvubDef.tableName} (${nativeAxis.size} voltage pts: " +
                                nativeAxis.joinToString(", ") { String.format(Locale.ROOT, "%.1fV", it) } + ")",
                            style = TqTheme.typography.bodySmall,
                            color = tq.text2,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            TqPrimaryButton(
                                text = writeTarget.writeLabel(tvubDef.tableName),
                                onClick = { vm.requestTvubWrite(writeTarget) },
                                enabled = state.binLoaded && state.resampledTvub != null && writeTarget.isWritable,
                                size = TqButtonSize.MEDIUM,
                                modifier = Modifier.testTag("fueling-write-tvub"),
                            )
                            WriteStatusLine(
                                status = state.tvubWriteOutcome.toWriteStatus(),
                                modifier = Modifier.testTag("fueling-tvub-write-status"),
                            )
                        }
                        WriteTargetNote(writeTarget)
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("TVUB is not in this definition", style = TqTheme.typography.bodySmall, color = tq.text2)
                            TqOutlineButton(
                                text = "Open Setup",
                                onClick = { nav?.openCarSection(CarSection.Setup) },
                                size = TqButtonSize.SMALL,
                            )
                        }
                    }
                }
            }
        }

        if (state.hasTeminCard && (state.teminPair != null || state.currentBinKrkte != null)) {
            val teminRec = state.teminRecommendation
            Plate(modifier = Modifier.fillMaxWidth().testTag("fueling-temin-card")) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("TEMIN / TEMINVA (Minimum Effective Pulse Width)", style = TqTheme.typography.titleMedium, color = tq.text)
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
                                teminRec.recommendedTeminMs,
                            ),
                            style = TqTheme.typography.monoNumbers,
                            color = tq.text2,
                        )
                        teminRec.warning?.let { warn ->
                            Text("⚠ $warn", style = TqTheme.typography.bodySmall, color = tq.bad)
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        TqScalingField(
                            value = state.idleLoadText,
                            onValueChange = { vm.updateIdleLoadText(it) },
                            label = "Idle Load (%)",
                            tooltip = "Typical idle relative load used to estimate idle effective injection time.",
                            modifier = Modifier.width(140.dp),
                        )
                        TqScalingField(
                            value = state.targetTeminText,
                            onValueChange = { vm.updateTargetTeminText(it) },
                            label = "Target TEMIN (ms)",
                            tooltip = "Minimum effective injection pulse width to write.",
                            fieldTag = "fueling-temin-input",
                            modifier = Modifier.width(170.dp),
                        )
                        if (teminRec != null) {
                            TqOutlineButton(
                                text = "Use Suggested",
                                onClick = { vm.applySuggestedTemin() },
                                size = TqButtonSize.MEDIUM,
                            )
                        }
                        if (state.teminVaPair != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = state.alsoWriteTeminVa,
                                    onCheckedChange = { vm.setAlsoWriteTeminVa(it) },
                                )
                                Text("Also update TEMINVA", style = TqTheme.typography.bodySmall, color = tq.text)
                            }
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TqPrimaryButton(
                            text = writeTarget.writeLabel(if (state.alsoWriteTeminVa && state.teminVaPair != null) "TEMIN + TEMINVA" else "TEMIN"),
                            onClick = { vm.requestTeminWrite(writeTarget) },
                            enabled = state.binLoaded && state.teminPair != null &&
                                state.parsedTargetTemin != null && writeTarget.isWritable,
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("fueling-write-temin"),
                        )
                        WriteStatusLine(
                            status = state.teminWriteOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("fueling-temin-write-status"),
                        )
                    }
                    WriteTargetNote(writeTarget)
                }
            }
        }
    }
}

@Composable
private fun TqScalingField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    tooltip: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    fieldTag: String? = null,
) {
    val tq = TqTheme.colors
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            // The label wraps before it squeezes the icon out.
            Text(label, style = TqTheme.typography.labelSmall, color = tq.text2, modifier = Modifier.weight(1f, fill = false))
            InfoTooltip(title = label, text = tooltip, iconSize = 14.dp)
        }
        TqPillField(
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            modifier = Modifier
                .fillMaxWidth()
                .then(if (fieldTag != null) Modifier.testTag(fieldTag) else Modifier)
                .semantics { contentDescription = label },
        )
    }
}

@Composable
private fun TqStatColumn(label: String, value: String, large: Boolean = false, valueModifier: Modifier = Modifier) {
    val tq = TqTheme.colors
    Column(horizontalAlignment = Alignment.Start) {
        Text(
            text = value,
            style = if (large) TqTheme.typography.headlineLarge else TqTheme.typography.titleMedium,
            color = tq.text,
            modifier = valueModifier,
        )
        Text(text = label, style = TqTheme.typography.bodySmall, color = tq.text3)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TqFkkvsView(
    state: FuelingUiState,
    writeTarget: WriteTarget,
    toolLogs: ToolLogs?,
    vm: FuelingViewModel,
) {
    val tq = TqTheme.colors
    val nav = LocalNavigationState.current
    val modifiedCount = state.fkkvsModifiedCount
    val reason = when {
        !state.binLoaded -> "Load a BIN file to write."
        state.fkkvsPair == null -> "FKKVS is not in this definition"
        else -> null
    }

    PageWithWriteBand(
        band = {
            WriteBand(
                title = "FKKVS",
                what = "FKKVS ($modifiedCount cells)",
                target = writeTarget,
                onWrite = { vm.requestFkkvsWrite(writeTarget) },
                enabled = state.binLoaded && state.fkkvsPair != null && modifiedCount > 0,
                reason = reason,
                status = state.fkkvsWriteOutcome.toWriteStatus(),
                modifier = Modifier.testTag("fkkvs-write-band"),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Plate(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        TqScalingField(
                            value = state.fkkvsMinSamplesText,
                            onValueChange = { vm.updateFkkvsMinSamples(it) },
                            label = "Min Samples/Cell",
                            tooltip = "Minimum closed-loop samples required in a cell before changing FKKVS.",
                            modifier = Modifier.width(190.dp),
                        )
                        TqScalingField(
                            value = state.fkkvsThresholdText,
                            onValueChange = { vm.updateFkkvsThreshold(it) },
                            label = "Threshold (±%)",
                            tooltip = "Minimum median trim deviation (%) before modifying a cell.",
                            modifier = Modifier.width(170.dp),
                        )
                        TqScalingField(
                            value = state.fkkvsDampingText,
                            onValueChange = { vm.updateFkkvsDamping(it) },
                            label = "Damping (0.1–1.0)",
                            tooltip = "Fraction of each cell's measured trim error applied in one iteration.",
                            modifier = Modifier.width(190.dp),
                        )
                    }
                    // Fixed-height progress slot so loading never shifts controls.
                    Box(modifier = Modifier.fillMaxWidth().height(4.dp)) {
                        if (state.isAnalyzingFkkvs) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxSize())
                        }
                    }
                    state.fkkvsAnalysis?.warnings?.forEach { note ->
                        Text(
                            text = note,
                            style = TqTheme.typography.bodySmall,
                            color = tq.text2,
                            modifier = Modifier.testTag("fkkvs-summary"),
                        )
                    }
                }
            }

            if (state.fkkvsPair == null) {
                Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("FKKVS is not in this definition", style = TqTheme.typography.bodyMedium, color = tq.text)
                        TqOutlineButton(
                            text = "Open Setup",
                            onClick = { nav?.openCarSection(CarSection.Setup) },
                            size = TqButtonSize.SMALL,
                        )
                    }
                }
            } else {
                val baseMap = state.fkkvsPair.second
                val effective = state.effectiveFkkvs
                if (toolLogs != null && toolLogs.logs.isEmpty()) {
                    val emptyText = if (toolLogs.available.values.all { it.isEmpty() }) "No logs yet" else "No logs selected"
                    Plate(modifier = Modifier.fillMaxWidth()) {
                        Text(emptyText, style = TqTheme.typography.bodyMedium, color = tq.text2)
                    }
                }
                Plate(modifier = Modifier.fillMaxWidth()) {
                    OriginalAndCalculated(
                        name = "FKKVS",
                        original = baseMap,
                        calculated = effective,
                        onEdited = { vm.editFkkvs(it) },
                        onMapPasted = { vm.pasteFkkvs(it) },
                        onReset = if (state.editedFkkvs != null) ({ vm.resetEditedFkkvs() }) else null,
                        tag = "fkkvs",
                        modifier = Modifier.fillMaxWidth().height(440.dp),
                        cellColorProvider = sampleCountColorProvider(state.fkkvsAnalysis?.sampleCounts, tq),
                        ringed = { r, c ->
                            val orig = baseMap.zAxis.getOrNull(r)?.getOrNull(c)
                            val next = effective?.zAxis?.getOrNull(r)?.getOrNull(c)
                            orig != null && next != null && abs(next - orig) > 1e-4
                        },
                    )
                }
            }
        }
    }
}
