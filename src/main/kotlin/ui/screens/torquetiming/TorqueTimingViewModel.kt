package ui.screens.torquetiming

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.me7.MonitorMap
import domain.model.me7.MonitorTable
import domain.model.me7.TorqueMonitor
import domain.model.me7.TorqueReference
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
import ui.screens.kfmiop.KfmiopUiMapper
import ui.screens.kfmiop.KfmiopUiState
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfzw.KfzwUiState
import ui.screens.kfzw.KfzwViewModel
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

/** Per-map display toggle inside each map pill. */
enum class TorqueTimingViewMode(val label: String) {
    TABLES("Tables"),
    CHARTS("Charts"),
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
)

/** Single merged confirmation payload combining all guards, warnings, and atomic batch build. */
data class TorqueTimingPendingWrite(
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
    val viewMode: TorqueTimingViewMode = TorqueTimingViewMode.TABLES,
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
    val kfmiopState: KfmiopUiState = KfmiopUiState(),
    val kfzwopState: KfzwopUiState = KfzwopUiState(),
    val kfzwState: KfzwUiState = KfzwUiState(),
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
 * and [KfzwViewModel], attaches dependent followers (`KFMIRL`, `TorqueReference`, MED17 `MDNORM`×3,
 * `KFMI_UM`, `KFZW_UM`, MED17 `KFZWOP × 4`, DS1 `KFZW × 20`), plans shared axes once through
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

    private val workflow = session.ecuModule.workflow
    private val caps = workflow.capabilities
    private val physics = session.ecuModule.physics
    private val platform = session.context.family
    private val supportsKnockLog = session.ecuModule.logs.supportsConsumer(ecu.api.EcuLogAdapter.LogConsumer.KFZW_KNOCK)

    private var activePill: TorqueTimingPill = TorqueTimingPill.KFMIOP
    private var viewMode: TorqueTimingViewMode = TorqueTimingViewMode.TABLES
    private var activeMonitorMap: MonitorMap? = null
    private var lastAssembled: AssembledBatch? = null
    private var lastPending: TorqueTimingPendingWrite? = null
    private var lastPropagatedTargetLoad: Double? = null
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

    fun selectViewMode(mode: TorqueTimingViewMode) {
        viewMode = mode
        rebuild()
    }

    fun selectMonitorMap(map: MonitorMap) {
        activeMonitorMap = map
        rebuild()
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

    fun updateTargetMdnormText(value: String) {
        clearOutcomesOnEdit()
        kfmiop?.updateTargetMdnormText(value)
    }

    fun autoFitMdnorm() {
        clearOutcomesOnEdit()
        kfmiop?.autoFitMdnorm()
    }

    fun setKeepKfmiop(keep: Boolean) {
        clearOutcomesOnEdit()
        val vm = kfmiop ?: return
        vm.setKeepKfmiop(keep)
        if (keep) {
            revertPropagatedTargetLoad()
        } else {
            propagateTargetLoadFromKfmiop()
        }
    }

    /** Clears all user target/MDNORM/scalar/axis edits on KFMIOP and returns timing axes propagated from it to the file. */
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
        lastPropagatedTargetLoad = null
        kfzwop?.applyTargetLoad(null)
        kfzw?.applyTargetLoad(null)
    }

    private fun propagateTargetLoadFromKfmiop() {
        val st = kfmiop?.uiState?.value ?: return
        val passes = !st.keepKfmiop && st.userActedOnKfmiop && st.kfmiopPair?.first?.kpAddressNote != true && st.platformWriteBlockedReason == null
        // The timing maps follow the breakpoints as the file will hold them, so that one write leaves what writing
        // KFMIOP first and then taking its axes would.
        val calculated = if (passes && !st.isScalar) st.writableKfmiop ?: st.kfmiopResult?.outputKfmiop else null
        val out = calculated?.let { map -> st.kfmiopPair?.first?.let { kfmiop.asStored(map, it, st.storedRpmOnX) } ?: map }
        passKfmiopAxes(st, out)
        if (!passes) {
            if (lastPropagatedTargetLoad != null) revertPropagatedTargetLoad()
            return
        }
        val targetMaxLoad = if (st.isScalar) {
            st.editedScalarValue.parseDecimalOrNull()?.takeIf { abs(it - st.currentScalarValue) > 1e-6 }
        } else {
            val fileMax = st.normalizedKfmiop?.xAxis?.lastOrNull()
            out?.xAxis?.lastOrNull()?.takeIf { fileMax == null || abs(it - fileMax) > 1e-6 }
        }
        if (targetMaxLoad == null) {
            if (lastPropagatedTargetLoad != null) revertPropagatedTargetLoad()
            return
        }
        if (lastPropagatedTargetLoad != null && abs(targetMaxLoad - lastPropagatedTargetLoad!!) <= 1e-6) return
        lastPropagatedTargetLoad = targetMaxLoad
        kfzwop?.applyTargetLoad(targetMaxLoad)
        kfzw?.applyTargetLoad(targetMaxLoad)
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
        when (activePill) {
            TorqueTimingPill.KFMIRL -> kfmiop?.updateKfmirlTargetMaxLoad(row.lastOrNull()?.toString() ?: "")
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

    /**
     * True when both of [switched]'s axes are [primary]'s bytes: a moved axis then brings it into the write as a map that
     * shares the axis, listed as one in the confirmation, and its calculated cells take the resampled copy's place.
     */
    private fun movesWith(switched: TableDefinition, primary: TableDefinition): Boolean =
        switched.xAxis?.address == primary.xAxis?.address && switched.yAxis?.address == primary.yAxis?.address

    // ── Unified write confirmation & single atomic batch commit ───────────

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        if (activePill == TorqueTimingPill.KNOCK) {
            requestKnockWrite(writeTarget)
            return
        }
        val assembled = assembleBatch(includeKfmiop = true, includeKfzwop = true, includeKfzw = true)
        if (!assembled.hasChanges || assembled.refusal != null) return
        val pending = buildPendingWrite(assembled, writeTarget, isKnock = false)
        lastPending = pending
        _uiState.update { it.copy(pendingWrite = pending) }
    }

    fun requestKnockWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val zwVm = kfzw ?: return
        val cal = session.calibration.state.value
        val candidates = zwVm.knockWriteCandidates().filter { (def, map) ->
            val current = findTableInBin(cal.tables, def)
            current != null && differsFromBin(def, map, current)
        }
        if (candidates.isEmpty()) return

        val plan = SharedAxisWritePlanner.planBatchWithSiblings(
            tableDefinitions = cal.definitionsInBin,
            tables = cal.tables,
            binFile = cal.binFile,
            writes = candidates,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) },
        )
        val labels = formatKnockTargetLabels(candidates)
        val title = writeTarget.writeQuestion(if (candidates.size == 1) labels.single() else "${candidates.size} maps")
        val note = if (zwVm.uiState.value.switched != null && !zwVm.uiState.value.knockHasCamFactor) {
            "No fnwue in the logs: their knock counts for KFZW and KFZW2."
        } else null
        val pending = TorqueTimingPendingWrite(
            title = title,
            baseText = "Are you sure you want to apply knock retard to ${labels.joinToString(", ")}?",
            plan = plan,
            untouchedNote = note,
            isKnock = true,
        )
        lastPending = pending
        _uiState.update { it.copy(pendingWrite = pending) }
    }

    fun dismissWrite() {
        lastPending = null
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: lastPending ?: return null
        lastPending = null
        _uiState.update { it.copy(pendingWrite = null) }

        val outcome = try {
            val batch = pending.plan.buildBatch()
            if (batch.isEmpty()) return null
            session.binWriter.writeBatchToDraft(batch)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        writeOutcome = outcome
        lastPropagatedTargetLoad = null
        if (outcome is BinWriteOutcome.Success) {
            if (pending.isKnock) {
                kfzw?.applyKnockRetard()
            } else {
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
        return outcome
    }

    /** Standalone single-map write for the Torque Monitor pill (inspect/fix skew BINs). */
    fun writeMonitor(table: MonitorTable): BinWriteOutcome? {
        val currentTables = _uiState.value.monitorTables
        if (table.changedCells == 0 || table !in currentTables) return null
        val outcome = try {
            session.binWriter.writeBatchToDraft(listOf(table.definition to table.proposed))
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
    ): AssembledBatch {
        val cal = session.calibration.state.value
        val iopState = kfmiop?.uiState?.value ?: KfmiopUiState()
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
        var kfmiUmTable: MonitorTable? = null
        var refusal: String? = null
        var atMaximumNotice: String? = null

        if (includeKfmiop && iopState.kfmiopPair != null) {
            val iopCurrent = iopState.kfmiopPair.second
            val iopCandidate = iopState.kfmiopWrite
            val iopActedOn = iopState.userActedOnKfmiop && !iopState.keepKfmiop
            val iopChanged = iopActedOn && iopCandidate != null &&
                differsFromBin(iopCandidate.first, iopCandidate.second, iopCurrent)
            val kfmirlCandidate = iopState.kfmirl.takeIf { caps.hasKfmirl && it.isWritten }?.let {
                it.pair!!.first to KfmiopAxisConvention.denormalize(it.output!!, it.storedRpmOnX)
            }
            val kfmirlCurrent = iopState.kfmirl.pair?.first?.let { findTableInBin(cal.tables, it) }
            // KFMIRL follows a KFMIOP the tuner acted on, or goes by itself once they changed it or ticked Keep. The
            // inverse of an untouched KFMIOP is never exactly the file's KFMIRL, so opening the page must not write it.
            val kfmirlTouched = iopState.kfmirl.run { isEdited || targetTyped || ownRpmAxis != null || scaleLoadZValues }
            val kfmirlChanged = (iopActedOn || iopState.keepKfmiop || kfmirlTouched) && kfmirlCandidate != null &&
                kfmirlCurrent != null && differsFromBin(kfmirlCandidate.first, kfmirlCandidate.second, kfmirlCurrent)

            if (iopActedOn && iopState.writeRefusal != null) {
                refusal = iopState.writeRefusal
            } else if (kfmirlTouched) {
                refusal = iopState.kfmirl.refusal
            }

            if (iopChanged && iopCandidate != null) {
                // With the breakpoints the file will hold, which the other maps on that storage are filled at.
                val stored = runCatching { KfmiopUiMapper.asStored(iopCandidate.second, iopCandidate.first, session.binWriter::storedValue) }.getOrNull()
                val written = if (stored == null) iopCandidate else iopCandidate.first to Map3d(stored.xAxis, stored.yAxis, iopCandidate.second.zAxis)
                kfmiopWrite = written
                addExplicit(written)
                atMaximumNotice = iopState.atMaximumNotice

                // MED17 synchronized MDNORM scalars (1 logical map, all synchronized addresses written).
                if (physics.supportsMdnormScaling && iopState.mdnormChanged && iopState.targetMdnormNm != null) {
                    val allMd = iopState.allMdnormPairs.ifEmpty {
                        Kfmiop.findAllMdnormMaps(cal.tables).ifEmpty { listOfNotNull(iopState.mdnormPair) }
                    }
                    for ((mDef, _) in allMd) {
                        mdnormWrites += mDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(iopState.targetMdnormNm)))
                    }
                }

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

                // ME7 KFMI_UM follows post-write KFMIOP (non-optional).
                if (caps.hasTorqueMonitor && !iopState.isScalar) {
                    val postWriteNorm = KfmiopAxisConvention.normalize(
                        iopCandidate.second,
                        iopState.storedRpmOnX,
                    )
                    val checked = TorqueMonitor.check(postWriteNorm, cal.tables) { session.binWriter.encodableRange(it.zAxis)?.endInclusive }
                    kfmiUmTable = checked.firstOrNull { it.map == MonitorMap.KFMI_UM && it.changedCells > 0 }
                }
            } else if (physics.supportsMdnormScaling && iopActedOn && iopState.mdnormChanged && iopState.targetMdnormNm != null) {
                val allMd = iopState.allMdnormPairs.ifEmpty {
                    Kfmiop.findAllMdnormMaps(cal.tables).ifEmpty { listOfNotNull(iopState.mdnormPair) }
                }
                for ((mDef, _) in allMd) {
                    mdnormWrites += mDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(iopState.targetMdnormNm)))
                }
            }

            if (kfmirlChanged && kfmirlCandidate != null) {
                kfmirlWrite = kfmirlCandidate
                addExplicit(kfmirlCandidate)
            }
        }

        // 2. KFZWOP / KFZWOP2 / MED17 4 modes
        val kfzwopChangedLabels = mutableListOf<String>()
        var switchedKfzwopWrite: Pair<TableDefinition, Map3d>? = null
        var switchedKfzwopChanged = false
        val postWriteOptimalMaps = mutableListOf<Map3d>()
        var kfzwUmTable: MonitorTable? = null

        if (includeKfzwop && opState.kfzwopPair != null && opState.outputKfzwop != null) {
            if (opState.hasDualInjectionVariants && opState.med17ModeOutputs.isNotEmpty()) {
                val changedModes = opState.med17ModeOutputs.values.filter { (mDef, mOut) ->
                    val orig = findTableInBin(cal.tables, mDef)
                    orig != null && differsFromBin(mDef, mOut, orig)
                }
                for (pair in changedModes) {
                    addExplicit(pair)
                }
                if (changedModes.isNotEmpty()) {
                    kfzwopChangedLabels += if (changedModes.size > 1) {
                        "${workflow.nomenclature.kfzwopLabel} × ${changedModes.size}"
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
                    // One that only took KFMIOP's load axis is resampled with KFMIOP's other sharers and listed with
                    // them; the shared-axis plan writes it. Typed cells or axes make it a map written by name.
                    val onlyFollows = kfmiopWrite != null && opState.followsKfmiopAxis && opState.edits == null
                    if (!onlyFollows) addExplicit(written)
                    kfzwopChangedLabels += workflow.nomenclature.kfzwopLabel
                    postWriteOptimalMaps += written.second
                } else {
                    postWriteOptimalMaps += primaryCur
                }

                val switched = opState.switched
                if (switched != null && switched.output != null) {
                    switchedKfzwopWrite = switched.definition to switched.output!!
                    switchedKfzwopChanged = switched.changed || differsFromBin(switched.definition, switched.output!!, switched.original)
                    if (switchedKfzwopChanged) {
                        if (switched.changed || !movesWith(switched.definition, primaryDef)) addExplicit(switchedKfzwopWrite)
                        kfzwopChangedLabels += "KFZWOP2"
                        postWriteOptimalMaps += switchedKfzwopWrite.second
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

        if (includeKfzw) {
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
                        if (switched.changed || !movesWith(switched.definition, primaryDef)) addExplicit(switchedKfzwWrite)
                        kfzwChangedLabels += "KFZW2"
                        if (upwardExtrapolationWarning == null) {
                            upwardExtrapolationWarning = kfzwUpwardExtrapolationWarning(switched.source, switched.output!!, "KFZW2")
                        }
                    }
                }
            }
        }

        // Likewise a KFZWOP whose axes cannot be read, when nothing else is waiting to be written.
        if (refusal == null && includeKfzwop && opState.sourceAxesUnusable && explicitWrites.isEmpty()) {
            refusal = opState.writeOffReason
        }

        // A KFZW that cannot be worked out, or has no KFMIOP to take its load from, is not written and the band says why.
        if (refusal == null && includeKfzw && !zwState.useMultiSwitchMode && zwState.kfzwPair != null &&
            !zwState.canWriteSingle && (kfzwChangedLabels.isNotEmpty() || zwState.outputKfzw == null)
        ) {
            refusal = zwState.writeOffReason
        }

        // Point 1f: never silently overwrite one shared axis address with two different edited values.
        if (refusal == null && explicitWrites.size > 1) {
            refusal = findSharedAxisConflict(explicitWrites)
        }

        // Preview shared-axis siblings so Point 1e followers (KFMI_UM for resampled KFMIOP, KFZW_UM for resampled KFZWOP)
        // are counted and committed in the exact same batch.
        var previewPlan: SharedAxisWritePlan? = null
        if (explicitWrites.isNotEmpty() && refusal == null) {
            val checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit = { file, batch ->
                session.binWriter.checkBatch(file, batch)
            }
            val basePlan = try {
                SharedAxisWritePlanner.planBatchWithSiblings(
                    tableDefinitions = cal.definitionsInBin,
                    tables = cal.tables,
                    binFile = cal.binFile,
                    writes = explicitWrites,
                    checkBatch = checkBatch,
                )
            } catch (e: Exception) {
                refusal = e.message ?: e.javaClass.simpleName
                null
            }
            if (basePlan != null) {
                val withSwitchedOp = switchedKfzwopWrite?.let { basePlan.with(it, edited = switchedKfzwopChanged) } ?: basePlan
                val withSwitchedZw = switchedKfzwWrite?.let { withSwitchedOp.with(it, edited = switchedKfzwChanged) } ?: withSwitchedOp
                previewPlan = withSwitchedZw
                // A batch that cannot be built is still asked about: the confirmation lists the maps it would touch and
                // claims no resampling, and confirming it reports the refusal and writes nothing.
                val plannedBatch = runCatching { withSwitchedZw.buildBatch() }.getOrDefault(emptyList())

                // Point 1e: if KFMIOP was resampled as a shared-axis sibling, KFMI_UM follows post-write KFMIOP!
                if (caps.hasTorqueMonitor && !iopState.isScalar && kfmiUmTable == null && kfmiopWrite == null && iopState.kfmiopPair != null) {
                    val iopAddr = iopState.kfmiopPair.first.zAxis.address
                    val resampledIop = plannedBatch.firstOrNull { (d, _) -> d.zAxis.address == iopAddr }
                    if (resampledIop != null && differsFromBin(resampledIop.first, resampledIop.second, iopState.kfmiopPair.second)) {
                        val postWriteNorm = KfmiopAxisConvention.normalize(resampledIop.second, iopState.storedRpmOnX)
                        val checked = TorqueMonitor.check(postWriteNorm, cal.tables) { session.binWriter.encodableRange(it.zAxis)?.endInclusive }
                        kfmiUmTable = checked.firstOrNull { it.map == MonitorMap.KFMI_UM && it.changedCells > 0 }
                    }
                }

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
                            add(resampledOp?.second ?: opState.kfzwopPair.second)
                            opState.switched?.let { sw -> add(resampledSwOp?.second ?: sw.original) }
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
            logicalLabels += "MDNORM"
            logicalCount += 1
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
            listOfNotNull(opState.loadAxisNote, zwState.loadAxisNote).forEach(::add)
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
                    checkBatch = checkBatch,
                )
            }
            val withSwitchedOp = assembled.switchedKfzwopWrite?.let {
                basePlan.with(it, edited = assembled.switchedKfzwopChanged)
            } ?: basePlan
            assembled.switchedKfzwWrite?.let {
                withSwitchedOp.with(it, edited = assembled.switchedKfzwChanged)
            } ?: withSwitchedOp
        }

        val finalPlan = withSwitchedZw.copy(
            buildBatch = {
                val planned = withSwitchedZw.buildBatch()
                val withRef = assembled.torqueReference?.addTo(planned) ?: planned
                val combined = LinkedHashMap<Int, Pair<TableDefinition, Map3d>>()
                for (entry in withRef) combined[entry.first.zAxis.address] = entry
                for (md in assembled.mdnormWrites) combined[md.first.zAxis.address] = md
                assembled.kfmiUmTable?.let { combined[it.definition.zAxis.address] = it.definition to it.proposed }
                assembled.kfzwUmTable?.let { combined[it.definition.zAxis.address] = it.definition to it.proposed }
                combined.values.toList()
            }
        )

        val what = assembled.bandWhat(workflow.nomenclature.kfmiopLabel)
        val title = writeTarget.writeQuestion(what)
        val baseText = buildString {
            append("Are you sure you want to write ${assembled.logicalLabels.joinToString(", ")} to the binary?")
            assembled.torqueReference?.let { append(" $it") }
            if (assembled.mdnormWrites.isNotEmpty()) {
                val cur = kfmiop?.uiState?.value?.currentMdnormNm
                val tgt = kfmiop?.uiState?.value?.targetMdnormNm
                if (cur != null && tgt != null) {
                    append(" MDNORM updates from ${"%.0f".format(Locale.ROOT, cur)} Nm to ${"%.0f".format(Locale.ROOT, tgt)} Nm across ${assembled.mdnormWrites.size} synchronized address(es).")
                }
            }
            if (assembled.kfmiUmTable != null) {
                append(" KFMI_UM (${assembled.kfmiUmTable.changedCells} cell(s)) updates with ${workflow.nomenclature.kfmiopLabel}.")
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
            title = title,
            baseText = baseText,
            plan = finalPlan,
            otherAxisWarningText = assembled.otherAxisWarningText,
            upwardExtrapolationWarning = assembled.upwardExtrapolationWarning,
            atMaximumNotice = assembled.atMaximumNotice,
            otherDs1SwitchMapsCount = assembled.otherDs1SwitchMapsCount,
            untouchedNote = assembled.untouchedNote,
            isKnock = isKnock,
            writtenKfmiopSnapshot = iopSt?.writableKfmiop?.takeIf { assembled.kfmiopWrite != null }?.let { Map3d(it) },
            writtenKfmirlSnapshot = kfmirlSnapshot,
            isScalarKfmiop = iopSt?.isScalar ?: false,
        )
    }

    private fun shortKfzwSlotLabel(tableName: String): String {
        val m = Regex("""(Gasoline|Ethanol)\s+(\d+)""", RegexOption.IGNORE_CASE).find(tableName)
        return if (m != null) "KFZW ${m.groupValues[1]} ${m.groupValues[2]}" else tableName.trim().substringBefore(" (")
    }

    private fun formatKnockTargetLabels(targets: List<Pair<TableDefinition, Map3d>>): List<String> =
        targets.map { (def, _) ->
            when {
                def.tableName.contains("Gasoline", ignoreCase = true) ||
                    def.tableName.contains("Ethanol", ignoreCase = true) -> shortKfzwSlotLabel(def.tableName)
                else -> def.tableName.trim().substringBefore(" ")
            }
        }.distinct()

    private fun rebuild() {
        val cal = session.calibration.state.value
        val iopSt = kfmiop?.uiState?.value ?: KfmiopUiState()
        val opSt = kfzwop?.uiState?.value ?: KfzwopUiState()
        val zwSt = kfzw?.uiState?.value ?: KfzwUiState()

        val leading = buildList {
            add(TorqueTimingPill.KFMIOP)
            if (caps.hasKfmirl) add(TorqueTimingPill.KFMIRL)
            add(TorqueTimingPill.KFZWOP)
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
                refusal = assembled.refusal,
                atMaximumNotice = assembled.atMaximumNotice,
            )
        }

        val knockCandidates = kfzw?.knockWriteCandidates().orEmpty()
        val knockLabels = formatKnockTargetLabels(knockCandidates)
        val knockOverlays = buildList {
            zwSt.knockOverlay?.let { add(it) }
            zwSt.switched?.knock?.let { add(it) }
            addAll(zwSt.ds1KnockOverlays.values)
        }
        val largestKnockPull = knockOverlays
            .flatMap { ov -> ov.cells.flatMap { row -> row.asList() } }
            .maxOfOrNull { it.suggestedRetardDeg } ?: 0.0
        val affectedCells = knockOverlays.maxOfOrNull { it.affectedCellCount } ?: 0
        val knockNote = if (zwSt.switched != null && !zwSt.knockHasCamFactor && zwSt.knockIsRead) {
            "No fnwue in the logs: their knock counts for KFZW and KFZW2."
        } else null
        val knockSummary = KnockWriteSummary(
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
            canWrite = cal.binLoaded && knockCandidates.isNotEmpty() && affectedCells > 0,
            note = knockNote,
        )

        _uiState.update { prev ->
            prev.copy(
                activePill = effectivePill,
                viewMode = viewMode,
                visibleLeadingPills = leading,
                showTorqueMonitorPill = showMonitor,
                monitorTables = monitorTables,
                monitorHasMismatch = monitorHasMismatch,
                mapsRead = cal.tables.isNotEmpty(),
                activeMonitorMap = activeMonitorMap,
                kfmiopState = iopSt,
                kfzwopState = opSt,
                kfzwState = zwSt,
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
