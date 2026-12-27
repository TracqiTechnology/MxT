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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.screens.configuration.saveHardware
import java.io.Closeable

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
    val confirmation: WriteTarget.ToDraft? = null,
    val outcome: BinWriteOutcome? = null,
)

internal class PressureSensorsViewModel(private val session: CarSession) : Closeable {
    private val repo = session.calibration
    private val gateway = session.binWriter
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
        val target: WriteTarget.ToDraft,
        val preset: PressureSensorPreset,
        val batch: List<Pair<TableDefinition, Map3d>>,
    )

    private data class Source(
        val bin: java.io.File?,
        val definitionFile: java.io.File?,
        val definition: PressureSensorDefinition,
        val presets: List<PressureSensorPreset>,
    )

    private var active: Snapshot? = null
    private var previousSource: Source? = null
    private var write: Write? = null
    private var validation: Job? = null
    private var waitingForCommit: Long? = null

    init {
        scope.launch {
            combine(repo.state, gateway.writeTargetFlow, gateway.commitCount, ::Triple).collectLatest { (cal, target, commit) ->
                refresh(cal, target, commit)
            }
        }
        // The range saved with the car is the pick: a change made in Setup reaches the open page.
        scope.launch {
            session.settings.hardware.map { it.pressureSensorsBar }.distinctUntilChanged().collect {
                active?.let(::show)
            }
        }
    }

    /** The car's saved range, else the file's; none when the car's is one this file cannot hold. */
    private fun carRange(presets: List<PressureSensorPreset>, matched: PressureSensorPreset?): PressureSensorPreset? {
        val saved = session.settings.hardware.value.pressureSensorsBar ?: return matched
        return presets.singleOrNull { it.bar == saved }
    }

    private fun show(snapshot: Snapshot) {
        validation?.cancel()
        write = null
        val ui = _state.value
        _state.value = ui.copy(selected = carRange(snapshot.presets, ui.matched), outcome = null, confirmation = null, canWrite = false)
        prepare(snapshot)
        noteUnavailable()
    }

    private fun noteUnavailable() {
        val saved = session.settings.hardware.value.pressureSensorsBar ?: return
        val ui = _state.value
        if (ui.selected == null && ui.definition?.issue == null) {
            _state.value = ui.copy(reason = "$saved bar is not available on this car")
        }
    }

    private suspend fun refresh(cal: CalibrationState, target: WriteTarget, commit: Long) {
        validation?.cancel()
        write = null
        active = null
        val previous = _state.value
        if (cal.isReading || cal.isRereadPending || cal.readCommit < (waitingForCommit ?: 0L)) {
            _state.value = previous.copy(loading = true, target = target, canWrite = false, confirmation = null)
            return
        }
        waitingForCommit = null
        val parseError = cal.xdfParseError ?: cal.a2lParseError ?: cal.binParseError
        if (cal.binFile == null || parseError != null) {
            previousSource = null
            _state.value = PressureSensorsUiState(loading = false, target = target,
                reason = parseError ?: "No BIN is loaded")
            return
        }
        _state.value = previous.copy(loading = true, target = target, canWrite = false, confirmation = null)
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
        previousSource = source
        val snapshot = Snapshot(cal, target, commit, definition, presets)
        active = snapshot
        _state.value = PressureSensorsUiState(
            loading = false, target = target, definition = definition, presets = presets, matched = matched,
            selected = carRange(presets, matched),
            reason = definition.issue, openSetup = definition.issue != null,
            outcome = previous.outcome.takeIf { sameSource || it == BinWriteOutcome.Success && previous.target == target },
        )
        prepare(snapshot)
        noteUnavailable()
    }

    /** Saves the range with the car; the BIN changes only from the write band. */
    fun select(bar: Int) {
        val snapshot = active ?: return
        if (snapshot.presets.none { it.bar == bar }) return
        val error = session.settings.saveHardware { it.copy(pressureSensorsBar = bar) }
        if (error != null) {
            _state.value = _state.value.copy(reason = error)
        }
    }

    private fun prepare(snapshot: Snapshot) {
        val ui = _state.value
        val selected = ui.selected
        val target = snapshot.target as? WriteTarget.ToDraft
        val batch = selected?.let(snapshot.definition::writes)
        if (selected == null || selected == ui.matched || target == null || batch == null) {
            _state.value = ui.copy(reason = snapshot.definition.issue, busy = false)
            return
        }
        if (target.draft.binFile.absoluteFile != snapshot.calibration.mapSource?.absoluteFile) {
            _state.value = ui.copy(reason = "Open ${target.label} before writing", busy = false)
            return
        }
        _state.value = ui.copy(reason = null, busy = true)
        validation = scope.launch {
            val refusal = withContext(session.dispatchers.io) {
                val cal = snapshot.calibration
                val known = (cal.definitionsInBin + cal.allTableDefinitions + cal.xdfDefinitions + cal.a2lDefinitions).distinct()
                pressureSensorStorageRefusal(batch.map { it.first }, known)
                    ?: runCatching { validateDraft(snapshot, target, batch) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            }
            if (active !== snapshot || _state.value.selected != selected || !isCurrent(snapshot)) return@launch
            if (refusal == null) write = Write(snapshot, target, selected, batch)
            _state.value = _state.value.copy(reason = refusal, canWrite = refusal == null, busy = false)
        }
    }

    fun requestWrite() {
        val candidate = write ?: return
        if (isCurrent(candidate.snapshot)) _state.value = _state.value.copy(confirmation = candidate.target)
    }

    fun dismissWrite() {
        _state.value = _state.value.copy(confirmation = null)
    }

    fun confirmWrite() {
        val candidate = write ?: return
        if (_state.value.confirmation != candidate.target || !isCurrent(candidate.snapshot)) return
        write = null
        _state.value = _state.value.copy(confirmation = null, canWrite = false, busy = true)
        scope.launch {
            val check = withContext(session.dispatchers.io) {
                runCatching { validateDraft(candidate.snapshot, candidate.target, candidate.batch) }
            }
            ensureActive()
            if (!isCurrent(candidate.snapshot) || active !== candidate.snapshot || _state.value.selected != candidate.preset) return@launch
            val result = check.fold(
                onSuccess = { gateway.writeBatchToDraft(candidate.batch) },
                onFailure = { BinWriteOutcome.Error(it.message ?: "Could not validate the pressure sensor write") },
            )
            _state.value = _state.value.copy(outcome = result, busy = false)
            when (result) {
                BinWriteOutcome.Success -> waitingForCommit = gateway.commitCount.value
                is BinWriteOutcome.Error -> prepare(candidate.snapshot)
            }
        }
    }

    private fun validateDraft(snapshot: Snapshot, target: WriteTarget.ToDraft, batch: List<Pair<TableDefinition, Map3d>>) {
        val definitions = batch.map { it.first }
        val decoded = repo.readTablesFromBin(target.draft.binFile, definitions).getOrThrow()
        val expected = snapshot.calibration.tables.filter { it.first in definitions }.toMap()
        check(decoded.size == definitions.size && decoded.all { (definition, map) -> expected[definition] == map }) {
            "Pressure sensor values changed. Reopen the draft to review them."
        }
        gateway.checkBatch(target.draft.binFile, batch)
    }

    private fun isCurrent(snapshot: Snapshot): Boolean =
        repo.state.value === snapshot.calibration && gateway.commitCount.value == snapshot.commit &&
            gateway.resolveWriteTarget() == snapshot.target

    override fun close() {
        scope.cancel()
    }
}
