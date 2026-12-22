package ui.screens.fueltrim

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.fueltrim.CellReason
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimCell
import domain.model.fueltrim.FuelTrimDiagnosticResult
import domain.model.fueltrim.FuelTrimProposal
import domain.model.fueltrim.FuelTrimResult
import domain.model.fueltrim.FuelTrimSettings
import domain.model.fueltrim.RkwTableMetadata
import domain.model.fueltrim.RkwTableWithData
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.FuelTrimLogOutcome
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.parseDecimalOrNull
import ui.components.writeLabel
import java.io.Closeable
import java.io.File

private const val FUEL_TRIM_WAITING_FOR_REREAD = "Waiting for the BIN to re-read"

/** Snapshot of a pending single-table write dialog confirmation. */
data class FuelTrimPendingWrite(
    val version: Int,
    val baseRevision: Int?,
    val draftNumber: Int,
    val draftLabel: String,
    val label: String,
    val def: TableDefinition,
    val z: Array<Array<Double>>
)

/**
 * Immutable presentation state rendered by [FuelTrimScreen].
 *
 * All domain models (`FuelTrimDiagnosticResult`, `FuelTrimResult`, `CalibrationState`,
 * `RkwTableWithData`) are mapped into view-ready fields via [FuelTrimUiMapper] so the
 * Composable never touches `BinParser`, `BinWriter`, `Drafts`, `Med17LogParser`, or
 * `FuelTrimPreferences` directly.
 */
data class FuelTrimUiState(
    val binLoaded: Boolean = false,
    val binFileName: String = "",
    val binFilePath: String = "",
    val binReading: Boolean = false,
    val rereadPending: Boolean = false,
    val rkwPair: Pair<TableDefinition, Map3d>? = null,
    val rkwMetadata: RkwTableMetadata? = null,
    val mapSwitchWarning: String? = null,
    val baseRevision: Int? = null,
    val baseLabel: String? = null,
    val baseBin: File? = null,
    val baseProblem: String? = null,
    val gridParent: Map3d? = null,
    val proposedZ: Array<Array<Double>>? = null,
    val gridData: FuelTrimGridData? = null,
    val inspection: CellInspection? = null,
    val keptCells: Set<FuelTrimCell> = emptySet(),
    val selectedCell: Pair<Int, Int>? = null,
    val gridView: FuelTrimView = FuelTrimView.DRAFT,
    val analysisVersion: Int = 0,
    val loadedLogData: Map<Med17LogFileContract.Header, List<Double>>? = null,
    val trimResult: FuelTrimResult? = null,
    val diagnosticResult: FuelTrimDiagnosticResult? = null,
    val displayedWotExcludedCount: Int = 0,
    val logStatus: String? = null,
    val showProgress: Boolean = false,
    val settings: FuelTrimSettings = FuelTrimSettings(),
    val trimThresholdText: String = FuelTrimSettings().trimThresholdPercent.toString(),
    val minimumSamplesText: String = FuelTrimSettings().minimumSamples.toString(),
    val outlierToleranceText: String = FuelTrimSettings().outlierTolerancePercent.toString(),
    val maximumRpmChangeText: String = FuelTrimSettings().maximumRpmChangePerSecond.toString(),
    val lambdaDeviationText: String = FuelTrimSettings().maximumLambdaDeviation.toString(),
    val settingsError: String? = null,
    val writeTarget: WriteTarget = WriteTarget.Refused("No car open"),
    val changedCellCount: Int? = null,
    val writeLabelText: String = "Write rk_w",
    val canWrite: Boolean = false,
    val pendingWrite: FuelTrimPendingWrite? = null,
    val writeOutcome: BinWriteOutcome? = null,
    val availableRkwTables: List<RkwTableWithData> = emptyList(),
    val selectedTables: Set<String> = emptySet(),
    val selectActiveSwitchOnly: Boolean = false,
    val activeSwitchIndexText: String = "",
    val mapSwitchDetection: FuelTrimAnalyzer.MapSwitchDetection? = null,
    val bulkApplyRunning: Boolean = false,
    val bulkApplyProgress: String? = null
) {
    val inputRkw: Map3d? get() = rkwPair?.second
    val rkwDef: TableDefinition? get() = rkwPair?.first
}

/**
 * Pure domain-to-UI mapper functions for [FuelTrimViewModel].
 */
