package ui.screens.closedloop

import data.contract.Me7LogFileContract
import data.parser.me7log.LogLoadProgress
import data.parser.xdf.TableDefinition
import data.project.revLabel
import domain.derivative.Derivative
import domain.math.CurveFitter
import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopFuelingCorrection
import domain.model.closedloopfueling.ClosedLoopFuelingCorrectionManager
import domain.model.mlhfm.MlhfmCurve
import domain.model.mlhfm.MlhfmFitter
import data.project.draft.WriteTarget
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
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
import ui.screens.fueling.MafHousingUiState
import ui.screens.fueling.MlhfmHousing
import java.io.Closeable
import java.io.File

/**
 * Pure presentation model for the Closed Loop derivative scatter plot (domain log samples
 * mapped into included/excluded series without any Compose/color coupling).
 */
data class ClosedLoopDerivativePlot(
    val excludedPoints: List<Pair<Double, Double>> = emptyList(),
    val includedPoints: List<Pair<Double, Double>> = emptyList()
)

/**
 * Immutable UI state rendered by [ClosedLoopScreen].
 *
 * Mapped cleanly from [CarSession] domain ports via [ClosedLoopUiMapper] so the Composable
 * never touches `BinParser`, `BinWriter`, `ClosedLoopLogParser`, or `ClosedLoopFuelingLogPreferences`.
 */
data class ClosedLoopUiState(
    val hasMlhfmCapability: Boolean = true,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val mlhfmPair: Pair<TableDefinition, Map3d>? = null,
    val mapError: String? = null,
    val logs: Map<Me7LogFileContract.Header, List<Double>> = emptyMap(),
    val loadProgress: LogLoadProgress? = null,
    val logProblem: String? = null,
    /** Logs left out of a load that did give a result (#307). */
    val skippedNote: String? = null,
    val filterSettings: ClosedLoopFilterSettings = ClosedLoopFilterSettings(),
    val correction: ClosedLoopFuelingCorrection? = null,
    val editedMlhfm: Map3d? = null,
    val polynomialDegreeText: String = "6",
    val enforceMonotone: Boolean = false,
    val activeRevisionLabel: String = "BIN",
    val derivativePlot: ClosedLoopDerivativePlot = ClosedLoopDerivativePlot(),
    val selectedTab: Int = 0,
    val fitError: String? = null,
    val writeOutcome: BinWriteOutcome? = null,
    val housing: MafHousingUiState = MafHousingUiState(),
    /** The file's curve moved to the car's MAF housing; null when there is nothing to move. */
    val startingMlhfm: Map3d? = null
) {
    val hasMap: Boolean get() = mlhfmPair != null
    val mlhfmMapName: String? get() = mlhfmPair?.first?.tableName
    val hasLogs: Boolean get() = logs.isNotEmpty()
    val hasCorrection: Boolean get() = correction != null
    val canWrite: Boolean get() = binLoaded && hasMap
    val detectedMlofsKgH: Double get() = mlhfmPair?.second?.let { MlhfmCurve.detectMlofsKgH(it) } ?: 0.0

    val effectiveMlhfm: Map3d?
        get() = editedMlhfm ?: correction?.let { c ->
            c.fitMlhfm.takeIf { it.yAxis.isNotEmpty() } ?: c.correctedMlhfm
        } ?: startingMlhfm

    /** What a write from this page could have put in the file. */
    internal val offeredMlhfm: List<Map3d>
        get() = listOfNotNull(effectiveMlhfm, correction?.fitMlhfm?.takeIf { it.yAxis.isNotEmpty() })

    fun isTabEnabled(index: Int): Boolean = when (index) {
        0 -> hasMlhfmCapability
        1 -> hasMlhfmCapability && hasMap && hasLogs && hasCorrection
        2 -> hasMlhfmCapability
        else -> true
    }
}

/**
 * Pure domain-to-UI mapper for Closed Loop calibration state.
 */
object ClosedLoopUiMapper {

    fun mapDerivativePlot(
        logs: Map<Me7LogFileContract.Header, List<Double>>,
        mlhfm: Map3d?,
        maxDerivative: Double
    ): ClosedLoopDerivativePlot {
        if (logs.isEmpty() || mlhfm == null) return ClosedLoopDerivativePlot()
        val dtMap = Derivative.getMlfhm(logs, mlhfm)
        val excluded = mutableListOf<Pair<Double, Double>>()
        val included = mutableListOf<Pair<Double, Double>>()
        for (voltage in mlhfm.yAxis) {
            val values = dtMap[voltage] ?: continue
            for (value in values) {
                if (value > maxDerivative) excluded.add(voltage to value)
                else included.add(voltage to value)
            }
        }
        return ClosedLoopDerivativePlot(excludedPoints = excluded, includedPoints = included)
    }
}

