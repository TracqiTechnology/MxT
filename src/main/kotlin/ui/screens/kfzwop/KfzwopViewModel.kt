package ui.screens.kfzwop

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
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
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.writeQuestion
import ui.screens.kfmiop.KfmiopAxisConvention
import ui.screens.kfzw.SwitchedTiming
import ui.screens.kfzw.timingMapsWritten
import java.io.Closeable
import kotlin.math.abs

/** Prepared write dialog payload for KFZWOP (+ any shared-axis siblings & KFMIOP-first guard). */
data class KfzwopPendingWrite(
    val title: String,
    val baseText: String,
    val plan: SharedAxisWritePlan,
    val kfmiopFirstRefused: Boolean,
    /** KFZWOP2, when this write leaves it alone. */
    val untouched: String? = null
)

/**
 * Immutable UI state rendered by [KfzwopScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `BinParser`, `BinWriter`, `KfzwopPreferences`, `KfmiopPreferences`,
 * `SharedAxisPreferences`, `BinFilePreferences`, or `EcuPlatformPreference`.
 */
data class KfzwopUiState(
    val hasDualInjectionVariants: Boolean = false,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val kfzwopPair: Pair<TableDefinition, Map3d>? = null,
    val kfmiopPair: Pair<TableDefinition, Map3d>? = null,
    val med17Variants: List<Pair<String, TableDefinition?>> = emptyList(),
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
    val pendingWrite: KfzwopPendingWrite? = null,
    val showKfmiopFirstRefusal: Boolean = false,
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
    val extrapolatedCount: Int get() = rescaleResult?.extrapolatedCount ?: 0
    val totalCells: Int get() = rescaleResult?.totalCells ?: 0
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

    /** Resolve MED17's 4 mode-specific optimal ignition variants (Native, GDI, PFI, GDI+PFI). */
    fun resolveMed17Variants(
        tables: List<Pair<TableDefinition, Map3d>>,
        hasDualInjection: Boolean
    ): List<Pair<String, TableDefinition?>> {
        if (!hasDualInjection) return emptyList()
        fun resolveVariant(descToken: String, nameHint: String): TableDefinition? =
            tables.firstOrNull { (def, _) ->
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

    fun updateXAxis(newData: Array<Array<Double>>) {
        rebuildState { it.copy(editedXAxis = newData) }
    }

    fun updateYAxis(newData: Array<Array<Double>>) {
        rebuildState { it.copy(editedYAxis = newData) }
    }

    /** Takes the cells the user typed into the calculated table that is shown. */
    fun updateCalculated(typed: Map3d) {
        rebuildState { state ->
            val switched = state.switched
            if (state.showSwitched && switched != null) state.copy(switched = switched.withCells(typed))
            else state.copy(edits = state.calculated?.let { CellEdits.between(it, typed) })
        }
    }

    /** Takes back what was typed or pasted into the table that is shown; the axes stay. */
    fun resetShown() {
        rebuildState { state -> state.shownOriginal?.let { state.withShown(Map3d(it)) } ?: state }
    }

    /** Shows KFZWOP2, the map for the switched cam, in the place of KFZWOP. */
    fun showSwitched(show: Boolean) {
        rebuildState { it.copy(showSwitched = show) }
    }

    private fun KfzwopUiState.withShown(map: Map3d): KfzwopUiState =
        if (showSwitched && switched != null) copy(switched = switched.copy(source = map, edits = null)) else copy(source = map, edits = null)

    fun applySyncYAxis(syncAxis: Array<Double>) {
        rebuildState { it.copy(editedYAxis = arrayOf(syncAxis.copyOf())) }
    }

    fun applySyncXAxis(syncAxis: Array<Double>) {
        val native = _uiState.value.originalKfzwop?.xAxis
        val nextAxis: Array<Double>? = when {
            native == null || syncAxis.size == native.size -> syncAxis.copyOf()
            !hasDualInjectionVariants && syncAxis.isNotEmpty() && native.size >= 2 &&
                native.last() > native.first() && syncAxis.last().isFinite() && syncAxis.last() > native.first() ->
                RescaleAxis.rescaleAxis(native, syncAxis.last())
            else -> null
        }
        if (nextAxis != null) {
            rebuildState { it.copy(editedXAxis = arrayOf(nextAxis)) }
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
                rebuildState {
                    it.withShown(snapped).copy(
                        editedXAxis = arrayOf(snapped.xAxis.copyOf()),
                        editedYAxis = arrayOf(snapped.yAxis.copyOf())
                    )
                }
                null
            }
        }
    }

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val tableDef = state.kfzwopPair?.first ?: return
        val output = state.outputKfzwop ?: return

        val cal = session.calibration.state.value
        val impacts = SharedAxisQuery.affectedTables(cal.tableDefinitions, tableDef, output, state.kfzwopPair.second)
        val kfmiop = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val kfmiopFirstRefused = kfmiop != null &&
            impacts.any { kfmiop.first.tableName in it.affectedTables } &&
            KfzwopUiMapper.kfmiopAxisChangePending(
                kfmiop = kfmiop,
                platform = platform,
                calculatedLoadAxis = kfmiopSyncXAxis,
                calculatedRpmAxis = kfmiopSyncYAxis,
                encodableRange = { axis -> session.binWriter.encodableRange(axis) }
            )

        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = cal.tableDefinitions,
            tables = cal.tables,
            binFile = cal.binFile,
            primary = tableDef to output,
            currentPrimary = state.kfzwopPair.second,
            refuseResampleClaim = kfmiopFirstRefused,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        ).let { plan ->
            val switched = state.switched ?: return@let plan
            plan.with(switched.definition to (switched.output ?: return), edited = switched.changed)
        }

        _uiState.update {
            it.copy(
                pendingWrite = KfzwopPendingWrite(
                    title = writeTarget.writeQuestion(state.writtenMaps),
                    baseText = "Are you sure you want to write ${state.writtenMaps} to the binary?",
                    plan = plan,
                    kfmiopFirstRefused = kfmiopFirstRefused,
                    untouched = "KFZWOP2".takeIf { state.switched?.changed == false && plan.impacts.isEmpty() }
                )
            )
        }
    }

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun dismissKfmiopFirstRefusal() {
        _uiState.update { it.copy(showKfmiopFirstRefusal = false) }
    }

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }

        if (pending.kfmiopFirstRefused) {
            _uiState.update { it.copy(showKfmiopFirstRefusal = true) }
            return null
        }

        val outcome = try {
            val batch = pending.plan.buildBatch()
            session.binWriter.writeBatchToDraft(batch)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        _uiState.update { it.copy(writeOutcome = outcome) }
        return outcome
    }

    fun writeMonitor(table: MonitorTable): BinWriteOutcome? {
        if (table.changedCells == 0 || table != _uiState.value.monitor) return null
        val outcome = session.binWriter.writeToDraft(table.definition, table.proposed)
        _uiState.update { it.copy(monitorOutcomes = it.monitorOutcomes + (table.map to outcome)) }
        return outcome
    }

    fun clearSuccessMonitorOutcome(map: MonitorMap) {
        _uiState.update { if (it.monitorOutcomes[map] is BinWriteOutcome.Success) it.copy(monitorOutcomes = it.monitorOutcomes - map) else it }
    }

    @Synchronized
    private fun rebuildState(mutate: (KfzwopUiState) -> KfzwopUiState = { it }) {
        val cal: CalibrationState = session.calibration.state.value
        val kfzwopPair = session.calibration.findMap(CalibrationMapSlot.KFZWOP)
        val kfmiopPair = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val inputKfzwop = kfzwopPair?.second
        val switchedPair = if (camSwitches) CamTiming.switched(kfzwopPair, cal.tables) else null
        val monitor = if (monitorsTorque) TorqueMonitor.timing(listOfNotNull(inputKfzwop, switchedPair?.second), cal.tables) else null
        val med17Variants = KfzwopUiMapper.resolveMed17Variants(cal.tables, hasDualInjectionVariants)
        // Another map with the same values is another map: what was typed stays with the one it was typed for.
        val inputChanged = kfzwopPair != lastKfzwopPair
        lastKfzwopPair = kfzwopPair

        val sourceAxesUnusable = inputKfzwop != null && !KfzwopUiMapper.canResampleFrom(inputKfzwop)
        val syncRefusal = if (kfmiopPair?.first?.kpAddressNote == true) {
            "Not applied: MxT reads this KP's KFMIOP only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
        } else null

        _uiState.update { prev ->
            val state = mutate(prev)

            val editedXAxis = if (inputChanged) {
                if (inputKfzwop != null) arrayOf(inputKfzwop.xAxis.copyOf()) else arrayOf(emptyArray())
            } else state.editedXAxis

            val editedYAxis = if (inputChanged) {
                if (inputKfzwop != null && inputKfzwop.yAxis.isNotEmpty()) arrayOf(inputKfzwop.yAxis.copyOf())
                else arrayOf(emptyArray())
            } else state.editedYAxis

            val source = if (inputChanged) inputKfzwop?.let { Map3d(it) } else state.source
            val edits = if (inputChanged) null else state.edits

            val rescaleResult = if (
                source != null && !sourceAxesUnusable &&
                editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()
            ) {
                val newXAxis = editedXAxis[0]
                val newYAxis = if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) editedYAxis[0] else null
                runCatching { SharedAxisResample.resample(source, newXAxis, newYAxis) }.getOrNull()
            } else null

            val calculated = rescaleResult?.rescaledMap
            val outputKfzwop = calculated?.with(edits)
            val switched = switchedPair?.let { (definition, original) ->
                val kept = state.switched?.takeIf { it.definition == definition && it.original == original } ?: SwitchedTiming(definition, original, Map3d(original))
                kept.copy(calculated = if (rescaleResult == null) null else runCatching {
                    SharedAxisResample.resample(kept.source, editedXAxis[0], editedYAxis.firstOrNull()?.takeIf { it.isNotEmpty() }).rescaledMap
                }.getOrNull())
            }
            val canWrite = cal.binLoaded && kfzwopPair != null && outputKfzwop != null && (switched == null || switched.output != null)

            state.copy(
                binLoaded = cal.binLoaded,
                binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                tableDefinitions = cal.tableDefinitions,
                kfzwopPair = kfzwopPair,
                kfmiopPair = kfmiopPair,
                med17Variants = med17Variants,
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
