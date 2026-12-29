package ui.screens.fueltrim

import ui.screens.dualinjection.shownRevisionLabel
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.contract.Med17LogFileContract
import di.rememberFuelTrimViewModel
import domain.model.fueltrim.CellReason
import domain.model.range.RangeQuantity
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapSwitchPicker
import ui.components.MapTable
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.rememberWriteTarget
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqViewPills
import ui.components.tq.spec
import ui.screens.dualinjection.DialogField
import ui.screens.dualinjection.MissingDefinitionPlate
import ui.screens.dualinjection.ToolDialog
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.MxtDimens
import ui.theme.TqTheme

private const val WAITING_FOR_REREAD = "Waiting for the BIN to re-read"

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * MED17 Fuel Trim: the proposed rk_w map, what the draft holds, the change and the samples behind each cell,
 * above the write band.
 *
 * Pure declarative Compose view backed by [FuelTrimViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FuelTrimScreen(
    viewModel: FuelTrimViewModel? = null,
    onOpenSetup: (() -> Unit)? = null,
) {
    val vm = viewModel ?: rememberFuelTrimViewModel()
    val state by vm.uiState.collectAsState()
    val colors = TqTheme.colors
    val scrollState = rememberScrollState()

    val toolLogs = rememberToolLogs(LogTool.FUEL_TRIM)
    val writeTarget = rememberWriteTarget()
    val logRevisions = remember(toolLogs) { toolLogs?.logs?.map { it.revision }?.toSet().orEmpty() }
    val logSignature = toolLogs?.signature
    val hasLogs = toolLogs?.logs?.isNotEmpty() == true
    val sameFuelRevisions = toolLogs?.sameFuelRevisions.orEmpty()
    val referenceRevision = toolLogs?.referenceRevision

    LaunchedEffect(
        toolLogs?.car?.id, logSignature, logRevisions, hasLogs, writeTarget, state.rkwPair != null,
        sameFuelRevisions, referenceRevision,
    ) {
        vm.syncToolContext(
            carId = toolLogs?.car?.id,
            logSignature = logSignature,
            logFiles = toolLogs?.files.orEmpty(),
            logRevisions = logRevisions,
            hasLogs = hasLogs,
            writeTarget = writeTarget,
            sameFuelRevisions = sameFuelRevisions,
            referenceRevision = referenceRevision,
        )
    }
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    var filterOpen by remember { mutableStateOf(false) }
    if (filterOpen) {
        FuelTrimFilterDialog(state = state, vm = vm, onDismiss = { filterOpen = false })
    }

    var writeTablesOpen by remember { mutableStateOf(false) }
    if (writeTablesOpen && state.writeNames.isNotEmpty()) {
        ToolDialog(title = "Tables to write", onDismiss = { writeTablesOpen = false }, tag = "fuel-trim-write-tables") {
            SelectionContainer {
                Column {
                    state.writeNames.forEach { name -> Text(name, style = TqTheme.typography.bodySmall) }
                }
            }
        }
    }

    PageWithWriteBand(
        modifier = Modifier.testTag("fuel-trim-page"),
        scrollState = scrollState,
        band = {
            Box(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp).testTag("fuel-trim-write-status"),
            ) {
                val tables = state.writeTableCount
                WriteBand(
                    title = "rk_w",
                    what = if (tables == 1) "1 table" else "$tables tables",
                    target = writeTarget,
                    onWrite = { vm.executeBulkApply(state.writeTarget) },
                    enabled = state.canWrite && state.hasChangeToWrite && tables > 0,
                    pending = state.binReading || state.rereadPending || state.bulkApplyRunning ||
                        state.showProgress || toolLogs?.readingFiles == true,
                    writeRefused = state.baseProblem != null || (state.binLoaded && state.rkwPair == null) ||
                        state.logStatus?.startsWith("Error: ") == true,
                    reason = WAITING_FOR_REREAD.takeIf { state.binLoaded && state.rereadPending },
                    status = state.writeOutcome.toWriteStatus(),
                    modifier = Modifier.testTag("fuel-trim-write-band"),
                    controls = {
                        state.loadAxisTheLogsRunPast?.let { AxisEndNote(it) }
                        state.constantNote?.let {
                            Text(it, style = TqTheme.typography.bodySmall, color = colors.warn)
                        }
                        state.writeNotes.forEach {
                            Text(it, style = TqTheme.typography.bodySmall, color = colors.warn, modifier = Modifier.testTag("fuel-trim-write-note"))
                        }
                        if (state.writeNames.isNotEmpty()) {
                            TqOutlineButton(
                                text = "View tables", onClick = { writeTablesOpen = true }, size = TqButtonSize.SMALL,
                                modifier = Modifier.testTag("fuel-trim-view-write-tables"),
                            )
                        }
                    },
                    options = {
                        ChangedCells(state)
                        if (state.bulkApplyRunning) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    },
                )
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val currentLabel = shownRevisionLabel(writeTarget)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                TqViewPills(
                    views = FuelTrimView.entries,
                    selected = state.gridView,
                    onSelect = vm::selectGridView,
                    label = { view ->
                        when (view) {
                            FuelTrimView.PROPOSED -> "Proposed"
                            FuelTrimView.CURRENT -> "In $currentLabel"
                            FuelTrimView.CHANGE -> "Change"
                            FuelTrimView.SAMPLES -> "Samples"
                        }
                    },
                    optionTag = { "fuel-trim-view-${it.tag}" },
                    modifier = Modifier.testTag("fuel-trim-views"),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Always laid out: it went with each log read, and the grid moved with it (#251).
                    TqOutlineButton(
                        text = "Clear",
                        onClick = { vm.clearLogs() },
                        enabled = state.trimResult != null,
                        size = TqButtonSize.SMALL,
                    )
                    toolLogs?.let { ToolLogsBar(it, facts = null) }
                }
            }

            state.baseProblem?.let {
                Text(
                    it,
                    style = TqTheme.typography.bodyMedium, color = colors.coral,
                    modifier = Modifier.fillMaxWidth().testTag("fuel-trim-base-refused"),
                )
            }

            FuelTrimAxisRows(state, vm)
            MapSwitchPicker(
                switches = state.switches,
                selected = state.selectedSwitches,
                all = state.allSwitches,
                onSelect = vm::selectMapSwitches,
                onAll = vm::setAllMapSwitches,
                allLabel = "All map switches",
            )

            // The grid stays above every line that comes and goes with a log read, so it does not move (#251).
            val gridData = state.gridData
            if (gridData != null) {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val gridContent: @Composable () -> Unit = {
                        Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (state.gridView == FuelTrimView.SAMPLES) {
                                        SamplesLegend(gridData, state.settings.trimThresholdPercent)
                                        TqOutlineButton(
                                            text = "Filter…",
                                            onClick = { filterOpen = true },
                                            size = TqButtonSize.SMALL,
                                            modifier = Modifier.testTag("fuel-trim-filter-open"),
                                        )
                                    } else {
                                        Text("rk_w", style = TqTheme.typography.titleMedium, color = colors.text)
                                        FuelTrimLegend(gridData, state.gridView)
                                    }
                                }
                                FuelTrimGrid(
                                    data = gridData,
                                    view = state.gridView,
                                    selected = state.selectedCell,
                                    onSelect = { r, c -> vm.selectCell(r, c) },
                                )
                            }
                        }
                    }
                    val inspectorContent: @Composable (Modifier) -> Unit = { mod ->
                        Plate(modifier = mod.testTag("fuel-trim-inspector"), contentPadding = PaddingValues(16.dp)) {
                            FuelTrimInspectorBody(
                                cell = state.inspection,
                                parentLabel = state.baseLabel ?: currentLabel,
                                draftLabel = (writeTarget as? data.project.draft.WriteTarget.ToDraft)?.label,
                                onKeep = { vm.keepSelectedCell() },
                                onUndoKeep = { vm.undoKeepSelectedCell() },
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
                MissingDefinitionPlate(mapName = "rk_w", onOpenSetup = onOpenSetup)
            }

            FuelTrimLogNotes(state, vm)

            if (state.gridView == FuelTrimView.SAMPLES) {
                FuelTrimAnalysisDetails(state)
            }
        }
    }
}

/** The file's fuel trim load axis ends below what the logs reached. */
private val FuelTrimUiState.loadAxisTheLogsRunPast: Double?
    get() {
        val top = rkwPair?.second?.xAxis?.lastOrNull() ?: return null
        val logged = loadedLogData?.get(Med17LogFileContract.Header.ENGINE_LOAD_HEADER).orEmpty()
        return top.takeIf { logged.any { it > top } }
    }

@Composable
private fun AxisEndNote(top: Double) {
    Text(
        "Load axis ends at ${CellReason.plain(top)} %",
        style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn,
        modifier = Modifier.testTag("fuel-trim-axis-end"),
    )
}

@Composable
private fun FuelTrimAxisRows(state: FuelTrimUiState, vm: FuelTrimViewModel) {
    if (state.axisRows.isEmpty()) return
    val colors = TqTheme.colors
    val typography = TqTheme.typography
    Plate(modifier = Modifier.fillMaxWidth().testTag("fuel-trim-axes")) {
        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space2)) {
            state.axisRows.forEachIndexed { index, row ->
                key(row.key) {
                    val load = row.key.quantity == RangeQuantity.LOAD
                    val label = if (load) "Load axis · %" else "RPM axis · rpm"
                    val id = if (load) "load" else "rpm"
                    val suffix = if (state.axisRows.take(index).none { it.key.quantity == row.key.quantity }) "" else "-$index"
                    val typed = row.values.indices.count { row.values[it] != row.proposed[it] }
                    Row(
                        modifier = Modifier.heightIn(min = TqButtonSize.SMALL.spec().height),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                    ) {
                        Text(label, style = typography.bodyMedium, color = colors.text)
                        if (typed > 0) {
                            Text("$typed by hand", style = typography.bodySmall, color = colors.warn)
                            TqOutlineButton(
                                "Reset", onClick = { vm.resetAxis(row.key) }, size = TqButtonSize.SMALL,
                                enabled = !state.bulkApplyRunning,
                                modifier = Modifier.testTag("fuel-trim-axis-reset-$id$suffix"),
                            )
                        }
                    }
                    val map = remember(row.values) { axisMap(row.values) }
                    MapTable(
                        map = map,
                        editable = !state.bulkApplyRunning,
                        onMapChanged = { vm.setAxisBreakpoints(row.key, it.zAxis.single().toList()) },
                        typed = { _, col -> row.values[col] != row.proposed[col] },
                        ringed = { _, col -> row.values[col] != row.key.original[col] },
                        testTagPrefix = "fuel-trim-axis-$id$suffix",
                        rowLabels = listOf(if (load) "%" else "rpm"),
                    )
                    row.problem?.let {
                        val message = it.substringAfter("': ").replaceFirstChar { c -> c.uppercaseChar() }
                        Text(message, style = typography.bodySmall, color = colors.warn)
                    }
                }
            }
            state.axisProblem?.let { Text(it, style = typography.bodySmall, color = colors.warn) }
        }
    }
}

