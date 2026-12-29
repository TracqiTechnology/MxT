package ui.screens.fueltrim

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.CellEdits
import domain.math.map.Map3d
import domain.math.with
import domain.model.fueltrim.CellReason
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimAxes
import domain.model.fueltrim.FuelTrimAxisKey
import domain.model.fueltrim.FuelTrimAxisRow
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimCell
import domain.model.fueltrim.FuelTrimDiagnosticResult
import domain.model.fueltrim.FuelTrimProposal
import domain.model.fueltrim.FuelTrimResult
import domain.model.fueltrim.FuelTrimSettings
import domain.model.fueltrim.RkwTableWithData
import domain.model.med17.switches.Med17FuelSwitchSelection
import domain.model.med17.switches.Med17FuelTrimFactors
import domain.model.med17.switches.fuelSwitchSelection
import domain.model.med17.switches.saveFuelSwitchSelection
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.FuelTrimLogOutcome
import domain.session.CarSession
import domain.session.FuelTrimBase
import domain.session.FuelTrimPlan
import domain.session.fuelTrimFileMaxLoad
import domain.session.planFuelTrim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    val baseRevision: Int? = null,
    val baseLabel: String? = null,
    val baseBin: File? = null,
    val baseProblem: String? = null,
    val gridData: FuelTrimGridData? = null,
    val inspection: CellInspection? = null,
    val keptCells: Set<FuelTrimCell> = emptySet(),
    val selectedCell: Pair<Int, Int>? = null,
    val gridView: FuelTrimView = FuelTrimView.PROPOSED,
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
    val switches: List<Int> = emptyList(),
    val selectedSwitches: Set<Int> = emptySet(),
    val allSwitches: Boolean = true,
    val axisRows: List<FuelTrimAxisRow> = emptyList(),
    val axisProblem: String? = null,
    val plannedLoadTop: Double? = null,
    val writeNotes: List<String> = emptyList(),
    val constantNote: String? = null,
    val writeNames: List<String> = emptyList(),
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

    private val rebuildLock = Any()
    private var currentCarId: String? = session.context.car?.id
    private var currentLogRevisions: Set<Int> = emptySet()
    private var currentSameFuelRevisions: Set<Int> = emptySet()
    private var currentReferenceRevision: Int? = null
    private var analysedSignature: String? = null
    private var analysisStatusPrefix: String? = null
    private var loadJob: Job? = null

    private var axisEdits = emptyMap<FuelTrimAxisKey, CellEdits>()
    private var cachedAxes: Pair<List<Any?>, FuelTrimAxes>? = null
    private var cachedPlan: Pair<List<Any?>, FuelTrimPlan>? = null
    private var cachedBase: Pair<BaseRead, Result<List<Pair<TableDefinition, Map3d>>>>? = null
    private var planned: FuelTrimPlan? = null
    private var plannedCalibration: CalibrationState = session.calibration.state.value

    private data class BaseRead(val file: File, val modified: Long, val definitions: List<TableDefinition>)

    init {
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { rebuild() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hardware.map { it.fuelSwitchSelection }.distinctUntilChanged().collect { rebuild() }
        }
    }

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
        synchronized(rebuildLock) {
            val before = _uiState.value
            val carChanged = currentCarId != carId
            val targetChanged = before.writeTarget.draftNumber != writeTarget.draftNumber ||
                before.writeTarget.draftParent != writeTarget.draftParent
            currentCarId = carId
            currentLogRevisions = logRevisions
            currentSameFuelRevisions = sameFuelRevisions
            currentReferenceRevision = referenceRevision
            if (carChanged) axisEdits = emptyMap()
            val willLoad = logSignature != null && hasLogs &&
                (logSignature != analysedSignature || (!before.showProgress && before.loadedLogData == null))
            val clear = logSignature != null && !hasLogs
            if (carChanged || clear || willLoad) {
                loadJob?.cancel()
                analysedSignature = null
                analysisStatusPrefix = null
            }
            rebuild { state ->
                val reset = carChanged || targetChanged || clear
                state.copy(
                    writeTarget = writeTarget,
                    keptCells = if (reset) emptySet() else state.keptCells,
                    selectedCell = if (reset) null else state.selectedCell,
                    loadedLogData = if (clear || carChanged || willLoad) null else state.loadedLogData,
                    logStatus = if (clear || carChanged) null else state.logStatus,
                    showProgress = !clear && !carChanged && state.showProgress,
                )
            }
            if (willLoad && _uiState.value.rkwPair != null) {
                analysedSignature = logSignature
                loadFiles(logFiles)
            }
        }
    }

    fun loadFiles(files: List<File>) {
        synchronized(rebuildLock) {
            loadJob?.cancel()
            analysisStatusPrefix = null
            rebuild {
                it.copy(
                    showProgress = true, logStatus = "Loading ${files.size} file(s)...",
                    loadedLogData = null, keptCells = emptySet(),
                    bulkApplyProgress = null, writeOutcome = null,
                )
            }
            loadJob = viewModelScope.launch {
                try {
                    when (val outcome = session.logs.loadFuelTrimFiles(files)) {
                        is FuelTrimLogOutcome.Loaded -> {
                            val loadContext = currentCoroutineContext()
                            rebuild { state ->
                                loadContext.ensureActive()
                                val skipped = if (outcome.skipped.isEmpty()) "" else
                                    " (skipped ${outcome.skipped.size} incomplete log(s))"
                                analysisStatusPrefix = "✓ Loaded ${outcome.loadedCount} file(s)$skipped"
                                state.copy(loadedLogData = outcome.mergedData, showProgress = false)
                            }
                        }
                        is FuelTrimLogOutcome.Failed -> publishLoadFailure(outcome.message)
                    }
                } catch (_: CancellationException) {
                    // A newer load owns the page.
                } catch (exception: Exception) {
                    publishLoadFailure(exception.message ?: exception.javaClass.simpleName)
                }
            }
        }
    }

    private suspend fun publishLoadFailure(message: String) {
        val loadContext = currentCoroutineContext()
        rebuild { state ->
            loadContext.ensureActive()
            analysisStatusPrefix = null
            state.copy(
                loadedLogData = null, keptCells = emptySet(),
                showProgress = false, logStatus = "Error: $message",
            )
        }
    }

    fun clearLogs() = rebuild {
        loadJob?.cancel()
        analysedSignature = null
        analysisStatusPrefix = null
        it.copy(
            loadedLogData = null, selectedCell = null, keptCells = emptySet(),
            showProgress = false, logStatus = "Cleared",
        )
    }

    fun selectCell(row: Int, col: Int) = rebuild { it.copy(selectedCell = row to col) }
    fun keepSelectedCell() = rebuild { state ->
        state.selectedCell?.let { state.copy(keptCells = state.keptCells + it) } ?: state
    }
    fun undoKeepSelectedCell() = rebuild { state ->
        state.selectedCell?.let { state.copy(keptCells = state.keptCells - it) } ?: state
    }

    fun selectGridView(view: FuelTrimView) = rebuild { it.copy(gridView = view) }

    fun updateTrimThresholdText(value: String) = editUi { it.copy(trimThresholdText = value) }
    fun updateMinimumSamplesText(value: String) = editUi { it.copy(minimumSamplesText = value) }
    fun updateOutlierToleranceText(value: String) = editUi { it.copy(outlierToleranceText = value) }
    fun updateMaximumRpmChangeText(value: String) = editUi { it.copy(maximumRpmChangeText = value) }
    fun updateLambdaDeviationText(value: String) = editUi { it.copy(lambdaDeviationText = value) }

    fun setRequireClosedLoopWhenAvailable(enabled: Boolean) =
        editUi { it.copy(settings = it.settings.copy(requireClosedLoopWhenAvailable = enabled)) }

    fun setIncludeWotWideband(enabled: Boolean) =
        editUi { it.copy(settings = it.settings.copy(includeWotWideband = enabled)) }

    fun enableWotWidebandQuick() {
        synchronized(rebuildLock) {
            applySettings(_uiState.value.settings.copy(includeWotWideband = true), "Reanalyzed (WOT wideband enabled)")
        }
    }

    fun applySettingsFromInputs(onlyIfChanged: Boolean = false): Boolean = synchronized(rebuildLock) {
        val state = _uiState.value
        val updated = try {
            state.settings.copy(
                trimThresholdPercent = FuelTrimUiMapper.parseDoubleSetting(state.trimThresholdText, "Trim threshold"),
                minimumSamples = FuelTrimUiMapper.parseIntSetting(state.minimumSamplesText, "Minimum samples"),
                outlierTolerancePercent = FuelTrimUiMapper.parseDoubleSetting(state.outlierToleranceText, "Outlier tolerance"),
                maximumRpmChangePerSecond = FuelTrimUiMapper.parseDoubleSetting(state.maximumRpmChangeText, "Max RPM/s"),
                maximumLambdaDeviation = FuelTrimUiMapper.parseDoubleSetting(state.lambdaDeviationText, "Max lambda deviation"),
            )
        } catch (exception: IllegalArgumentException) {
            editUi { it.copy(settingsError = exception.message, logStatus = "Settings error: ${exception.message}") }
            return@synchronized false
        }
        if (!onlyIfChanged || updated != session.settings.loadFuelTrimSettings()) applySettings(updated, "Reanalyzed")
        true
    }

    private fun applySettings(settings: FuelTrimSettings, prefix: String) {
        session.settings.saveFuelTrimSettings(settings)
        rebuild {
            if (it.loadedLogData != null) analysisStatusPrefix = prefix
            it.copy(settings = settings, settingsError = null, selectedCell = null, keptCells = emptySet())
        }
    }

    fun clearSuccessWriteOutcome() {
        editUi { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun selectMapSwitches(selected: Set<Int>) {
        if (selected.isEmpty()) return
        synchronized(rebuildLock) {
            session.settings.saveFuelSwitchSelection(Med17FuelSwitchSelection(all = false, selected = selected))
        }
    }

    fun setAllMapSwitches(all: Boolean) {
        synchronized(rebuildLock) {
            val state = _uiState.value
            session.settings.saveFuelSwitchSelection(Med17FuelSwitchSelection(all, state.selectedSwitches))
        }
    }

    fun setAxisBreakpoints(key: FuelTrimAxisKey, values: List<Double>) = rebuild { state ->
        val axis = state.axisRows.firstOrNull { it.key == key }
        if (axis == null || state.bulkApplyRunning || values.size != axis.proposed.size) return@rebuild state
        val edits = CellEdits.between(axisMap(axis.proposed), axisMap(values))
        axisEdits = if (edits == null) axisEdits - key else axisEdits + (key to edits)
        state.copy(keptCells = emptySet())
    }

    fun resetAxis(key: FuelTrimAxisKey) = rebuild { state ->
        if (state.bulkApplyRunning) return@rebuild state
        axisEdits = axisEdits - key
        state.copy(keptCells = emptySet())
    }

    /** Uses exactly the batch shown by the page, after checking the BIN and definitions again. */
    fun executeBulkApply(asked: WriteTarget = _uiState.value.writeTarget) {
        synchronized(rebuildLock) {
            val state = _uiState.value
            if (state.bulkApplyRunning) return
            val plan = planned ?: return
            val snapshot = plannedCalibration
            val guard = liveRefusal(state, snapshot, asked)
            if (guard != null) {
                editUi { it.copy(writeOutcome = BinWriteOutcome.Error(guard)) }
                return
            }
            if (plan.writes.isEmpty() && plan.erased.isNotEmpty()) {
                editUi { it.copy(bulkApplyProgress = "⚠ No initialized tables applied${erasedNote(plan)}", writeOutcome = null) }
                return
            }
            if (!state.canWrite || plan.writes.isEmpty()) return

            editUi { it.copy(bulkApplyRunning = true, writeOutcome = null, canWrite = false) }
            viewModelScope.launch {
                val outcome = withContext(session.dispatchers.io) {
                    val refusal = liveRefusal(state, snapshot, asked)
                    if (refusal != null) BinWriteOutcome.Error(refusal) else {
                        session.binWriter.writeBatchToDraft(plan.writes, asked = asked).also { result ->
                            if (result == BinWriteOutcome.Success) {
                                plan.constants?.let {
                                    Med17FuelTrimFactors.recordTrimWrite(
                                        session.settings, session.binWriter, it.base, it.bank, it.multiplier, it.scalars,
                                    )
                                }
                            }
                        }
                    }
                }
                val file = snapshot.binFile
                val failures = if (outcome is BinWriteOutcome.Error && outcome.message != WriteTarget.DRAFT_CHANGED &&
                    plan.axes.writes.isEmpty() && file != null
                ) withContext(session.dispatchers.io) {
                    plan.writes.mapNotNull { (def, map) ->
                        runCatching { session.binWriter.checkBatch(file, listOf(def to map)) }
                            .exceptionOrNull()?.message?.let { "${def.tableName}: $it" }
                    }
                } else emptyList()
                rebuild {
                    val message = when (outcome) {
                        BinWriteOutcome.Success -> "✓ Applied corrections to ${plan.writes.size} table(s)${erasedNote(plan)}"
                        is BinWriteOutcome.Error -> if (failures.isEmpty()) "⚠ ${outcome.message}" else
                            "⚠ 0 succeeded, ${failures.size} failed:\n" + failures.joinToString("\n")
                    }
                    it.copy(bulkApplyProgress = message, bulkApplyRunning = false, writeOutcome = outcome)
                }
            }
        }
    }

    private fun erasedNote(plan: FuelTrimPlan): String = if (plan.erased.isEmpty()) "" else
        " (skipped ${plan.erased.size} uninitialized 0xFFFF slot(s): ${plan.erased.joinToString(", ")})"

    private fun liveRefusal(state: FuelTrimUiState, snapshot: CalibrationState, asked: WriteTarget): String? {
        val target = session.binWriter.resolveWriteTarget()
        if (target is WriteTarget.Refused) return target.reason
        if (target != state.writeTarget || asked != target) return WriteTarget.DRAFT_CHANGED
        val live = session.calibration.state.value
        if (live.isReading || live.isRereadPending) {
            return "$FUEL_TRIM_WAITING_FOR_REREAD. Nothing was written; press the write button again once the table has refreshed."
        }
        val prepared = session.binWriter.lastFirstDraftWrite?.moves(snapshot.binFile, live.binFile) == true &&
            asked is WriteTarget.ToNewDraft
        return if ((!prepared && live.binFile != snapshot.binFile) || live.tables != snapshot.tables ||
            live.definitionsInBin != snapshot.definitionsInBin || live.axisFamilies !== snapshot.axisFamilies ||
            live.readCommit != snapshot.readCommit
        ) "The open BIN changed before this write ran. Nothing was written." else null
    }

    private fun resolveBase(target: WriteTarget): FuelTrimBase = FuelTrimBase.resolve(
        currentLogRevisions, target.draftNumber, target.draftParent, currentSameFuelRevisions, currentReferenceRevision,
        draftIsOpen = target is WriteTarget.ToDraft,
    )

    private fun readBaseTables(bin: File, definitions: List<TableDefinition>): Result<List<Pair<TableDefinition, Map3d>>> {
        val key = BaseRead(bin, bin.lastModified(), definitions)
        cachedBase?.let { if (it.first == key) return it.second }
        val result = session.calibration.readTablesFromBin(bin, definitions)
        cachedBase = key to result
        return result
    }

    private fun editUi(mutate: (FuelTrimUiState) -> FuelTrimUiState) {
        synchronized(rebuildLock) { _uiState.update(mutate) }
    }

    /** Take calibration, logs, axis edits and correction targets from the same state before publishing. */
    private fun rebuild(mutate: (FuelTrimUiState) -> FuelTrimUiState = { it }) {
        synchronized(rebuildLock) {
            val state = mutate(_uiState.value)
            val calibration = session.calibration.state.value
            val previous = plannedCalibration
            val firstWrite = calibration.firstDraftWrite?.moves(previous.binFile, calibration.binFile) == true
            if ((previous.binFile != calibration.binFile && !firstWrite) ||
                (previous.tableDefinitions.isNotEmpty() && calibration.tableDefinitions.isNotEmpty() &&
                    previous.tableDefinitions != calibration.tableDefinitions)
            ) axisEdits = emptyMap()
            val base = resolveBase(state.writeTarget)
            val revision = base as? FuelTrimBase.OfRevision
            val file = revision?.let { rev -> currentCarId?.let { session.calibration.findRevisionBin(it, rev.number) } }
            val configured = session.calibration.findMapByStorageKey(CalibrationMapSlot.RKW.storageKey, calibration.tables)
            val selection = session.settings.fuelSwitchSelection()
            val baseProblem = (base as? FuelTrimBase.Refused)?.reason
            val axes = axesFor(calibration, state.loadedLogData)
            val key = listOf(calibration, configured?.first, axes, state.loadedLogData, state.settings, selection,
                file, revision?.label, baseProblem, state.keptCells)
            val plan = cachedPlan?.takeIf { it.first == key }?.second ?: planFuelTrim(
                calibration, configured?.first, null, state.loadedLogData, state.settings, selection,
                session.ecuModule.writeTargetPolicy, session.binWriter, file, ::readBaseTables,
                kept = state.keptCells, baseLabel = revision?.label, baseProblem = baseProblem, axisPlan = axes,
            ).also { cachedPlan = key to it }
            planned = plan
            plannedCalibration = calibration

            val shown = plan.grid
            val currentOnFileAxes = shown != null && state.gridView == FuelTrimView.CURRENT &&
                (!shown.current.xAxis.contentEquals(shown.parent.xAxis) || !shown.current.yAxis.contentEquals(shown.parent.yAxis))
            val grid = shown?.takeIf { plan.problem == null }?.let {
                if (currentOnFileAxes) FuelTrimGridData(
                    rpm = it.current.yAxis, load = it.current.xAxis, parent = it.current.zAxis, proposed = it.current.zAxis,
                ) else FuelTrimGridData(
                    rpm = it.parent.yAxis, load = it.parent.xAxis,
                    parent = it.parent.zAxis, proposed = it.proposed, current = it.current.zAxis,
                    samples = it.diagnostics?.diagnostics,
                    storedRpmTop = it.current.yAxis.lastOrNull(),
                    storedLoadTop = it.current.xAxis.lastOrNull(),
                    kept = state.keptCells,
                )
            }
            val diag = shown?.diagnostics
            val ref = shown?.let { it.table to it.current }
                ?: configured?.takeIf { pair -> plan.available.any { it.tableDefinition == pair.first } }
                ?: plan.available.firstOrNull()?.let { it.tableDefinition to it.map }
            val loadTop = ref?.let { (definition, stored) ->
                axes.writes.firstOrNull { it.first.zAxis.address == definition.zAxis.address }?.second
                    ?.xAxis?.lastOrNull() ?: stored.xAxis.lastOrNull()
            }
            val progress = analysisStatusPrefix?.let { prefix ->
                diag?.let { FuelTrimUiMapper.analysisStatus(prefix, it, state.settings) } ?: prefix
            } ?: state.logStatus
            val canWrite = calibration.binLoaded && !calibration.isReading && !calibration.isRereadPending &&
                !state.bulkApplyRunning && !state.showProgress && plan.problem == null &&
                progress?.startsWith("Error: ") != true &&
                (plan.writes.isNotEmpty() || diag != null)
            _uiState.value = state.copy(
                binLoaded = calibration.binLoaded, binFileName = calibration.binFile?.name.orEmpty(),
                binFilePath = calibration.binFile?.absolutePath.orEmpty(), binReading = calibration.isReading,
                rereadPending = calibration.isRereadPending,
                rkwPair = ref, baseRevision = revision?.number, baseLabel = revision?.label, baseBin = file,
                baseProblem = plan.problem, gridData = grid, diagnosticResult = diag, trimResult = diag?.toFuelTrimResult(),
                inspection = FuelTrimUiMapper.mapInspection(
                    state.selectedCell, grid.takeUnless { currentOnFileAxes }, diag, shown?.current, state.settings, state.keptCells,
                ),
                displayedWotExcludedCount = if (state.showProgress) state.displayedWotExcludedCount else FuelTrimUiMapper.wotExcludedCount(diag),
                logStatus = progress,
                changedCellCount = shown?.changedCells, canWrite = canWrite, hasChangeToWrite = plan.writes.isNotEmpty(),
                availableRkwTables = plan.available, selectedTables = plan.selected.map { it.tableDefinition.tableName }.toSet(),
                switches = plan.pickerSwitches, selectedSwitches = selection.pickerSwitches(plan.pickerSwitches), allSwitches = selection.all,
                axisRows = axes.rows, axisProblem = axes.problem, plannedLoadTop = loadTop,
                writeNotes = plan.notes, constantNote = plan.constantNote,
                writeTableCount = plan.writes.size, writeNames = plan.writes.map { it.first.tableName },
                mapSwitchDetection = state.loadedLogData?.let(FuelTrimAnalyzer::detectActiveMapSwitchDetailed),
            )
        }
    }

    private fun axesFor(
        calibration: CalibrationState,
        data: Map<Med17LogFileContract.Header, List<Double>>?,
    ): FuelTrimAxes {
        val maxLoadMap = session.calibration.findMapByStorageKey(CalibrationMapSlot.KFMIOP.storageKey, calibration.tables)
        val maxLoad = fuelTrimFileMaxLoad(maxLoadMap, session.ecuModule.physics)
        val key = listOf(calibration, data, maxLoad, axisEdits)
        cachedAxes?.let { if (it.first == key) return it.second }
        val tables = FuelTrimBulkApply.enumerateRkwTables(calibration.tables)
        val edited = axisEdits.mapValues { (axis, edits) ->
            axisMap(axis.original).with(edits).zAxis.single().toList()
        }
        return FuelTrimAxes.plan(calibration, tables, data, maxLoad, session.binWriter, edited)
            .also { cachedAxes = key to it }
    }

    override fun close() {
        viewModelScope.cancel()
    }
}

internal fun axisMap(values: List<Double>): Map3d = Map3d(
    Array(values.size) { (it + 1).toDouble() }, arrayOf(0.0), arrayOf(values.toTypedArray()),
)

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
