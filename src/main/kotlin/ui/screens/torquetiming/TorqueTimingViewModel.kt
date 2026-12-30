package ui.screens.torquetiming

import data.writer.SharedAxisBatch
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.CellEdits
import domain.math.map.Map3d
import domain.math.map.snappedTo
import domain.math.with
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.model.kfmiop.Kfmiop
import domain.model.kfmiop.Me7KfmiopMonitor
import domain.model.kfmiop.Me7TorqueSensorBaseline
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.me7.MonitorMap
import domain.model.me7.MonitorTable
import domain.model.me7.TorqueMonitor
import domain.model.me7.TorqueReference
import domain.model.me7.shownMapSensorRange
import domain.model.med17.torque.Med17TorqueMonitorSource
import domain.model.med17.torque.Med17TorquePlanner
import domain.model.range.RangeAxes
import domain.model.range.RangeQuantity
import domain.model.range.RangeStorageKey
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteOutcome
import domain.session.CarSession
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
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import ui.screens.kfmiop.KfmiopAxisConvention
import ui.screens.kfmiop.KfmiopHandoff
import ui.screens.torquetiming.med17.Med17TorqueControls
import ui.screens.torquetiming.med17.Med17TorqueEdits
import ui.screens.torquetiming.med17.Med17TorqueTick
import ui.screens.torquetiming.med17.refusalOf
import ui.screens.signalchain.StepWrite
import ui.screens.signalchain.sharedAxisWarning
import ui.screens.kfmiop.KfmiopUiMapper
import ui.screens.kfmiop.KfmiopUiState
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfzw.KfzwUiState
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzw.withStoredZ
import ui.screens.kfzw.kfzwUpwardExtrapolationWarning
import ui.screens.kfzw.otherAxisReaders
import ui.screens.kfzw.otherAxisWarning
import ui.screens.kfzwop.KfzwopUiState
import ui.screens.kfzwop.KfzwopViewModel
import java.io.Closeable
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** Pills inside the unified Torque & Timing page (`TorqueTiming`, `Med17TorqueTiming`, `KfmiopMonitor`). */
enum class TorqueTimingPill {
    KFMIOP,
    KFMIRL,
    KFZWOP,
    KFZWOP2,
    KFZW,
    KFZW2,
    KNOCK,
    TORQUE_MONITOR,
}

/** Summary of the unified write band for all non-Knock, non-Monitor pills. */
data class PendingBatchSummary(
    val labels: List<String> = emptyList(),
    val logicalCount: Int = 0,
    val title: String = "",
    val what: String = "",
    val canWrite: Boolean = false,
    val refusal: String? = null,
    val atMaximumNotice: String? = null,
)

/** Summary of the write band while the Knock pill is open. */
data class KnockWriteSummary(
    val labels: List<String> = emptyList(),
    val mapCount: Int = 0,
    val title: String = "",
    val what: String = "",
    val largestChangeDeg: Double = 0.0,
    val affectedCells: Int = 0,
    val canWrite: Boolean = false,
    val note: String? = null,
    /** The switches and fuels the logs knocked on that the definition has no table for. */
    val missing: String? = null,
    /** Why the knock cannot be written now, though there is some to take out. */
    val refusal: String? = null,
    val grids: List<KnockGrid> = emptyList(),
    /** Knocking cells over all the maps the logs were read against. */
    val loggedCells: Int = 0,
)

/** One grid of logged knock, and the maps it was read against: more than one where they read the same. */
data class KnockGrid(val maps: List<String>, val overlay: KfzwKnockOverlayResult)

/** Single merged confirmation payload combining all guards, warnings, and atomic batch build. */
data class TorqueTimingPendingWrite(
    val target: WriteTarget,
    val title: String,
    val baseText: String,
    val plan: SharedAxisWritePlan,
    val otherAxisWarningText: String? = null,
    val upwardExtrapolationWarning: String? = null,
    val atMaximumNotice: String? = null,
    val otherDs1SwitchMapsCount: Int = 0,
    val untouchedNote: String? = null,
    val isKnock: Boolean = false,
    val writtenKfmiopSnapshot: Map3d? = null,
    val writtenKfmirlSnapshot: Map3d? = null,
    val isScalarKfmiop: Boolean = false,
    val kfmiopDefinition: TableDefinition? = null,
    val mapSensorRangeMbar: Double? = null,
) {
    val requiresWriteAnyway: Boolean
        get() = plan.impacts.isNotEmpty() || otherAxisWarningText != null
}

/** Unified UI state for `TorqueTimingScreen`. */
data class TorqueTimingUiState(
    val kfmiopLabel: String = "KFMIOP",
    val kfmirlLabel: String = "KFMIRL",
    val kfzwopLabel: String = "KFZWOP",
    val activePill: TorqueTimingPill = TorqueTimingPill.KFMIOP,
    val visibleLeadingPills: List<TorqueTimingPill> = listOf(
        TorqueTimingPill.KFMIOP,
        TorqueTimingPill.KFMIRL,
        TorqueTimingPill.KFZWOP,
        TorqueTimingPill.KFZW,
    ),
    val showTorqueMonitorPill: Boolean = false,
    val monitorTables: List<MonitorTable> = emptyList(),
    val monitorHasMismatch: Boolean = false,
    val activeMonitorMap: MonitorMap? = null,
    val includeTorqueMonitor: Boolean = false,
    val canIncludeTorqueMonitor: Boolean = false,
    val kfmiUmPreview: MonitorTable? = null,
    val kfmizuofPreview: MonitorTable? = null,
    val monitorEdits: Map<MonitorMap, CellEdits> = emptyMap(),
    val kfmiopState: KfmiopUiState = KfmiopUiState(),
    val kfzwopState: KfzwopUiState = KfzwopUiState(),
    val kfzwState: KfzwUiState = KfzwUiState(),
    val med17: Med17TorqueControls? = null,
    val batchSummary: PendingBatchSummary = PendingBatchSummary(),
    val knockSummary: KnockWriteSummary = KnockWriteSummary(),
    val pendingWrite: TorqueTimingPendingWrite? = null,
    val showKfmiopFirstRefusal: Boolean = false,
    val writeOutcome: BinWriteOutcome? = null,
    val monitorOutcomes: Map<MonitorMap, BinWriteOutcome> = emptyMap(),
    /** False until a BIN's maps have been read with the definition. */
    val mapsRead: Boolean = false,
) {
    fun pillLabel(pill: TorqueTimingPill): String = when (pill) {
        TorqueTimingPill.KFMIOP -> kfmiopLabel
        TorqueTimingPill.KFMIRL -> kfmirlLabel
        TorqueTimingPill.KFZWOP -> kfzwopLabel
        TorqueTimingPill.KFZWOP2 -> "KFZWOP2"
        TorqueTimingPill.KFZW -> "KFZW"
        TorqueTimingPill.KFZW2 -> "KFZW2"
        TorqueTimingPill.KNOCK -> "Knock"
        TorqueTimingPill.TORQUE_MONITOR -> "Torque Monitor"
    }

    val activeMonitorTable: MonitorTable?
        get() = monitorTables.firstOrNull { it.map == activeMonitorMap }
            ?: monitorTables.firstOrNull { it.changedCells > 0 }
            ?: monitorTables.firstOrNull()
}

private data class AssembledBatch(
    val explicitWrites: List<Pair<TableDefinition, Map3d>>,
    val kfmiopWrite: Pair<TableDefinition, Map3d>?,
    val kfmirlWrite: Pair<TableDefinition, Map3d>?,
    val mdnormWrites: List<Pair<TableDefinition, Map3d>>,
    val torqueReference: TorqueReference?,
    val referenceChangedNames: List<String>,
    val kfmiUmTable: MonitorTable?,
    val kfmizuofTable: MonitorTable?,
    val kfmiUmPreview: MonitorTable?,
    val kfmizuofPreview: MonitorTable?,
    val kfzwUmTable: MonitorTable?,
    val kfzwopChangedLabels: List<String>,
    val kfzwChangedLabels: List<String>,
    val switchedKfzwopWrite: Pair<TableDefinition, Map3d>?,
    val switchedKfzwopChanged: Boolean,
    val switchedKfzwWrite: Pair<TableDefinition, Map3d>?,
    val switchedKfzwChanged: Boolean,
    val logicalLabels: List<String>,
    val logicalCount: Int,
    val refusal: String?,
    val otherAxisWarningText: String?,
    val upwardExtrapolationWarning: String?,
    val atMaximumNotice: String?,
    val otherDs1SwitchMapsCount: Int,
    val untouchedNote: String?,
    val previewPlan: SharedAxisWritePlan? = null,
    val med17: Med17TorqueControls? = null,
    /** Explicit maps named individually in the shared-axis list instead of only in its family count. */
    val med17AxisFollowers: Set<Pair<String, Int>> = emptySet(),
    /** KFZWOP maps the plan moves as maps on a moved axis: their shown values take the place of the plan's copies. */
    val followingKfzwopWrites: List<Pair<TableDefinition, Map3d>> = emptyList(),
) {
    val hasChanges: Boolean get() = logicalCount > 0

    fun bandTitle(): String = logicalLabels.joinToString(" · ")

    fun bandWhat(kfmiopLabel: String): String = when {
        logicalCount == 0 -> kfmiopLabel
        logicalCount == 1 -> logicalLabels.single()
        else -> "$logicalCount maps"
    }
}

/**
 * Single car-scoped coordinator for the unified Torque & Timing page (`TorqueTimingScreen`).
 *
 * Collects candidate `(TableDefinition, Map3d)` pairs from [KfmiopViewModel], [KfzwopViewModel],
 * and [KfzwViewModel], attaches the torque, timing and monitor followers, plans shared axes through
 * [SharedAxisWritePlanner.planBatchWithSiblings] + [SharedAxisWritePlan.with], merges all
 * confirmations into one dialog, and commits once via `session.binWriter.writeBatchToDraft`.
 */
