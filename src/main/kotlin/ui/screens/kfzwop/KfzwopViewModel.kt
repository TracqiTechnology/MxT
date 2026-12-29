package ui.screens.kfzwop

import data.writer.SharedAxisBatch
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.AxisRescaler
import domain.math.CellEdits
import domain.math.RescaleAxis
import domain.math.SharedAxisResample
import domain.math.map.Map3d
import domain.math.map.snappedTo
import domain.math.with
import domain.model.kfzw.CamTiming
import domain.model.me7.MonitorMap
import domain.model.me7.MonitorTable
import domain.model.me7.TorqueMonitor
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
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
import ui.screens.kfmiop.KfmiopAxisConvention
import ui.screens.kfzw.KfzwUiMapper
import ui.screens.kfzw.loadAxisLeftOut
import ui.screens.kfzw.SwitchedTiming
import ui.screens.kfzw.withStoredZ
import ui.screens.kfzw.timingMapsWritten
import java.io.Closeable
import kotlin.math.abs

/**
 * Immutable UI state rendered by [KfzwopScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `BinParser`, `BinWriter`, `KfzwopPreferences`, `KfmiopPreferences`,
 * `SharedAxisPreferences`, `BinFilePreferences`, or `EcuPlatformPreference`.
 */
data class KfzwopUiState(
    /** Why KFZWOP is not stretched to the target load typed on the page. */
    val loadAxisNote: String? = null,
    val hasDualInjectionVariants: Boolean = false,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val kfzwopPair: Pair<TableDefinition, Map3d>? = null,
    val kfmiopPair: Pair<TableDefinition, Map3d>? = null,
    val med17Variants: List<Pair<String, TableDefinition?>> = emptyList(),
    /** Original BIN maps for all resolved MED17 mode tables (`Native`, `GDI`, `PFI`, `GDI+PFI`). */
    val med17ModeOriginals: Map<String, Pair<TableDefinition, Map3d>> = emptyMap(),
    /** Rescaled output maps for all resolved MED17 mode tables (`Native`, `GDI`, `PFI`, `GDI+PFI`). */
    val med17ModeOutputs: Map<String, Pair<TableDefinition, Map3d>> = emptyMap(),
    /** Currently active MED17 mode label when `hasDualInjectionVariants` is true. */
    val activeMed17Mode: String = "Native",
    /** Optional target max load pushed by the unified Torque & Timing coordinator (used to rescale all 4 MED17 modes). */
    val coordinatorTargetMaxLoad: Double? = null,
    /** An axis here is KFMIOP's recalculated one, in storage both read. */
    val followsKfmiopAxis: Boolean = false,
    /** How many cells lie past the file's axes, and how each direction was filled. */
    val pastAxisNotice: String? = null,
    val editedXAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    /** The map that is put on the axes above: the file's, or one that was pasted. */
    val source: Map3d? = null,
    /** [source] on the axes above, and what the user typed into it. */
    val calculated: Map3d? = null,
    val edits: CellEdits? = null,
    val sourceAxesUnusable: Boolean = false,
    val rescaleResult: AxisRescaler.RescaleResult? = null,
    val outputKfzwop: Map3d? = null,
    val kfmiopSyncYAxis: Array<Double>? = null,
    val kfmiopSyncXAxis: Array<Double>? = null,
    val syncRefusal: String? = null,
    val canWrite: Boolean = false,
    val switched: SwitchedTiming? = null,
    val showSwitched: Boolean = false,
    val writeOutcome: BinWriteOutcome? = null,
    /** KFZW_UM, the monitor's own optimal timing, beside what fits the maps in the file. */
    val monitor: MonitorTable? = null,
    val monitorOutcomes: Map<MonitorMap, BinWriteOutcome> = emptyMap()
) {
    val kfzwopMapConfigured: Boolean get() = kfzwopPair != null
    /** What is missing for the write, whether or not a draft is open for it. */
    val writeOffReason: String? get() = when {
        canWrite -> null
        sourceAxesUnusable -> "Nothing can be calculated: this KFZWOP map's axes are not strictly increasing."
        !binLoaded -> "Load a BIN file to write."
        !kfzwopMapConfigured -> "Select the KFZWOP map definition."
        else -> "An axis is not valid."
    }
    val kfzwopMapName: String? get() = kfzwopPair?.first?.tableName
    val originalKfzwop: Map3d? get() = kfzwopPair?.second
    val stretchLoadAxis: Boolean get() = !hasDualInjectionVariants

    // The page shows one of the two maps at a time.
    private val shownSwitched: SwitchedTiming? get() = switched.takeIf { showSwitched }
    val shownName: String get() = if (shownSwitched != null) "KFZWOP2" else "KFZWOP"
    val shownOriginal: Map3d? get() = shownSwitched?.original ?: originalKfzwop
    val shownIsEdited: Boolean get() = shownSwitched?.changed ?: (edits != null || source != originalKfzwop)
    val shownOutput: Map3d? get() = shownSwitched.let { if (it != null) it.output else outputKfzwop }
    val writtenMaps: String get() = timingMapsWritten("KFZWOP", originalKfzwop, outputKfzwop, switched)
}

