package ui.screens.intaketemp

import data.contract.LogHeaderConfig
import data.parser.xdf.TableDefinition
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.boostrequest.ValueStorage
import domain.model.intaketemp.BoostVsIatChartData
import domain.model.intaketemp.IntakeTempCalibrator
import domain.model.intaketemp.IntakeTempRow
import domain.model.intaketemp.Med17IntakeProposal
import domain.model.intaketemp.Med17IntakeTemp
import domain.model.intaketemp.Med17IntakeTyped
import domain.port.BinWriteOutcome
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
import java.io.Closeable
import java.io.File
import kotlin.math.abs
import kotlin.math.pow

/** The tables of the MED17 Intake Temp page and the decimals each is shown and typed with. */
enum class Med17IntakeMap(val decimals: Int) { LDIATA(2), OUTSIDE_AIR(2), LOAD(1) }

data class Med17IntakeUiState(
    val showMbar: Boolean = false,
    val binLoaded: Boolean = false,
    val proposal: Med17IntakeProposal? = null,
    val boostChart: BoostVsIatChartData? = null,
    val typed: Med17IntakeTyped = Med17IntakeTyped(),
    /** The map switches the load limit is kept for; empty or one on a stock file. */
    val switches: List<Int> = emptyList(),
    val stock: Boolean = false,
    val mapSwitch: Int = 0,
    val allSwitches: Boolean = false,
    /** Why the load limit of the picked switch cannot be shown. */
    val loadProblem: String? = null,
    val isAnalyzing: Boolean = false,
    val failure: String? = null,
    /** What the writer would refuse of the new values, found before the button. */
    val writerRefusal: String? = null,
    val outcome: BinWriteOutcome? = null,
) {
    fun typedCount(map: Med17IntakeMap): Int = when (map) {
        Med17IntakeMap.LDIATA -> typed.ldiata.size
        Med17IntakeMap.OUTSIDE_AIR -> typed.outsideAir.size
        Med17IntakeMap.LOAD -> typed.load[mapSwitch].orEmpty().size
    }

    val writeBlockedReason: String?
        get() = when {
            !binLoaded -> "Load a BIN file to write."
            isAnalyzing -> "Reading the file."
            proposal == null -> failure ?: "Nothing to write."
            proposal.refusal != null -> proposal.refusal
            proposal.writes.isEmpty() -> "Nothing to write."
            else -> writerRefusal
        }

    val canWrite: Boolean get() = writeBlockedReason == null
}

/**
 * Presentation ViewModel for MED17's Intake Temp page, scoped to [CarSession]: LDIATA from the logs, the outside-air
 * offset and the load limit as typed, written in one batch.
 */
