package ui.screens.enginespeed

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.me7settings.Me7Settings
import domain.model.me7settings.SettingsSnapshot
import domain.model.me7settings.SettingsTable
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.EcuWorkflowDescriptor.SettingsPage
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

internal data class SettingsUiState<E : Any, V : Any>(
    val loading: Boolean = true,
    val target: WriteTarget = WriteTarget.Refused("No draft is open"),
    val edits: E,
    val view: V? = null,
    val missing: List<String> = emptyList(),
    /** The maps the write would change; empty when there is nothing to write. */
    val changes: List<String> = emptyList(),
    val canWrite: Boolean = false,
    val busy: Boolean = false,
    val reason: String? = null,
    val outcome: BinWriteOutcome? = null,
)

/** What a page shows for the edits, and the values they ask the file to hold. */
internal class SettingsPlan<V : Any>(val view: V, val values: Map<String, Map3d>, val refusal: String? = null)

/**
 * A settings page over the open revision: state read from the file, only the changed constants written, in one batch
 * into the draft. Edits belong to the BIN and definition they were typed on.
 */
internal abstract class SettingsViewModel<E : Any, V : Any>(
    protected val session: CarSession,
    step: CalibrationStepId,
    private val noEdits: E,
) : Closeable {
    private val repo = session.calibration
    protected val gateway = session.binWriter
    private val changedDraft = BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
    private val page = session.ecuModule.workflow.settingsPages.firstOrNull { it.step == step }
        ?: SettingsPage(step, "", emptyList())
    private val scope = CoroutineScope(SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.main)
    private val _state = MutableStateFlow(SettingsUiState<E, V>(edits = noEdits))
    val state = _state.asStateFlow()

    private data class Source(val bin: File?, val definitionFile: File?, val definitions: List<TableDefinition>)

    private class Snapshot(
        val calibration: CalibrationState,
        val target: WriteTarget,
        val commit: Long,
        val settings: SettingsSnapshot,
    )

    private class Write<E>(val snapshot: Snapshot, val edits: E, val batch: List<SettingsTable>)

    private var active: Snapshot? = null
    private var previousSource: Source? = null
    private var prepared: Write<E>? = null
    private var submitted: E? = null
    private var validation: Job? = null
    private var waitingForCommit: Long? = null

    /** Subclasses call this once their own fields exist. */
    protected fun start() {
        scope.launch {
            combine(repo.state, gateway.writeTargetFlow, gateway.commitCount, ::Triple).collectLatest { (cal, target, commit) ->
                refresh(cal, target, commit)
            }
        }
    }

    /** Reads what the page needs beside its own maps, before the plan is made. */
    protected open suspend fun load(calibration: CalibrationState, snapshot: SettingsSnapshot) {}

    protected abstract fun plan(snapshot: SettingsSnapshot, edits: E): SettingsPlan<V>

    /** [this] without what [written] held and was not typed over since. */
    protected abstract fun E.without(written: E): E

    /** The edits that still mean the same once the file's values are read again. */
    protected open fun E.reread(before: SettingsSnapshot, after: SettingsSnapshot): E = this

    protected fun edit(change: (E) -> E) {
        _state.update { it.copy(edits = change(it.edits), outcome = null) }
        replan()
    }

    /**
     * Makes the plan again after something beside the edits changed. The last write's outcome stays shown, but a
     * success goes once the new plan has something to write: it would read as if that were written too.
     */
    protected fun replan() {
        active?.let { prepare(it, replanned = true) }
    }

    private suspend fun refresh(cal: CalibrationState, target: WriteTarget, commit: Long) {
        validation?.cancel()
        prepared = null
        val before = active?.settings
        active = null
        if (cal.isReading || cal.isRereadPending || cal.readCommit < (waitingForCommit ?: 0L)) {
            lastSettings = before ?: lastSettings
            _state.update { it.copy(loading = true, target = target, canWrite = false) }
            return
        }
        waitingForCommit = null
        val parseError = cal.xdfParseError ?: cal.a2lParseError ?: cal.binParseError
        if (cal.binFile == null || parseError != null) {
            previousSource = null
            lastSettings = null
            submitted = null
            _state.value = SettingsUiState(
                loading = false, target = target, edits = noEdits, reason = parseError ?: "No BIN is loaded",
            )
            return
        }
        _state.update { it.copy(loading = true, target = target, canWrite = false) }
        val settings = withContext(session.dispatchers.default) { Me7Settings.read(cal, page) }
        load(cal, settings)
        val source = Source(cal.binFile, cal.xdfSource, settings.tables.values.map { it.first })
        val previous = previousSource
        val sameSource = previous == source ||
            previous?.definitions == source.definitions && previous.definitionFile == source.definitionFile &&
            cal.firstDraftWrite?.moves(previous.bin, source.bin) == true
        previousSource = source
        val was = before ?: lastSettings
        lastSettings = settings
        var edits = _state.value.edits
        if (!sameSource) {
            edits = noEdits
        } else {
            submitted?.let { edits = edits.without(it) }
            if (was != null) edits = edits.reread(was, settings)
        }
        submitted = null
        val snapshot = Snapshot(cal, target, commit, settings)
        active = snapshot
        _state.update {
            it.copy(
                loading = false, edits = edits, missing = settings.missing,
                outcome = it.outcome.takeIf { outcome -> sameSource || outcome == changedDraft },
            )
        }
        prepare(snapshot)
    }

    private var lastSettings: SettingsSnapshot? = null

    private fun prepare(snapshot: Snapshot, replanned: Boolean = false) {
        validation?.cancel()
        prepared = null
        val edits = _state.value.edits
        val plan = plan(snapshot.settings, edits)
        val bin = snapshot.calibration.mapSource
        _state.update { it.copy(view = plan.view, reason = plan.refusal, canWrite = false) }
        if (bin == null || plan.refusal != null) {
            _state.update { it.copy(changes = emptyList()) }
            return
        }
        validation = scope.launch {
            val result = withContext(session.dispatchers.io) {
                snapshot.settings.prepare(plan.values, bin, gateway)
            }
            if (active !== snapshot || _state.value.edits != edits) return@launch
            val batch = result.getOrElse { refusal ->
                _state.update { it.copy(changes = emptyList(), reason = refusal.message ?: refusal.javaClass.simpleName) }
                return@launch
            }
            val names = batch.map { it.first.tableName.substringBefore(" (") }
            val target = snapshot.target
            val writeBin = writeSource(snapshot)
            val reason = when {
                batch.isEmpty() || writeBin == null -> null
                writeBin.absoluteFile != bin.absoluteFile ->
                    if (target is WriteTarget.ToDraft) "Open ${target.label} before writing"
                    else "The open BIN changed before this write ran. Nothing was written."
                else -> withContext(session.dispatchers.io) {
                    runCatching { gateway.checkBatch(writeBin, batch) }.exceptionOrNull()
                        ?.let { it.message ?: it.javaClass.simpleName }
                }
            }
            if (active !== snapshot || _state.value.edits != edits) return@launch
            val writable = batch.isNotEmpty() && writeBin != null && reason == null
            if (writable) prepared = Write(snapshot, edits, batch)
            // Until the file is read again after a write, the plan still holds what that write wrote.
            val newChanges = replanned && batch.isNotEmpty() && isCurrent(snapshot)
            _state.update {
                it.copy(
                    changes = names, reason = reason, canWrite = writable,
                    outcome = it.outcome.takeUnless { last -> newChanges && last == BinWriteOutcome.Success },
                )
            }
        }
    }

    /** One batch into the draft, after the file still holds what the page showed. */
    fun write(asked: WriteTarget) {
        if (_state.value.busy || refuseChangedTarget(asked)) return
        val candidate = prepared ?: return
        if (candidate.snapshot.target != asked || !isCurrent(candidate.snapshot)) return
        prepared = null
        _state.update { it.copy(canWrite = false, busy = true, outcome = null) }
        scope.launch {
            val check = withContext(session.dispatchers.io) { runCatching { validate(candidate) } }
            ensureActive()
            if (refuseChangedTarget(candidate.snapshot.target)) return@launch
            if (!isCurrent(candidate.snapshot)) {
                _state.update { it.copy(busy = false) }
                return@launch
            }
            // Set before the write: the reread it causes can arrive before this coroutine runs on.
            submitted = candidate.edits
            val result = check.fold(
                onSuccess = { gateway.writeBatchToDraft(candidate.batch, asked = asked) },
                onFailure = { BinWriteOutcome.Error(it.message ?: "Could not check the write") },
            )
            _state.update { it.copy(outcome = result, busy = false) }
            when (result) {
                BinWriteOutcome.Success -> waitingForCommit = gateway.commitCount.value
                is BinWriteOutcome.Error -> {
                    submitted = null
                    if (active === candidate.snapshot && isCurrent(candidate.snapshot)) prepare(candidate.snapshot)
                }
            }
        }
    }

    private fun writeSource(snapshot: Snapshot): File? = when (val target = snapshot.target) {
        is WriteTarget.ToDraft -> target.draft.binFile
        is WriteTarget.ToNewDraft -> snapshot.calibration.binFile
        is WriteTarget.Refused -> null
    }

    /** Every map the page read, not only those written: a codeword changed elsewhere must not be undone. */
    private fun validate(candidate: Write<E>) {
        val bin = checkNotNull(writeSource(candidate.snapshot))
        val shown = candidate.snapshot.settings.tables.values.toList()
        val decoded = repo.readTablesFromBin(bin, shown.map { it.first }).getOrThrow()
        check(decoded.size == shown.size && decoded.indices.all { decoded[it].second == shown[it].second }) {
            "The file's values changed. Nothing was written."
        }
        gateway.checkBatch(bin, candidate.batch)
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