/**
 * Pure domain-to-UI math, variant discovery, and shared-axis ordering helpers for [KfzwopViewModel].
 */
object KfzwopUiMapper {

    /** The map's own breakpoints, as [SharedAxisResample] needs them: both axes strictly rising when it has rows. */
    fun canResampleFrom(map: Map3d): Boolean {
        fun rises(axis: Array<Double>) =
            axis.all { it.isFinite() } && (1 until axis.size).all { axis[it] > axis[it - 1] }
        return map.yAxis.isEmpty() || (rises(map.xAxis) && rises(map.yAxis))
    }

    /** [source] on new breakpoints as a sharer of that axis storage is written ([SharedAxisBatch.fill]). */
    fun filled(source: Map3d, x: Array<Double>, y: Array<Double>?): AxisRescaler.RescaleResult {
        val map = SharedAxisBatch.fill(source, x, y?.takeIf { source.yAxis.isNotEmpty() })
        fun past(value: Double, axis: Array<Double>) = axis.isNotEmpty() && (value < axis.first() - 1e-9 || value > axis.last() + 1e-9)
        val cells = Array(map.yAxis.size) { r -> BooleanArray(map.xAxis.size) { c -> past(map.xAxis[c], source.xAxis) || past(map.yAxis[r], source.yAxis) } }
        val count = cells.sumOf { row -> row.count { it } }
        return AxisRescaler.RescaleResult(map, cells, count, map.xAxis.size * map.yAxis.size - count, map.xAxis.size * map.yAxis.size)
    }

    /** Resolve MED17's 4 mode-specific optimal ignition variants (Native, GDI, PFI, GDI+PFI). */
    fun resolveMed17Variants(
        tables: List<Pair<TableDefinition, Map3d>>,
        hasDualInjection: Boolean
    ): List<Pair<String, TableDefinition?>> {
        if (!hasDualInjection) return emptyList()
        fun resolveVariant(descToken: String, nameHint: String): TableDefinition? =
            tables.firstOrNull { (def, _) ->
                def.tableName.equals(descToken, ignoreCase = true) ||
                    def.tableName.endsWith(".$descToken", ignoreCase = true) ||
                    def.tableDescription.contains(descToken, ignoreCase = true)
            }?.first ?: tables.firstOrNull { (def, _) ->
                def.tableName.equals(nameHint, ignoreCase = true)
            }?.first
        return listOf(
            "Native" to resolveVariant("TrqMod_agOpt_GM", "Opt model ref ignition"),
            "GDI" to resolveVariant("TrqMod_agOptGDI_GM", "Opt model ref ignition BDE op"),
            "PFI" to resolveVariant("TrqMod_agOptPFI_GM", "Opt model ref ignition SRE op"),
            "GDI+PFI" to resolveVariant("TrqMod_agOptGDIPFI_GM", "Opt model ref ignition BDE must be able to SRE")
        )
    }