/** How many cells of the shown table the write changes. */
@Composable
private fun ChangedCells(state: FuelTrimUiState) {
    if (!state.canWrite) return
    val cells = state.changedCellCount
    val (text, tag) = when {
        !state.hasChangeToWrite -> "Nothing to write" to "fuel-trim-no-cells"
        cells == null || cells == 0 -> return
        cells == 1 -> "1 cell changes" to "fuel-trim-changed-cells"
        else -> "$cells cells change" to "fuel-trim-changed-cells"
    }
    Text(text, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2, modifier = Modifier.testTag(tag))
}

/** What the last read and write said. */
@Composable
private fun FuelTrimLogNotes(state: FuelTrimUiState, vm: FuelTrimViewModel) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.binReading) {
            Text(
                "Reading ${state.binFileName}; write waits until its maps are read",
                style = type.bodySmall, color = colors.text3,
                modifier = Modifier.testTag("fuel-trim-bin-reading"),
            )
        }
        if (state.showProgress) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        state.logStatus?.let {
            Text(it, style = type.bodySmall, color = colors.text2, modifier = Modifier.testTag("fuel-trim-status"))
        }
        state.bulkApplyProgress?.let {
            SelectionContainer {
                Text(
                    it,
                    style = type.bodySmall,
                    color = if (it.startsWith("⚠")) colors.warn else colors.text2,
                    modifier = Modifier.testTag("fuel-trim-bulk-status"),
                )
            }
        }
        val lambda = state.loadedLogData?.get(Med17LogFileContract.Header.WIDE_BAND_O2_HEADER)
        if (state.settings.includeWotWideband && state.loadedLogData != null && lambda.orEmpty().none { it.isFinite() }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(StatusKind.Warn, size = 8.dp)
                Text("No wideband lambda in these logs", style = type.bodySmall, color = colors.text2)
            }
        }
        if (!state.settings.includeWotWideband && state.displayedWotExcludedCount > 0 &&
            (state.loadedLogData != null || state.showProgress)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().testTag("fuel-trim-wot-excluded-banner"),
            ) {
                Text(
                    "${state.displayedWotExcludedCount} enriched / WOT sample(s) excluded (stoich closed-loop mode).",
                    style = type.bodySmall, color = colors.text2,
                    modifier = Modifier.weight(1f),
                )
                TqOutlineButton(
                    text = "Include WOT Wideband",
                    onClick = { vm.enableWotWidebandQuick() },
                    enabled = state.loadedLogData != null,
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("fuel-trim-enable-wot-quick"),
                )
            }
        }
    }
}

