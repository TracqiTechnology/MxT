package ui.screens.fueltrim

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import data.project.CurrentProject
import ui.components.tq.Plate
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.BinWriteStatus
import ui.components.LocalFileChooser
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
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


private const val WAITING_FOR_REREAD = "Waiting for the BIN to re-read"

/** The question a write asks, naming the draft it goes to. */
internal fun writeQuestionText(draftLabel: String): String =
    "Are you sure you want to write these rk_w cells to the $draftLabel draft?"

/** A write the tuner was asked about: what was on screen when the button was pressed. */
private class PendingWrite(
    val version: Int,
    val baseRevision: Int?,
    val draftNumber: Int,
    val draftLabel: String,
    val label: String,
    val def: TableDefinition,
    val z: Array<Array<Double>>,
)

/** [def]'s table as [bin] holds it, or null when the file is missing or does not hold it. */
private fun readRkw(bin: File?, def: TableDefinition?): Map3d? {
    if (bin == null || def == null || !bin.isFile) return null
    return runCatching {
        BinParser.parseToList(ByteArrayInputStream(bin.readBytes()), listOf(def)).firstOrNull()?.second
    }.getOrNull()?.takeIf { it.zAxis.isNotEmpty() }
}

private fun sameShape(a: Map3d, b: Map3d): Boolean =
    a.xAxis.contentEquals(b.xAxis) && a.yAxis.contentEquals(b.yAxis) &&
        a.zAxis.size == b.zAxis.size && a.zAxis.indices.all { a.zAxis[it].size == b.zAxis[it].size }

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
fun FuelTrimScreen() {
    val tq = TqTheme.colors
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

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

    // ── The logs, the write target and the revision a correction is computed against ──
    val toolLogs = rememberToolLogs(LogTool.FUEL_TRIM)
    val writeTarget = rememberWriteTarget()
    val draft = (writeTarget as? WriteTarget.ToDraft)?.draft
    val logRevisions = toolLogs?.logs?.map { it.revision }?.toSet().orEmpty()
    val base = FuelTrimBase.resolve(logRevisions, draft?.number, draft?.parent)
    val baseRevision = (base as? FuelTrimBase.OfRevision)?.number
    val baseLabel = (base as? FuelTrimBase.OfRevision)?.label
    val rkwDef = rkwPair?.first
    val baseBin: File? = baseRevision?.let { n ->
        toolLogs?.car?.id?.let { CurrentProject.store.value.revisionBin(it, n) }
    }
    val parentRkw: Map3d? = remember(baseBin, rkwDef) { readRkw(baseBin, rkwDef) }
    val baseProblem: String? = when {
        base is FuelTrimBase.Refused -> base.reason
        baseLabel != null && rkwDef != null && inputRkw != null && parentRkw == null ->
            "$baseLabel's BIN does not hold ${rkwDef.tableName}."
        parentRkw != null && inputRkw != null && !sameShape(parentRkw, inputRkw) ->
            "The draft's rk_w axes differ from $baseLabel's, so a correction cannot be carried across."
        else -> null
    }
    val gridParent: Map3d? = if (baseProblem == null) parentRkw else null

    // Cells the tuner keeps at the base value belong to one analysis. The selection belongs to the grid, which
    // does not depend on the analysis: it survives a log read and goes only with the grid's revision (below).
    var keptCells by remember { mutableStateOf<Set<FuelTrimCell>>(emptySet()) }
    var selectedCell by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var gridView by remember { mutableStateOf(FuelTrimView.DRAFT) }
    // Counts every analysis (logs read, settings applied, cleared): a write question asked under one
    // analysis is refused if another one replaced it while the question was open.
    var analysisVersion by remember { mutableStateOf(0) }
    LaunchedEffect(baseRevision, draft?.number) {
        keptCells = emptySet()
        selectedCell = null
    }

    // The draft after the pass: base × (1 + correction); kept cells and cells with no correction at the base.
    val proposedZ: Array<Array<Double>>? = remember(gridParent, inputRkw, trimResult, keptCells) {
        if (gridParent == null || inputRkw == null) null
        else FuelTrimProposal.proposed(
            base = gridParent.zAxis,
            corrections = trimResult?.corrections ?: emptyArray(),
            kept = keptCells
        )
    }
    val gridData: FuelTrimGridData? = remember(gridParent, proposedZ) {
        if (gridParent == null || proposedZ == null) null
        else FuelTrimGridData(gridParent.yAxis, gridParent.xAxis, gridParent.zAxis, proposedZ)
    }

    // ── Write state ──
    val binFile by BinFilePreferences.file.collectAsState()
    val binLoaded = binFile.exists() && binFile.isFile
    // The map list is the selected BIN's only once the parser has published it (#160): from the choice of
    // another BIN until then it is empty or the previous file's, and a write would take the wrong table.
    val mapSource by BinParser.mapSource.collectAsState()
    val binReading = binLoaded && mapSource != binFile
    // The grid is computed from the map list, which is behind the BIN from a committed write until the
    // app has re-read it. Writing then would take that write back.
    val commits by BinWriter.commitCount.collectAsState()
    val readCommit by BinParser.readCommit.collectAsState()
    val rereadPending = readCommit < commits
    val canWrite = binLoaded && !binReading && rkwPair != null && proposedZ != null && trimResult != null &&
        baseProblem == null && !rereadPending
    // The cells the write would change: the proposed z is encoded as a write encodes it and compared
    // with the draft BIN's bytes now (re-counted after every committed write).
    val changedCells: Result<Int>? = remember(proposedZ, rkwDef, draft, commits, trimResult) {
        if (rkwDef == null || proposedZ == null || draft == null || trimResult == null) null
        else runCatching {
            BinWriter.changedCellCount(draft.binFile, rkwDef, Map3d(emptyArray(), emptyArray(), proposedZ))
        }
    }
    val cellCount: Int? = changedCells?.getOrNull()
    val writeLabelText = when {
        writeTarget !is WriteTarget.ToDraft -> writeTarget.writeLabel("rk_w")
        cellCount == null -> "Write rk_w to ${writeTarget.label} draft"
        cellCount == 1 -> "Write 1 cell to ${writeTarget.label} draft"
        else -> "Write $cellCount cells to ${writeTarget.label} draft"
    }
    var pendingWrite by remember { mutableStateOf<PendingWrite?>(null) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }

    // Reads exactly [files] (picked in a dialog, or a revision's logs) and analyses them.
    fun loadFuelTrimFiles(files: List<java.io.File>) {
        showProgress = true
        logStatus = "Loading ${files.size} file(s)..."
        loadedLogData = null
        trimResult = null
        diagnosticResult = null
        keptCells = emptySet()
        analysisVersion++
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
                        analysisVersion++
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
                        keptCells = emptySet()
                        analysisVersion++
                        logStatus = "Error: ${e.message}"
                        showProgress = false
                    }
                }
            }
        }
    }

    // The open car's logs: the revision's logs are read as soon as the rk_w map is known.
    val logSignature = toolLogs?.signature
    val rkwKnown = rkwPair != null
    // The corrections come from the logs, not from the rk_w values, so a re-read of the BIN after a write
    // (the map list briefly empties) does not analyse the same logs again: that would drop the cells the
    // tuner kept and the selection. Reload, or other logs, change the signature and do.
    var analysedSignature by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(logSignature, rkwKnown) {
        val logs = toolLogs ?: return@LaunchedEffect
        if (logs.logs.isEmpty() || !rkwKnown) return@LaunchedEffect
        if (analysedSignature == logSignature && (trimResult != null || showProgress)) return@LaunchedEffect
        analysedSignature = logSignature
        loadFuelTrimFiles(logs.files)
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
    pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { pendingWrite = null },
            title = { Text("${pending.label}?") },
            text = { Text(writeQuestionText(pending.draftLabel)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingWrite = null
                    // A write can commit while this question is on screen.
                    if (BinParser.readCommit.value < BinWriter.commitCount.value) {
                        writeStatus = BinWriteStatus.Error(
                            "$WAITING_FOR_REREAD. Nothing was written; press the write button again " +
                                "once the table has refreshed."
                        )
                    } else if (pending.version != analysisVersion || pending.baseRevision != baseRevision ||
                        pending.draftNumber != draft?.number
                    ) {
                        // The logs, the settings or the revision changed under the question.
                        writeStatus = BinWriteStatus.Error(
                            "The analysis changed while the question was open. Nothing was written."
                        )
                    } else {
                        writeStatus = binWriteStatusToDraft { draftBin ->
                            // Trims only change z — write z ONLY. Never re-write the x/y axes read
                            // from the bin: it's pointless for a trim, and it would faithfully
                            // re-persist axis damage from bins written by pre-2.1.3 versions.
                            BinWriter.write(draftBin, pending.def, Map3d(emptyArray(), emptyArray(), pending.z))
                        }
                    }
                }) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { pendingWrite = null }) { Text("No") }
            }
        )
    }

    val inspection: CellInspection? = selectedCell?.let { (r, c) ->
        val g = gridData ?: return@let null
        if (r !in g.rpm.indices || c !in g.load.indices) return@let null
        val cell = diagnosticResult?.diagnostics?.getOrNull(r)?.getOrNull(c)
        CellInspection(
            rpm = g.rpm[r],
            load = g.load[c],
            parentValue = g.parent[r][c],
            newValue = g.proposed[r][c],
            inDraftNow = inputRkw?.zAxis?.getOrNull(r)?.getOrNull(c),
            changePercent = g.change(r, c),
            reason = cell?.let { CellReason.of(it, fuelTrimSettings) },
            additiveAdaptationSuspect = cell?.additiveAdaptationSuspect == true,
            outlierDownweighted = cell?.outlierDownweightedCount ?: 0,
            kept = (r to c) in keptCells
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
                    text = writeLabelText,
                    onClick = {
                        val z = proposedZ
                        val def = rkwDef
                        if (z != null && def != null && writeTarget is WriteTarget.ToDraft) {
                            pendingWrite = PendingWrite(
                                version = analysisVersion,
                                baseRevision = baseRevision,
                                draftNumber = writeTarget.draft.number,
                                draftLabel = writeTarget.label,
                                label = writeLabelText,
                                def = def,
                                z = z
                            )
                        }
                    },
                    enabled = canWrite && writeTarget.isWritable && cellCount != 0,
                    modifier = Modifier.testTag("fuel-trim-write")
                )
                // The line is always laid out: it applies only with a finished analysis, and one that came and
                // went with each log read moved the grid (#251). Empty, it still takes its line.
                val nothingToWrite = canWrite && cellCount == 0
                Text(
                    if (nothingToWrite) "Nothing to write" else "",
                    style = TqTheme.typography.bodySmall, color = tq.text3,
                    modifier = if (nothingToWrite) Modifier.testTag("fuel-trim-no-cells") else Modifier
                )
                WriteTargetNote(writeTarget)
                if (binReading) {
                    Text(
                        "Reading ${binFile.name}; write waits until its maps are read",
                        style = TqTheme.typography.bodySmall, color = tq.text3,
                        modifier = Modifier.testTag("fuel-trim-bin-reading")
                    )
                }
                if (binLoaded && rereadPending) {
                    Text(WAITING_FOR_REREAD, style = TqTheme.typography.bodySmall, color = tq.text3)
                }
                WriteStatusLine(status = writeStatus, modifier = Modifier.testTag("fuel-trim-write-status"))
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

        // The correction is computed against one revision: a refusal says which and why.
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
        if (gridData != null && baseLabel != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TqSegmented(
                    options = FuelTrimView.entries,
                    selected = gridView,
                    onSelect = { gridView = it },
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
                FuelTrimLegend(gridData, gridView)
            }
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val gridContent: @Composable () -> Unit = {
                    FuelTrimGrid(
                        data = gridData,
                        view = gridView,
                        selected = selectedCell,
                        onSelect = { r, c -> selectedCell = r to c }
                    )
                }
                val inspectorContent: @Composable (Modifier) -> Unit = { mod ->
                    Plate(modifier = mod.testTag("fuel-trim-inspector"), contentPadding = PaddingValues(16.dp)) {
                        FuelTrimInspectorBody(
                            cell = inspection,
                            parentLabel = baseLabel,
                            draftLabel = (writeTarget as? WriteTarget.ToDraft)?.label,
                            onKeep = { selectedCell?.let { keptCells = keptCells + it } },
                            onUndoKeep = { selectedCell?.let { keptCells = keptCells - it } }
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
        } else if (inputRkw == null && !binReading) {
            Text(
                "Not configured — select rk_w map in Configuration",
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
                                    // The kept cells belonged to the analysis the settings just replaced.
                                    keptCells = emptySet()
                                    selectedCell = null
                                    analysisVersion++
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
                    toolLogs?.let { ToolLogsBar(it, facts = null, modifier = Modifier.weight(1f)) }

                    if (trimResult != null) {
                        OutlinedButton(onClick = {
                            trimResult = null
                            diagnosticResult = null
                            loadedLogData = null
                            selectedCell = null
                            keptCells = emptySet()
                            analysisVersion++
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
                                    "On DS1 tunes, each fuel type / map switch / HO variant has its own table. " +
                                    "Every table is corrected from the revision the logs were taken on, so " +
                                    "applying the same logs again changes nothing.",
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
                                        val sourceBin = baseBin
                                        val sourceLabel = baseLabel
                                        if (baseProblem != null || sourceBin == null || sourceLabel == null) {
                                            bulkApplyProgress = "⚠ " + (baseProblem ?: "No revision to correct from.")
                                            return@Button
                                        }
                                        val kept = keptCells
                                        bulkApplyRunning = true
                                        bulkApplyProgress = "Applying to ${selected.size} table(s)..."
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                var successCount = 0
                                                val failures = mutableListOf<String>()
                                                // Correct what the revision the logs were taken on holds, not what the
                                                // draft holds now: a second apply of the same logs lands on the same
                                                // cells; a cell no correction touches goes back to that revision's value.
                                                val definitions = selected.map { it.tableDefinition }
                                                val onBase = runCatching {
                                                    BinParser.parseToList(ByteArrayInputStream(sourceBin.readBytes()), definitions)
                                                }
                                                for ((index, table) in selected.withIndex()) {
                                                    try {
                                                        // A table the revision does not hold is refused with its reason.
                                                        val baseMap = onBase.getOrThrow()[index].second
                                                            .takeIf { it.zAxis.isNotEmpty() }
                                                            ?: error("$sourceLabel's BIN does not hold this table")
                                                        val corrected = FuelTrimBulkApply.applyCorrections(
                                                            baseMap,
                                                            diag.corrections, diag.rpmBins, diag.loadBins
                                                        )
                                                        // A cell the tuner kept, and a cell no correction touches, goes
                                                        // back to the revision's value.
                                                        val z = Array(baseMap.zAxis.size) { r ->
                                                            Array(baseMap.zAxis[r].size) { c ->
                                                                when {
                                                                    (r to c) in kept -> baseMap.zAxis[r][c]
                                                                    corrected.zAxis[r][c] != baseMap.zAxis[r][c] -> corrected.zAxis[r][c]
                                                                    else -> baseMap.zAxis[r][c]
                                                                }
                                                            }
                                                        }
                                                        // Trims only change z — write z ONLY, never the axes
                                                        // (see the single-write path for rationale).
                                                        val zOnly = Map3d(emptyArray(), emptyArray(), z)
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
                                        writeTarget.isWritable && baseProblem == null && baseBin != null,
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
