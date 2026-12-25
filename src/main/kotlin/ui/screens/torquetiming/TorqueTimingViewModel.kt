package ui.screens.torquetiming

import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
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
import domain.port.CalibrationMapSlot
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
import ui.screens.kfmiop.KfmiopPendingWrite
import ui.screens.kfmiop.KfmiopUiState
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfzw.KfzwPendingWrite
import ui.screens.kfzw.KfzwUiState
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzw.kfzwUpwardExtrapolationWarning
import ui.screens.kfzw.otherAxisReaders
import ui.screens.kfzw.otherAxisWarning
import ui.screens.kfzwop.KfzwopPendingWrite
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
    val kfmiopFirstRefused: Boolean = false,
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
    val activePill: TorqueTimingPill = TorqueTimingPill.KFZWOP,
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
    val kfmiopFirstRefused: Boolean,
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
    private val supportsKnockLog = workflow.logs.supportsConsumer(ecu.api.EcuLogAdapter.LogConsumerId.KFZW_KNOCK)

    private var activePill: TorqueTimingPill = TorqueTimingPill.KFZWOP
    private var viewMode: TorqueTimingViewMode = TorqueTimingViewMode.TABLES
    private var activeMonitorMap: MonitorMap? = null
    private var lastAssembled: AssembledBatch? = null
    private var lastPending: TorqueTimingPendingWrite? = null
    private var lastPropagatedTargetLoad: Double? = null
    private var showKfmiopFirstRefusal: Boolean = false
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
        if (ownsChildren) {
            kfmiop?.attachedCoordinator = this
            kfzwop?.attachedCoordinator = this
            kfzw?.attachedCoordinator = this
        }
        rebuild()
        kfmiop?.let { vm ->
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                vm.uiState.collect { rebuild() }
            }
        }
        kfzwop?.let { vm ->
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                vm.uiState.collect { rebuild() }
            }
        }
        kfzw?.let { vm ->
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                vm.uiState.collect { rebuild() }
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
        if (!keep) propagateTargetLoadFromKfmiop()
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

    private fun propagateTargetLoadFromKfmiop() {
        val st = kfmiop?.uiState?.value ?: return
        if (st.keepKfmiop || st.kfmiopPair?.first?.kpAddressNote == true) return
        if (!st.userEditedTarget && !st.isScalar) return
        if (st.platformWriteBlockedReason != null) return
        val targetMaxLoad = if (st.isScalar) {
            val v = st.editedScalarValue.parseDecimalOrNull() ?: return
            if (abs(v - st.currentScalarValue) <= 1e-6) return
            v
        } else {
            val out = st.kfmiopResult?.outputKfmiop ?: return
            out.xAxis.lastOrNull() ?: return
        }
        if (lastPropagatedTargetLoad != null && abs(targetMaxLoad - lastPropagatedTargetLoad!!) <= 1e-6) return
        lastPropagatedTargetLoad = targetMaxLoad
        kfzwop?.applyTargetLoad(targetMaxLoad)
        kfzw?.applyTargetLoad(targetMaxLoad)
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
                    kfzw?.updateSingleXAxis(axis)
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
                    kfzwop?.updateXAxis(axis)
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

    // ── Unified write confirmation & single atomic batch commit ───────────

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        if (activePill == TorqueTimingPill.KNOCK) {
            requestKnockWrite(writeTarget)
            return
        }
        val assembled = assembleBatch(includeKfmiop = true, includeKfzwop = true, includeKfzw = true, forceIncludeUnchanged = false)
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

    fun dismissKfmiopFirstRefusal() {
        showKfmiopFirstRefusal = false
        _uiState.update { it.copy(showKfmiopFirstRefusal = false) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: lastPending ?: return null
        lastPending = null
        _uiState.update { it.copy(pendingWrite = null) }

        if (pending.kfmiopFirstRefused) {
            showKfmiopFirstRefusal = true
            kfzwop?.setShowKfmiopFirstRefusal(true)
            _uiState.update { it.copy(showKfmiopFirstRefusal = true) }
            return null
        }

        val outcome = try {
            val batch = pending.plan.buildBatch()
            if (batch.isEmpty()) return null
            session.binWriter.writeBatchToDraft(batch)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        writeOutcome = outcome
        lastPropagatedTargetLoad = null
        if (pending.writtenKfmiopSnapshot != null || pending.writtenKfmirlSnapshot != null || pending.isScalarKfmiop) {
            kfmiop?.recordWriteOutcome(
                outcome = outcome,
                writtenMapSnapshot = pending.writtenKfmiopSnapshot,
                writtenKfmirl = pending.writtenKfmirlSnapshot,
                isScalar = pending.isScalarKfmiop,
            )
        } else if (kfmiop?.uiState?.value?.pendingWrite != null) {
            kfmiop?.recordWriteOutcome(outcome)
        }
        if (pending.isKnock && outcome is BinWriteOutcome.Success) {
            kfzw?.applyKnockRetard()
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

    // ── Headless compatibility delegates for standalone sub-ViewModels ────

    internal fun requestKfmiopHeadlessWrite(writeTarget: WriteTarget) {
        val vm = kfmiop ?: return
        val state = vm.uiState.value
        if (!state.canWrite) return
        val assembled = assembleBatch(
            includeKfmiop = true,
            includeKfzwop = false,
            includeKfzw = false,
            forceIncludeUnchanged = true,
        )
        if (assembled.explicitWrites.isEmpty()) return
        val pending = buildPendingWrite(assembled, writeTarget, isKnock = false)
        lastPending = pending
        val maps = state.writtenMaps
        val title = writeTarget.writeQuestion((maps + listOfNotNull("MDNORM".takeIf { state.mdnormChanged })).joinToString(" + "))
        val question = "Are you sure you want to write ${maps.joinToString(" and ") { if (it == "Max Load Ceiling") "the max load ceiling" else it }}"
        val baseText = when {
            state.mdnormChanged ->
                "$question and update MDNORM from ${"%.0f".format(Locale.ROOT, state.currentMdnormNm)} Nm to " +
                    "${"%.0f".format(Locale.ROOT, state.targetMdnormNm)} Nm atomically to the binary?"
            else -> "$question to the binary?" + assembled.torqueReference?.let { " $it" }.orEmpty()
        }
        vm.setPendingWrite(
            KfmiopPendingWrite(
                title = title,
                baseText = baseText,
                plan = pending.plan,
                writtenMapSnapshot = pending.writtenKfmiopSnapshot,
                writtenKfmirl = pending.writtenKfmirlSnapshot,
                isScalar = state.isScalar,
            )
        )
    }

    internal fun confirmKfmiopHeadlessWrite(): BinWriteOutcome? {
        val vm = kfmiop ?: return null
        val state = vm.uiState.value
        val pending = state.pendingWrite ?: return null
        vm.setPendingWrite(null)
        if (state.writeRefusal != null) return null
        val outcome = try {
            val batch = pending.plan.buildBatch()
            session.binWriter.writeBatchToDraft(batch)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        vm.recordWriteOutcome(
            outcome = outcome,
            writtenMapSnapshot = pending.writtenMapSnapshot,
            writtenKfmirl = pending.writtenKfmirl,
            isScalar = pending.isScalar,
        )
        return outcome
    }

    internal fun requestKfzwopHeadlessWrite(writeTarget: WriteTarget) {
        val vm = kfzwop ?: return
        val state = vm.uiState.value
        if (state.kfzwopPair == null || state.outputKfzwop == null) return
        val assembled = assembleBatch(
            includeKfmiop = false,
            includeKfzwop = true,
            includeKfzw = false,
            forceIncludeUnchanged = true,
        )
        val pending = buildPendingWrite(assembled, writeTarget, isKnock = false)
        lastPending = pending
        vm.setPendingWrite(
            KfzwopPendingWrite(
                title = writeTarget.writeQuestion(state.writtenMaps),
                baseText = "Are you sure you want to write ${state.writtenMaps} to the binary?",
                plan = pending.plan,
                kfmiopFirstRefused = pending.kfmiopFirstRefused,
                untouched = "KFZWOP2".takeIf { state.switched?.changed == false && pending.plan.impacts.isEmpty() },
            )
        )
    }

    internal fun confirmKfzwopHeadlessWrite(): BinWriteOutcome? {
        val vm = kfzwop ?: return null
        val pending = vm.uiState.value.pendingWrite ?: return null
        vm.setPendingWrite(null)
        if (pending.kfmiopFirstRefused) {
            vm.setShowKfmiopFirstRefusal(true)
            return null
        }
        val outcome = try {
            session.binWriter.writeBatchToDraft(pending.plan.buildBatch())
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        vm.recordWriteOutcome(outcome)
        return outcome
    }

    internal fun requestKfzwSingleHeadlessWrite(writeTarget: WriteTarget) {
        val vm = kfzw ?: return
        val state = vm.uiState.value
        val tableDef = state.kfzwPair?.first ?: return
        val output = state.outputKfzw ?: return
        val cal = session.calibration.state.value
        val assembled = assembleBatch(
            includeKfmiop = false,
            includeKfzwop = false,
            includeKfzw = true,
            forceIncludeUnchanged = true,
            forceSingleKfzw = true,
        )
        val pending = buildPendingWrite(assembled, writeTarget, isKnock = false)
        lastPending = pending
        val otherDs1Count = if (state.isDs1MapSwitch && pending.plan.impacts.isEmpty()) {
            session.ecuModule.writeTargetPolicy
                .discoverTargets(ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, cal.tables)
                .allSwitchPairs.count { it.first.zAxis.address != tableDef.zAxis.address }
        } else 0
        vm.setPendingWrite(
            KfzwPendingWrite.SingleMap(
                title = writeTarget.writeQuestion(state.writtenMaps),
                baseText = "Are you sure you want to write ${state.writtenMaps} to the binary?",
                plan = pending.plan,
                otherDs1SwitchMapsCount = otherDs1Count,
                otherAxisWarningText = pending.otherAxisWarningText,
                untouched = "KFZW2".takeIf { state.switched?.changed == false && pending.plan.impacts.isEmpty() },
                upwardExtrapolationWarning = pending.upwardExtrapolationWarning,
            )
        )
    }

    internal fun requestKfzwSwitchHeadlessWrite(writeTarget: WriteTarget) {
        val vm = kfzw ?: return
        val state = vm.uiState.value
        if (!state.canWriteSwitch) return
        val assembled = assembleBatch(
            includeKfmiop = false,
            includeKfzwop = false,
            includeKfzw = true,
            forceIncludeUnchanged = true,
        )
        val pending = buildPendingWrite(assembled, writeTarget, isKnock = false)
        lastPending = pending
        val switchCount = vm.currentSwitchOutputs().size
        vm.setPendingWrite(
            KfzwPendingWrite.MultiSwitch(
                title = writeTarget.writeQuestion("KFZW Switch Maps"),
                baseText = "Write $switchCount switch map(s) to the binary?",
                plan = pending.plan,
                upwardExtrapolationWarning = pending.upwardExtrapolationWarning,
            )
        )
    }

    internal fun confirmKfzwHeadlessWrite(): BinWriteOutcome? {
        val vm = kfzw ?: return null
        val pending = vm.uiState.value.pendingWrite ?: return null
        vm.setPendingWrite(null)
        val outcome = try {
            session.binWriter.writeBatchToDraft(pending.plan.buildBatch())
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        vm.recordWriteOutcome(outcome)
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

    private fun assembleBatch(
        includeKfmiop: Boolean,
        includeKfzwop: Boolean,
        includeKfzw: Boolean,
        forceIncludeUnchanged: Boolean,
        forceSingleKfzw: Boolean = false,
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
            val iopChanged = !iopState.keepKfmiop && iopCandidate != null &&
                (forceIncludeUnchanged || differsFromBin(iopCandidate.first, iopCandidate.second, iopCurrent))
            val kfmirlCandidate = iopState.kfmirl.takeIf { caps.hasKfmirl && it.isWritten }?.let {
                it.pair!!.first to KfmiopAxisConvention.denormalize(it.output!!, it.storedRpmOnX)
            }
            val kfmirlCurrent = iopState.kfmirl.pair?.first?.let { findTableInBin(cal.tables, it) }
            val kfmirlChanged = kfmirlCandidate != null &&
                (forceIncludeUnchanged || (kfmirlCurrent != null && differsFromBin(kfmirlCandidate.first, kfmirlCandidate.second, kfmirlCurrent)))

            if (!iopState.keepKfmiop && (iopState.writeRefusal != null) && (iopState.userEditedTarget || iopState.mdnormChanged || iopState.isScalar || iopState.platformWriteBlockedReason != null)) {
                // Only surface KFMIOP refusal when the user is targeting KFMIOP or when the family blocks it on torque edit.
                if (iopState.userEditedTarget || iopState.mdnormChanged || (forceIncludeUnchanged && iopState.platformWriteBlockedReason != null)) {
                    refusal = iopState.writeRefusal
                }
            }

            if (iopChanged && iopCandidate != null) {
                kfmiopWrite = iopCandidate
                addExplicit(iopCandidate)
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
            } else if (physics.supportsMdnormScaling && !iopState.keepKfmiop && iopState.mdnormChanged && iopState.targetMdnormNm != null) {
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
        var kfmiopFirstRefused = false

        if (includeKfzwop && opState.kfzwopPair != null && opState.outputKfzwop != null) {
            if (opState.hasDualInjectionVariants && opState.med17ModeOutputs.isNotEmpty()) {
                val changedModes = opState.med17ModeOutputs.values.filter { (mDef, mOut) ->
                    val orig = findTableInBin(cal.tables, mDef)
                    forceIncludeUnchanged || (orig != null && differsFromBin(mDef, mOut, orig))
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
                val primaryChanged = forceIncludeUnchanged || differsFromBin(primaryDef, primaryOut, primaryCur)
                if (primaryChanged) {
                    addExplicit(primaryDef to primaryOut)
                    kfzwopChangedLabels += workflow.nomenclature.kfzwopLabel
                    postWriteOptimalMaps += primaryOut
                } else {
                    postWriteOptimalMaps += primaryCur
                }

                val switched = opState.switched
                if (switched != null && switched.output != null) {
                    switchedKfzwopWrite = switched.definition to switched.output!!
                    switchedKfzwopChanged = switched.changed || differsFromBin(switched.definition, switched.output!!, switched.original)
                    if (switchedKfzwopChanged) {
                        addExplicit(switchedKfzwopWrite)
                        kfzwopChangedLabels += "KFZWOP2"
                        postWriteOptimalMaps += switched.output!!
                    } else {
                        postWriteOptimalMaps += switched.original
                    }
                }

                // KFMIOP-first guard: satisfied automatically when KFMIOP is in the batch!
                if (primaryChanged && kfmiopWrite == null) {
                    val impacts = SharedAxisQuery.affectedTables(cal.definitionsInBin, primaryDef, primaryOut, primaryCur)
                    val kfmiopMap = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
                    if (kfmiopMap != null && impacts.any { kfmiopMap.first.tableName in it.affectedTables }) {
                        val calcX = kfmiop?.uiState?.value?.kfmiopResult?.outputKfmiop?.xAxis ?: opState.kfmiopSyncXAxis
                        val calcY = kfmiop?.uiState?.value?.editedYAxis?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: opState.kfmiopSyncYAxis
                        kfmiopFirstRefused = KfzwopUiMapper.kfmiopAxisChangePending(
                            kfmiop = kfmiopMap,
                            platform = platform,
                            calculatedLoadAxis = calcX,
                            calculatedRpmAxis = calcY,
                            encodableRange = { axis -> session.binWriter.encodableRange(axis) },
                        )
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
            if (!forceSingleKfzw && zwState.useMultiSwitchMode && zwState.switchOutputs.isNotEmpty()) {
                val changedSlots = zwState.switchOutputs.entries.filter { (_, pair) ->
                    val orig = findTableInBin(cal.tables, pair.first)
                    forceIncludeUnchanged || (orig != null && differsFromBin(pair.first, pair.second, orig))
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
                val primaryChanged = forceIncludeUnchanged || differsFromBin(primaryDef, primaryOut, primaryCur)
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
                        addExplicit(switchedKfzwWrite)
                        kfzwChangedLabels += "KFZW2"
                        if (upwardExtrapolationWarning == null) {
                            upwardExtrapolationWarning = kfzwUpwardExtrapolationWarning(switched.source, switched.output!!, "KFZW2")
                        }
                    }
                }
            }
        }

        // ME7 KFZW_UM follows post-write KFZWOP / KFZWOP2 when either changed.
        if (caps.hasTorqueMonitor && kfzwopChangedLabels.isNotEmpty() && postWriteOptimalMaps.isNotEmpty()) {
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
            kfmiopFirstRefused = kfmiopFirstRefused,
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
        val basePlan = when {
            assembled.explicitWrites.isEmpty() -> SharedAxisWritePlan(
                impacts = emptyList(),
                listEntries = emptyList(),
                listedMapsResampled = false,
                buildBatch = { emptyList() },
            )
            assembled.kfmiopFirstRefused && assembled.explicitWrites.size == 1 ->
                SharedAxisWritePlanner.planSingleWithSiblings(
                    tableDefinitions = cal.definitionsInBin,
                    tables = cal.tables,
                    binFile = cal.binFile,
                    primary = assembled.explicitWrites.single(),
                    currentPrimary = findTableInBin(cal.tables, assembled.explicitWrites.single().first),
                    refuseResampleClaim = true,
                    checkBatch = checkBatch,
                )
            else -> SharedAxisWritePlanner.planBatchWithSiblings(
                tableDefinitions = cal.definitionsInBin,
                tables = cal.tables,
                binFile = cal.binFile,
                writes = assembled.explicitWrites,
                checkBatch = checkBatch,
            )
        }

        // Let calculated cam-switched timing maps replace any generic resampled sibling copy.
        val withSwitchedOp = assembled.switchedKfzwopWrite?.let {
            basePlan.with(it, edited = assembled.switchedKfzwopChanged)
        } ?: basePlan
        val withSwitchedZw = assembled.switchedKfzwWrite?.let {
            withSwitchedOp.with(it, edited = assembled.switchedKfzwChanged)
        } ?: withSwitchedOp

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
            kfmiopFirstRefused = assembled.kfmiopFirstRefused,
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
            activePill == TorqueTimingPill.TORQUE_MONITOR && !showMonitor -> TorqueTimingPill.KFZWOP
            activePill != TorqueTimingPill.TORQUE_MONITOR && activePill !in leading -> TorqueTimingPill.KFZWOP
            else -> activePill
        }
        activePill = effectivePill

        val assembled = if (cal.binLoaded) {
            assembleBatch(includeKfmiop = true, includeKfzwop = true, includeKfzw = true, forceIncludeUnchanged = false)
        } else {
            null
        }
        lastAssembled = assembled

        val batchSummary = if (assembled == null) {
            PendingBatchSummary(
                title = workflow.nomenclature.kfmiopLabel,
                what = workflow.nomenclature.kfmiopLabel,
                canWrite = false,
                refusal = "Load a BIN file to write.",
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
