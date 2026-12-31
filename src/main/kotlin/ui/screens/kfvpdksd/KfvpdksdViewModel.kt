package ui.screens.kfvpdksd

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.kfvpdksd.ThrottleHandoff
import domain.model.kfvpdksd.TipIn
import domain.model.kfvpdksd.TipIns
import domain.model.range.RangeAxes
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.KfvpdksdLogOutcome
import domain.session.CarSession
import domain.session.changesStoredCells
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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** Prepared write dialog payload for KFVPDKSD (+ any shared-axis siblings such as KFVPDKSE). */
data class KfvpdksdPendingWrite(
    val target: WriteTarget,
    val title: String,
    val baseText: String,
    val plan: SharedAxisWritePlan,
    /** The typed window the write keeps with the file, null when the kept one stands. */
    val windowSeconds: Double? = null,
)

/**
 * Immutable UI state rendered by [KfvpdksdScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never accesses
 * `BinParser`, `BinWriter`, `KfvpdksdPreferences`, `KfvpdksdLogParser`, or `BinFilePreferences`.
 */
data class KfvpdksdUiState(
    val mapLabel: String = "KFVPDKSD",
    /** MED9's read-only KFVPDKLD, which has none of ME7's transition controls. */
    val isDiagnosticRatioTable: Boolean = false,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val kfvpdksdPair: Pair<TableDefinition, Map3d>? = null,
    /** KFVPDKSE beside [kfvpdksdPair], the steady map. */
    val siblingPair: Pair<TableDefinition, Map3d>? = null,
    val maxPressure: Array<Double>? = null,
    /** "Holds": boost (PSI) by rpm the turbo holds. */
    val boostChartPoints: List<Pair<Double, Double>> = emptyList(),
    /** "Within": boost (PSI) by rpm that is there within the window. Empty on a map that has no window. */
    val withinChartPoints: List<Pair<Double, Double>> = emptyList(),
    val hasResult: Boolean = false,
    val outputMap: Map3d? = null,
    val isOutputEdited: Boolean = false,
    val steadyMap: Map3d? = null,
    val isSteadyEdited: Boolean = false,
    /** The window field, null on a page without one (a single held-boost map). */
    val windowText: String? = null,
    val isWindowInvalid: Boolean = false,
    /** The window the maps are calculated with. */
    val windowSeconds: Double = CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_SECONDS,
    /** A few words when tip-ins are missing. */
    val tipInNote: String? = null,
    /** KFVPDKSE is not in this definition, so only the dynamic map is here. */
    val steadyMissingNote: String? = null,
    /** What CWLDRPLS switches off, said by the KFVPDKSD table. */
    val cwldrplsNote: String? = null,
    /** Typed cells of the lowest rpm row that reach PSPVDKUG. */
    val lowestRowNote: String? = null,
    /** The maps the write takes, by name. */
    val changedMaps: List<String> = emptyList(),
    val writesWindowOnly: Boolean = false,
    val isPspvdkugMissingFromDefinition: Boolean = false,
    val manualPspvdkugText: String = "",
    /** Logs were read, or were refused: without either the page says it has none. */
    val hasLogs: Boolean = false,
    val isLoading: Boolean = false,
    val binReading: Boolean = false,
    val loadProgress: Float = 0f,
    val logFilePath: String = "No Directory Selected",
    val problem: String? = null,
    val writeBlockedReason: String? = null,
    val note: String? = null,
    val fillNote: String? = null,
    val hasWgdcChannel: Boolean = false,
    val filterBaseSpringWgdc: Boolean = false,
    val smoothRamp: Boolean = false,
    val canWrite: Boolean = false,
    val pendingWrite: KfvpdksdPendingWrite? = null,
    val writeOutcome: BinWriteOutcome? = null
) {
    val kfvpdksdConfigured: Boolean get() = kfvpdksdPair != null
    val kfvpdksdMapName: String? get() = kfvpdksdPair?.first?.tableName
    val inputKfvpdksd: Map3d? get() = kfvpdksdPair?.second
}

/**
 * Per-open-car choices on Throttle Handoff (`CarScopeOwner`-scoped), so leaving the page and coming
 * back keeps them: the hand-typed `PSPVDKUG` (#293).
 */
class KfvpdksdSessionState {
    var manualPspvdkugText: String = ""
    /** The window as typed, null while nothing is typed over the kept one. */
    var windowText: String? = null
    /** The last valid window typed. */
    var typedWindowSeconds: Double? = null
}

