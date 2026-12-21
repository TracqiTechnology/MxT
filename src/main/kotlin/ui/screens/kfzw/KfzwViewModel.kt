package ui.screens.kfzw

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.AxisRescaler
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.math.map.snappedTo
import domain.model.kfzw.Kfzw
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarSession
import ecu.api.MapWriteTargetPolicy
import kotlinx.coroutines.CancellationException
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
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Prepared write confirmation payload for either Single-Map or Multi-Switch KFZW writes.
 */
sealed interface KfzwPendingWrite {
    val title: String
    val baseText: String
    val plan: SharedAxisWritePlan
    val upwardExtrapolationWarning: String?

    data class SingleMap(
        override val title: String,
        override val baseText: String,
        override val plan: SharedAxisWritePlan,
        val otherDs1SwitchMapsCount: Int,
        val otherAxisWarningText: String?,
        override val upwardExtrapolationWarning: String?
    ) : KfzwPendingWrite

    data class MultiSwitch(
        override val title: String,
        override val baseText: String,
        override val plan: SharedAxisWritePlan,
        override val upwardExtrapolationWarning: String?
    ) : KfzwPendingWrite
}

/**
 * Immutable UI state rendered by [KfzwScreen] across both Single-Map (ME7 / MED17 non-scalar)
 * and Multi-Switch (MED17 DS1 / MED9 multi-switch) modes.
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never accesses
 * `BinParser`, `BinWriter`, `KfzwPreferences`, `KfzwSwitchMapPreferences`, `KfmiopPreferences`,
 * `SharedAxisPreferences`, `BinFilePreferences`, `EcuPlatformPreference`, or `EcuModules`.
 */
data class KfzwUiState(
    val isDs1MapSwitch: Boolean = false,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val kfzwPair: Pair<TableDefinition, Map3d>? = null,
    val kfmiopPair: Pair<TableDefinition, Map3d>? = null,
    val kfmiopIsScalar: Boolean = false,
    val canToggleMultiSwitch: Boolean = false,
    val useMultiSwitchMode: Boolean = false,
    val switchMapTotalCount: Int = 0,
    // Shared axis sync from KFMIOP
    val kfmiopSyncXAxis: Array<Double>? = null,
    val kfmiopSyncYAxis: Array<Double>? = null,
    val syncRefusal: String? = null,
    // Single-map mode state
    val singleKfmiopScalarValue: Double = 0.0,
    val singleTargetMaxLoad: String = "0.0",
    val editedXAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val editedInputMap: Map3d? = null,
    val outputKfzw: Map3d? = null,
    val pastAxisNotice: String? = null,
    val singleUpwardExtrapolationWarning: String? = null,
    val canWriteSingle: Boolean = false,
    // Multi-switch mode state
    val switchMaps: List<Pair<Int, Pair<TableDefinition, Map3d>?>> = emptyList(),
    val discoveredDs1Maps: List<TableDefinition> = emptyList(),
    val activeSwitchIndex: Int = 0,
    val switchKfmiopScalarValue: Double = 400.0,
    val switchTargetMaxLoad: String = "400.0",
    val editedSwitchXAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val editedSwitchYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val activeSwitchOriginal: Map3d? = null,
    val activeSwitchEdited: Map3d? = null,
    val activeSwitchOutput: Map3d? = null,
    val switchUpwardExtrapolationWarning: String? = null,
    val resolvedSwitchMapCount: Int = 0,
    val canWriteSwitch: Boolean = false,
    // Knock overlay
    val knockMarginFactor: Double = 1.0,
    val knockOverlay: KfzwKnockOverlayResult? = null,
    val knockAppliedNote: String? = null,
    // Write dialog & outcome
    val pendingWrite: KfzwPendingWrite? = null,
    val writeOutcome: BinWriteOutcome? = null
) {
    val kfzwMapConfigured: Boolean get() = kfzwPair != null
    val kfzwMapName: String? get() = kfzwPair?.first?.tableName
    val kfmiopMapConfigured: Boolean get() = kfmiopPair != null
    val kfmiopMapName: String? get() = kfmiopPair?.first?.tableName
    val originalKfzw: Map3d? get() = kfzwPair?.second
    val activeKnockTarget: Map3d? get() = if (useMultiSwitchMode) activeSwitchEdited else editedInputMap
}

/**
 * Pure domain-to-UI math and safety-notice helpers for [KfzwViewModel].
 */
object KfzwUiMapper {

