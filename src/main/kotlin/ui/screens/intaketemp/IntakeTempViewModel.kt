package ui.screens.intaketemp

import data.parser.xdf.TableDefinition
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.intaketemp.BoostVsIatChartData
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
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

/** The maps of the Intake Temp tab, each with its own panel and its own WriteBand. */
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

data class IntakeTempPendingWrite(val target: WriteTarget, val map: IntakeTempMap, val title: String, val message: String, val definition: TableDefinition, val values: Map3d)

/** Immutable UI state rendered by [IntakeTempScreen]. */
data class IntakeTempUiState(
    val selectedView: Int = 0,
    val showMbar: Boolean = false,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    /** Empty for LDRXN's own peak. */
    val peakLoadText: String = "",
    /** The tables as the open definition names them. */
    val tables: IntakeTempTables? = null,
    val result: IntakeTempResult? = null,
    val boostChart: BoostVsIatChartData? = null,
    /** The load to ask for as the table shows it: [result]'s, with an edit that is still being worked out. */
    val target: Map3d? = null,
    /** The loads set by hand, by KFTARX's breakpoints. */
    val edits: Map<LoadCell, Double> = emptyMap(),
    /** Direct hand edits / pastes on any of the four calculated map panels. */
    val editedMaps: Map<IntakeTempMap, Map3d> = emptyMap(),
    /** What the writer would refuse of each map's proposal or edit, found before the button (#294; never clamping, W5). */
    val mapWriteBlockedReasons: Map<IntakeTempMap, String> = emptyMap(),
    val isAnalyzing: Boolean = false,
    /** Why there is no [result] for the open file. */
    val failure: String? = null,
    val outcomes: Map<IntakeTempMap, BinWriteOutcome> = emptyMap(),
    val pendingWrite: IntakeTempPendingWrite? = null
) {
    /** Why this definition cannot be used at all. */
    val refusal: String? get() = result?.takeIf { tables?.wrongAxis != null }?.notes?.firstOrNull()

    val validPeakLoad: Boolean get() = peakLoadText.isBlank() || (peakLoadText.parseDecimalOrNull() ?: 0.0) in 50.0..480.0

    fun effectiveProposed(map: IntakeTempMap): Map3d? = editedMaps[map] ?: map.of(result)?.proposed

    fun isMapEdited(map: IntakeTempMap): Boolean = map in editedMaps

    fun effectiveChangedCells(map: IntakeTempMap): Int {
        val current = map.of(result)?.current ?: return 0
        val proposed = effectiveProposed(map) ?: return 0
        return current.zAxis.indices.sumOf { r ->
            current.zAxis[r].indices.count { c ->
                val a = current.zAxis[r][c]
                val b = proposed.zAxis.getOrNull(r)?.getOrNull(c) ?: a
                !a.isFinite() || !b.isFinite() || abs(a - b) > 1e-6
            }
        }
    }

    fun writeBlockedReason(map: IntakeTempMap): String? {
        if (refusal != null) return refusal
        if (!binLoaded) return "Load a BIN file to write."
        if (!validPeakLoad) return "Enter a peak load from 50 to 480 %, or clear it."
        if (isAnalyzing) return "Working out the load."
        val table = map.of(result) ?: return "${map.name} is not in this definition"
        if (effectiveChangedCells(map) <= 0) {
            return table.note.takeIf { it.startsWith("Unchanged") } ?: "Nothing to write: ${map.name} is unchanged."
        }
        return mapWriteBlockedReasons[map]
    }

    fun canWrite(map: IntakeTempMap): Boolean = writeBlockedReason(map) == null
}

