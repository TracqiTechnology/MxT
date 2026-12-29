package ui.screens.kfvpdksd

import data.contract.Me7LogFileContract
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import data.writer.SharedAxisBatch
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.KfvpdksdLogOutcome
import domain.session.CarSession
import domain.session.calculateThrottleHandoff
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
    val plan: SharedAxisWritePlan
)

/**
 * Immutable UI state rendered by [KfvpdksdScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never accesses
 * `BinParser`, `BinWriter`, `KfvpdksdPreferences`, `KfvpdksdLogParser`, or `BinFilePreferences`.
 */
data class KfvpdksdUiState(
    val mapLabel: String = "KFVPDKSD",
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val kfvpdksdPair: Pair<TableDefinition, Map3d>? = null,
    val siblingPair: Pair<TableDefinition, Map3d>? = null,
    val siblingPreviewMap: Map3d? = null,
    val maxPressure: Array<Double>? = null,
    val boostChartPoints: List<Pair<Double, Double>> = emptyList(),
    val kfvpdksdResult: Kfvpdksd? = null,
    val outputMap: Map3d? = null,
    val isOutputEdited: Boolean = false,
    val isPspvdkugMissingFromDefinition: Boolean = false,
    val manualPspvdkugText: String = "",
    val needsBaseBoostRun: Boolean = false,
    /** The empty state holds logs with no base-boost run, which the tuner may calculate from anyway. */
    val canUseBoostedLogs: Boolean = false,
    val isLoading: Boolean = false,
    val binReading: Boolean = false,
    val loadProgress: Float = 0f,
    val logFilePath: String = "No Directory Selected",
    val problem: String? = null,
    val writeBlockedReason: String? = null,
    val note: String? = null,
    val fillNote: String? = null,
    val wgdcWarning: String? = null,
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
    val hasResult: Boolean get() = kfvpdksdResult != null
}

/**
 * Per-open-car choices on Throttle Handoff (`CarScopeOwner`-scoped), so leaving the page and coming
 * back keeps them: the hand-typed `PSPVDKUG` (#293) and "Use these logs" for [logSelection].
 */
class KfvpdksdSessionState {
    var manualPspvdkugText: String = ""
    var logSelection: String? = null
    var useBoostedLogs: Boolean = false
}

/**
 * Pure domain-to-UI mapping helpers for [KfvpdksdViewModel].
 */
