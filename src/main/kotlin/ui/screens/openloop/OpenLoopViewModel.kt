package ui.screens.openloop

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import domain.math.CurveFitter
import domain.math.map.Map3d
import domain.model.airflow.AirflowEstimation
import domain.model.airflow.AirflowEstimationManager
import domain.model.mlhfm.MlhfmCurve
import domain.model.mlhfm.MlhfmFitter
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrection
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import domain.model.openloopfueling.align.LogAligner
import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopLogMatcher
import domain.model.openloopfueling.align.OpenLoopLogMatches
import domain.model.openloopfueling.align.OpenLoopMe7Log
import domain.model.openloopfueling.align.OpenLoopPullFilter
import domain.model.openloopfueling.align.OpenLoopPulls
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.OpenLoopFilterSettings
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/** Pure presentation data for the Open Loop Fueling chart (no Compose/color types). */
data class OpenLoopFuelingPlot(
    val desiredAfrSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList(),
    val actualAfrSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList()
)

/** Pure presentation data for the Open Loop Airflow chart. */
data class OpenLoopAirflowPlot(
    val measuredSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList(),
    val estimatedSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList()
)

/**
 * Immutable UI state rendered by [OpenLoopScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `OpenLoopLogParser`, `AfrLogParser`, `OpenLoopFuelingLogFilterPreferences`,
 * `MlhfmPreferences`, `BinWriter`, `ProfileManager`, or `EcuPlatformPreference`.
 */
data class OpenLoopUiState(
    val hasMlhfmCapability: Boolean = true,
    val binLoaded: Boolean = false,
    val mlhfmPair: Pair<TableDefinition, Map3d>? = null,
    val mapError: String? = null,
    val me7Logs: List<OpenLoopMe7Log> = emptyList(),
    val widebandLogs: List<OpenLoopWidebandLog> = emptyList(),
    /** Pairs whose offset the user set by hand. */
    val manualOffsets: Map<LogPairKey, Double> = emptyMap(),
    val matches: OpenLoopLogMatches = OpenLoopLogMatches.NONE,
    /** [matches] are being worked out for the logs, offsets or filter just set. */
    val matching: Boolean = false,
    val filterSettings: OpenLoopFilterSettings = OpenLoopFilterSettings(),
    val correction: OpenLoopMlhfmCorrection? = null,
    val airflowEstimation: AirflowEstimation? = null,
    val fuelingPlot: OpenLoopFuelingPlot = OpenLoopFuelingPlot(),
    val airflowPlot: OpenLoopAirflowPlot = OpenLoopAirflowPlot(),
    val me7FileNames: List<String> = emptyList(),
    val logProblem: String? = null,
    val afrFileNames: List<String> = emptyList(),
    val afrProblem: String? = null,
    val selectedTab: Int = 0,
    val fitError: String? = null,
    val mlhfmWriteOutcome: BinWriteOutcome? = null,
    val correctionWriteOutcome: BinWriteOutcome? = null
) {
    val hasMap: Boolean get() = mlhfmPair != null
    val hasMe7Logs: Boolean get() = me7Logs.isNotEmpty()
    val hasAfrLogs: Boolean get() = widebandLogs.isNotEmpty() || me7Logs.any { it.hasOwnWideband }
    val hasCorrection: Boolean get() = correction != null

    /** Picked logs are still being read or compared. */
    val readingLogs: Boolean
        get() = matching || (me7FileNames.isNotEmpty() && me7Logs.isEmpty() && logProblem == null) ||
            (afrFileNames.isNotEmpty() && widebandLogs.isEmpty() && afrProblem == null)

    fun isTabEnabled(index: Int): Boolean = when (index) {
        0 -> true
        1 -> hasMap && hasCorrection
        2 -> hasMap && hasMe7Logs && hasAfrLogs && hasCorrection
        else -> true
    }
}

/**
 * One ME7 log and one wideband log on the Alignment tab. A shift of zero is where the two clocks agree, or where both
 * logs start if the clocks put them apart.
 */
data class OpenLoopAlignmentView(
    val key: LogPairKey,
    val offsetSeconds: Double,
    val clockOffsetSeconds: Double,
    val alignment: LogAlignment,
    val me7Rpm: List<Pair<Double, Double>>,
    /** On the ME7 log's time. */
    val widebandRpm: List<Pair<Double, Double>>,
    /** Start and end of each open-loop pull of the ME7 log. */
    val pulls: List<Pair<Double, Double>>,
) {
    val shiftSeconds: Double get() = offsetSeconds - clockOffsetSeconds
}