object FuelTrimUiMapper {

    fun sameShape(a: Map3d, b: Map3d): Boolean =
        a.xAxis.contentEquals(b.xAxis) && a.yAxis.contentEquals(b.yAxis) &&
            a.zAxis.size == b.zAxis.size && a.zAxis.indices.all { a.zAxis[it].size == b.zAxis[it].size }

    fun mapSwitchWarning(
        mapList: List<Pair<TableDefinition, Map3d>>,
        rkwPair: Pair<TableDefinition, Map3d>?
    ): String? {
        val mapSwitchRkwTables = mapList.filter { (def, _) ->
            RkwTableMetadata.parse(def.tableName, def.tableDescription)?.isMapSwitch == true
        }
        return when {
            mapSwitchRkwTables.isEmpty() -> null
            rkwPair == null -> {
                val suggested = mapSwitchRkwTables.firstOrNull { (def, _) ->
                    def.tableDescription.contains("Gasoline 0", ignoreCase = true)
                } ?: mapSwitchRkwTables.first()
                "No rk_w table configured. ${mapSwitchRkwTables.size} map-switch variant(s) detected " +
                    "in this BIN. On DS1 tunes, map-switch tables overwrite native ones — select a " +
                    "map-switch variant (e.g. \"${suggested.first.tableName}\") in Configuration."
            }
            mapSwitchRkwTables.none { it.first.tableName == rkwPair.first.tableName } -> {
                "You've selected the native rk_w table. On DS1 tunes, map-switch tables overwrite " +
                    "native ones, so editing this table may have no effect. Consider selecting " +
                    "a map-switch variant instead (${mapSwitchRkwTables.size} available)."
            }
            else -> null
        }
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

    fun wotExcludedCount(diag: FuelTrimDiagnosticResult?): Int =
        diag?.filterStats
            ?.filter { it.label.contains("full-load", ignoreCase = true) || it.label.contains("lambda", ignoreCase = true) }
            ?.sumOf { it.samplesRemoved } ?: 0

    fun formatWriteLabel(writeTarget: WriteTarget, cellCount: Int?): String = when {
        writeTarget !is WriteTarget.ToDraft -> writeTarget.writeLabel("rk_w")
        cellCount == null -> "Write rk_w to ${writeTarget.label} draft"
        cellCount == 1 -> "Write 1 cell to ${writeTarget.label} draft"
        else -> "Write $cellCount cells to ${writeTarget.label} draft"
    }

    fun mapInspection(
        selectedCell: Pair<Int, Int>?,
        gridData: FuelTrimGridData?,
        diagnosticResult: FuelTrimDiagnosticResult?,
        inputRkw: Map3d?,
        settings: FuelTrimSettings,
        keptCells: Set<FuelTrimCell>
    ): CellInspection? {
        val (r, c) = selectedCell ?: return null
        val g = gridData ?: return null
        if (r !in g.rpm.indices || c !in g.load.indices) return null
        val cell = diagnosticResult?.diagnostics?.getOrNull(r)?.getOrNull(c)
        return CellInspection(
            rpm = g.rpm[r],
            load = g.load[c],
            parentValue = g.parent[r][c],
            newValue = g.proposed[r][c],
            inDraftNow = inputRkw?.zAxis?.getOrNull(r)?.getOrNull(c),
            changePercent = g.change(r, c),
            reason = cell?.let { CellReason.of(it, settings) },
            additiveAdaptationSuspect = cell?.additiveAdaptationSuspect == true,
            outlierDownweighted = cell?.outlierDownweightedCount ?: 0,
            kept = (r to c) in keptCells,
            avgPfiSharePercent = cell?.avgPfiSharePercent
        )
    }

    fun parseDoubleSetting(raw: String, label: String): Double {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "$label is required" }
        val value = trimmed.parseDecimalOrNull()
            ?: throw IllegalArgumentException("$label must be a finite number")
        require(value.isFinite()) { "$label must be a finite number" }
        return value
    }

    fun parseIntSetting(raw: String, label: String): Int {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "$label is required" }
        return trimmed.toIntOrNull()
            ?: throw IllegalArgumentException("$label must be a whole number")
    }
}

/**
 * Presentation ViewModel for MED17 Fuel Trim (`rk_w`) analysis, single-table write, and
 * atomic multi-table bulk apply — scoped to a single [CarSession].
 */
class FuelTrimViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )
    private val initialSettings = session.settings.loadFuelTrimSettings()

    private val _uiState = MutableStateFlow(
        FuelTrimUiState(
            settings = initialSettings,
            trimThresholdText = initialSettings.trimThresholdPercent.toString(),
            minimumSamplesText = initialSettings.minimumSamples.toString(),
            outlierToleranceText = initialSettings.outlierTolerancePercent.toString(),
            maximumRpmChangeText = initialSettings.maximumRpmChangePerSecond.toString(),
            lambdaDeviationText = initialSettings.maximumLambdaDeviation.toString(),
            writeTarget = session.binWriter.resolveWriteTarget()
        )
    )
    val uiState: StateFlow<FuelTrimUiState> = _uiState.asStateFlow()

    private var latestCalibration: CalibrationState = session.calibration.state.value
    private var currentCarId: String? = session.context.car?.id
    private var currentLogRevisions: Set<Int> = emptySet()
    private var analysedSignature: String? = null
    private var lastBaseDraftKey: Pair<Int?, Int?>? = null
    private var cachedParentKey: Pair<File?, TableDefinition?>? = null
    private var cachedParentRkw: Map3d? = null
    private var lastWotExcludedCount: Int = 0
    private var lastBulkKey: Pair<String, Set<String>>? = null

    private var loadJob: Job? = null
    private var bulkJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { cal ->
                latestCalibration = cal
                rebuildDerivedState()
            }
        }
    }

    /**
     * Synchronize the open car's revision logs and write target with this ViewModel.
     */
    fun syncToolContext(
        carId: String?,
        logSignature: String?,
        logFiles: List<File>,
        logRevisions: Set<Int>,
        hasLogs: Boolean,
        writeTarget: WriteTarget
    ) {
        currentCarId = carId
        currentLogRevisions = logRevisions
        val draft = (writeTarget as? WriteTarget.ToDraft)?.draft
        val base = FuelTrimBase.resolve(logRevisions, draft?.number, draft?.parent)
        val baseRevision = (base as? FuelTrimBase.OfRevision)?.number
        val baseDraftKey = baseRevision to draft?.number
        val resetSelection = lastBaseDraftKey != null && lastBaseDraftKey != baseDraftKey
        lastBaseDraftKey = baseDraftKey

        _uiState.update { state ->
            state.copy(
                writeTarget = writeTarget,
                keptCells = if (resetSelection) emptySet() else state.keptCells,
                selectedCell = if (resetSelection) null else state.selectedCell
            )
        }
        rebuildDerivedState()

        if (logSignature == null) return
        val rkwKnown = _uiState.value.rkwPair != null
        if (!hasLogs || !rkwKnown) {
            loadJob?.cancel()
            analysedSignature = null
            lastWotExcludedCount = 0
            _uiState.update { state ->
                state.copy(
                    loadedLogData = null,
                    trimResult = null,
                    diagnosticResult = null,
                    displayedWotExcludedCount = 0,
                    keptCells = emptySet(),
                    selectedCell = null,
                    logStatus = null,
                    showProgress = false,
                    mapSwitchDetection = null,
                    analysisVersion = state.analysisVersion + 1
                )
            }
            rebuildDerivedState()
            return
        }

        val current = _uiState.value
        if (analysedSignature == logSignature && (current.trimResult != null || current.showProgress)) return
        analysedSignature = logSignature
        loadFiles(logFiles)
    }

    /** Load and analyze [files] on `dispatchers.io`, cancelling any prior in-flight load. */
    fun loadFiles(files: List<File>) {
        loadJob?.cancel()
        val settingsSnapshot = _uiState.value.settings
        _uiState.update { state ->
            state.copy(
                showProgress = true,
                logStatus = "Loading ${files.size} file(s)...",
                loadedLogData = null,
                trimResult = null,
                diagnosticResult = null,
                displayedWotExcludedCount = lastWotExcludedCount,
                keptCells = emptySet(),
                mapSwitchDetection = null,
                analysisVersion = state.analysisVersion + 1
            )
        }
        rebuildDerivedState()

        loadJob = viewModelScope.launch {
            try {
                when (val outcome = session.logs.loadFuelTrimFiles(files)) {
                    is FuelTrimLogOutcome.Loaded -> {
                        val diagResult = withContext(session.dispatchers.default) {
                            analyzeLoadedData(outcome.mergedData, settingsSnapshot)
                        }
                        ensureActive()
                        val analyzed = diagResult.toFuelTrimResult()
                        val skippedNote = if (outcome.skipped.isNotEmpty()) {
                            " (skipped ${outcome.skipped.size} incomplete log(s))"
                        } else ""
                        val wotExcluded = FuelTrimUiMapper.wotExcludedCount(diagResult)
                        lastWotExcludedCount = wotExcluded
                        val switchDetection = FuelTrimAnalyzer.detectActiveMapSwitchDetailed(outcome.mergedData)
                        _uiState.update { state ->
                            state.copy(
                                loadedLogData = outcome.mergedData,
                                trimResult = analyzed,
                                diagnosticResult = diagResult,
                                displayedWotExcludedCount = wotExcluded,
                                mapSwitchDetection = switchDetection,
                                analysisVersion = state.analysisVersion + 1,
                                logStatus = FuelTrimUiMapper.analysisStatus(
                                    "✓ Loaded ${outcome.loadedCount} file(s)$skippedNote",
                                    diagResult,
                                    settingsSnapshot
                                ),
                                showProgress = false
                            )
                        }
                        if (_uiState.value.selectActiveSwitchOnly) {
                            applySelectionMode()
                        }
                        rebuildDerivedState()
                    }
                    is FuelTrimLogOutcome.Failed -> {
                        ensureActive()
                        lastWotExcludedCount = 0
                        _uiState.update { state ->
                            state.copy(
                                loadedLogData = null,
                                trimResult = null,
                                diagnosticResult = null,
                                displayedWotExcludedCount = 0,
                                keptCells = emptySet(),
                                mapSwitchDetection = null,
                                analysisVersion = state.analysisVersion + 1,
                                logStatus = "Error: ${outcome.message}",
                                showProgress = false
                            )
                        }
                        rebuildDerivedState()
                    }
                }
            } catch (_: CancellationException) {
                // Superseded by newer load or car close.
            }
        }
    }

    fun clearLogs() {
        loadJob?.cancel()
        analysedSignature = null
        lastWotExcludedCount = 0
        _uiState.update { state ->
            state.copy(
                loadedLogData = null,
                trimResult = null,
                diagnosticResult = null,
                displayedWotExcludedCount = 0,
                keptCells = emptySet(),
                selectedCell = null,
                mapSwitchDetection = null,
                showProgress = false,
                analysisVersion = state.analysisVersion + 1,
                logStatus = "Cleared"
            )
        }
        rebuildDerivedState()
    }

    fun selectCell(row: Int, col: Int) {
        _uiState.update { it.copy(selectedCell = row to col) }
        rebuildDerivedState()
    }

    fun keepSelectedCell() {
        val sel = _uiState.value.selectedCell ?: return
        _uiState.update { it.copy(keptCells = it.keptCells + sel) }
        rebuildDerivedState()
    }

    fun undoKeepSelectedCell() {
        val sel = _uiState.value.selectedCell ?: return
        _uiState.update { it.copy(keptCells = it.keptCells - sel) }
        rebuildDerivedState()
    }

    fun selectGridView(view: FuelTrimView) {
        _uiState.update { it.copy(gridView = view) }
    }

    fun updateTrimThresholdText(value: String) = _uiState.update { it.copy(trimThresholdText = value) }
    fun updateMinimumSamplesText(value: String) = _uiState.update { it.copy(minimumSamplesText = value) }
    fun updateOutlierToleranceText(value: String) = _uiState.update { it.copy(outlierToleranceText = value) }
    fun updateMaximumRpmChangeText(value: String) = _uiState.update { it.copy(maximumRpmChangeText = value) }
    fun updateLambdaDeviationText(value: String) = _uiState.update { it.copy(lambdaDeviationText = value) }

    fun setRequireClosedLoopWhenAvailable(enabled: Boolean) {
        _uiState.update { it.copy(settings = it.settings.copy(requireClosedLoopWhenAvailable = enabled)) }
    }

    fun setIncludeWotWideband(enabled: Boolean) {
        _uiState.update { it.copy(settings = it.settings.copy(includeWotWideband = enabled)) }
    }

    fun enableWotWidebandQuick() {
        val updated = _uiState.value.settings.copy(includeWotWideband = true)
        session.settings.saveFuelTrimSettings(updated)
        reanalyzeWithSettings(updated, "Reanalyzed (WOT wideband enabled)", clearSelection = true)
    }

    fun selectMapSwitchFilter(targetSwitch: Int?) {
        val updated = _uiState.value.settings.copy(targetMapSwitch = targetSwitch)
        val label = if (targetSwitch == null) "Reanalyzed (all switches)" else "Reanalyzed (switch $targetSwitch)"
        reanalyzeWithSettings(updated, label, clearSelection = true)
    }

    fun applySettingsFromInputs(): Boolean {
        val state = _uiState.value
        val updated = try {
            FuelTrimSettings(
                trimThresholdPercent = FuelTrimUiMapper.parseDoubleSetting(state.trimThresholdText, "Trim threshold"),
                minimumSamples = FuelTrimUiMapper.parseIntSetting(state.minimumSamplesText, "Minimum samples"),
                outlierTolerancePercent = FuelTrimUiMapper.parseDoubleSetting(state.outlierToleranceText, "Outlier tolerance"),
                maximumRpmChangePerSecond = FuelTrimUiMapper.parseDoubleSetting(state.maximumRpmChangeText, "Max RPM/s"),
                requireClosedLoopWhenAvailable = state.settings.requireClosedLoopWhenAvailable,
                maximumLambdaDeviation = FuelTrimUiMapper.parseDoubleSetting(state.lambdaDeviationText, "Max lambda deviation"),
                includeWotWideband = state.settings.includeWotWideband,
                targetMapSwitch = state.settings.targetMapSwitch
            )
        } catch (e: Exception) {
            _uiState.update {
                it.copy(
                    settingsError = e.message ?: "Invalid setting value",
                    logStatus = "Settings error: ${e.message}"
                )
            }
            return false
        }
        session.settings.saveFuelTrimSettings(updated)
        _uiState.update { it.copy(settings = updated, settingsError = null) }
        reanalyzeWithSettings(updated, "Reanalyzed", clearSelection = true)
        return true
    }

    private fun reanalyzeWithSettings(
        updated: FuelTrimSettings,
        statusPrefix: String,
        clearSelection: Boolean
    ) {
        val data = _uiState.value.loadedLogData
        if (data == null) {
            _uiState.update { it.copy(settings = updated, settingsError = null) }
            rebuildDerivedState()
            return
        }
        val diagResult = analyzeLoadedData(data, updated)
        val wotExcluded = FuelTrimUiMapper.wotExcludedCount(diagResult)
        lastWotExcludedCount = wotExcluded
        _uiState.update { state ->
            state.copy(
                settings = updated,
                settingsError = null,
                diagnosticResult = diagResult,
                trimResult = diagResult.toFuelTrimResult(),
                displayedWotExcludedCount = wotExcluded,
                keptCells = emptySet(),
                selectedCell = if (clearSelection) null else state.selectedCell,
                analysisVersion = state.analysisVersion + 1,
                logStatus = FuelTrimUiMapper.analysisStatus(statusPrefix, diagResult, updated)
            )
        }
        rebuildDerivedState()
    }

    fun requestSingleWrite() {
        val state = _uiState.value
        val def = state.rkwDef ?: return
        val z = state.proposedZ ?: return
        val toDraft = state.writeTarget as? WriteTarget.ToDraft ?: return
        _uiState.update {
            it.copy(
                pendingWrite = FuelTrimPendingWrite(
                    version = state.analysisVersion,
                    baseRevision = state.baseRevision,
                    draftNumber = toDraft.draft.number,
                    draftLabel = toDraft.label,
                    label = state.writeLabelText,
                    def = def,
                    z = z
                )
            )
        }
    }

    fun dismissSingleWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun confirmSingleWrite(): BinWriteOutcome? {
        val state = _uiState.value
        val pending = state.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }

        val cal = session.calibration.state.value
        val currentDraftNumber = (state.writeTarget as? WriteTarget.ToDraft)?.draft?.number
        val outcome: BinWriteOutcome = when {
            cal.isRereadPending -> BinWriteOutcome.Error(
                "$FUEL_TRIM_WAITING_FOR_REREAD. Nothing was written; press the write button again " +
                    "once the table has refreshed."
            )
            pending.version != state.analysisVersion ||
                pending.baseRevision != state.baseRevision ||
                pending.draftNumber != currentDraftNumber -> BinWriteOutcome.Error(
                "The analysis changed while the question was open. Nothing was written."
            )
            else -> {
                // Trims only change z — write z ONLY, never rewrite x/y axes.
                session.binWriter.writeToDraft(pending.def, Map3d(emptyArray(), emptyArray(), pending.z))
            }
        }
        publishWriteOutcome(outcome)
        return outcome
    }

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    private fun publishWriteOutcome(outcome: BinWriteOutcome) {
        rebuildDerivedState { it.copy(writeOutcome = outcome) }
    }

    fun setSelectActiveSwitchOnly(activeOnly: Boolean) {
        _uiState.update { it.copy(selectActiveSwitchOnly = activeOnly) }
        applySelectionMode()
    }

    fun updateActiveSwitchIndexText(value: String) {
        _uiState.update { it.copy(activeSwitchIndexText = value) }
        if (_uiState.value.selectActiveSwitchOnly) {
            applySelectionMode()
        }
    }

    fun toggleBulkTable(tableName: String, checked: Boolean) {
        _uiState.update { state ->
            val next = if (checked) state.selectedTables + tableName else state.selectedTables - tableName
            state.copy(selectedTables = next)
        }
    }

    fun toggleQuickSelect(tableNames: Set<String>) {
        _uiState.update { state ->
            val next = if (tableNames.all { it in state.selectedTables }) {
                state.selectedTables - tableNames
            } else {
                state.selectedTables + tableNames
            }
            state.copy(selectedTables = next)
        }
    }

    private fun applySelectionMode() {
        _uiState.update { state ->
            val next = if (!state.selectActiveSwitchOnly) {
                FuelTrimBulkApply.selectAll(state.availableRkwTables)
            } else {
                val index = state.mapSwitchDetection?.index ?: state.activeSwitchIndexText.toIntOrNull()
                if (index != null) {
                    FuelTrimBulkApply.selectByMapSwitchIndex(state.availableRkwTables, index)
                } else {
                    emptySet()
                }
            }
            state.copy(selectedTables = next)
        }
    }

    fun executeBulkApply() {
        val state = _uiState.value
        val diag = state.diagnosticResult ?: return
        val selected = state.availableRkwTables.filter { it.metadata.tableName in state.selectedTables }
        if (selected.isEmpty()) return

        val target = session.binWriter.resolveWriteTarget()
        if (target !is WriteTarget.ToDraft) {
            _uiState.update { it.copy(bulkApplyProgress = "⚠ ${(target as WriteTarget.Refused).reason}") }
            return
        }
        val draftBin = target.draft.binFile
        val sourceBin = state.baseBin
        val sourceLabel = state.baseLabel
        if (state.baseProblem != null || sourceBin == null || sourceLabel == null) {
            _uiState.update { it.copy(bulkApplyProgress = "⚠ ${state.baseProblem ?: "No revision to correct from."}") }
            return
        }

        val kept = state.keptCells
        _uiState.update {
            it.copy(
                bulkApplyRunning = true,
                bulkApplyProgress = "Applying to ${selected.size} table(s)..."
            )
        }

        bulkJob?.cancel()
        bulkJob = viewModelScope.launch {
            val (successCount, failures, skippedUninitialized) = withContext(session.dispatchers.io) {
                val failures = mutableListOf<String>()
                val skipped = mutableListOf<String>()
                val prepared = mutableListOf<Pair<RkwTableWithData, Map3d>>()
                val definitions = selected.map { it.tableDefinition }
                val onBase = session.calibration.readTablesFromBin(sourceBin, definitions)

                for ((index, table) in selected.withIndex()) {
                    try {
                        val baseMap = onBase.getOrThrow()[index].second
                            .takeIf { it.zAxis.isNotEmpty() }
                            ?: error("$sourceLabel's BIN does not hold this table")
                        if (FuelTrimBulkApply.isUninitializedErasedFlash(table.tableDefinition, baseMap)) {
                            skipped.add(table.metadata.displayLabel)
                            continue
                        }
                        val corrected = FuelTrimBulkApply.applyCorrections(
                            baseMap,
                            diag.corrections,
                            diag.rpmBins,
                            diag.loadBins
                        )
                        val z = Array(baseMap.zAxis.size) { r ->
                            Array(baseMap.zAxis[r].size) { c ->
                                when {
                                    (r to c) in kept -> baseMap.zAxis[r][c]
                                    corrected.zAxis[r][c] != baseMap.zAxis[r][c] -> corrected.zAxis[r][c]
                                    else -> baseMap.zAxis[r][c]
                                }
                            }
                        }
                        prepared.add(table to Map3d(emptyArray(), emptyArray(), z))
                    } catch (e: Exception) {
                        failures.add("${table.metadata.displayLabel}: ${e.message ?: e.javaClass.simpleName}")
                    }
                }

                var ok = 0
                if (failures.isEmpty() && prepared.isNotEmpty()) {
                    val batch = prepared.map { (table, zOnly) -> table.tableDefinition to zOnly }
                    try {
                        session.binWriter.writeBatchToFile(draftBin, batch)
                        ok = prepared.size
                    } catch (batchErr: Exception) {
                        for ((table, zOnly) in prepared) {
                            try {
                                session.binWriter.checkBatch(draftBin, listOf(table.tableDefinition to zOnly))
                            } catch (e: Exception) {
                                failures.add("${table.metadata.displayLabel}: ${e.message ?: e.javaClass.simpleName}")
                            }
                        }
                        if (failures.isEmpty()) {
                            failures.add(batchErr.message ?: batchErr.javaClass.simpleName)
                        }
                    }
                }
                Triple(ok, failures, skipped)
            }

            ensureActive()
            val skippedNote = if (skippedUninitialized.isNotEmpty()) {
                " (skipped ${skippedUninitialized.size} uninitialized 0xFFFF slot(s): ${skippedUninitialized.joinToString(", ")})"
            } else ""
            val progressText = when {
                failures.isNotEmpty() ->
                    "⚠ $successCount succeeded, ${failures.size} failed$skippedNote:\n" +
                        failures.joinToString("\n") { "• $it" }
                successCount == 0 && skippedUninitialized.isNotEmpty() ->
                    "⚠ No initialized tables applied$skippedNote"
                else ->
                    "✓ Applied corrections to $successCount table(s)$skippedNote"
            }
            // Refresh calibration state atomically alongside bulkApplyProgress so
            // rereadPending / canWrite never lag behind the completion banner.
            rebuildDerivedState {
                it.copy(
                    bulkApplyProgress = progressText,
                    bulkApplyRunning = false
                )
            }
        }
    }

    private fun analyzeLoadedData(
        logData: Map<Med17LogFileContract.Header, List<Double>>,
        settings: FuelTrimSettings
    ): FuelTrimDiagnosticResult {
        val inputRkw = _uiState.value.inputRkw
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

    private fun readParentRkw(baseBin: File?, rkwDef: TableDefinition?): Map3d? {
        val key = baseBin to rkwDef
        if (key == cachedParentKey) return cachedParentRkw
        cachedParentKey = key
        cachedParentRkw = if (baseBin == null || rkwDef == null || !baseBin.isFile) {
            null
        } else {
            session.calibration.readTablesFromBin(baseBin, listOf(rkwDef))
                .getOrNull()?.firstOrNull()?.second?.takeIf { it.zAxis.isNotEmpty() }
        }
        return cachedParentRkw
    }

    private fun rebuildDerivedState(
        mutate: (FuelTrimUiState) -> FuelTrimUiState = { it }
    ) {
        val cal = session.calibration.state.value
        latestCalibration = cal
        val rkwPair = session.calibration.findMap(CalibrationMapSlot.RKW)
        val inputRkw = rkwPair?.second
        val rkwDef = rkwPair?.first
        val rkwMetadata = rkwDef?.let { RkwTableMetadata.parse(it.tableName, it.tableDescription) }
        val mapSwitchWarning = FuelTrimUiMapper.mapSwitchWarning(cal.tables, rkwPair)
        val availableRkwTables = FuelTrimBulkApply.enumerateRkwTables(cal.tables)
        val availableNames = availableRkwTables.map { it.tableDefinition.tableName }.toSet()
        val binPath = cal.binFile?.absolutePath ?: ""
        val binName = cal.binFile?.name ?: ""
        val bulkKey = binPath to availableNames

        _uiState.update { prev ->
            val state = mutate(prev)
            val draft = (state.writeTarget as? WriteTarget.ToDraft)?.draft
            val base = FuelTrimBase.resolve(currentLogRevisions, draft?.number, draft?.parent)
            val baseRevision = (base as? FuelTrimBase.OfRevision)?.number
            val baseLabel = (base as? FuelTrimBase.OfRevision)?.label
            val baseBin = baseRevision?.let { rev -> currentCarId?.let { cid -> session.calibration.findRevisionBin(cid, rev) } }
            val parentRkw = readParentRkw(baseBin, rkwDef)
            val baseProblem = when {
                base is FuelTrimBase.Refused -> base.reason
                baseLabel != null && rkwDef != null && inputRkw != null && parentRkw == null ->
                    "$baseLabel's BIN does not hold ${rkwDef.tableName}."
                parentRkw != null && inputRkw != null && !FuelTrimUiMapper.sameShape(parentRkw, inputRkw) ->
                    "The draft's rk_w axes differ from $baseLabel's, so a correction cannot be carried across."
                else -> null
            }
            val gridParent = if (baseProblem == null) parentRkw else null
            val proposedZ = if (gridParent == null || inputRkw == null) null else {
                FuelTrimProposal.proposed(
                    base = gridParent.zAxis,
                    corrections = state.trimResult?.corrections ?: emptyArray(),
                    kept = state.keptCells
                )
            }
            val gridData = if (gridParent == null || proposedZ == null) null else {
                FuelTrimGridData(gridParent.yAxis, gridParent.xAxis, gridParent.zAxis, proposedZ)
            }
            val inspection = FuelTrimUiMapper.mapInspection(
                selectedCell = state.selectedCell,
                gridData = gridData,
                diagnosticResult = state.diagnosticResult,
                inputRkw = inputRkw,
                settings = state.settings,
                keptCells = state.keptCells
            )

            val changedCells: Int? = if (rkwDef == null || proposedZ == null || draft == null || state.trimResult == null) {
                null
            } else {
                session.binWriter.changedCellCount(draft.binFile, rkwDef, Map3d(emptyArray(), emptyArray(), proposedZ))
                    .getOrNull()
            }
            val writeLabelText = FuelTrimUiMapper.formatWriteLabel(state.writeTarget, changedCells)
            val canWrite = cal.binLoaded && !cal.isReading && rkwPair != null &&
                proposedZ != null && state.trimResult != null && baseProblem == null && !cal.isRereadPending

            val bulkChanged = lastBulkKey != bulkKey
            lastBulkKey = bulkKey
            val nextSelectedTables = when {
                bulkChanged && state.selectActiveSwitchOnly -> {
                    val idx = state.mapSwitchDetection?.index ?: state.activeSwitchIndexText.toIntOrNull()
                    if (idx != null) FuelTrimBulkApply.selectByMapSwitchIndex(availableRkwTables, idx) else emptySet()
                }
                bulkChanged -> if (availableRkwTables.size > 1) FuelTrimBulkApply.selectAll(availableRkwTables) else emptySet()
                state.selectedTables.isEmpty() && availableRkwTables.size > 1 && !state.selectActiveSwitchOnly ->
                    FuelTrimBulkApply.selectAll(availableRkwTables)
                else -> state.selectedTables
            }
            val nextBulkProgress = if (bulkChanged) null else state.bulkApplyProgress

            state.copy(
                binLoaded = cal.binLoaded,
                binFileName = binName,
                binFilePath = binPath,
                binReading = cal.isReading,
                rereadPending = cal.isRereadPending,
                rkwPair = rkwPair,
                rkwMetadata = rkwMetadata,
                mapSwitchWarning = mapSwitchWarning,
                baseRevision = baseRevision,
                baseLabel = baseLabel,
                baseBin = baseBin,
                baseProblem = baseProblem,
                gridParent = gridParent,
                proposedZ = proposedZ,
                gridData = gridData,
                inspection = inspection,
                changedCellCount = changedCells,
                writeLabelText = writeLabelText,
                canWrite = canWrite,
                availableRkwTables = availableRkwTables,
                selectedTables = nextSelectedTables,
                bulkApplyProgress = nextBulkProgress
            )
        }
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