    /**
     * True when the KFMIOP screen holds a recalculated load or RPM axis that the BIN
     * does not have yet (differs by at least one raw encode step).
     */
    fun kfmiopAxisChangePending(
        kfmiop: Pair<TableDefinition, Map3d>,
        platform: EcuPlatform,
        calculatedLoadAxis: Array<Double>?,
        calculatedRpmAxis: Array<Double>?,
        encodableRange: (AxisDefinition) -> ClosedFloatingPointRange<Double>?
    ): Boolean {
        val (def, parsed) = kfmiop
        val rpmOnX = KfmiopAxisConvention.storedRpmOnX(def, platform)
        fun encodeStep(axis: AxisDefinition): Double {
            val range = encodableRange(axis) ?: return 0.0
            val counts = if (axis.sizeBits >= 32) 4_294_967_295.0 else ((1L shl axis.sizeBits) - 1).toDouble()
            return (range.endInclusive - range.start) / counts
        }
        fun differs(axisDef: AxisDefinition?, calculated: Array<Double>?, current: Array<Double>): Boolean {
            if (calculated == null || calculated.isEmpty()) return false
            if (calculated.size != current.size) return true
            val step = axisDef?.let { encodeStep(it) } ?: 0.0
            return calculated.indices.any { abs(calculated[it] - current[it]) >= maxOf(step, 1e-9) }
        }
        return differs(if (rpmOnX) def.yAxis else def.xAxis, calculatedLoadAxis, if (rpmOnX) parsed.yAxis else parsed.xAxis) ||
            differs(if (rpmOnX) def.xAxis else def.yAxis, calculatedRpmAxis, if (rpmOnX) parsed.xAxis else parsed.yAxis)
    }
}

/**
 * Presentation ViewModel for KFZWOP optimal ignition rescaling, MED17 4-mode variant switching,
 * shared-axis sibling resampling, and KFMIOP-first ordering guard — scoped to [CarSession].
 */
