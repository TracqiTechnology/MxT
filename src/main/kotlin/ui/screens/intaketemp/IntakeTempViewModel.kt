package ui.screens.intaketemp

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.intaketemp.IntakeTempCalibrator
import domain.model.intaketemp.IntakeTempResult
import domain.model.intaketemp.IntakeTempRow
import domain.model.intaketemp.IntakeTempTables
import domain.model.intaketemp.LoadCell
import domain.model.intaketemp.ProposedTable
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import kotlin.math.abs

/** The maps of the Intake Temp tab, each with a view and a write button of its own. */
enum class IntakeTempMap(val title: String) {
    KFTARX("Load limit by intake temperature"),
    LDIATA("Boost integrator limit by intake temperature"),
    KFLDRL("Wastegate duty"),
    FWFTBRTA("Filling by intake temperature");

    fun of(result: IntakeTempResult?): ProposedTable? = when (this) {
        KFTARX -> result?.kftarx
        LDIATA -> result?.ldiata
        KFLDRL -> result?.kfldrl
        FWFTBRTA -> result?.fwftbrta
    }

    fun of(tables: IntakeTempTables?): TableDefinition? = when (this) {
        KFTARX -> tables?.kftarx
        LDIATA -> tables?.ldiata
        KFLDRL -> tables?.kfldrl
        FWFTBRTA -> tables?.fwftbrta
    }?.first
}

data class IntakeTempPendingWrite(val map: IntakeTempMap, val title: String, val message: String, val definition: TableDefinition, val values: Map3d)

/** Immutable UI state rendered by [IntakeTempScreen]. */
data class IntakeTempUiState(
    val selectedView: Int = 0,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    /** Empty for LDRXN's own peak. */
    val peakLoadText: String = "",
    /** The tables as the open definition names them. */
    val tables: IntakeTempTables? = null,
    val result: IntakeTempResult? = null,
    /** The load to ask for as the table shows it: [result]'s, with an edit that is still being worked out. */
    val target: Map3d? = null,
    /** The loads set by hand, by KFTARX's breakpoints. */
    val edits: Map<LoadCell, Double> = emptyMap(),
    val isAnalyzing: Boolean = false,
    /** Why there is no [result] for the open file. */
    val failure: String? = null,
    val outcomes: Map<IntakeTempMap, BinWriteOutcome> = emptyMap(),
    val pendingWrite: IntakeTempPendingWrite? = null
) {
    /** Why this definition cannot be used at all. */
    val refusal: String? get() = result?.takeIf { tables?.wrongAxis != null }?.notes?.firstOrNull()

    val validPeakLoad: Boolean get() = peakLoadText.isBlank() || (peakLoadText.parseDecimalOrNull() ?: 0.0) in 50.0..480.0

    fun canWrite(map: IntakeTempMap): Boolean =
        binLoaded && validPeakLoad && !isAnalyzing && (map.of(result)?.changedCells ?: 0) > 0
}

/**
 * Presentation ViewModel for ME7's intake temperature calibration (KFTARX, LDIATA, KFLDRL, FWFTBRTA) — scoped to
 * [CarSession].
 *
 * Each map is written by itself, so each is worked out to be right in the file as it is: the load follows the FWFTBRTA
 * in the file, and a new one once that is written.
 */