/**
 * Presentation ViewModel for Closed-Loop MLHFM calibration, scoped to a single [CarSession].
 *
 * All async log loading and correction runs execute inside [CarSession.scope] and are
 * automatically cancelled when the car closes or switches — eliminating stale-emit races.
 */
class ClosedLoopViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val _uiState = MutableStateFlow(
        ClosedLoopUiState(
            hasMlhfmCapability = session.ecuModule.workflow.capabilities.hasMlhfmTable,
            filterSettings = session.settings.loadClosedLoopSettings()
        )
    )
    val uiState: StateFlow<ClosedLoopUiState> = _uiState.asStateFlow()

    private val filterTick = MutableStateFlow(0)
    private var correctionJob: Job? = null
    private var logLoadJob: Job? = null
    private var lastToolSignature: String? = null
    private val mafHousing = MlhfmHousing(session)

    init {
        applyObservedInputs(currentInputs())
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            combine(
                session.calibration.state,
                session.logs.closedLoopLogs,
                session.logs.closedLoopProgress,
                session.workspace.state,
                combine(
                    session.settings.profileVersion,
                    filterTick,
                    session.settings.hardware,
                    session.settings.mlhfmHousingByCurve,
                ) { _, _, _, _ -> }
            ) { cal, logs, progress, _, _ ->
                ObservedInputs(
                    binLoaded = cal.binLoaded,
                    binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                    activeRevisionLabel = resolveActiveRevisionLabel(),
                    nativeMlhfm = session.calibration.findMap(CalibrationMapSlot.MLHFM),
                    logs = logs,
                    progress = progress,
                    filterSettings = session.settings.loadClosedLoopSettings()
                )
            }.collect { inputs ->
                applyObservedInputs(inputs)
            }
        }
    }

    private fun resolveActiveRevisionLabel(): String =
        session.workspace.state.value.openDraft?.number?.let(::revLabel)
            ?: session.workspace.openBinRevision()?.let(::revLabel)
            ?: "BIN"

    private fun currentInputs(): ObservedInputs {
        val cal = session.calibration.state.value
        return ObservedInputs(
            binLoaded = cal.binLoaded,
            binFileName = if (cal.binLoaded) cal.binFile?.name else null,
            activeRevisionLabel = resolveActiveRevisionLabel(),
            nativeMlhfm = session.calibration.findMap(CalibrationMapSlot.MLHFM),
            logs = session.logs.closedLoopLogs.value,
            progress = session.logs.closedLoopProgress.value,
            filterSettings = session.settings.loadClosedLoopSettings()
        )
    }

    private data class ObservedInputs(
        val binLoaded: Boolean,
        val binFileName: String?,
        val activeRevisionLabel: String,
        val nativeMlhfm: Pair<TableDefinition, Map3d>?,
        val logs: Map<Me7LogFileContract.Header, List<Double>>,
        val progress: LogLoadProgress?,
        val filterSettings: ClosedLoopFilterSettings
    )

    private fun applyObservedInputs(inputs: ObservedInputs) {
        val hasCapability = session.ecuModule.workflow.capabilities.hasMlhfmTable
        val curveResult = runCatching {
            inputs.nativeMlhfm?.let { it.first to MlhfmCurve.toColumn(it.second) }
        }
        val mlhfmPair = curveResult.getOrNull().takeIf { hasCapability }
        val mapError = curveResult.exceptionOrNull()?.message
        _uiState.value.let { mafHousing.noteReadBack(it.mlhfmPair, it.offeredMlhfm, it.housing, mlhfmPair) }
        val prev = _uiState.value
        val housing = mafHousing.state(mlhfmPair)
        val starting = mafHousing.starting(mlhfmPair, housing, inputs.filterSettings.mlofsKgH)
        val shouldRecompute = prev.mlhfmPair != mlhfmPair ||
            prev.startingMlhfm != starting ||
            prev.logs !== inputs.logs ||
            prev.filterSettings != inputs.filterSettings ||
            (mlhfmPair != null && inputs.logs.isNotEmpty() && prev.correction == null && correctionJob?.isActive != true)

        val derivativePlot = if (shouldRecompute || prev.derivativePlot.includedPoints.isEmpty() && inputs.logs.isNotEmpty()) {
            ClosedLoopUiMapper.mapDerivativePlot(
                logs = inputs.logs,
                mlhfm = mlhfmPair?.second,
                maxDerivative = inputs.filterSettings.maxDerivative
            )
        } else {
            prev.derivativePlot
        }

        val isPostWriteBinReread = mlhfmPair != null &&
            prev.mlhfmPair?.first == mlhfmPair.first &&
            prev.logs === inputs.logs &&
            inputs.logs.isNotEmpty() &&
            prev.filterSettings == inputs.filterSettings &&
            prev.startingMlhfm == starting &&
            prev.correction != null

        _uiState.update { state ->
            state.copy(
                hasMlhfmCapability = hasCapability,
                binLoaded = inputs.binLoaded,
                binFileName = inputs.binFileName,
                activeRevisionLabel = inputs.activeRevisionLabel,
                mlhfmPair = mlhfmPair,
                mapError = mapError,
                logs = inputs.logs,
                loadProgress = inputs.progress,
                filterSettings = inputs.filterSettings,
                derivativePlot = derivativePlot,
                correction = if (shouldRecompute && !isPostWriteBinReread) null else state.correction,
                editedMlhfm = if (shouldRecompute && !isPostWriteBinReread) null else state.editedMlhfm,
                housing = housing,
                startingMlhfm = starting
            )
        }

        if (shouldRecompute) {
            // Trims correct the curve for the housing on the car.
            recomputeCorrection(mlhfmPair?.let { it.first to (starting ?: it.second) }, inputs.logs, inputs.filterSettings)
        }
    }

    private fun recomputeCorrection(
        pair: Pair<TableDefinition, Map3d>?,
        logsSnapshot: Map<Me7LogFileContract.Header, List<Double>>,
        settings: ClosedLoopFilterSettings
    ) {
        correctionJob?.cancel()
        if (pair == null || logsSnapshot.isEmpty()) {
            _uiState.update { it.copy(correction = null, editedMlhfm = null) }
            return
        }
        correctionJob = viewModelScope.launch(session.dispatchers.default) {
            val manager = ClosedLoopFuelingCorrectionManager(
                settings.minThrottleAngle,
                settings.minRpm,
                settings.maxDerivative,
                mlofsKgH = settings.mlofsKgH,
                useRobustEstimator = settings.useRobustEstimator
            )
            manager.correct(logsSnapshot, pair.second)
            ensureActive()
            val computed = manager.closedLoopMlhfmCorrection
            _uiState.update { it.copy(correction = computed, editedMlhfm = null, fitError = null) }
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

    /**
     * Synchronize the open car's revision logs with this ViewModel. Cancels any superseded
     * in-flight log parse before starting the new one.
     */
    fun onToolLogsChanged(signature: String, files: List<File>, label: String, hasLogs: Boolean) {
        val state = _uiState.value
        val key = "$signature|${state.hasMap}|${state.hasMlhfmCapability}"
        if (key == lastToolSignature) return
        lastToolSignature = key

        logLoadJob?.cancel()
        if (!state.hasMlhfmCapability || !hasLogs || !state.hasMap) {
            _uiState.update { it.copy(logProblem = null, skippedNote = null, selectedTab = 0) }
            session.logs.clearClosedLoopLogs()
            return
        }

        _uiState.update { it.copy(logProblem = null, skippedNote = null) }
        logLoadJob = viewModelScope.launch {
            try {
                when (val outcome = session.logs.loadClosedLoopFiles(files, label)) {
                    is ClosedLoopLogOutcome.Loaded -> {
                        _uiState.update { it.copy(logProblem = null, skippedNote = outcome.skippedNote) }
                    }
                    is ClosedLoopLogOutcome.Empty -> {
                        _uiState.update { it.copy(logProblem = outcome.reason, selectedTab = 0) }
                    }
                }
            } catch (_: CancellationException) {
                // Superseded by newer revision or car close — ignore cleanly.
            }
        }
    }

    fun updateFilterSettings(settings: ClosedLoopFilterSettings) {
        session.settings.saveClosedLoopSettings(settings)
        filterTick.update { it + 1 }
    }

    fun updatePolynomialDegreeText(text: String) {
        _uiState.update { it.copy(polynomialDegreeText = text, fitError = null) }
    }

    fun stepPolynomialDegree(delta: Int) {
        _uiState.update { state ->
            val current = state.polynomialDegreeText.toIntOrNull() ?: 6
            val next = (current + delta).coerceIn(1, CurveFitter.MAX_POLYNOMIAL_DEGREE)
            state.copy(polynomialDegreeText = next.toString(), fitError = null)
        }
    }

    fun setEnforceMonotone(enabled: Boolean) {
        _uiState.update { it.copy(enforceMonotone = enabled) }
    }

    fun editMlhfm(updated: Map3d) {
        val base = _uiState.value.effectiveMlhfm ?: return
        if (updated.zAxis.size != base.zAxis.size ||
            (updated.zAxis.firstOrNull()?.size ?: 0) != (base.zAxis.firstOrNull()?.size ?: 0)
        ) return
        _uiState.update { it.copy(editedMlhfm = updated) }
    }

    fun pasteMlhfm(pasted: Map3d): String? {
        val base = _uiState.value.let { it.correction?.inputMlhfm ?: it.startingMlhfm } ?: return "No MLHFM loaded."
        val expectedRows = base.zAxis.size
        val expectedCols = base.zAxis.firstOrNull()?.size ?: 0
        val actualRows = pasted.zAxis.size
        val actualCols = pasted.zAxis.firstOrNull()?.size ?: 0
        if (actualRows != expectedRows || actualCols != expectedCols) {
            return "Pasted table size ($actualRows×$actualCols) does not match MLHFM ($expectedRows×$expectedCols)."
        }
        val nextZ = Array(expectedRows) { r -> Array(expectedCols) { c -> pasted.zAxis[r][c] } }
        _uiState.update { it.copy(editedMlhfm = Map3d(base.xAxis.copyOf(), base.yAxis.copyOf(), nextZ)) }
        return null
    }

    fun setHousingInFile(mm: Double) {
        mafHousing.setInFile(_uiState.value.mlhfmPair, mm)
        _uiState.update { it.copy(housing = mafHousing.state(it.mlhfmPair)) }
    }

    fun setHousingOnCar(mm: Double?) {
        mafHousing.setOnCar(mm)
        _uiState.update { it.copy(housing = mafHousing.state(it.mlhfmPair)) }
    }

    fun resetEditedMlhfm() {
        _uiState.update { it.copy(editedMlhfm = null) }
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
            val mlofs = session.settings.loadClosedLoopSettings().mlofsKgH
            val fitMlhfm = MlhfmFitter.fitMlhfm(
                current.correctedMlhfm,
                parsedDegree,
                enforceMonotone = enforceMonotone,
                mlofsKgH = mlofs
            )
            _uiState.update {
                it.copy(
                    correction = current.copy(fitMlhfm = fitMlhfm),
                    editedMlhfm = null,
                    polynomialDegreeText = parsedDegree.toString(),
                    enforceMonotone = enforceMonotone,
                    fitError = null
                )
            }
        } catch (e: IllegalArgumentException) {
            _uiState.update { it.copy(fitError = e.message ?: "Invalid polynomial degree.") }
        }
    }

    fun applyAutoFit(degree: Int) {
        val current = _uiState.value.correction ?: return
        if (current.correctedMlhfm.yAxis.isEmpty()) return
        val fitMlhfm = MlhfmFitter.fitMlhfm(current.correctedMlhfm, degree)
        _uiState.update {
            it.copy(
                correction = current.copy(fitMlhfm = fitMlhfm),
                editedMlhfm = null,
                polynomialDegreeText = degree.toString(),
                fitError = null
            )
        }
    }

    fun clearFitError() {
        _uiState.update { it.copy(fitError = null) }
    }

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun writeMlhfmToDraft(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome? {
        val mlhfmToWrite = _uiState.value.effectiveMlhfm ?: return null
        val nativePair = session.calibration.findMap(CalibrationMapSlot.MLHFM) ?: return null
        val outcome = session.binWriter.writeToDraft(
            nativePair.first,
            MlhfmCurve.forWrite(mlhfmToWrite, nativePair.second),
            asked = asked,
        )
        _uiState.update { it.copy(writeOutcome = outcome) }
        return outcome
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
