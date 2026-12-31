package ui.screens.intaketemp

import data.contract.LogHeaderConfig
import data.parser.xdf.TableDefinition
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.intaketemp.BoostVsIatChartData
import domain.model.intaketemp.IntakeTempCalibrator
import domain.model.intaketemp.IntakeTempLogged
import domain.model.intaketemp.IntakeTempTyped
import domain.model.kfzw.Me7IatKnockSplit
import domain.port.CalibrationState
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
import ui.components.MapCellCommit
import ui.components.parseDecimalOrNull
import java.io.Closeable
import java.io.File
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

/** The tables of the Intake Temp page, in the order they are shown and written. */
enum class IntakeTempMap(val title: String) {
    KFTARX("Load limit by intake temperature"),
    KFTARXZK("Load limit under knock control"),
    LDIATA("Boost integrator limit by intake temperature"),
    FWFTBRTA("Filling by intake temperature"),
    KFZWWLNM("Ignition offset by intake temperature");

    fun of(result: IntakeTempResult?): ProposedTable? = when (this) {
        KFTARX -> result?.kftarx
        KFTARXZK -> result?.kftarxzk
        LDIATA -> result?.ldiata
        FWFTBRTA -> result?.fwftbrta
        KFZWWLNM -> result?.kfzwwlnm
    }

    fun of(tables: IntakeTempTables?): TableDefinition? = when (this) {
        KFTARX -> tables?.kftarx
        KFTARXZK -> tables?.kftarxzk
        LDIATA -> tables?.ldiata
        FWFTBRTA -> tables?.fwftbrta
        KFZWWLNM -> tables?.kfzwwlnm
    }?.first
}

internal data class IntakeTempRowsKey(
    val files: List<Triple<File, Long, Boolean>>,
    val headers: LogHeaderConfig,
)

/** Immutable UI state rendered by [IntakeTempScreen]. */
data class IntakeTempUiState(
    val showMbar: Boolean = false,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    /** Empty for LDRXN's own peak. */
    val peakLoadText: String = "",
    /** The tables as the open definition names them. */
    val tables: IntakeTempTables? = null,
    val result: IntakeTempResult? = null,
    val boostChart: BoostVsIatChartData? = null,
    /** What was typed over the new values, by each table's breakpoints. */
    val typed: IntakeTempTyped = IntakeTempTyped(),
    val isAnalyzing: Boolean = false,
    /** Why there is no [result] for the open file. */
    val failure: String? = null,
    /** What the writer would refuse of a table's new values, found before the button (W5: never clamped). */
    val refusals: Map<IntakeTempMap, String> = emptyMap(),
    val outcome: BinWriteOutcome? = null
) {
    /** Why this definition cannot be used at all. */
    val refusal: String? get() = result?.takeIf { tables?.wrongAxis != null }?.notes?.firstOrNull()

    val validPeakLoad: Boolean get() = peakLoadText.isBlank() || (peakLoadText.parseDecimalOrNull() ?: 0.0) in 50.0..480.0

    fun typedCount(map: IntakeTempMap): Int = typed.count(map)

    fun isTyped(map: IntakeTempMap, table: Map3d, row: Int, column: Int): Boolean = when (map) {
        IntakeTempMap.KFTARX -> cellOf(table, row, column) in typed.kftarx
        IntakeTempMap.KFTARXZK -> cellOf(table, row, column) in typed.kftarxzk
        IntakeTempMap.LDIATA -> temperatureOf(table, row, column) in typed.ldiata
        IntakeTempMap.FWFTBRTA -> temperatureOf(table, row, column) in typed.fwftbrta
        IntakeTempMap.KFZWWLNM -> cellOf(table, row, column) in typed.kfzwwlnm
    }

    /** The tables a write takes: those whose new values differ from the file. */
    val changed: List<IntakeTempMap> get() = IntakeTempMap.entries.filter { (it.of(result)?.changedCells ?: 0) > 0 }

    val writeBlockedReason: String?
        get() = refusal ?: when {
            !binLoaded -> "Load a BIN file to write."
            !validPeakLoad -> "Enter a peak load from 50 to 480 %, or clear it."
            isAnalyzing -> "Working out the load."
            result == null -> failure ?: "Nothing to write."
            changed.isEmpty() -> "Nothing to write."
            else -> changed.firstNotNullOfOrNull { refusals[it] }
        }

    val canWrite: Boolean get() = writeBlockedReason == null
}