internal fun OpenLoopFilterSettings.pullFilter() = OpenLoopPullFilter(
    minThrottleAngle, minRpm, minMe7Points, minAfrPoints, maxAfr, transportLagMs, widebandMe75Mode,
)

/**
 * Pure domain-to-UI mappers for Open Loop fueling and airflow charts.
 */
object OpenLoopUiMapper {

    /**
     * Requested and measured AFR of every measured pull. While nothing is measured, the pulls of the ME7 logs (or of
     * the wideband logs, without an ME7 log): AFR from another drive is never drawn against this one's request.
     */
    fun mapFuelingPlot(
        me7Logs: List<OpenLoopMe7Log>,
        widebandLogs: List<OpenLoopWidebandLog>,
        matches: OpenLoopLogMatches,
        settings: OpenLoopFilterSettings
    ): OpenLoopFuelingPlot {
        val filter = settings.pullFilter()
        val measured = matches.aligned.flatMap { OpenLoopPulls.measured(it, filter) }
        val me7Pulls = if (measured.isNotEmpty()) measured.map { it.me7 }
        else me7Logs.flatMap { OpenLoopPulls.inMe7Log(it.data, filter) }

        val desired = me7Pulls.mapIndexedNotNull { i, pull ->
            val requested = pull[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER] ?: return@mapIndexedNotNull null
            val rpm = pull[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return@mapIndexedNotNull null
            "Desired AFR ${i + 1}" to rpm.indices.map { rpm[it] to requested[it] * settings.stoichAfr }
        }
        val actual = when {
            measured.isNotEmpty() -> measured.mapIndexed { i, pull ->
                val rpm = pull.me7[Me7LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
                "Actual AFR ${i + 1}" to rpm.indices.mapNotNull { j -> pull.measuredAfr[j]?.let { rpm[j] to it } }
            }
            me7Logs.isEmpty() -> widebandLogs.flatMap { OpenLoopPulls.inWidebandLog(it.data, filter) }.mapIndexed { i, pull ->
                val afr = pull[AfrLogFileContract.AFR_HEADER].orEmpty()
                "Actual AFR ${i + 1}" to pull[AfrLogFileContract.RPM_HEADER].orEmpty().mapIndexed { j, rpm -> rpm to afr[j] }
            }
            else -> emptyList()
        }
        return OpenLoopFuelingPlot(desiredAfrSeries = desired, actualAfrSeries = actual)
    }

    /** The two engine speeds on the ME7 log's time, at the offset the pair has now. */
    fun mapAlignment(state: OpenLoopUiState, key: LogPairKey): OpenLoopAlignmentView? {
        val me7 = state.me7Logs.firstOrNull { it.id == key.me7Id } ?: return null
        val wideband = state.widebandLogs.firstOrNull { it.id == key.widebandId } ?: return null
        val match = state.matches.logs.firstOrNull { it.id == key.me7Id }
            ?.widebands?.firstOrNull { it.id == key.widebandId } ?: return null
        // A shift by hand does not move the zero it is counted from.
        val clock = LogAligner.clockOffset(me7.rpm, wideband.rpm, me7.startClock, near = match.automaticOffset)
        val offset = state.manualOffsets[key] ?: match.automaticOffset ?: clock
        return OpenLoopAlignmentView(
            key = key,
            offsetSeconds = offset,
            clockOffsetSeconds = clock,
            alignment = match.alignment,
            me7Rpm = List(me7.rpm.size) { me7.rpm.time(it) to me7.rpm.rpm(it) },
            widebandRpm = List(wideband.rpm.size) { wideband.rpm.time(it) - offset to wideband.rpm.rpm(it) },
            pulls = OpenLoopPulls.inMe7Log(me7.data, state.filterSettings.pullFilter()).mapNotNull { pull ->
                pull[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]?.let { it.first() to it.last() }
            },
        )
    }

    fun mapAirflowPlot(airflowEstimation: AirflowEstimation?): OpenLoopAirflowPlot {
        if (airflowEstimation == null) return OpenLoopAirflowPlot()
        val measured = mutableListOf<Pair<String, List<Pair<Double, Double>>>>()
        var count = 1
        for (i in airflowEstimation.measuredAirflowGramsPerSecondLogs.indices) {
            val airflow = airflowEstimation.measuredAirflowGramsPerSecondLogs[i]
            val rpm = airflowEstimation.measuredRpmLogs[i]
            measured.add("Measured Airflow ${count++}" to rpm.indices.map { j -> rpm[j] to airflow[j] })
        }

        val estimated = mutableListOf<Pair<String, List<Pair<Double, Double>>>>()
        count = 1
        for (i in airflowEstimation.estimatedAirflowGramsPerSecondLogs.indices) {
            val airflow = airflowEstimation.estimatedAirflowGramsPerSecondLogs[i]
            val rpm = airflowEstimation.measuredRpmLogs[i]
            estimated.add("Estimated Airflow ${count++}" to rpm.indices.map { j -> rpm[j] to airflow[j] })
        }

        return OpenLoopAirflowPlot(measuredSeries = measured, estimatedSeries = estimated)
    }
}

/**
 * Presentation ViewModel for Open-Loop MLHFM calibration, scoped to a single [CarSession].
 *
 * All async ME7/AFR log parsing and correction/airflow estimation runs execute inside
 * child coroutines of [CarSession.scope] and cancel automatically on car close/switch.
 */
class OpenLoopViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val _uiState = MutableStateFlow(
        OpenLoopUiState(
            hasMlhfmCapability = session.ecuModule.workflow.capabilities.hasMlhfmTable,
            filterSettings = session.settings.loadOpenLoopSettings()
        )
    )
    val uiState: StateFlow<OpenLoopUiState> = _uiState.asStateFlow()

    private val filterTick = MutableStateFlow(0)
    private val matcher = OpenLoopLogMatcher()
    private var calculationJob: Job? = null
    private var me7LoadJob: Job? = null
    private var afrLoadJob: Job? = null
    private var lastMe7Signature: String? = null
    private var lastAfrSignature: String? = null

    init {
        applyObservedInputs(currentInputs())
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            combine(
                session.calibration.state,
                session.logs.openLoopLogs,
                session.logs.widebandLogs,
                session.settings.profileVersion,
                combine(filterTick, session.logs.manualOffsets) { _, offsets -> offsets }
            ) { cal, me7Logs, widebandLogs, _, offsets ->
                ObservedInputs(
                    binLoaded = cal.binLoaded,
                    nativeMlhfm = session.calibration.findMap(CalibrationMapSlot.MLHFM),
                    me7Logs = me7Logs,
                    widebandLogs = widebandLogs,
                    manualOffsets = offsets,
                    filterSettings = session.settings.loadOpenLoopSettings()
                )
            }.collect { inputs ->
                applyObservedInputs(inputs)
            }
        }
    }