@Composable
private fun SamplesLegend(data: FuelTrimGridData, thresholdPercent: Double) {
    val colors = TqTheme.colors

    @Composable
    fun Entry(label: String, category: SampleCategory) {
        val swatch = when (category) {
            SampleCategory.CORRECTED -> Modifier.background(colors.violet.copy(alpha = 0.6f))
            SampleCategory.WITHIN -> Modifier.background(colors.violetFill)
            SampleCategory.TOO_FEW -> Modifier.border(1.dp, colors.controlEdgeHover)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(12.dp).then(swatch))
            Text(
                "$label ${data.count(category)}",
                style = TqTheme.typography.bodySmall, color = colors.text2,
                modifier = Modifier.testTag("fuel-trim-samples-${category.name.lowercase()}"),
            )
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Entry("Corrected", SampleCategory.CORRECTED)
        Entry("Within ${CellReason.plain(thresholdPercent)} %", SampleCategory.WITHIN)
        Entry("Too few", SampleCategory.TOO_FEW)
    }
}

/** The settings that decide which log rows count and which cells are corrected. */
@Composable
private fun FuelTrimFilterDialog(state: FuelTrimUiState, vm: FuelTrimViewModel, onDismiss: () -> Unit) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    // Done keeps what was typed: a value left in a field would otherwise be dropped without a word.
    ToolDialog(title = "Filter", onDismiss = {
        vm.applySettingsFromInputs(onlyIfChanged = true) // one that cannot be read is named on the page
        onDismiss()
    }, tag = "fuel-trim-filter-dialog", maxWidth = 640.dp) {
        DialogField(
            "Fewest samples in a cell", state.minimumSamplesText, vm::updateMinimumSamplesText,
            Modifier.fillMaxWidth(), "fuel-trim-minimum-samples",
        )
        DialogField(
            "Leave cells within (%)", state.trimThresholdText, vm::updateTrimThresholdText,
            Modifier.fillMaxWidth(), "fuel-trim-threshold",
        )
        DialogField(
            "Outlier tolerance (±%, not a cap)", state.outlierToleranceText, vm::updateOutlierToleranceText,
            Modifier.fillMaxWidth(), "fuel-trim-max-stddev",
        )
        DialogField(
            "Max RPM rate (RPM/s)", state.maximumRpmChangeText, vm::updateMaximumRpmChangeText,
            Modifier.fillMaxWidth(), "fuel-trim-max-rpm-change",
        )
        DialogField(
            "Max λ deviation", state.lambdaDeviationText, vm::updateLambdaDeviationText,
            Modifier.fillMaxWidth(), "fuel-trim-max-lambda-deviation",
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.toggleable(state.settings.requireClosedLoopWhenAvailable, role = Role.Checkbox) { vm.setRequireClosedLoopWhenAvailable(it) },
        ) {
            Checkbox(checked = state.settings.requireClosedLoopWhenAvailable, onCheckedChange = null, modifier = Modifier.padding(12.dp))
            Text("Require closed loop when logged", style = type.bodySmall, color = colors.text)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.toggleable(state.settings.includeWotWideband, role = Role.Checkbox) { vm.setIncludeWotWideband(it) }
                .testTag("fuel-trim-include-wot-wideband"),
        ) {
            Checkbox(checked = state.settings.includeWotWideband, onCheckedChange = null, modifier = Modifier.padding(12.dp))
            Text("Include WOT wideband", style = type.bodySmall, color = colors.text)
        }
        state.settingsError?.let { Text(it, style = type.bodySmall, color = colors.coral) }
        TqOutlineButton(
            text = "Apply Settings",
            onClick = { vm.applySettingsFromInputs() },
            size = TqButtonSize.SMALL,
            modifier = Modifier.testTag("fuel-trim-apply-settings"),
        )
    }
}

