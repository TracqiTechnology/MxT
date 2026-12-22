package ui.screens.fueltrim

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberFuelTrimViewModel
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.RkwTableMetadata
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.tq.Plate
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme

private const val WAITING_FOR_REREAD = "Waiting for the BIN to re-read"

/** The question a write asks, naming the draft it goes to. */
internal fun writeQuestionText(draftLabel: String): String =
    "Are you sure you want to write these rk_w cells to the $draftLabel draft?"

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * MED17 fuel trim analysis screen.
 *
 * Pure declarative Compose view backed by [FuelTrimViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests). Contains zero direct calls to `BinParser`,
 * `BinWriter`, `Drafts`, `Med17LogParser`, `FuelTrimPreferences`, or `CurrentProject`.
 */
@Composable
fun FuelTrimScreen(
    viewModel: FuelTrimViewModel? = null
) {
    val vm = viewModel ?: rememberFuelTrimViewModel()
    val state by vm.uiState.collectAsState()
    val tq = TqTheme.colors
    val scrollState = rememberScrollState()

    val toolLogs = rememberToolLogs(LogTool.FUEL_TRIM)
    val writeTarget = rememberWriteTarget()
    val logRevisions = remember(toolLogs) { toolLogs?.logs?.map { it.revision }?.toSet().orEmpty() }
    val logSignature = toolLogs?.signature
    val hasLogs = toolLogs?.logs?.isNotEmpty() == true

    LaunchedEffect(toolLogs?.car?.id, logSignature, logRevisions, hasLogs, writeTarget, state.rkwPair != null) {
        vm.syncToolContext(
            carId = toolLogs?.car?.id,
            logSignature = logSignature,
            logFiles = toolLogs?.files.orEmpty(),
            logRevisions = logRevisions,
            hasLogs = hasLogs,
            writeTarget = writeTarget
        )
    }

    var showFilterSettings by remember { mutableStateOf(false) }
    var showBulkApply by remember { mutableStateOf(false) }
    val writeStatus = state.writeOutcome.toWriteStatus()
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    // ── Write confirmation dialog ──
    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissSingleWrite() },
            title = { Text("${pending.label}?") },
            text = { Text(writeQuestionText(pending.draftLabel)) },
            confirmButton = {
                TextButton(onClick = { vm.confirmSingleWrite() }) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissSingleWrite() }) { Text("No") }
            }
        )
    }

    // ── UI ──
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .testTag("fuel-trim-page")
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header: title, what it is computed from, the write button
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.Top
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Fuel trim",
                    style = TqTheme.typography.headlineLarge, color = tq.text,
                    modifier = Modifier.testTag("fuel-trim-title")
                )
                val logCount = toolLogs?.logs?.size ?: 0
                Text(
                    "Relative fuel mass map (RKW), " + when (logCount) {
                        0 -> "no DS1 logs loaded"
                        1 -> "corrected from 1 DS1 log"
                        else -> "corrected from $logCount DS1 logs"
                    },
                    style = TqTheme.typography.bodyMedium, color = tq.text2,
                    modifier = Modifier.testTag("fuel-trim-subtitle")
                )
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TqPrimaryButton(
                    text = state.writeLabelText,
                    onClick = { vm.requestSingleWrite() },
                    enabled = state.canWrite && writeTarget.isWritable && state.changedCellCount != 0,
                    modifier = Modifier.testTag("fuel-trim-write")
                )
                // The line is always laid out: it applies only with a finished analysis, and one that came and
                // went with each log read moved the grid (#251). Empty, it still takes its line.
                val nothingToWrite = state.canWrite && state.changedCellCount == 0
                Text(
                    if (nothingToWrite) "Nothing to write" else "",
                    style = TqTheme.typography.bodySmall, color = tq.text3,
                    modifier = if (nothingToWrite) Modifier.testTag("fuel-trim-no-cells") else Modifier
                )
                WriteTargetNote(writeTarget)
                if (state.binReading) {
                    Text(
                        "Reading ${state.binFileName}; write waits until its maps are read",
                        style = TqTheme.typography.bodySmall, color = tq.text3,
                        modifier = Modifier.testTag("fuel-trim-bin-reading")
                    )
                }
                if (state.binLoaded && state.rereadPending) {
                    Text(WAITING_FOR_REREAD, style = TqTheme.typography.bodySmall, color = tq.text3)
                }
                WriteStatusLine(status = writeStatus, modifier = Modifier.testTag("fuel-trim-write-status"))
            }
        }

        // Map-switch warning banner
        AnimatedVisibility(visible = state.mapSwitchWarning != null) {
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
                        state.mapSwitchWarning ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }

        // The correction is computed against one revision: a refusal says which and why.
        val baseProblem = state.baseProblem
        val baseLabel = state.baseLabel
        if (baseProblem != null) {
            Text(
                baseProblem,
                style = TqTheme.typography.bodyMedium, color = tq.coral,
                modifier = Modifier.fillMaxWidth().testTag("fuel-trim-base-refused")
            )
        } else if (baseLabel != null) {
            // Shown before the read too: a line that appeared when the read ended pushed the grid down.
            Text(
                "Corrections are computed on $baseLabel, the map the car ran when these logs were taken.",
                style = TqTheme.typography.bodySmall, color = tq.text3,
                modifier = Modifier.testTag("fuel-trim-base")
            )
        }

        // The grid: R<n> | Draft | Change, with the inspector for the selected cell
        val gridData = state.gridData
        if (gridData != null && baseLabel != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TqSegmented(
                    options = FuelTrimView.entries,
                    selected = state.gridView,
                    onSelect = { vm.selectGridView(it) },
                    label = { view ->
                        when (view) {
                            FuelTrimView.PARENT -> baseLabel
                            FuelTrimView.DRAFT -> "Draft"
                            FuelTrimView.CHANGE -> "Change"
                        }
                    },
                    optionTag = { "fuel-trim-view-${it.name.lowercase()}" },
                    modifier = Modifier.testTag("fuel-trim-views")
                )
                FuelTrimLegend(gridData, state.gridView)
            }
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val gridContent: @Composable () -> Unit = {
                    FuelTrimGrid(
                        data = gridData,
                        view = state.gridView,
                        selected = state.selectedCell,
                        onSelect = { r, c -> vm.selectCell(r, c) }
                    )
                }
                val inspectorContent: @Composable (Modifier) -> Unit = { mod ->
                    Plate(modifier = mod.testTag("fuel-trim-inspector"), contentPadding = PaddingValues(16.dp)) {
                        FuelTrimInspectorBody(
                            cell = state.inspection,
                            parentLabel = baseLabel,
                            draftLabel = (writeTarget as? WriteTarget.ToDraft)?.label,
                            onKeep = { vm.keepSelectedCell() },
                            onUndoKeep = { vm.undoKeepSelectedCell() }
                        )
                    }
                }
                if (maxWidth >= 1260.dp) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                        Box(modifier = Modifier.weight(1f)) { gridContent() }
                        inspectorContent(Modifier.width(300.dp))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        gridContent()
                        inspectorContent(Modifier.fillMaxWidth())
                    }
                }
            }
        } else if (state.inputRkw == null && !state.binReading) {
            Text(
                "Not configured — select rk_w map in Setup",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        // Log Loading
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Load Log Files", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Reaction: ±${state.settings.trimThresholdPercent}% · " +
                            "min ${state.settings.minimumSamples} samples · " +
                            "outlier tolerance ±${state.settings.outlierTolerancePercent}%",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { showFilterSettings = !showFilterSettings }) {
                        Text(if (showFilterSettings) "Hide Settings" else "Analysis Settings")
                    }
                }
                if (!state.settings.includeWotWideband && state.displayedWotExcludedCount > 0 &&
                    (state.loadedLogData != null || state.showProgress)
                ) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().testTag("fuel-trim-wot-excluded-banner")
                    ) {
                        Text(
                            "${state.displayedWotExcludedCount} enriched / WOT sample(s) excluded (stoich closed-loop mode).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            enabled = state.loadedLogData != null,
                            modifier = Modifier.testTag("fuel-trim-enable-wot-quick"),
                            onClick = { vm.enableWotWidebandQuick() }
                        ) {
                            Text("Include WOT Wideband")
                        }
                    }
                }
                AnimatedVisibility(showFilterSettings) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                state.trimThresholdText,
                                { vm.updateTrimThresholdText(it) },
                                label = { Text("Reaction threshold (%)") },
                                modifier = Modifier.weight(1f).testTag("fuel-trim-threshold"),
                                singleLine = true
                            )
                            OutlinedTextField(
                                state.minimumSamplesText,
                                { vm.updateMinimumSamplesText(it) },
                                label = { Text("Minimum samples") },
                                modifier = Modifier.weight(1f).testTag("fuel-trim-minimum-samples"),
                                singleLine = true
                            )
                            OutlinedTextField(
                                state.outlierToleranceText,
                                { vm.updateOutlierToleranceText(it) },
                                label = { Text("Outlier tolerance (±%)") },
                                modifier = Modifier.weight(1f).testTag("fuel-trim-max-stddev"),
                                singleLine = true
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                state.maximumRpmChangeText,
                                { vm.updateMaximumRpmChangeText(it) },
                                label = { Text("Max RPM rate (RPM/s)") },
                                modifier = Modifier.weight(1f).testTag("fuel-trim-max-rpm-change"),
                                singleLine = true
                            )
                            OutlinedTextField(
                                state.lambdaDeviationText,
                                { vm.updateLambdaDeviationText(it) },
                                label = { Text("Max λ deviation") },
                                modifier = Modifier.weight(1f).testTag("fuel-trim-max-lambda-deviation"),
                                singleLine = true
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Checkbox(
                                    checked = state.settings.requireClosedLoopWhenAvailable,
                                    onCheckedChange = { vm.setRequireClosedLoopWhenAvailable(it) }
                                )
                                Text("Require closed loop when logged", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Checkbox(
                                checked = state.settings.includeWotWideband,
                                modifier = Modifier.testTag("fuel-trim-include-wot-wideband"),
                                onCheckedChange = { vm.setIncludeWotWideband(it) }
                            )
                            Text(
                                "Include WOT wideband (lamsoni_w / lamsbg_w residual during full-load enrichment)",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text(
                            "Outlier tolerance (±%) downweights individual samples farther than this from each cell's median — it does not cap correction size.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("fuel-trim-outlier-hint")
                        )
                        Button(
                            modifier = Modifier.testTag("fuel-trim-apply-settings"),
                            onClick = { vm.applySettingsFromInputs() }
                        ) {
                            Text("Apply Settings")
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    toolLogs?.let { ToolLogsBar(it, facts = null, modifier = Modifier.weight(1f)) }

                    if (state.trimResult != null) {
                        OutlinedButton(onClick = { vm.clearLogs() }) {
                            Text("Clear")
                        }
                    }
                }
                if (state.showProgress) {
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val detectedSwitches = state.diagnosticResult?.detectedMapSwitches.orEmpty()
                if (detectedSwitches.size > 1 || state.settings.targetMapSwitch != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Filter DS1 map switch:",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FilterChip(
                            selected = state.settings.targetMapSwitch == null,
                            modifier = Modifier.testTag("fuel-trim-switch-filter-all"),
                            onClick = { vm.selectMapSwitchFilter(null) },
                            label = { Text("All (${detectedSwitches.joinToString(",")})", style = MaterialTheme.typography.labelSmall) }
                        )
                        for (sw in detectedSwitches) {
                            FilterChip(
                                selected = state.settings.targetMapSwitch == sw,
                                modifier = Modifier.testTag("fuel-trim-switch-filter-$sw"),
                                onClick = { vm.selectMapSwitchFilter(sw) },
                                label = { Text("Map $sw", style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                }
                state.logStatus?.let {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        it,
                        modifier = Modifier.testTag("fuel-trim-status"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Results
        state.trimResult?.let { fuelTrimResult ->
            state.diagnosticResult?.let { diag ->
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            "Processed %,d samples (%,d filtered) | %d bins with data, %d rejected (insufficient effective samples)"
                                .format(java.util.Locale.ROOT, diag.totalSamplesProcessed, diag.samplesFilteredOut, diag.binsWithData, diag.binsRejected),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Column(modifier = Modifier.testTag("fuel-trim-filter-stats")) {
                            for (stat in diag.filterStats) {
                                val line = if (stat.channelPresent) {
                                    "${stat.label}: removed ${stat.samplesRemoved} samples" +
                                        (stat.channelUsed?.let { " ($it)" } ?: "")
                                } else {
                                    "${stat.label}: channel not logged — filter not applied"
                                }
                                Text(
                                    line,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                        if (diag.missingChannels.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                "Add to DS1 log config for full filtering: " +
                                    diag.missingChannels.joinToString(", "),
                                modifier = Modifier.testTag("fuel-trim-missing-channels"),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        val suspectCells = diag.diagnostics.sumOf { row ->
                            row.count { it.additiveAdaptationSuspect }
                        }
                        if (suspectCells > 0) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                "⚠ $suspectCells idle/low-load cell(s): additive adaptation not " +
                                    "logged — idle correction suspect",
                                modifier = Modifier.testTag("fuel-trim-ora-marks"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            // Average Trims Grid
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "Average Combined Fuel Trim (%)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val avgMap = fuelTrimResult.toAvgTrimsMap3d()
                    val avgHeight = ((avgMap.yAxis.size + 1) * 24 + 4).dp
                    Box(modifier = Modifier.fillMaxWidth().height(avgHeight)) {
                        MapTable(
                            map = avgMap,
                            editable = false,
                            testTagPrefix = "fuel-trim-average"
                        )
                    }
                }
            }

            // Diagnostics
            if (fuelTrimResult.warnings.isNotEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Diagnostics", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(8.dp))
                        for (warning in fuelTrimResult.warnings.take(20)) {
                            Text(
                                "• $warning",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (fuelTrimResult.warnings.size > 20) {
                            Text(
                                "... and ${fuelTrimResult.warnings.size - 20} more",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // ── Bulk Apply section ──
        if (state.availableRkwTables.size > 1 && state.diagnosticResult != null) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            "Bulk Apply to Multiple rk_w Tables",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        TextButton(onClick = { showBulkApply = !showBulkApply }) {
                            Text(if (showBulkApply) "Hide" else "Show (${state.availableRkwTables.size} tables)")
                        }
                    }

                    AnimatedVisibility(visible = showBulkApply) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Apply the same corrections to additional rk_w tables in this BIN. " +
                                    "On DS1 tunes, each fuel type / map switch / HO variant has its own table. " +
                                    "Every table is corrected from the revision the logs were taken on, so " +
                                    "applying the same logs again changes nothing.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(4.dp))
                            val hasSwitchSlots = state.availableRkwTables.any { it.metadata.isMapSwitch && it.metadata.mapSwitchIndex >= 0 }
                            Text("Selection Mode:", style = MaterialTheme.typography.labelMedium)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                FilterChip(
                                    selected = !state.selectActiveSwitchOnly,
                                    onClick = { vm.setSelectActiveSwitchOnly(false) },
                                    label = { Text("All rk_w tables", style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier.testTag("fuel-trim-select-mode-all")
                                )
                                if (hasSwitchSlots) {
                                    FilterChip(
                                        selected = state.selectActiveSwitchOnly,
                                        onClick = { vm.setSelectActiveSwitchOnly(true) },
                                        label = { Text("Active map switch only", style = MaterialTheme.typography.labelSmall) },
                                        modifier = Modifier.testTag("fuel-trim-select-mode-active-switch")
                                    )
                                }
                            }
                            if (hasSwitchSlots && state.selectActiveSwitchOnly) {
                                val detection = state.mapSwitchDetection
                                if (detection != null) {
                                    Text(
                                        "Active map switch: switch ${detection.index} (from log)" +
                                            if (detection.distinctIndices.size > 1) {
                                                " — ⚠ log contains switches " +
                                                    detection.distinctIndices.sorted().joinToString(", ")
                                            } else "",
                                        modifier = Modifier.testTag("fuel-trim-active-switch-source"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        OutlinedTextField(
                                            state.activeSwitchIndexText,
                                            { vm.updateActiveSwitchIndexText(it) },
                                            label = { Text("Map switch index") },
                                            modifier = Modifier.width(180.dp)
                                                .testTag("fuel-trim-active-switch-index"),
                                            singleLine = true
                                        )
                                        Text(
                                            "mapswitch not logged — enter the index manually",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(4.dp))
                            Text("Quick Select:", style = MaterialTheme.typography.labelMedium)

                            @Composable
                            fun QuickSelectButton(label: String, tableNames: Set<String>) {
                                FilterChip(
                                    selected = tableNames.isNotEmpty() && tableNames.all { it in state.selectedTables },
                                    onClick = { vm.toggleQuickSelect(tableNames) },
                                    label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                                )
                            }

                            val allTables = FuelTrimBulkApply.selectAll(state.availableRkwTables)
                            val gasTables = FuelTrimBulkApply.selectByFuelType(state.availableRkwTables, RkwTableMetadata.FuelType.GASOLINE)
                            val ethTables = FuelTrimBulkApply.selectByFuelType(state.availableRkwTables, RkwTableMetadata.FuelType.ETHANOL)
                            val switchTables = FuelTrimBulkApply.selectByMapSwitch(state.availableRkwTables, isMapSwitch = true)
                            val nativeTables = FuelTrimBulkApply.selectByMapSwitch(state.availableRkwTables, isMapSwitch = false)

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                QuickSelectButton("Select All", allTables)
                                if (gasTables.isNotEmpty()) {
                                    QuickSelectButton("All Gasoline", gasTables)
                                }
                                if (ethTables.isNotEmpty()) {
                                    QuickSelectButton("All Ethanol", ethTables)
                                }
                            }
                            if (switchTables.isNotEmpty() || nativeTables.isNotEmpty()) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    if (switchTables.isNotEmpty()) {
                                        QuickSelectButton("All MAP Switch", switchTables)
                                    }
                                    if (nativeTables.isNotEmpty()) {
                                        QuickSelectButton("All Native", nativeTables)
                                    }
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                for (ho in 1..3) {
                                    val hoTables = FuelTrimBulkApply.selectByHoVariant(state.availableRkwTables, ho)
                                    if (hoTables.isNotEmpty()) {
                                        QuickSelectButton("All HO$ho", hoTables)
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(4.dp))
                            val grouped = FuelTrimBulkApply.groupByFuelType(state.availableRkwTables)
                            for ((fuelType, tables) in grouped) {
                                val fuelLabel = when (fuelType) {
                                    RkwTableMetadata.FuelType.GASOLINE -> "Gasoline"
                                    RkwTableMetadata.FuelType.ETHANOL -> "Ethanol"
                                    RkwTableMetadata.FuelType.UNKNOWN -> "Unknown"
                                }
                                Text(fuelLabel, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                for (table in tables.sortedBy { it.metadata.mapSwitchIndex }) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(
                                            checked = table.metadata.tableName in state.selectedTables,
                                            onCheckedChange = { checked ->
                                                vm.toggleBulkTable(table.metadata.tableName, checked)
                                            },
                                            modifier = Modifier.testTag(
                                                "fuel-trim-bulk-select-${table.metadata.tableName}"
                                            )
                                        )
                                        Text(
                                            table.metadata.displayLabel,
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Button(
                                    onClick = { vm.executeBulkApply() },
                                    enabled = state.selectedTables.isNotEmpty() && state.binLoaded && !state.bulkApplyRunning &&
                                        writeTarget.isWritable && state.baseProblem == null && state.baseBin != null,
                                    modifier = Modifier.testTag("fuel-trim-bulk-apply")
                                ) {
                                    Text(
                                        "Apply to Selected (${state.selectedTables.size})" +
                                            ((writeTarget as? WriteTarget.ToDraft)?.let { " to ${it.label} draft" } ?: "")
                                    )
                                }
                                if (state.bulkApplyRunning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                }
                            }
                            state.bulkApplyProgress?.let {
                                SelectionContainer {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (it.startsWith("✓")) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.testTag("fuel-trim-bulk-status")
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
