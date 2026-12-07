package ui.screens.fueltrim

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import data.contract.Med17LogFileContract
import data.parser.bin.BinParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.TableDefinition
import data.preferences.MapPreference
import data.preferences.bin.BinFilePreferences
import data.preferences.fueltrim.FuelTrimPreferences
import data.preferences.rkw.RkwPreferences
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.fueltrim.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.BinWriteStatus
import ui.components.LocalFileChooser
import ui.components.MapTable
import ui.components.WriteStatusLine
import ui.components.binWriteStatusOf
import data.project.draft.Drafts
import androidx.compose.foundation.text.selection.SelectionContainer
import java.io.ByteArrayInputStream
import java.io.File
import java.text.DecimalFormat
import ui.components.WriteTargetNote
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import data.project.draft.WriteTarget
import ui.theme.TqColors
import ui.theme.TqTheme

private val diagFormatter = DecimalFormat("#.#")

private const val WAITING_FOR_REREAD = "Waiting for the BIN to re-read"

private fun findMap(
    mapList: List<Pair<TableDefinition, Map3d>>,
    pref: MapPreference
): Pair<TableDefinition, Map3d>? {
    val selected = pref.getSelectedMap()
    return if (selected != null) {
        mapList.find {
            it.first.tableName == selected.first.tableName &&
                it.first.tableDescription == selected.first.tableDescription &&
                it.first.zAxis.unit == selected.first.zAxis.unit
        }
    } else null
}

/**
 * MED17 fuel trim analysis screen.
 *
 * Workflow: load rk_w map from BIN (input) → load fuel trim logs → compute
 * corrections → apply to rk_w → show corrected map (output) → write to BIN.
 */
