package ui.screens.range

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeAxes
import domain.model.range.RangeAxis
import domain.model.range.RangeCodec
import domain.model.range.RangeMapKind
import domain.model.range.RangeMapOnAxis
import domain.model.range.RangeProposal
import domain.model.range.RangeQuantity
import domain.model.range.RangeResample
import domain.model.range.RangeRow
import domain.model.range.RangeSpec
import domain.model.range.RangeStorage
import domain.model.range.RangeStorageKey
import domain.model.range.RangeText
import domain.model.range.RangeWritePlan
import domain.model.range.RangeWritePlanner
import domain.model.sharedaxis.PastTop
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.session.CarSession
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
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
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion

private const val WAITING_FOR_REREAD = "Waiting for the BIN to re-read"
private const val MAPS_CHANGED = "The maps changed while the question was open. Nothing was written."

/** The highest load and rpm the car's logs reached. */
private data class Logged(
    val load: Double? = null,
    val rpm: Double? = null,
    val reading: Boolean = false,
    /** The names of the logs that could not be read. */
    val unread: List<String> = emptyList(),
)

/** What the page is worked out from: the open file, the logs, and what the tuner chose. */
private data class Inputs(
    val calibration: CalibrationState,
    val logged: Logged = Logged(),
    val ticks: Map<String, Boolean> = emptyMap(),
    /** Tops typed by hand, by row id. */
    val tops: Map<String, String> = emptyMap(),
    /** Breakpoint rows typed or pasted by hand. */
    val edits: Map<String, Map<RangeStorageKey, List<Double>>> = emptyMap(),
    val selected: String? = null,
)

/** What one row comes to: its new top and, per storage that moves, its new breakpoints. */
private data class Stretch(
    val axis: RangeAxis,
    val logged: Double?,
    val top: Double?,
    val rows: Map<RangeStorageKey, List<Double>>,
    val refusal: String?,
    val runsPast: Boolean,
    val tickable: Boolean,
    val ticked: Boolean,
)

private class Derived(
    val stretches: List<Stretch>,
    val plan: RangeWritePlan,
    val selected: Stretch?,
    val selectedPlan: RangeWritePlan,
)