    private data class ObservedInputs(
        val binLoaded: Boolean,
        val nativeMlhfm: Pair<TableDefinition, Map3d>?,
        val me7Logs: List<OpenLoopMe7Log>,
        val widebandLogs: List<OpenLoopWidebandLog>,
        val manualOffsets: Map<LogPairKey, Double>,
        val filterSettings: OpenLoopFilterSettings
    )

    private fun currentInputs(): ObservedInputs = ObservedInputs(
        binLoaded = session.calibration.state.value.binLoaded,
        nativeMlhfm = session.calibration.findMap(CalibrationMapSlot.MLHFM),
        me7Logs = session.logs.openLoopLogs.value,
        widebandLogs = session.logs.widebandLogs.value,
        manualOffsets = session.logs.manualOffsets.value,
        filterSettings = session.settings.loadOpenLoopSettings()
    )

    private fun applyObservedInputs(inputs: ObservedInputs) {
        val hasCapability = session.ecuModule.workflow.capabilities.hasMlhfmTable
        val curveResult = runCatching {
            inputs.nativeMlhfm?.let { it.first to MlhfmCurve.toColumn(it.second) }
        }
        val mlhfmPair = curveResult.getOrNull().takeIf { hasCapability }
        val mapError = curveResult.exceptionOrNull()?.message

        val prev = _uiState.value
        val logsOrFilterChanged = prev.me7Logs != inputs.me7Logs ||
            prev.widebandLogs != inputs.widebandLogs ||
            prev.manualOffsets != inputs.manualOffsets ||
            prev.filterSettings != inputs.filterSettings
        val shouldRecompute = logsOrFilterChanged || prev.mlhfmPair != mlhfmPair ||
            (mlhfmPair != null && prev.matches.aligned.isNotEmpty() &&
                prev.correction == null && calculationJob?.isActive != true)

        val isPostWriteBinReread = mlhfmPair != null &&
            prev.mlhfmPair?.first == mlhfmPair.first &&
            !logsOrFilterChanged &&
            prev.correction != null
        val dropDerivedNow = shouldRecompute && !isPostWriteBinReread

        _uiState.update { state ->
            state.copy(
                hasMlhfmCapability = hasCapability,
                binLoaded = inputs.binLoaded,
                mlhfmPair = mlhfmPair,
                mapError = mapError,
                me7Logs = inputs.me7Logs,
                widebandLogs = inputs.widebandLogs,
                manualOffsets = inputs.manualOffsets,
                filterSettings = inputs.filterSettings,
                correction = if (dropDerivedNow) null else state.correction,
                airflowEstimation = if (dropDerivedNow) null else state.airflowEstimation,
                airflowPlot = if (dropDerivedNow) OpenLoopAirflowPlot() else state.airflowPlot
            )
        }

        if (shouldRecompute) recompute(mlhfmPair, inputs)
    }