    fun computeRescaledOutput(input: Map3d, targetMax: Double): Map3d? {
        if (input.xAxis.size < 2 || !targetMax.isFinite() || input.xAxis.any { !it.isFinite() } ||
            input.xAxis.last() <= input.xAxis.first() || targetMax <= input.xAxis.first()
        ) return null
        val rescaledXAxis = RescaleAxis.rescaleAxis(input.xAxis, targetMax)
        val newZAxis = Kfzw.generateKfzw(input.xAxis, input.zAxis, rescaledXAxis)
        return Map3d(rescaledXAxis, input.yAxis, newZAxis)
    }

    /**
     * The notice under KFZW's axes: how many cells of [output] lie past the axes of [source],
     * the map it is calculated from, and how each direction was filled. Null when none do.
     */
    fun pastAxisNotice(source: Map3d, output: Map3d): String? {
        val tol = 1e-9
        fun past(value: Double, axis: Array<Double>) =
            axis.isNotEmpty() && (value < axis.first() - tol || value > axis.last() + tol)
        val columns = output.xAxis.size
        val rows = output.yAxis.size
        val pastColumns = output.xAxis.count { past(it, source.xAxis) }
        val pastRows = output.yAxis.count { past(it, source.yAxis) }
        val cells = rows * columns - (rows - pastRows) * (columns - pastColumns)
        if (cells == 0) return null
        return buildString {
            append("$cells of ${rows * columns} cells are past the original axis range.")
            // Kfzw.generateKfzw along load, AxisRescaler's edge clamp along rpm.
            if (pastColumns > 0) append(" Past the load axis: extrapolated linearly, floored at −13.5°.")
            if (pastRows > 0) append(" Past the RPM axis: edge values held constant.")
        }
    }
}

/**
 * Safety warning when linear load extrapolation past [source]'s highest load breakpoint projects
 * ignition advance *upward* (> 1.5° more advance than the source row's max-load cell).
 *
 * Higher load normally requires less ignition timing; a positive slope across the last two source
 * columns (e.g. after editing only the outermost input column) can project extreme advance at
 * 350–500% load. Returns null when no extrapolated high-load cell advances more than 1.5°.
 */
internal fun kfzwUpwardExtrapolationWarning(source: Map3d, output: Map3d): String? {
    if (source.xAxis.isEmpty() || source.zAxis.isEmpty() || output.xAxis.isEmpty() || output.zAxis.isEmpty()) return null
    val srcMaxX = source.xAxis.last()
    val pastCols = output.xAxis.indices.filter { output.xAxis[it] > srcMaxX + 1e-6 }
    if (pastCols.isEmpty()) return null

    var count = 0
    var maxAdvance = Double.NEGATIVE_INFINITY
    var maxDelta = 0.0
    for (r in output.zAxis.indices) {
        val srcRow = if (source.yAxis.isNotEmpty() && r < output.yAxis.size) {
            val targetRpm = output.yAxis[r]
            source.yAxis.indices.minByOrNull { kotlin.math.abs(source.yAxis[it] - targetRpm) }
                ?: r.coerceAtMost(source.zAxis.lastIndex)
        } else {
            r.coerceAtMost(source.zAxis.lastIndex)
        }
        val srcTopVal = source.zAxis[srcRow].lastOrNull() ?: continue
        for (c in pastCols) {
            val outVal = output.zAxis[r].getOrNull(c) ?: continue
            val delta = outVal - srcTopVal
            if (outVal.isFinite() && delta > 1.5) {
                count++
                if (outVal > maxAdvance) maxAdvance = outVal
                if (delta > maxDelta) maxDelta = delta
            }
        }
    }
    if (count == 0) return null
    val maxStr = String.format(Locale.ROOT, "%+.1f", maxAdvance)
    val deltaStr = String.format(Locale.ROOT, "+%.1f", maxDelta)
    return "Warning: $count extrapolated high-load cell${if (count == 1) "" else "s"} advance timing " +
        "above the source max-load column (up to $maxStr° BTDC, $deltaStr° more advance). " +
        "Higher load normally requires less timing — verify KFZW (Calculated) before writing."
}

/**
 * Presentation ViewModel for KFZW ignition timing rescaling (both Single-Map and Multi-Switch modes),
 * shared-axis sibling resampling, DS1 switch-map discovery, and knock-retard overlay — scoped to
 * [CarSession].
 */
class KfzwViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val caps = session.ecuModule.workflow.capabilities
    private val isDs1MapSwitch = caps.hasDs1FlexMapSwitch

    private val knockGeneration = AtomicLong(0L)
    private var knockJob: Job? = null
    private var lastKnockFiles: List<File> = emptyList()

    // Mode toggle state
    private var lastHasSwitchMaps: Boolean = session.calibration.kfzwSwitchMapCount() > 0
    private var forceMultiSwitch: Boolean = caps.defaultForceMultiSwitchKfzw && lastHasSwitchMaps

    // Shared-axis sync state
    private var kfmiopSyncXAxis: Array<Double>? = null
    private var kfmiopSyncYAxis: Array<Double>? = null

    // Single-map mutable tracking
    private var lastInputKfzw: Map3d? = null
    private var lastKfmiopIsScalar: Boolean = false
    private var lastSingleKfmiopScalarValue: Double = Double.NaN
    private var singleTargetMaxLoad: String = "0.0"
    private var editedXAxis: Array<Array<Double>> = arrayOf(emptyArray())
    private var editedYAxis: Array<Array<Double>> = arrayOf(emptyArray())
    private var editedInputMap: Map3d? = null

    // Multi-switch mutable tracking (#199: mapSource-scoped copies)
    private var activeSwitchIndex: Int = 0
    private var lastSwitchKfmiopScalarValue: Double = Double.NaN
    private var switchTargetMaxLoad: String = "400.0"
    private var lastFirstSwitchMap: Map3d? = null
    private var editedSwitchXAxis: Array<Array<Double>> = arrayOf(emptyArray())
    private var editedSwitchYAxis: Array<Array<Double>> = arrayOf(emptyArray())
    private var useCustomSwitchAxes: Boolean = false
    private var editedInputMaps: Map<Int, Map3d> = emptyMap()
    private var editedInputDefs: Map<Int, TableDefinition> = emptyMap()
    private var editedInputSource: File? = null
    private var lastComputedOutputs: Map<Int, Map3d?> = emptyMap()

    // Knock overlay state
    private var knockMarginFactor: Double = 1.0
    private var knockOverlay: KfzwKnockOverlayResult? = null
    private var knockAppliedNote: String? = null

    private val _uiState = MutableStateFlow(KfzwUiState(isDs1MapSwitch = isDs1MapSwitch))
    val uiState: StateFlow<KfzwUiState> = _uiState.asStateFlow()

    init {
        rebuildState()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.sharedAxes.kfmiopEditedXAxis.collect { axis ->
                kfmiopSyncXAxis = axis
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.sharedAxes.kfmiopEditedYAxis.collect { axis ->
                kfmiopSyncYAxis = axis
                rebuildState()
            }
        }
    }

    // ── Mode & Map Selection ──────────────────────────────────────────────

    fun setForceMultiSwitch(enabled: Boolean) {
        if (forceMultiSwitch == enabled) return
        forceMultiSwitch = enabled
        knockAppliedNote = null
        _uiState.update { it.copy(pendingWrite = null, writeOutcome = null) }
        rebuildState()
    }

    fun selectKfzwMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFZW, definition)
    }

    fun selectKfmiopMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFMIOP, definition)
    }

    // ── Single-Map Edits ──────────────────────────────────────────────────

    fun updateSingleTargetMaxLoad(value: String) {
        singleTargetMaxLoad = value
        rebuildState()
    }

    fun updateSingleXAxis(newData: Array<Array<Double>>) {
        editedXAxis = newData
        rebuildState()
    }

    fun updateSingleYAxis(newData: Array<Array<Double>>) {
        editedYAxis = newData
        rebuildState()
    }

    fun updateSingleInputMap(newMap: Map3d) {
        editedInputMap = newMap
        rebuildState()
    }

    private fun rescaleOrCopySyncAxis(
        native: Array<Double>?,
        syncAxis: Array<Double>,
        allowLengthRescale: Boolean = true
    ): Array<Double>? {
        if (syncAxis.isEmpty()) return null
        if (native == null || syncAxis.size == native.size) return syncAxis.copyOf()
        if (allowLengthRescale && native.size >= 2 && native.last() > native.first() &&
            syncAxis.last().isFinite() && syncAxis.last() > native.first()
        ) {
            return RescaleAxis.rescaleAxis(native, syncAxis.last())
        }
        return null
    }

    fun applySyncYAxisToSingle(syncAxis: Array<Double>) {
        val native = _uiState.value.originalKfzw?.yAxis
        rescaleOrCopySyncAxis(native, syncAxis)?.let {
            editedYAxis = arrayOf(it)
            rebuildState()
        }
    }

    fun applySyncXAxisToSingle(syncAxis: Array<Double>) {
        val native = _uiState.value.originalKfzw?.xAxis
        rescaleOrCopySyncAxis(native, syncAxis, allowLengthRescale = !isDs1MapSwitch)?.let {
            editedXAxis = arrayOf(it)
            rebuildState()
        }
    }

    fun pasteSingleMap(pasted: Map3d): String? {
        val base = _uiState.value.originalKfzw
        return when {
            base == null -> "No KFZW map is loaded"
            pasted.yAxis.size != base.yAxis.size || pasted.xAxis.size != base.xAxis.size ->
                "Pasted map is ${pasted.yAxis.size}×${pasted.xAxis.size} (rows × columns) but the KFZW in the BIN is " +
                    "${base.yAxis.size}×${base.xAxis.size}; rescale it to the same number of breakpoints first"
            else -> {
                val snapped = pasted.snappedTo(base)
                editedInputMap = snapped
                editedXAxis = arrayOf(snapped.xAxis.copyOf())
                editedYAxis = arrayOf(snapped.yAxis.copyOf())
                rebuildState()
                null
            }
        }
    }

    // ── Multi-Switch Edits ────────────────────────────────────────────────

    fun setActiveSwitchIndex(index: Int) {
        activeSwitchIndex = index
        rebuildState()
    }

    fun addSwitchMap(definition: TableDefinition) {
        session.calibration.addKfzwSwitchMap(definition)
    }

    fun removeSwitchMap(idx: Int) {
        // Shift keys above idx down by 1 to match KfzwSwitchMapPreferences.removeMap(idx)
        val shiftedMaps = mutableMapOf<Int, Map3d>()
        val shiftedDefs = mutableMapOf<Int, TableDefinition>()
        for ((k, v) in editedInputMaps) {
            when {
                k < idx -> {
                    shiftedMaps[k] = v
                    editedInputDefs[k]?.let { shiftedDefs[k] = it }
                }
                k > idx -> {
                    shiftedMaps[k - 1] = v
                    editedInputDefs[k]?.let { shiftedDefs[k - 1] = it }
                }
            }
        }
        editedInputMaps = shiftedMaps
        editedInputDefs = shiftedDefs
        session.calibration.removeKfzwSwitchMap(idx)
    }

    fun discoverAllDs1SwitchMaps() {
        val discovered = _uiState.value.discoveredDs1Maps
        if (discovered.isNotEmpty()) {
            session.calibration.replaceAllKfzwSwitchMaps(discovered)
        }
    }

    fun updateSwitchTargetMaxLoad(value: String) {
        useCustomSwitchAxes = false
        switchTargetMaxLoad = value
        val newMax = value.parseDecimalOrNull()
        val firstMap = lastFirstSwitchMap
        if (newMax != null && firstMap != null && firstMap.xAxis.size >= 2 && newMax > firstMap.xAxis.first()) {
            editedSwitchXAxis = arrayOf(RescaleAxis.rescaleAxis(firstMap.xAxis, newMax))
        }
        rebuildState()
    }

    fun updateSwitchXAxis(newX: Array<Array<Double>>) {
        editedSwitchXAxis = newX
        useCustomSwitchAxes = true
        newX.firstOrNull()?.lastOrNull()?.let { switchTargetMaxLoad = it.toString() }
        rebuildState()
    }

    fun updateSwitchYAxis(newY: Array<Array<Double>>) {
        editedSwitchYAxis = newY
        rebuildState()
    }

    fun applySyncXAxisToSwitch(syncAxis: Array<Double>) {
        val native = lastFirstSwitchMap?.xAxis
        rescaleOrCopySyncAxis(native, syncAxis)?.let {
            editedSwitchXAxis = arrayOf(it)
            useCustomSwitchAxes = true
            switchTargetMaxLoad = it.last().toString()
            rebuildState()
        }
    }

    fun applySyncYAxisToSwitch(syncAxis: Array<Double>) {
        val native = lastFirstSwitchMap?.yAxis
        rescaleOrCopySyncAxis(native, syncAxis)?.let {
            editedSwitchYAxis = arrayOf(it)
            rebuildState()
        }
    }

    fun applyToAllSwitchMaps() {
        val fresh = mutableMapOf<Int, Map3d>()
        val freshDefs = mutableMapOf<Int, TableDefinition>()
        for ((idx, pair) in _uiState.value.switchMaps) {
            if (pair != null) {
                fresh[idx] = Map3d(pair.second)
                freshDefs[idx] = pair.first
            }
        }
        editedInputMaps = fresh
        editedInputDefs = freshDefs
        rebuildState()
    }

    fun updateSwitchInputMap(newMap: Map3d) {
        val idx = _uiState.value.activeSwitchIndex
        editedInputMaps = editedInputMaps.toMutableMap().also { it[idx] = newMap }
        rebuildState()
    }

    fun pasteSwitchMap(pasted: Map3d): String? {
        val base = _uiState.value.activeSwitchOriginal
        val idx = _uiState.value.activeSwitchIndex
        return when {
            base == null -> "No active KFZW switch map is loaded"
            pasted.yAxis.size != base.yAxis.size || pasted.xAxis.size != base.xAxis.size ->
                "Pasted map is ${pasted.yAxis.size}×${pasted.xAxis.size} (rows × columns) but the active KFZW map is " +
                    "${base.yAxis.size}×${base.xAxis.size}; rescale it to the same number of breakpoints first"
            else -> {
                val snapped = pasted.snappedTo(base)
                editedInputMaps = editedInputMaps.toMutableMap().also { it[idx] = snapped }
                editedSwitchXAxis = arrayOf(snapped.xAxis.copyOf())
                editedSwitchYAxis = arrayOf(snapped.yAxis.copyOf())
                useCustomSwitchAxes = true
                switchTargetMaxLoad = snapped.xAxis.last().toString()
                rebuildState()
                null
            }
        }
    }

    // ── Knock Retard Overlay ──────────────────────────────────────────────

    fun setKnockMarginFactor(factor: Double) {
        if (knockMarginFactor == factor) return
        knockMarginFactor = factor
        rebuildState()
        refreshKnockOverlay(lastKnockFiles)
    }

    fun refreshKnockOverlay(files: List<File>) {
        lastKnockFiles = files
        val gen = knockGeneration.incrementAndGet()
        knockJob?.cancel()
        val target = _uiState.value.activeKnockTarget
        if (target == null || files.isEmpty()) {
            knockOverlay = null
            rebuildState()
            return
        }
        val platform = session.context.family
        val margin = knockMarginFactor
        knockJob = viewModelScope.launch {
            try {
                val result = runCatching {
                    session.logs.analyzeKfzwKnockFiles(
                        files = files,
                        platform = platform,
                        target = target,
                        safetyMarginFactor = margin
                    )
                }.getOrNull()
                if (gen == knockGeneration.get()) {
                    knockOverlay = result
                    rebuildState()
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun applyKnockRetard() {
        val state = _uiState.value
        val ov = knockOverlay ?: return
        if (ov.affectedCellCount <= 0) return
        val baseMap = state.activeKnockTarget ?: return
        val pulled = KfzwKnockOverlay.applySafeKnockRetard(baseMap, ov)
        if (state.useMultiSwitchMode) {
            editedInputMaps = editedInputMaps.toMutableMap().also { it[state.activeSwitchIndex] = pulled }
        } else {
            editedInputMap = pulled
        }
        val maxPull = ov.cells.flatMap { it.asList() }.maxOfOrNull { it.suggestedRetardDeg } ?: 0.0
        knockAppliedNote = "Applied safe knock retard to ${ov.affectedCellCount} cell(s) " +
            "(max pull ${String.format(Locale.ROOT, "%.2f", maxPull)}°)"
        rebuildState()
    }

    // ── Writes ────────────────────────────────────────────────────────────

    fun requestSingleWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val tableDef = state.kfzwPair?.first ?: return
        val output = state.outputKfzw ?: return
        val cal = session.calibration.state.value

        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = cal.tableDefinitions,
            tables = cal.tables,
            binFile = cal.binFile,
            primary = tableDef to output,
            currentPrimary = state.kfzwPair.second,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        )

        // #193: another definition of these values that reads an axis this write changes from other storage.
        val otherReaders = otherAxisReaders(cal.tables.map { it.first }, tableDef, output, state.kfzwPair.second)
        val otherAxisWarningText = if (otherReaders.isNotEmpty()) otherAxisWarning(otherReaders) else null

        val otherDs1SwitchMapsCount = if (isDs1MapSwitch && plan.impacts.isEmpty()) {
            session.ecuModule.writeTargetPolicy
                .discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, cal.tables)
                .allSwitchPairs.count { it.first.zAxis.address != tableDef.zAxis.address }
        } else 0

        _uiState.update {
            it.copy(
                pendingWrite = KfzwPendingWrite.SingleMap(
                    title = writeTarget.writeQuestion("KFZW"),
                    baseText = "Are you sure you want to write KFZW to the binary?",
                    plan = plan,
                    otherDs1SwitchMapsCount = otherDs1SwitchMapsCount,
                    otherAxisWarningText = otherAxisWarningText,
                    upwardExtrapolationWarning = state.singleUpwardExtrapolationWarning
                )
            )
        }
    }

    fun requestSwitchWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val cal = session.calibration.state.value
        val switchWrites = buildList {
            for ((idx, pair) in state.switchMaps) {
                val (tableDef, _) = pair ?: continue
                val output = lastComputedOutputs[idx] ?: continue
                add(tableDef to output)
            }
        }
        if (switchWrites.isEmpty()) return

        // Bug #15: the switch maps' rescaled load axis is shared storage on MED17 (0x9D98D6 on 404E)
        // that dozens of other maps read; list them and require confirmation, like single-map write.
        val plan = SharedAxisWritePlanner.planBatchWithSiblings(
            tableDefinitions = cal.tableDefinitions,
            tables = cal.tables,
            binFile = cal.binFile,
            writes = switchWrites,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        )

        val switchUpwardWarning = state.switchMaps.firstNotNullOfOrNull { (idx, pair) ->
            val src = pair?.second ?: return@firstNotNullOfOrNull null
            val out = lastComputedOutputs[idx] ?: return@firstNotNullOfOrNull null
            kfzwUpwardExtrapolationWarning(src, out)
        }

        _uiState.update {
            it.copy(
                pendingWrite = KfzwPendingWrite.MultiSwitch(
                    title = writeTarget.writeQuestion("KFZW Switch Maps"),
                    baseText = "Write ${switchWrites.size} switch map(s) to the binary?",
                    plan = plan,
                    upwardExtrapolationWarning = switchUpwardWarning
                )
            )
        }
    }

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }

        val outcome = try {
            val batch = pending.plan.buildBatch()
            session.binWriter.writeBatchToDraft(batch)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        _uiState.update { it.copy(writeOutcome = outcome) }
        return outcome
    }

    // ── State Projection ──────────────────────────────────────────────────

    @Synchronized
    private fun rebuildState() {
        val cal = session.calibration.state.value
        val kfzwPair = session.calibration.findMap(CalibrationMapSlot.KFZW)
        val kfmiopPair = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val inputKfzw = kfzwPair?.second
        val inputKfmiop = kfmiopPair?.second

        // Detect scalar KFMIOP (DS1: 1x1 map with empty axes)
        val kfmiopIsScalar = inputKfmiop != null && inputKfmiop.xAxis.isEmpty() && inputKfmiop.yAxis.isEmpty()

        // Multi-switch mode availability
        val switchMapTotalCount = session.calibration.kfzwSwitchMapCount()
        val hasSwitchMaps = switchMapTotalCount > 0
        if (hasSwitchMaps != lastHasSwitchMaps) {
            lastHasSwitchMaps = hasSwitchMaps
            forceMultiSwitch = caps.defaultForceMultiSwitchKfzw && hasSwitchMaps
        }
        val canToggleMultiSwitch = caps.hasMultiSwitchKfzw && !kfmiopIsScalar && hasSwitchMaps
        val useMultiSwitchMode = (isDs1MapSwitch && kfmiopIsScalar) || (canToggleMultiSwitch && forceMultiSwitch)

        // ── Single-Map projection ─────────────────────────────────────────
        val singleKfmiopScalarValue = if (kfmiopIsScalar) {
            inputKfmiop!!.zAxis.firstOrNull()?.firstOrNull() ?: 400.0
        } else 0.0
        if (singleKfmiopScalarValue != lastSingleKfmiopScalarValue) {
            lastSingleKfmiopScalarValue = singleKfmiopScalarValue
            singleTargetMaxLoad = singleKfmiopScalarValue.toString()
        }

        val inputKfzwChanged = inputKfzw != lastInputKfzw
        val scalarChanged = kfmiopIsScalar != lastKfmiopIsScalar
        if (inputKfzwChanged || scalarChanged) {
            editedXAxis = if (!kfmiopIsScalar && inputKfzw != null) {
                arrayOf(inputKfzw.xAxis.copyOf())
            } else {
                arrayOf(emptyArray())
            }
        }
        if (inputKfzwChanged) {
            editedYAxis = if (inputKfzw != null && inputKfzw.yAxis.isNotEmpty()) {
                arrayOf(inputKfzw.yAxis.copyOf())
            } else {
                arrayOf(emptyArray())
            }
            editedInputMap = inputKfzw?.let { Map3d(it) }
        }
        lastInputKfzw = inputKfzw
        lastKfmiopIsScalar = kfmiopIsScalar

        val singleRescaleResult = run {
            val input = editedInputMap ?: return@run null
            val xRescaledMap = if (kfmiopIsScalar) {
                val newMax = singleTargetMaxLoad.parseDecimalOrNull() ?: return@run null
                if (input.xAxis.size < 2 || newMax <= input.xAxis.first()) return@run null
                val rescaledX = RescaleAxis.rescaleAxis(input.xAxis, newMax)
                Map3d(rescaledX, input.yAxis, Kfzw.generateKfzw(input.xAxis, input.zAxis, rescaledX))
            } else {
                if (editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                    val newXAxis = editedXAxis[0]
                    if (newXAxis.size != input.xAxis.size) return@run null
                    val newZAxis = Kfzw.generateKfzw(input.xAxis, input.zAxis, newXAxis)
                    Map3d(newXAxis, input.yAxis, newZAxis)
                } else null
            } ?: return@run null

            val hasYAxisEdit = editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty() &&
                inputKfzw != null && !editedYAxis[0].contentEquals(inputKfzw.yAxis)
            if (hasYAxisEdit) {
                try {
                    AxisRescaler.rescaleMap(xRescaledMap, newYAxis = editedYAxis[0])
                } catch (_: IllegalArgumentException) {
                    null
                }
            } else {
                AxisRescaler.RescaleResult(
                    rescaledMap = xRescaledMap,
                    extrapolatedCells = Array(xRescaledMap.yAxis.size) { BooleanArray(xRescaledMap.xAxis.size) },
                    extrapolatedCount = 0,
                    exactMatchCount = xRescaledMap.xAxis.size * xRescaledMap.yAxis.size,
                    totalCells = xRescaledMap.xAxis.size * xRescaledMap.yAxis.size
                )
            }
        }
        val outputKfzw = singleRescaleResult?.rescaledMap
        val pastAxisNotice = editedInputMap?.let { src -> outputKfzw?.let { out -> KfzwUiMapper.pastAxisNotice(src, out) } }
        val singleUpwardWarning = editedInputMap?.let { src ->
            outputKfzw?.let { out -> kfzwUpwardExtrapolationWarning(src, out) }
        }
        val canWriteSingle = cal.binLoaded && kfzwPair != null && outputKfzw != null &&
            (kfmiopIsScalar || kfmiopPair != null)

        // #138: a KP KFMIOP with no counted record (kpAddressNote) has guessed axes
        val syncRefusal = if (kfmiopPair?.first?.kpAddressNote == true) {
            "Not applied: MxT reads this KP's KFMIOP only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
        } else null

        // ── Multi-Switch projection ───────────────────────────────────────
        val switchMaps = session.calibration.kfzwSwitchMaps()
        val discoveredDs1Maps = run {
            val policy = session.ecuModule.writeTargetPolicy
            if (policy.supportsMapSwitching) {
                val catalog = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, cal.tables)
                (catalog.gasolineSlots.map { Triple(it.mapSwitchIndex, 0, it.definition) } +
                    catalog.ethanolSlots.map { Triple(it.mapSwitchIndex, 1, it.definition) })
                    .sortedWith(compareBy<Triple<Int, Int, TableDefinition>> { it.first }.thenBy { it.second })
                    .map { it.third }
            } else emptyList()
        }

        val validSwitchIndex = if (switchMaps.isNotEmpty()) activeSwitchIndex.coerceIn(0, switchMaps.lastIndex) else 0
        activeSwitchIndex = validSwitchIndex

        val switchKfmiopScalarValue = if (kfmiopIsScalar) {
            inputKfmiop!!.zAxis.firstOrNull()?.firstOrNull() ?: 400.0
        } else {
            switchMaps.firstOrNull { it.second != null }?.second?.second?.xAxis?.lastOrNull() ?: 400.0
        }
        if (switchKfmiopScalarValue != lastSwitchKfmiopScalarValue) {
            lastSwitchKfmiopScalarValue = switchKfmiopScalarValue
            switchTargetMaxLoad = switchKfmiopScalarValue.toString()
        }

        val firstSwitchMap = switchMaps.firstOrNull { it.second != null }?.second?.second
        if (firstSwitchMap != lastFirstSwitchMap) {
            lastFirstSwitchMap = firstSwitchMap
            editedSwitchXAxis = if (firstSwitchMap != null && firstSwitchMap.xAxis.isNotEmpty()) {
                arrayOf(firstSwitchMap.xAxis.copyOf())
            } else arrayOf(emptyArray())
            editedSwitchYAxis = if (firstSwitchMap != null && firstSwitchMap.yAxis.isNotEmpty()) {
                arrayOf(firstSwitchMap.yAxis.copyOf())
            } else arrayOf(emptyArray())
            useCustomSwitchAxes = false
        }

        // #199: sync edited switch copies against current BIN mapSource
        val sourceChanged = cal.mapSource != editedInputSource
        val updatedMaps = if (sourceChanged) mutableMapOf() else editedInputMaps.toMutableMap()
        val updatedDefs = if (sourceChanged) mutableMapOf() else editedInputDefs.toMutableMap()
        editedInputSource = cal.mapSource
        for ((idx, pair) in switchMaps) {
            if (pair != null && (idx !in updatedMaps || updatedDefs[idx] != pair.first)) {
                updatedMaps[idx] = Map3d(pair.second)
                updatedDefs[idx] = pair.first
            }
        }
        val shownIndices = switchMaps.filter { it.second != null }.map { it.first }.toSet()
        updatedMaps.keys.retainAll(shownIndices)
        updatedDefs.keys.retainAll(shownIndices)
        editedInputMaps = updatedMaps
        editedInputDefs = updatedDefs

        val newSwitchMax = switchTargetMaxLoad.parseDecimalOrNull()
        val computedOutputs = editedInputMaps.mapValues { (_, input) ->
            if (useCustomSwitchAxes && editedSwitchXAxis.isNotEmpty() && editedSwitchXAxis[0].size == input.xAxis.size) {
                val xRescaled = Kfzw.generateKfzw(input.xAxis, input.zAxis, editedSwitchXAxis[0])
                val withX = Map3d(editedSwitchXAxis[0].copyOf(), input.yAxis.copyOf(), xRescaled)
                if (editedSwitchYAxis.isNotEmpty() && editedSwitchYAxis[0].size == input.yAxis.size &&
                    !editedSwitchYAxis[0].contentEquals(input.yAxis)
                ) {
                    runCatching { AxisRescaler.rescaleMap(withX, newYAxis = editedSwitchYAxis[0]).rescaledMap }
                        .getOrElse { withX }
                } else withX
            } else if (newSwitchMax != null) {
                val base = if (input.xAxis.size >= 2 && newSwitchMax > input.xAxis.first()) {
                    val rescaledX = RescaleAxis.rescaleAxis(input.xAxis, newSwitchMax)
                    Map3d(rescaledX, input.yAxis.copyOf(), Kfzw.generateKfzw(input.xAxis, input.zAxis, rescaledX))
                } else null
                if (base != null && editedSwitchYAxis.isNotEmpty() && editedSwitchYAxis[0].size == base.yAxis.size &&
                    !editedSwitchYAxis[0].contentEquals(base.yAxis)
                ) {
                    runCatching { AxisRescaler.rescaleMap(base, newYAxis = editedSwitchYAxis[0]).rescaledMap }
                        .getOrElse { base }
                } else base
            } else null
        }
        lastComputedOutputs = computedOutputs

        val activeSwitchOriginal = switchMaps.getOrNull(validSwitchIndex)?.second?.second
        val activeSwitchEdited = editedInputMaps[validSwitchIndex]
        val activeSwitchOutput = computedOutputs[validSwitchIndex]
        val switchUpwardWarning = if (activeSwitchEdited != null && activeSwitchOutput != null) {
            kfzwUpwardExtrapolationWarning(activeSwitchEdited, activeSwitchOutput)
        } else null
        val resolvedSwitchCount = switchMaps.count { it.second != null }
        val canWriteSwitch = cal.binLoaded && resolvedSwitchCount > 0 && computedOutputs.values.any { it != null }

        _uiState.update { prev ->
            prev.copy(
                isDs1MapSwitch = isDs1MapSwitch,
                binLoaded = cal.binLoaded,
                binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                tableDefinitions = cal.tableDefinitions,
                kfzwPair = kfzwPair,
                kfmiopPair = kfmiopPair,
                kfmiopIsScalar = kfmiopIsScalar,
                canToggleMultiSwitch = canToggleMultiSwitch,
                useMultiSwitchMode = useMultiSwitchMode,
                switchMapTotalCount = switchMapTotalCount,
                kfmiopSyncXAxis = kfmiopSyncXAxis,
                kfmiopSyncYAxis = kfmiopSyncYAxis,
                syncRefusal = syncRefusal,
                singleKfmiopScalarValue = singleKfmiopScalarValue,
                singleTargetMaxLoad = singleTargetMaxLoad,
                editedXAxis = editedXAxis,
                editedYAxis = editedYAxis,
                editedInputMap = editedInputMap,
                outputKfzw = outputKfzw,
                pastAxisNotice = pastAxisNotice,
                singleUpwardExtrapolationWarning = singleUpwardWarning,
                canWriteSingle = canWriteSingle,
                switchMaps = switchMaps,
                discoveredDs1Maps = discoveredDs1Maps,
                activeSwitchIndex = validSwitchIndex,
                switchKfmiopScalarValue = switchKfmiopScalarValue,
                switchTargetMaxLoad = switchTargetMaxLoad,
                editedSwitchXAxis = editedSwitchXAxis,
                editedSwitchYAxis = editedSwitchYAxis,
                activeSwitchOriginal = activeSwitchOriginal,
                activeSwitchEdited = activeSwitchEdited,
                activeSwitchOutput = activeSwitchOutput,
                switchUpwardExtrapolationWarning = switchUpwardWarning,
                resolvedSwitchMapCount = resolvedSwitchCount,
                canWriteSwitch = canWriteSwitch,
                knockMarginFactor = knockMarginFactor,
                knockOverlay = knockOverlay,
                knockAppliedNote = knockAppliedNote
            )
        }
    }

    override fun close() {
        knockGeneration.incrementAndGet()
        viewModelScope.cancel()
    }
}
