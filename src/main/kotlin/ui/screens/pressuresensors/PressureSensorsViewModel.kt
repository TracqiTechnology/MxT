package ui.screens.pressuresensors

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.med17.PressureSensorConstant
import domain.model.med17.PressureSensorDefinition
import domain.model.med17.PressureSensorInterface
import domain.model.med17.PressureSensorKey
import domain.model.med17.PressureSensorPosition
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
import ui.components.parseDecimalOrNull
import java.io.Closeable
import java.io.File
import java.util.Locale

internal data class PressureSensorsUiState(
    val loading: Boolean = true,
    val target: WriteTarget = WriteTarget.Refused("No draft is open"),
    val definition: PressureSensorDefinition? = null,
    /** What is typed over the file's values, as typed. */
    val typed: Map<PressureSensorKey, String> = emptyMap(),
    /** The typed values that read as numbers. */
    val values: Map<PressureSensorKey, Double> = emptyMap(),
    /** The constants a write would change. */
    val changes: List<PressureSensorKey> = emptyList(),
    val changeCount: Int = 0,
    /** Why what is typed cannot be written. */
    val reason: String? = null,
    val openSetup: Boolean = false,
    val busy: Boolean = false,
    val canWrite: Boolean = false,
    val confirmation: WriteTarget? = null,
    val outcome: BinWriteOutcome? = null,
    /** Write was pressed with no value changed. */
    val nothingToWrite: Boolean = false,
)