    /** Pairs the logs, then corrects MLHFM from the pulls a wideband log recorded with the ME7 log measured. */
    private fun recompute(pair: Pair<TableDefinition, Map3d>?, inputs: ObservedInputs) {
        calculationJob?.cancel()
        val settings = inputs.filterSettings
        _uiState.update { it.copy(matching = true) }
        calculationJob = viewModelScope.launch(session.dispatchers.default) {
            val matches = matcher.match(
                inputs.me7Logs,
                inputs.widebandLogs,
                settings.pullFilter(),
                settings.stoichAfr,
                session.logs::extractEmbeddedAfr,
                inputs.manualOffsets,
                beforeEach = { ensureActive() },
            )
            val fuelingPlot = OpenLoopUiMapper.mapFuelingPlot(inputs.me7Logs, inputs.widebandLogs, matches, settings)
            ensureActive()
            _uiState.update { it.copy(matches = matches, matching = false, fuelingPlot = fuelingPlot) }
            if (pair == null || matches.aligned.isEmpty()) {
                _uiState.update {
                    it.copy(correction = null, airflowEstimation = null, airflowPlot = OpenLoopAirflowPlot())
                }
                return@launch
            }

            val manager = OpenLoopMlhfmCorrectionManager(
                settings.minThrottleAngle,
                settings.minRpm,
                settings.minMe7Points,
                settings.minAfrPoints,
                settings.maxAfr,
                mlofsKgH = settings.mlofsKgH,
                stoichAfr = settings.stoichAfr,
                transportLagMs = settings.transportLagMs,
                widebandMe75Mode = settings.widebandMe75Mode,
                cleanBinning = settings.cleanBinning
            )
            manager.correct(matches.aligned, pair.second)

            val afManager = AirflowEstimationManager(
                settings.minThrottleAngle,
                settings.minRpm,
                settings.minMe7Points,
                settings.minAfrPoints,
                settings.maxAfr,
                settings.fuelInjectorSize,
                settings.numFuelInjectors,
                settings.gasolineGramsPerCubicCentimeter,
                tvubDeadTimeMs = settings.tvubDeadTimeMs,
                widebandMe75Mode = settings.widebandMe75Mode,
                transportLagMs = settings.transportLagMs
            )
            afManager.estimate(matches.aligned)

            ensureActive()
            val computedCorrection = manager.openLoopCorrection
            val computedAirflow = afManager.airflowEstimation
            val airflowPlot = OpenLoopUiMapper.mapAirflowPlot(computedAirflow)
            _uiState.update {
                it.copy(
                    correction = computedCorrection,
                    airflowEstimation = computedAirflow,
                    airflowPlot = airflowPlot,
                    fitError = null
                )
            }
        }
    }

    fun selectTab(index: Int) {
        _uiState.update { state ->
            if (state.isTabEnabled(index)) state.copy(selectedTab = index) else state
        }
    }

    fun setInitialTab(index: Int) {
        _uiState.update { it.copy(selectedTab = index) }
    }

    /** Synchronize the open car's ME7 open-loop log selection with this ViewModel. */
    fun onMe7ToolLogsChanged(signature: String, files: List<File>) {
        if (signature == lastMe7Signature) return
        lastMe7Signature = signature

        me7LoadJob?.cancel()
        _uiState.update { it.copy(me7FileNames = files.map(File::getName), logProblem = null) }
        if (files.isEmpty()) {
            _uiState.update { it.copy(selectedTab = 0) }
            session.logs.clearOpenLoopLogs()
            return
        }
        me7LoadJob = viewModelScope.launch {
            val problem = problemOf { session.logs.loadOpenLoopFiles(files).problems }
            ensureActive()
            _uiState.update { it.copy(logProblem = problem) }
        }
    }

