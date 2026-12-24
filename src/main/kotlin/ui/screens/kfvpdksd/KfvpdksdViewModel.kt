package ui.screens.kfvpdksd

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.KfvpdksdLogOutcome
import domain.session.CarSession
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
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Prepared write dialog payload for KFVPDKSD (+ any shared-axis siblings such as KFVPDKSE). */
data class KfvpdksdPendingWrite(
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
    val maxPressure: Array<Double>? = null,
    val boostChartPoints: List<Pair<Double, Double>> = emptyList(),
    val kfvpdksdResult: Kfvpdksd? = null,
    val outputMap: Map3d? = null,
    val isLoading: Boolean = false,
    val loadProgress: Float = 0f,
    val logFilePath: String = "No Directory Selected",
    val problem: String? = null,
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
 * Pure domain-to-UI mapping helpers for [KfvpdksdViewModel].
 */
object KfvpdksdUiMapper {
    fun missingAxisProblem(map: Map3d): String? =
        if (map.xAxis.isNotEmpty() && map.yAxis.isNotEmpty()) null
        else "Nothing can be calculated: this KFVPDKSD map's rpm or pressure ratio axis has no values."
}

/**
 * Presentation ViewModel for KFVPDKSD pressure-ratio/throttle-body delta calibration, WGDC safety
 * filtering, and shared-axis sibling writing — scoped to [CarSession].
 */
class KfvpdksdViewModel(
    private val session: CarSession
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

    private val _uiState = MutableStateFlow(KfvpdksdUiState(mapLabel = mapLabel))
    val uiState: StateFlow<KfvpdksdUiState> = _uiState.asStateFlow()

    init {
        rebuildState()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildState()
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
        session.calibration.selectMap(CalibrationMapSlot.KFVPDKSD, definition)
    }

    fun setFilterBaseSpringWgdc(enabled: Boolean) {
        filterBaseSpringWgdc = enabled
        rebuildState()
    }

    fun setSmoothRamp(enabled: Boolean) {
        smoothRamp = enabled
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
        rebuildState()
    }

    fun loadLogFiles(files: List<File>, label: String, holder: String = "it") {
        val runId = loadGeneration.incrementAndGet()
        loadJob?.cancel()
        // Clear stale suggestion while the new log selection parses so the table and Write
        // button never reflect an earlier selection during background loading.
        lastLog = null
        logFilePath = label
        isLoading = true
        logProblem = null
        loadProgress = 0f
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
            session.binWriter.writeBatchToDraft(batch)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        _uiState.update { it.copy(writeOutcome = outcome) }
        return outcome
    }

    @Synchronized
    private fun rebuildState() {
        val cal = session.calibration.state.value
        val kfvpdksdPair = session.calibration.findMap(CalibrationMapSlot.KFVPDKSD)
        val inputKfvpdksd = kfvpdksdPair?.second
        val pspvdkug = Kfvpdksd.readPspvdkug(cal.tables)

        val baseLayoutProblem = kfvpdksdPair?.first?.let {
            Kfvpdksd.layoutProblem(it) ?: (pspvdkug as? Kfvpdksd.Companion.Pspvdkug.Unreadable)?.reason
        }
        val layoutProblem = baseLayoutProblem ?: if (isDiagnosticRatioTable) {
            "MED9 KFVPDKLD is a boost-pressure diagnostic ratio table, not ME7's PSPVDKUG throttle-body delta switch. " +
                "ME7 0.95/1.00 fill calibration is disabled on MED9 to protect boost diagnostics."
        } else null

        val missingAxis = inputKfvpdksd?.let(KfvpdksdUiMapper::missingAxisProblem)
        val log = lastLog
        val wgdcSafety = log?.let { Kfvpdksd.analyzeWgdcSafety(it) }
        val activeMaxWgdc = if (filterBaseSpringWgdc) 5.0 else null

        val maxPressure: Array<Double>?
        val achievedRatio: Array<Double>?
        val unsampledRows: List<Int>
        if (log != null && inputKfvpdksd != null && missingAxis == null) {
            val rpmAxis = inputKfvpdksd.yAxis
            maxPressure = Kfvpdksd.parsePressure(log, rpmAxis, activeMaxWgdc)
            achievedRatio = Kfvpdksd.parseRatio(log, rpmAxis, activeMaxWgdc)
            unsampledRows = Kfvpdksd.rowsWithoutWotSamples(log, rpmAxis, activeMaxWgdc)
        } else {
            maxPressure = null
            achievedRatio = null
            unsampledRows = emptyList()
        }

        val axisProblem = if (achievedRatio != null && inputKfvpdksd != null && layoutProblem == null && missingAxis == null) {
            val throttleCol = session.workspace.state.value.logHeaders[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]
                ?: Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.defaultHeader
            Kfvpdksd.ratioAxisProblem(achievedRatio, inputKfvpdksd.xAxis, throttleCol)
        } else null

        val rescaledPressureRatio = if (
            achievedRatio != null && inputKfvpdksd != null &&
            layoutProblem == null && missingAxis == null && axisProblem == null
        ) {
            RescaleAxis.rescaleAxis(inputKfvpdksd.xAxis, achievedRatio.max())
        } else null

        val kfvpdksdResult = if (achievedRatio != null && rescaledPressureRatio != null && kfvpdksdPair != null) {
            val (definition, kfvpdksdMap) = kfvpdksdPair
            val suggestion = Kfvpdksd.generate(
                achievedRatio,
                kfvpdksdMap.yAxis,
                rescaledPressureRatio,
                throttled = session.binWriter.decodeRaw(definition.zAxis, Kfvpdksd.throttledCounts(pspvdkug).toLong()),
                open = session.binWriter.decodeRaw(definition.zAxis, Kfvpdksd.OPEN_COUNTS.toLong()),
                smoothTransitionCells = if (smoothRamp) 2 else 0
            )
            // Nothing is invented for an rpm the logs never reached at full throttle
            Kfvpdksd.keepCurrentRows(definition, kfvpdksdMap, rescaledPressureRatio, suggestion, unsampledRows)
        } else null

        val outputMap = if (kfvpdksdResult != null && rescaledPressureRatio != null && inputKfvpdksd != null) {
            Map3d(rescaledPressureRatio, inputKfvpdksd.yAxis, kfvpdksdResult.kfvpdksd)
        } else inputKfvpdksd

        val boostChartPoints = if (maxPressure != null && inputKfvpdksd != null) {
            val rpmAxis = inputKfvpdksd.yAxis
            rpmAxis.indices.map { i -> Pair(rpmAxis[i], maxPressure[i] * 0.0145038) }
        } else emptyList()

        val problem = layoutProblem ?: missingAxis ?: logProblem ?: axisProblem
        val note = unsampledRows.takeIf { kfvpdksdResult != null && it.isNotEmpty() }?.let { rows ->
            val rpm = inputKfvpdksd?.yAxis ?: return@let null
            // Their values are kept, but resampled onto the new ratio axis, so their stored words can change (#165).
            "rpm rows ${rows.joinToString { rpm[it].toInt().toString() }}: no WOT samples, " +
                "current values kept and resampled onto the new ratio axis"
        }
        val fillNote = if (kfvpdksdResult != null && pspvdkug is Kfvpdksd.Companion.Pspvdkug.Missing) {
            "PSPVDKUG is not in these definitions: the FR's 0.95 is assumed (stored ${Kfvpdksd.FR_THROTTLED_COUNTS})."
        } else null
        val wgdcWarning = if (!filterBaseSpringWgdc) wgdcSafety?.warningMessage else null
        val canWrite = !isLoading && cal.binLoaded && kfvpdksdPair != null && outputMap != null && kfvpdksdResult != null

        _uiState.update { prev ->
            prev.copy(
                mapLabel = mapLabel,
                binLoaded = cal.binLoaded,
                binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                tableDefinitions = cal.tableDefinitions,
                kfvpdksdPair = kfvpdksdPair,
                maxPressure = maxPressure,
                boostChartPoints = boostChartPoints,
                kfvpdksdResult = kfvpdksdResult,
                outputMap = outputMap,
                isLoading = isLoading,
                loadProgress = loadProgress,
                logFilePath = logFilePath,
                problem = problem,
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

    override fun close() {
        loadGeneration.incrementAndGet()
        viewModelScope.cancel()
    }
}