class TorqueTimingViewModel(
    val session: CarSession,
    val kfmiop: KfmiopViewModel?,
    val kfzwop: KfzwopViewModel?,
    val kfzw: KfzwViewModel?,
    private val ownsChildren: Boolean = false,
) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    /**
     * The lock KFZWOP and KFZW rebuild under. A click and a BIN read again on a worker both work out the page: without
     * it, the one that took the older maps can publish last, and the page keeps showing them.
     */
    private val pageLock: Any = session.sharedAxes

    private val workflow = session.ecuModule.workflow
    private val caps = workflow.capabilities
    private val physics = session.ecuModule.physics
    private val platform = session.context.family
    private val supportsKnockLog = session.ecuModule.logs.supportsConsumer(ecu.api.EcuLogAdapter.LogConsumer.KFZW_KNOCK)

    private var activePill: TorqueTimingPill = TorqueTimingPill.KFMIOP
    private var activeMonitorMap: MonitorMap? = null
    private var includeTorqueMonitor = false
    private val med17Edits = Med17TorqueEdits()
    private data class MonitorEdit(val base: MonitorTable, val edits: CellEdits)
    private val monitorEdits = mutableMapOf<MonitorMap, MonitorEdit>()
    private var lastAssembled: AssembledBatch? = null
    private var lastPending: TorqueTimingPendingWrite? = null
    /** The target load each timing map was last given, and the map it was: another map, or another reading of it, is given it again. */
    private var passedToKfzwop: Any? = null
    private var passedToKfzw: List<Any?>? = null
    private var propagatedTarget = false
    /** Why the timing maps did not take KFMIOP's target: see [splitTimingAxis]. */
    private var splitAxisNote: String? = null
    /** The files the open question was worked out from. */
    private var pendingTables: Any? = null
    private var pendingAskedRange: Double? = null
    private var writeOutcome: BinWriteOutcome? = null
    private var monitorOutcomes: Map<MonitorMap, BinWriteOutcome> = emptyMap()

    private val _uiState = MutableStateFlow(
        TorqueTimingUiState(
            kfmiopLabel = workflow.nomenclature.kfmiopLabel,
            kfmirlLabel = workflow.nomenclature.kfmirlLabel,
            kfzwopLabel = workflow.nomenclature.kfzwopLabel,
            activePill = activePill,
            kfmiopState = kfmiop?.uiState?.value ?: KfmiopUiState(),
            kfzwopState = kfzwop?.uiState?.value ?: KfzwopUiState(),
            kfzwState = kfzw?.uiState?.value ?: KfzwUiState(),
        )
    )
    val uiState: StateFlow<TorqueTimingUiState> = _uiState.asStateFlow()

    init {
        rebuild()
        kfmiop?.let { vm ->
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                vm.uiState.collect {
                    propagateTargetLoadFromKfmiop()
                    rebuild()
                }
            }
        }
        kfzwop?.let { vm ->
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                vm.uiState.collect {
                    propagateTargetLoadFromKfmiop()
                    rebuild()
                }
            }
        }
        kfzw?.let { vm ->
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                vm.uiState.collect {
                    propagateTargetLoadFromKfmiop()
                    rebuild()
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { rebuild() }
        }
    }

    // ── Pill / View / Monitor selection ───────────────────────────────────

    fun selectPill(pill: TorqueTimingPill) {
        activePill = pill
        rebuild()
    }

    fun selectMonitorMap(map: MonitorMap) {
        activeMonitorMap = map
        rebuild()
    }

    fun setMed17TorqueTick(tick: Med17TorqueTick, selected: Boolean) = synchronized(pageLock) {
        med17Edits.toggle(tick, selected)
        clearOutcomesOnEdit()
        dismissWrite()
        rebuildLocked()
    }

    fun updateMed17MaxLoad(value: String) {
        clearOutcomesOnEdit()
        dismissWrite()
        kfmiop?.updateMed17MaxLoad(value)
    }

    private fun typeMed17IgnitionAxis(axis: AxisDefinition?, values: Array<Double>) = synchronized(pageLock) {
        if (axis == null) return@synchronized
        med17Edits.type(RangeStorageKey(axis), values.toList())
        dismissWrite()
        rebuildLocked()
    }

    /**
     * Takes a map pasted into the KFZW table that is shown. On MED17 its load and rpm rows are typed rows of those two
     * ignition axes, so the family follows them and the pasted cells stay as they are. A refused paste changes nothing.
     */
    fun pasteKfzwMap(pasted: Map3d): String? = synchronized(pageLock) {
        val timing = kfzw ?: return@synchronized "No KFZW map is loaded"
        val state = timing.uiState.value
        val base = if (state.useMultiSwitchMode) state.activeSwitchOriginal else state.shownOriginal
        val controls = _uiState.value.med17
        val definition = selectedIgnition(state)?.first
        // A map of another size is left to the table's own refusal, which names both sizes.
        val rows = base?.takeIf { it.xAxis.size == pasted.xAxis.size && it.yAxis.size == pasted.yAxis.size }
            ?.let { pasted.snappedTo(it) }
        val typed = if (rows == null || controls == null) emptyList() else listOfNotNull(
            controls.ignitionStorage(definition, RangeQuantity.LOAD)?.let { it to rows.xAxis.toList() },
            controls.ignitionStorage(definition, RangeQuantity.RPM)?.let { it to rows.yAxis.toList() },
        )
        typed.firstNotNullOfOrNull { (storage, row) -> storage.refusalOf(row, session.binWriter) }
            ?.let { return@synchronized it }
        val loadTyped = typed.any { it.first.key.matches(definition?.xAxis) }
        val rpmTyped = typed.any { it.first.key.matches(definition?.yAxis) }
        val refusal = if (state.useMultiSwitchMode) timing.pasteSwitchMap(pasted, loadTyped, rpmTyped)
        else timing.pasteSingleMap(pasted, loadTyped, rpmTyped)
        if (refusal == null && typed.isNotEmpty()) {
            typed.forEach { (storage, row) -> med17Edits.type(storage.key, row) }
            clearOutcomesOnEdit()
            dismissWrite()
            rebuildLocked()
        }
        refusal
    }

    private fun selectedIgnition(state: KfzwUiState): Pair<TableDefinition, Map3d>? =
        if (state.useMultiSwitchMode) state.switchMaps.getOrNull(state.activeSwitchIndex)?.second
        else state.kfzwPair

    fun setIncludeTorqueMonitor(include: Boolean) = synchronized(pageLock) {
        includeTorqueMonitor = include
        if (!include) monitorEdits.remove(MonitorMap.KFMIZUOF)
        writeOutcome = null
        dismissWrite()
        rebuildLocked()
    }

    fun editMonitorCells(map: MonitorMap, typed: Map3d?) = synchronized(pageLock) {
        val base = when (map) {
            MonitorMap.KFMI_UM -> lastAssembled?.kfmiUmPreview
            MonitorMap.KFMIZUOF -> lastAssembled?.kfmizuofPreview
            else -> null
        } ?: return@synchronized
        val edits = typed?.let { CellEdits.between(base.proposed, it) }
        if (edits == null) monitorEdits.remove(map) else monitorEdits[map] = MonitorEdit(base, edits)
        writeOutcome = null
        dismissWrite()
        rebuildLocked()
    }

    private fun withMonitorEdits(base: MonitorTable): MonitorTable {
        val edits = monitorEdits[base.map]?.takeIf { it.base == base }?.edits ?: return base
        val output = base.proposed.with(edits)
        val changed = output.zAxis.indices.sumOf { row -> output.zAxis[row].indices.count { output.zAxis[row][it] != base.current.zAxis[row][it] } }
        return base.copy(proposed = output, changedCells = changed)
    }

    // ── Unified Target & Axis edits ───────────────────────────────────────

    fun updateDesiredMaxMapPressure(value: String) {
        clearOutcomesOnEdit()
        val vm = kfmiop ?: return
        vm.updateDesiredMaxMapPressure(value)
        propagateTargetLoadFromKfmiop()
    }

    fun updateDesiredMaxBoostPressure(value: String) {
        clearOutcomesOnEdit()
        val vm = kfmiop ?: return
        vm.updateDesiredMaxBoostPressure(value)
        propagateTargetLoadFromKfmiop()
    }

    fun updateEditedScalarValue(value: String) {
        clearOutcomesOnEdit()
        val vm = kfmiop ?: return
        vm.updateEditedScalarValue(value)
        propagateTargetLoadFromKfmiop()
    }

    fun applySuggestedScalarLoad() {
        clearOutcomesOnEdit()
        val vm = kfmiop ?: return
        vm.applySuggestedScalarLoad()
        propagateTargetLoadFromKfmiop()
    }

    /** Stage the proposal used by Signal Chain's own write band. */
    fun takeSignalChainKfmiop(handoff: KfmiopHandoff) {
        kfmiop?.takeHandoff(handoff)
    }

    /** Clear the proposal staged for Signal Chain. */
    fun takeBackSignalChainKfmiop() {
        kfmiop?.dropHandoff()
    }

    /** Signal Chain's KFMIOP stands only while Signal Chain reads the logs it was calculated from. */
    fun onSignalChainLogs(selection: String) {
        val handoff = kfmiop?.uiState?.value?.handoff ?: return
        if (handoff.logs != selection) takeBackSignalChainKfmiop()
    }

    /** Clears all user target/scalar/axis edits on KFMIOP and returns timing axes propagated from it to the file. */
    fun resetTargetToCurrent() {
        clearOutcomesOnEdit()
        kfmiop?.resetTargetToCurrent()
        revertPropagatedTargetLoad()
    }

    fun setUseMed17PlsolModel(enabled: Boolean) {
        clearOutcomesOnEdit()
        kfmiop?.setUseMed17PlsolModel(enabled)
        propagateTargetLoadFromKfmiop()
    }

    fun applyLogPlsolModel() {
        clearOutcomesOnEdit()
        kfmiop?.applyLogPlsolModel()
        propagateTargetLoadFromKfmiop()
    }

    fun fitBoostFromLog() {
        clearOutcomesOnEdit()
        val vm = kfmiop ?: return
        vm.fitBoostFromLog()
        propagateTargetLoadFromKfmiop()
    }

    // ── The per-map controls of the page ──────────────────────────────────

    fun applyKfmirlRpmAxisToKfmiop(axis: Array<Double>) {
        clearOutcomesOnEdit()
        kfmiop?.applySyncYAxis(axis)
    }

    fun updateKfmirlTargetMaxLoad(value: String) {
        clearOutcomesOnEdit()
        kfmiop?.updateKfmirlTargetMaxLoad(value)
    }

    fun setKfmirlScaleLoadZValues(scale: Boolean) {
        clearOutcomesOnEdit()
        kfmiop?.setKfmirlScaleLoadZValues(scale)
    }

    fun applyKfmiopLoadAxisToKfzwop(axis: Array<Double>) {
        clearOutcomesOnEdit()
        kfzwop?.applySyncXAxis(axis)
    }

    fun applyKfmiopRpmAxisToKfzwop(axis: Array<Double>) {
        clearOutcomesOnEdit()
        kfzwop?.applySyncYAxis(axis)
    }

    fun applyKfmiopLoadAxisToKfzw(axis: Array<Double>) {
        clearOutcomesOnEdit()
        val vm = kfzw ?: return
        if (vm.uiState.value.useMultiSwitchMode) vm.applySyncXAxisToSwitch(axis) else vm.applySyncXAxisToSingle(axis)
    }

    fun applyKfmiopRpmAxisToKfzw(axis: Array<Double>) {
        clearOutcomesOnEdit()
        val vm = kfzw ?: return
        if (vm.uiState.value.useMultiSwitchMode) vm.applySyncYAxisToSwitch(axis) else vm.applySyncYAxisToSingle(axis)
    }

    fun setKfzwMultiSwitch(enabled: Boolean) {
        clearOutcomesOnEdit()
        kfzw?.setForceMultiSwitch(enabled)
    }

    fun updateKfzwTargetMaxLoad(value: String) {
        clearOutcomesOnEdit()
        kfzw?.updateSingleTargetMaxLoad(value)
    }

    fun updateKfzwSwitchTargetMaxLoad(value: String) {
        clearOutcomesOnEdit()
        kfzw?.updateSwitchTargetMaxLoad(value)
    }

    fun setActiveKfzwSwitch(index: Int) {
        kfzw?.setActiveSwitchIndex(index)
    }

    fun addKfzwSwitchMap(definition: TableDefinition) {
        clearOutcomesOnEdit()
        kfzw?.addSwitchMap(definition)
    }

    fun removeKfzwSwitchMap(index: Int) {
        clearOutcomesOnEdit()
        kfzw?.removeSwitchMap(index)
    }

    fun discoverAllKfzwSwitchMaps() {
        clearOutcomesOnEdit()
        kfzw?.discoverAllDs1SwitchMaps()
    }

    private fun revertPropagatedTargetLoad() {
        synchronized(pageLock) {
            forgetPropagatedTarget()
            kfzwop?.applyTargetLoad(null)
            kfzw?.applyTargetLoad(null)
        }
    }

    private fun propagateTargetLoadFromKfmiop() {
        synchronized(pageLock) { propagateTargetLoadLocked() }
    }

    private fun propagateTargetLoadLocked() {
        if (physics.supportsMdnormScaling) return
        val st = kfmiop?.uiState?.value ?: return
        val passes = st.actedOnKfmiop && st.kfmiopPair?.first?.kpAddressNote != true && st.platformWriteBlockedReason == null
        // The timing maps follow the breakpoints as the file will hold them, so that one write leaves what writing
        // KFMIOP first and then taking its axes would.
        val calculated = if (passes && !st.isScalar) st.writableKfmiop ?: st.kfmiopResult?.outputKfmiop else null
        val out = calculated?.let { map ->
            st.kfmiopPair?.first?.let { kfmiop.asStored(KfmiopAxisConvention.denormalize(map, st.storedRpmOnX), it, st.storedRpmOnX) } ?: map
        }
        passKfmiopAxes(st, out)
        splitAxisNote = null
        if (!passes) {
            if (propagatedTarget) revertPropagatedTargetLoad()
            return
        }
        val targetMaxLoad = if (st.isScalar) {
            st.editedScalarValue.parseDecimalOrNull()?.takeIf { abs(it - st.currentScalarValue) > 1e-6 }
        } else {
            val fileMax = st.normalizedKfmiop?.xAxis?.lastOrNull()
            out?.xAxis?.lastOrNull()?.takeIf { fileMax == null || abs(it - fileMax) > 1e-6 }
        }
        if (targetMaxLoad != null) splitAxisNote = splitTimingAxis()
        if (targetMaxLoad == null || splitAxisNote != null) {
            if (propagatedTarget) revertPropagatedTargetLoad()
            return
        }
        propagatedTarget = true
        kfzwop?.let { vm ->
            val given = vm.uiState.value.let { listOf(targetMaxLoad, it.kfzwopPair?.first, it.originalKfzwop) }
            if (given != passedToKfzwop) {
                passedToKfzwop = given
                vm.applyTargetLoad(targetMaxLoad)
            }
        }
        kfzw?.let { vm ->
            val given = vm.uiState.value.let { listOf(targetMaxLoad, it.kfzwPair?.first, it.originalKfzw, it.switchMaps, it.useMultiSwitchMode) }
            if (given != passedToKfzw) {
                // Only the list of switch maps or the mode changed: the target is known, and what was typed since stays.
                val known = given.take(3) == passedToKfzw?.take(3)
                passedToKfzw = given
                vm.applyTargetLoad(targetMaxLoad, keepTyped = known)
            }
        }
    }

    /**
     * Two timing maps on one load axis that the definition reads with different point counts cannot follow a target: each
     * would calculate its own breakpoints for the same bytes. Both keep the axis, and the sentence says so.
     */
    private fun splitTimingAxis(): String? {
        val timing = kfzw?.uiState?.value
        val switches = timing?.switchMaps.orEmpty().mapNotNull { it.second?.first }
        val maps = listOfNotNull(kfzwop?.uiState?.value?.kfzwopPair?.first) +
            if (timing?.useMultiSwitchMode == true) switches else listOfNotNull(timing?.kfzwPair?.first)
        for (map in maps) {
            val axis = map.xAxis?.takeIf { it.address != 0 } ?: continue
            val other = maps.firstOrNull { it.xAxis?.address == axis.address && it.xAxis?.indexCount != axis.indexCount } ?: continue
            return "The timing maps keep their load axis: ${map.tableName} reads it with ${axis.indexCount} points " +
                "and ${other.tableName} with ${other.xAxis?.indexCount}."
        }
        return null
    }

    private fun forgetPropagatedTarget() {
        propagatedTarget = false
        passedToKfzwop = null
        passedToKfzw = null
    }

    /** Hands the breakpoints KFMIOP moves to the timing maps that read the same storage; none where it moves none. */
    private fun passKfmiopAxes(st: KfmiopUiState, out: Map3d?) {
        val definition = st.kfmiopPair?.first
        val file = st.normalizedKfmiop
        fun moved(axis: AxisDefinition?, new: Array<Double>?, old: Array<Double>?): Pair<Int, Array<Double>>? {
            if (axis == null || new == null || old == null) return null
            val same = new.size == old.size && new.indices.all { abs(new[it] - old[it]) <= 1e-9 }
            return if (same) null else axis.address to new
        }
        val load = moved(definition?.let { if (st.storedRpmOnX) it.yAxis else it.xAxis }, out?.xAxis, file?.xAxis)
        val rpm = moved(definition?.let { if (st.storedRpmOnX) it.xAxis else it.yAxis }, out?.yAxis, file?.yAxis)
        kfzwop?.followKfmiopAxes(load, rpm)
        kfzw?.followKfmiopAxes(load, rpm)
    }

    /** Edits the active map's load axis (and mirrors directly to sibling maps sharing the exact address). */
    fun updateActiveLoadAxis(axis: Array<Array<Double>>) {
        clearOutcomesOnEdit()
        val row = axis.firstOrNull() ?: return
        if (physics.supportsMdnormScaling && activePill == TorqueTimingPill.KFZW) {
            typeMed17IgnitionAxis(kfzw?.uiState?.value?.let(::selectedIgnition)?.first?.xAxis, row)
            return
        }
        when (activePill) {
            TorqueTimingPill.KFMIOP -> kfmiop?.updateEditedXAxis(row)
            // KFMIRL's torque axis comes from KFMIOP: there is nothing to type.
            TorqueTimingPill.KFMIRL -> Unit
            TorqueTimingPill.KFZWOP, TorqueTimingPill.KFZWOP2 -> {
                kfzwop?.updateXAxis(axis)
                val opXAddr = kfzwop?.uiState?.value?.kfzwopPair?.first?.xAxis?.address
                val zwXDef = kfzw?.uiState?.value?.kfzwPair?.first?.xAxis
                if (opXAddr != null && opXAddr != 0 && zwXDef?.address == opXAddr && kfzw?.uiState?.value?.originalKfzw?.xAxis?.size == row.size) {
                    kfzw?.updateSingleXAxis(axis, sharedOnly = true)
                }
            }
            TorqueTimingPill.KFZW, TorqueTimingPill.KFZW2 -> {
                val zwSt = kfzw?.uiState?.value ?: return
                if (zwSt.useMultiSwitchMode) {
                    kfzw?.updateSwitchXAxis(axis)
                } else {
                    kfzw?.updateSingleXAxis(axis)
                }
                val zwXAddr = zwSt.kfzwPair?.first?.xAxis?.address
                val opXDef = kfzwop?.uiState?.value?.kfzwopPair?.first?.xAxis
                if (zwXAddr != null && zwXAddr != 0 && opXDef?.address == zwXAddr && kfzwop?.uiState?.value?.originalKfzwop?.xAxis?.size == row.size) {
                    kfzwop?.updateXAxis(axis, sharedOnly = true)
                }
            }
            else -> Unit
        }
    }

    /** Edits the active map's RPM axis (and mirrors directly to sibling maps sharing the exact address). */
    fun updateActiveRpmAxis(axis: Array<Array<Double>>) {
        clearOutcomesOnEdit()
        val row = axis.firstOrNull() ?: return
        if (physics.supportsMdnormScaling && activePill == TorqueTimingPill.KFZW) {
            typeMed17IgnitionAxis(kfzw?.uiState?.value?.let(::selectedIgnition)?.first?.yAxis, row)
            return
        }
        when (activePill) {
            TorqueTimingPill.KFMIOP, TorqueTimingPill.TORQUE_MONITOR -> kfmiop?.updateEditedYAxis(axis)
            TorqueTimingPill.KFMIRL -> kfmiop?.updateKfmirlRpmAxis(axis)
            TorqueTimingPill.KFZWOP, TorqueTimingPill.KFZWOP2 -> {
                kfzwop?.updateYAxis(axis)
                val opYAddr = kfzwop?.uiState?.value?.kfzwopPair?.first?.yAxis?.address
                val zwYDef = kfzw?.uiState?.value?.kfzwPair?.first?.yAxis
                if (opYAddr != null && opYAddr != 0 && zwYDef?.address == opYAddr && kfzw?.uiState?.value?.originalKfzw?.yAxis?.size == row.size) {
                    kfzw?.updateSingleYAxis(axis)
                }
            }
            TorqueTimingPill.KFZW, TorqueTimingPill.KFZW2 -> {
                val zwSt = kfzw?.uiState?.value ?: return
                if (zwSt.useMultiSwitchMode) {
                    kfzw?.updateSwitchYAxis(axis)
                } else {
                    kfzw?.updateSingleYAxis(axis)
                }
                val zwYAddr = zwSt.kfzwPair?.first?.yAxis?.address
                val opYDef = kfzwop?.uiState?.value?.kfzwopPair?.first?.yAxis
                if (zwYAddr != null && zwYAddr != 0 && opYDef?.address == zwYAddr && kfzwop?.uiState?.value?.originalKfzwop?.yAxis?.size == row.size) {
                    kfzwop?.updateYAxis(axis)
                }
            }
            else -> Unit
        }
    }

    fun selectKfmiopMap(def: TableDefinition) {
        clearOutcomesOnEdit()
        kfmiop?.selectKfmiopMap(def)
    }

    fun selectKfmirlMap(def: TableDefinition) {
        clearOutcomesOnEdit()
        kfmiop?.selectKfmirlMap(def)
    }

    fun selectKfzwopMap(def: TableDefinition) {
        clearOutcomesOnEdit()
        kfzwop?.selectKfzwopMap(def)
    }

    fun selectKfzwMap(def: TableDefinition) {
        clearOutcomesOnEdit()
        kfzw?.selectKfzwMap(def)
    }

    fun clearOutcomesOnEdit() {
        if (writeOutcome != null) {
            writeOutcome = null
            _uiState.update { it.copy(writeOutcome = null) }
        }
    }

    fun clearSuccessWriteOutcome() {
        if (writeOutcome is BinWriteOutcome.Success) {
            writeOutcome = null
            kfmiop?.clearSuccessWriteOutcome()
            kfzwop?.clearSuccessWriteOutcome()
            kfzw?.clearSuccessWriteOutcome()
            _uiState.update { it.copy(writeOutcome = null) }
        }
    }

    fun clearSuccessMonitorOutcome(map: MonitorMap) {
        if (monitorOutcomes[map] is BinWriteOutcome.Success) {
            monitorOutcomes = monitorOutcomes - map
            kfmiop?.clearSuccessMonitorOutcome(map)
            kfzwop?.clearSuccessMonitorOutcome(map)
            _uiState.update { it.copy(monitorOutcomes = monitorOutcomes) }
        }
    }

    private fun sameMap(a: Map3d, b: Map3d): Boolean {
        fun same(p: Array<Double>, q: Array<Double>) = p.size == q.size && p.indices.all { abs(p[it] - q[it]) <= 1e-9 }
        return same(a.xAxis, b.xAxis) && same(a.yAxis, b.yAxis) && a.zAxis.size == b.zAxis.size && a.zAxis.indices.all { same(a.zAxis[it], b.zAxis[it]) }
    }

    // ── Unified write confirmation & single atomic batch commit ───────────

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        // The last write's notice goes: its clearing time must not run out on this write's notice.
        clearOutcomesOnEdit()
        if (activePill == TorqueTimingPill.KNOCK) {
            requestKnockWrite(writeTarget)
            return
        }
        val assembled = assembleBatch(includeKfmiop = true, includeKfzwop = true, includeKfzw = true)
        if (!assembled.hasChanges || assembled.refusal != null) return
        val pending = buildPendingWrite(assembled, writeTarget, isKnock = false)
        lastPending = pending
        pendingTables = session.calibration.state.value.tables
        pendingAskedRange = askedSensorRange()
        _uiState.update { it.copy(pendingWrite = pending) }
    }

    /** A knock write holds the timing maps alone: axes that a change on KFMIOP moved would go into the file without it. */
    private fun knockRefusal(candidates: List<Pair<TableDefinition, Map3d>>): String? {
        val tables = session.calibration.state.value.tables
        val moved = candidates.any { (def, map) ->
            findTableInBin(tables, def)?.let { kfzw?.standsOnKfmiopsAxes(map, it) } == true
        }
        if (!moved) return null
        return "${workflow.nomenclature.kfmiopLabel} has changes that move the axes of the timing maps. Write or reset them first."
    }

    /** The tables that take another map switch's knock because the logs did not run on theirs, and whose it is. */
    private fun borrowedKnockNote(candidates: List<Pair<TableDefinition, Map3d>>): String? {
        val borrowed = kfzw?.uiState?.value?.borrowedKnock.orEmpty()
        return candidates.filter { (def, _) -> def.zAxis.address in borrowed }
            .groupBy { (def, _) -> borrowed.getValue(def.zAxis.address) }
            .map { (from, tables) ->
                val switches = (if (from.size == 1) "map switch " else "map switches ") + from.joinToString(", ")
                "${formatKnockTargetLabels(tables).joinToString(", ")}: knock from $switches."
            }
            .joinToString("\n").ifEmpty { null }
    }

    fun requestKnockWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val zwVm = kfzw ?: return
        val cal = session.calibration.state.value
        val candidates = zwVm.knockWriteCandidates().filter { (def, map) ->
            val current = zwVm.knockFileMap(def)
            current != null && differsFromBin(def, map, current)
        }
        if (candidates.isEmpty() || knockRefusal(candidates) != null) return

        val plan = SharedAxisWritePlanner.planBatchWithSiblings(
            tableDefinitions = cal.definitionsInBin,
            tables = cal.tables,
            binFile = cal.binFile,
            writes = candidates + zwVm.knockWriteAnchors(candidates),
            families = cal.axisFamilies,
            along = RangeAxes.quantities(workflow.range, cal.definitionsInBin, cal.tables),
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) },
        )
        val labels = formatKnockTargetLabels(candidates)
        val title = writeTarget.writeQuestion(if (candidates.size == 1) labels.single() else "${candidates.size} maps")
        val stock = zwVm.uiState.value.stockKnock
        val note = if (stock != null) {
            stock.sharesLine
        } else if (zwVm.uiState.value.switched != null && !zwVm.uiState.value.knockHasCamFactor) {
            "No fnwue in the logs: their knock counts for KFZW and KFZW2."
        } else borrowedKnockNote(candidates)
        val pending = TorqueTimingPendingWrite(
            target = writeTarget,
            title = title,
            baseText = "Are you sure you want to apply knock retard to ${labels.joinToString(", ")}?",
            plan = plan,
            untouchedNote = note,
            isKnock = true,
        )
        lastPending = pending
        pendingTables = session.calibration.state.value.tables
        pendingAskedRange = askedSensorRange()
        _uiState.update { it.copy(pendingWrite = pending) }
    }

    fun dismissWrite() {
        lastPending = null
        _uiState.update { it.copy(pendingWrite = null) }
    }

    /**
     * Whether KFMIRL goes into the write of KFMIOP, which is [handoff]'s where one is given and this page's otherwise. An
     * inverse that comes out as the file has it is left out, as the write leaves it out.
     */
    fun kfmirlGoesAlong(handoff: KfmiopHandoff?): Boolean {
        val page = kfmiop ?: return false
        val inverse = handoff?.let(page::kfmirlBeside) ?: page.uiState.value.kfmirl
        if (!caps.hasKfmirl || !inverse.isWritten) return false
        val definition = inverse.pair?.first ?: return false
        val output = inverse.output ?: return false
        val current = findTableInBin(session.calibration.state.value.tables, definition) ?: return false
        return differsFromBin(definition, KfmiopAxisConvention.denormalize(output, inverse.storedRpmOnX), current)
    }

    /**
     * The timing maps this page's write changes, by the write's own labels: [kfmiopStepWrite] writes them too. A KFMIOP
     * Signal Chain hands over keeps the file's load axis, so it adds none to these.
     */
    fun timingMapsWritten(): List<String> = lastAssembled?.let { it.kfzwopChangedLabels + it.kfzwChangedLabels }.orEmpty()

    /**
     * The KFMIOP part of this page's write, with what has to go with it, for Signal Chain. That includes every timing
     * map the page's own write would change, one typed here too.
     */
    fun kfmiopStepWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()): StepWrite {
        val assembled = assembleBatch(includeKfmiop = true, includeKfzwop = true, includeKfzw = true, signalChain = true)
        assembled.refusal?.let { return StepWrite.Refused(it) }
        if (!assembled.hasChanges) return StepWrite.Nothing()
        val pending = buildPendingWrite(assembled, writeTarget, isKnock = false)
        val batch = try {
            pending.plan.buildBatch()
        } catch (e: Exception) {
            return StepWrite.Refused(e.message ?: e.javaClass.simpleName)
        }
        if (batch.isEmpty()) return StepWrite.Nothing()
        val warnings = listOfNotNull(
            pending.baseText.substringAfter("to the binary?").trim().takeIf { it.isNotEmpty() },
            pending.atMaximumNotice,
            pending.otherAxisWarningText,
            pending.upwardExtrapolationWarning,
            pending.untouchedNote,
            sharedAxisWarning(pending.plan.listEntries),
        )
        return StepWrite.Ready(assembled.logicalLabels, batch, warnings) { outcome -> recordWrite(pending, outcome, batch) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        dropStaleQuestion()
        val pending = _uiState.value.pendingWrite ?: lastPending ?: return null
        lastPending = null
        _uiState.update { it.copy(pendingWrite = null) }

        var written = emptyList<Pair<TableDefinition, Map3d>>()
        val outcome = try {
            val batch = pending.plan.buildBatch()
            if (batch.isEmpty()) return null
            written = batch
            session.binWriter.writeBatchToDraft(batch, asked = pending.target)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        recordWrite(pending, outcome, written)
        return outcome
    }

    private fun recordWrite(pending: TorqueTimingPendingWrite, outcome: BinWriteOutcome, written: List<Pair<TableDefinition, Map3d>>) {
        writeOutcome = outcome
        if (outcome is BinWriteOutcome.Success) {
            forgetPropagatedTarget()
            if (pending.isKnock) {
                kfzw?.recordKnockWrite(pending.plan.buildBatch())
            } else {
                val writtenIop = pending.kfmiopDefinition?.let { def -> written.firstOrNull { it.first.zAxis.address == def.zAxis.address } }
                val keptRange = pending.mapSensorRangeMbar
                if (writtenIop != null && keptRange != null) {
                    val (definition, _) = writtenIop
                    val normalized = physics.normalizeKfmiop(asStored(writtenIop), definition)
                    val key = Me7TorqueSensorBaseline.fingerprint(definition, normalized)
                    try {
                        session.settings.updateHardware { hardware ->
                            hardware.copy(fileMapSensorRangeByKfmiop = hardware.fileMapSensorRangeByKfmiop + (key to keptRange))
                        }
                    } catch (error: Exception) {
                        writeOutcome = BinWriteOutcome.Error("Draft written. Could not save its MAP sensor range: ${error.message ?: error.javaClass.simpleName}")
                    }
                }
                synchronized(pageLock) {
                    med17Edits.reset()
                    if (written.any { it.first == lastAssembled?.kfmiUmPreview?.definition }) monitorEdits.remove(MonitorMap.KFMI_UM)
                    if (written.any { it.first == lastAssembled?.kfmizuofPreview?.definition }) monitorEdits.remove(MonitorMap.KFMIZUOF)
                }
                kfmiop?.recordWriteOutcome(
                    outcome = outcome,
                    writtenMapSnapshot = pending.writtenKfmiopSnapshot,
                    writtenKfmirl = pending.writtenKfmirlSnapshot,
                    isScalar = pending.isScalarKfmiop,
                )
                kfzwop?.recordWriteOutcome(outcome)
                kfzw?.recordWriteOutcome(outcome)
            }
        }
        rebuild()
    }

    /** Standalone single-map write for the Torque Monitor pill (inspect/fix skew BINs). */
    fun writeMonitor(table: MonitorTable, asked: WriteTarget): BinWriteOutcome? {
        val currentTables = _uiState.value.monitorTables
        if (table.changedCells == 0 || table !in currentTables) return null
        val outcome = try {
            session.binWriter.writeBatchToDraft(listOf(table.definition to table.proposed), asked = asked)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        monitorOutcomes = monitorOutcomes + (table.map to outcome)
        kfmiop?.recordMonitorOutcome(table.map, outcome)
        kfzwop?.recordMonitorOutcome(table.map, outcome)
        _uiState.update { it.copy(monitorOutcomes = monitorOutcomes) }
        return outcome
    }

    // ── Core batch assembly & quantized change detection ──────────────────

    private fun differsFromBin(def: TableDefinition, proposed: Map3d, current: Map3d): Boolean {
        val stored = session.binWriter::storedValue
        fun axisDiffers(axisDef: AxisDefinition?, a: Array<Double>, b: Array<Double>): Boolean {
            // An omitted axis is a cell-only write through BinWriteGateway.
            if (a.isEmpty()) return false
            if (a.size != b.size) return true
            if (axisDef == null) return false
            for (i in a.indices) {
                if (!a[i].isFinite() || !b[i].isFinite()) return true
                if (abs(stored(axisDef, a[i]) - stored(axisDef, b[i])) > 1e-6) return true
            }
            return false
        }
        if (axisDiffers(def.xAxis, proposed.xAxis, current.xAxis)) return true
        if (axisDiffers(def.yAxis, proposed.yAxis, current.yAxis)) return true
        if (proposed.zAxis.size != current.zAxis.size) return true
        for (r in proposed.zAxis.indices) {
            val pa = proposed.zAxis[r]
            val ca = current.zAxis[r]
            if (pa.size != ca.size) return true
            for (c in pa.indices) {
                if (!pa[c].isFinite() || !ca[c].isFinite()) return true
                if (abs(stored(def.zAxis, pa[c]) - stored(def.zAxis, ca[c])) > 1e-6) return true
            }
        }
        return false
    }

    /** [write]'s map as the file will hold it once written: what the monitor's copies are compared with. */
    private fun asStored(write: Pair<TableDefinition, Map3d>): Map3d =
        KfmiopUiMapper.asStored(write.second, write.first, session.binWriter::storedValue)

    internal fun activeKfzwSwitchEdits(state: KfzwUiState, definition: TableDefinition?): CellEdits? {
        if (!state.activeSwitchIsEdited || definition == null) return null
        val calculated = state.activeSwitchCalculated ?: return null
        val output = state.activeSwitchOutput ?: return null
        val baseline = calculated.withStoredZ(definition.zAxis, session.binWriter::storedValue)
        return CellEdits.between(baseline, output)
    }

    private fun findTableInBin(tables: List<Pair<TableDefinition, Map3d>>, def: TableDefinition): Map3d? =
        tables.firstOrNull { (d, _) -> d == def }?.second
            ?: tables.firstOrNull { (d, _) -> d.zAxis.address == def.zAxis.address && d.tableName == def.tableName }?.second
            ?: tables.firstOrNull { (d, _) -> d.zAxis.address == def.zAxis.address }?.second

    private fun findSharedAxisConflict(entries: List<Pair<TableDefinition, Map3d>>): String? {
        val stored = session.binWriter::storedValue
        val byAxisAddress = LinkedHashMap<Int, Pair<Pair<TableDefinition, AxisDefinition>, Array<Double>>>()
        fun check(def: TableDefinition, axisDef: AxisDefinition?, values: Array<Double>, axisLabel: String): String? {
            if (axisDef == null || axisDef.address == 0 || values.isEmpty()) return null
            val existing = byAxisAddress[axisDef.address]
            if (existing == null) {
                byAxisAddress[axisDef.address] = (def to axisDef) to values
                return null
            }
            val (prevPair, prevValues) = existing
            val (prevDef, prevAxisDef) = prevPair
            if (prevValues.size != values.size) {
                return "Shared $axisLabel axis conflict between ${prevDef.tableName} and ${def.tableName} " +
                    "(different lengths: ${prevValues.size} vs ${values.size}). One axis address can hold only one value."
            }
            val differs = values.indices.any { i ->
                !prevValues[i].isFinite() || !values[i].isFinite() ||
                    abs(stored(prevAxisDef, prevValues[i]) - stored(axisDef, values[i])) > 1e-6
            }
            if (differs) {
                return "Shared $axisLabel axis conflict between ${prevDef.tableName} and ${def.tableName}: " +
                    "one axis address can hold only one value."
            }
            return null
        }
        for ((def, map) in entries) {
            check(def, def.xAxis, map.xAxis, "load") ?.let { return it }
            check(def, def.yAxis, map.yAxis, "RPM") ?.let { return it }
        }
        return null
    }

    private fun assembleBatch(
        includeKfmiop: Boolean,
        includeKfzwop: Boolean,
        includeKfzw: Boolean,
        signalChain: Boolean = false,
    ): AssembledBatch {
        val cal = session.calibration.state.value
        val pageIop = kfmiop?.uiState?.value ?: KfmiopUiState()
        val iopState = if (signalChain) kfmiop?.forSignalChain(pageIop) ?: pageIop else pageIop
        val med17 = physics.supportsMdnormScaling
        val fileMax = iopState.normalizedKfmiop?.let(Med17TorquePlanner::fileMaximum)
        val targetMax = iopState.med17TargetMaxLoad
        val maxChanged = fileMax != null && targetMax != null && targetMax != fileMax && iopState.actedOnKfmiop
        var controls = if (med17 && !signalChain) med17Edits.controls(
            cal, workflow.range, fileMax, targetMax, iopState.mdnormChanged, iopState.currentMdnormNm, session.binWriter,
            selectedIgnition = kfzw?.uiState?.value?.let { timing ->
                if (timing.useMultiSwitchMode) timing.switchMaps.mapNotNull { it.second } else listOfNotNull(timing.kfzwPair)
            }.orEmpty(),
        ) else null
        // A timing map stands on another load axis than the file's only where the tuner typed it, or KFMIOP brings it
        // into this write.
        if (!iopState.actedOnKfmiop || splitAxisNote != null) {
            kfzwop?.dropLeftoverLoadAxis()
            kfzw?.dropLeftoverLoadAxis()
        }
        if (med17 && !signalChain) kfzw?.useMed17Axes(controls?.axes)
        val opState = kfzwop?.uiState?.value ?: KfzwopUiState()
        val zwState = kfzw?.uiState?.value ?: KfzwUiState()

        val explicitWrites = mutableListOf<Pair<TableDefinition, Map3d>>()
        val seenAddresses = HashSet<Int>()
        fun addExplicit(pair: Pair<TableDefinition, Map3d>) {
            if (seenAddresses.add(pair.first.zAxis.address)) {
                explicitWrites += pair
            }
        }

        // 1. KFMIOP / KFLMIOP / KFMDOPT
        var kfmiopWrite: Pair<TableDefinition, Map3d>? = null
        var kfmirlWrite: Pair<TableDefinition, Map3d>? = null
        val mdnormWrites = mutableListOf<Pair<TableDefinition, Map3d>>()
        var torqueReference: TorqueReference? = null
        val referenceChangedNames = mutableListOf<String>()
        var refusal: String? = null
        var atMaximumNotice: String? = null

        if (includeKfmiop && iopState.kfmiopPair != null) {
            val iopCurrent = iopState.kfmiopPair.second
            val iopCandidate = iopState.kfmiopWrite
            val iopActedOn = iopState.actedOnKfmiop
            val iopChanged = iopActedOn && iopCandidate != null &&
                differsFromBin(iopCandidate.first, iopCandidate.second, iopCurrent)
            val kfmirlCandidate = iopState.kfmirl.takeIf { caps.hasKfmirl && it.isWritten }?.let {
                it.pair!!.first to KfmiopAxisConvention.denormalize(it.output!!, it.storedRpmOnX)
            }
            val kfmirlCurrent = iopState.kfmirl.pair?.first?.let { findTableInBin(cal.tables, it) }
            // KFMIRL follows a KFMIOP the tuner acted on, or goes by itself once they changed it. The
            // inverse of an untouched KFMIOP is never exactly the file's KFMIRL, so opening the page must not write it.
            val kfmirlTouched = iopState.kfmirl.run { isEdited || targetTyped || ownRpmAxis != null || scaleLoadZValues }
            val inverseRequested = iopChanged || kfmirlTouched || if (med17) maxChanged else iopState.userEditedTarget
            val kfmirlChanged = inverseRequested && kfmirlCandidate != null &&
                kfmirlCurrent != null && differsFromBin(kfmirlCandidate.first, kfmirlCandidate.second, kfmirlCurrent)

            if (iopActedOn && iopState.writeRefusal != null) {
                refusal = iopState.writeRefusal
            } else if (kfmirlTouched) {
                refusal = iopState.kfmirl.refusal
            }

            if (iopChanged) {
                kfmiopWrite = iopCandidate
                addExplicit(iopCandidate)
                atMaximumNotice = iopState.atMaximumNotice

                // ME7 TorqueReference followers (KFMDS, MDNORM <= 1270, KFMRES, KFMRESK, KFDMDARO, KFDMDADP).
                if (caps.scalesTorqueReference && iopState.kfmiopResult != null) {
                    torqueReference = TorqueReference.of(iopState.kfmiopResult, cal.tables, session.binWriter::storedValue)
                    torqueReference?.let { ref ->
                        val preview = ref.addTo(listOf(iopCandidate))
                        for ((rDef, rMap) in preview) {
                            if (rDef.zAxis.address == iopCandidate.first.zAxis.address) continue
                            val cur = findTableInBin(cal.tables, rDef) ?: continue
                            if (differsFromBin(rDef, rMap, cur)) {
                                val short = rDef.tableName.trim().substringBefore(" (").substringBefore(" ")
                                if (short !in referenceChangedNames) referenceChangedNames += short
                            }
                        }
                    }
                }

            }

            if (kfmirlChanged) {
                kfmirlWrite = kfmirlCandidate
                addExplicit(kfmirlCandidate)
            }
        }

        /**
         * Whether the shared-axis plan leaves exactly [write] in the file without it being named: [current] filled onto the
         * axes the maps named so far put on its storage. Such a map is listed with their other sharers.
         */
        fun planWrites(write: Pair<TableDefinition, Map3d>, current: Map3d): Boolean {
            // KFMIOP's breakpoints as the file will hold them: the ones the page shows the other map on.
            fun written(axis: AxisDefinition?): Array<Double>? = axis?.address?.takeIf { it != 0 }?.let { address ->
                explicitWrites.firstNotNullOfOrNull { entry ->
                    val (def, map) = entry
                    fun Array<Double>.held(of: AxisDefinition) =
                        if (entry !== kfmiopWrite) this else Array(size) { session.binWriter.storedValue(of, this[it]) }
                    when (address) {
                        def.xAxis?.address -> map.xAxis.held(def.xAxis!!)
                        def.yAxis?.address -> map.yAxis.held(def.yAxis!!)
                        else -> null
                    }
                }
            }
            val (def, out) = write
            val x = written(def.xAxis)
            val y = written(def.yAxis)
            if (x == null && y == null) return false
            val planned = runCatching { SharedAxisBatch.fill(current, x, y) }.getOrNull() ?: return false
            return sameMap(planned.withStoredZ(def.zAxis, session.binWriter::storedValue), out)
        }

        // 2. KFZWOP / KFZWOP2 / MED17 4 modes
        val kfzwopChangedLabels = mutableListOf<String>()
        val followingKfzwopWrites = mutableListOf<Pair<TableDefinition, Map3d>>()
        var switchedKfzwopWrite: Pair<TableDefinition, Map3d>? = null
        var switchedKfzwopChanged = false
        val postWriteOptimalMaps = mutableListOf<Map3d>()
        var kfzwUmTable: MonitorTable? = null

        if (!med17 && includeKfzwop && opState.kfzwopPair != null && opState.outputKfzwop != null) {
            if (opState.hasDualInjectionVariants && opState.med17ModeOutputs.isNotEmpty()) {
                val changedModes = opState.med17ModeOutputs.values.filter { (mDef, mOut) ->
                    val orig = findTableInBin(cal.tables, mDef)
                    orig != null && differsFromBin(mDef, mOut, orig)
                }
                // The mode on the page first: the others that only stand on an axis it moves are listed as its sharers.
                val named = changedModes.sortedByDescending { it.first.zAxis.address == opState.kfzwopPair.first.zAxis.address }
                    .count { mode ->
                        val original = findTableInBin(cal.tables, mode.first)
                        val follows = original != null && planWrites(mode, original)
                        if (follows) followingKfzwopWrites += mode else addExplicit(mode)
                        !follows
                    }
                if (changedModes.isNotEmpty()) {
                    kfzwopChangedLabels += if (named > 1) {
                        "${workflow.nomenclature.kfzwopLabel} × $named"
                    } else {
                        workflow.nomenclature.kfzwopLabel
                    }
                }
            } else {
                val primaryDef = opState.kfzwopPair.first
                val primaryCur = opState.kfzwopPair.second
                val primaryOut = opState.outputKfzwop
                val primaryChanged = differsFromBin(primaryDef, primaryOut, primaryCur)
                if (primaryChanged) {
                    val written = primaryDef to primaryOut
                    if (planWrites(written, primaryCur)) followingKfzwopWrites += written else addExplicit(written)
                    kfzwopChangedLabels += workflow.nomenclature.kfzwopLabel
                    postWriteOptimalMaps += asStored(written)
                } else {
                    postWriteOptimalMaps += primaryCur
                }

                val switched = opState.switched
                if (switched != null && switched.output != null) {
                    switchedKfzwopWrite = switched.definition to switched.output!!
                    switchedKfzwopChanged = switched.changed || differsFromBin(switched.definition, switched.output!!, switched.original)
                    if (switchedKfzwopChanged) {
                        if (!planWrites(switchedKfzwopWrite, switched.original)) addExplicit(switchedKfzwopWrite)
                        kfzwopChangedLabels += "KFZWOP2"
                        postWriteOptimalMaps += asStored(switchedKfzwopWrite)
                    } else {
                        postWriteOptimalMaps += switched.original
                    }
                }
            }
        }

        // 3. KFZW / KFZW2 / multi-switch KFZW
        val kfzwChangedLabels = mutableListOf<String>()
        var switchedKfzwWrite: Pair<TableDefinition, Map3d>? = null
        var switchedKfzwChanged = false
        var otherAxisWarningText: String? = null
        var upwardExtrapolationWarning: String? = null
        var otherDs1SwitchMapsCount = 0

        if (includeKfzw && !med17) {
            if (zwState.useMultiSwitchMode && zwState.switchOutputs.isNotEmpty()) {
                val changedSlots = zwState.switchOutputs.entries.filter { (_, pair) ->
                    val orig = findTableInBin(cal.tables, pair.first)
                    orig != null && differsFromBin(pair.first, pair.second, orig)
                }
                for ((_, pair) in changedSlots) {
                    addExplicit(pair)
                }
                if (changedSlots.isNotEmpty()) {
                    kfzwChangedLabels += if (changedSlots.size > 1) {
                        "KFZW × ${changedSlots.size}"
                    } else {
                        shortKfzwSlotLabel(changedSlots.single().value.first.tableName)
                    }
                    upwardExtrapolationWarning = changedSlots.firstNotNullOfOrNull { (idx, pair) ->
                        val src = zwState.switchSourcesByIndex[idx] ?: findTableInBin(cal.tables, pair.first) ?: return@firstNotNullOfOrNull null
                        kfzwUpwardExtrapolationWarning(src, pair.second)
                    }
                }
            } else if (zwState.kfzwPair != null && zwState.outputKfzw != null) {
                val primaryDef = zwState.kfzwPair.first
                val primaryCur = zwState.kfzwPair.second
                val primaryOut = zwState.outputKfzw
                val primaryChanged = differsFromBin(primaryDef, primaryOut, primaryCur)
                if (primaryChanged) {
                    addExplicit(primaryDef to primaryOut)
                    kfzwChangedLabels += "KFZW"
                    val readers = otherAxisReaders(cal.tables.map { it.first }, primaryDef, primaryOut, primaryCur)
                    if (readers.isNotEmpty()) otherAxisWarningText = otherAxisWarning(readers)
                    if (zwState.isDs1MapSwitch && !zwState.useMultiSwitchMode) {
                        otherDs1SwitchMapsCount = session.ecuModule.writeTargetPolicy
                            .discoverTargets(ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, cal.tables)
                            .allSwitchPairs.count { it.first.zAxis.address != primaryDef.zAxis.address }
                    }
                    upwardExtrapolationWarning = zwState.singleUpwardExtrapolationWarning
                }
                val switched = zwState.switched
                if (switched != null && switched.output != null) {
                    switchedKfzwWrite = switched.definition to switched.output!!
                    switchedKfzwChanged = switched.changed || differsFromBin(switched.definition, switched.output!!, switched.original)
                    if (switchedKfzwChanged) {
                        if (!planWrites(switchedKfzwWrite, switched.original)) addExplicit(switchedKfzwWrite)
                        kfzwChangedLabels += "KFZW2"
                        if (upwardExtrapolationWarning == null) {
                            upwardExtrapolationWarning = kfzwUpwardExtrapolationWarning(switched.source, switched.output!!, "KFZW2")
                        }
                    }
                }
            }
        }

        // Likewise a KFZWOP whose axes cannot be read, when nothing else is waiting to be written.
        if (refusal == null && !med17 && includeKfzwop && opState.sourceAxesUnusable && explicitWrites.isEmpty()) {
            refusal = opState.writeOffReason
        }

        // A KFZW that cannot be worked out, or has no KFMIOP to take its load from, is not written and the band says why.
        if (refusal == null && !med17 && includeKfzw && !zwState.useMultiSwitchMode && zwState.kfzwPair != null &&
            !zwState.canWriteSingle && (kfzwChangedLabels.isNotEmpty() || zwState.outputKfzw == null)
        ) {
            refusal = zwState.writeOffReason
        }

        // Likewise the switch maps: they go together, so one that cannot be worked out holds back the others.
        if (refusal == null && !med17 && includeKfzw && zwState.useMultiSwitchMode && !zwState.canWriteSwitch && kfzwChangedLabels.isNotEmpty()) {
            refusal = zwState.writeOffReason
        }

        if (med17 && includeKfzw && !signalChain && controls != null) {
            val moved = controls.axes.replacements.keys
            val outputs = if (zwState.useMultiSwitchMode) zwState.switchOutputs.values
            else listOfNotNull(zwState.kfzwPair?.first?.let { def -> zwState.outputKfzw?.let { def to it } })
            val direct = outputs.filter { (def, map) ->
                val original = findTableInBin(cal.tables, def)
                original != null && differsFromBin(def, map, original)
            }
            if (refusal == null && zwState.useMultiSwitchMode && !zwState.canWriteSwitch && direct.isNotEmpty()) {
                refusal = zwState.writeOffReason
            }
            direct.forEach(::addExplicit)
            if (direct.isNotEmpty()) {
                upwardExtrapolationWarning = if (zwState.useMultiSwitchMode) zwState.switchUpwardExtrapolationWarning
                else zwState.singleUpwardExtrapolationWarning
            }
            val editedOutsideAxis = direct.count { (def, _) -> moved.none { it.matches(def.xAxis) || it.matches(def.yAxis) } }
            if (editedOutsideAxis > 0) kfzwChangedLabels += if (editedOutsideAxis == 1) "KFZW" else "KFZW × $editedOutsideAxis"
        }
        val monitorSource = if (controls?.monitor == true) Med17TorqueMonitorSource.find(cal) else null
        if (controls != null && refusal == null) {
            val choices = controls
            refusal = choices.axes.refusal
            if (refusal == null) {
                val requested = runCatching {
                    val normalized = kfmiopWrite?.let { KfmiopAxisConvention.normalize(asStored(it), iopState.storedRpmOnX) }
                        ?: iopState.normalizedKfmiop
                    val inverse = kfmirlWrite?.let { KfmiopAxisConvention.normalize(asStored(it), iopState.kfmirl.storedRpmOnX) }
                        ?: iopState.kfmirl.original
                    Med17TorquePlanner.followers(
                        cal.tables, normalized?.takeUnless { iopState.isScalar }, targetMax, maxChanged,
                        iopState.targetMdnormNm, inverse?.xAxis?.lastOrNull(), choices.monitor == true,
                        monitorSource?.optimum, session.binWriter,
                    )
                }
                val followers = requested.getOrNull()
                refusal = requested.exceptionOrNull()?.message
                if (followers != null) {
                    controls = choices.copy(followers = followers)
                    mdnormWrites += followers.normalization
                    (followers.pedals + followers.limits + followers.monitor + choices.axes.anchors).forEach(::addExplicit)
                }
            }
        }

        // Point 1f: never silently overwrite one shared axis address with two different edited values.
        if (refusal == null && explicitWrites.size > 1) {
            refusal = findSharedAxisConflict(explicitWrites)
        }

        // Preview shared-axis siblings so Point 1e followers (KFMI_UM for resampled KFMIOP, KFZW_UM for resampled KFZWOP)
        // are counted and committed in the exact same batch.
        var previewPlan: SharedAxisWritePlan? = null
        var plannedBatch = emptyList<Pair<TableDefinition, Map3d>>()
        val movedMed17Axes = controls?.axes?.replacements?.keys.orEmpty()
        val shownIgnition = selectedIgnition(zwState)?.first?.zAxis?.address
        val listedMed17Followers = explicitWrites.mapNotNullTo(HashSet()) { (definition, _) ->
            val follows = movedMed17Axes.any { it.matches(definition.xAxis) || it.matches(definition.yAxis) }
            if (follows && definition.zAxis.address != shownIgnition) definition.tableName to definition.zAxis.address else null
        }
        if (explicitWrites.isNotEmpty() && refusal == null) {
            val checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit = { file, batch ->
                session.binWriter.checkBatch(file, batch)
            }
            val basePlan = try {
                SharedAxisWritePlanner.planBatchWithSiblings(
                    tableDefinitions = cal.definitionsInBin + listOfNotNull(monitorSource?.extraSource?.first),
                    tables = cal.tables + listOfNotNull(monitorSource?.extraSource),
                    binFile = cal.binFile,
                    writes = explicitWrites,
                    listedToo = listedMed17Followers,
                    families = monitorSource?.families ?: cal.axisFamilies,
                    along = controls?.axes?.let { it::along } ?: RangeAxes.quantities(workflow.range, cal.definitionsInBin, cal.tables),
                    checkBatch = checkBatch,
                )
            } catch (e: Exception) {
                refusal = e.message ?: e.javaClass.simpleName
                null
            }
            if (basePlan != null) {
                val withPrimaryOp = followingKfzwopWrites.fold(basePlan) { plan, it -> plan.with(it, edited = false) }
                val withSwitchedOp = switchedKfzwopWrite?.let { withPrimaryOp.with(it, edited = switchedKfzwopChanged) } ?: withPrimaryOp
                val withSwitchedZw = switchedKfzwWrite?.let { withSwitchedOp.with(it, edited = switchedKfzwChanged) } ?: withSwitchedOp
                previewPlan = withSwitchedZw
                // A batch that cannot be built is still asked about: the confirmation lists the maps it would touch and
                // claims no resampling, and confirming it reports the refusal and writes nothing.
                plannedBatch = runCatching { withSwitchedZw.buildBatch() }.getOrDefault(emptyList())

                // ME7 KFZW_UM follows post-write KFZWOP / KFZWOP2 (whether explicit or resampled as a sibling).
                if (caps.hasTorqueMonitor && kfzwUmTable == null && opState.kfzwopPair != null) {
                    val opAddr = opState.kfzwopPair.first.zAxis.address
                    val swOpAddr = opState.switched?.definition?.zAxis?.address
                    val resampledOp = plannedBatch.firstOrNull { (d, _) -> d.zAxis.address == opAddr }
                    val resampledSwOp = swOpAddr?.let { addr -> plannedBatch.firstOrNull { (d, _) -> d.zAxis.address == addr } }
                    val opAffected = kfzwopChangedLabels.isNotEmpty() ||
                        (resampledOp != null && differsFromBin(resampledOp.first, resampledOp.second, opState.kfzwopPair.second)) ||
                        (resampledSwOp != null && opState.switched != null && differsFromBin(resampledSwOp.first, resampledSwOp.second, opState.switched.original))
                    if (opAffected) {
                        val effectiveMaps = buildList {
                            add(resampledOp?.let(::asStored) ?: opState.kfzwopPair.second)
                            opState.switched?.let { sw -> add(resampledSwOp?.let(::asStored) ?: sw.original) }
                        }
                        val tm = TorqueMonitor.timing(effectiveMaps, cal.tables)
                        if (tm != null && tm.changedCells > 0) kfzwUmTable = tm
                    }
                }
            }
        } else if (caps.hasTorqueMonitor && kfzwopChangedLabels.isNotEmpty() && postWriteOptimalMaps.isNotEmpty()) {
            val tm = TorqueMonitor.timing(postWriteOptimalMaps, cal.tables)
            if (tm != null && tm.changedCells > 0) kfzwUmTable = tm
        }

        val withMonitor = includeTorqueMonitor && !signalChain
        val kfmiUmPreview = if (caps.hasTorqueMonitor && iopState.normalizedKfmiop != null && !iopState.isScalar &&
            iopState.kfmiopPair != null && !iopState.kfmiopPair.first.kpAddressNote
        ) {
            val original = iopState.normalizedKfmiop
            val definition = iopState.kfmiopPair.first
            val iopInBatch = plannedBatch.firstOrNull { it.first.zAxis.address == definition.zAxis.address } ?: kfmiopWrite
            val after = iopInBatch?.let { KfmiopAxisConvention.normalize(asStored(it), iopState.storedRpmOnX) } ?: original
            Me7KfmiopMonitor.proposal(after, definition, iopState.storedRpmOnX, cal.tables, session.binWriter)
                ?: iopState.monitor.firstOrNull { it.map == MonitorMap.KFMI_UM && (withMonitor || !signalChain && it.map in monitorEdits) }
        } else null
        val kfmizuofPreview = iopState.monitor.firstOrNull { withMonitor && it.map == MonitorMap.KFMIZUOF }?.let {
            it.copy(proposed = asStored(it.definition to it.proposed))
        }
        fun changedMonitor(preview: MonitorTable?): MonitorTable? = preview?.let { base ->
            val edited = if (signalChain) base else withMonitorEdits(base)
            edited.takeIf { differsFromBin(it.definition, it.proposed, it.current) }
        }
        val kfmiUmTable = changedMonitor(kfmiUmPreview)
        val kfmizuofTable = changedMonitor(kfmizuofPreview)

        // Build canonical band labels & logical map count.
        val logicalLabels = mutableListOf<String>()
        var logicalCount = 0
        if (kfmiopWrite != null) {
            logicalLabels += if (iopState.isScalar) "Max Load Ceiling" else workflow.nomenclature.kfmiopLabel
            logicalCount += 1
        }
        if (kfmirlWrite != null) {
            logicalLabels += workflow.nomenclature.kfmirlLabel
            logicalCount += 1
        }
        if (mdnormWrites.isNotEmpty()) {
            logicalLabels += if (med17 && mdnormWrites.size > 1) "MDNORM × ${mdnormWrites.size}" else "MDNORM"
            logicalCount += if (med17) mdnormWrites.size else 1
        }
        controls?.let { choice ->
            fun counted(label: String, count: Int) {
                if (count == 0) return
                logicalLabels += "$label × $count"
                logicalCount += count
            }
            val followers = choice.followers
            counted("Pedal maps", followers?.pedals?.size ?: 0)
            counted("Torque limits", followers?.limits?.size ?: 0)
            val monitorAddresses = followers?.monitor.orEmpty().mapTo(HashSet()) { it.first.zAxis.address }
            if (monitorAddresses.isNotEmpty()) {
                val optimum = monitorSource?.optimum
                val load = optimum?.first?.yAxis
                if (load != null && optimum.first.zAxis.address in monitorAddresses) {
                    val monitorCandidate = followers?.monitor?.firstOrNull { it.first == optimum.first }?.second
                    if (monitorCandidate != null && !monitorCandidate.yAxis.contentEquals(optimum.second.yAxis)) {
                        plannedBatch.filter { (def, _) ->
                            RangeStorageKey(load).matches(def.xAxis) || RangeStorageKey(load).matches(def.yAxis)
                        }.forEach { monitorAddresses += it.first.zAxis.address }
                    }
                }
            }
            counted("Torque monitor", monitorAddresses.size)
            val moved = choice.axes.replacements.keys
            fun changedOn(rows: List<domain.model.range.RangeStorage>): Int {
                val movedRows = rows.filter { it.key in moved }
                if (plannedBatch.isEmpty() && previewPlan != null) {
                    // Keep the confirmation reachable when the plan has a refusal to report.
                    return movedRows.flatMap { it.readers }.distinctBy { it.definition.zAxis.address }.size
                }
                return plannedBatch.count { (def, _) -> movedRows.any { it.key.matches(def.xAxis) || it.key.matches(def.yAxis) } }
            }
            counted("Ignition", changedOn(choice.axes.rows.ignitionLoad + choice.axes.rows.ignitionRpm))
            counted("Lambda target", changedOn(choice.axes.rows.lambdaLoad))
        }
        for (refName in referenceChangedNames) {
            if (refName == "MDNORM" && mdnormWrites.isNotEmpty()) continue
            logicalLabels += refName
            logicalCount += 1
        }
        if (kfmiUmTable != null) {
            logicalLabels += "KFMI_UM"
            logicalCount += 1
        }
        if (kfmizuofTable != null) {
            logicalLabels += "KFMIZUOF"
            logicalCount += 1
        }
        for (label in kfzwopChangedLabels) {
            logicalLabels += label
            val count = label.substringAfter("× ", "").toIntOrNull() ?: 1
            logicalCount += count
        }
        if (kfzwUmTable != null) {
            logicalLabels += "KFZW_UM"
            logicalCount += 1
        }
        for (label in kfzwChangedLabels) {
            logicalLabels += label
            val count = label.substringAfter("× ", "").toIntOrNull() ?: 1
            logicalCount += count
        }

        val untouchedNote = buildList {
            listOfNotNull(splitAxisNote, opState.loadAxisNote, zwState.loadAxisNote).forEach(::add)
            if (opState.switched != null && !switchedKfzwopChanged && kfzwopChangedLabels.isNotEmpty()) {
                add("KFZWOP2 stays as it is.")
            }
            if (zwState.switched != null && !switchedKfzwChanged && kfzwChangedLabels.isNotEmpty()) {
                add("KFZW2 stays as it is.")
            }
        }.takeIf { it.isNotEmpty() }?.joinToString(" ")

        return AssembledBatch(
            explicitWrites = explicitWrites,
            kfmiopWrite = kfmiopWrite,
            kfmirlWrite = kfmirlWrite,
            mdnormWrites = mdnormWrites,
            torqueReference = torqueReference,
            referenceChangedNames = referenceChangedNames,
            kfmiUmTable = kfmiUmTable,
            kfmizuofTable = kfmizuofTable,
            kfmiUmPreview = kfmiUmPreview,
            kfmizuofPreview = kfmizuofPreview,
            kfzwUmTable = kfzwUmTable,
            kfzwopChangedLabels = kfzwopChangedLabels,
            kfzwChangedLabels = kfzwChangedLabels,
            switchedKfzwopWrite = switchedKfzwopWrite,
            switchedKfzwopChanged = switchedKfzwopChanged,
            switchedKfzwWrite = switchedKfzwWrite,
            switchedKfzwChanged = switchedKfzwChanged,
            logicalLabels = logicalLabels,
            logicalCount = logicalCount,
            refusal = refusal,
            otherAxisWarningText = otherAxisWarningText,
            upwardExtrapolationWarning = upwardExtrapolationWarning,
            atMaximumNotice = atMaximumNotice,
            otherDs1SwitchMapsCount = otherDs1SwitchMapsCount,
            untouchedNote = untouchedNote,
            previewPlan = previewPlan,
            med17 = controls,
            med17AxisFollowers = listedMed17Followers,
            followingKfzwopWrites = followingKfzwopWrites,
        )
    }

    private fun buildPendingWrite(
        assembled: AssembledBatch,
        writeTarget: WriteTarget,
        isKnock: Boolean,
    ): TorqueTimingPendingWrite {
        val cal = session.calibration.state.value
        val checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit = { file, batch ->
            session.binWriter.checkBatch(file, batch)
        }
        val withSwitchedZw = assembled.previewPlan ?: run {
            val basePlan = when {
                assembled.explicitWrites.isEmpty() -> SharedAxisWritePlan(
                    impacts = emptyList(),
                    listEntries = emptyList(),
                    listedMapsResampled = false,
                    buildBatch = { emptyList() },
                )
                else -> SharedAxisWritePlanner.planBatchWithSiblings(
                    tableDefinitions = cal.definitionsInBin,
                    tables = cal.tables,
                    binFile = cal.binFile,
                    writes = assembled.explicitWrites,
                    families = cal.axisFamilies,
                    along = RangeAxes.quantities(workflow.range, cal.definitionsInBin, cal.tables),
                    checkBatch = checkBatch,
                )
            }
            val withPrimaryOp = assembled.followingKfzwopWrites.fold(basePlan) { plan, it -> plan.with(it, edited = false) }
            val withSwitchedOp = assembled.switchedKfzwopWrite?.let {
                withPrimaryOp.with(it, edited = assembled.switchedKfzwopChanged)
            } ?: withPrimaryOp
            assembled.switchedKfzwWrite?.let {
                withSwitchedOp.with(it, edited = assembled.switchedKfzwChanged)
            } ?: withSwitchedOp
        }

        // Maps already calculated and named in baseText (e.g. KFMDS, KFZWOP, KFZWOP2, KFZW2 on ME7) stay in
        // finalPlan.buildBatch but are excluded from the "other map(s)" shared-axis warning (#446).
        val namedInQuestion = buildSet {
            assembled.explicitWrites.forEach { add(it.first.tableName to it.first.zAxis.address) }
            assembled.torqueReference?.definitions?.forEach { add(it.tableName to it.zAxis.address) }
            listOfNotNull(assembled.kfmiUmTable, assembled.kfmizuofTable, assembled.kfzwUmTable)
                .forEach { add(it.definition.tableName to it.definition.zAxis.address) }
            if (kfzwop?.uiState?.value?.hasDualInjectionVariants != true) {
                assembled.followingKfzwopWrites.forEach { add(it.first.tableName to it.first.zAxis.address) }
            }
            if (assembled.switchedKfzwopChanged) {
                assembled.switchedKfzwopWrite?.let { add(it.first.tableName to it.first.zAxis.address) }
            }
            if (assembled.switchedKfzwChanged) {
                assembled.switchedKfzwWrite?.let { add(it.first.tableName to it.first.zAxis.address) }
            }
        } - assembled.med17AxisFollowers
        val confirmationTables = cal.tables + withSwitchedZw.familyMaps.map { it.definition to it.map }
        val shownImpacts = withSwitchedZw.impacts.mapNotNull { impact ->
            val remaining = impact.affectedTables.filter { title ->
                val matching = confirmationTables.filter { (def, _) ->
                    def.tableName == title && (def.xAxis?.address == impact.address || def.yAxis?.address == impact.address)
                }
                if (matching.isEmpty()) namedInQuestion.none { it.first == title }
                else matching.any { (def, _) -> (def.tableName to def.zAxis.address) !in namedInQuestion }
            }
            if (remaining.isEmpty()) null else impact.copy(affectedTables = remaining)
        }
        val shownEntries = SharedAxisWritePlanner.listEntries(shownImpacts, confirmationTables, written = namedInQuestion)

        val finalPlan = withSwitchedZw.copy(
            impacts = shownImpacts,
            listEntries = shownEntries,
            buildBatch = {
                val planned = withSwitchedZw.buildBatch()
                val withRef = assembled.torqueReference?.addTo(planned) ?: planned
                val combined = LinkedHashMap<Int, Pair<TableDefinition, Map3d>>()
                for (entry in withRef) combined[entry.first.zAxis.address] = entry
                for (md in assembled.mdnormWrites) combined[md.first.zAxis.address] = md
                assembled.kfmiUmTable?.let { combined[it.definition.zAxis.address] = it.definition to it.proposed }
                assembled.kfmizuofTable?.let { combined[it.definition.zAxis.address] = it.definition to it.proposed }
                assembled.kfzwUmTable?.let { combined[it.definition.zAxis.address] = it.definition to it.proposed }
                combined.values.toList()
            }
        )

        val what = assembled.bandWhat(workflow.nomenclature.kfmiopLabel)
        val title = writeTarget.writeQuestion(what)
        val baseText = buildString {
            val named = assembled.logicalLabels
            val list = if (named.size < 2) named.joinToString() else "${named.dropLast(1).joinToString(", ")} and ${named.last()}"
            append("Are you sure you want to write $list to the binary?")
            assembled.torqueReference?.let { append(" $it") }
            if (assembled.mdnormWrites.isNotEmpty()) {
                val cur = kfmiop?.uiState?.value?.currentMdnormNm
                val tgt = kfmiop?.uiState?.value?.targetMdnormNm
                if (cur != null && tgt != null) {
                    append(" MDNORM updates from ${"%.0f".format(Locale.ROOT, cur)} Nm to ${"%.0f".format(Locale.ROOT, tgt)} Nm across ${assembled.mdnormWrites.size} synchronized address(es).")
                }
            }
            assembled.med17?.followers?.limitChanges.orEmpty().forEach { (definition, values) ->
                append(" ${definition.tableName}: ${values.before}% → ${values.after}%.")
            }
            if (assembled.kfmiUmTable != null) {
                val action = if (assembled.kfmiopWrite == null) "catches up with" else "updates with"
                append(" KFMI_UM (${assembled.kfmiUmTable.changedCells} cell(s)) $action ${workflow.nomenclature.kfmiopLabel}.")
            }
            if (assembled.kfzwUmTable != null) {
                append(" KFZW_UM (${assembled.kfzwUmTable.changedCells} cell(s)) updates with ${workflow.nomenclature.kfzwopLabel}.")
            }
        }

        val iopSt = kfmiop?.uiState?.value
        val kfmirlSnapshot = assembled.kfmirlWrite?.let { (def, map) ->
            kfmiop?.asStored(map, def, iopSt?.kfmirl?.storedRpmOnX ?: false)
        }

        return TorqueTimingPendingWrite(
            target = writeTarget,
            title = title,
            baseText = baseText,
            plan = finalPlan,
            otherAxisWarningText = assembled.otherAxisWarningText,
            upwardExtrapolationWarning = assembled.upwardExtrapolationWarning,
            atMaximumNotice = assembled.atMaximumNotice,
            otherDs1SwitchMapsCount = assembled.otherDs1SwitchMapsCount,
            untouchedNote = assembled.untouchedNote,
            isKnock = isKnock,
            writtenKfmiopSnapshot = assembled.kfmiopWrite?.second?.let { KfmiopAxisConvention.normalize(it, iopSt?.storedRpmOnX == true) },
            writtenKfmirlSnapshot = kfmirlSnapshot,
            isScalarKfmiop = iopSt?.isScalar ?: false,
            kfmiopDefinition = iopSt?.kfmiopPair?.first,
            mapSensorRangeMbar = iopSt?.mapSensorRangeMbar,
        )
    }

    private fun shortKfzwSlotLabel(tableName: String): String {
        val m = Regex("""(Gasoline|Ethanol)\s+(\d+)""", RegexOption.IGNORE_CASE).find(tableName)
        return if (m != null) "KFZW ${m.groupValues[1]} ${m.groupValues[2]}" else tableName.trim().substringBefore(" (")
    }

    private fun formatKnockTargetLabels(targets: List<Pair<TableDefinition, Map3d>>): List<String> {
        // A stock map found in the file has its listed map's title; its name tells the copy apart.
        val stock = kfzw?.uiState?.value?.stockKnock?.maps?.maps.orEmpty().associate { it.definition.zAxis.address to it.name }
        return targets.map { (def, _) -> stock[def.zAxis.address] ?: knockLabel(def) }.distinct()
    }

    private fun knockLabel(definition: TableDefinition): String =
        if (definition.tableName.contains("Gasoline", ignoreCase = true) || definition.tableName.contains("Ethanol", ignoreCase = true)) {
            shortKfzwSlotLabel(definition.tableName)
        } else {
            definition.tableName.trim().substringBefore(" ")
        }

    /** Each map the logs' knock was read against, with what was read: what the Knock pill shows before it writes. */
    private fun knockReadings(state: KfzwUiState): List<Pair<String, KfzwKnockOverlayResult>> = when {
        state.stockKnock != null -> state.stockKnock.targets.map { it.name to state.stockKnock.overlays.getValue(it.definition.zAxis.address) }
        state.isDs1MapSwitch && state.useMultiSwitchMode && state.ds1KnockOverlays.isNotEmpty() ->
            state.switchOutputs.values.mapNotNull { (definition, map) ->
                state.ds1KnockOverlays[definition.zAxis.address]?.takeIf { it.isOn(map) }?.let { knockLabel(definition) to it }
            }
        state.useMultiSwitchMode -> listOfNotNull(
            state.knockOverlay?.let { overlay -> state.switchOutputs[state.activeSwitchIndex]?.let { knockLabel(it.first) to overlay } }
        )
        else -> listOfNotNull(
            state.knockOverlay?.let { overlay -> state.kfzwPair?.let { knockLabel(it.first) to overlay } },
            state.switched?.let { switched -> switched.knock?.let { knockLabel(switched.definition) to it } },
        )
    }.filter { it.second.totalSamples > 0 }

    /**
     * The sensor range the car asks for, where Air Model sets it. Not the range on the KFMIOP state: that one can come
     * from the file, and is missing until KfmiopViewModel has read the file's maps again.
     */
    private fun askedSensorRange(): Double? =
        shownMapSensorRange(session.settings.hardware.value).takeIf { Me7TorqueSensorBaseline.appliesTo(workflow) }

    /** A question worked out from a file or a sensor range that has changed since is taken back. */
    private fun dropStaleQuestion() {
        if (lastPending == null && _uiState.value.pendingWrite == null) return
        val now = session.calibration.state.value
        // No maps and no error is a file still being read (Finish rereads the same bytes): judge it once read.
        if (now.tables.isEmpty() && now.binParseError == null) return
        val pending = lastPending ?: _uiState.value.pendingWrite
        val sameSensor = pending?.isKnock == true || pendingAskedRange == askedSensorRange()
        if (now.tables == pendingTables && sameSensor) return
        lastPending = null
        _uiState.update { it.copy(pendingWrite = null) }
    }

    private fun rebuild() {
        synchronized(pageLock) { rebuildLocked() }
    }

    private fun rebuildLocked() {
        dropStaleQuestion()
        val cal = session.calibration.state.value
        val iopSt = kfmiop?.uiState?.value ?: KfmiopUiState()
        val opSt = kfzwop?.uiState?.value ?: KfzwopUiState()
        val zwSt = kfzw?.uiState?.value ?: KfzwUiState()

        val leading = buildList {
            add(TorqueTimingPill.KFMIOP)
            if (caps.hasKfmirl) add(TorqueTimingPill.KFMIRL)
            if (!physics.supportsMdnormScaling) add(TorqueTimingPill.KFZWOP)
            if (caps.hasCamSwitchedTiming && opSt.switched != null) add(TorqueTimingPill.KFZWOP2)
            add(TorqueTimingPill.KFZW)
            if (caps.hasCamSwitchedTiming && zwSt.switched != null) add(TorqueTimingPill.KFZW2)
            if (supportsKnockLog) add(TorqueTimingPill.KNOCK)
        }

        val monitorTables = if (caps.hasTorqueMonitor) {
            buildList {
                addAll(iopSt.monitor)
                opSt.monitor?.let { add(it) }
            }.distinctBy { it.map }
        } else emptyList()
        val showMonitor = caps.hasTorqueMonitor && monitorTables.isNotEmpty()
        val monitorHasMismatch = monitorTables.any { it.changedCells > 0 }

        val effectivePill = when {
            activePill == TorqueTimingPill.TORQUE_MONITOR && !showMonitor -> TorqueTimingPill.KFMIOP
            activePill != TorqueTimingPill.TORQUE_MONITOR && activePill !in leading -> TorqueTimingPill.KFMIOP
            else -> activePill
        }
        activePill = effectivePill

        val assembled = if (cal.binLoaded) {
            assembleBatch(includeKfmiop = true, includeKfzwop = true, includeKfzw = true)
        } else {
            null
        }
        lastAssembled = assembled
        val monitorPreviews = listOfNotNull(assembled?.kfmiUmPreview, assembled?.kfmizuofPreview).associateBy { it.map }
        val canIncludeTorqueMonitor = monitorTables.any { it.map == MonitorMap.KFMIZUOF }
        monitorEdits.entries.removeIf { (map, edit) -> monitorPreviews[map] != edit.base }

        val batchSummary = if (assembled == null) {
            PendingBatchSummary(
                title = workflow.nomenclature.kfmiopLabel,
                what = workflow.nomenclature.kfmiopLabel,
                canWrite = false,
                // An input that cannot be worked out is said whether or not there is a file to write.
                refusal = iopSt.writeRefusal ?: "Load a BIN file to write.",
            )
        } else {
            PendingBatchSummary(
                labels = assembled.logicalLabels,
                logicalCount = assembled.logicalCount,
                title = if (assembled.hasChanges) assembled.bandTitle() else pillLabelForEmpty(effectivePill),
                what = assembled.bandWhat(workflow.nomenclature.kfmiopLabel),
                canWrite = assembled.hasChanges && assembled.refusal == null,
                // KFMIRL is KFMIOP's inverse, and KFZW takes its load from it: their pills say that it is missing,
                // whether or not anything was typed.
                refusal = assembled.refusal ?: "Select the ${workflow.nomenclature.kfmiopLabel} map definition.".takeIf {
                    val needsKfmiop = when (effectivePill) {
                        TorqueTimingPill.KFMIRL -> true
                        TorqueTimingPill.KFZW, TorqueTimingPill.KFZW2 -> !zwSt.useMultiSwitchMode && zwSt.kfzwPair != null
                        else -> false
                    }
                    needsKfmiop && iopSt.kfmiopPair == null && !assembled.hasChanges
                },
                atMaximumNotice = assembled.atMaximumNotice,
            )
        }

        val knockCandidates = kfzw?.knockWriteCandidates().orEmpty()
        val knockLabels = formatKnockTargetLabels(knockCandidates)
        val knockOverlays = buildList {
            zwSt.knockOverlay?.let { add(it) }
            zwSt.switched?.knock?.let { add(it) }
            addAll(zwSt.ds1KnockOverlays.values)
            zwSt.stockKnock?.let { addAll(it.overlays.values) }
        }
        val largestKnockPull = knockOverlays
            .flatMap { ov -> ov.cells.flatMap { row -> row.asList() } }
            .maxOfOrNull { it.suggestedRetardDeg } ?: 0.0
        val affectedCells = knockOverlays.maxOfOrNull { it.affectedCellCount } ?: 0
        val knockNote = if (knockCandidates.isEmpty() && affectedCells > 0 && kfzw?.knockAlreadyWritten() == true) {
            "Written from these logs. Newer logs can pull again."
        } else if (zwSt.switched != null && !zwSt.knockHasCamFactor && zwSt.knockIsRead) {
            "No fnwue in the logs: their knock counts for KFZW and KFZW2."
        } else zwSt.stockKnock?.sharesLine
        val knockRefusal = knockRefusal(knockCandidates)
        val readings = knockReadings(zwSt)
        val knockGrids = readings
            .groupBy { (_, overlay) -> Triple(overlay.xAxis.toList(), overlay.yAxis.toList(), overlay.cells.map { it.toList() }) }
            .values.map { alike -> KnockGrid(alike.map { it.first }.distinct(), alike.first().second) }
        val knockSummary = KnockWriteSummary(
            grids = knockGrids,
            loggedCells = readings.sumOf { it.second.affectedCellCount },
            labels = knockLabels,
            mapCount = knockCandidates.size,
            title = if (knockLabels.isNotEmpty()) knockLabels.joinToString(" · ") else "Ignition",
            what = when (knockCandidates.size) {
                0 -> "KFZW"
                1 -> knockLabels.single()
                else -> "${knockCandidates.size} maps"
            },
            largestChangeDeg = largestKnockPull,
            affectedCells = affectedCells,
            canWrite = cal.binLoaded && knockCandidates.isNotEmpty() && affectedCells > 0 && knockRefusal == null,
            note = knockNote,
            missing = zwSt.knockMissingTables,
            refusal = knockRefusal,
        )

        _uiState.update { prev ->
            prev.copy(
                activePill = effectivePill,
                visibleLeadingPills = leading,
                showTorqueMonitorPill = showMonitor,
                monitorTables = monitorTables,
                monitorHasMismatch = monitorHasMismatch,
                mapsRead = cal.tables.isNotEmpty(),
                activeMonitorMap = activeMonitorMap,
                includeTorqueMonitor = includeTorqueMonitor && canIncludeTorqueMonitor,
                canIncludeTorqueMonitor = canIncludeTorqueMonitor,
                kfmiUmPreview = assembled?.kfmiUmPreview?.let(::withMonitorEdits),
                kfmizuofPreview = assembled?.kfmizuofPreview?.let(::withMonitorEdits),
                monitorEdits = monitorEdits.mapValues { it.value.edits },
                kfmiopState = iopSt,
                kfzwopState = opSt,
                kfzwState = kfzw?.uiState?.value ?: zwSt,
                med17 = assembled?.med17,
                batchSummary = batchSummary,
                knockSummary = knockSummary,
                writeOutcome = writeOutcome,
                monitorOutcomes = monitorOutcomes,
            )
        }
    }

    private fun pillLabelForEmpty(pill: TorqueTimingPill): String = when (pill) {
        TorqueTimingPill.KFMIOP -> workflow.nomenclature.kfmiopLabel
        TorqueTimingPill.KFMIRL -> workflow.nomenclature.kfmirlLabel
        TorqueTimingPill.KFZWOP -> workflow.nomenclature.kfzwopLabel
        TorqueTimingPill.KFZWOP2 -> "KFZWOP2"
        TorqueTimingPill.KFZW -> "KFZW"
        TorqueTimingPill.KFZW2 -> "KFZW2"
        TorqueTimingPill.KNOCK -> "Ignition"
        TorqueTimingPill.TORQUE_MONITOR -> "Torque Monitor"
    }

    override fun close() {
        viewModelScope.cancel()
        if (ownsChildren) {
            kfmiop?.close()
            kfzwop?.close()
            kfzw?.close()
        }
    }
}
