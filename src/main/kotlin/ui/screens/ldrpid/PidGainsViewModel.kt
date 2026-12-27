package ui.screens.ldrpid

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.model.ldrpid.BoostControlProposal
import domain.math.map.Map3d
import domain.model.ldrpid.BoostTracking
import domain.model.optimizer.PidGainOptimizer
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarSession
import ui.components.writeQuestion
import domain.model.ldrpid.kfldimxAxisConflicts
import domain.model.ldrpid.scaledKfldimx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** The closed-loop gain maps, by the names the Funktionsrahmen gives them. */
enum class PidGain { KFLDRQ0, KFLDRQ1, KFLDRQ2 }

/** The one write of the page: the gain maps the logs or the tuner changed. */
data class PidGainsPendingWrite(val target: WriteTarget, val title: String, val message: String, val writes: List<Pair<TableDefinition, Map3d>>)

data class PidGainsUiState(
    val maps: Map<PidGain, Pair<TableDefinition, Map3d>> = emptyMap(),
    val chosenGain: PidGain? = null,
    val optimization: PidGainOptimizer.PidOptimizationResult? = null,
    /** A gain map as the tuner typed it over the suggestion. */
    val edited: Map<PidGain, Map3d> = emptyMap(),
    val tracking: List<BoostTracking.Row> = emptyList(),
    /** A gain optimization needs both of these. */
    val hasKfldrl: Boolean = false,
    val hasKfldimx: Boolean = false,
    val writeBlockReason: String? = null,
    val showProgress: Boolean = false,
    val loadError: String? = null,
    val writeOutcome: BinWriteOutcome? = null,
    val pendingWrite: PidGainsPendingWrite? = null
) {
    /** The gain on show: the picked one, else the first the file has. ME7 has its 2D map only for D. */
    val gain: PidGain get() = chosenGain ?: PidGain.entries.firstOrNull { it in maps } ?: PidGain.KFLDRQ2

    fun suggested(gain: PidGain): Map3d? = when (gain) {
        PidGain.KFLDRQ0 -> optimization?.suggestedKfldrq0
        PidGain.KFLDRQ1 -> optimization?.suggestedKfldrq1
        PidGain.KFLDRQ2 -> optimization?.suggestedKfldrq2
    }

    /** What is written for [gain]: what was typed, else the suggestion. */
    fun calculated(gain: PidGain): Map3d? = edited[gain] ?: suggested(gain)

    /** The maps whose values differ from the file's, z only: their load and rpm axes are shared and stay. */
    val writes: List<Pair<TableDefinition, Map3d>>
        get() = PidGain.entries.mapNotNull { gain ->
            val (definition, current) = maps[gain] ?: return@mapNotNull null
            val next = calculated(gain) ?: return@mapNotNull null
            if (next.zAxis.contentDeepEquals(current.zAxis)) null
            else definition to Map3d(emptyArray(), emptyArray(), next.zAxis)
        }

    fun changed(gain: PidGain, row: Int, column: Int): Boolean {
        val current = maps[gain]?.second?.zAxis?.getOrNull(row)?.getOrNull(column) ?: return false
        val next = calculated(gain)?.zAxis?.getOrNull(row)?.getOrNull(column) ?: return false
        return next != current
    }
}

/** The PID gains view of Boost Control: [PidGainOptimizer] over the page's logs, written in one batch. */
class PidGainsViewModel(private val session: CarSession) : Closeable {

    private val viewModelScope = CoroutineScope(SupervisorJob() + session.dispatchers.main)
    private val stateLock = Any()
    private val loadRun = AtomicLong(0)
    private var loadJob: Job? = null

    private var logFiles: List<File> = emptyList()
    private var logLabel: String = ""
    private var logSignature: String? = null
    private var identity: BoostCalibrationIdentity? = null
    private var kfldimxAxisChoice = 0
    private var loadedKey: Triple<String?, BoostCalibrationIdentity?, Int>? = null

    private val _uiState = MutableStateFlow(PidGainsUiState())
    val uiState: StateFlow<PidGainsUiState> = _uiState.asStateFlow()

    init {
        synchronized(stateLock) { readCalibrationLocked() }
        viewModelScope.launch {
            session.calibration.state.collectLatest {
                val keepEdits = synchronized(stateLock) { readCalibrationLocked() }
                loadIfStale(keepEdits)
            }
        }
    }

    /** Which definition of KFLDIMX's load axis the page reads it with; 0 is KFLDIMX's own. */
    fun onKfldimxAxisChoice(choice: Int) {
        synchronized(stateLock) { kfldimxAxisChoice = choice }
        loadIfStale()
    }

    fun chooseGain(gain: PidGain) {
        _uiState.update { it.copy(chosenGain = gain) }
    }

    fun edit(gain: PidGain, map: Map3d) {
        _uiState.update { it.copy(edited = it.edited + (gain to map), writeOutcome = null) }
    }

    fun reset(gain: PidGain) {
        _uiState.update { it.copy(edited = it.edited - gain, writeOutcome = null) }
    }