class IntakeTempViewModel(
    private val session: CarSession
) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val lock = Any()
    private var generation = 0L
    private var job: Job? = null
    private var files: List<File> = emptyList()
    private var readRows: Pair<List<Any>, List<IntakeTempRow>>? = null

    /** The file and the KFTARX the edits were made for. */
    private class Opened(val file: File, val bytes: ByteArray, val kftarx: TableDefinition?) {
        /** A draft is a copy of the revision it is made from, and what was set by hand there still holds. */
        fun sameCar(other: Opened): Boolean = kftarx == other.kftarx && (file == other.file || bytes.contentEquals(other.bytes))
    }
    private var opened: Opened? = null

    private val _uiState = MutableStateFlow(IntakeTempUiState())
    val uiState: StateFlow<IntakeTempUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { recalculate() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect { recalculate() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.primaryFuelingSettings.collect { recalculate() }
        }
    }

    fun selectView(view: Int) = _uiState.update { it.copy(selectedView = view) }

    fun onToolLogsChanged(logs: List<File>) {
        synchronized(lock) { files = logs }
        recalculate()
    }

    fun updatePeakLoad(text: String) = synchronized(lock) {
        _uiState.update { it.copy(peakLoadText = text) }
        recalculate()
    }

    /** Takes over the cells in which [edited] differs from the table on screen. */
    fun editTarget(edited: Map3d) = synchronized(lock) {
        val shown = _uiState.value.target ?: return@synchronized
        val changes = buildMap {
            for (r in shown.yAxis.indices) for (c in shown.xAxis.indices) {
                val load = edited.zAxis.getOrNull(r)?.getOrNull(c) ?: continue
                // The table shows one decimal: a cell opened and left as it is comes back rounded.
                if (load.isFinite() && load > 0.0 && abs(load - shown.zAxis[r][c]) > 0.051) put(LoadCell(shown.yAxis[r], shown.xAxis[c]), load)
            }
        }
        if (changes.isEmpty()) return@synchronized
        val target = Map3d(shown)
        for ((cell, load) in changes) target.zAxis[shown.yAxis.indexOf(cell.rpm)][shown.xAxis.indexOf(cell.iatC)] = load
        _uiState.update { it.copy(edits = it.edits + changes, target = target) }
        recalculate()
    }

    fun resetEdits() = synchronized(lock) {
        _uiState.update { it.copy(edits = emptyMap()) }
        recalculate()
    }

    /** Works everything out again from the open file, its logs and the edits; the logs are only read again when they change. */
    private fun recalculate() = synchronized(lock) {
        val mine = ++generation
        job?.cancel()
        val calibration = session.calibration.state.value
        val source = calibration.mapSource
        _uiState.update { it.copy(binLoaded = calibration.binLoaded, binFileName = calibration.binFile?.name) }
        if (calibration.tables.isEmpty() || source == null) {
            _uiState.update { it.copy(tables = null, result = null, target = null, failure = null, isAnalyzing = false) }
            return@synchronized
        }
        if (!_uiState.value.validPeakLoad) { // what is on screen stays until the load can be read
            _uiState.update { it.copy(isAnalyzing = false) }
            return@synchronized
        }
        val logs = files
        val hack5120 = session.settings.hack5120.value
        val fueling = session.settings.primaryFuelingSettings.value
        _uiState.update { it.copy(isAnalyzing = true) }
        job = viewModelScope.launch {
            var next: (IntakeTempUiState) -> IntakeTempUiState
            var file: Opened? = null
            try {
                val halved = logs.associateWith(session.workspace::hack5120Of)
                val key = logs.map { Triple(it, it.lastModified(), halved[it]) }
                val rows = synchronized(lock) { readRows }?.takeIf { it.first == key }?.second
                    ?: session.logs.loadIntakeTempRows(logs, halved::getValue).also { synchronized(lock) { readRows = key to it } }
                val bin = withContext(session.dispatchers.io) { source.readBytes() }
                val tables = IntakeTempTables.resolve(calibration.tables, session.calibration.findMap(CalibrationMapSlot.KFLDRL), bin)
                file = Opened(source.canonicalFile, bin, tables.kftarx?.first)
                val state = _uiState.value
                val cells = tables.kftarx?.second?.let(IntakeTempCalibrator::cells).orEmpty()
                val edits = if (synchronized(lock) { opened }?.sameCar(file) == false) emptyMap() else state.edits.filterKeys { it in cells }
                val snapshot = EcuCalibrationSnapshot.fromMapList(
                    mapList = calibration.tables,
                    platform = session.context.family,
                    label = calibration.binFile?.name.orEmpty(),
                    binFile = calibration.binFile,
                    displacementLiters = fueling.displacement,
                    cylinders = fueling.numCylinders,
                    hack5120 = hack5120,
                    selectedMaps = session.calibration.selectedMapAssignments()
                )
                val result = IntakeTempCalibrator.analyze(
                    snapshot, tables, rows, state.peakLoadText.parseDecimalOrNull(), correctFilling = false, edits = edits
                ) { definition, value ->
                    val range = session.binWriter.encodableRange(definition.zAxis)
                    session.binWriter.storedValue(definition.zAxis, if (range == null) value else value.coerceIn(range))
                }
                next = { it.copy(tables = tables, result = result, target = result.loads?.target, edits = edits, failure = null, isAnalyzing = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                next = { it.copy(result = null, target = null, failure = e.message ?: e::class.simpleName, isAnalyzing = false) }
            }
            synchronized(lock) {
                if (mine != generation) return@synchronized
                file?.let { opened = it }
                _uiState.update { before -> // a write asked for is one of the values shown then
                    next(before).let { now -> now.copy(pendingWrite = now.pendingWrite?.takeIf { it.map.of(now.result)?.proposed == it.values }) }
                }
            }
        }
    }

    // ── Write Actions ─────────────────────────────────────────────────────

    fun requestWrite(map: IntakeTempMap, writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val table = map.of(state.result)?.takeIf { state.canWrite(map) } ?: return
        _uiState.update {
            it.copy(
                pendingWrite = IntakeTempPendingWrite(
                    map = map,
                    title = writeTarget.writeQuestion(map.name),
                    message = "Write ${table.changedCells} ${map.name} cell(s) to the draft BIN? Axes remain untouched.",
                    definition = table.definition,
                    values = table.proposed
                )
            )
        }
    }

    fun dismissWrite() = _uiState.update { it.copy(pendingWrite = null) }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        val current = _uiState.value.canWrite(pending.map)
        _uiState.update { it.copy(pendingWrite = null) }
        if (!current) return null
        val outcome = session.binWriter.writeToDraft(pending.definition, pending.values)
        _uiState.update { it.copy(outcomes = it.outcomes + (pending.map to outcome)) }
        return outcome
    }

    fun clearSuccessOutcome(map: IntakeTempMap) = _uiState.update {
        if (it.outcomes[map] is BinWriteOutcome.Success) it.copy(outcomes = it.outcomes - map) else it
    }

    override fun close() {
        synchronized(lock) { generation++ }
        viewModelScope.cancel()
    }
}
