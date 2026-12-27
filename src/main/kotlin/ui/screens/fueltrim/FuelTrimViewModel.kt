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
import domain.model.range.RangeQuantity
import domain.model.range.RangeResample
import domain.model.sharedaxis.PastTop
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
import ui.components.resolveDefaultMapSwitch
import ui.components.parseDecimalOrNull
import java.io.Closeable
import java.io.File

private const val FUEL_TRIM_WAITING_FOR_REREAD = "Waiting for the BIN to re-read"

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
    val gridView: FuelTrimView = FuelTrimView.PROPOSED,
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
    val canWrite: Boolean = false,
    val writeOutcome: BinWriteOutcome? = null,
    val availableRkwTables: List<RkwTableWithData> = emptyList(),
    val selectedTables: Set<String> = emptySet(),
    /** The map switches the rk_w tables of this file come in; empty where there are no copies. */
    val switches: List<Int> = emptyList(),
    val selectedSwitch: Int = 0,
    /** False writes every rk_w table, true only those of [selectedSwitch]. */
    val selectActiveSwitchOnly: Boolean = true,
    /** How many tables a write would change, without the erased slots. */
    val writeTableCount: Int = 0,
    /** Whether any table of the write differs from what the draft holds. */
    val hasChangeToWrite: Boolean = false,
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
                    "map-switch variant (e.g. \"${suggested.first.tableName}\") in Setup."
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

    /** Guards a rebuild and what it keeps from the one before it. */
    private val rebuildLock = Any()
    private var latestCalibration: CalibrationState = session.calibration.state.value
    private var currentCarId: String? = session.context.car?.id
    private var currentLogRevisions: Set<Int> = emptySet()
    private var currentSameFuelRevisions: Set<Int> = emptySet()
    private var currentReferenceRevision: Int? = null
    private var analysedSignature: String? = null
    private var lastBaseDraftKey: Pair<Int?, Int?>? = null
    private var cachedBaseKey: Pair<File?, List<TableDefinition>>? = null
    private var cachedBaseTables: Map<TableDefinition, Map3d> = emptyMap()
    private var lastWotExcludedCount: Int = 0
    private var lastTablesKey: Pair<String, Set<String>>? = null
    private var lastTableNames: Set<String> = emptySet()
    private var lastSelectionKey: List<Any?>? = null
    private var cachedDraftDiffKey: List<Any?>? = null
    private var cachedDraftDiff = false

    /** The user chose a map switch for this file; until then the log's switch is offered. */
    private var switchPicked = false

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
        writeTarget: WriteTarget,
        sameFuelRevisions: Set<Int> = emptySet(),
        referenceRevision: Int? = null,
    ) {
        currentCarId = carId
        currentLogRevisions = logRevisions
        currentSameFuelRevisions = sameFuelRevisions
        currentReferenceRevision = referenceRevision
        val draftNumber = writeTarget.draftNumber
        val base = resolveBase(draftNumber, writeTarget.draftParent)
        val baseRevision = (base as? FuelTrimBase.OfRevision)?.number
        val baseDraftKey = baseRevision to draftNumber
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
                        // One publish: the log and the map switch it selects are never shown apart.
                        rebuildDerivedState { state ->
                            ensureActive() // A newer load may have started while this one waited for its turn.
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
                    }
                    is FuelTrimLogOutcome.Failed -> {
                        ensureActive()
                        publishLoadFailure(outcome.message)
                    }
                }
            } catch (_: CancellationException) {
                // Superseded by newer load or car close.
            } catch (e: Exception) {
                publishLoadFailure(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** A read that failed leaves nothing to write; the cell the user is looking at stays selected. */
    private fun publishLoadFailure(message: String) {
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
                logStatus = "Error: $message",
                showProgress = false
            )
        }
        rebuildDerivedState()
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
        // The rows analysed are now that switch's, so the write goes there unless another one is picked afterwards.
        if (targetSwitch != null) switchPicked = false
        val updated = _uiState.value.settings.copy(targetMapSwitch = targetSwitch)
        val label = if (targetSwitch == null) "Reanalyzed (all switches)" else "Reanalyzed (switch $targetSwitch)"
        reanalyzeWithSettings(updated, label, clearSelection = true)
    }

    /** Applies what the filter fields hold; with [onlyIfChanged], nothing is analysed again when it is what is in use. */
    fun applySettingsFromInputs(onlyIfChanged: Boolean = false): Boolean {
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
        if (onlyIfChanged && updated == state.settings) return true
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

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun selectMapSwitch(index: Int) {
        switchPicked = true
        _uiState.update { it.copy(selectedSwitch = index) }
        rebuildDerivedState()
    }

    /** True writes the selected map switch's tables, false every rk_w table. */
    fun setSelectActiveSwitchOnly(activeOnly: Boolean) {
        _uiState.update { it.copy(selectActiveSwitchOnly = activeOnly) }
        rebuildDerivedState()
    }

    fun toggleBulkTable(tableName: String, checked: Boolean) {
        _uiState.update { state ->
            val next = if (checked) state.selectedTables + tableName else state.selectedTables - tableName
            state.copy(selectedTables = next)
        }
        rebuildDerivedState()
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
        rebuildDerivedState()
    }

    /**
     * Writes the correction into every selected rk_w table of the draft as one batch: each table is its own
     * copy in the base revision plus the correction. Refused at once when the BIN or its definitions are no
     * longer the ones on screen (#288).
     */
    fun executeBulkApply(asked: WriteTarget = _uiState.value.writeTarget) {
        val state = _uiState.value
        if (state.writeTarget != asked) {
            publishWriteOutcome(BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED))
            return
        }
        val diag = state.diagnosticResult ?: return
        val selected = writeTargets(state)
        if (selected.isEmpty()) return

        val target = session.binWriter.resolveWriteTarget()
        val sourceBin = state.baseBin
        val sourceLabel = state.baseLabel
        val refusal = liveRefusal(state, target, selected)
            ?: state.baseProblem
            ?: if (sourceBin == null || sourceLabel == null) "No revision to correct from." else null
        val draftBin = target.destinationSource(session.calibration.state.value.binFile)
        if (refusal != null || draftBin == null || sourceBin == null || sourceLabel == null) {
            _uiState.update { it.copy(bulkApplyProgress = null) }
            publishWriteOutcome(BinWriteOutcome.Error(refusal ?: "No draft to write to."))
            return
        }
        val kept = state.keptCells
        _uiState.update {
            it.copy(
                bulkApplyRunning = true,
                writeOutcome = null,
                bulkApplyProgress = "Applying to ${selected.size} table(s)..."
            )
        }
        rebuildDerivedState()
        val drafted = session.calibration.state.value.tables.toMap()

        bulkJob?.cancel()
        bulkJob = viewModelScope.launch {
            val (successCount, failures, skippedUninitialized) = withContext(session.dispatchers.io) {
                val failures = mutableListOf<String>()
                val skipped = mutableListOf<String>()
                val prepared = mutableListOf<Pair<RkwTarget, Map3d>>()
                val onBase = session.calibration.readTablesFromBin(sourceBin, selected.map { it.definition })

                for ((index, table) in selected.withIndex()) {
                    try {
                        val baseMap = onBase.getOrThrow()[index].second
                            .takeIf { it.zAxis.isNotEmpty() }
                            ?: error("$sourceLabel's BIN does not hold this table")
                        if (FuelTrimBulkApply.isUninitializedErasedFlash(table.definition, baseMap)) {
                            skipped.add(table.label)
                            continue
                        }
                        val carried = onDraftAxes(table.definition, baseMap, drafted[table.definition])
                            ?: error(cannotBeCarried(sourceLabel))
                        val z = correctedZ(carried, diag, kept)
                        prepared.add(table to Map3d(emptyArray(), emptyArray(), z))
                    } catch (e: Exception) {
                        failures.add("${table.label}: ${e.message ?: e.javaClass.simpleName}")
                    }
                }

                var ok = 0
                if (failures.isEmpty() && prepared.isNotEmpty()) {
                    val batch = prepared.map { (table, zOnly) -> table.definition to zOnly }
                    when (val outcome = session.binWriter.writeBatchToDraft(batch, asked = asked)) {
                        BinWriteOutcome.Success -> ok = prepared.size
                        is BinWriteOutcome.Error -> {
                            if (outcome.message != WriteTarget.DRAFT_CHANGED) {
                                for ((table, zOnly) in prepared) {
                                    try {
                                        session.binWriter.checkBatch(draftBin, listOf(table.definition to zOnly))
                                    } catch (e: Exception) {
                                        failures.add("${table.label}: ${e.message ?: e.javaClass.simpleName}")
                                    }
                                }
                            }
                            if (failures.isEmpty()) failures.add(outcome.message)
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
                    bulkApplyRunning = false,
                    writeOutcome = BinWriteOutcome.Success.takeIf { failures.isEmpty() && successCount > 0 }
                )
            }
        }
    }

    private fun publishWriteOutcome(outcome: BinWriteOutcome) {
        rebuildDerivedState { it.copy(writeOutcome = outcome) }
    }

    /** Why a write computed from [state] must not run on what is loaded now, or null. */
    private fun liveRefusal(state: FuelTrimUiState, target: WriteTarget, writes: List<RkwTarget>): String? {
        val cal = session.calibration.state.value
        if (target is WriteTarget.Refused) return target.reason
        if (target != state.writeTarget) return WriteTarget.DRAFT_CHANGED
        if (cal.isReading || cal.isRereadPending) {
            return "$FUEL_TRIM_WAITING_FOR_REREAD. Nothing was written; press the write button again " +
                "once the table has refreshed."
        }
        val liveDefinitions = cal.tables.mapTo(HashSet()) { it.first }
        val changed = (cal.binFile?.absolutePath ?: "") != state.binFilePath ||
            writes.any { it.definition !in liveDefinitions }
        return if (changed) "The open BIN changed before this write ran. Nothing was written." else null
    }

    /** A table a write goes into, and how the screen names it. */
    private data class RkwTarget(val definition: TableDefinition, val label: String)

    /** The selected rk_w tables; a configured map that is not one of a named set is written on its own. */
    private fun writeTargets(state: FuelTrimUiState): List<RkwTarget> {
        if (state.availableRkwTables.isEmpty()) {
            val configured = state.rkwDef ?: return emptyList()
            return listOf(RkwTarget(configured, configured.tableName))
        }
        return state.availableRkwTables
            .filter { it.metadata.tableName in state.selectedTables }
            .map { RkwTarget(it.tableDefinition, it.metadata.displayLabel) }
    }

    /**
     * [base], a table of the logged revision, read at the breakpoints [draft] has it on, with Range's resampling and
     * rounding. Null when the two cannot be matched: another number of breakpoints, or axes that cannot be read.
     */
    private fun onDraftAxes(definition: TableDefinition, base: Map3d, draft: Map3d?): Map3d? {
        if (draft == null || FuelTrimUiMapper.sameShape(base, draft)) return base
        val sameCounts = base.xAxis.size == draft.xAxis.size && base.yAxis.size == draft.yAxis.size &&
            base.zAxis.map { it.size } == draft.zAxis.map { it.size }
        if (!sameCounts) return null
        return runCatching {
            RangeResample.onto(
                z = definition.zAxis,
                original = base,
                newX = draft.xAxis.takeUnless { it.contentEquals(base.xAxis) },
                newY = draft.yAxis.takeUnless { it.contentEquals(base.yAxis) },
                pastTop = PastTop.of(x = RangeQuantity.LOAD, y = RangeQuantity.RPM, ignition = false),
            )
        }.getOrNull()
    }

    private fun cannotBeCarried(baseLabel: String?) =
        "The draft's rk_w axes differ from $baseLabel's, so a correction cannot be carried across."

    /** The samples are sorted into the breakpoints of the configured map, so again once it has other ones. */
    private fun sortedOnItsAxes(state: FuelTrimUiState): FuelTrimUiState {
        val data = state.loadedLogData ?: return state
        val diag = state.diagnosticResult ?: return state
        val rkw = state.inputRkw ?: return state
        if (diag.rpmBins.contentEquals(rkw.yAxis.toDoubleArray()) &&
            diag.loadBins.contentEquals(rkw.xAxis.toDoubleArray())
        ) {
            return state
        }
        val again = analyzeLoadedData(data, state.settings, rkw)
        lastWotExcludedCount = FuelTrimUiMapper.wotExcludedCount(again)
        return state.copy(
            diagnosticResult = again,
            trimResult = again.toFuelTrimResult(),
            displayedWotExcludedCount = lastWotExcludedCount,
            keptCells = emptySet(),
            selectedCell = null,
            analysisVersion = state.analysisVersion + 1,
            logStatus = FuelTrimUiMapper.analysisStatus("Reanalyzed on the new rk_w axes", again, state.settings),
        )
    }

    /** [base] with the correction, kept cells left as they were: what is shown and what is written. */
    private fun correctedZ(
        base: Map3d,
        diag: FuelTrimDiagnosticResult?,
        kept: Set<FuelTrimCell>
    ): Array<Array<Double>> {
        val corrected = if (diag == null) base else {
            FuelTrimBulkApply.applyCorrections(base, diag.corrections, diag.rpmBins, diag.loadBins)
        }
        return Array(base.zAxis.size) { r ->
            Array(base.zAxis[r].size) { c -> if ((r to c) in kept) base.zAxis[r][c] else corrected.zAxis[r][c] }
        }
    }

    private fun analyzeLoadedData(
        logData: Map<Med17LogFileContract.Header, List<Double>>,
        settings: FuelTrimSettings,
        inputRkw: Map3d? = _uiState.value.inputRkw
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

    private fun resolveBase(draftNumber: Int?, draftParent: Int?): FuelTrimBase = FuelTrimBase.resolve(
        currentLogRevisions, draftNumber, draftParent, currentSameFuelRevisions, currentReferenceRevision
    )

    /** [definitions] as [baseBin] holds them, read once for each BIN and set of definitions. */
    private fun readBaseTables(baseBin: File?, definitions: List<TableDefinition>): Map<TableDefinition, Map3d> {
        val key = baseBin to definitions
        if (key == cachedBaseKey) return cachedBaseTables
        cachedBaseKey = key
        cachedBaseTables = if (baseBin == null || definitions.isEmpty() || !baseBin.isFile) {
            emptyMap()
        } else {
            session.calibration.readTablesFromBin(baseBin, definitions).getOrNull().orEmpty()
                .filter { it.second.zAxis.isNotEmpty() }
                .toMap()
        }
        return cachedBaseTables
    }

    /**
     * Works the page out again, one caller at a time: the re-read and the end of a write come from two threads, and
     * the later one must publish what it reads now, not what it read before it waited.
     */
    private fun rebuildDerivedState(
        mutate: (FuelTrimUiState) -> FuelTrimUiState = { it }
    ) {
        synchronized(rebuildLock) { rebuildDerivedStateLocked(mutate) }
    }

    private fun rebuildDerivedStateLocked(mutate: (FuelTrimUiState) -> FuelTrimUiState) {
        val cal = session.calibration.state.value
        latestCalibration = cal
        val rkwPair = session.calibration.findMap(CalibrationMapSlot.RKW)
        val inputRkw = rkwPair?.second
        val rkwDef = rkwPair?.first
        val rkwMetadata = rkwDef?.let { RkwTableMetadata.parse(it.tableName, it.tableDescription) }
        val availableRkwTables = FuelTrimBulkApply.enumerateRkwTables(cal.tables)
        val availableNames = availableRkwTables.map { it.tableDefinition.tableName }.toSet()
        val switches = availableRkwTables
            .filter { it.metadata.isMapSwitch && it.metadata.mapSwitchIndex >= 0 }
            .map { it.metadata.mapSwitchIndex }
            .distinct()
            .sorted()
        val binPath = cal.binFile?.absolutePath ?: ""
        val binName = cal.binFile?.name ?: ""
        val tablesKey = binPath to availableNames

        // A picked switch outlives a re-read and a new draft; other tables mean another definition.
        if (availableNames.isNotEmpty()) {
            if (lastTableNames != availableNames) switchPicked = false
            lastTableNames = availableNames
        }
        // The update below runs again when the page changes meanwhile (a click, a typed filter), so what this
        // rebuild compares with is read before it and replaced only after it.
        val previousTablesKey = lastTablesKey
        val previousSelectionKey = lastSelectionKey
        var publishedSelectionKey = previousSelectionKey

        _uiState.update { prev ->
            val mutated = mutate(prev)
            // With no tables (a BIN being read again) the switch stays.
            val selectedSwitch = when {
                switches.isEmpty() || (switchPicked && mutated.selectedSwitch in switches) -> mutated.selectedSwitch
                else -> resolveDefaultMapSwitch(switches, mutated.settings.targetMapSwitch ?: mutated.mapSwitchDetection?.index)
            }
            val tablesChanged = previousTablesKey != tablesKey
            val selectionKey = listOf(tablesKey, mutated.selectActiveSwitchOnly, selectedSwitch, rkwDef)
            val firstWrite = previousTablesKey != null && previousTablesKey.second == availableNames &&
                cal.firstDraftWrite?.moves(File(previousTablesKey.first), cal.binFile) == true
            val comparableSelection = if (firstWrite) {
                listOf(previousTablesKey, mutated.selectActiveSwitchOnly, selectedSwitch, rkwDef)
            } else {
                selectionKey
            }
            val selectionChanged = previousSelectionKey != comparableSelection
            publishedSelectionKey = selectionKey
            val selectedTables = when {
                !selectionChanged -> mutated.selectedTables
                availableRkwTables.isEmpty() -> emptySet()
                switches.isNotEmpty() && mutated.selectActiveSwitchOnly ->
                    FuelTrimBulkApply.selectByMapSwitchIndex(availableRkwTables, selectedSwitch)
                else -> FuelTrimBulkApply.selectAll(availableRkwTables)
            }
            val state = sortedOnItsAxes(
                mutated.copy(
                    rkwPair = rkwPair,
                    availableRkwTables = availableRkwTables,
                    selectedTables = selectedTables,
                    switches = switches,
                    selectedSwitch = selectedSwitch,
                    bulkApplyProgress = if (tablesChanged) null else mutated.bulkApplyProgress
                )
            )

            val base = resolveBase(state.writeTarget.draftNumber, state.writeTarget.draftParent)
            val baseRevision = (base as? FuelTrimBase.OfRevision)?.number
            val baseLabel = (base as? FuelTrimBase.OfRevision)?.label
            val baseBin = baseRevision?.let { rev -> currentCarId?.let { cid -> session.calibration.findRevisionBin(cid, rev) } }
            val targets = writeTargets(state)
            val definitions = (listOfNotNull(rkwDef) + targets.map { it.definition }).distinct()
            val onBase = readBaseTables(baseBin, definitions)
            val erased = targets.filter { t ->
                onBase[t.definition]?.let { FuelTrimBulkApply.isUninitializedErasedFlash(t.definition, it) } == true
            }.map { it.definition }.toSet()
            val writable = targets.map { it.definition }.filter { it !in erased }

            // The grid shows the configured map while the write covers it, else the first table that is written.
            val shownDef = if (rkwDef == null || targets.isEmpty() || targets.any { it.definition == rkwDef }) {
                rkwDef
            } else {
                availableRkwTables
                    .filter { it.tableDefinition in writable }
                    .minWithOrNull(compareBy({ it.metadata.hoVariant }, { it.metadata.fuelType }, { it.metadata.tableName }))
                    ?.tableDefinition ?: rkwDef
            }
            val shownCurrent = shownDef?.let { def -> cal.tables.firstOrNull { it.first == def }?.second } ?: inputRkw
            val parentRkw = shownDef?.let { onBase[it] }
            // Each table of the logged revision on the axes the draft has it on: what the correction applies to.
            val drafted = cal.tables.toMap()
            val carried = definitions.mapNotNull { def ->
                onBase[def]?.let { onDraftAxes(def, it, drafted[def]) }?.let { def to it }
            }.toMap()
            val unmatched = (listOfNotNull(shownDef) + writable).any { it in onBase && it !in carried }
            val baseProblem = when {
                base is FuelTrimBase.Refused -> base.reason
                baseLabel != null && shownDef != null && shownCurrent != null && parentRkw == null ->
                    "$baseLabel's BIN does not hold ${shownDef.tableName}."
                unmatched -> cannotBeCarried(baseLabel)
                else -> null
            }
            val gridParent = if (baseProblem == null) shownDef?.let { carried[it] } else null
            val proposedZ = gridParent?.let { correctedZ(it, state.diagnosticResult, state.keptCells) }
            val gridData = if (gridParent == null || proposedZ == null) null else {
                FuelTrimGridData(
                    rpm = gridParent.yAxis,
                    load = gridParent.xAxis,
                    parent = gridParent.zAxis,
                    proposed = proposedZ,
                    current = shownCurrent?.zAxis ?: gridParent.zAxis,
                    samples = state.diagnosticResult?.diagnostics,
                )
            }
            val inspection = FuelTrimUiMapper.mapInspection(
                selectedCell = state.selectedCell,
                gridData = gridData,
                diagnosticResult = state.diagnosticResult,
                inputRkw = shownCurrent,
                settings = state.settings,
                keptCells = state.keptCells
            )

            val draftBin = state.writeTarget.destinationSource(cal.binFile)
            val changedCells: Int? = if (shownDef == null || proposedZ == null || draftBin == null || state.trimResult == null) {
                null
            } else {
                session.binWriter.changedCellCount(draftBin, shownDef, Map3d(emptyArray(), emptyArray(), proposedZ))
                    .getOrNull()
            }
            val others = writable.filter { it != shownDef }
            val hasChange = when {
                draftBin == null || state.trimResult == null -> false
                changedCells != 0 && shownDef in writable -> true
                else -> differsFromDraft(draftBin, others, carried, state)
            }
            val canWrite = cal.binLoaded && !cal.isReading && rkwPair != null && !state.bulkApplyRunning &&
                proposedZ != null && state.trimResult != null && baseProblem == null && !cal.isRereadPending

            state.copy(
                binLoaded = cal.binLoaded,
                binFileName = binName,
                binFilePath = binPath,
                binReading = cal.isReading,
                rereadPending = cal.isRereadPending,
                rkwMetadata = rkwMetadata,
                baseRevision = baseRevision,
                baseLabel = baseLabel,
                baseBin = baseBin,
                baseProblem = baseProblem,
                gridParent = gridParent,
                proposedZ = proposedZ,
                gridData = gridData,
                inspection = inspection,
                changedCellCount = changedCells,
                hasChangeToWrite = hasChange,
                writeTableCount = writable.size,
                canWrite = canWrite
            )
        }
        lastTablesKey = tablesKey
        lastSelectionKey = publishedSelectionKey
    }

    private fun differsFromDraft(
        draftBin: File,
        definitions: List<TableDefinition>,
        onBase: Map<TableDefinition, Map3d>,
        state: FuelTrimUiState
    ): Boolean {
        if (definitions.isEmpty()) return false
        // Each table is read from the draft; only a change of the draft or of the correction asks again.
        val key = listOf(
            draftBin.path, draftBin.lastModified(), draftBin.length(), session.binWriter.commitCount.value,
            state.analysisVersion, state.keptCells, definitions, cachedBaseKey
        )
        if (key == cachedDraftDiffKey) return cachedDraftDiff
        cachedDraftDiffKey = key
        cachedDraftDiff = definitions.any { def ->
            val base = onBase[def] ?: return@any true
            val z = correctedZ(base, state.diagnosticResult, state.keptCells)
            session.binWriter.changedCellCount(draftBin, def, Map3d(emptyArray(), emptyArray(), z))
                .getOrNull() != 0
        }
        return cachedDraftDiff
    }

    override fun close() {
        viewModelScope.cancel()
    }
}

private val WriteTarget.draftNumber: Int?
    get() = when (this) {
        is WriteTarget.ToDraft -> draft.number
        is WriteTarget.ToNewDraft -> number
        is WriteTarget.Refused -> null
    }

private val WriteTarget.draftParent: Int?
    get() = when (this) {
        is WriteTarget.ToDraft -> draft.parent
        is WriteTarget.ToNewDraft -> parent
        is WriteTarget.Refused -> null
    }

private fun WriteTarget.destinationSource(openBin: File?): File? = when (this) {
    is WriteTarget.ToDraft -> draft.binFile
    is WriteTarget.ToNewDraft -> openBin
    is WriteTarget.Refused -> null
}