    fun onToolLogsChanged(signature: String?, files: List<File>, label: String?, hasLogs: Boolean) {
        synchronized(stateLock) {
            logSignature = signature?.takeIf { hasLogs && files.isNotEmpty() }
            logFiles = files
            logLabel = label.orEmpty()
        }
        loadIfStale()
    }

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        state.writeBlockReason?.let { reason ->
            _uiState.update { it.copy(writeOutcome = BinWriteOutcome.Error(reason)) }
            return
        }
        val writes = state.writes
        if (writes.isEmpty()) return
        val names = writes.joinToString(" and ") { it.first.tableName }
        _uiState.update {
            it.copy(
                writeOutcome = null,
                pendingWrite = PidGainsPendingWrite(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(names),
                    message = "Are you sure you want to write $names to the binary?",
                    writes = writes
                )
            )
        }
    }

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }
        val outcome = try {
            session.binWriter.writeBatchToDraft(pending.writes, asked = pending.target)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        _uiState.update { it.copy(writeOutcome = outcome) }
        return outcome
    }

    fun clearSuccessOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    override fun close() {
        loadRun.incrementAndGet()
        loadJob?.cancel()
        viewModelScope.cancel()
    }

    private fun readCalibrationLocked(): Boolean {
        val cal = session.calibration.state.value
        val slots = mapOf(
            PidGain.KFLDRQ0 to CalibrationMapSlot.KFLDRQ0,
            PidGain.KFLDRQ1 to CalibrationMapSlot.KFLDRQ1,
            PidGain.KFLDRQ2 to CalibrationMapSlot.KFLDRQ2
        )
        val maps = slots.mapNotNull { (gain, slot) -> session.calibration.findMap(slot)?.let { gain to it } }.toMap()
        val kfldrl = session.calibration.findMap(CalibrationMapSlot.KFLDRL)
        val kfldimx = session.calibration.findMap(CalibrationMapSlot.KFLDIMX)
        val next = BoostCalibrationIdentity.of(cal, listOf(kfldrl, kfldimx) + PidGain.entries.map { maps[it] })
        val previous = identity
        if (next == previous) return false
        identity = next
        val continuesEditor = previous != null && previous.bin != next.bin && previous.maps == next.maps &&
            previous.sameEditorSources(next, cal.firstDraftWrite)
        if (continuesEditor) {
            if (loadJob?.isActive == true) {
                loadRun.incrementAndGet()
                loadJob?.cancel()
                loadedKey = null
            } else {
                loadedKey = loadedKey?.takeIf { it.second == previous }?.copy(second = next)
            }
            return true
        }
        // The choice was made about these maps of this file; KFLDRL and KFLDIMX lead the list.
        if (previous != null && (previous.maps.take(2) != next.maps.take(2) || !previous.sameSources(next))) {
            kfldimxAxisChoice = 0
        }
        // What was calculated belongs to the maps and BIN that are gone.
        loadRun.incrementAndGet()
        loadJob?.cancel()
        loadedKey = null
        _uiState.update {
            it.copy(
                maps = maps,
                hasKfldrl = kfldrl != null,
                hasKfldimx = kfldimx != null,
                writeBlockReason = session.ecuModule.workflow.ldrpidWriteBlockedReason(kfldrl?.first, kfldimx?.first),
                optimization = null,
                edited = emptyMap(),
                tracking = emptyList(),
                showProgress = false,
                loadError = null,
                pendingWrite = null
            )
        }
        return false
    }

    private fun loadIfStale(keepEdits: Boolean = false) {
        synchronized(stateLock) {
            val key = Triple(logSignature, identity, kfldimxAxisChoice)
            if (key == loadedKey) return
            loadedKey = key
            val runId = loadRun.incrementAndGet()
            loadJob?.cancel()
            _uiState.update {
                it.copy(
                    optimization = null, edited = if (keepEdits) it.edited else emptyMap(), tracking = emptyList(), showProgress = false,
                    loadError = null, pendingWrite = null
                )
            }
            val state = _uiState.value
            val kfldrl = session.calibration.findMap(CalibrationMapSlot.KFLDRL)
            val kfldimx = session.calibration.findMap(CalibrationMapSlot.KFLDIMX)?.let { own ->
                val conflicts = kfldimxAxisConflicts(session.calibration.state.value.tables, own)
                scaledKfldimx(own, conflicts.getOrNull(kfldimxAxisChoice - 1))
            }
            if (logSignature == null || kfldrl == null || kfldimx == null || state.writeBlockReason != null) return
            _uiState.update { it.copy(showProgress = true) }
            loadJob = load(runId, logFiles.toList(), logLabel, state.maps, kfldrl, kfldimx)
        }
    }

    private fun load(
        runId: Long,
        files: List<File>,
        label: String,
        maps: Map<PidGain, Pair<TableDefinition, Map3d>>,
        kfldrl: Pair<TableDefinition, Map3d>,
        kfldimx: Pair<TableDefinition, Map3d>
    ): Job = viewModelScope.launch {
        try {
            fun rowsByRpm(map: Map3d) = if (EcuCalibrationSnapshot.isRpmOnXAxis(map)) Map3d.transpose(map) else map
            val drl = rowsByRpm(kfldrl.second)
            val imx = rowsByRpm(kfldimx.second)
            val logs = session.logs.parseLdrpidLogs(
                ecuModule = session.ecuModule,
                files = files,
                label = label,
                emptyMessage = null,
                kfldimxXSlope = BoostControlProposal.loadAxisSlope(kfldimx),
                carIs5120 = session.settings.hack5120.value
            )
            ensureActive()
            val (optimization, tracking) = withContext(session.dispatchers.default) {
                fun gain(gain: PidGain) = maps[gain]?.let { (definition, map) ->
                    PidGainMap(map, session.binWriter.encodableRange(definition.zAxis)?.endInclusive)
                }
                optimizePidGains(
                    logs.me7FormatValues, gain(PidGain.KFLDRQ0), gain(PidGain.KFLDRQ1), gain(PidGain.KFLDRQ2),
                    drl, imx, session.context.family
                ) to BoostTracking.perRpm(logs.me7FormatValues, drl.yAxis)
            }
            synchronized(stateLock) {
                if (runId != loadRun.get()) return@synchronized
                _uiState.update { it.copy(optimization = optimization, tracking = tracking, showProgress = false) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (runId != loadRun.get()) return@launch
            _uiState.update { it.copy(loadError = "Error: ${e.message}", showProgress = false) }
        }
    }
}