@Composable
fun FuelTrimScreen(preloadedLogFiles: List<java.io.File>? = null) {
    val tq = TqTheme.colors
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val fileChooser = LocalFileChooser.current

    // ── Map state ──
    val mapList by BinParser.mapList.collectAsState()
    var mapVersion by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { RkwPreferences.mapChanged.collect { mapVersion++ } }

    val rkwPair = remember(mapList, mapVersion) { findMap(mapList, RkwPreferences) }
    val inputRkw = rkwPair?.second

    // ── Parse rk_w table metadata for display ──
    val rkwMetadata: RkwTableMetadata? = remember(rkwPair) {
        rkwPair?.first?.let { def ->
            RkwTableMetadata.parse(def.tableName, def.tableDescription)
        }
    }

    // ── Map-switch warning: detect native rk_w selection when MAP variants exist ──
    val mapSwitchWarning: String? = remember(mapList, mapVersion) {
        val mapSwitchRkwTables = mapList.filter { (def, _) ->
            FuelTrimAnalyzer.isRkwTable(def.tableDescription) &&
                FuelTrimAnalyzer.isMapSwitchTable(def.tableDescription)
        }
        when {
            mapSwitchRkwTables.isEmpty() -> null
            rkwPair == null -> {
                val suggested = mapSwitchRkwTables.firstOrNull { (def, _) ->
                    def.tableDescription.contains("Gasoline 0", ignoreCase = true)
                } ?: mapSwitchRkwTables.first()
                "No rk_w table configured. ${mapSwitchRkwTables.size} map-switch variant(s) detected " +
                    "in this BIN. On DS1 tunes, map-switch tables overwrite native ones — select a " +
                    "map-switch variant (e.g. \"${suggested.first.tableName}\") in Configuration."
            }
            !FuelTrimAnalyzer.isMapSwitchTable(rkwPair.first.tableDescription) -> {
                "You've selected the native rk_w table. On DS1 tunes, map-switch tables overwrite " +
                    "native ones, so editing this table may have no effect. Consider selecting " +
                    "a map-switch variant instead (${mapSwitchRkwTables.size} available)."
            }
            else -> null
        }
    }

    // ── Log analysis state ──
    var trimResult by remember { mutableStateOf<FuelTrimResult?>(null) }
    var diagnosticResult by remember { mutableStateOf<FuelTrimDiagnosticResult?>(null) }
    var logStatus by remember { mutableStateOf<String?>(null) }
    var showProgress by remember { mutableStateOf(false) }
    var loadedLogData by remember {
        mutableStateOf<Map<Med17LogFileContract.Header, List<Double>>?>(null)
    }

    var fuelTrimSettings by remember { mutableStateOf(FuelTrimPreferences.load()) }
    var showFilterSettings by remember { mutableStateOf(false) }
    var trimThresholdText by remember { mutableStateOf(fuelTrimSettings.trimThresholdPercent.toString()) }
    var minimumSamplesText by remember { mutableStateOf(fuelTrimSettings.minimumSamples.toString()) }
    var outlierToleranceText by remember { mutableStateOf(fuelTrimSettings.outlierTolerancePercent.toString()) }
    var maximumRpmChangeText by remember { mutableStateOf(fuelTrimSettings.maximumRpmChangePerSecond.toString()) }
    var lambdaDeviationText by remember { mutableStateOf(fuelTrimSettings.maximumLambdaDeviation.toString()) }

    fun settingsFromInputs(): FuelTrimSettings = FuelTrimSettings(
        trimThresholdPercent = trimThresholdText.toDouble(),
        minimumSamples = minimumSamplesText.toInt(),
        outlierTolerancePercent = outlierToleranceText.toDouble(),
        maximumRpmChangePerSecond = maximumRpmChangeText.toDouble(),
        requireClosedLoopWhenAvailable = fuelTrimSettings.requireClosedLoopWhenAvailable,
        maximumLambdaDeviation = lambdaDeviationText.toDouble()
    )

    fun analyzeLoadedData(
        logData: Map<Med17LogFileContract.Header, List<Double>>,
        settings: FuelTrimSettings
    ): FuelTrimDiagnosticResult {
        val rpmBins = inputRkw?.yAxis?.map { it }?.toDoubleArray()
            ?: FuelTrimAnalyzer.DEFAULT_RPM_BINS
        val loadBins = inputRkw?.xAxis?.map { it }?.toDoubleArray()
            ?: FuelTrimAnalyzer.DEFAULT_LOAD_BINS
        return FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = logData,
            rpmBins = rpmBins,
            loadBins = loadBins,
            settings = settings
        )
    }

    fun analysisStatus(
        prefix: String,
        result: FuelTrimDiagnosticResult,
        settings: FuelTrimSettings
    ): String {
        val correctionBins = result.corrections.sumOf { row -> row.count { it != 0.0 } }
        return when {
            correctionBins > 0 -> "$prefix — $correctionBins bins with corrections"
            result.binsWithData == 0 ->
                "$prefix — no usable steady-state trim samples; review the analysis settings"
            result.binsRejected >= result.binsWithData ->
                "$prefix — all ${result.binsWithData} populated bins were rejected; review the minimum sample limit"
            else ->
                "$prefix — no accepted bins exceeded ±${settings.trimThresholdPercent}%"
        }
    }

    // ── Output: corrections applied to the input rk_w map ──
    val outputRkw: Map3d? = remember(inputRkw, trimResult) {
        if (inputRkw == null || trimResult == null) return@remember null
        val corrections = trimResult!!.toCorrectionsMap3d()
        val output = Map3d(inputRkw)
        for (r in output.zAxis.indices) {
            val rpmVal = if (r < output.yAxis.size) output.yAxis[r] else 0.0
            for (c in output.zAxis[r].indices) {
                val loadVal = if (c < output.xAxis.size) output.xAxis[c] else 0.0
                val correctionPct = corrections.lookup(loadVal, rpmVal)
                // rk_w is a multiplicative factor around 1.0.
                // correction is in %, so +5 means "5% more fuel needed".
                // Apply: new_factor = old_factor * (1 + correction/100)
                output.zAxis[r][c] = inputRkw.zAxis[r][c] * (1.0 + correctionPct / 100.0)
            }
        }
        output
    }

    // ── Write state ──
    val binFile by BinFilePreferences.file.collectAsState()
    val binLoaded = binFile.exists() && binFile.isFile
    // The output is computed from the map list, which is behind the BIN from a
    // committed write until the app has re-read it. Writing it then would take
    // that write back.
    val commits by BinWriter.commitCount.collectAsState()
    val readCommit by BinParser.readCommit.collectAsState()
    val rereadPending = readCommit < commits
    val canWrite = binLoaded && rkwPair != null && outputRkw != null && !rereadPending
    val writeTarget = rememberWriteTarget()
    // The cells the write would change: the proposed z is encoded as a write encodes it and
    // compared with the draft BIN's bytes now (re-counted after every committed write).
    val changedCells: Result<Int>? = remember(outputRkw, rkwPair, writeTarget, commits) {
        val def = rkwPair?.first
        val draft = (writeTarget as? WriteTarget.ToDraft)?.draft
        if (def == null || outputRkw == null || draft == null) null
        else runCatching {
            BinWriter.changedCellCount(draft.binFile, def, Map3d(emptyArray(), emptyArray(), outputRkw.zAxis))
        }
    }
    val cellCount: Int? = changedCells?.getOrNull()
    val writeLabelText = when {
        writeTarget !is WriteTarget.ToDraft -> writeTarget.writeLabel("rk_w")
        cellCount == null -> "Write rk_w to ${writeTarget.label} draft"
        cellCount == 1 -> "Write 1 cell to ${writeTarget.label} draft"
        else -> "Write $cellCount cells to ${writeTarget.label} draft"
    }
    var showWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }

    // ── Per-cell diagnostics state ──
    var selectedDiagCell by remember { mutableStateOf<FuelTrimCellDiagnostic?>(null) }

    // Auto-load log data when preloadedLogFiles is provided (screenshot harness)
    LaunchedEffect(preloadedLogFiles, inputRkw) {
        if (preloadedLogFiles != null && preloadedLogFiles.isNotEmpty()) {
            showProgress = true
            loadedLogData = null
            trimResult = null
            diagnosticResult = null
            selectedDiagCell = null
            withContext(Dispatchers.IO) {
                try {
                    val parser = Med17LogParser()
                    val parsedLogs = preloadedLogFiles.map { file ->
                        parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, file)
                    }
                    val allLogData = FuelTrimAnalyzer.mergeAlignedLogs(parsedLogs)
                    val diagResult = analyzeLoadedData(allLogData, fuelTrimSettings)
                    val analyzed = diagResult.toFuelTrimResult()
                    withContext(Dispatchers.Main) {
                        loadedLogData = allLogData
                        trimResult = analyzed
                        diagnosticResult = diagResult
                        logStatus = analysisStatus(
                            "✓ Loaded ${preloadedLogFiles.size} file(s)",
                            diagResult,
                            fuelTrimSettings
                        )
                        showProgress = false
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        loadedLogData = null
                        trimResult = null
                        diagnosticResult = null
                        selectedDiagCell = null
                        logStatus = "Error: ${e.message}"
                        showProgress = false
                    }
                }
            }
        }
    }

    // ── Bulk apply state ──
    var showBulkApply by remember { mutableStateOf(false) }
    val availableRkwTables: List<RkwTableWithData> = remember(mapList) {
        FuelTrimBulkApply.enumerateRkwTables(mapList)
    }
    var selectedTables by remember { mutableStateOf<Set<String>>(emptySet()) }
    var bulkApplyProgress by remember { mutableStateOf<String?>(null) }
    var bulkApplyRunning by remember { mutableStateOf(false) }

    // Bug #6: the tuner runs the same values on both fuels, all map switches and
    // HO1-3 — "apply to every rk_w table" is the default selection.
    var selectActiveSwitchOnly by remember { mutableStateOf(false) }
    var activeSwitchIndexText by remember { mutableStateOf("") }
    val mapSwitchDetection = remember(loadedLogData) {
        loadedLogData?.let { FuelTrimAnalyzer.detectActiveMapSwitchDetailed(it) }
    }
    LaunchedEffect(availableRkwTables) {
        if (selectedTables.isEmpty() && availableRkwTables.size > 1) {
            selectedTables = FuelTrimBulkApply.selectAll(availableRkwTables)
        }
    }
    fun applySelectionMode() {
        selectedTables = if (!selectActiveSwitchOnly) {
            FuelTrimBulkApply.selectAll(availableRkwTables)
        } else {
            val index = mapSwitchDetection?.index ?: activeSwitchIndexText.toIntOrNull()
            if (index != null) {
                FuelTrimBulkApply.selectByMapSwitchIndex(availableRkwTables, index)
            } else {
                emptySet()
            }
        }
    }
    // "Active map switch only" follows the loaded log: re-run the selection when
    // another log brings another detected switch, or the table list changes.
    // Declared after the default select-all effect: on a table-list change both
    // run in declaration order, so the mode's selection (possibly empty) wins.
    LaunchedEffect(mapSwitchDetection?.index, availableRkwTables) {
        if (selectActiveSwitchOnly) applySelectionMode()
    }

    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    // ── Write dialog ──
    if (showWriteConfirmation) {
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text("$writeLabelText?") },
            text = { Text("Are you sure you want to write rk_w corrections to the binary?") },
            confirmButton = {
                TextButton(onClick = {
                    showWriteConfirmation = false
                    val tableDef = rkwPair?.first
                    // A write can commit while this question is on screen.
                    if (BinParser.readCommit.value < BinWriter.commitCount.value) {
                        writeStatus = BinWriteStatus.Error(
                            "$WAITING_FOR_REREAD. Nothing was written; click Write rk_w again " +
                                "once the table has refreshed."
                        )
                    } else if (outputRkw != null && tableDef != null) {
                        writeStatus = binWriteStatusToDraft { draftBin ->
                            // Trims only change z — write z ONLY. Never re-write the
                            // x/y axes read from the bin: it's pointless for a trim,
                            // and it would faithfully re-persist axis damage from bins
                            // written by pre-2.1.3 versions (zeroed load axes).
                            val zOnly = Map3d(emptyArray(), emptyArray(), outputRkw.zAxis)
                            BinWriter.write(draftBin, tableDef, zOnly)
                        }
                    }
                }) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) { Text("No") }
            }
        )
    }

    // ── UI ──
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Description
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Fuel Trim Analysis (STFT / LTFT)", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Load MED17 logs containing fuel trim data (frm_w / fra_w / longft1_w) to " +
                        "analyze per-bin average trims across the rk_w grid. Corrections are applied " +
                        "to the rk_w map (Rel fuel mass fac) and can be written back to the binary. " +
                        "Positive correction = add fuel, negative = remove fuel.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Map-switch warning banner
        AnimatedVisibility(visible = mapSwitchWarning != null) {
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
                        mapSwitchWarning ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }

        // Input rk_w table
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    "Input: Current rk_w (Rel Fuel Mass Factor)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                if (rkwMetadata != null) {
                    Text(
                        rkwMetadata.displayLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                if (inputRkw != null) {
                    val tableHeight = ((inputRkw.yAxis.size + 1) * 24 + 4).dp
                    Box(modifier = Modifier.fillMaxWidth().height(tableHeight)) {
                        MapTable(
                            map = inputRkw,
                            editable = false,
                            testTagPrefix = "fuel-trim-input"
                        )
                    }
                } else {
                    Text(
                        "Not configured — select rk_w map in Configuration",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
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
                        "Reaction: ±${fuelTrimSettings.trimThresholdPercent}% · " +
                            "min ${fuelTrimSettings.minimumSamples} samples · " +
                            "outlier tolerance ±${fuelTrimSettings.outlierTolerancePercent}%",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { showFilterSettings = !showFilterSettings }) {
                        Text(if (showFilterSettings) "Hide Settings" else "Analysis Settings")
                    }
                }
                AnimatedVisibility(showFilterSettings) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                trimThresholdText,
                                { trimThresholdText = it },
                                label = { Text("Reaction threshold (%)") },
                                modifier = Modifier.weight(1f).testTag("fuel-trim-threshold"),
                                singleLine = true
                            )
                            OutlinedTextField(
                                minimumSamplesText,
                                { minimumSamplesText = it },
                                label = { Text("Minimum samples") },
                                modifier = Modifier.weight(1f).testTag("fuel-trim-minimum-samples"),
                                singleLine = true
                            )
                            OutlinedTextField(
                                outlierToleranceText,
                                { outlierToleranceText = it },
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
                                maximumRpmChangeText,
                                { maximumRpmChangeText = it },
                                label = { Text("Max RPM rate (RPM/s)") },
                                modifier = Modifier.weight(1f).testTag("fuel-trim-max-rpm-change"),
                                singleLine = true
                            )
                            OutlinedTextField(
                                lambdaDeviationText,
                                { lambdaDeviationText = it },
                                label = { Text("Max λ deviation") },
                                modifier = Modifier.weight(1f).testTag("fuel-trim-max-lambda-deviation"),
                                singleLine = true
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Checkbox(
                                    checked = fuelTrimSettings.requireClosedLoopWhenAvailable,
                                    onCheckedChange = {
                                        fuelTrimSettings = fuelTrimSettings.copy(
                                            requireClosedLoopWhenAvailable = it
                                        )
                                    }
                                )
                                Text("Require closed loop when logged", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Button(
                            modifier = Modifier.testTag("fuel-trim-apply-settings"),
                            onClick = {
                            try {
                                val updated = settingsFromInputs()
                                fuelTrimSettings = updated
                                FuelTrimPreferences.save(updated)
                                loadedLogData?.let { data ->
                                    val diagResult = analyzeLoadedData(data, updated)
                                    diagnosticResult = diagResult
                                    trimResult = diagResult.toFuelTrimResult()
                                    logStatus = analysisStatus("Reanalyzed", diagResult, updated)
                                }
                            } catch (e: Exception) {
                                logStatus = "Settings error: ${e.message}"
                            }
                            }
                        ) {
                            Text("Apply Settings")
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = {
                        val files = fileChooser.openMultiple("Select MED17 Fuel Trim Log")
                        if (files.isNotEmpty()) {
                            showProgress = true
                            logStatus = "Loading ${files.size} file(s)..."
                            loadedLogData = null
                            trimResult = null
                            diagnosticResult = null
                            selectedDiagCell = null
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    try {
                                        val parser = Med17LogParser()
                                        val parsedLogs = files.map { file ->
                                            parser.parseLogFile(
                                                Med17LogParser.LogType.FUEL_TRIM, file
                                            )
                                        }
                                        val allLogData = FuelTrimAnalyzer.mergeAlignedLogs(parsedLogs)
                                        val diagResult = analyzeLoadedData(allLogData, fuelTrimSettings)
                                        val analyzed = diagResult.toFuelTrimResult()
                                        withContext(Dispatchers.Main) {
                                            loadedLogData = allLogData
                                            trimResult = analyzed
                                            diagnosticResult = diagResult
                                            logStatus = analysisStatus(
                                                "✓ Loaded ${files.size} file(s)",
                                                diagResult,
                                                fuelTrimSettings
                                            )
                                            showProgress = false
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            loadedLogData = null
                                            trimResult = null
                                            diagnosticResult = null
                                            selectedDiagCell = null
                                            logStatus = "Error: ${e.message}"
                                            showProgress = false
                                        }
                                    }
                                }
                            }
                        }
                    }) {
                        Text("Load Fuel Trim Logs")
                    }

                    if (trimResult != null) {
                        OutlinedButton(onClick = {
                            trimResult = null
                            diagnosticResult = null
                            loadedLogData = null
                            selectedDiagCell = null
                            logStatus = "Cleared"
                        }) {
                            Text("Clear")
                        }
                    }
                }
                if (showProgress) {
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                logStatus?.let {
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
        trimResult?.let { fuelTrimResult ->
            // Diagnostic summary banner
            diagnosticResult?.let { diag ->
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            "Processed %,d samples (%,d filtered) | %d bins with data, %d rejected (insufficient effective samples)"
                                .format(diag.totalSamplesProcessed, diag.samplesFilteredOut, diag.binsWithData, diag.binsRejected),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        // Bug #6: per-filter breakdown — a filter whose channel is
                        // absent from the log is explicitly reported as not applied.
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

            // Output: corrected rk_w with diagnostic cell coloring
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "Output: Corrected rk_w",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    if (outputRkw != null) {
                        val outHeight = ((outputRkw.yAxis.size + 1) * 24 + 4).dp
                        val colorProvider: ((Int, Int) -> Color?)? = diagnosticResult?.let { diag ->
                            { rowIdx: Int, colIdx: Int ->
                                cellDiagnosticColor(diag, outputRkw, rowIdx, colIdx, tq)
                            }
                        }
                        Box(modifier = Modifier.fillMaxWidth().height(outHeight)) {
                            MapTable(
                                map = outputRkw,
                                editable = false,
                                testTagPrefix = "fuel-trim-output",
                                cellColorProvider = colorProvider,
                                onCellSelected = { rowIdx, colIdx ->
                                    diagnosticResult?.let { diag ->
                                        val rpmVal = if (rowIdx < outputRkw.yAxis.size) outputRkw.yAxis[rowIdx] else return@let
                                        val loadVal = if (colIdx < outputRkw.xAxis.size) outputRkw.xAxis[colIdx] else return@let
                                        val rIdx = FuelTrimAnalyzer.nearestBinIndex(rpmVal, diag.rpmBins)
                                        val lIdx = FuelTrimAnalyzer.nearestBinIndex(loadVal, diag.loadBins)
                                        selectedDiagCell = diag.diagnostics[rIdx][lIdx]
                                    }
                                }
                            )
                        }

                        // Per-cell diagnostics panel
                        selectedDiagCell?.let { cell ->
                            Spacer(modifier = Modifier.height(8.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        "Cell: ${diagFormatter.format(cell.rpmBin)} RPM \u00d7 ${diagFormatter.format(cell.loadBin)}% load",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        "Samples: ${cell.sampleCount} · effective weight: " +
                                            diagFormatter.format(cell.effectiveSampleWeight),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Text(
                                        "Mean trim: %+.1f%%".format(cell.meanTrimPercent),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Text(
                                        "Std deviation: \u00b1${diagFormatter.format(cell.stdDevPercent)}%",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    if (cell.additiveAdaptationSuspect) {
                                        Text(
                                            "⚠ additive adaptation not logged — idle correction suspect",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                    if (cell.outlierDownweightedCount > 0) {
                                        Text(
                                            "Outliers down-weighted: ${cell.outlierDownweightedCount}",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                    if (cell.rejected) {
                                        Text(
                                            "\u26a0 ${cell.rejectReason ?: "Rejected"}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    } else if (cell.correctionApplied != 0.0) {
                                        Text(
                                            "Correction: %+.1f%%".format(cell.correctionApplied),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TqTheme.colors.lime
                                        )
                                    } else {
                                        Text(
                                            "Within threshold \u2014 no correction",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    } else if (inputRkw == null) {
                        Text(
                            "Configure rk_w map to see corrected output",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            "All trims within threshold — no corrections needed",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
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

        // Write button + status
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { showWriteConfirmation = true },
                enabled = canWrite && writeTarget.isWritable && cellCount != 0,
                modifier = Modifier.testTag("fuel-trim-write")
            ) {
                Text(writeLabelText)
            }
            if (canWrite && cellCount == 0) {
                Text(
                    "No cells change",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("fuel-trim-no-cells")
                )
            }
            WriteTargetNote(writeTarget)
            if (binLoaded && rereadPending) {
                Text(
                    WAITING_FOR_REREAD,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            WriteStatusLine(
                status = writeStatus,
                modifier = Modifier.testTag("fuel-trim-write-status")
            )
        }

        // ── Bulk Apply section ──
        if (availableRkwTables.size > 1 && diagnosticResult != null) {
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
                            Text(if (showBulkApply) "Hide" else "Show (${availableRkwTables.size} tables)")
                        }
                    }

                    AnimatedVisibility(visible = showBulkApply) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Apply the same corrections to additional rk_w tables in this BIN. " +
                                    "On DS1 tunes, each fuel type / map switch / HO variant has its own table.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            // Bug #6: selection modes — all rk_w tables (default) or
                            // the active map switch only (from the log's mapswitch
                            // channel, else a user-picked index).
                            Spacer(modifier = Modifier.height(4.dp))
                            Text("Selection Mode:", style = MaterialTheme.typography.labelMedium)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                FilterChip(
                                    selected = !selectActiveSwitchOnly,
                                    onClick = {
                                        selectActiveSwitchOnly = false
                                        applySelectionMode()
                                    },
                                    label = { Text("All rk_w tables", style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier.testTag("fuel-trim-select-mode-all")
                                )
                                FilterChip(
                                    selected = selectActiveSwitchOnly,
                                    onClick = {
                                        selectActiveSwitchOnly = true
                                        applySelectionMode()
                                    },
                                    label = { Text("Active map switch only", style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier.testTag("fuel-trim-select-mode-active-switch")
                                )
                            }
                            if (selectActiveSwitchOnly) {
                                if (mapSwitchDetection != null) {
                                    Text(
                                        "Active map switch: switch ${mapSwitchDetection.index} (from log)" +
                                            if (mapSwitchDetection.distinctIndices.size > 1) {
                                                " — ⚠ log contains switches " +
                                                    mapSwitchDetection.distinctIndices.sorted().joinToString(", ")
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
                                            activeSwitchIndexText,
                                            {
                                                activeSwitchIndexText = it
                                                applySelectionMode()
                                            },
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
                                    selected = tableNames.isNotEmpty() && tableNames.all { it in selectedTables },
                                    onClick = {
                                        selectedTables = if (tableNames.all { it in selectedTables }) {
                                            selectedTables - tableNames
                                        } else {
                                            selectedTables + tableNames
                                        }
                                    },
                                    label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                                )
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                QuickSelectButton("Select All", FuelTrimBulkApply.selectAll(availableRkwTables))
                                QuickSelectButton("All Gasoline",
                                    FuelTrimBulkApply.selectByFuelType(availableRkwTables, RkwTableMetadata.FuelType.GASOLINE))
                                QuickSelectButton("All Ethanol",
                                    FuelTrimBulkApply.selectByFuelType(availableRkwTables, RkwTableMetadata.FuelType.ETHANOL))
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                QuickSelectButton("All MAP Switch",
                                    FuelTrimBulkApply.selectByMapSwitch(availableRkwTables, isMapSwitch = true))
                                QuickSelectButton("All Native",
                                    FuelTrimBulkApply.selectByMapSwitch(availableRkwTables, isMapSwitch = false))
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                for (ho in 1..3) {
                                    val hoTables = FuelTrimBulkApply.selectByHoVariant(availableRkwTables, ho)
                                    if (hoTables.isNotEmpty()) {
                                        QuickSelectButton("All HO$ho", hoTables)
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(4.dp))
                            val grouped = FuelTrimBulkApply.groupByFuelType(availableRkwTables)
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
                                            checked = table.metadata.tableName in selectedTables,
                                            onCheckedChange = { checked ->
                                                selectedTables = if (checked) {
                                                    selectedTables + table.metadata.tableName
                                                } else {
                                                    selectedTables - table.metadata.tableName
                                                }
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
                                    onClick = {
                                        val diag = diagnosticResult ?: return@Button
                                        val selected = availableRkwTables.filter { it.metadata.tableName in selectedTables }
                                        if (selected.isEmpty()) return@Button
                                        // The target is read again now: it may have changed since the button was enabled.
                                        val target = Drafts.resolveWriteTarget()
                                        if (target !is WriteTarget.ToDraft) {
                                            bulkApplyProgress = "⚠ " + (target as WriteTarget.Refused).reason
                                            return@Button
                                        }
                                        val draftBin = target.draft.binFile
                                        bulkApplyRunning = true
                                        bulkApplyProgress = "Applying to ${selected.size} table(s)..."
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                var successCount = 0
                                                val failures = mutableListOf<String>()
                                                // Correct what the BIN holds now: mapList is re-read in
                                                // the background after every write and can still show
                                                // the contents from before the previous apply.
                                                val onDisk = runCatching {
                                                    BinParser.parseToList(
                                                        ByteArrayInputStream(draftBin.readBytes()),
                                                        selected.map { it.tableDefinition }
                                                    )
                                                }
                                                for ((index, table) in selected.withIndex()) {
                                                    try {
                                                        // A table the file no longer holds goes to the
                                                        // writer as shown, which refuses it and says why.
                                                        val current = onDisk.getOrThrow()[index].second
                                                            .takeIf { it.zAxis.isNotEmpty() } ?: table.map
                                                        val corrected = FuelTrimBulkApply.applyCorrections(
                                                            current,
                                                            diag.corrections, diag.rpmBins, diag.loadBins
                                                        )
                                                        // Trims only change z — write z ONLY, never the axes
                                                        // (see the single-write path for rationale).
                                                        val zOnly = Map3d(emptyArray(), emptyArray(), corrected.zAxis)
                                                        BinWriter.write(
                                                            draftBin,
                                                            table.tableDefinition,
                                                            zOnly
                                                        )
                                                        successCount++
                                                    } catch (e: Exception) {
                                                        e.printStackTrace()
                                                        failures.add(
                                                            "${table.metadata.displayLabel}: ${e.message ?: e.javaClass.simpleName}"
                                                        )
                                                    }
                                                }
                                                withContext(Dispatchers.Main) {
                                                    // Bug #15: list EVERY failed table with its
                                                    // reason — never truncate to the first three.
                                                    bulkApplyProgress = if (failures.isEmpty()) {
                                                        "✓ Applied corrections to $successCount table(s)"
                                                    } else {
                                                        "⚠ $successCount succeeded, ${failures.size} failed:\n" +
                                                            failures.joinToString("\n") { "• $it" }
                                                    }
                                                    bulkApplyRunning = false
                                                }
                                            }
                                        }
                                    },
                                    enabled = selectedTables.isNotEmpty() && binLoaded && !bulkApplyRunning &&
                                        writeTarget.isWritable,
                                    modifier = Modifier.testTag("fuel-trim-bulk-apply")
                                ) {
                                    Text(
                                        "Apply to Selected (${selectedTables.size})" +
                                            ((writeTarget as? WriteTarget.ToDraft)?.let { " to ${it.label} draft" } ?: "")
                                    )
                                }
                                if (bulkApplyRunning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                }
                            }
                            bulkApplyProgress?.let {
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

/**
 * Map a diagnostic result cell to a background colour for the corrected rk_w MapTable.
 *
 * - **Green** (0x4000C853): correction applied, low std_dev
 * - **Yellow** (0x40FFD600): correction applied, moderate std_dev (> 3%)
 * - **Red** (0x40FF1744): bin rejected (high std_dev or insufficient samples)
 * - **null**: no data — default MapTable colouring
 */
private fun cellDiagnosticColor(
    diag: FuelTrimDiagnosticResult,
    outputRkw: Map3d,
    rowIdx: Int,
    colIdx: Int,
    tq: TqColors,
): Color? {
    val rpmVal = if (rowIdx < outputRkw.yAxis.size) outputRkw.yAxis[rowIdx] else return null
    val loadVal = if (colIdx < outputRkw.xAxis.size) outputRkw.xAxis[colIdx] else return null

    val rIdx = FuelTrimAnalyzer.nearestBinIndex(rpmVal, diag.rpmBins)
    val lIdx = FuelTrimAnalyzer.nearestBinIndex(loadVal, diag.loadBins)
    val cell = diag.diagnostics[rIdx][lIdx]

    return when {
        cell.sampleCount == 0 -> null
        cell.rejected -> tq.coral.copy(alpha = 0.25f)                        // red — rejected
        cell.correctionApplied != 0.0 && cell.stdDevPercent > 3.0 ->
            tq.chart[8].copy(alpha = 0.25f)                                     // yellow — correction with moderate σ
        cell.correctionApplied != 0.0 -> tq.lime.copy(alpha = 0.25f)        // green — good correction
        else -> null
    }
}