/**
 * Pure domain-to-UI mapping helpers for [KfvpdksdViewModel].
 */
object KfvpdksdUiMapper {
    fun missingAxisProblem(map: Map3d): String? =
        if (map.xAxis.isNotEmpty() && map.yAxis.isNotEmpty()) null
        else "Nothing can be calculated: this KFVPDKSD map's rpm or pressure ratio axis has no values."
}

private const val PSI_PER_HPA = 0.0145038

/**
 * Presentation ViewModel for Throttle Handoff (`KFVPDKSD`/`KFVPDKSE`, `KFVPDKLD` on MED9)
 * pressure-ratio calibration, WGDC safety filtering, manual `PSPVDKUG` fallback (#293),
 * pre-button writer validation (#294), and shared-axis sibling writing — scoped to [CarSession].
 */
class KfvpdksdViewModel(
    private val session: CarSession,
    private val sessionState: KfvpdksdSessionState = KfvpdksdSessionState()
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val mapLabel = session.ecuModule.workflow.nomenclature.kfvpdksdLabel.substringBefore("/")
    private val isDiagnosticRatioTable = mapLabel == "KFVPDKLD"

    private val loadGeneration = AtomicLong(0L)
    private var loadJob: Job? = null

    private var lastLog: Map<Me7LogFileContract.Header, List<Double>>? = session.logs.kfvpdksdLogs.value
    private var logProblem: String? = null
    private var logFilePath: String = "No Directory Selected"
    private var isLoading: Boolean = false
    private var loadProgress: Float = 0f
    private var filterBaseSpringWgdc: Boolean = false
    private var smoothRamp: Boolean = false
    private var editedOutputMap: Map3d? = null
    private var editedSteadyMap: Map3d? = null
    private var lastAutoSignature: Int = 0
    private var lastSteadySignature: Int = 0

    private val _uiState = MutableStateFlow(KfvpdksdUiState(mapLabel = mapLabel))
    val uiState: StateFlow<KfvpdksdUiState> = _uiState.asStateFlow()

    init {
        if (sessionState.manualPspvdkugText.isEmpty()) {
            sessionState.manualPspvdkugText = session.settings.loadManualPspvdkug()
        }
        rebuildState()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.drop(1).collect {
                val saved = session.settings.loadManualPspvdkug()
                if (saved != sessionState.manualPspvdkugText) {
                    sessionState.manualPspvdkugText = saved
                    dropEdits()
                    rebuildState()
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.logs.kfvpdksdLogs.collect { emitted ->
                if (emitted != null) {
                    lastLog = emitted
                    isLoading = false
                    rebuildState()
                }
            }
        }
    }

    private fun dropEdits() {
        editedOutputMap = null
        editedSteadyMap = null
    }

    fun selectKfvpdksdMap(definition: TableDefinition) {
        dropEdits()
        session.calibration.selectMap(CalibrationMapSlot.KFVPDKSD, definition)
    }

    fun setFilterBaseSpringWgdc(enabled: Boolean) {
        filterBaseSpringWgdc = enabled
        dropEdits()
        rebuildState()
    }

    fun setSmoothRamp(enabled: Boolean) {
        smoothRamp = enabled
        dropEdits()
        rebuildState()
    }

    fun updateManualPspvdkug(text: String) {
        sessionState.manualPspvdkugText = text
        session.settings.saveManualPspvdkug(text)
        dropEdits()
        rebuildState()
    }

    /** The window typed in the chart legend. A value outside the range is invalid and the last valid one stands. */
    fun updateWindow(text: String) {
        sessionState.windowText = text
        parseWindow(text)?.let { sessionState.typedWindowSeconds = it }
        // Typed cells go only where the window changes their map's calculation (the steady map has none).
        rebuildState()
    }

    private fun parseWindow(text: String): Double? = text.trim().replace(',', '.').toDoubleOrNull()?.takeIf {
        it >= CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_MIN_SECONDS && it <= CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_MAX_SECONDS
    }

    private fun keptWindow(): Double =
        session.settings.loadHandoffWindowSeconds() ?: CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_SECONDS

    fun editCalculatedMap(edited: Map3d) {
        editedOutputMap = Map3d(edited)
        rebuildState()
    }

    fun editSteadyMap(edited: Map3d) {
        editedSteadyMap = Map3d(edited)
        rebuildState()
    }

    fun pasteCalculatedMap(pasted: Map3d): String? {
        val (problem, map) = pasteInto(_uiState.value.outputMap, pasted)
        if (map != null) editCalculatedMap(map)
        return problem
    }

    fun pasteSteadyMap(pasted: Map3d): String? {
        val (problem, map) = pasteInto(_uiState.value.steadyMap, pasted)
        if (map != null) editSteadyMap(map)
        return problem
    }

    private fun pasteInto(current: Map3d?, pasted: Map3d): Pair<String?, Map3d?> {
        if (current == null) return "No calculated table to paste into." to null
        val rows = current.zAxis.size
        val cols = current.zAxis.firstOrNull()?.size ?: 0
        if (pasted.zAxis.size != rows || pasted.zAxis.any { it.size != cols }) {
            return "Pasted table dimensions (${pasted.zAxis.size}×${pasted.zAxis.firstOrNull()?.size ?: 0}) do not match ${rows}×${cols}." to null
        }
        if (pasted.zAxis.any { row -> row.any { !it.isFinite() } }) {
            return "Pasted table contains non-numeric values." to null
        }
        return null to Map3d(current.xAxis.copyOf(), current.yAxis.copyOf(), Array(rows) { r -> pasted.zAxis[r].copyOf() })
    }

    fun resetCalculatedEdits() {
        editedOutputMap = null
        rebuildState()
    }

    fun resetSteadyEdits() {
        editedSteadyMap = null
        rebuildState()
    }

    fun clearLogs() {
        loadGeneration.incrementAndGet()
        loadJob?.cancel()
        loadJob = null
        session.logs.clearKfvpdksdLogs()
        lastLog = null
        logProblem = null
        logFilePath = "No Directory Selected"
        isLoading = false
        loadProgress = 0f
        dropEdits()
        rebuildState()
    }

    fun loadLogFiles(
        files: List<File>,
        label: String,
        holder: String = "it",
    ) {
        val runId = loadGeneration.incrementAndGet()
        loadJob?.cancel()
        // Clear stale suggestion while the new log selection parses so the table and Write
        // button never reflect an earlier selection during background loading.
        lastLog = null
        logFilePath = label
        isLoading = true
        logProblem = null
        loadProgress = 0f
        dropEdits()
        rebuildState()

        loadJob = viewModelScope.launch {
            try {
                val outcome = session.logs.loadKfvpdksdFiles(
                    files = files,
                    label = label,
                    holder = holder
                ) { value, max ->
                    if (runId == loadGeneration.get()) {
                        loadProgress = if (max > 0) value.toFloat() / max.toFloat() else 0f
                        if (value >= max) isLoading = false
                        rebuildState()
                    }
                }
                if (runId != loadGeneration.get()) return@launch
                when (outcome) {
                    is KfvpdksdLogOutcome.Loaded -> {
                        lastLog = outcome.data
                        logProblem = null
                        isLoading = false
                    }
                    is KfvpdksdLogOutcome.Empty -> {
                        lastLog = null
                        logProblem = outcome.reason
                        isLoading = false
                    }
                }
                rebuildState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (runId == loadGeneration.get()) {
                    lastLog = null
                    logProblem = e.message ?: e::class.simpleName ?: "Failed to read logs"
                    isLoading = false
                    rebuildState()
                }
            }
        }
    }

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        if (!state.canWrite) return
        val pair = state.kfvpdksdPair ?: return
        val writes = changedWrites(state)
        val names = state.changedMaps
        val plan = batchPlan(writes)
        val what = when (names.size) {
            0 -> "the window"
            1 -> names.single()
            else -> "${names.size} maps"
        }

        _uiState.update {
            it.copy(
                pendingWrite = KfvpdksdPendingWrite(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(what),
                    baseText = if (names.isEmpty()) "No map changes. Are you sure you want to keep the new window with the draft?"
                    else "Are you sure you want to write ${names.joinToString(" and ")} to the binary?",
                    plan = plan,
                    windowSeconds = it.windowSeconds.takeIf { _ -> it.windowText != null },
                )
            )
        }
    }

    /** The maps whose stored cells the write changes. */
    private fun changedWrites(state: KfvpdksdUiState): List<Pair<TableDefinition, Map3d>> {
        val primary = state.kfvpdksdPair ?: return emptyList()
        return listOfNotNull(
            changed(primary, state.outputMap),
            state.siblingPair?.let { changed(it, state.steadyMap) },
        )
    }

    private fun changed(current: Pair<TableDefinition, Map3d>, proposed: Map3d?): Pair<TableDefinition, Map3d>? =
        proposed?.takeIf { changesStoredCells(session.binWriter, current.first, current.second, it) }
            ?.let { current.first to it }

    private fun batchPlan(writes: List<Pair<TableDefinition, Map3d>>): SharedAxisWritePlan {
        val cal = session.calibration.state.value
        return SharedAxisWritePlanner.planBatchWithSiblings(
            tableDefinitions = cal.definitionsInBin,
            tables = cal.tables,
            binFile = cal.binFile,
            writes = writes,
            families = cal.axisFamilies,
            along = RangeAxes.quantities(session.ecuModule.workflow.range, cal.definitionsInBin, cal.tables),
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) },
        )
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
            // A new window that moves no cell changes nothing in the BIN and is only kept.
            val written = if (batch.isEmpty()) BinWriteOutcome.Success
            else session.binWriter.writeBatchToDraft(batch, asked = pending.target)
            // After the write: a first write starts the draft, which takes the parent's window.
            if (written is BinWriteOutcome.Success) pending.windowSeconds?.let {
                session.settings.saveHandoffWindowSeconds(it)
                sessionState.windowText = null
                sessionState.typedWindowSeconds = null
            }
            written
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        if (outcome is BinWriteOutcome.Success) {
            dropEdits()
        }
        _uiState.update { it.copy(writeOutcome = outcome) }
        rebuildState()
        return outcome
    }

    @Synchronized
    private fun rebuildState() {
        val cal = session.calibration.state.value
        val kfvpdksdPair = session.calibration.findMap(CalibrationMapSlot.KFVPDKSD)
        val inputKfvpdksd = kfvpdksdPair?.second
        val definitionPspvdkug = Kfvpdksd.readPspvdkug(cal.tables)
        val isPspvdkugMissing = definitionPspvdkug is Kfvpdksd.Companion.Pspvdkug.Missing
        val effectivePspvdkug = if (isPspvdkugMissing) {
            Kfvpdksd.parseManualPspvdkug(sessionState.manualPspvdkugText)
        } else {
            definitionPspvdkug
        }

        // MED9's KFVPDKLD is a diagnostic ratio table, so ME7's layout rule does not apply to it.
        val layoutProblem = kfvpdksdPair?.first?.let {
            if (isDiagnosticRatioTable) "KFVPDKLD is read-only on MED9"
            else Kfvpdksd.layoutProblem(it) ?: (effectivePspvdkug as? Kfvpdksd.Companion.Pspvdkug.Unreadable)?.reason
        }

        // The steady map beside it; MED9 has the one.
        val siblingPair = kfvpdksdPair?.takeUnless { isDiagnosticRatioTable }
            ?.let { ThrottleHandoff.steadyBeside(it.first, cal.tables) }
        val primaryIsSteady = kfvpdksdPair?.first?.let(ThrottleHandoff::isSteady) == true
        val siblingProblem = siblingPair?.let { Kfvpdksd.layoutProblem(it.first) ?: KfvpdksdUiMapper.missingAxisProblem(it.second) }

        val missingAxis = inputKfvpdksd?.let(KfvpdksdUiMapper::missingAxisProblem)
        val log = lastLog
        val wgdcSafety = log?.let { Kfvpdksd.analyzeWgdcSafety(it) }
        val activeMaxWgdc = if (filterBaseSpringWgdc) 5.0 else null
        // A page with one held-boost map (MED9) has no window.
        val hasWindow = kfvpdksdPair != null && !isDiagnosticRatioTable && !primaryIsSteady
        val keptWindow = keptWindow()
        val window = sessionState.typedWindowSeconds ?: keptWindow
        val windowText = sessionState.windowText
        val isWindowInvalid = windowText != null && parseWindow(windowText) == null

        val chartRpmAxis = if (kfvpdksdPair != null && inputKfvpdksd != null) {
            Kfvpdksd.rpmAxisOf(kfvpdksdPair.first, inputKfvpdksd)
        } else null
        val maxPressure: Array<Double>?
        val achievedRatio: Array<Double>?
        val unsampledRows: List<Int>
        if (log != null && inputKfvpdksd != null && chartRpmAxis != null && missingAxis == null) {
            val rpmAxis = inputKfvpdksd.yAxis
            maxPressure = Kfvpdksd.parsePressure(log, chartRpmAxis, activeMaxWgdc)
            achievedRatio = Kfvpdksd.parseRatio(log, rpmAxis, activeMaxWgdc)
            unsampledRows = Kfvpdksd.rowsWithoutWotSamples(log, rpmAxis, activeMaxWgdc)
        } else {
            maxPressure = null
            achievedRatio = null
            unsampledRows = emptyList()
        }

        // The ratio axis ends at the highest ratio the turbo holds, read on the steady map's rows.
        val heldRatio = if (log != null && siblingPair != null && siblingProblem == null) {
            ThrottleHandoff.held(log, siblingPair.second.yAxis, activeMaxWgdc).ratios
        } else achievedRatio

        val maxStorableRatio = kfvpdksdPair?.first?.xAxis?.let(session.binWriter::encodableRange)?.endInclusive
        val axisProblem = if (heldRatio != null && inputKfvpdksd != null && layoutProblem == null && missingAxis == null) {
            val throttleCol = session.workspace.state.value.logHeaders[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]
                ?: Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.defaultHeader
            Kfvpdksd.ratioAxisProblem(
                achievedRatio = heldRatio,
                ratioAxis = inputKfvpdksd.xAxis,
                throttleColumn = throttleCol,
                maxStorableRatio = maxStorableRatio,
                tableName = kfvpdksdPair.first.tableName,
            )
        } else null

        val maps = if (
            log != null && heldRatio != null && kfvpdksdPair != null &&
            layoutProblem == null && siblingProblem == null && missingAxis == null && axisProblem == null
        ) {
            ThrottleHandoff.calculate(
                kfvpdksdPair, siblingPair, log, activeMaxWgdc, window, effectivePspvdkug, smoothRamp, session.binWriter,
            )
        } else null
        val autoOutputMap = maps?.primary?.map
        val autoSteadyMap = maps?.steady?.map

        // A map's typed cells are dropped when its own suggestion changes.
        val definitionSig = kfvpdksdPair?.first?.hashCode() ?: 0
        val autoSig = definitionSig * 31 + (autoOutputMap?.hashCode() ?: 0)
        if (autoSig != lastAutoSignature) {
            lastAutoSignature = autoSig
            editedOutputMap = null
        }
        val steadySig = (definitionSig * 31 + (siblingPair?.first?.hashCode() ?: 0)) * 31 + (autoSteadyMap?.hashCode() ?: 0)
        if (steadySig != lastSteadySignature) {
            lastSteadySignature = steadySig
            editedSteadyMap = null
        }

        val effectiveOutputMap = editedOutputMap ?: autoOutputMap ?: inputKfvpdksd
        val effectiveSteadyMap = if (siblingPair == null) null else editedSteadyMap ?: autoSteadyMap ?: siblingPair.second
        val changedPairs = if (maps == null) emptyList() else listOfNotNull(
            effectiveOutputMap?.let { changed(kfvpdksdPair!!, it) },
            siblingPair?.let { changed(it, effectiveSteadyMap) },
        )

        // #294: catch any encoding/range/overlap refusal BEFORE the Write button (never clamping, W5)
        val proposal = if (maps != null && logProblem == null && changedPairs.isNotEmpty()) {
            checkProposal(cal.binFile, changedPairs, cal.tables)
        } else null
        val writerRefusalReason = proposal?.refusal

        val boostChartPoints: List<Pair<Double, Double>>
        val withinChartPoints: List<Pair<Double, Double>>
        if (maxPressure != null && chartRpmAxis != null) {
            boostChartPoints = chartRpmAxis.indices.map { i -> Pair(chartRpmAxis[i], maxPressure[i] * PSI_PER_HPA) }
            withinChartPoints = if (hasWindow) {
                val byRow = ThrottleHandoff.tipInsByRow(TipIns.find(log!!, window, activeMaxWgdc), chartRpmAxis)
                val within = ThrottleHandoff.within(chartRpmAxis, byRow, TipIn::boost, maxPressure)
                chartRpmAxis.indices.map { i -> Pair(chartRpmAxis[i], within[i] * PSI_PER_HPA) }
            } else emptyList()
        } else {
            boostChartPoints = emptyList()
            withinChartPoints = emptyList()
        }

        val problem = layoutProblem ?: siblingProblem ?: missingAxis ?: logProblem ?: axisProblem ?: writerRefusalReason
        val note = unsampledRows.takeIf { maps != null && it.isNotEmpty() }?.let { rows ->
            val rpm = inputKfvpdksd?.yAxis ?: return@let null
            // Their values are kept, but resampled onto the new ratio axis, so their stored words can change (#165).
            "rpm rows ${rows.joinToString { rpm[it].toInt().toString() }}: no WOT samples, " +
                "current values kept and resampled onto the new ratio axis"
        }
        val fillNote = when {
            maps != null && effectivePspvdkug is Kfvpdksd.Companion.Pspvdkug.Missing ->
                "PSPVDKUG is not in these definitions: the FR's 0.95 is assumed (stored ${Kfvpdksd.FR_THROTTLED_COUNTS})."
            maps != null && isPspvdkugMissing && effectivePspvdkug is Kfvpdksd.Companion.Pspvdkug.Found ->
                "Using entered PSPVDKUG (stored ${Kfvpdksd.throttledCounts(effectivePspvdkug)})."
            else -> null
        }
        val lowestRowCells = if (maps == null) 0 else {
            val pairs = listOfNotNull(
                effectiveOutputMap?.let { kfvpdksdPair!!.first to it },
                siblingPair?.first?.let { def -> effectiveSteadyMap?.let { def to it } },
            )
            pairs.sumOf { (def, map) ->
                ThrottleHandoff.lowestRowReaching(def, map, effectivePspvdkug, session.binWriter)
            }
        }

        val writeBlockedReason = when {
            kfvpdksdPair == null -> "$mapLabel is not in this definition"
            problem != null -> problem
            !cal.binLoaded -> "Load a BIN file to write."
            isLoading -> "Loading logs..."
            maps == null || effectiveOutputMap == null -> "No suggestion calculated."
            else -> null
        }
        val binReading = cal.isReading || cal.isRereadPending
        // A typed window that differs from the kept one is kept by a write, also in a draft where it moves no cell.
        val windowChanged = hasWindow && windowText != null && window != keptWindow
        // Alone it is kept only where it can be: in an open draft.
        val windowOnly = windowChanged && changedPairs.isEmpty() && session.settings.keepsHandoffWindow()
        val canWrite = !binReading && writeBlockedReason == null && (changedPairs.isNotEmpty() || windowOnly)

        _uiState.update { prev ->
            prev.copy(
                mapLabel = mapLabel,
                isDiagnosticRatioTable = isDiagnosticRatioTable,
                binLoaded = cal.binLoaded,
                binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                tableDefinitions = cal.tableDefinitions,
                kfvpdksdPair = kfvpdksdPair,
                siblingPair = siblingPair,
                maxPressure = maxPressure,
                boostChartPoints = boostChartPoints,
                withinChartPoints = withinChartPoints,
                hasResult = maps != null,
                outputMap = effectiveOutputMap,
                isOutputEdited = editedOutputMap != null && autoOutputMap != null,
                steadyMap = effectiveSteadyMap,
                isSteadyEdited = editedSteadyMap != null && autoSteadyMap != null,
                windowText = if (hasWindow) windowText ?: formatWindow(keptWindow) else null,
                isWindowInvalid = isWindowInvalid,
                windowSeconds = window,
                tipInNote = maps?.tipInRows?.note,
                steadyMissingNote = when {
                    !hasWindow || siblingPair != null -> null
                    cal.tables.any { ThrottleHandoff.isSteady(it.first) } -> "KFVPDKSE: guessed KP layout, not calculated"
                    else -> "KFVPDKSE is not in this definition"
                },
                cwldrplsNote = if (isDiagnosticRatioTable) null else ThrottleHandoff.cwldrplsNote(ThrottleHandoff.readCwldrpls(cal.tables)),
                lowestRowNote = lowestRowCells.takeIf { it > 0 }?.let { "Lowest rpm row reaches PSPVDKUG: $it" },
                changedMaps = proposal?.changedMaps ?: changedPairs.map { it.first.tableName },
                writesWindowOnly = windowOnly,
                isPspvdkugMissingFromDefinition = isPspvdkugMissing && !isDiagnosticRatioTable,
                manualPspvdkugText = sessionState.manualPspvdkugText,
                hasLogs = log != null || logProblem != null,
                isLoading = isLoading,
                binReading = binReading,
                loadProgress = loadProgress,
                logFilePath = logFilePath,
                problem = problem,
                writeBlockedReason = writeBlockedReason,
                note = note,
                fillNote = fillNote,
                hasWgdcChannel = wgdcSafety?.hasWgdcChannel == true,
                filterBaseSpringWgdc = filterBaseSpringWgdc,
                smoothRamp = smoothRamp,
                canWrite = canWrite
            )
        }
    }

    private fun formatWindow(seconds: Double): String =
        DecimalFormat("0.0#", DecimalFormatSymbols(Locale.ROOT)).format(seconds)

    /**
     * Why [writes] would be refused, or else the maps the write changes: those of [writes] and every other map on an
     * axis they move, which is resampled with them.
     */
    private class Proposal(val refusal: String?, val changedMaps: List<String>)

    private fun checkProposal(
        binFile: File?,
        writes: List<Pair<TableDefinition, Map3d>>,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): Proposal {
        val own = writes.map { it.first.tableName }
        cellRefusal(binFile, writes)?.let { return Proposal(it, own) }
        if (binFile == null || !binFile.isFile) return Proposal(null, own)
        val names = own.joinToString(", ")
        val batch = runCatching {
            val plan = batchPlan(writes)
            // The confirmation dialog shows why a guessed KP layout cannot be resampled.
            val written = writes.mapTo(HashSet()) { it.first.zAxis.address }
            if (SharedAxisWritePlanner.siblingPairs(plan.impacts, tables)
                    .any { it.first.kpAddressNote && it.first.zAxis.address !in written }
            ) return Proposal(null, own)
            val batch = plan.buildBatch().also { session.binWriter.checkBatch(binFile, it) }
            val current = tables + plan.familyMaps.map { it.definition to it.map }
            batch.filter { (definition, proposed) ->
                val before = current.firstOrNull { it.first == definition }?.second
                before == null || changesStoredCells(session.binWriter, definition, before, proposed)
            }.map { it.first.tableName }
        }
        return batch.fold(
            onSuccess = { Proposal(null, it) },
            onFailure = { Proposal(it.message.orEmpty().ifBlank { "Refusing to write '$names'." }, own) },
        )
    }

    /** Why a cell or axis of [writes] cannot be stored. */
    private fun cellRefusal(binFile: File?, writes: List<Pair<TableDefinition, Map3d>>): String? {
        val fmt = DecimalFormat("0.####", DecimalFormatSymbols(Locale.ROOT))
        for ((tableDef, proposedMap) in writes) {
            val zRange = session.binWriter.encodableRange(tableDef.zAxis)
            for (r in proposedMap.zAxis.indices) {
                for (c in proposedMap.zAxis[r].indices) {
                    val v = proposedMap.zAxis[r][c]
                    if (!v.isFinite()) {
                        return "Refusing to write '${tableDef.tableName}': cell ($r, $c) is not finite."
                    }
                    if (zRange != null && (v < zRange.start - 1e-6 || v > zRange.endInclusive + 1e-6)) {
                        return "Refusing to write '${tableDef.tableName}': cell value ${fmt.format(v)} lies outside storable range [${fmt.format(zRange.start)}, ${fmt.format(zRange.endInclusive)}]."
                    }
                }
            }
            val xRange = tableDef.xAxis?.let(session.binWriter::encodableRange)
            if (xRange != null) {
                for (x in proposedMap.xAxis) {
                    if (!x.isFinite() || x < xRange.start - 1e-6 || x > xRange.endInclusive + 1e-6) {
                        return "Refusing to write '${tableDef.tableName}': ratio axis value ${fmt.format(x)} lies outside storable range [${fmt.format(xRange.start)}, ${fmt.format(xRange.endInclusive)}]."
                    }
                }
            }
            if (binFile != null && binFile.isFile) {
                val cellCountErr = session.binWriter.changedCellCount(binFile, tableDef, proposedMap).exceptionOrNull()
                if (cellCountErr != null) {
                    return cellCountErr.message ?: "Refusing to write '${tableDef.tableName}': invalid table encoding."
                }
            }
        }
        return null
    }

    override fun close() {
        loadGeneration.incrementAndGet()
        viewModelScope.cancel()
    }
}