class RangeViewModel(
    private val session: CarSession,
    /** The car's Range rows; null on a car without the page. */
    private val spec: RangeSpec? = session.ecuModule.workflow.range,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default)
    private val inputs = MutableStateFlow(Inputs(session.calibration.state.value))
    private val _uiState = MutableStateFlow(RangeUiState())
    val uiState: StateFlow<RangeUiState> = _uiState.asStateFlow()

    private var logSignature: String? = null
    private var logJob: Job? = null
    private var questionJob: Job? = null

    /** The axes of the file's maps, and the rows proposed for them; both go when the maps change. */
    private var axesOf: Pair<CalibrationState, List<RangeAxis>>? = null
    private val proposals = ConcurrentHashMap<Pair<RangeStorage, Double>, Result<RangeProposal>>()

    /** The maps last read, the ones what was chosen is about, and the BIN they were read from. */
    private var chosenFor: List<Pair<TableDefinition, Map3d>> = emptyList()
    private var chosenFrom: File? = null

    init {
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect(::onCalibration)
        }
        scope.launch {
            inputs.collectLatest { publish(it) }
        }
    }

    private fun onCalibration(calibration: CalibrationState) {
        // A file still being read has no maps yet; what was chosen holds until it is read.
        val read = calibration.tables.isNotEmpty() || calibration.binParseError != null
        val before = chosenFor
        val others = read && before.isNotEmpty() && calibration.tables != before
        // The first write into a new draft is the same car's work going on, not another BIN.
        val draftOpened = others && calibration.firstDraftWrite?.moves(chosenFrom, calibration.mapSource) == true
        val unmoved = if (draftOpened) unmovedAxes(calibration.definitionsInBin, before, calibration.tables) else emptySet()
        if (calibration.tables.isNotEmpty()) {
            chosenFor = calibration.tables
            chosenFrom = calibration.mapSource
        }
        inputs.update { current ->
            if (others) {
                Inputs(
                    calibration, current.logged,
                    ticks = current.ticks.filterKeys { it in unmoved },
                    tops = current.tops.filterKeys { it in unmoved },
                    edits = current.edits.filterKeys { it in unmoved },
                    selected = current.selected,
                )
            } else {
                current.copy(calibration = calibration)
            }
        }
    }

    /** The rows whose breakpoints [after] holds as [before] did. */
    private fun unmovedAxes(
        definitions: List<TableDefinition>,
        before: List<Pair<TableDefinition, Map3d>>,
        after: List<Pair<TableDefinition, Map3d>>,
    ): Set<String> {
        val range = spec ?: return emptySet()
        fun breakpoints(tables: List<Pair<TableDefinition, Map3d>>) = RangeAxes.find(range, definitions, tables)
            .associate { axis -> axis.id to axis.storages.map { it.key to it.breakpoints } }
        val new = breakpoints(after)
        return breakpoints(before).filter { (id, rows) -> new[id] == rows }.keys
    }

    /** Reads the highest load and rpm of [files]; [signature] says which logs, by content. */
    fun syncLogs(signature: String?, files: List<File>) {
        if (signature == logSignature) return
        logSignature = signature
        logJob?.cancel()
        inputs.update { it.copy(logged = Logged()) }
        if (files.isEmpty()) return
        inputs.update { it.copy(logged = Logged(reading = true)) }
        logJob = scope.launch {
            var load: Double? = null
            var rpm: Double? = null
            val unread = mutableListOf<String>()
            for (file in files) {
                val summary = try {
                    session.logs.summarizeKfmiopEnvelope(session.ecuModule, listOf(file), null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    System.err.println("Range: could not read ${file.name}: ${e.message}")
                    null
                }
                ensureActive()
                // A parser gives nothing both for a file it cannot read and for one with nothing to count.
                if (summary == null) {
                    unread += file.name
                    continue
                }
                load = maxOf(load ?: summary.peakLoadPercent, summary.peakLoadPercent)
                if (summary.peakRpm > 0.0) rpm = maxOf(rpm ?: summary.peakRpm, summary.peakRpm)
            }
            inputs.update { it.copy(logged = Logged(load, rpm, unread = unread.toList())) }
        }
    }

    fun select(id: String) = choose { it.copy(selected = id) }

    fun setTicked(id: String, ticked: Boolean) = choose { it.copy(ticks = it.ticks + (id to ticked)) }

    /** A new top for a row proposes its breakpoints again, so what was typed into them goes. */
    fun setTop(id: String, text: String) {
        _uiState.update { state ->
            state.copy(selected = state.selected?.let { if (it.id == id) it.copy(topText = text) else it })
        }
        choose { it.copy(tops = it.tops + (id to text), edits = it.edits - id) }
    }

    /** The breakpoints typed or pasted for the storages in [keys] of the row [id]. */
    fun setBreakpoints(id: String, keys: List<RangeStorageKey>, values: List<Double>) = choose {
        // Typed breakpoints end at their own top, so they replace a top that reads as no number.
        val unreadable = it.tops[id]?.let { text -> text.parseDecimalOrNull() == null } == true
        it.copy(
            tops = if (unreadable) it.tops - id else it.tops,
            edits = it.edits + (id to (it.edits[id].orEmpty() + keys.associateWith { values })),
        )
    }

    private fun choose(change: (Inputs) -> Inputs) {
        inputs.update(change)
        _uiState.update { it.copy(pending = null, writeOutcome = null) }
    }

    /** Asks before writing exactly the batch the choices come to now, whatever the page has drawn so far. */
    fun requestWrite(target: WriteTarget = session.binWriter.resolveWriteTarget()) {
        if (target is WriteTarget.Refused) return
        val now = inputs.value
        questionJob?.cancel()
        questionJob = scope.launch {
            val derived = derive(now)
            val plan = derived.plan
            if (reasonFor(now, derived) != null || plan.batch.isEmpty()) return@launch
            val changes = derived.stretches.mapNotNull { stretch ->
                plan.changes[stretch.axis.id]?.let { stretch.axis.spec.label to it }
            }
            val what = RangeUiState(axisCount = plan.axisCount, mapCount = plan.mapCount).writeWhat
            val question = RangePendingWrite(
                target.writeQuestion(what), changes, target, plan.batch, now.calibration.tables,
            )
            ensureActive()
            _uiState.update {
                // A choice or a re-read since the click makes this a question about something else.
                if (inputs.value !== now) it else it.copy(pending = question, writeOutcome = null)
            }
        }
    }

    fun dismissWrite() = _uiState.update { it.copy(pending = null) }

    /** Writes what the question showed, unless the file or the draft has changed under it, and says which. */
    fun confirmWrite() {
        val pending = _uiState.value.pending ?: return
        _uiState.update { it.copy(pending = null) }
        val now = inputs.value.copy(calibration = session.calibration.state.value)
        scope.launch {
            val derived = derive(now)
            // Checked and written where the choices are made, so nothing comes between the two.
            withContext(session.dispatchers.main) {
                val latest = session.calibration.state.value
                val target = session.binWriter.resolveWriteTarget()
                val refusal = when {
                    target != pending.target -> targetChanged(target)
                    latest.tables != pending.tables || now.calibration.tables != pending.tables -> MAPS_CHANGED
                    latest.isRereadPending -> WAITING_FOR_REREAD
                    else -> reasonFor(now, derived) ?: MAPS_CHANGED.takeIf { derived.plan.batch != pending.batch }
                }
                val outcome = refusal?.let(BinWriteOutcome::Error)
                    ?: session.binWriter.writeBatchToDraft(pending.batch, asked = pending.target)
                _uiState.update { it.copy(writeOutcome = outcome) }
            }
        }
    }

    private fun targetChanged(now: WriteTarget): String =
        (now as? WriteTarget.Refused)?.reason ?: WriteTarget.DRAFT_CHANGED

    fun clearSuccess() = _uiState.update {
        if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it
    }

    private suspend fun publish(now: Inputs) {
        val derived = derive(now)
        coroutineContext.ensureActive()
        val calibration = now.calibration
        val selected = derived.selected
        val reading = calibration.tables.isEmpty() && calibration.binParseError == null && calibration.isReading
        _uiState.update { previous ->
            // A file still being read has no batch to compare with yet.
            val pending = previous.pending?.takeIf { calibration.tables.isEmpty() || it.batch == derived.plan.batch }
            // Choices take the question away as they are made; one that goes here over other maps says why.
            val dropped = previous.pending?.takeIf { pending == null && it.tables != calibration.tables }
            previous.copy(
                rows = derived.stretches.map(::row),
                selected = selected?.let { selection(now, it, derived) },
                runPastCount = derived.stretches.count { it.runsPast },
                axisCount = derived.plan.axisCount,
                mapCount = derived.plan.mapCount,
                reason = reasonFor(now, derived),
                missingAll = derived.stretches.takeIf { all -> all.isNotEmpty() && all.all { it.axis.isMissing } }
                    ?.first()?.axis?.spec?.missingMapName,
                reading = reading,
                readingLogs = now.logged.reading,
                unreadLogs = now.logged.unread,
                pending = pending,
                writeOutcome = dropped?.let {
                    val target = session.binWriter.resolveWriteTarget()
                    BinWriteOutcome.Error(if (target != it.target) targetChanged(target) else MAPS_CHANGED)
                } ?: previous.writeOutcome,
            )
        }
    }

    private fun reasonFor(now: Inputs, derived: Derived): String? {
        if (now.calibration.isRereadPending) return WAITING_FOR_REREAD
        // The selected row's reason comes first; a row that is not ticked does not hold up the others.
        val wanted = derived.stretches.filter { it.ticked }.sortedBy { it.axis.id != derived.selected?.axis?.id }
        return wanted.firstNotNullOfOrNull { it.refusal } ?: derived.plan.refusal
    }

    private fun axes(calibration: CalibrationState): List<RangeAxis> {
        val range = spec ?: return emptyList()
        synchronized(proposals) {
            axesOf?.let { (state, axes) ->
                if (state.tables === calibration.tables && state.axisFamilies === calibration.axisFamilies) return axes
            }
            proposals.clear()
            val axes = RangeAxes.find(range, calibration.definitionsInBin, calibration.tables, calibration.axisFamilies)
            axesOf = calibration to axes
            return axes
        }
    }

    private fun derive(now: Inputs): Derived {
        val axes = axes(now.calibration)
        val stretches = axes.map { stretch(it, now) }
        val selected = stretches.firstOrNull { it.axis.id == now.selected }
            ?: stretches.firstOrNull { it.runsPast }
            ?: stretches.firstOrNull { !it.axis.isMissing }
        val choices = stretches.filter { it.ticked && it.refusal == null }.associate { it.axis.id to it.rows }
        val plan = plan(axes, choices, now.calibration)
        // A row that is shown but not ticked still says what writing it would do.
        val selectedPlan = if (selected == null || selected.axis.id in choices || selected.rows.isEmpty()) plan
        else plan(axes, mapOf(selected.axis.id to selected.rows), now.calibration)
        return Derived(stretches, plan, selected, selectedPlan)
    }

    private fun plan(
        axes: List<RangeAxis>,
        choices: Map<String, Map<RangeStorageKey, List<Double>>>,
        calibration: CalibrationState,
    ): RangeWritePlan = RangeWritePlanner.plan(axes, choices, calibration, session.binWriter)

    private fun stretch(axis: RangeAxis, now: Inputs): Stretch {
        val logged = if (axis.spec.quantity == RangeQuantity.LOAD) now.logged.load else now.logged.rpm
        val fileTop = axis.fileTop
            ?: return Stretch(axis, logged, null, emptyMap(), null, runsPast = false, tickable = false, ticked = false)
        val runsPast = logged != null && logged > fileTop
        val first = axis.storages.first()
        val table = first.owner.first.tableName
        var refusal: String? = null

        val text = now.tops[axis.id]
        val typed = text?.let { it.parseDecimalOrNull() ?: fileTop }
        if (text != null && text.parseDecimalOrNull() == null) {
            refusal = "Refusing to write '$table': the new top is not a number"
        }
        val top: Double? = when {
            typed != null -> typed
            logged != null && runsPast -> RangeRow.proposedTop(first.axis, logged, table, session.binWriter)
                .onFailure { refusal = it.message }
                .getOrNull()
            else -> fileTop
        }

        val rows = LinkedHashMap<RangeStorageKey, List<Double>>()
        val edits = now.edits[axis.id].orEmpty()
        for (storage in axis.storages) {
            val edited = edits[storage.key]
            val stored = top?.let { RangeCodec.nearest(storage.axis, it) }
            val result: Result<List<Double>>? = when {
                edited != null -> validate(storage, edited)
                // Rounding must not bring a top the axis cannot store back inside its range.
                stored != null && stored > storage.top ->
                    RangeRow.storable(storage.axis, top, storage.owner.first.tableName, session.binWriter)
                        .mapCatching { validate(storage, propose(storage, stored).getOrThrow().row).getOrThrow() }
                else -> null
            }
            result?.onSuccess { rows[storage.key] = it }?.onFailure { refusal = refusal ?: it.message }
        }
        // The page shows the top of the rows that will be written: the typed ones first, else the proposed.
        val tops = edits.keys.mapNotNull { rows[it]?.last() }.ifEmpty { rows.values.map { it.last() } }
        val shownTop = tops.maxOrNull() ?: top

        val above = shownTop != null && shownTop > fileTop
        // A refused row can always be unticked, so it never holds up the others for good.
        val tickable = above || refusal != null
        val wanted = now.ticks[axis.id] ?: (runsPast || refusal != null)
        return Stretch(axis, logged, shownTop, rows, refusal, runsPast, tickable, ticked = tickable && wanted)
    }

    private fun validate(storage: RangeStorage, row: List<Double>): Result<List<Double>> =
        RangeRow.validate(storage.axis, storage.breakpoints, row, storage.owner.first.tableName, session.binWriter)

    private fun propose(storage: RangeStorage, top: Double): Result<RangeProposal> =
        proposals.getOrPut(storage to top) {
            RangeRow.propose(
                storage.breakpoints, top, storage.axis, storage.owner.first.tableName,
                storage.readers.map { RangeMapOnAxis(it.kind, it.definition.zAxis, it.map, it.along) }
            )
        }

    private fun row(stretch: Stretch) = RangeAxisRowUi(
        id = stretch.axis.id,
        label = stretch.axis.spec.label,
        maps = stretch.axis.mapsOnAxis,
        fileTop = stretch.axis.fileTop,
        logged = stretch.logged,
        newTop = stretch.top?.takeIf { top -> stretch.axis.fileTop?.let { top > it } == true },
        runsPast = stretch.runsPast,
        tickable = stretch.tickable,
        ticked = stretch.ticked,
        missingMapName = stretch.axis.spec.missingMapName.takeIf { stretch.axis.isMissing },
    )

    private fun selection(now: Inputs, stretch: Stretch, derived: Derived): RangeSelectionUi {
        val axis = stretch.axis
        val edits = now.edits[axis.id].orEmpty()
        // Typed breakpoints end at their own top, which the field then shows in place of one typed before.
        val typedTop = now.tops[axis.id]?.takeUnless { edits.keys.any { it in stretch.rows } }
        val breakpoints = axis.storages
            .map { storage ->
                // What was typed stays on screen, also while it is refused.
                val shown = edits[storage.key] ?: stretch.rows[storage.key] ?: storage.breakpoints
                Triple(storage, storage.breakpoints, shown)
            }
            .groupBy { it.second to it.third }
            .map { (pair, storages) ->
                RangeBreakpointsUi(
                    keys = storages.map { it.first.key },
                    owner = storages.first().first.owner.first.tableName,
                    old = pair.first,
                    new = pair.second,
                )
            }
        val preview = axis.storages.firstOrNull()?.let { preview(it, stretch, derived.selectedPlan) }
        return RangeSelectionUi(
            id = axis.id,
            label = axis.spec.label,
            unit = axis.spec.unit,
            topText = typedTop ?: stretch.top?.let { RangeText.number(it) }.orEmpty(),
            breakpointCount = axis.storages.firstOrNull()?.breakpoints?.size ?: 0,
            mapsOnIt = axis.mapsOnAxis,
            breakpoints = breakpoints,
            change = derived.selectedPlan.changes[axis.id],
            previewTitle = axis.spec.previewTitle,
            preview = preview?.first,
            ringAboveX = preview?.second,
            ringAboveY = preview?.third,
        )
    }

    /** The row's first anchor map as the write leaves it, with the old tops of the axes that move. */
    private fun preview(storage: RangeStorage, stretch: Stretch, plan: RangeWritePlan): Triple<Map3d, Double?, Double?> {
        val (definition, original) = storage.owner
        val written = plan.batch.firstOrNull { it.first.zAxis.address == definition.zAxis.address }?.second
        val onX = stretch.axis.spec.anchorAxis == RangeAnchorAxis.X
        val row = stretch.rows[storage.key]?.toTypedArray()
        val quantity = stretch.axis.spec.quantity
        val pastTop = PastTop.of(
            x = quantity.takeIf { onX },
            y = quantity.takeUnless { onX },
            ignition = storage.readers.any {
                it.definition.zAxis.address == definition.zAxis.address && it.kind == RangeMapKind.IGNITION
            },
        )
        val map = written ?: if (row == null) original else runCatching {
            val resampled = RangeResample.onto(definition.zAxis, original, row.takeIf { onX }, row.takeUnless { onX }, pastTop)
            SharedAxisBatch.atStorageLimit(definition, resampled).first
        }.getOrDefault(original)
        return Triple(
            map,
            original.xAxis.lastOrNull().takeUnless { map.xAxis.contentEquals(original.xAxis) },
            original.yAxis.lastOrNull().takeUnless { map.yAxis.contentEquals(original.yAxis) },
        )
    }

    override fun close() {
        scope.cancel()
    }
}
