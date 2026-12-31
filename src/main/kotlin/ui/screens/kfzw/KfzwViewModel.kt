package ui.screens.kfzw

import data.contract.LogHeaderConfig
import data.writer.SharedAxisBatch
import data.parser.xdf.TableDefinition
import domain.model.med17.torque.Med17TorqueAxisPlan
import domain.math.AxisRescaler
import domain.math.CellEdits
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.math.map.snappedTo
import domain.math.with
import domain.model.kfzw.CamTiming
import domain.model.kfzw.Kfzw
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.model.kfzw.Me7IatKnockSplit
import domain.model.kfzw.Med17StockIgnition
import domain.model.kfzw.StockIgnitionMaps
import domain.model.kfzw.StockKnock
import domain.model.med17.rows.BlendCurve
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.Ds1BlendCurves
import domain.model.simulator.plant.PlantLogLoader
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
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Returns a copy of this map with each Z cell snapped to what the BIN will store, keeping X/Y axes intact (#442). */
internal fun Map3d.withStoredZ(
    axis: data.parser.xdf.AxisDefinition,
    storedValue: (data.parser.xdf.AxisDefinition, Double) -> Double,
): Map3d = Map3d(
    xAxis.copyOf(),
    yAxis.copyOf(),
    Array(zAxis.size) { r -> Array(zAxis[r].size) { c -> storedValue(axis, zAxis[r][c]) } }
)

/** KFZW2 or KFZWOP2, the map the ECU reads with the intake cam switched ([CamTiming]), beside its page's own map. */
data class SwitchedTiming(
    val definition: TableDefinition,
    val original: Map3d,
    /** The map that is put on the page's axes: the file's, or a pasted one. */
    val source: Map3d,
    /** [source] on the page's axes, and what was typed into it or pulled for knock. */
    val calculated: Map3d? = null,
    val edits: CellEdits? = null,
    val knock: KfzwKnockOverlayResult? = null,
    val output: Map3d? = calculated?.with(edits)
) {
    val changed: Boolean get() = edits != null || source != original

    fun withCells(typed: Map3d): SwitchedTiming = copy(
        edits = calculated?.let { calc ->
            val current = calc.with(edits)
            val shown = output ?: current
            CellEdits.betweenDisplayed(calc, current, shown, typed)
        }
    )
}

/** Which maps a write of this page changes: [name], its second map, or both. */
internal fun timingMapsWritten(name: String, original: Map3d?, output: Map3d?, switched: SwitchedTiming?): String = when {
    switched?.changed != true -> name
    output == original -> "${name}2"
    else -> "$name and ${name}2"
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
    /** Why KFZW is not stretched to the target load typed on the page. */
    val loadAxisNote: String? = null,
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
    /** The map that is put on the axes above: the file's, or a pasted one. */
    val source: Map3d? = null,
    /** [source] on the axes above, and what was typed into it or pulled for knock. */
    val calculated: Map3d? = null,
    val edits: CellEdits? = null,
    val outputKfzw: Map3d? = null,
    val pastAxisNotice: String? = null,
    val singleUpwardExtrapolationWarning: String? = null,
    val canWriteSingle: Boolean = false,
    val switched: SwitchedTiming? = null,
    val showSwitched: Boolean = false,
    // Multi-switch mode state
    val switchMaps: List<Pair<Int, Pair<TableDefinition, Map3d>?>> = emptyList(),
    val discoveredDs1Maps: List<TableDefinition> = emptyList(),
    val activeSwitchIndex: Int = 0,
    val switchKfmiopScalarValue: Double = 400.0,
    val switchTargetMaxLoad: String = "400.0",
    val editedSwitchXAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val editedSwitchYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val activeSwitchOriginal: Map3d? = null,
    val activeSwitchCalculated: Map3d? = null,
    val activeSwitchIsEdited: Boolean = false,
    val activeSwitchOutput: Map3d? = null,
    /** All computed switch-map outputs keyed by switch list index. */
    val switchOutputs: Map<Int, Pair<TableDefinition, Map3d>> = emptyMap(),
    /** Source maps (with pastes) keyed by switch list index. */
    val switchSourcesByIndex: Map<Int, Map3d> = emptyMap(),
    val switchUpwardExtrapolationWarning: String? = null,
    val resolvedSwitchMapCount: Int = 0,
    val canWriteSwitch: Boolean = false,
    // Knock overlay
    val knockMarginFactor: Double = 1.0,
    val knockOverlay: KfzwKnockOverlayResult? = null,
    /** DS1 per-table knock overlays keyed by `zAxis.address`. */
    val ds1KnockOverlays: Map<Int, KfzwKnockOverlayResult> = emptyMap(),
    /** Sorted DS1 `mapSwitch` indices observed in the loaded logs. */
    val loggedDs1Switches: List<Int> = emptyList(),
    /** The map switches the definition has a KFZW table for: the ones knock can go to. */
    val ds1TableSwitches: List<Int> = emptyList(),
    /** The logged or picked switches and fuels the definition has no table for, or null. */
    val knockMissingTables: String? = null,
    val knockMixedWithoutCurve: Boolean = false,
    /** By table address, the switches a table's knock comes from where the logs did not run on its own. */
    val borrowedKnock: Map<Int, List<Int>> = emptyMap(),
    /** Selected DS1 switch indices for knock targeting (empty = auto from logged switches). */
    val selectedKnockSwitches: Set<Int> = emptySet(),
    /** When true on DS1 Knock, target all 10 map switches. */
    val knockAllSwitches: Boolean = false,
    /** Whether loaded logs contained `fnwue` cam-switch factor samples (for ME7 note). */
    val knockHasCamFactor: Boolean = true,
    /** The maps the knock is taken out of, KFZW and KFZW2 or the active switch map: other ones need the logs read again. */
    val knockMaps: List<TableDefinition> = emptyList(),
    val knockIsRead: Boolean = false,
    val knockAppliedNote: String? = null,
    /** The knock against the stock base ignition maps, on a definition that holds them. */
    val stockKnock: StockKnock? = null,
    // Write outcome
    val writeOutcome: BinWriteOutcome? = null
) {
    val kfzwMapConfigured: Boolean get() = kfzwPair != null
    val kfzwMapName: String? get() = kfzwPair?.first?.tableName
    val kfmiopMapConfigured: Boolean get() = kfmiopPair != null
    val kfmiopMapName: String? get() = kfmiopPair?.first?.tableName
    val originalKfzw: Map3d? get() = kfzwPair?.second
    val activeKnockTarget: Map3d? get() = if (useMultiSwitchMode) activeSwitchOutput else outputKfzw

    // Single-map mode shows one of the two timing maps at a time.
    private val shownSwitched: SwitchedTiming? get() = switched.takeIf { showSwitched }
    val shownName: String get() = if (shownSwitched != null) "KFZW2" else "KFZW"
    val shownOriginal: Map3d? get() = shownSwitched?.original ?: originalKfzw
    val shownIsEdited: Boolean get() = shownSwitched?.changed ?: (edits != null || source != originalKfzw)
    val shownOutput: Map3d? get() = shownSwitched.let { if (it != null) it.output else outputKfzw }
    val shownKnock: KfzwKnockOverlayResult? get() = shownSwitched.let { if (it != null) it.knock else knockOverlay }
    val writtenMaps: String get() = timingMapsWritten("KFZW", originalKfzw, outputKfzw, switched)
    /** What is missing for the write, whether or not a draft is open for it. */
    val writeOffReason: String? get() = when {
        if (useMultiSwitchMode) canWriteSwitch else canWriteSingle -> null
        !binLoaded -> "Load a BIN file to write."
        useMultiSwitchMode && resolvedSwitchMapCount == 0 -> "Add at least one switch map."
        useMultiSwitchMode -> "The target max load is too low for a switch map, or an axis is not valid."
        !kfzwMapConfigured && !kfmiopMapConfigured -> "Select both KFZW and KFMIOP map definitions."
        !kfzwMapConfigured -> "Select the KFZW map definition."
        !kfmiopMapConfigured -> "Select the KFMIOP map definition."
        else -> "The target max load or an axis is not valid."
    }
    val canApplyKnock: Boolean get() = knockIsRead && listOfNotNull(knockOverlay, switched?.knock).any { it.affectedCellCount > 0 }
}

/** What the logs' knock comes to on a DS1 map-switch car. */
private data class Ds1Knock(
    val logged: List<Int>,
    val chosen: Set<Int>,
    val overlays: Map<Int, KfzwKnockOverlayResult>,
    val missing: String?,
    val borrowed: Map<Int, List<Int>>,
)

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
    fun pastAxisNotice(source: Map3d, output: Map3d, loadHeld: Boolean = false): String? {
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
            // Kfzw.generateKfzw along load for a map calculated here, SharedAxisBatch.fill for one that shares the axis;
            // the edge is held along rpm either way.
            if (pastColumns > 0 && loadHeld) append(" Past the load axis: edge values held constant.")
            else if (pastColumns > 0) append(" Past the load axis: extrapolated linearly, floored at −13.5°.")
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
internal fun kfzwUpwardExtrapolationWarning(source: Map3d, output: Map3d, map: String = "KFZW"): String? {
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
        "Higher load normally requires less timing — verify $map (Calculated) before writing."
}

/**
 * Presentation ViewModel for KFZW ignition timing rescaling (both Single-Map and Multi-Switch modes),
 * shared-axis sibling resampling, DS1 switch-map discovery, and knock-retard overlay — scoped to
 * [CarSession].
 */
class KfzwViewModel(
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

    private val caps = session.ecuModule.workflow.capabilities
    private val isDs1MapSwitch = caps.hasDs1FlexMapSwitch

    private val knockGeneration = AtomicLong(0L)
    private var knockJob: Job? = null
    private var lastKnockFiles: List<File> = emptyList()
    /** What the knock overlay was read with besides the logs and its target: the maps the knock split goes by. */
    private var knockSplitRead: List<Any?>? = null

    // Mode toggle state
    private var lastHasSwitchMaps: Boolean = session.calibration.kfzwSwitchMapCount() > 0
    private var forceMultiSwitch: Boolean = caps.defaultForceMultiSwitchKfzw && lastHasSwitchMaps

    // Shared-axis sync state
    private var kfmiopSyncXAxis: Array<Double>? = null
    private var kfmiopSyncYAxis: Array<Double>? = null

    // Single-map mutable tracking
    private var lastKfzwPair: Pair<TableDefinition, Map3d>? = null
    /** The file the single-map copies were taken from. */
    private var singleFile: File? = null
    private var lastKfmiopIsScalar: Boolean = false
    private var lastSingleKfmiopScalarValue: Double = Double.NaN
    private var singleTargetMaxLoad: String = "0.0"
    private var editedXAxis: Array<Array<Double>> = arrayOf(emptyArray())
    private var editedYAxis: Array<Array<Double>> = arrayOf(emptyArray())
    private var source: Map3d? = null
    private var edits: CellEdits? = null

    // KFZW2 beside it
    private val camSwitches = caps.hasCamSwitchedTiming
    private var lastSwitched: Pair<TableDefinition, Map3d>? = null
    private var switchedSource: Map3d? = null
    private var switchedEdits: CellEdits? = null
    private var showSwitched = false
    private var switchedKnock: KfzwKnockOverlayResult? = null

    // Multi-switch mutable tracking (#199: mapSource-scoped copies)
    private var activeSwitchIndex: Int = 0
    private var lastSwitchKfmiopScalarValue: Double = Double.NaN
    private var switchTargetMaxLoad: String = "400.0"

    /**
     * Whether a load target was typed or passed on. Until then the maps stand on the file's load axis: the field opens
     * on what the file holds, and a single-value KFMIOP there is a limit, not an axis anyone asked for.
     */
    private var singleTargetGiven = false
    private var switchTargetGiven = false
    private var lastFirstSwitchMap: Map3d? = null
    private var editedSwitchXAxis: Array<Array<Double>> = arrayOf(emptyArray())
    private var editedSwitchYAxis: Array<Array<Double>> = arrayOf(emptyArray())
    private var useCustomSwitchAxes: Boolean = false
    private var switchSources: Map<Int, Map3d> = emptyMap()
    /** Each switch map as the file held it when its source was taken: the page outlives a write, the copy must not. */
    private var switchFileMaps: Map<Int, Map3d> = emptyMap()
    private var switchEdits: Map<Int, CellEdits> = emptyMap()
    private var switchDefs: Map<Int, TableDefinition> = emptyMap()
    private var lastBin: File? = session.calibration.state.value.binFile?.canonicalFile
    private var lastCalculatedSwitchMaps: Map<Int, Map3d?> = emptyMap()
    private var lastComputedOutputs: Map<Int, Map3d?> = emptyMap()

    // Knock overlay state
    private var knockMarginFactor: Double = 1.0
    private var knockOverlay: KfzwKnockOverlayResult? = null
    private var ds1KnockOverlays: Map<Int, KfzwKnockOverlayResult> = emptyMap()
    private var loggedDs1Switches: List<Int> = emptyList()
    private var knockMissingTables: String? = null
    private var knockBlendCurve: BlendCurve? = null
    private var borrowedKnock: Map<Int, List<Int>> = emptyMap()
    private var selectedKnockSwitches: Set<Int> = emptySet()
    private var knockAllSwitches: Boolean = false
    /** The logs [selectedKnockSwitches] were ticked for. */
    private var knockSwitchesPickedFor: List<File> = emptyList()
    /** The switches the tuner ticked, as against those the logs ticked: only these can stay ticked for other logs. */
    private var tunerKnockPicks: Set<Int> = emptySet()
    /** The logs changed and have not been read for their switches yet. */
    private var knockPicksAwaitLogs = false
    private var knockHasCamFactor: Boolean = true
    private var knockMaps: List<TableDefinition> = emptyList()
    private var knockIsRead = false
    private var knockAppliedNote: String? = null
    private var stockKnock: StockKnock? = null
    private var stockMaps: StockIgnitionMaps? = null
    private var stockMapsFor: Pair<List<Pair<TableDefinition, Map3d>>, domain.model.sharedaxis.AxisFamilies>? = null
    private var propagatedFromKfmiop = false
    private var rpmAxisFromKfmiop = false
    private var med17Axes: Med17TorqueAxisPlan? = null

    internal fun useMed17Axes(plan: Med17TorqueAxisPlan?) {
        if (med17Axes?.replacements == plan?.replacements) return
        med17Axes = plan
        rebuildState()
    }

    /** A load axis typed or pasted since the target: taking the target back leaves it. */
    private var typedLoad = false
    private var typedSwitchLoad = false
    /** The load axis was typed, pasted or taken from KFMIOP by hand: see [dropLeftoverLoadAxis]. */
    private var singleAxisAsked = false
    private var switchAxisAsked = false
    /** What a knock write left in each map, and the logs it came from. */
    private val knockPulled = mutableMapOf<Int, Pair<List<File>, Map3d>>()
    /** The load axis here is one the map only shares: it is filled as the write fills a sharer, not extrapolated. */
    private var loadHeld = false
    private var followsLoad = false
    private var followsRpm = false
    /** What KFMIOP last passed: the same again leaves an axis typed here since as it is. */
    private var passedLoad: Array<Double>? = null
    private var passedRpm: Array<Double>? = null

    private val _uiState = MutableStateFlow(KfzwUiState(isDs1MapSwitch = isDs1MapSwitch))
    val uiState: StateFlow<KfzwUiState> = _uiState.asStateFlow()

    init {
        rebuildState()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { calibration ->
                rebuildState()
                if (lastKnockFiles.isNotEmpty() && knockSplitInputs(calibration.tables) != knockSplitRead) {
                    knockOverlay = null
                    switchedKnock = null
                    refreshKnockOverlay(lastKnockFiles)
                } else if (isDs1MapSwitch && _uiState.value.useMultiSwitchMode && lastKnockFiles.isNotEmpty() &&
                    knockBlendCurve != Ds1BlendCurves.from(calibration.tables)[BlendKind.IGNITION]
                ) {
                    refreshKnockOverlay(lastKnockFiles)
                }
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
        _uiState.update { it.copy(writeOutcome = null) }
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
        singleAxisAsked = true
        singleTargetMaxLoad = value
        singleTargetGiven = true
        rebuildState()
    }

    /** [sharedOnly]: the breakpoints were typed on another map of the same storage. */
    fun updateSingleXAxis(newData: Array<Array<Double>>, sharedOnly: Boolean = false) {
        typedLoad = true
        singleAxisAsked = true
        followsLoad = false
        loadHeld = sharedOnly
        editedXAxis = newData
        rebuildState()
    }

    fun updateSingleYAxis(newData: Array<Array<Double>>) {
        rpmAxisFromKfmiop = false
        followsRpm = false
        editedYAxis = newData
        rebuildState()
    }

    /** Takes the cells the user typed into the calculated table that is shown. */
    fun updateSingleCalculated(typed: Map3d) {
        val state = _uiState.value
        if (showSwitched) switchedEdits = state.switched?.withCells(typed)?.edits
        else edits = state.calculated?.let { calc ->
            val current = calc.with(state.edits)
            val shown = state.outputKfzw ?: current
            CellEdits.betweenDisplayed(calc, current, shown, typed)
        }
        rebuildState()
    }

    /** Takes back what was typed, pasted or pulled for knock in the table that is shown; the axes stay. */
    fun resetSingle() {
        _uiState.value.shownOriginal?.let { setShown(Map3d(it)) }
        knockAppliedNote = null
        rebuildState()
    }

    private fun setShown(map: Map3d) {
        if (showSwitched) {
            switchedSource = map
            switchedEdits = null
        } else {
            source = map
            edits = null
        }
    }

    /** Shows KFZW2, the map for the switched cam, in the place of KFZW. */
    fun showSwitched(show: Boolean) {
        showSwitched = show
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
        synchronized(pageLock) {
            val native = _uiState.value.originalKfzw?.yAxis
            rescaleOrCopySyncAxis(native, syncAxis)?.let {
                rpmAxisFromKfmiop = true
                editedYAxis = arrayOf(it)
                rebuildState()
            }
        }
    }

    fun applySyncXAxisToSingle(syncAxis: Array<Double>) {
        synchronized(pageLock) {
            val native = _uiState.value.originalKfzw?.xAxis
            rescaleOrCopySyncAxis(native, syncAxis, allowLengthRescale = !isDs1MapSwitch)?.let {
                // Ticking Keep or resetting the target takes it back, as it does an axis that followed by itself.
                propagatedFromKfmiop = true
                singleAxisAsked = true
                editedXAxis = arrayOf(it)
                _uiState.update { state -> state.copy(loadAxisNote = null) }
                rebuildState()
            }
        }
    }

    /** [loadTyped] and [rpmTyped]: the page takes that pasted row to the axis's whole family, so no row is kept here. */
    fun pasteSingleMap(pasted: Map3d, loadTyped: Boolean = false, rpmTyped: Boolean = false): String? {
        val base = _uiState.value.shownOriginal
        return when {
            base == null -> "No KFZW map is loaded"
            pasted.yAxis.size != base.yAxis.size || pasted.xAxis.size != base.xAxis.size ->
                "Pasted map is ${pasted.yAxis.size}×${pasted.xAxis.size} (rows × columns) but the ${_uiState.value.shownName} in the BIN is " +
                    "${base.yAxis.size}×${base.xAxis.size}; rescale it to the same number of breakpoints first"
            else -> {
                val snapped = pasted.snappedTo(base)
                setShown(snapped)
                singleAxisAsked = true
                editedXAxis = arrayOf((if (loadTyped) base.xAxis else snapped.xAxis).copyOf())
                editedYAxis = arrayOf((if (rpmTyped) base.yAxis else snapped.yAxis).copyOf())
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
        switchAxisAsked = true
        switchTargetMaxLoad = value
        switchTargetGiven = true
        val newMax = value.parseDecimalOrNull()
        val firstMap = lastFirstSwitchMap
        if (newMax != null && firstMap != null && firstMap.xAxis.size >= 2 && newMax > firstMap.xAxis.first()) {
            editedSwitchXAxis = arrayOf(RescaleAxis.rescaleAxis(firstMap.xAxis, newMax))
        }
        rebuildState()
    }

    fun updateSwitchXAxis(newX: Array<Array<Double>>, sharedOnly: Boolean = false) {
        typedSwitchLoad = true
        switchAxisAsked = true
        followsLoad = false
        loadHeld = sharedOnly
        editedSwitchXAxis = newX
        useCustomSwitchAxes = true
        newX.firstOrNull()?.lastOrNull()?.let { switchTargetMaxLoad = it.toString() }
        switchTargetGiven = true
        rebuildState()
    }

    fun updateSwitchYAxis(newY: Array<Array<Double>>) {
        rpmAxisFromKfmiop = false
        followsRpm = false
        editedSwitchYAxis = newY
        rebuildState()
    }

    fun applySyncXAxisToSwitch(syncAxis: Array<Double>) {
        synchronized(pageLock) {
            val native = lastFirstSwitchMap?.xAxis
            rescaleOrCopySyncAxis(native, syncAxis)?.let {
                propagatedFromKfmiop = true
                switchAxisAsked = true
                editedSwitchXAxis = arrayOf(it)
                useCustomSwitchAxes = true
                switchTargetMaxLoad = it.last().toString()
                switchTargetGiven = true
                _uiState.update { state -> state.copy(loadAxisNote = null) }
                rebuildState()
            }
        }
    }

    fun applySyncYAxisToSwitch(syncAxis: Array<Double>) {
        synchronized(pageLock) {
            val native = lastFirstSwitchMap?.yAxis
            rescaleOrCopySyncAxis(native, syncAxis)?.let {
                rpmAxisFromKfmiop = true
                editedSwitchYAxis = arrayOf(it)
                rebuildState()
            }
        }
    }

    /** Takes the cells the user typed into the calculated table of the active switch map. */
    fun updateSwitchCalculated(typed: Map3d) {
        typeIntoSwitch(_uiState.value, typed)
        rebuildState()
    }

    private fun typeIntoSwitch(state: KfzwUiState, typed: Map3d) {
        val calc = state.activeSwitchCalculated
        val current = calc?.with(switchEdits[state.activeSwitchIndex])
        val shown = state.activeSwitchOutput ?: current
        val typedEdits = if (calc != null && current != null && shown != null) {
            CellEdits.betweenDisplayed(calc, current, shown, typed)
        } else null
        switchEdits = if (typedEdits == null) switchEdits - state.activeSwitchIndex else switchEdits + (state.activeSwitchIndex to typedEdits)
    }

    /** Takes back what was typed, pasted or pulled for knock in the active switch map; the axes stay. */
    fun resetSwitch() {
        val state = _uiState.value
        state.activeSwitchOriginal?.let { setSwitch(state.activeSwitchIndex, Map3d(it)) }
        knockAppliedNote = null
        rebuildState()
    }

    private fun setSwitch(index: Int, map: Map3d) {
        switchSources = switchSources + (index to map)
        switchEdits = switchEdits - index
    }

    fun pasteSwitchMap(pasted: Map3d, loadTyped: Boolean = false, rpmTyped: Boolean = false): String? {
        val base = _uiState.value.activeSwitchOriginal
        val idx = _uiState.value.activeSwitchIndex
        return when {
            base == null -> "No active KFZW switch map is loaded"
            pasted.yAxis.size != base.yAxis.size || pasted.xAxis.size != base.xAxis.size ->
                "Pasted map is ${pasted.yAxis.size}×${pasted.xAxis.size} (rows × columns) but the active KFZW map is " +
                    "${base.yAxis.size}×${base.xAxis.size}; rescale it to the same number of breakpoints first"
            else -> {
                val snapped = pasted.snappedTo(base)
                setSwitch(idx, snapped)
                typedSwitchLoad = true
                switchAxisAsked = true
                editedSwitchXAxis = arrayOf((if (loadTyped) base.xAxis else snapped.xAxis).copyOf())
                editedSwitchYAxis = arrayOf((if (rpmTyped) base.yAxis else snapped.yAxis).copyOf())
                useCustomSwitchAxes = true
                switchTargetMaxLoad = editedSwitchXAxis[0].last().toString()
                switchTargetGiven = true
                rebuildState()
                null
            }
        }
    }

    // ── Knock Retard Overlay ──────────────────────────────────────────────

    /**
     * A load axis that nobody typed here, while KFMIOP brings none into the write, is left over from a target since taken
     * back: the maps stand on the file's again, and nothing of the axis is written.
     */
    internal fun dropLeftoverLoadAxis() {
        synchronized(pageLock) {
            fun left(edited: Array<Array<Double>>, file: Array<Double>) =
                edited.firstOrNull()?.let { it.isNotEmpty() && !it.contentEquals(file) } == true
            var dropped = false
            val file = _uiState.value.originalKfzw?.xAxis
            if (!singleAxisAsked && file != null && left(editedXAxis, file)) {
                editedXAxis = arrayOf(file.copyOf())
                dropped = true
            }
            val first = lastFirstSwitchMap
            if (!switchAxisAsked && first != null && left(editedSwitchXAxis, first.xAxis)) {
                editedSwitchXAxis = arrayOf(first.xAxis.copyOf())
                useCustomSwitchAxes = false
                switchTargetGiven = false
                switchTargetMaxLoad = first.xAxis.lastOrNull()?.toString() ?: switchTargetMaxLoad
                dropped = true
            }
            if (!dropped) return
            propagatedFromKfmiop = false
            followsLoad = false
            loadHeld = false
            passedLoad = null
            rebuildState()
        }
    }

    /**
     * Takes KFMIOP's recalculated breakpoints where this map reads the same axis storage, and gives them up where [load] or
     * [rpm] (storage address to breakpoints) no longer names it. Called before [applyTargetLoad], which moves only an
     * axis of the map's own.
     */
    internal fun followKfmiopAxes(load: Pair<Int, Array<Double>>?, rpm: Pair<Int, Array<Double>>?) {
        val shown = _uiState.value
        val multi = shown.useMultiSwitchMode
        val definition = if (multi) shown.switchMaps.firstNotNullOfOrNull { it.second }?.first else shown.kfzwPair?.first
        val native = (if (multi) lastFirstSwitchMap else shown.originalKfzw) ?: return
        val newLoad = load?.takeIf { it.first != 0 && definition?.xAxis?.address == it.first && native.xAxis.size == it.second.size }?.second
        val newRpm = rpm?.takeIf { it.first != 0 && definition?.yAxis?.address == it.first && native.yAxis.size == it.second.size }?.second
        val loadMoved = !newLoad.contentEquals(passedLoad)
        val rpmMoved = !newRpm.contentEquals(passedRpm)
        if (!loadMoved && !rpmMoved) return
        passedLoad = newLoad
        passedRpm = newRpm
        synchronized(pageLock) {
            val file = (if (multi) lastFirstSwitchMap else _uiState.value.originalKfzw) ?: return
            val x = if (loadMoved) newLoad ?: file.xAxis.takeIf { followsLoad } else null
            val y = if (rpmMoved) newRpm ?: file.yAxis.takeIf { followsRpm } else null
            if (loadMoved) {
                if (newLoad != null) {
                    singleAxisAsked = false
                    switchAxisAsked = false
                }
                followsLoad = newLoad != null
                loadHeld = followsLoad
            }
            if (rpmMoved) followsRpm = newRpm != null
            x?.let {
                if (multi) {
                    editedSwitchXAxis = arrayOf(it.copyOf())
                    useCustomSwitchAxes = followsLoad
                    switchTargetMaxLoad = it.last().toString()
                    switchTargetGiven = followsLoad
                } else editedXAxis = arrayOf(it.copyOf())
            }
            y?.let { if (multi) editedSwitchYAxis = arrayOf(it.copyOf()) else editedYAxis = arrayOf(it.copyOf()) }
            if (session.calibration.state.value.binLoaded) rebuildState()
        }
    }

    /**
     * Propagates a unified Target load ceiling from [TorqueTimingViewModel] onto KFZW (single & switch modes).
     * [keepTyped]: a target passed before, for maps that came since. A load axis typed after it stays.
     */
    internal fun applyTargetLoad(targetMaxLoad: Double?, keepTyped: Boolean = false) {
        val shown = _uiState.value
        val moved = if (shown.useMultiSwitchMode) shown.switchMaps.firstNotNullOfOrNull { it.second }?.first else shown.kfzwPair?.first
        val leftOut = targetMaxLoad?.takeIf { it.isFinite() && !followsLoad }?.let { session.binWriter.loadAxisLeftOut(moved, it) }
        _uiState.update { it.copy(loadAxisNote = leftOut) }
        val cal = session.calibration.state.value
        val inputKfmiop = session.calibration.findMap(CalibrationMapSlot.KFMIOP)?.second
        val isScalar = inputKfmiop != null && inputKfmiop.xAxis.isEmpty() && inputKfmiop.yAxis.isEmpty()
        // A write puts the new file here from its own thread. The file's axis is read and used under the rebuild's lock,
        // or the old file's goes back over it and the next write carries this map on it.
        synchronized(pageLock) {
            val native = _uiState.value.originalKfzw?.xAxis
            val firstSwitch = lastFirstSwitchMap
            if (targetMaxLoad == null || !targetMaxLoad.isFinite() || targetMaxLoad <= 0.0 || leftOut != null) {
                if (rpmAxisFromKfmiop) {
                    rpmAxisFromKfmiop = false
                    _uiState.value.originalKfzw?.yAxis?.let { editedYAxis = arrayOf(it.copyOf()) }
                    firstSwitch?.let { editedSwitchYAxis = arrayOf(it.yAxis.copyOf()) }
                    if (cal.binLoaded) rebuildState()
                }
                if (!propagatedFromKfmiop) return
                propagatedFromKfmiop = false
                if (isScalar) {
                    singleTargetMaxLoad = inputKfmiop!!.zAxis.firstOrNull()?.firstOrNull()?.toString() ?: singleTargetMaxLoad
                    singleTargetGiven = false
                } else if (native != null && !followsLoad && !typedLoad) {
                    editedXAxis = arrayOf(native.copyOf())
                }
                if (firstSwitch != null && !followsLoad && !typedSwitchLoad) {
                    useCustomSwitchAxes = false
                    switchTargetGiven = false
                    switchTargetMaxLoad = if (isScalar) {
                        inputKfmiop!!.zAxis.firstOrNull()?.firstOrNull()?.toString() ?: switchTargetMaxLoad
                    } else {
                        firstSwitch.xAxis.lastOrNull()?.toString() ?: switchTargetMaxLoad
                    }
                    editedSwitchXAxis = arrayOf(firstSwitch.xAxis.copyOf())
                }
                if (cal.binLoaded) rebuildState()
                return
            }
            propagatedFromKfmiop = true
            val formatted = targetMaxLoad.toString()
            if (keepTyped && singleAxisAsked) {
                // Typed for this target already.
            } else if (isScalar) {
                singleAxisAsked = false
                singleTargetMaxLoad = formatted
                singleTargetGiven = true
            } else if (!followsLoad && native != null && native.size >= 2 && native.last() > native.first() && targetMaxLoad > native.first()) {
                loadHeld = false
                singleAxisAsked = false
                typedLoad = false
                editedXAxis = arrayOf(RescaleAxis.rescaleAxis(native, targetMaxLoad))
            }
            if (!(keepTyped && switchAxisAsked) && !followsLoad && firstSwitch != null && firstSwitch.xAxis.size >= 2 &&
                targetMaxLoad > firstSwitch.xAxis.first()
            ) {
                loadHeld = false
                switchAxisAsked = false
                typedSwitchLoad = false
                useCustomSwitchAxes = false
                switchTargetMaxLoad = formatted
                switchTargetGiven = true
                editedSwitchXAxis = arrayOf(RescaleAxis.rescaleAxis(firstSwitch.xAxis, targetMaxLoad))
            }
            if (cal.binLoaded) rebuildState()
        }
    }

    /** Selects the DS1 switch map matching [fuel] ("Gasoline"/"Ethanol") and switch index [slot] (0..9). */
    fun selectDs1FuelAndSwitch(fuel: String, slot: Int) {
        val state = _uiState.value
        val needle = "$fuel $slot"
        val idx = state.switchMaps.firstOrNull { (_, pair) ->
            pair?.first?.tableName?.contains(needle, ignoreCase = true) == true
        }?.first ?: return
        setActiveSwitchIndex(idx)
    }

    fun toggleKnockSwitch(switchIndex: Int) {
        val ticked = selectedKnockSwitches.ifEmpty { loggedDs1Switches.toSet() }
        pickKnockSwitches(if (switchIndex in ticked && ticked.size > 1) ticked - switchIndex else ticked + switchIndex)
    }

    /** The tuner leaves [switches] ticked. An empty set is not a choice: the last tick stays. */
    fun pickKnockSwitches(switches: Set<Int>) {
        if (switches.isEmpty()) return
        val before = selectedKnockSwitches.ifEmpty { loggedDs1Switches.toSet() }
        tunerKnockPicks = tunerKnockPicks + (switches - before) - (before - switches)
        selectedKnockSwitches = switches
        knockAllSwitches = false
        rebuildState()
        refreshKnockOverlay(lastKnockFiles)
    }

    fun setKnockAllSwitches(all: Boolean) {
        if (knockAllSwitches == all) return
        knockAllSwitches = all
        rebuildState()
        refreshKnockOverlay(lastKnockFiles)
    }

    fun setKnockMarginFactor(factor: Double) {
        if (knockMarginFactor == factor) return
        knockMarginFactor = factor
        rebuildState()
        refreshKnockOverlay(lastKnockFiles)
    }

    private fun knockSplitInputs(tables: List<Pair<TableDefinition, Map3d>>): List<Any?>? =
        Me7IatKnockSplit.inputsOf(tables).takeIf {
            session.ecuModule.workflow.capabilities.intakeTempWritesKfzwwlnm
        }

    fun refreshKnockOverlay(files: List<File>) {
        lastKnockFiles = files
        val gen = knockGeneration.incrementAndGet()
        knockJob?.cancel()
        // Other logs start on the switches they ran on, unless they ran on some the tuner had ticked: then those stay
        // ticked and the rest go. No files is the moment in which the page has not listed its logs yet.
        if (files.isNotEmpty() && files != knockSwitchesPickedFor) {
            knockSwitchesPickedFor = files
            knockPicksAwaitLogs = true
            selectedKnockSwitches = emptySet()
            loggedDs1Switches = emptyList()
        }
        val state = _uiState.value
        val target = state.activeKnockTarget
        val stock = stockMaps
        knockIsRead = false
        if ((target == null && stock == null) || files.isEmpty()) {
            stockKnock = null
            knockOverlay = null
            switchedKnock = null
            ds1KnockOverlays = emptyMap()
            loggedDs1Switches = emptyList()
            knockMissingTables = null
            borrowedKnock = emptyMap()
            knockHasCamFactor = true
            rebuildState()
            return
        }
        rebuildState()
        val maps = _uiState.value.knockMaps
        val switchedTarget = _uiState.value.switched?.output
        val platform = session.context.family
        val margin = knockMarginFactor
        val useDs1Partition = isDs1MapSwitch && state.useMultiSwitchMode
        val calTables = session.calibration.state.value.tables
        knockBlendCurve = if (useDs1Partition) Ds1BlendCurves.from(calTables)[BlendKind.IGNITION] else null
        knockSplitRead = knockSplitInputs(calTables)
        val policy = session.ecuModule.writeTargetPolicy
        val chosenSwitches = selectedKnockSwitches
        val carriedPicks = tunerKnockPicks.takeIf { knockPicksAwaitLogs }
        val allSwitches = knockAllSwitches
        val workspace = session.workspace.state.value
        val headers = LogHeaderConfig(workspace.logHeaders, workspace.med17LogHeaders)
        val splitKfzw = (state.originalKfzw ?: target).takeIf {
            Me7IatKnockSplit.applies(session.ecuModule.workflow.capabilities.intakeTempWritesKfzwwlnm, calTables)
        }
        knockJob = viewModelScope.launch {
            try {
                val stockResult = stock?.let { maps ->
                    runCatching { Med17StockIgnition.knock(maps, PlantLogLoader.loadFiles(files, platform, headers = headers), margin) }.getOrNull()
                }
                val result = if (stock != null || target == null) null else runCatching {
                    if (splitKfzw == null) {
                        session.logs.analyzeKfzwKnockFiles(
                            files = files,
                            platform = platform,
                            target = target,
                            switchedTarget = switchedTarget,
                            safetyMarginFactor = margin
                        )
                    } else {
                        val samples = Me7IatKnockSplit.split(PlantLogLoader.loadFiles(files, platform, headers = headers), splitKfzw, calTables).baseSamples
                        KfzwKnockOverlay.analyzeBoth(samples, target, switchedTarget, margin)
                    }
                }.getOrNull()
                val ds1Result = if (useDs1Partition) {
                    runCatching {
                        val samples = PlantLogLoader.loadFiles(files, platform, headers = headers)
                        val loggedSw = KfzwKnockOverlay.loggedDs1Switches(samples)
                        val chosen = carriedPicks?.intersect(loggedSw.toSet()) ?: chosenSwitches
                        val shownTables = calTables.map { table ->
                            state.switchOutputs.values.firstOrNull { it.first.zAxis.address == table.first.zAxis.address }
                                ?.let { table.first to it.second } ?: table
                        }
                        val overlays = KfzwKnockOverlay.analyzeDs1KnockSamples(
                            policy = policy,
                            tables = shownTables,
                            samples = samples,
                            selectedSwitches = chosen,
                            allSwitches = allSwitches,
                            safetyMarginFactor = margin
                        )
                        val missing = KfzwKnockOverlay.missingDs1KnockTables(policy, calTables, samples, chosen, allSwitches)
                        val borrowed = KfzwKnockOverlay.borrowedDs1Knock(policy, shownTables, samples, chosen, allSwitches)
                        Ds1Knock(loggedSw, chosen, overlays, missing, borrowed)
                    }.getOrNull()
                } else null
                if (gen == knockGeneration.get()) {
                    knockOverlay = result?.atRest
                    switchedKnock = result?.switched
                    knockHasCamFactor = result?.switched?.let { it.samplesWithoutCam < it.totalSamples || it.totalSamples == 0 } ?: true
                    stockKnock = stockResult
                    if (ds1Result != null) {
                        val (logged, chosen, overlays, missing, borrowed) = ds1Result
                        knockMissingTables = missing
                        borrowedKnock = borrowed
                        // The reading against the map on screen would send this knock to another switch's table.
                        if (overlays.isEmpty() && missing != null) knockOverlay = null
                        if (carriedPicks != null) {
                            tunerKnockPicks = chosen
                            selectedKnockSwitches = chosen
                            knockPicksAwaitLogs = false
                        }
                        loggedDs1Switches = logged
                        ds1KnockOverlays = overlays
                    } else {
                        ds1KnockOverlays = emptyMap()
                        loggedDs1Switches = emptyList()
                        knockMissingTables = stockResult?.missingLine
                        borrowedKnock = emptyMap()
                    }
                    knockMaps = maps
                    knockIsRead = true
                    rebuildState()
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    /** Returns the knock-pulled `(def, proposedMap)` list for the Knock pill's one atomic write. */
    internal fun knockWriteCandidates(): List<Pair<TableDefinition, Map3d>> {
        val state = _uiState.value
        if (!state.knockIsRead) return emptyList()
        state.stockKnock?.let { stock ->
            return stock.targets.mapNotNull { target ->
                val overlay = stock.overlays.getValue(target.definition.zAxis.address)
                if (alreadyPulled(target.definition, overlay)) return@mapNotNull null
                target.definition to pulled(target.definition, target.map, overlay)
            }
        }
        if (state.isDs1MapSwitch && state.useMultiSwitchMode && state.ds1KnockOverlays.isNotEmpty()) {
            return state.switchOutputs.values.mapNotNull { (def, currentMap) ->
                val ov = state.ds1KnockOverlays[def.zAxis.address]?.takeIf { it.isOn(currentMap) } ?: return@mapNotNull null
                if (ov.affectedCellCount == 0 || alreadyPulled(def, ov)) return@mapNotNull null
                def to pulled(def, currentMap, ov)
            }
        }
        // Switch maps with no table per switch: the knock was read against the map being shown, so that one takes it.
        if (state.useMultiSwitchMode) {
            val (def, currentMap) = state.switchOutputs[state.activeSwitchIndex] ?: return emptyList()
            val ov = state.knockOverlay?.takeIf { it.affectedCellCount > 0 && !alreadyPulled(def, it) } ?: return emptyList()
            return listOf(def to pulled(def, currentMap, ov))
        }
        return buildList {
            val ov = state.knockOverlay
            val def = state.kfzwPair?.first
            val base = state.outputKfzw
            if (ov != null && ov.affectedCellCount > 0 && def != null && base != null && !alreadyPulled(def, ov)) {
                add(def to pulled(def, base, ov))
            }
            val swOv = state.switched?.knock
            val swDef = state.switched?.definition
            val swBase = state.switched?.output
            if (swOv != null && swOv.affectedCellCount > 0 && swDef != null && swBase != null && !alreadyPulled(swDef, swOv)) {
                add(swDef to pulled(swDef, swBase, swOv))
            }
        }
    }

    /** [map] with [overlay]'s knock taken out, at what [definition] can store. */
    private fun pulled(definition: TableDefinition, map: Map3d, overlay: KfzwKnockOverlayResult): Map3d =
        KfzwKnockOverlay.applySafeKnockRetard(map, overlay, KfzwKnockOverlay.storable(definition.zAxis, session.binWriter::storedValue))

    /** The open file's map of [definition], also where only the stock-map search knows it. */
    internal fun knockFileMap(definition: TableDefinition): Map3d? {
        val address = definition.zAxis.address
        return session.calibration.state.value.tables.firstOrNull { it.first.zAxis.address == address }?.second
            ?: stockMaps?.maps?.firstOrNull { it.definition.zAxis.address == address }?.map
    }

    /** Whether an axis of [map] is not the [file]'s because KFMIOP's changes moved it, and not the tuner here. */
    internal fun standsOnKfmiopsAxes(map: Map3d, file: Map3d): Boolean = synchronized(pageLock) {
        if (med17Axes?.replacements?.isNotEmpty() == true) {
            return@synchronized !map.xAxis.contentEquals(file.xAxis) || !map.yAxis.contentEquals(file.yAxis)
        }
        val loadAsked = if (_uiState.value.useMultiSwitchMode) switchAxisAsked else singleAxisAsked
        (!loadAsked && !map.xAxis.contentEquals(file.xAxis)) || (followsRpm && !map.yAxis.contentEquals(file.yAxis))
    }

    /** Keeps what a knock write left in each map, so that the same logs don't pull the same cells a second time. */
    internal fun recordKnockWrite(written: List<Pair<TableDefinition, Map3d>>) {
        written.forEach { (def, map) -> knockPulled[def.zAxis.address] = lastKnockFiles to Map3d(map) }
        rebuildState()
    }

    internal fun knockAlreadyWritten(): Boolean = knockPulled.values.any { it.first == lastKnockFiles }

    /** Whether the file still holds, in every knocking cell, what these logs' retard left there or less. */
    private fun alreadyPulled(definition: TableDefinition, overlay: KfzwKnockOverlayResult): Boolean {
        val (files, written) = knockPulled[definition.zAxis.address] ?: return false
        if (files != lastKnockFiles) return false
        val file = knockFileMap(definition) ?: return false
        return overlay.cells.indices.all { r ->
            overlay.cells[r].indices.all { c ->
                overlay.cells[r][c].suggestedRetardDeg <= 0.0 || file.zAxis[r][c] <= written.zAxis[r][c] + 1e-6
            }
        }
    }

    fun applyKnockRetard() {
        val state = _uiState.value
        val ov = state.knockOverlay ?: return
        val switchedOv = state.switched?.knock
        if (!state.canApplyKnock) return
        val baseMap = state.activeKnockTarget ?: return
        val definition = if (state.useMultiSwitchMode) state.switchOutputs[state.activeSwitchIndex]?.first else state.kfzwPair?.first
        if (definition == null) return
        val pulled = pulled(definition, baseMap, ov)
        if (state.useMultiSwitchMode) {
            if (state.isDs1MapSwitch && state.ds1KnockOverlays.isNotEmpty()) {
                for ((idx, pair) in state.switchOutputs) {
                    val slotOv = state.ds1KnockOverlays[pair.first.zAxis.address] ?: continue
                    if (slotOv.affectedCellCount == 0) continue
                    val calc = lastCalculatedSwitchMaps[idx] ?: continue
                    val current = calc.with(switchEdits[idx])
                    val shown = lastComputedOutputs[idx] ?: current
                    val slotPulled = pulled(pair.first, shown, slotOv)
                    val slotEdits = CellEdits.betweenDisplayed(calc, current, shown, slotPulled)
                    switchEdits = if (slotEdits == null) switchEdits - idx else switchEdits + (idx to slotEdits)
                }
            } else {
                typeIntoSwitch(state, pulled)
            }
        } else {
            edits = state.calculated?.let { calc ->
                val current = calc.with(state.edits)
                val shown = state.outputKfzw ?: current
                CellEdits.betweenDisplayed(calc, current, shown, pulled)
            }
            val switchedOutput = state.switched?.output
            if (switchedOv != null && switchedOutput != null) {
                switchedEdits = state.switched.withCells(pulled(state.switched.definition, switchedOutput, switchedOv)).edits
            }
        }
        val maxPull = listOfNotNull(ov, switchedOv).flatMap { o -> o.cells.flatMap { it.asList() } }.maxOfOrNull { it.suggestedRetardDeg } ?: 0.0
        val pulledCells = if (switchedOv == null) "${ov.affectedCellCount} cell(s) "
            else "${ov.affectedCellCount} cell(s) of KFZW and ${switchedOv.affectedCellCount} of KFZW2 "
        knockAppliedNote = "Applied safe knock retard to $pulledCells" +
            "(max pull ${String.format(Locale.ROOT, "%.2f", maxPull)}°)"
        rebuildState()
    }

    // ── Writes ────────────────────────────────────────────────────────────

    internal fun recordWriteOutcome(outcome: BinWriteOutcome?) {
        if (outcome is BinWriteOutcome.Success) {
            propagatedFromKfmiop = false
        }
        _uiState.update { it.copy(writeOutcome = outcome) }
    }

    internal fun currentSwitchOutputs(): Map<Int, Pair<TableDefinition, Map3d>> =
        _uiState.value.switchOutputs

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    // ── State Projection ──────────────────────────────────────────────────

    private fun rebuildState() {
        synchronized(pageLock) { rebuildStateLocked() }
    }

    private fun rebuildStateLocked() {
        val cal = session.calibration.state.value
        // The open BIN changes before its tables arrive: when revisions switch quickly, StateFlow can conflate the
        // intermediate mapSource change away. Comparing binFile (excepting FirstDraftWrite) catches it (#471).
        val openedBin = cal.binFile?.canonicalFile
        val otherBin = openedBin != null && lastBin != null && openedBin != lastBin &&
            cal.firstDraftWrite?.moves(lastBin, openedBin) != true
        if (openedBin != null) lastBin = openedBin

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
            singleTargetGiven = false
        }

        // #199 / #471: another BIN or table source drops what was typed; the first write into a revision is the same work.
        val sourceChanged = otherBin ||
            (cal.mapSource != singleFile && cal.firstDraftWrite?.moves(singleFile, cal.mapSource) != true)
        singleFile = cal.mapSource
        if (sourceChanged) knockAppliedNote = null

        // Another map with the same values is another map: what was typed stays with the one it was typed for.
        val inputKfzwChanged = kfzwPair != lastKfzwPair || sourceChanged
        val scalarChanged = kfmiopIsScalar != lastKfmiopIsScalar
        if (inputKfzwChanged || scalarChanged) {
            editedXAxis = if (!kfmiopIsScalar && inputKfzw != null) {
                arrayOf(inputKfzw.xAxis.copyOf())
            } else {
                arrayOf(emptyArray())
            }
        }
        // A map read anew is on its own axes until KFMIOP's are passed to it again.
        if (inputKfzwChanged) {
            followsLoad = false
            followsRpm = false
            loadHeld = false
            passedLoad = null
            passedRpm = null
            typedLoad = false
            singleAxisAsked = false
        }
        if (inputKfzwChanged) {
            editedYAxis = if (inputKfzw != null && inputKfzw.yAxis.isNotEmpty()) {
                arrayOf(inputKfzw.yAxis.copyOf())
            } else {
                arrayOf(emptyArray())
            }
            source = inputKfzw?.let { Map3d(it) }
            edits = null
        }
        lastKfzwPair = kfzwPair
        lastKfmiopIsScalar = kfmiopIsScalar

        val switchedPair = if (camSwitches) CamTiming.switched(kfzwPair, cal.tables) else null
        if (switchedPair != lastSwitched || sourceChanged) {
            lastSwitched = switchedPair
            switchedSource = switchedPair?.let { Map3d(it.second) }
            switchedEdits = null
        }
        if (switchedPair == null) showSwitched = false

        fun held(definition: TableDefinition?, shownOn: TableDefinition?) = loadHeld && !kfmiopIsScalar &&
            definition?.xAxis?.address == shownOn?.xAxis?.address
        fun rescaled(definition: TableDefinition?, source: Map3d?, holds: Boolean): Map3d? {
            val input = source ?: return null
            // A map on a moved axis stands on its rows: one pasted on them is not read off again.
            med17Axes?.takeIf { definition != null && it.moves(definition) }
                ?.let { return it.onMovedAxes(definition!!, input, ignition = true) }
            val xRescaledMap = if (kfmiopIsScalar && !singleTargetGiven) {
                Map3d(input)
            } else if (kfmiopIsScalar) {
                val newMax = singleTargetMaxLoad.parseDecimalOrNull() ?: return null
                KfzwUiMapper.computeRescaledOutput(input, newMax)
            } else {
                if (editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                    val newXAxis = editedXAxis[0]
                    if (newXAxis.size != input.xAxis.size) return null
                    if (holds) SharedAxisBatch.fill(input, newXAxis, null)
                    else Map3d(newXAxis, input.yAxis, Kfzw.generateKfzw(input.xAxis, input.zAxis, newXAxis))
                } else null
            } ?: return null

            val hasYAxisEdit = editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty() && !editedYAxis[0].contentEquals(input.yAxis)
            if (!hasYAxisEdit) return xRescaledMap
            return try {
                AxisRescaler.rescaleMap(xRescaledMap, newYAxis = editedYAxis[0]).rescaledMap
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val singleHeld = held(kfzwPair?.first, kfzwPair?.first)
        val switchedHeld = held(switchedPair?.first, kfzwPair?.first)
        val calculated = rescaled(kfzwPair?.first, source, singleHeld)
        val rawOutputKfzw = calculated?.with(edits)
        val outputKfzw = rawOutputKfzw?.let { raw ->
            kfzwPair?.first?.let { raw.withStoredZ(it.zAxis, session.binWriter::storedValue) } ?: raw
        }
        val switched = switchedPair?.let { (definition, original) ->
            switchedSource?.let { src ->
                val switchedCalc = rescaled(definition, src, switchedHeld)
                val switchedOut = switchedCalc?.with(switchedEdits)?.withStoredZ(definition.zAxis, session.binWriter::storedValue)
                SwitchedTiming(definition, original, src, switchedCalc, switchedEdits, output = switchedOut)
            }
        }
        val pastAxisNotice = source?.let { src -> outputKfzw?.let { out -> KfzwUiMapper.pastAxisNotice(src, out, singleHeld) } }
        // Only an extrapolated map can have gained timing past the old axis.
        val singleUpwardWarning = source?.takeIf { !singleHeld }?.let { src ->
            outputKfzw?.let { out -> kfzwUpwardExtrapolationWarning(src, out) }
        } ?: switched?.takeIf { !switchedHeld }?.let { s -> s.output?.let { kfzwUpwardExtrapolationWarning(s.source, it, "KFZW2") } }
        val canWriteSingle = cal.binLoaded && kfzwPair != null && outputKfzw != null && (switched == null || switched.output != null) &&
            (kfmiopIsScalar || kfmiopPair != null)

        // #138: a KP KFMIOP with no counted record (kpAddressNote) has guessed axes
        val syncRefusal = if (kfmiopPair?.first?.kpAddressNote == true) {
            "Not applied: MxT reads this KP's KFMIOP only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
        } else null

        // ── Multi-Switch projection ───────────────────────────────────────
        val switchMaps = session.calibration.kfzwSwitchMaps()
        val ds1TableSwitches = session.ecuModule.writeTargetPolicy.takeIf { it.supportsMapSwitching }
            ?.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, cal.tables)
            ?.let { catalog -> (catalog.gasolineSlots + catalog.ethanolSlots).map { it.mapSwitchIndex }.distinct().sorted() }
            .orEmpty()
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
            switchTargetGiven = false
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
            // A load axis typed for the map before is gone with it.
            switchAxisAsked = false
            typedSwitchLoad = false
        }

        // #199 / #471: sync edited switch copies against current BIN and mapSource
        if (sourceChanged) switchAxisAsked = false
        val shownDefs = switchMaps.mapNotNull { (idx, pair) -> pair?.let { idx to it.first } }.toMap()
        // Where each map stood in the list before: it takes its edits along when the list changes.
        val before = if (sourceChanged) emptyMap() else shownDefs.mapNotNull { (idx, definition) ->
            (idx.takeIf { switchDefs[it] == definition } ?: switchDefs.entries.firstOrNull { it.value == definition }?.key)?.let { idx to it }
        }.toMap()
        // A map the file has since changed is read anew, without what was typed over the old one.
        val unchanged = before.filter { (idx, old) -> switchMaps.any { it.first == idx && it.second?.second == switchFileMaps[old] } }
        switchSources = switchMaps.mapNotNull { (idx, pair) -> pair?.let { idx to (unchanged[idx]?.let(switchSources::get) ?: Map3d(it.second)) } }.toMap()
        switchFileMaps = switchMaps.mapNotNull { (idx, pair) -> pair?.let { idx to Map3d(it.second) } }.toMap()
        switchEdits = unchanged.mapNotNull { (idx, old) -> switchEdits[old]?.let { idx to it } }.toMap()
        switchDefs = shownDefs

        val newSwitchMax = switchTargetMaxLoad.parseDecimalOrNull()
        val firstSwitchDef = switchMaps.firstNotNullOfOrNull { it.second }?.first
        val calculatedSwitchMaps = switchSources.mapValues { (idx, input) ->
            val definition = switchDefs[idx]
            med17Axes?.takeIf { definition != null && it.moves(definition) }
                ?.let { return@mapValues it.onMovedAxes(definition!!, input, ignition = true) }
            if (useCustomSwitchAxes && editedSwitchXAxis.isNotEmpty() && editedSwitchXAxis[0].size == input.xAxis.size) {
                val withX = if (held(switchDefs[idx], firstSwitchDef)) SharedAxisBatch.fill(input, editedSwitchXAxis[0].copyOf(), null)
                    else Map3d(editedSwitchXAxis[0].copyOf(), input.yAxis.copyOf(), Kfzw.generateKfzw(input.xAxis, input.zAxis, editedSwitchXAxis[0]))
                if (editedSwitchYAxis.isNotEmpty() && editedSwitchYAxis[0].size == input.yAxis.size &&
                    !editedSwitchYAxis[0].contentEquals(input.yAxis)
                ) {
                    runCatching { AxisRescaler.rescaleMap(withX, newYAxis = editedSwitchYAxis[0]).rescaledMap }
                        .getOrElse { withX }
                } else withX
            } else {
                val base = if (!switchTargetGiven) Map3d(input)
                    else newSwitchMax?.let { KfzwUiMapper.computeRescaledOutput(input, it) }
                if (base != null && editedSwitchYAxis.isNotEmpty() && editedSwitchYAxis[0].size == base.yAxis.size &&
                    !editedSwitchYAxis[0].contentEquals(base.yAxis)
                ) {
                    runCatching { AxisRescaler.rescaleMap(base, newYAxis = editedSwitchYAxis[0]).rescaledMap }
                        .getOrElse { base }
                } else base
            }
        }
        lastCalculatedSwitchMaps = calculatedSwitchMaps
        val computedOutputs = calculatedSwitchMaps.mapValues { (idx, map) ->
            map?.with(switchEdits[idx])?.let { raw ->
                switchDefs[idx]?.let { raw.withStoredZ(it.zAxis, session.binWriter::storedValue) } ?: raw
            }
        }
        lastComputedOutputs = computedOutputs
        val switchOutputsByIndex: Map<Int, Pair<TableDefinition, Map3d>> = switchMaps.mapNotNull { (idx, pair) ->
            val def = pair?.first ?: return@mapNotNull null
            val out = computedOutputs[idx] ?: return@mapNotNull null
            idx to (def to out)
        }.toMap()

        val activeSwitchOriginal = switchMaps.getOrNull(validSwitchIndex)?.second?.second
        val activeSwitchSource = switchSources[validSwitchIndex]
        val activeSwitchOutput = computedOutputs[validSwitchIndex]
        val switchUpwardWarning = if (activeSwitchSource != null && activeSwitchOutput != null && !held(switchDefs[validSwitchIndex], firstSwitchDef)) {
            kfzwUpwardExtrapolationWarning(activeSwitchSource, activeSwitchOutput)
        } else null
        val resolvedSwitchCount = switchMaps.count { it.second != null }
        val canWriteSwitch = cal.binLoaded && resolvedSwitchCount > 0 && computedOutputs.values.all { it != null }

        val searched = cal.tables to cal.axisFamilies
        if (stockMapsFor?.first !== searched.first || stockMapsFor?.second !== searched.second) {
            stockMapsFor = searched
            stockMaps = Med17StockIgnition.discover(session.ecuModule.writeTargetPolicy, cal.tables, cal.axisFamilies)
        }
        val stock = stockMaps
        val nowKnockMaps = when {
            stock != null -> stock.maps.map { it.definition }
            useMultiSwitchMode -> listOfNotNull(switchDefs[validSwitchIndex])
            else -> listOfNotNull(kfzwPair?.first, switchedPair?.first)
        }
        val shownStock = stockKnock?.takeIf { stock != null && knockMaps == nowKnockMaps }?.let { read ->
            val current = stock!!.maps.associate { it.definition.zAxis.address to it.map }
            read.copy(maps = stock, overlays = read.overlays.filter { (address, overlay) -> overlay.isOn(current[address]) })
        }
        fun shown(knock: KfzwKnockOverlayResult?, map: Map3d?) = knock?.takeIf { knockMaps == nowKnockMaps && it.isOn(map) }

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
                source = source,
                calculated = calculated,
                edits = edits,
                outputKfzw = outputKfzw,
                pastAxisNotice = pastAxisNotice,
                singleUpwardExtrapolationWarning = singleUpwardWarning,
                canWriteSingle = canWriteSingle,
                switched = switched?.copy(knock = shown(switchedKnock, switched.output)),
                showSwitched = showSwitched,
                switchMaps = switchMaps,
                discoveredDs1Maps = discoveredDs1Maps,
                activeSwitchIndex = validSwitchIndex,
                switchKfmiopScalarValue = switchKfmiopScalarValue,
                switchTargetMaxLoad = switchTargetMaxLoad,
                editedSwitchXAxis = editedSwitchXAxis,
                editedSwitchYAxis = editedSwitchYAxis,
                activeSwitchOriginal = activeSwitchOriginal,
                activeSwitchCalculated = calculatedSwitchMaps[validSwitchIndex],
                activeSwitchIsEdited = validSwitchIndex in switchEdits || activeSwitchSource != activeSwitchOriginal,
                activeSwitchOutput = activeSwitchOutput,
                switchOutputs = switchOutputsByIndex,
                switchSourcesByIndex = switchSources,
                switchUpwardExtrapolationWarning = switchUpwardWarning,
                resolvedSwitchMapCount = resolvedSwitchCount,
                canWriteSwitch = canWriteSwitch,
                knockMarginFactor = knockMarginFactor,
                knockOverlay = shown(knockOverlay, if (useMultiSwitchMode) activeSwitchOutput else outputKfzw),
                ds1KnockOverlays = ds1KnockOverlays,
                loggedDs1Switches = loggedDs1Switches,
                ds1TableSwitches = ds1TableSwitches,
                knockMissingTables = knockMissingTables,
                knockMixedWithoutCurve = knockIsRead && ds1KnockOverlays.values.any { it.mixedWithoutCurve },
                borrowedKnock = borrowedKnock,
                selectedKnockSwitches = selectedKnockSwitches,
                knockAllSwitches = knockAllSwitches,
                knockHasCamFactor = knockHasCamFactor,
                knockMaps = nowKnockMaps,
                knockIsRead = knockIsRead,
                knockAppliedNote = knockAppliedNote,
                stockKnock = shownStock
            )
        }
    }

    override fun close() {
        knockGeneration.incrementAndGet()
        viewModelScope.cancel()
    }
}