class Med17IntakeTempViewModel(private val session: CarSession) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val lock = Any()
    private var generation = 0L
    private var job: Job? = null
    private var files: List<File> = emptyList()
    private var readRows: Pair<IntakeTempRowsKey, List<IntakeTempRow>>? = null

    private val storage = ValueStorage(
        range = session.binWriter::encodableRange,
        stored = session.binWriter::storedValue,
        decodeRaw = session.binWriter::decodeRaw,
    )

    /** The file and the tables the typed values were made for. */
    private class Opened(val file: File, val bytes: ByteArray, val definitions: List<TableDefinition?>) {
        fun sameCar(other: Opened, firstDraftWrite: FirstDraftWrite?): Boolean = definitions == other.definitions &&
            (file == other.file || firstDraftWrite?.moves(file, other.file) == true || bytes.contentEquals(other.bytes))
    }
    private var opened: Opened? = null

    private val _uiState = MutableStateFlow(Med17IntakeUiState())
    val uiState: StateFlow<Med17IntakeUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { recalculate() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect { recalculate() }
        }
    }

    fun setShowMbar(showMbar: Boolean) = _uiState.update { it.copy(showMbar = showMbar) }

    fun onToolLogsChanged(logs: List<File>) {
        synchronized(lock) { files = logs }
        recalculate()
    }

    fun selectMapSwitch(mapSwitch: Int) = change { it.copy(mapSwitch = mapSwitch) }

    fun setAllMapSwitches(all: Boolean) = change { it.copy(allSwitches = all) }

    /** Cells of [map]'s new values that were typed or pasted. */
    fun commitCells(map: Med17IntakeMap, commits: List<MapCellCommit>) {
        val state = _uiState.value
        val proposal = state.proposal ?: return
        val half = 0.51 * 10.0.pow(-map.decimals)
        fun changes(shown: (Int, Int) -> Double?) = commits.filter { commit ->
            val value = shown(commit.row, commit.column) ?: return@filter false
            commit.value.isFinite() && abs(commit.value - value) > half
        }

        /** The entries with [cells] typed; where nothing is calculated, a cell typed back to the file's value is no entry. */
        fun <K> entered(before: Map<K, Double>, cells: List<Triple<K, Double, Double>>): Map<K, Double> {
            var out = before
            for ((key, value, inFile) in cells) out = if (abs(value - inFile) <= half) out - key else out + (key to value)
            return out
        }
        val typed = state.typed
        val next = when (map) {
            Med17IntakeMap.LDIATA -> {
                val table = proposal.ldiata ?: return
                val onX = table.current.xAxis.size > 1
                val axis = if (onX) table.current.xAxis else table.current.yAxis
                val cells = changes { r, c -> table.proposed.zAxis.getOrNull(r)?.getOrNull(c) }.map {
                    axis[if (onX) it.column else it.row] to it.value
                }
                // A cold cell is calculated, so the file's value typed there is a choice like any other.
                typed.copy(ldiata = typed.ldiata + cells.map { it.first to it.second })
            }
            Med17IntakeMap.OUTSIDE_AIR -> {
                val table = proposal.outsideAir ?: return
                val cells = changes { r, c -> table.proposed.zAxis.getOrNull(r)?.getOrNull(c) }.map {
                    Triple(
                        table.current.xAxis[it.column] to table.current.yAxis[it.row], it.value,
                        table.current.zAxis[it.row][it.column]
                    )
                }
                typed.copy(outsideAir = entered(typed.outsideAir, cells))
            }
            Med17IntakeMap.LOAD -> {
                val view = proposal.loads.firstOrNull() ?: return
                val cells = changes { r, c -> view.loads.getOrNull(r)?.getOrNull(c) }.map {
                    Triple(view.table.intakeC[it.row] to view.table.rpm[it.column], it.value, view.table.loads[it.row][it.column])
                }
                val of = entered(typed.load[state.mapSwitch].orEmpty(), cells)
                typed.copy(load = if (of.isEmpty()) typed.load - state.mapSwitch else typed.load + (state.mapSwitch to of))
            }
        }
        if (next != typed) change { it.copy(typed = next) }
    }

    fun reset(map: Med17IntakeMap) = change {
        it.copy(
            typed = when (map) {
                Med17IntakeMap.LDIATA -> it.typed.copy(ldiata = emptyMap())
                Med17IntakeMap.OUTSIDE_AIR -> it.typed.copy(outsideAir = emptyMap())
                Med17IntakeMap.LOAD -> it.typed.copy(load = it.typed.load - it.mapSwitch)
            }
        )
    }

    private fun change(change: (Med17IntakeUiState) -> Med17IntakeUiState) {
        synchronized(lock) { _uiState.update { change(it).copy(outcome = null) } }
        recalculate()
    }

    /** Works everything out again from the open file, its logs and the entries; logs are only read again when they change. */
    private fun recalculate() = synchronized(lock) {
        val mine = ++generation
        job?.cancel()
        val calibration = session.calibration.state.value
        val source = calibration.mapSource
        _uiState.update { it.copy(binLoaded = calibration.binLoaded) }
        if (calibration.tables.isEmpty() || source == null) {
            _uiState.update { it.copy(proposal = null, boostChart = null, failure = null, isAnalyzing = false) }
            return@synchronized
        }
        val logs = files
        val workspace = session.workspace.state.value
        val headers = LogHeaderConfig(workspace.logHeaders, workspace.med17LogHeaders)
        _uiState.update { it.copy(isAnalyzing = true) }
        job = viewModelScope.launch {
            var next: (Med17IntakeUiState) -> Med17IntakeUiState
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
                val bytes = withContext(session.dispatchers.io) { source.readBytes() }
                val tables = Med17IntakeTemp.resolve(calibration.tables)
                file = Opened(
                    source.canonicalFile, bytes, listOf(tables.ldiata?.first, tables.outsideAir?.first) +
                        tables.limits.load.values.map { it.definition }
                )
                val state = _uiState.value
                val sameCar = synchronized(lock) { opened }?.sameCar(file, calibration.firstDraftWrite) != false
                val typed = if (sameCar) state.typed else Med17IntakeTyped()
                val switches = tables.limits.switches
                val picked = state.mapSwitch.takeIf { it in switches } ?: switches.firstOrNull() ?: 0
                val proposal = Med17IntakeTemp.propose(tables, rows, typed, picked, state.allSwitches, storage)
                val writerRefusal = calibration.binFile?.takeIf { it.isFile && proposal.writes.isNotEmpty() }?.let { bin ->
                    runCatching { session.binWriter.checkBatch(bin, proposal.writes.map { it.first to Map3d(it.second) }) }
                        .exceptionOrNull()?.let { it.message ?: "The writer refused these maps" }
                }
                val chart = IntakeTempCalibrator.boostVsIatChart(rows)
                val loadProblem = tables.limits.fuels.firstNotNullOfOrNull {
                    tables.limits.problem(domain.model.boostrequest.Ds1LimitFile.LOAD, it, picked)
                }
                next = {
                    it.copy(
                        proposal = proposal, boostChart = chart, typed = typed, switches = switches,
                        stock = tables.limits.stock, mapSwitch = picked, loadProblem = loadProblem,
                        writerRefusal = writerRefusal, failure = null, isAnalyzing = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                next = {
                    it.copy(proposal = null, boostChart = null, failure = e.message ?: e::class.simpleName, isAnalyzing = false)
                }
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
        val outcome = session.binWriter.writeBatchToDraft(state.proposal!!.writes, asked = asked)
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