/** What the analysis did with the log rows. */
@Composable
private fun FuelTrimAnalysisDetails(state: FuelTrimUiState) {
    val result = state.trimResult ?: return
    val diag = state.diagnosticResult ?: return
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Processed %,d samples (%,d filtered) | %d bins with data, %d rejected (insufficient effective samples)"
                    .format(java.util.Locale.ROOT, diag.totalSamplesProcessed, diag.samplesFilteredOut, diag.binsWithData, diag.binsRejected),
                style = type.bodySmall, color = colors.text2,
            )
            Column(modifier = Modifier.testTag("fuel-trim-filter-stats")) {
                for (stat in diag.filterStats) {
                    val line = if (stat.channelPresent) {
                        "${stat.label}: removed ${stat.samplesRemoved} samples" +
                            (stat.channelUsed?.let { " ($it)" } ?: "")
                    } else {
                        "${stat.label}: channel not logged — filter not applied"
                    }
                    Text(line, style = type.bodySmall, color = colors.text2)
                }
            }
            if (diag.missingChannels.isNotEmpty()) {
                Text(
                    "Add to DS1 log config for full filtering: " + diag.missingChannels.joinToString(", "),
                    style = type.bodySmall, color = colors.text,
                    modifier = Modifier.testTag("fuel-trim-missing-channels"),
                )
            }
            val suspectCells = diag.diagnostics.sumOf { row -> row.count { it.additiveAdaptationSuspect } }
            if (suspectCells > 0) {
                Text(
                    "⚠ $suspectCells idle/low-load cell(s): additive adaptation not logged — idle correction suspect",
                    style = type.bodySmall, color = colors.coral,
                    modifier = Modifier.testTag("fuel-trim-ora-marks"),
                )
            }
            for (warning in result.warnings.take(20)) {
                Text("• $warning", style = type.bodySmall, color = colors.text2)
            }
            if (result.warnings.size > 20) {
                Text("... and ${result.warnings.size - 20} more", style = type.bodySmall, color = colors.text2)
            }
            Text("Average Combined Fuel Trim (%)", style = type.titleMedium, color = colors.text)
            val averages = result.toAvgTrimsMap3d()
            Box(modifier = Modifier.fillMaxWidth().height(((averages.yAxis.size + 1) * 24 + 4).dp)) {
                MapTable(map = averages, editable = false, testTagPrefix = "fuel-trim-average")
            }
        }
    }
}