class KfzwopViewModel(
    private val session: CarSession
) : Closeable {
    /**
     * One lock for the Torque & Timing view models of a car. Each rebuild emits while it holds the lock, and the page's
     * collectors then call into the other view model on the same thread: with a lock each, two threads can hang.
     */
    private val pageLock: Any = session.sharedAxes

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val platform = session.context.family
    private val hasDualInjectionVariants = session.ecuModule.workflow.capabilities.hasDualInjection
    private val monitorsTorque = session.ecuModule.workflow.capabilities.hasTorqueMonitor
    private val camSwitches = session.ecuModule.workflow.capabilities.hasCamSwitchedTiming

    private val _uiState = MutableStateFlow(
        KfzwopUiState(hasDualInjectionVariants = hasDualInjectionVariants)
    )
    val uiState: StateFlow<KfzwopUiState> = _uiState.asStateFlow()

    private var lastKfzwopPair: Pair<TableDefinition, Map3d>? = null
    private var kfmiopSyncYAxis: Array<Double>? = null
    private var kfmiopSyncXAxis: Array<Double>? = null
    private var coordinatorTargetMaxLoad: Double? = null
    private var propagatedFromKfmiopX: Boolean = false
    /** The load axis here was typed, pasted or taken from KFMIOP by hand: see [dropLeftoverLoadAxis]. */
    private var loadAxisTyped = false
    /** The rpm axis here was typed or pasted. */
    private var rpmAxisTyped = false
    private var followsLoad = false
    private var followsRpm = false
    /** What KFMIOP last passed: the same again leaves an axis typed here since as it is. */
    private var passedLoad: Array<Double>? = null
    private var passedRpm: Array<Double>? = null
    /** The load axis here is one the map only shares: it is filled as the write fills a sharer, not extrapolated. */
    private var loadHeld = false
    private var rpmAxisFromKfmiop: Boolean = false
    private var activeMed17Mode: String = "Native"
    private var med17ModeEdits: Map<String, CellEdits> = emptyMap()
    /** Pasted maps kept per MED17 injection mode across mode switches (#447). */
    private var med17ModeSources: Map<String, Map3d> = emptyMap()
    /** Each mode's map as the file held it when it was last read: what was typed belongs to that one. */
    private var med17ModeFileMaps: Map<String, Pair<TableDefinition, Map3d>> = emptyMap()

    init {
        rebuildState()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.sharedAxes.kfmiopEditedYAxis.collect { axis ->
                kfmiopSyncYAxis = axis
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.sharedAxes.kfmiopEditedXAxis.collect { axis ->
                kfmiopSyncXAxis = axis
                rebuildState()
            }
        }
    }

    fun selectKfzwopMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFZWOP, definition)
    }

    /** Switches the active MED17 mode tab (`Native`, `GDI`, `PFI`, `GDI+PFI`) and selects its definition. */
    fun selectMed17Mode(mode: String, definition: TableDefinition) {
        activeMed17Mode = mode
        session.calibration.selectMap(CalibrationMapSlot.KFZWOP, definition)
        rebuildState()
    }

    /** Propagates a unified Target load ceiling from [TorqueTimingViewModel] onto KFZWOP (+ KFZWOP2 / MED17 4 modes). */
    internal fun applyTargetLoad(targetMaxLoad: Double?) {
        val asked = targetMaxLoad?.takeIf { it.isFinite() && it > 0.0 }
        val leftOut = asked?.takeIf { !followsLoad }?.let { session.binWriter.loadAxisLeftOut(_uiState.value.kfzwopPair?.first, it) }
        _uiState.update { it.copy(loadAxisNote = leftOut) }
        val nextTarget = asked.takeIf { leftOut == null }
        // A write puts the new file here from its own thread. The file's axis is read and used under the rebuild's lock,
        // or the old file's goes back over it and the next write carries this map on it.
        synchronized(pageLock) {
            val native = _uiState.value.originalKfzwop?.xAxis
            if (nextTarget == null) {
                val nativeRpm = _uiState.value.originalKfzwop?.yAxis
                if (rpmAxisFromKfmiop && nativeRpm != null) {
                    rpmAxisFromKfmiop = false
                    rebuildState { it.copy(editedYAxis = arrayOf(nativeRpm.copyOf())) }
                }
                if (!propagatedFromKfmiopX && coordinatorTargetMaxLoad == null) return
                // A load axis typed or pasted since the target stays.
                val taken = propagatedFromKfmiopX
                coordinatorTargetMaxLoad = null
                propagatedFromKfmiopX = false
                if (taken && native != null && !followsLoad) {
                    rebuildState { it.copy(editedXAxis = arrayOf(native.copyOf())) }
                } else {
                    rebuildState()
                }
                return
            }
            coordinatorTargetMaxLoad = nextTarget
            propagatedFromKfmiopX = true
            loadAxisTyped = false
            if (!followsLoad && native != null && native.size >= 2 && native.last() > native.first() && nextTarget > native.first()) {
                val next = RescaleAxis.rescaleAxis(native, nextTarget)
                loadHeld = false
                rebuildState { it.copy(editedXAxis = arrayOf(next)) }
            } else {
                rebuildState()
            }
        }
    }

    /**
     * Takes KFMIOP's recalculated breakpoints where this map reads the same axis storage, and gives them up where [load] or
     * [rpm] (storage address to breakpoints) no longer names it. Called before [applyTargetLoad], which moves only an
     * axis of the map's own.
     */
    internal fun followKfmiopAxes(load: Pair<Int, Array<Double>>?, rpm: Pair<Int, Array<Double>>?) {
        val state = _uiState.value
        val definition = state.kfzwopPair?.first
        val native = state.originalKfzwop ?: return
        val newLoad = load?.takeIf { it.first != 0 && definition?.xAxis?.address == it.first && native.xAxis.size == it.second.size }?.second
        val newRpm = rpm?.takeIf { it.first != 0 && definition?.yAxis?.address == it.first && native.yAxis.size == it.second.size }?.second
        val loadMoved = !newLoad.contentEquals(passedLoad)
        val rpmMoved = !newRpm.contentEquals(passedRpm)
        if (!loadMoved && !rpmMoved) return
        passedLoad = newLoad
        passedRpm = newRpm
        synchronized(pageLock) {
            val file = _uiState.value.originalKfzwop ?: return
            val x = if (loadMoved) newLoad ?: file.xAxis.takeIf { followsLoad } else null
            val y = if (rpmMoved) newRpm ?: file.yAxis.takeIf { followsRpm } else null
            if (loadMoved) {
                if (newLoad != null) loadAxisTyped = false
                followsLoad = newLoad != null
                loadHeld = followsLoad
            }
            if (rpmMoved) {
                if (newRpm != null) rpmAxisTyped = false
                followsRpm = newRpm != null
            }
            rebuildState {
                it.copy(
                    editedXAxis = x?.let { axis -> arrayOf(axis.copyOf()) } ?: it.editedXAxis,
                    editedYAxis = y?.let { axis -> arrayOf(axis.copyOf()) } ?: it.editedYAxis,
                    writeOutcome = null,
                )
            }
        }
    }

    /**
     * A load axis that nobody typed here, while KFMIOP brings none into the write, is left over from a target since taken
     * back: the map stands on the file's again, and nothing of the axis is written.
     */
    internal fun dropLeftoverLoadAxis() {
        synchronized(pageLock) {
            if (loadAxisTyped) return
            val state = _uiState.value
            val file = state.originalKfzwop?.xAxis ?: return
            val edited = state.editedXAxis.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return
            if (edited.contentEquals(file)) return
            coordinatorTargetMaxLoad = null
            propagatedFromKfmiopX = false
            followsLoad = false
            loadHeld = false
            passedLoad = null
            rebuildState { s -> s.originalKfzwop?.let { s.copy(editedXAxis = arrayOf(it.xAxis.copyOf())) } ?: s }
        }
    }

    /** [sharedOnly]: the breakpoints were typed on another map of the same storage. */
    fun updateXAxis(newData: Array<Array<Double>>, sharedOnly: Boolean = false) {
        propagatedFromKfmiopX = false
        loadAxisTyped = true
        followsLoad = false
        loadHeld = sharedOnly
        rebuildState { it.copy(editedXAxis = newData, writeOutcome = null) }
    }

    fun updateYAxis(newData: Array<Array<Double>>) {
        rpmAxisFromKfmiop = false
        rpmAxisTyped = true
        followsRpm = false
        rebuildState { it.copy(editedYAxis = newData, writeOutcome = null) }
    }

    /** Takes the cells the user typed into the calculated table that is shown. */
    fun updateCalculated(typed: Map3d) {
        rebuildState { state ->
            val switched = state.switched
            if (state.showSwitched && switched != null) {
                state.copy(switched = switched.withCells(typed), writeOutcome = null)
            } else {
                val nextEdits = state.calculated?.let { calc ->
                    val current = calc.with(state.edits)
                    val shown = state.outputKfzwop ?: current
                    CellEdits.betweenDisplayed(calc, current, shown, typed)
                }
                if (state.hasDualInjectionVariants) {
                    med17ModeEdits = if (nextEdits == null) med17ModeEdits - state.activeMed17Mode
                    else med17ModeEdits + (state.activeMed17Mode to nextEdits)
                }
                state.copy(edits = nextEdits, writeOutcome = null)
            }
        }
    }

    /** Takes back what was typed or pasted into the table that is shown; the axes stay. */
    fun resetShown() {
        rebuildState { state ->
            if (state.hasDualInjectionVariants && !state.showSwitched) {
                med17ModeEdits = med17ModeEdits - state.activeMed17Mode
                med17ModeSources = med17ModeSources - state.activeMed17Mode
            }
            state.shownOriginal?.let { state.withShown(Map3d(it)).copy(writeOutcome = null) } ?: state
        }
    }

    /** Shows KFZWOP2, the map for the switched cam, in the place of KFZWOP. */
    fun showSwitched(show: Boolean) {
        rebuildState { it.copy(showSwitched = show) }
    }

    private fun KfzwopUiState.withShown(map: Map3d): KfzwopUiState =
        if (showSwitched && switched != null) copy(switched = switched.copy(source = map, edits = null)) else copy(source = map, edits = null)

    fun applySyncYAxis(syncAxis: Array<Double>) {
        rpmAxisFromKfmiop = true
        rebuildState { it.copy(editedYAxis = arrayOf(syncAxis.copyOf())) }
    }

    fun applySyncXAxis(syncAxis: Array<Double>) {
        synchronized(pageLock) {
            val native = _uiState.value.originalKfzwop?.xAxis
            val nextAxis: Array<Double>? = when {
                native == null || syncAxis.size == native.size -> syncAxis.copyOf()
                !hasDualInjectionVariants && syncAxis.isNotEmpty() && native.size >= 2 &&
                    native.last() > native.first() && syncAxis.last().isFinite() && syncAxis.last() > native.first() ->
                    RescaleAxis.rescaleAxis(native, syncAxis.last())
                else -> null
            }
            if (nextAxis != null) {
                // Ticking Keep or resetting the target takes it back, as it does an axis that followed by itself.
                propagatedFromKfmiopX = true
                loadAxisTyped = true
                rebuildState { it.copy(editedXAxis = arrayOf(nextAxis)) }
            }
        }
    }

    /** Paste an external map onto KFZWOP, snapping breakpoints to the BIN's table dimensions. */
    fun pasteMap(pasted: Map3d): String? {
        val base = _uiState.value.shownOriginal
        return when {
            base == null -> "No KFZWOP map is loaded"
            pasted.yAxis.size != base.yAxis.size || pasted.xAxis.size != base.xAxis.size ->
                "Pasted map is ${pasted.yAxis.size}×${pasted.xAxis.size} (rows × columns) but the ${_uiState.value.shownName} in the BIN is " +
                    "${base.yAxis.size}×${base.xAxis.size}; rescale it to the same number of breakpoints first"
            else -> {
                val snapped = pasted.snappedTo(base)
                propagatedFromKfmiopX = false
                loadAxisTyped = true
                rpmAxisFromKfmiop = false
                rpmAxisTyped = true
                rebuildState {
                    if (it.hasDualInjectionVariants && !it.showSwitched) {
                        med17ModeSources = med17ModeSources + (it.activeMed17Mode to snapped)
                        med17ModeEdits = med17ModeEdits - it.activeMed17Mode
                    }
                    it.withShown(snapped).copy(
                        editedXAxis = arrayOf(snapped.xAxis.copyOf()),
                        editedYAxis = arrayOf(snapped.yAxis.copyOf()),
                        writeOutcome = null
                    )
                }
                null
            }
        }
    }

    internal fun recordWriteOutcome(outcome: BinWriteOutcome?) {
        if (outcome is BinWriteOutcome.Success) {
            propagatedFromKfmiopX = false
            coordinatorTargetMaxLoad = null
        }
        _uiState.update { it.copy(writeOutcome = outcome) }
    }

    internal fun recordMonitorOutcome(map: MonitorMap, outcome: BinWriteOutcome) {
        _uiState.update { it.copy(monitorOutcomes = it.monitorOutcomes + (map to outcome)) }
    }

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun clearSuccessMonitorOutcome(map: MonitorMap) {
        _uiState.update { if (it.monitorOutcomes[map] is BinWriteOutcome.Success) it.copy(monitorOutcomes = it.monitorOutcomes - map) else it }
    }

    private fun rebuildState(mutate: (KfzwopUiState) -> KfzwopUiState = { it }) {
        synchronized(pageLock) { rebuildStateLocked(mutate) }
    }

    private fun rebuildStateLocked(mutate: (KfzwopUiState) -> KfzwopUiState) {
        val cal: CalibrationState = session.calibration.state.value
        val kfzwopPair = session.calibration.findMap(CalibrationMapSlot.KFZWOP)
        val kfmiopPair = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val inputKfzwop = kfzwopPair?.second
        val switchedPair = if (camSwitches) CamTiming.switched(kfzwopPair, cal.tables) else null
        val monitor = if (monitorsTorque) TorqueMonitor.timing(listOfNotNull(inputKfzwop, switchedPair?.second), cal.tables) else null
        val med17Variants = KfzwopUiMapper.resolveMed17Variants(cal.tables, hasDualInjectionVariants)
        // Another map with the same values is another map: what was typed stays with the one it was typed for.
        val inputChanged = kfzwopPair != lastKfzwopPair
        val prevFile = lastKfzwopPair?.first?.zAxis?.address
        if (inputChanged && prevFile != null && !hasDualInjectionVariants) {
            med17ModeEdits = emptyMap()
            med17ModeSources = emptyMap()
        }
        lastKfzwopPair = kfzwopPair
        val resolvedModeLabel = if (hasDualInjectionVariants && kfzwopPair != null) {
            med17Variants.firstOrNull { (_, d) ->
                d != null && d.zAxis.address == kfzwopPair.first.zAxis.address
            }?.first ?: activeMed17Mode
        } else activeMed17Mode
        activeMed17Mode = resolvedModeLabel

        val med17ModeOriginals = if (hasDualInjectionVariants) {
            buildMap {
                for ((modeLabel, def) in med17Variants) {
                    if (def != null) {
                        val map = cal.tables.firstOrNull { (d, _) -> d.zAxis.address == def.zAxis.address && d.tableName == def.tableName }?.second
                            ?: cal.tables.firstOrNull { (d, _) -> d.zAxis.address == def.zAxis.address }?.second
                        if (map != null) put(modeLabel, def to map)
                    }
                }
            }
        } else emptyMap()
        // Another MED17 mode of the file as it was read: an axis typed, pasted or synced here holds for every mode.
        val modeSwitched = inputChanged && prevFile != null && kfzwopPair != null && prevFile != kfzwopPair.first.zAxis.address &&
            med17ModeOriginals.values.any { it.first.zAxis.address == kfzwopPair.first.zAxis.address } &&
            med17ModeOriginals.all { med17ModeFileMaps[it.key] == it.value }
        // A map read anew is on its own axes until KFMIOP's are passed to it again.
        if (inputChanged) {
            if (!modeSwitched) {
                loadAxisTyped = false
                rpmAxisTyped = false
                loadHeld = false
            }
            followsLoad = false
            followsRpm = false
            passedLoad = null
            passedRpm = null
        }
        // A file that is still being read has no maps yet, and takes nothing away.
        fun modeUnchanged(mode: String): Boolean {
            val now = med17ModeOriginals[mode]
            val typedFor = med17ModeFileMaps[mode]
            return now == null || typedFor == null || now == typedFor
        }
        med17ModeEdits = med17ModeEdits.filterKeys(::modeUnchanged)
        med17ModeSources = med17ModeSources.filterKeys(::modeUnchanged)
        med17ModeFileMaps = med17ModeFileMaps + med17ModeOriginals

        val sourceAxesUnusable = inputKfzwop != null && !KfzwopUiMapper.canResampleFrom(inputKfzwop)
        val syncRefusal = if (kfmiopPair?.first?.kpAddressNote == true) {
            "Not applied: MxT reads this KP's KFMIOP only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
        } else null

        _uiState.update { prev ->
            val state = mutate(prev)

            val source = if (inputChanged) {
                if (hasDualInjectionVariants) {
                    (med17ModeSources[resolvedModeLabel] ?: inputKfzwop)?.let { Map3d(it) }
                } else inputKfzwop?.let { Map3d(it) }
            } else state.source

            val keepX = modeSwitched && (loadAxisTyped || propagatedFromKfmiopX) &&
                state.editedXAxis.firstOrNull()?.size == source?.xAxis?.size
            val keepY = modeSwitched && (rpmAxisTyped || rpmAxisFromKfmiop) &&
                state.editedYAxis.firstOrNull()?.size == source?.yAxis?.size

            val editedXAxis = if (inputChanged && !keepX) {
                if (source != null) arrayOf(source.xAxis.copyOf()) else arrayOf(emptyArray())
            } else state.editedXAxis

            val editedYAxis = if (inputChanged && !keepY) {
                if (source != null && source.yAxis.isNotEmpty()) arrayOf(source.yAxis.copyOf())
                else arrayOf(emptyArray())
            } else state.editedYAxis

            val edits = if (inputChanged) (if (hasDualInjectionVariants) med17ModeEdits[resolvedModeLabel] else null) else state.edits

            // A map on axis storage it shares is filled as the write fills every sharer (#136): linear inside the old
            // range, the edge held past it. That is one that took KFMIOP's breakpoints, or one that only shares the axis
            // whose breakpoints were typed here. The map whose own axis was typed or follows the target is calculated.
            val loadStorage = kfzwopPair?.first?.xAxis?.address?.takeIf { it != 0 }
            fun resample(input: Map3d, x: Array<Double>, y: Array<Double>?, held: Boolean): AxisRescaler.RescaleResult =
                if (held) KfzwopUiMapper.filled(input, x, y) else SharedAxisResample.resample(input, x, y)
            fun holds(definition: TableDefinition?) = loadHeld && loadStorage != null && definition?.xAxis?.address == loadStorage

            val rescaleResult = if (
                source != null && !sourceAxesUnusable &&
                editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()
            ) {
                val newXAxis = editedXAxis[0]
                val newYAxis = if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) editedYAxis[0] else null
                runCatching { resample(source, newXAxis, newYAxis, loadHeld) }.getOrNull()
            } else null

            val calculated = rescaleResult?.rescaledMap
            val rawOutputKfzwop = calculated?.with(edits)
            val outputKfzwop = rawOutputKfzwop?.let { raw ->
                kfzwopPair?.first?.let { raw.withStoredZ(it.zAxis, session.binWriter::storedValue) } ?: raw
            }
            // Past the old load axis a calculated map is extrapolated and a sharer holds its edge: each says which.
            val pastAxisNotice = if (source == null || outputKfzwop == null) null else KfzwUiMapper.pastAxisNotice(source, outputKfzwop, loadHeld)
            val med17ModeOutputs = if (hasDualInjectionVariants) {
                val activeX = editedXAxis.firstOrNull()?.takeIf { it.isNotEmpty() }
                val activeY = editedYAxis.firstOrNull()?.takeIf { it.isNotEmpty() }
                med17ModeOriginals.mapValues { (modeLabel, pair) ->
                    val (modeDef, modeOrig) = pair
                    val modeSource = med17ModeSources[modeLabel] ?: modeOrig
                    val resampled = if (modeLabel == resolvedModeLabel && outputKfzwop != null) {
                        outputKfzwop
                    } else if (!KfzwopUiMapper.canResampleFrom(modeSource)) {
                        modeSource
                    } else {
                        val targetX = when {
                            activeX != null && activeX.size == modeSource.xAxis.size -> activeX
                            coordinatorTargetMaxLoad != null && modeSource.xAxis.size >= 2 &&
                                modeSource.xAxis.last() > modeSource.xAxis.first() &&
                                coordinatorTargetMaxLoad!! > modeSource.xAxis.first() ->
                                RescaleAxis.rescaleAxis(modeSource.xAxis, coordinatorTargetMaxLoad!!)
                            activeX != null && modeSource.xAxis.size >= 2 &&
                                modeSource.xAxis.last() > modeSource.xAxis.first() &&
                                activeX.last().isFinite() && activeX.last() > modeSource.xAxis.first() ->
                                RescaleAxis.rescaleAxis(modeSource.xAxis, activeX.last())
                            else -> modeSource.xAxis
                        }
                        val targetY = activeY?.takeIf { it.size == modeSource.yAxis.size }
                            ?: modeSource.yAxis.takeIf { it.isNotEmpty() }
                        val sameX = targetX.contentEquals(modeSource.xAxis)
                        val sameY = targetY == null || targetY.contentEquals(modeSource.yAxis)
                        val base = if (sameX && sameY) {
                            modeSource
                        } else {
                            // A pasted map is filled as it is while it is shown.
                            val held = if (modeLabel in med17ModeSources) loadHeld
                            else loadStorage != null && modeDef.xAxis?.address == loadStorage
                            runCatching { resample(modeSource, targetX, targetY, held).rescaledMap }.getOrDefault(modeSource)
                        }
                        base.with(med17ModeEdits[modeLabel]).withStoredZ(modeDef.zAxis, session.binWriter::storedValue)
                    }
                    modeDef to resampled
                }
            } else emptyMap()
            val switched = switchedPair?.let { (definition, original) ->
                val kept = state.switched?.takeIf { it.definition == definition && it.original == original } ?: SwitchedTiming(definition, original, Map3d(original))
                val switchedCalc = if (rescaleResult == null) null else runCatching {
                    resample(kept.source, editedXAxis[0], editedYAxis.firstOrNull()?.takeIf { it.isNotEmpty() }, holds(definition)).rescaledMap
                }.getOrNull()
                val switchedOut = switchedCalc?.with(kept.edits)?.withStoredZ(definition.zAxis, session.binWriter::storedValue)
                kept.copy(calculated = switchedCalc, output = switchedOut)
            }
            val canWrite = cal.binLoaded && kfzwopPair != null && outputKfzwop != null && (switched == null || switched.output != null)

            state.copy(
                binLoaded = cal.binLoaded,
                binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                tableDefinitions = cal.tableDefinitions,
                kfzwopPair = kfzwopPair,
                kfmiopPair = kfmiopPair,
                med17Variants = med17Variants,
                med17ModeOriginals = med17ModeOriginals,
                med17ModeOutputs = med17ModeOutputs,
                activeMed17Mode = resolvedModeLabel,
                coordinatorTargetMaxLoad = coordinatorTargetMaxLoad,
                followsKfmiopAxis = followsLoad || followsRpm,
                pastAxisNotice = pastAxisNotice,
                editedXAxis = editedXAxis,
                editedYAxis = editedYAxis,
                source = source,
                edits = edits,
                calculated = calculated,
                sourceAxesUnusable = sourceAxesUnusable,
                rescaleResult = rescaleResult,
                outputKfzwop = outputKfzwop,
                kfmiopSyncYAxis = kfmiopSyncYAxis,
                kfmiopSyncXAxis = kfmiopSyncXAxis,
                syncRefusal = syncRefusal,
                canWrite = canWrite,
                switched = switched,
                showSwitched = state.showSwitched && switched != null,
                monitor = monitor
            )
        }
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