object KfvpdksdUiMapper {
    fun missingAxisProblem(map: Map3d): String? =
        if (map.xAxis.isNotEmpty() && map.yAxis.isNotEmpty()) null
        else "Nothing can be calculated: this KFVPDKSD map's rpm or pressure ratio axis has no values."
}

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
    private var lastAutoSignature: Int = 0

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
                    editedOutputMap = null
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

    fun selectKfvpdksdMap(definition: TableDefinition) {
        editedOutputMap = null
        session.calibration.selectMap(CalibrationMapSlot.KFVPDKSD, definition)
    }

    fun setFilterBaseSpringWgdc(enabled: Boolean) {
        filterBaseSpringWgdc = enabled
        // Base-spring only leaves boosted logs with no rows: that is the empty state again.
        if (enabled) sessionState.useBoostedLogs = false
        editedOutputMap = null
        rebuildState()
    }

    fun setSmoothRamp(enabled: Boolean) {
        smoothRamp = enabled
        editedOutputMap = null
        rebuildState()
    }

    /** Calculates from logs that hold no base-boost run, with the active-duty warning. */
    fun useTheseLogs() {
        sessionState.useBoostedLogs = true
        filterBaseSpringWgdc = false
        editedOutputMap = null
        rebuildState()
    }

    fun updateManualPspvdkug(text: String) {
        sessionState.manualPspvdkugText = text
        session.settings.saveManualPspvdkug(text)
        editedOutputMap = null
        rebuildState()
    }

    fun editCalculatedMap(edited: Map3d) {
        editedOutputMap = Map3d(edited)
        rebuildState()
    }

    fun pasteCalculatedMap(pasted: Map3d): String? {
        val current = _uiState.value.outputMap ?: return "No calculated table to paste into."
        val rows = current.zAxis.size
        val cols = current.zAxis.firstOrNull()?.size ?: 0
        if (pasted.zAxis.size != rows || pasted.zAxis.any { it.size != cols }) {
            return "Pasted table dimensions (${pasted.zAxis.size}×${pasted.zAxis.firstOrNull()?.size ?: 0}) do not match ${rows}×${cols}."
        }
        if (pasted.zAxis.any { row -> row.any { !it.isFinite() } }) {
            return "Pasted table contains non-numeric values."
        }
        editedOutputMap = Map3d(
            current.xAxis.copyOf(),
            current.yAxis.copyOf(),
            Array(rows) { r -> pasted.zAxis[r].copyOf() },
        )
        rebuildState()
        return null
    }

    fun resetCalculatedEdits() {
        editedOutputMap = null
        rebuildState()
    }

    fun clearLogs() {
        loadGeneration.incrementAndGet()
        loadJob?.cancel()
        loadJob = null
        session.logs.clearKfvpdksdLogs()
        sessionState.logSelection = null
        sessionState.useBoostedLogs = false
        lastLog = null
        logProblem = null
        logFilePath = "No Directory Selected"
        isLoading = false
        loadProgress = 0f
        editedOutputMap = null
        rebuildState()
    }

    /** [selection] names the logs picked: a different one starts again without "Use these logs". */
    fun loadLogFiles(
        files: List<File>,
        label: String,
        holder: String = "it",
        selection: String = files.joinToString("|") { it.path },
    ) {
        val runId = loadGeneration.incrementAndGet()
        loadJob?.cancel()
        if (selection != sessionState.logSelection) {
            sessionState.logSelection = selection
            sessionState.useBoostedLogs = false
        }
        // Clear stale suggestion while the new log selection parses so the table and Write
        // button never reflect an earlier selection during background loading.
        lastLog = null
        logFilePath = label
        isLoading = true
        logProblem = null
        loadProgress = 0f
        editedOutputMap = null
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
        val tableDef = state.kfvpdksdPair?.first ?: return
        val output = state.outputMap ?: return
        val cal = session.calibration.state.value

        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = cal.definitionsInBin,
            tables = cal.tables,
            binFile = cal.binFile,
            primary = tableDef to output,
            currentPrimary = state.kfvpdksdPair.second,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        )

        _uiState.update {
            it.copy(
                pendingWrite = KfvpdksdPendingWrite(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(mapLabel),
                    baseText = "Are you sure you want to write $mapLabel to the binary?",
                    plan = plan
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
            session.binWriter.writeBatchToDraft(batch, asked = pending.target)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        if (outcome is BinWriteOutcome.Success) {
            editedOutputMap = null
        }
        _uiState.update { it.copy(writeOutcome = outcome) }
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

        val baseLayoutProblem = kfvpdksdPair?.first?.let {
            Kfvpdksd.layoutProblem(it) ?: (effectivePspvdkug as? Kfvpdksd.Companion.Pspvdkug.Unreadable)?.reason
        }
        val layoutProblem = baseLayoutProblem ?: if (isDiagnosticRatioTable) {
            "MED9 KFVPDKLD is a boost-pressure diagnostic ratio table, not ME7's PSPVDKUG throttle-body delta switch. " +
                "ME7 0.95/1.00 fill calibration is disabled on MED9 to protect boost diagnostics."
        } else null

        val missingAxis = inputKfvpdksd?.let(KfvpdksdUiMapper::missingAxisProblem)
        val log = lastLog
        val wgdcSafety = log?.let { Kfvpdksd.analyzeWgdcSafety(it) }
        val activeMaxWgdc = if (filterBaseSpringWgdc) 5.0 else null

        val boostedRunsOnly = wgdcSafety != null &&
            wgdcSafety.hasWgdcChannel &&
            wgdcSafety.totalWotSamples > 0 &&
            wgdcSafety.lowWgdcWotSamples == 0

        // MED9's KFVPDKLD is refused whatever the logs hold, but its boost chart waits for the 0 % run too.
        val needsBaseBoostRun = kfvpdksdPair != null &&
            (baseLayoutProblem == null || isDiagnosticRatioTable) &&
            missingAxis == null &&
            !isLoading &&
            ((log == null && logProblem == null) || (boostedRunsOnly && !sessionState.useBoostedLogs))

        val chartRpmAxis = if (kfvpdksdPair != null && inputKfvpdksd != null) {
            Kfvpdksd.rpmAxisOf(kfvpdksdPair.first, inputKfvpdksd)
        } else null
        val maxPressure: Array<Double>?
        val achievedRatio: Array<Double>?
        val unsampledRows: List<Int>
        if (log != null && inputKfvpdksd != null && chartRpmAxis != null && missingAxis == null && !needsBaseBoostRun) {
            val rpmAxis = inputKfvpdksd.yAxis
            maxPressure = Kfvpdksd.parsePressure(log, chartRpmAxis, activeMaxWgdc)
            achievedRatio = Kfvpdksd.parseRatio(log, rpmAxis, activeMaxWgdc)
            unsampledRows = Kfvpdksd.rowsWithoutWotSamples(log, rpmAxis, activeMaxWgdc)
        } else {
            maxPressure = null
            achievedRatio = null
            unsampledRows = emptyList()
        }

        val maxStorableRatio = kfvpdksdPair?.first?.xAxis?.let(session.binWriter::encodableRange)?.endInclusive
        val axisProblem = if (achievedRatio != null && inputKfvpdksd != null && layoutProblem == null && missingAxis == null) {
            val throttleCol = session.workspace.state.value.logHeaders[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]
                ?: Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.defaultHeader
            Kfvpdksd.ratioAxisProblem(
                achievedRatio = achievedRatio,
                ratioAxis = inputKfvpdksd.xAxis,
                throttleColumn = throttleCol,
                maxStorableRatio = maxStorableRatio,
                tableName = kfvpdksdPair.first.tableName,
            )
        } else null

        val rescaledPressureRatio = if (
            achievedRatio != null && inputKfvpdksd != null &&
            layoutProblem == null && missingAxis == null && axisProblem == null
        ) {
            RescaleAxis.rescaleAxis(inputKfvpdksd.xAxis, achievedRatio.max())
        } else null

        val kfvpdksdResult = if (achievedRatio != null && rescaledPressureRatio != null && kfvpdksdPair != null) {
            calculateThrottleHandoff(
                kfvpdksdPair, achievedRatio, rescaledPressureRatio, unsampledRows,
                effectivePspvdkug, smoothRamp, session.binWriter,
            )
        } else null

        val autoOutputMap = if (kfvpdksdResult != null && rescaledPressureRatio != null && inputKfvpdksd != null) {
            Map3d(rescaledPressureRatio, inputKfvpdksd.yAxis, kfvpdksdResult.kfvpdksd)
        } else null

        val autoSig = (kfvpdksdPair?.first?.hashCode() ?: 0) * 31 + (autoOutputMap?.hashCode() ?: 0)
        if (autoSig != lastAutoSignature) {
            lastAutoSignature = autoSig
            editedOutputMap = null
        }

        val effectiveOutputMap = editedOutputMap ?: autoOutputMap ?: inputKfvpdksd
        val isOutputEdited = editedOutputMap != null && autoOutputMap != null

        // Resolve shared-axis sibling (e.g. KFVPDKSE on ME7) for the sibling pill & preview
        val siblingPair = kfvpdksdPair?.let { findSiblingPair(it.first, cal.tables) }
        val siblingWriteMap = if (siblingPair != null && effectiveOutputMap != null && kfvpdksdResult != null) {
            SharedAxisBatch.build(
                primary = kfvpdksdPair.first to effectiveOutputMap,
                siblings = listOf(siblingPair),
                currentPrimary = kfvpdksdPair.second,
            ).getOrNull(1)?.second
        } else null

        // #294: catch any encoding/range/overlap refusal BEFORE the Write button (never clamping, W5)
        val writerRefusalReason = if (
            kfvpdksdPair != null && effectiveOutputMap != null && kfvpdksdResult != null &&
            layoutProblem == null && missingAxis == null && logProblem == null && axisProblem == null
        ) {
            validateProposalBeforeWrite(
                binFile = cal.binFile,
                tableDef = kfvpdksdPair.first,
                currentMap = kfvpdksdPair.second,
                proposedMap = effectiveOutputMap,
                definitionsInBin = cal.definitionsInBin,
                tables = cal.tables,
            )
        } else null

        val boostChartPoints = if (maxPressure != null && chartRpmAxis != null) {
            chartRpmAxis.indices.map { i -> Pair(chartRpmAxis[i], maxPressure[i] * 0.0145038) }
        } else emptyList()

        val problem = layoutProblem ?: missingAxis ?: logProblem ?: axisProblem ?: writerRefusalReason
        val note = unsampledRows.takeIf { kfvpdksdResult != null && it.isNotEmpty() }?.let { rows ->
            val rpm = inputKfvpdksd?.yAxis ?: return@let null
            // Their values are kept, but resampled onto the new ratio axis, so their stored words can change (#165).
            "rpm rows ${rows.joinToString { rpm[it].toInt().toString() }}: no WOT samples, " +
                "current values kept and resampled onto the new ratio axis"
        }
        val fillNote = when {
            kfvpdksdResult != null && effectivePspvdkug is Kfvpdksd.Companion.Pspvdkug.Missing ->
                "PSPVDKUG is not in these definitions: the FR's 0.95 is assumed (stored ${Kfvpdksd.FR_THROTTLED_COUNTS})."
            kfvpdksdResult != null && isPspvdkugMissing && effectivePspvdkug is Kfvpdksd.Companion.Pspvdkug.Found ->
                "Using entered PSPVDKUG (stored ${Kfvpdksd.throttledCounts(effectivePspvdkug)})."
            else -> null
        }
        val wgdcWarning = if (!filterBaseSpringWgdc && !needsBaseBoostRun) wgdcSafety?.warningMessage else null

        val writeBlockedReason = when {
            kfvpdksdPair == null -> "$mapLabel is not in this definition"
            problem != null -> problem
            needsBaseBoostRun -> "Needs the 0 % run"
            !cal.binLoaded -> "Load a BIN file to write."
            isLoading -> "Loading logs..."
            kfvpdksdResult == null || effectiveOutputMap == null -> "No suggestion calculated."
            else -> null
        }
        val binReading = cal.isReading || cal.isRereadPending
        val canWrite = !binReading && writeBlockedReason == null && kfvpdksdPair != null && effectiveOutputMap != null &&
            (changesStoredCells(session.binWriter, kfvpdksdPair.first, kfvpdksdPair.second, effectiveOutputMap) ||
                (siblingPair != null && siblingWriteMap != null &&
                    changesStoredCells(session.binWriter, siblingPair.first, siblingPair.second, siblingWriteMap)))

        _uiState.update { prev ->
            prev.copy(
                mapLabel = mapLabel,
                binLoaded = cal.binLoaded,
                binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                tableDefinitions = cal.tableDefinitions,
                kfvpdksdPair = kfvpdksdPair,
                siblingPair = siblingPair,
                siblingPreviewMap = siblingWriteMap ?: siblingPair?.second,
                maxPressure = maxPressure,
                boostChartPoints = boostChartPoints,
                kfvpdksdResult = kfvpdksdResult,
                outputMap = effectiveOutputMap,
                isOutputEdited = isOutputEdited,
                isPspvdkugMissingFromDefinition = isPspvdkugMissing && !isDiagnosticRatioTable,
                manualPspvdkugText = sessionState.manualPspvdkugText,
                needsBaseBoostRun = needsBaseBoostRun,
                canUseBoostedLogs = needsBaseBoostRun && log != null,
                isLoading = isLoading,
                binReading = binReading,
                loadProgress = loadProgress,
                logFilePath = logFilePath,
                problem = problem,
                writeBlockedReason = writeBlockedReason,
                note = note,
                fillNote = fillNote,
                wgdcWarning = wgdcWarning,
                hasWgdcChannel = wgdcSafety?.hasWgdcChannel == true,
                filterBaseSpringWgdc = filterBaseSpringWgdc,
                smoothRamp = smoothRamp,
                canWrite = canWrite
            )
        }
    }

    private fun findSiblingPair(
        primaryDef: TableDefinition,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): Pair<TableDefinition, Map3d>? {
        val xAddr = primaryDef.xAxis?.address?.takeIf { it > 0 } ?: return null
        val siblings = tables.filter { (def, _) ->
            def.zAxis.address != primaryDef.zAxis.address &&
                def.tableName != primaryDef.tableName &&
                def.xAxis?.address == xAddr
        }
        return siblings.firstOrNull { it.first.tableName.equals("KFVPDKSE", ignoreCase = true) }
            ?: siblings.firstOrNull()
    }

    private fun validateProposalBeforeWrite(
        binFile: File?,
        tableDef: TableDefinition,
        currentMap: Map3d,
        proposedMap: Map3d,
        definitionsInBin: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): String? {
        val fmt = DecimalFormat("0.####", DecimalFormatSymbols(Locale.ROOT))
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
            val impacts = SharedAxisQuery.affectedTables(definitionsInBin, tableDef, proposedMap, currentMap)
            val batch = runCatching {
                SharedAxisBatch.build(
                    primary = tableDef to proposedMap,
                    siblings = SharedAxisWritePlanner.siblingPairs(impacts, tables),
                    currentPrimary = currentMap,
                )
            }.getOrElse {
                return it.message.orEmpty().ifBlank { "Refusing to write '${tableDef.tableName}'." }
            }
            try {
                SharedAxisWritePlanner.refuseUnreliableKpResample(batch, listOf(tableDef))
            } catch (_: IllegalArgumentException) {
                // The confirmation dialog shows why a guessed KP layout cannot be resampled.
                return null
            }
            val checkErr = runCatching { session.binWriter.checkBatch(binFile, batch) }.exceptionOrNull()
            if (checkErr != null) {
                return checkErr.message.orEmpty().ifBlank { "Refusing to write '${tableDef.tableName}'." }
            }
        }
        return null
    }

    override fun close() {
        loadGeneration.incrementAndGet()
        viewModelScope.cancel()
    }
}