/** The file's value as its field shows it, with [atLeast] that many decimals unless it is a whole number. */
internal fun sensorFieldText(
    value: Double,
    constant: PressureSensorConstant,
    type: PressureSensorInterface?,
    atLeast: Int = 0,
): String {
    val decimals = when (constant) {
        PressureSensorConstant.SensorType -> 0
        PressureSensorConstant.Factor -> maxOf(atLeast, if (type == PressureSensorInterface.Sent) 4 else 2)
        else -> maxOf(atLeast, 2)
    }
    return String.format(Locale.ROOT, "%.${decimals}f", value)
}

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
    )

    private data class Write(
        val snapshot: Snapshot,
        val target: WriteTarget,
        val values: Map<PressureSensorKey, Double>,
        val batch: List<Pair<TableDefinition, Map3d>>,
    )

    private data class Source(val bin: File?, val definitionFile: File?, val definition: PressureSensorDefinition)

    private var active: Snapshot? = null
    private var previousSource: Source? = null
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
            _state.value = PressureSensorsUiState(loading = false, target = target,
                reason = parseError ?: "No BIN is loaded", confirmation = pendingWrite?.target)
            return
        }
        _state.value = previous.copy(loading = true, target = target, canWrite = false)
        val definition = withContext(session.dispatchers.default) {
            resolvePressureSensors(cal.tables, cal.allTableDefinitions, cal.withheldDefinitions)
        }
        val source = Source(cal.binFile, cal.xdfSource, definition)
        val sameSource = source == previousSource
        // Typed values stay while the file's own values do.
        val sameValues = definition == previousSource?.definition
        val firstWrite = cal.firstDraftWrite?.moves(previousSource?.bin, source.bin) == true
        previousSource = source
        val snapshot = Snapshot(cal, target, commit, definition)
        active = snapshot
        val latest = _state.value
        _state.value = PressureSensorsUiState(
            loading = false, target = target, definition = definition,
            typed = if (sameValues) latest.typed else emptyMap(),
            reason = definition.issue, openSetup = definition.issue != null,
            confirmation = pendingWrite?.target,
            outcome = latest.outcome.takeIf {
                sameSource || firstWrite ||
                    (previous.target == target && (it == BinWriteOutcome.Success || it == changedDraft)) ||
                    (it == changedDraft && it != previous.outcome)
            },
        )
        prepare(snapshot)
    }

    /** Types [text] over the file's value of [key]. The file's own value typed back is no longer a typed one. */
    fun type(key: PressureSensorKey, text: String) {
        val snapshot = active ?: return
        val field = snapshot.definition.fields(key.position).firstOrNull { it.key == key } ?: return
        val file = sensorFieldText(field.value, key.constant, snapshot.definition.interfaceType)
        edit(snapshot) { if (text == file && !field.differs) it - key else it + (key to text) }
    }

    /** Takes back everything typed on one sensor's card. */
    fun reset(position: PressureSensorPosition) {
        val snapshot = active ?: return
        edit(snapshot) { typed -> typed.filterKeys { it.position != position } }
    }

    private fun edit(snapshot: Snapshot, change: (Map<PressureSensorKey, String>) -> Map<PressureSensorKey, String>) {
        if (_state.value.confirmation != null) return
        validation?.cancel()
        write = null
        _state.update { it.copy(typed = change(it.typed), outcome = null, nothingToWrite = false) }
        prepare(snapshot)
    }

    private fun prepare(snapshot: Snapshot) {
        val ui = _state.value
        val definition = snapshot.definition
        val values = ui.typed.mapNotNull { (key, text) ->
            text.parseDecimalOrNull()?.takeIf(Double::isFinite)?.let { key to it }
        }.toMap()
        val unread = ui.typed.keys.firstOrNull { it !in values }
            ?.let { "${it.position.title} ${it.constant.label.lowercase()} is not a number" }
        val refusal = definition.issue ?: unread ?: definition.refusal(values)
        val batch = if (refusal == null) definition.writes(values).orEmpty() else emptyList()
        val written = batch.map { it.first }.toSet()
        val changes = values.keys.filter { key ->
            definition.fields(key.position).firstOrNull { it.key == key }?.symbols
                ?.any { definition.definitionOf(it) in written } == true
        }.sortedWith(compareBy({ it.position }, { it.constant }))
        val prepared = ui.copy(values = values, changes = changes, changeCount = batch.size, busy = false)
        if (batch.isEmpty()) {
            _state.value = prepared.copy(reason = refusal, canWrite = refusal == null)
            return
        }
        val target = snapshot.target
        val bin = writeSource(snapshot)
        if (bin == null || bin.absoluteFile != snapshot.calibration.mapSource?.absoluteFile) {
            val reason = if (target is WriteTarget.ToDraft) "Open ${target.label} before writing"
                else if (target is WriteTarget.Refused) null
                else "The open BIN changed before this write ran. Nothing was written."
            _state.value = prepared.copy(reason = reason, canWrite = false)
            return
        }
        _state.value = prepared.copy(reason = null, canWrite = false)
        validation = scope.launch {
            val refused = withContext(session.dispatchers.io) {
                val cal = snapshot.calibration
                val known = (cal.definitionsInBin + cal.allTableDefinitions + cal.xdfDefinitions + cal.a2lDefinitions).distinct()
                pressureSensorStorageRefusal(batch.map { it.first }, known)
                    ?: runCatching { validateDraft(snapshot, batch) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            }
            if (active !== snapshot || _state.value.values != values || !isCurrent(snapshot)) return@launch
            if (refused == null) write = Write(snapshot, target, values, batch)
            _state.update { it.copy(reason = refused, canWrite = refused == null) }
        }
    }

    fun requestWrite(asked: WriteTarget) {
        if (refuseChangedTarget(asked)) return
        if (_state.value.changeCount == 0) {
            // With nothing changed a write changes nothing: no draft is opened for it.
            _state.update { it.copy(nothingToWrite = true, outcome = null) }
            return
        }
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
            if (!isCurrent(candidate.snapshot) || active !== candidate.snapshot || _state.value.values != candidate.values) {
                _state.update { it.copy(busy = false) }
                return@launch
            }
            val result = check.fold(
                onSuccess = { gateway.writeBatchToDraft(candidate.batch, asked = candidate.target) },
                onFailure = { BinWriteOutcome.Error(it.message ?: "Could not validate the pressure sensor write") },
            )
            _state.update {
                if (result == BinWriteOutcome.Success) {
                    it.copy(outcome = result, busy = false, typed = emptyMap(), values = emptyMap(),
                        changes = emptyList(), changeCount = 0)
                } else it.copy(outcome = result, busy = false)
            }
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