/**
 * Presentation ViewModel for ME7's intake temperature calibration (KFTARX, KFTARXZK, LDIATA, FWFTBRTA, KFZWWLNM) —
 * scoped to [CarSession]. The tables are worked out together and written in one batch.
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
    private var revisions: Map<File, Int> = emptyMap()
    private var readRows: Pair<IntakeTempRowsKey, List<IntakeTempRow>>? = null

    /** The file and the KFTARX the typed values were made for. */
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

    fun setShowMbar(showMbar: Boolean) = _uiState.update { it.copy(showMbar = showMbar) }

    /** [revisions] says which revision of the car each log was driven on. */
    fun onToolLogsChanged(logs: List<File>, revisions: Map<File, Int> = emptyMap()) {
        synchronized(lock) {
            files = logs
            this.revisions = revisions
        }
        recalculate()
    }

    fun updatePeakLoad(text: String) = synchronized(lock) {
        _uiState.update { it.copy(peakLoadText = text) }
        recalculate()
    }

    /** Cells of [map]'s new values that were typed or pasted. */
    fun commitCells(map: IntakeTempMap, commits: List<MapCellCommit>) = synchronized(lock) {
        val table = map.of(_uiState.value.result) ?: return@synchronized
        val shown = table.proposed
        val half = 0.51 * 10.0.pow(-decimalsOf(table))
        val changes = commits.filter {
            it.value.isFinite() && abs(it.value - (shown.zAxis.getOrNull(it.row)?.getOrNull(it.column) ?: return@filter false)) > half
        }
        if (changes.isEmpty()) return@synchronized
        _uiState.update { state ->
            val typed = state.typed
            fun cells(before: Map<LoadCell, Double>) =
                before + changes.associate { cellOf(shown, it.row, it.column) to it.value }
            fun curve(before: Map<Double, Double>) =
                before + changes.associate { temperatureOf(shown, it.row, it.column) to it.value }
            state.copy(
                typed = when (map) {
                    IntakeTempMap.KFTARX -> typed.copy(kftarx = cells(typed.kftarx))
                    IntakeTempMap.KFTARXZK -> typed.copy(kftarxzk = cells(typed.kftarxzk))
                    IntakeTempMap.LDIATA -> typed.copy(ldiata = curve(typed.ldiata))
                    IntakeTempMap.FWFTBRTA -> typed.copy(fwftbrta = curve(typed.fwftbrta))
                    IntakeTempMap.KFZWWLNM -> typed.copy(kfzwwlnm = cells(typed.kfzwwlnm))
                },
                outcome = null
            )
        }
        recalculate()
    }

    fun reset(map: IntakeTempMap) = synchronized(lock) {
        _uiState.update {
            it.copy(
                typed = when (map) {
                    IntakeTempMap.KFTARX -> it.typed.copy(kftarx = emptyMap())
                    IntakeTempMap.KFTARXZK -> it.typed.copy(kftarxzk = emptyMap())
                    IntakeTempMap.LDIATA -> it.typed.copy(ldiata = emptyMap())
                    IntakeTempMap.FWFTBRTA -> it.typed.copy(fwftbrta = emptyMap())
                    IntakeTempMap.KFZWWLNM -> it.typed.copy(kfzwwlnm = emptyMap())
                },
                outcome = null
            )
        }
        recalculate()
    }

    /** What the writer's own batch check says of [values] (#294): the whole check the write runs. */
    private fun batchRefusal(def: TableDefinition, values: Map3d, binFile: File?, typed: Boolean): String? {
        if (binFile == null || !binFile.isFile) return null
        val fmt = DecimalFormat("0.####", DecimalFormatSymbols(Locale.ROOT))
        // A typed cell is named with the range it has to be in.
        session.binWriter.encodableRange(def.zAxis)?.takeIf { typed }?.let { range ->
            values.zAxis.flatMap { it.toList() }.firstOrNull { !it.isFinite() || it < range.start - 1e-6 || it > range.endInclusive + 1e-6 }?.let {
                return "Refusing to write '${def.tableName}': cell value ${fmt.format(it)} lies outside storable range [${fmt.format(range.start)}, ${fmt.format(range.endInclusive)}]."
            }
        }
        val error = runCatching { session.binWriter.checkBatch(binFile, listOf(def to values)) }.exceptionOrNull() ?: return null
        return error.message ?: "Refusing to write '${def.tableName}'."
    }

    /** The files the logs were driven on, oldest revision first, each with its logs' rows. */
    private suspend fun loggedFiles(
        rows: List<IntakeTempRow>,
        revisions: Map<File, Int>,
        calibration: CalibrationState,
        open: IntakeTempTables,
    ): List<IntakeTempLogged> {
        val carId = session.context.carId ?: return emptyList()
        val byLog = revisions.entries.associate { (file, revision) -> (file.absoluteFile.parent.orEmpty() to file.name) to revision }
        val definitions = listOfNotNull(
            open.fwftbrta?.first, open.kfzw?.first, open.kfzwwlnm?.first, Me7IatKnockSplit.weightMap(calibration.tables)?.first,
        )
        // A draft holds what these logs have already changed, so a log of no known revision is read against its parent.
        val onCar = when (val target = session.binWriter.resolveWriteTarget()) {
            is WriteTarget.ToDraft -> target.draft.parent
            is WriteTarget.ToNewDraft -> target.parent
            is WriteTarget.Refused -> null
        }
        return IntakeTempLogged.byFile(rows, open, { byLog[it.tune to it.log] ?: onCar }) { revision ->
            // Without a draft the open file is the one on the car.
            if (revision == null) calibration.tables else session.calibration.findRevisionBin(carId, revision)?.let {
                withContext(session.dispatchers.io) { session.calibration.readTablesFromBin(it, definitions).getOrNull() }
            }
        }
    }

    /** Works everything out again from the open file, its logs and the edits. */
    private fun recalculate() = synchronized(lock) {
        val mine = ++generation
        job?.cancel()
        val calibration = session.calibration.state.value
        val source = calibration.mapSource
        _uiState.update { it.copy(binLoaded = calibration.binLoaded, binFileName = calibration.binFile?.name) }
        if (calibration.tables.isEmpty() || source == null) {
            _uiState.update { it.copy(tables = null, result = null, boostChart = null, failure = null, isAnalyzing = false) }
            return@synchronized
        }
        if (!_uiState.value.validPeakLoad) { // what is on screen stays until the load can be read
            _uiState.update { it.copy(isAnalyzing = false) }
            return@synchronized
        }
        val logs = files
        val workspace = session.workspace.state.value
        val headers = LogHeaderConfig(workspace.logHeaders, workspace.med17LogHeaders)
        val ofRevision = revisions
        val hack5120 = session.settings.hack5120.value
        val fueling = session.settings.primaryFuelingSettings.value
        _uiState.update { it.copy(isAnalyzing = true) }
        job = viewModelScope.launch {
            var next: (IntakeTempUiState) -> IntakeTempUiState
            var file: Opened? = null
            try {
                val halved = logs.associateWith(session.workspace::hack5120Of)
                val key = IntakeTempRowsKey(logs.map { Triple(it, it.lastModified(), halved.getValue(it)) }, headers)
                val rows = synchronized(lock) { readRows }?.takeIf { it.first == key }?.second
                    ?: session.logs.loadIntakeTempRows(logs, session.context.family, halved::getValue).also { loaded ->
                        synchronized(lock) {
                            val now = session.workspace.state.value
                            if (generation == mine && now.logHeaders == headers.me7 && now.med17LogHeaders == headers.med17) {
                                readRows = key to loaded
                            }
                        }
                    }
                val bin = withContext(session.dispatchers.io) { source.readBytes() }
                val tables = IntakeTempTables.resolve(calibration.tables, session.calibration.findMap(CalibrationMapSlot.KFZW), bin)
                file = Opened(source.canonicalFile, bin, tables.kftarx?.first)
                val state = _uiState.value
                val sameCar = synchronized(lock) { opened }?.sameCar(file, calibration.firstDraftWrite) != false
                val typed = if (sameCar) state.typed else IntakeTempTyped()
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
                    snapshot, tables, rows, state.peakLoadText.parseDecimalOrNull(), typed = typed,
                    logged = loggedFiles(rows, ofRevision, calibration, tables)
                ) { definition, value ->
                    // A value out of range stays as it is, for the check below to refuse.
                    val range = session.binWriter.encodableRange(definition.zAxis)
                    if (range != null && (value < range.start || value > range.endInclusive)) value
                    else session.binWriter.storedValue(definition.zAxis, value)
                }
                val boostChart = IntakeTempCalibrator.boostVsIatChart(snapshot, rows, result.referenceC)
                val refusals = IntakeTempMap.entries.mapNotNull { m ->
                    val table = m.of(result)?.takeIf { it.changedCells > 0 } ?: return@mapNotNull null
                    batchRefusal(table.definition, table.proposed, calibration.binFile, typed.count(m) > 0)?.let { m to it }
                }.toMap()
                next = {
                    it.copy(
                        tables = tables,
                        result = result,
                        boostChart = boostChart,
                        typed = typed,
                        refusals = refusals,
                        failure = null,
                        isAnalyzing = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                next = { it.copy(result = null, boostChart = null, failure = e.message ?: e::class.simpleName, isAnalyzing = false) }
            }
            synchronized(lock) {
                if (mine != generation) return@synchronized
                file?.let { opened = it }
                _uiState.update(next)
            }
        }
    }

    /** Writes every changed table in one batch to the draft the band showed. */
    fun write(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome? {
        val state = _uiState.value
        if (!state.canWrite) return null
        val writes = state.changed.mapNotNull { map -> map.of(state.result)?.let { it.definition to it.proposed } }
        val outcome = session.binWriter.writeBatchToDraft(writes, asked = asked)
        _uiState.update { it.copy(outcome = outcome) }
        return outcome
    }

    fun clearSuccessOutcome() = _uiState.update {
        if (it.outcome is BinWriteOutcome.Success) it.copy(outcome = null) else it
    }

    override fun close() {
        synchronized(lock) { generation++ }
        viewModelScope.cancel()
    }
}

private fun IntakeTempTyped.count(map: IntakeTempMap): Int = when (map) {
    IntakeTempMap.KFTARX -> kftarx.size
    IntakeTempMap.KFTARXZK -> kftarxzk.size
    IntakeTempMap.LDIATA -> ldiata.size
    IntakeTempMap.FWFTBRTA -> fwftbrta.size
    IntakeTempMap.KFZWWLNM -> kfzwwlnm.size
}

/** Decimals a table's values are shown and typed with. */
internal fun decimalsOf(table: ProposedTable): Int =
    if (table.current.zAxis.all { row -> row.all { it in 0.0..3.0 } }) 4 else 2

private fun cellOf(map: Map3d, row: Int, column: Int): LoadCell =
    if (EcuCalibrationSnapshot.isRpmOnXAxis(map)) LoadCell(map.xAxis[column], map.yAxis[row])
    else LoadCell(map.yAxis[row], map.xAxis[column])

private fun temperatureOf(curve: Map3d, row: Int, column: Int): Double =
    if (curve.xAxis.size > 1) curve.xAxis[column] else curve.yAxis[row]
