package ui.screens.pressuresensors

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.med17.PressureSensorDefinition
import domain.model.med17.PressureSensorInterface
import domain.model.med17.PressureSensorPreset
import domain.model.med17.pressureSensorPresets
import domain.model.med17.pressureSensorStorageRefusal
import domain.model.med17.resolvePressureSensors
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.session.CarSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

internal data class PressureSensorsUiState(
    val loading: Boolean = true,
    val target: WriteTarget = WriteTarget.Refused("No draft is open"),
    val definition: PressureSensorDefinition? = null,
    val presets: List<PressureSensorPreset> = emptyList(),
    val matched: PressureSensorPreset? = null,
    val selected: PressureSensorPreset? = null,
    val reason: String? = null,
    val openSetup: Boolean = false,
    val busy: Boolean = false,
    val canWrite: Boolean = false,
    val confirmation: WriteTarget? = null,
    val outcome: BinWriteOutcome? = null,
)

internal class PressureSensorsViewModel(private val session: CarSession) : Closeable {
    private val repo = session.calibration
    private val gateway = session.binWriter
    private val changedDraft = BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
    private val scope = CoroutineScope(SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.main)
    private val _state = MutableStateFlow(PressureSensorsUiState())
    val state = _state.asStateFlow()

    private data class Snapshot(
        val calibration: CalibrationState,
        val target: WriteTarget,
        val commit: Long,
        val definition: PressureSensorDefinition,
        val presets: List<PressureSensorPreset>,
    )

    private data class Write(
        val snapshot: Snapshot,
        val target: WriteTarget,
        val preset: PressureSensorPreset,
        val batch: List<Pair<TableDefinition, Map3d>>,
    )

    private data class Source(
        val bin: File?,
        val definitionFile: File?,
        val definition: PressureSensorDefinition,
        val presets: List<PressureSensorPreset>,
    )

    private var active: Snapshot? = null
    private var previousSource: Source? = null
    private var selection: Int? = null
    private var write: Write? = null
    private var pendingWrite: Write? = null
    private var validation: Job? = null
    private var waitingForCommit: Long? = null

    init {
        scope.launch {
            combine(repo.state, gateway.writeTargetFlow, gateway.commitCount, ::Triple).collectLatest { (cal, target, commit) ->
                refresh(cal, target, commit)
            }
        }
    }

    private suspend fun refresh(cal: CalibrationState, target: WriteTarget, commit: Long) {
        validation?.cancel()
        write = null
        active = null
        val pending = pendingWrite
        if (pending != null && target is WriteTarget.Refused && cal.binFile != pending.snapshot.calibration.binFile &&
            session.workspace.state.value.revisions.any { it.file == cal.binFile }
        ) {
            dismissWrite()
        }
        val previous = _state.value
        if (cal.isReading || cal.isRereadPending || cal.readCommit < (waitingForCommit ?: 0L)) {
            _state.value = previous.copy(loading = true, target = target, canWrite = false)
            return
        }
        waitingForCommit = null
        val parseError = cal.xdfParseError ?: cal.a2lParseError ?: cal.binParseError
        if (cal.binFile == null || parseError != null) {
            previousSource = null
            selection = null
            _state.value = PressureSensorsUiState(loading = false, target = target,
                reason = parseError ?: "No BIN is loaded", confirmation = pendingWrite?.target)
            return
        }
        _state.value = previous.copy(loading = true, target = target, canWrite = false)
        val definition = withContext(session.dispatchers.default) {
            resolvePressureSensors(cal.tables, cal.allTableDefinitions)
        }
        val original = if (definition.interfaceType == PressureSensorInterface.Sent && definition.issue == null) {
            withContext(session.dispatchers.io) {
                session.context.carId?.let { repo.findRevisionBin(it, 0) }?.let { stock ->
                    repo.readTablesFromBin(stock, definition.definitions).getOrNull()?.let { resolvePressureSensors(it) }
                }
            }
        } else null
        val presets = pressureSensorPresets(definition, original)
        val matched = definition.matchedPreset(presets)
        val source = Source(cal.binFile, cal.xdfSource, definition, presets)
        val sameSource = source == previousSource
        val firstWrite = cal.firstDraftWrite?.moves(previousSource?.bin, source.bin) == true
        if (!sameSource && !firstWrite) selection = matched?.bar
        previousSource = source
        val snapshot = Snapshot(cal, target, commit, definition, presets)
        active = snapshot
        _state.value = PressureSensorsUiState(
            loading = false, target = target, definition = definition, presets = presets, matched = matched,
            selected = presets.singleOrNull { it.bar == selection },
            reason = definition.issue, openSetup = definition.issue != null,
            confirmation = pendingWrite?.target,
            outcome = _state.value.outcome.takeIf {
                sameSource || firstWrite ||
                    (previous.target == target && (it == BinWriteOutcome.Success || it == changedDraft)) ||
                    (it == changedDraft && it != previous.outcome)
            },
        )
        prepare(snapshot)
    }