/**
 * Presentation ViewModel for ME7's intake temperature calibration (KFTARX, LDIATA, KFLDRL, FWFTBRTA) — scoped to
 * [CarSession].
 *
 * Each map is written by itself in its own panel, so each is worked out to be right in the file as it is: the load
 * follows the FWFTBRTA in the file, and a new one once that is written.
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
        fun sameCar(other: Opened, firstDraftWrite: FirstDraftWrite?): Boolean = kftarx == other.kftarx &&
            (file == other.file || firstDraftWrite?.moves(file, other.file) == true || bytes.contentEquals(other.bytes))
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

    fun setShowMbar(showMbar: Boolean) = _uiState.update { it.copy(showMbar = showMbar) }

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

    /** Direct cell edit on one of the four calculated map panels. Validates without clamping (W5). */
    fun editMap(map: IntakeTempMap, edited: Map3d) = synchronized(lock) {
        val state = _uiState.value
        val table = map.of(state.result) ?: return@synchronized
        val copy = Map3d(edited)
        val reason = editRefusal(table.definition, copy, session.calibration.state.value.binFile)
        _uiState.update { prev ->
            val nextReasons = if (reason != null) {
                prev.mapWriteBlockedReasons + (map to reason)
            } else {
                prev.mapWriteBlockedReasons - map
            }
            prev.copy(
                editedMaps = prev.editedMaps + (map to copy),
                mapWriteBlockedReasons = nextReasons,
                pendingWrite = prev.pendingWrite?.takeUnless { it.map == map },
            )
        }
        if (_uiState.value.isAnalyzing) recalculate()
    }

    /** Direct clipboard paste onto one of the four calculated map panels. */
    fun pasteMap(map: IntakeTempMap, pasted: Map3d): String? = synchronized(lock) {
        val table = map.of(_uiState.value.result) ?: return@synchronized "${map.name} is not in this definition."
        val rows = table.proposed.zAxis.size
        val cols = table.proposed.zAxis.firstOrNull()?.size ?: 0
        if (pasted.zAxis.size != rows || pasted.zAxis.any { it.size != cols }) {
            return@synchronized "Pasted table dimensions (${pasted.zAxis.size}×${pasted.zAxis.firstOrNull()?.size ?: 0}) do not match ${rows}×${cols}."
        }
        if (pasted.zAxis.any { row -> row.any { !it.isFinite() } }) {
            return@synchronized "Pasted table contains non-numeric values."
        }
        val merged = Map3d(
            table.proposed.xAxis.copyOf(),
            table.proposed.yAxis.copyOf(),
            Array(rows) { r -> pasted.zAxis[r].copyOf() },
        )
        editMap(map, merged)
        null
    }

    fun resetMapEdit(map: IntakeTempMap) = synchronized(lock) {
        val proposed = map.of(_uiState.value.result)
        val reason = proposed?.let { batchRefusal(it.definition, it.proposed, session.calibration.state.value.binFile) }
        _uiState.update { prev ->
            prev.copy(
                editedMaps = prev.editedMaps - map,
                mapWriteBlockedReasons = if (reason != null) {
                    prev.mapWriteBlockedReasons + (map to reason)
                } else {
                    prev.mapWriteBlockedReasons - map
                },
                pendingWrite = prev.pendingWrite?.takeUnless { it.map == map },
            )
        }
        if (_uiState.value.isAnalyzing) recalculate()
    }

    /** Why the writer would refuse hand-edited [values]: the cell it cannot store, else its [batchRefusal]. */
    private fun editRefusal(def: TableDefinition, values: Map3d, binFile: File?): String? {
        val fmt = DecimalFormat("0.####", DecimalFormatSymbols(Locale.ROOT))
        val zRange = session.binWriter.encodableRange(def.zAxis)
        for (r in values.zAxis.indices) {
            for (c in values.zAxis[r].indices) {
                val v = values.zAxis[r][c]
                if (!v.isFinite()) {
                    return "Refusing to write '${def.tableName}': cell ($r, $c) is not finite."
                }
                if (zRange != null && (v < zRange.start - 1e-6 || v > zRange.endInclusive + 1e-6)) {
                    return "Refusing to write '${def.tableName}': cell value ${fmt.format(v)} lies outside storable range [${fmt.format(zRange.start)}, ${fmt.format(zRange.endInclusive)}]."
                }
            }
        }
        return batchRefusal(def, values, binFile)
    }

    /** What the writer's own batch check says of [values] (#294): the whole check the write runs. */
    private fun batchRefusal(def: TableDefinition, values: Map3d, binFile: File?): String? {
        if (binFile == null || !binFile.isFile) return null
        val error = runCatching { session.binWriter.checkBatch(binFile, listOf(def to values)) }.exceptionOrNull() ?: return null
        return error.message ?: "Refusing to write '${def.tableName}'."
    }

    /** Works everything out again from the open file, its logs and the edits; the logs are only read again when they change. */
    private fun recalculate() = synchronized(lock) {
        val mine = ++generation
        job?.cancel()
        val calibration = session.calibration.state.value
        val source = calibration.mapSource
        _uiState.update { it.copy(binLoaded = calibration.binLoaded, binFileName = calibration.binFile?.name) }
        if (calibration.tables.isEmpty() || source == null) {
            _uiState.update { it.copy(tables = null, result = null, boostChart = null, target = null, failure = null, isAnalyzing = false) }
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
                val sameCar = synchronized(lock) { opened }?.sameCar(file, calibration.firstDraftWrite) != false
                val cells = tables.kftarx?.second?.let(IntakeTempCalibrator::cells).orEmpty()
                val edits = if (!sameCar) emptyMap() else state.edits.filterKeys { it in cells }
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
                val boostChart = IntakeTempCalibrator.boostVsIatChart(snapshot, rows, result.referenceC)
                val retainedEditedMaps = if (!sameCar) emptyMap() else state.editedMaps.filter { (m, map3d) ->
                    val prop = m.of(result)?.proposed
                    prop != null && prop.zAxis.size == map3d.zAxis.size &&
                        prop.zAxis.firstOrNull()?.size == map3d.zAxis.firstOrNull()?.size
                }
                val refusals = IntakeTempMap.entries.mapNotNull { m ->
                    val table = m.of(result) ?: return@mapNotNull null
                    val edited = retainedEditedMaps[m]
                    val refusal = if (edited != null) {
                        editRefusal(table.definition, edited, calibration.binFile)
                    } else {
                        batchRefusal(table.definition, table.proposed, calibration.binFile)
                    }
                    refusal?.let { m to it }
                }.toMap()
                next = {
                    it.copy(
                        tables = tables,
                        result = result,
                        boostChart = boostChart,
                        target = result.loads?.target,
                        edits = edits,
                        editedMaps = retainedEditedMaps,
                        mapWriteBlockedReasons = refusals,
                        failure = null,
                        isAnalyzing = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                next = { it.copy(result = null, boostChart = null, target = null, failure = e.message ?: e::class.simpleName, isAnalyzing = false) }
            }
            synchronized(lock) {
                if (mine != generation) return@synchronized
                file?.let { opened = it }
                _uiState.update { before -> // a write asked for is one of the values shown then
                    next(before).let { now -> now.copy(pendingWrite = now.pendingWrite?.takeIf { now.effectiveProposed(it.map) == it.values }) }
                }
            }
        }
    }

    // ── Write Actions ─────────────────────────────────────────────────────

    fun requestWrite(map: IntakeTempMap, writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        if (!state.canWrite(map)) return
        val table = map.of(state.result) ?: return
        val values = state.effectiveProposed(map) ?: return
        val changed = state.effectiveChangedCells(map)
        _uiState.update {
            it.copy(
                pendingWrite = IntakeTempPendingWrite(
                    target = writeTarget,
                    map = map,
                    title = writeTarget.writeQuestion(map.name),
                    message = "Write $changed ${map.name} cell(s) to the draft BIN? Axes remain untouched.",
                    definition = table.definition,
                    values = values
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
        val outcome = session.binWriter.writeToDraft(pending.definition, pending.values, asked = pending.target)
        _uiState.update {
            it.copy(
                outcomes = it.outcomes + (pending.map to outcome),
                editedMaps = if (outcome is BinWriteOutcome.Success) it.editedMaps - pending.map else it.editedMaps,
                mapWriteBlockedReasons = if (outcome is BinWriteOutcome.Success) it.mapWriteBlockedReasons - pending.map else it.mapWriteBlockedReasons,
            )
        }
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