    /** Synchronize the open car's external wideband (Zeitronix) AFR log selection with this ViewModel. */
    fun onAfrToolLogsChanged(signature: String, files: List<File>) {
        if (signature == lastAfrSignature) return
        lastAfrSignature = signature

        afrLoadJob?.cancel()
        _uiState.update { it.copy(afrFileNames = files.map(File::getName), afrProblem = null) }
        if (files.isEmpty()) {
            _uiState.update { it.copy(selectedTab = 0) }
            session.logs.clearWidebandLogs()
            return
        }
        afrLoadJob = viewModelScope.launch {
            val problem = problemOf { session.logs.loadWidebandFiles(files).problems }
            ensureActive()
            _uiState.update { it.copy(afrProblem = problem) }
        }
    }

    private suspend fun problemOf(load: suspend () -> List<String>): String? = try {
        load().joinToString("\n").ifEmpty { null }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }

    /** Places a wideband log on an ME7 log's time by hand; null goes back to the automatic alignment. */
    fun setManualOffset(key: LogPairKey, offsetSeconds: Double?) = session.logs.setManualOffset(key, offsetSeconds)

    fun saveFilterSettings(settings: OpenLoopFilterSettings) {
        session.settings.saveOpenLoopSettings(settings)
        filterTick.update { it + 1 }
    }

    fun clearFitError() {
        _uiState.update { it.copy(fitError = null) }
    }

    fun fitPolynomial(degreeText: String, enforceMonotone: Boolean) {
        val current = _uiState.value.correction ?: return
        val parsedDegree = degreeText.toIntOrNull()
        if (parsedDegree == null) {
            _uiState.update {
                it.copy(
                    fitError = "Polynomial degree must be an integer between 1 and ${CurveFitter.MAX_POLYNOMIAL_DEGREE}."
                )
            }
            return
        }
        try {
            val fitMlhfm = MlhfmFitter.fitMlhfm(
                current.correctedMlhfm,
                parsedDegree,
                enforceMonotone = enforceMonotone,
                mlofsKgH = _uiState.value.filterSettings.mlofsKgH
            )
            _uiState.update { it.copy(correction = current.copy(fitMlhfm = fitMlhfm), fitError = null) }
        } catch (e: IllegalArgumentException) {
            _uiState.update { it.copy(fitError = e.message ?: "Invalid polynomial degree.") }
        }
    }

    fun autoFitPolynomial(degree: Int) {
        val current = _uiState.value.correction ?: return
        if (current.correctedMlhfm.yAxis.isEmpty()) return
        val fitMlhfm = MlhfmFitter.fitMlhfm(current.correctedMlhfm, degree)
        _uiState.update { it.copy(correction = current.copy(fitMlhfm = fitMlhfm), fitError = null) }
    }

    fun clearSuccessMlhfmWriteOutcome() {
        _uiState.update {
            if (it.mlhfmWriteOutcome is BinWriteOutcome.Success) it.copy(mlhfmWriteOutcome = null) else it
        }
    }

    fun clearSuccessCorrectionWriteOutcome() {
        _uiState.update {
            if (it.correctionWriteOutcome is BinWriteOutcome.Success) it.copy(correctionWriteOutcome = null) else it
        }
    }

    /** Write MLHFM from the MLHFM tab (`fitMlhfm` if non-empty, else `correctedMlhfm`). */
    fun writeFromMlhfmTab(): BinWriteOutcome {
        val current = _uiState.value.correction
        val mlhfm = current?.let { c ->
            c.fitMlhfm.let { if (it.yAxis.isNotEmpty()) it else c.correctedMlhfm }
        }
        val outcome = writeMlhfmInternal(mlhfm)
        _uiState.update { it.copy(mlhfmWriteOutcome = outcome) }
        return outcome
    }

    /** Write MLHFM from the Correction tab (`fitMlhfm`). */
    fun writeFromCorrectionTab(): BinWriteOutcome {
        val mlhfm = _uiState.value.correction?.fitMlhfm
        val outcome = writeMlhfmInternal(mlhfm)
        _uiState.update { it.copy(correctionWriteOutcome = outcome) }
        return outcome
    }

    private fun writeMlhfmInternal(mlhfm: Map3d?): BinWriteOutcome {
        val nativePair = session.calibration.findMap(CalibrationMapSlot.MLHFM)
            ?: return BinWriteOutcome.Error("MLHFM map not configured")
        if (mlhfm == null) return BinWriteOutcome.Error("No correction data available")
        val targetMap = try {
            MlhfmCurve.forWrite(mlhfm, nativePair.second)
        } catch (e: Exception) {
            return BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        return session.binWriter.writeToDraft(nativePair.first, targetMap)
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