    fun select(bar: Int) {
        val snapshot = active ?: return
        val preset = snapshot.presets.singleOrNull { it.bar == bar } ?: return
        validation?.cancel()
        write = null
        pendingWrite = null
        selection = bar
        _state.value = _state.value.copy(selected = preset, outcome = null, confirmation = null, canWrite = false)
        prepare(snapshot)
    }

    private fun prepare(snapshot: Snapshot) {
        val ui = _state.value
        val selected = ui.selected
        val target = snapshot.target
        val bin = writeSource(snapshot)
        val batch = selected?.let(snapshot.definition::writes)
        if (selected == null || selected == ui.matched || bin == null || batch == null) {
            _state.value = ui.copy(reason = snapshot.definition.issue, busy = false)
            return
        }
        if (bin.absoluteFile != snapshot.calibration.mapSource?.absoluteFile) {
            val reason = if (target is WriteTarget.ToDraft) "Open ${target.label} before writing"
                else "The open BIN changed before this write ran. Nothing was written."
            _state.value = ui.copy(reason = reason, busy = false)
            return
        }
        _state.value = ui.copy(reason = null, busy = true)
        validation = scope.launch {
            val refusal = withContext(session.dispatchers.io) {
                val cal = snapshot.calibration
                val known = (cal.definitionsInBin + cal.allTableDefinitions + cal.xdfDefinitions + cal.a2lDefinitions).distinct()
                pressureSensorStorageRefusal(batch.map { it.first }, known)
                    ?: runCatching { validateDraft(snapshot, batch) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            }
            if (active !== snapshot || _state.value.selected != selected || !isCurrent(snapshot)) return@launch
            if (refusal == null) write = Write(snapshot, target, selected, batch)
            _state.value = _state.value.copy(reason = refusal, canWrite = refusal == null, busy = false)
        }
    }

    fun requestWrite(asked: WriteTarget) {
        if (refuseChangedTarget(asked)) return
        val candidate = write ?: return
        if (candidate.target == asked && isCurrent(candidate.snapshot)) {
            pendingWrite = candidate
            _state.update { it.copy(confirmation = asked) }
        }
    }

    fun dismissWrite() {
        pendingWrite = null
        _state.update { it.copy(confirmation = null) }
    }

    fun confirmWrite() {
        val candidate = pendingWrite ?: return
        dismissWrite()
        if (refuseChangedTarget(candidate.target) || !isCurrent(candidate.snapshot)) return
        write = null
        _state.update { it.copy(canWrite = false, busy = true) }
        scope.launch {
            val check = withContext(session.dispatchers.io) {
                runCatching { validateDraft(candidate.snapshot, candidate.batch) }
            }
            ensureActive()
            if (refuseChangedTarget(candidate.target)) return@launch
            if (!isCurrent(candidate.snapshot) || active !== candidate.snapshot || _state.value.selected != candidate.preset) {
                _state.update { it.copy(busy = false) }
                return@launch
            }
            val result = check.fold(
                onSuccess = { gateway.writeBatchToDraft(candidate.batch, asked = candidate.target) },
                onFailure = { BinWriteOutcome.Error(it.message ?: "Could not validate the pressure sensor write") },
            )
            _state.update { it.copy(outcome = result, busy = false) }
            when (result) {
                BinWriteOutcome.Success -> waitingForCommit = gateway.commitCount.value
                is BinWriteOutcome.Error -> if (active === candidate.snapshot && isCurrent(candidate.snapshot)) {
                    prepare(candidate.snapshot)
                }
            }
        }
    }

    private fun writeSource(snapshot: Snapshot): File? = when (val target = snapshot.target) {
        is WriteTarget.ToDraft -> target.draft.binFile
        is WriteTarget.ToNewDraft -> snapshot.calibration.binFile
        is WriteTarget.Refused -> null
    }

    private fun validateDraft(snapshot: Snapshot, batch: List<Pair<TableDefinition, Map3d>>) {
        val bin = checkNotNull(writeSource(snapshot))
        val definitions = batch.map { it.first }
        val decoded = repo.readTablesFromBin(bin, definitions).getOrThrow()
        val expected = snapshot.calibration.tables.filter { it.first in definitions }.toMap()
        check(decoded.size == definitions.size && decoded.all { (definition, map) -> expected[definition] == map }) {
            "Pressure sensor values changed. Reopen the draft to review them."
        }
        gateway.checkBatch(bin, batch)
    }

    private fun refuseChangedTarget(asked: WriteTarget): Boolean {
        if (gateway.resolveWriteTarget() == asked) return false
        _state.update { it.copy(outcome = changedDraft, busy = false) }
        return true
    }

    private fun isCurrent(snapshot: Snapshot): Boolean =
        repo.state.value === snapshot.calibration && gateway.commitCount.value == snapshot.commit &&
            gateway.resolveWriteTarget() == snapshot.target

    override fun close() {
        scope.cancel()
    }
}
