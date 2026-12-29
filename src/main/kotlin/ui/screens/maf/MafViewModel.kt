package ui.screens.maf

import data.contract.Me7LogFileContract
import data.logs.StoredLog
import data.parser.me7log.LogLoadProgress
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import data.project.revLabel
import domain.math.CellEdits
import domain.math.CurveFitter
import domain.math.map.Map3d
import domain.math.with
import domain.model.airflow.AirflowEstimationManager
import domain.model.maf.MafCorrection
import domain.model.mlhfm.HousingScaling
import domain.model.mlhfm.MlhfmCurve
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopLogMatcher
import domain.model.openloopfueling.align.OpenLoopLogMatches
import domain.model.openloopfueling.align.OpenLoopMe7Log
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
import domain.port.OpenLoopFilterSettings
import domain.session.CarSession
import domain.session.FlowTable
import domain.session.MafFit
import domain.session.MafMapProposal
import domain.session.MafProposalSource
import domain.session.MafTables
import domain.session.MafTypedCell
import domain.session.MafTypedCells
import domain.session.calculateMaf
import domain.session.mafPullFilter
import domain.session.mafTables
import domain.session.mafWrites
import domain.session.proposeMafMaps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.screens.fueling.BIN_BEING_READ
import ui.screens.fueling.FILE_HOUSING_UNKNOWN
import ui.screens.fueling.LOGS_BEING_READ
import ui.screens.fueling.MafHousingUiState
import ui.screens.fueling.MlhfmHousing
import ui.screens.fueling.MlhfmWrites
import java.io.Closeable
import java.io.File

/** What a calculation was made from. The same inputs give the same result, so it is not worked out again. */
data class MafInputs(
    /** MLHFM, as a column, and KFKHFM of the revision the proposal starts from. */
    val baseCurve: Map3d?,
    val baseKfkhfm: Map3d?,
    val closedData: Map<Me7LogFileContract.Header, List<Double>>,
    val me7Logs: List<OpenLoopMe7Log>,
    val widebandLogs: List<OpenLoopWidebandLog>,
    val manualOffsets: Map<LogPairKey, Double>,
    val closedSettings: ClosedLoopFilterSettings,
    val openSettings: OpenLoopFilterSettings,
)

/**
 * [fit] is the one [correction] has its curve from; null while that is the logs' own. Once [fitWritten], it holds only
 * for what it was written from.
 */
data class MafCalculation(
    val inputs: MafInputs,
    val correction: MafCorrection?,
    val fit: MafFit? = null,
    val fitWritten: Boolean = false,
) {
    fun withoutFit() =
        copy(correction = correction?.let { it.copy(fitMlhfm = it.correctedMlhfm) }, fit = null, fitWritten = false)
}

/** Immutable state of the MAF page. */
data class MafUiState(
    val hasMlhfmCapability: Boolean = true,
    val binLoaded: Boolean = false,
    /** MLHFM of the open file, as a column. */
    val mlhfmPair: FlowTable? = null,
    val mapError: String? = null,
    val tables: MafTables = MafTables(),
    /** The maps the definition lacks, and why where it says; null when it holds them all. */
    val missingMaps: String? = null,
    val activeRevisionLabel: String = "BIN",
    val housing: MafHousingUiState = MafHousingUiState(),
    /** The file's curve moved to the car's MAF housing; null when there is nothing to move. */
    val startingMlhfm: Map3d? = null,
    /** A write is not read back yet. */
    val rereadPending: Boolean = false,
    val closedSettings: ClosedLoopFilterSettings = ClosedLoopFilterSettings(),
    val openSettings: OpenLoopFilterSettings = OpenLoopFilterSettings(),
    val closedData: Map<Me7LogFileContract.Header, List<Double>> = emptyMap(),
    val me7Logs: List<OpenLoopMe7Log> = emptyList(),
    val widebandLogs: List<OpenLoopWidebandLog> = emptyList(),
    val manualOffsets: Map<LogPairKey, Double> = emptyMap(),
    val loadProgress: LogLoadProgress? = null,
    val logProblem: String? = null,
    /** What open loop could not read; it matters only with a wideband log to measure against. */
    val openLoopProblem: String? = null,
    /** Logs left out of a load that did give a result (#307). */
    val skippedNote: String? = null,
    val afrProblem: String? = null,
    /** Picked logs are still being read. */
    val readingLogs: Boolean = false,
    /** Picked logs recorded with another MAF housing than the car's, which drive nothing. */
    val logsOfAnotherHousing: Int = 0,
    val matches: OpenLoopLogMatches = OpenLoopLogMatches.NONE,
    val calculating: Boolean = false,
    val calculation: MafCalculation? = null,
    /** KFKHFM, KFMLDMX and MLMAX for the curve shown, before anything typed. */
    val proposal: MafMapProposal = MafMapProposal(),
    /** The logs' curve, with the points typed and written before left as the draft has them. */
    val correctedMlhfm: Map3d? = null,
    val editedMlhfm: Map3d? = null,
    val kfkhfmEdits: CellEdits? = null,
    /** The picked ME7 and wideband logs, as [MafProposalSource] names them. */
    internal val logFiles: Set<List<Any>> = emptySet(),
    internal val widebandFiles: Set<List<Any>> = emptySet(),
    val polynomialDegreeText: String = "6",
    val enforceMonotone: Boolean = false,
    val fitError: String? = null,
    val fuelingPlot: MafFuelingPlot = MafFuelingPlot(),
    val airflowPlot: MafAirflowPlot = MafAirflowPlot(),
    val derivativePlot: MafDerivativePlot = MafDerivativePlot(),
    val selectedTab: Int = 0,
    val writeOutcome: BinWriteOutcome? = null,
    internal val calibration: CalibrationState = CalibrationState(),
    internal val nativeMlhfm: FlowTable? = null,
) {
    val hasMap: Boolean get() = mlhfmPair != null
    val correction: MafCorrection? get() = calculation?.correction
    val hasWideband: Boolean get() = widebandLogs.isNotEmpty() || me7Logs.any { it.hasOwnWideband }
    val detectedMlofsKgH: Double get() = mlhfmPair?.second?.let { MlhfmCurve.detectMlofsKgH(it) } ?: 0.0

    /** The curve the logs or the new housing propose, with anything typed; null where there is neither. */
    val effectiveMlhfm: Map3d?
        get() = editedMlhfm ?: startingMlhfm ?: correctedMlhfm

    /** The curve proposed is a fit of the logs' own, written or not. */
    val isFitted: Boolean get() = correctedMlhfm != null && calculation?.fit != null

    /** The curve the page shows as the one to write. */
    val shownMlhfm: Map3d? get() = effectiveMlhfm ?: mlhfmPair?.second

    /** KFKHFM as it would be written: the proposal, or the file's, with anything typed. */
    val shownKfkhfm: Map3d? get() = tables.kfkhfm?.second?.let { (proposal.kfkhfm ?: it).with(kfkhfmEdits) }

    /** Why the housing or the read-back forbids a write now; null when it does not. */
    val writeRefusal: String?
        get() = when {
            rereadPending -> BIN_BEING_READ
            housing.fileUnknown -> FILE_HOUSING_UNKNOWN
            startingMlhfm == null && (readingLogs || calculating) -> LOGS_BEING_READ
            else -> null
        }
}

/**
 * The MAF page of a car: one MLHFM from the closed- and open-loop logs together, with KFKHFM, KFMLDMX and MLMAX, in
 * one write. A proposal starts from the maps of the draft's parent, so writing it a second time changes nothing.
 */
class MafViewModel(
    private val session: CarSession,
    writes: MlhfmWrites = MlhfmWrites(),
    private val typed: MafTypedCells = MafTypedCells(),
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val _uiState = MutableStateFlow(
        MafUiState(
            hasMlhfmCapability = session.ecuModule.workflow.capabilities.hasMlhfmTable,
            closedSettings = session.settings.loadClosedLoopSettings(),
            openSettings = session.settings.loadOpenLoopSettings(),
        )
    )
    val uiState: StateFlow<MafUiState> = _uiState.asStateFlow()

    /** A click and a reread of the BIN both rebuild the page; each takes the state and publishes under this. */
    private val lock = Any()
    private val filterTick = MutableStateFlow(0)
    private val matcher = OpenLoopLogMatcher()
    private val mafHousing = MlhfmHousing(session, writes)
    private var calculationJob: Job? = null
    private var logLoadJob: Job? = null
    private var afrLoadJob: Job? = null
    private var lastLogSignature: String? = null
    private var lastAfrSignature: String? = null
    private var submitted: SubmittedEdits? = null

    /** The hand edits a write took into the draft; they are no longer pending once it is read back. */
    private class SubmittedEdits(val commit: Long, val mlhfm: Map3d?, val kfkhfm: CellEdits?)

    init {
        applyInputs()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            combine(
                session.calibration.state,
                session.workspace.state,
                session.logs.closedLoopProgress,
                combine(
                    session.logs.closedLoopLogs,
                    session.logs.openLoopLogs,
                    session.logs.widebandLogs,
                    session.logs.manualOffsets,
                ) { _, _, _, _ -> },
                combine(
                    session.settings.profileVersion,
                    filterTick,
                    session.settings.hardware,
                    session.settings.mlhfmHousingByCurve,
                ) { _, _, _, _ -> },
            ) { _, _, _, _, _ -> }.collect { applyInputs() }
        }
    }

    /** Takes what the ports hold now, and calculates again where that changed what a calculation is made from. */
    private fun applyInputs() = synchronized(lock) {
        val calibration = session.calibration.state.value
        val hasCapability = session.ecuModule.workflow.capabilities.hasMlhfmTable
        val native = session.calibration.findMapByStorageKey(CalibrationMapSlot.MLHFM.storageKey, calibration.tables)
        val curve = runCatching { native?.let { it.first to MlhfmCurve.toColumn(it.second) } }
        val mlhfm = curve.getOrNull().takeIf { hasCapability }
        val tables = mafTables(calibration.tables)
        mafHousing.noteReadBack(calibration, mlhfm)
        val housing = mafHousing.state(mlhfm)
        val closedSettings = session.settings.loadClosedLoopSettings()
        val offset = mafHousing.offset(mlhfm, housing, closedSettings.mlofsKgH)
        val starting = mafHousing.starting(mlhfm, housing, offset)
        val readBack = submitted?.takeIf {
            !calibration.isRereadPending && !calibration.isReading && calibration.readCommit >= it.commit
        }
        if (readBack != null) submitted = null
        _uiState.update { state ->
            state.copy(
                hasMlhfmCapability = hasCapability,
                binLoaded = calibration.binLoaded,
                mlhfmPair = mlhfm,
                nativeMlhfm = native,
                mapError = curve.exceptionOrNull()?.message,
                tables = tables,
                missingMaps = missingText(tables, calibration),
                activeRevisionLabel = session.workspace.state.value.openDraft?.number?.let(::revLabel)
                    ?: session.workspace.openBinRevision()?.let(::revLabel) ?: "BIN",
                housing = housing,
                startingMlhfm = starting,
                // What was typed over a starting curve belongs to the housings it was made for.
                editedMlhfm = state.editedMlhfm.takeIf { state.startingMlhfm == starting && it !== readBack?.mlhfm },
                kfkhfmEdits = state.kfkhfmEdits.takeIf { it !== readBack?.kfkhfm },
                rereadPending = mafHousing.rereadPending(calibration, housing),
                closedSettings = closedSettings,
                openSettings = session.settings.loadOpenLoopSettings(),
                closedData = session.logs.closedLoopLogs.value,
                me7Logs = session.logs.openLoopLogs.value,
                widebandLogs = session.logs.widebandLogs.value,
                manualOffsets = session.logs.manualOffsets.value,
                loadProgress = session.logs.closedLoopProgress.value,
                calibration = calibration,
            )
        }
        calculate()
    }

    private fun missingText(tables: MafTables, calibration: CalibrationState): String? {
        if (calibration.tables.isEmpty()) return null
        val missing = tables.missing
        if (missing.isEmpty()) return null
        val withheld = missing.mapNotNull { name ->
            calibration.withheldDefinitions.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?.let { "$name: ${it.reason}" }
        }
        val plain = missing.filterNot { name -> withheld.any { it.startsWith("$name: ") } }
        return (withheld + listOfNotNull(plain.takeIf { it.isNotEmpty() }?.let { "${it.joinToString()} not in this definition" }))
            .joinToString(" · ")
    }

    /** The revision the open draft was made from; null without a draft, where the open file is that revision. */
    private fun parentBin(): Pair<Boolean, File?> {
        val target = session.binWriter.resolveWriteTarget() as? WriteTarget.ToDraft ?: return false to null
        val carId = session.context.carId ?: return false to null
        return true to session.calibration.findRevisionBin(carId, target.draft.parent)
    }

    private suspend fun readBase(state: MafUiState): Pair<Map3d, Map3d?>? {
        val definition = state.mlhfmPair?.first ?: return null
        val kfkhfm = state.tables.kfkhfm
        val (drafted, parent) = parentBin()
        if (!drafted) return state.mlhfmPair.second to kfkhfm?.second
        // A draft whose parent cannot be read has nothing safe to start from.
        val bin = parent ?: return null
        val read = withContext(session.dispatchers.io) {
            session.calibration.readTablesFromBin(bin, listOfNotNull(definition, kfkhfm?.first)).getOrNull()
        }?.filter { it.second.zAxis.isNotEmpty() }?.toMap() ?: return null
        val curve = read[definition]?.let(MlhfmCurve::toColumn) ?: return null
        return curve to kfkhfm?.let { read[it.first] }
    }

    /**
     * Whether [base] is not known to be made for another MAF housing than the car's. A draft that already holds the
     * curve for a new housing still has a parent made for the old one, which no log may correct.
     */
    private fun madeForCar(state: MafUiState, base: Map3d): Boolean {
        val onCar = state.housing.onCarMm ?: return true
        val definition = state.mlhfmPair?.first ?: return true
        val made = session.settings.mlhfmHousingByCurve.value[HousingScaling.curveKey(definition, base)]
        return made == null || made == onCar
    }

    private fun calculate() {
        calculationJob?.cancel()
        val state = _uiState.value
        val hasLogs = state.closedData[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]?.isNotEmpty() == true ||
            state.me7Logs.isNotEmpty() || state.widebandLogs.isNotEmpty()
        if (state.mlhfmPair == null || !hasLogs || state.startingMlhfm != null) {
            _uiState.update {
                it.copy(
                    calculation = null, calculating = false, matches = OpenLoopLogMatches.NONE,
                    fuelingPlot = MafFuelingPlot(), airflowPlot = MafAirflowPlot(), derivativePlot = MafDerivativePlot(),
                ).withProposal()
            }
            return
        }
        _uiState.update { it.copy(calculating = true).withProposal() }
        calculationJob = viewModelScope.launch(session.dispatchers.default) {
            val base = readBase(state)?.takeIf { madeForCar(state, it.first) }
            val inputs = MafInputs(
                base?.first, base?.second, state.closedData, state.me7Logs, state.widebandLogs, state.manualOffsets,
                state.closedSettings, state.openSettings,
            )
            if (state.calculation?.inputs == inputs) {
                publish { it.copy(calculating = false).withProposal() }
                return@launch
            }
            val matches = matcher.match(
                state.me7Logs, state.widebandLogs, state.openSettings.mafPullFilter(), state.openSettings.stoichAfr,
                session.logs::extractEmbeddedAfr, state.manualOffsets, beforeEach = { ensureActive() },
            )
            val fueling = MafPlots.fueling(state.me7Logs, state.widebandLogs, matches, state.openSettings)
            val correction = base?.let {
                calculateMaf(it.first, state.closedData, matches.aligned, state.closedSettings, state.openSettings)
            }
            val airflow = if (matches.aligned.isEmpty()) MafAirflowPlot() else {
                val settings = state.openSettings
                val manager = AirflowEstimationManager(
                    settings.minThrottleAngle, settings.minRpm, settings.minMe7Points, settings.minAfrPoints,
                    settings.maxAfr, settings.fuelInjectorSize, settings.numFuelInjectors,
                    settings.gasolineGramsPerCubicCentimeter, tvubDeadTimeMs = settings.tvubDeadTimeMs,
                    widebandMe75Mode = settings.widebandMe75Mode, transportLagMs = settings.transportLagMs,
                )
                manager.estimate(matches.aligned)
                MafPlots.airflow(manager.airflowEstimation)
            }
            val derivative = MafPlots.derivative(state.closedData, base?.first, state.closedSettings.maxDerivative)
            ensureActive()
            publish {
                it.copy(
                    calculation = MafCalculation(inputs, correction),
                    calculating = false,
                    matches = matches,
                    fuelingPlot = fueling,
                    airflowPlot = airflow,
                    derivativePlot = derivative,
                    editedMlhfm = null,
                    kfkhfmEdits = null,
                    fitError = null,
                ).withProposal()
            }
        }
    }

    /** A calculation that was cancelled since publishes nothing. */
    private fun CoroutineScope.publish(change: (MafUiState) -> MafUiState) = synchronized(lock) {
        ensureActive()
        _uiState.update(change)
    }

    private fun MafUiState.withProposal(): MafUiState = withWrittenFit().proposed()

    /**
     * The logs' own curve gives way to the fit that was written from the same draft, logs and filters, and comes back
     * once one of them is another. A fit only asked for stays until it is written.
     */
    private fun MafUiState.withWrittenFit(): MafUiState {
        val shown = calculation ?: return this
        val fit = typed.fit(source())
        val made = if (shown.fitWritten && shown.fit != fit) shown.withoutFit() else shown
        val plain = copy(calculation = made.copy(fitWritten = made.fit != null && made.fit == fit))
        if (fit == null || made.fit != null) return plain
        val correction = made.correction ?: return plain
        val fitted = try { fit.of(correction) } catch (_: IllegalArgumentException) { return plain }
        return copy(
            calculation = made.copy(correction = fitted, fit = fit, fitWritten = true),
            polynomialDegreeText = fit.degree.toString(),
            enforceMonotone = fit.monotone,
        )
    }

    private fun MafUiState.proposed(): MafUiState {
        val made = calculation
        val definition = mlhfmPair?.first
        val base = made?.inputs?.baseCurve
        val correction = made?.correction
        if (definition == null || base == null || correction == null || startingMlhfm != null) {
            return copy(correctedMlhfm = null, proposal = MafMapProposal())
        }
        val source = source()
        val fit = correction.fitMlhfm.takeIf { it.yAxis.isNotEmpty() } ?: correction.correctedMlhfm
        val corrected = typed.keep(source, definition, mlhfmPair.second, fit)
        val curve = editedMlhfm ?: corrected
        return copy(
            correctedMlhfm = corrected,
            proposal = proposeMafMaps(
                session.binWriter, tables, definition, base, made.inputs.baseKfkhfm, curve, correction.closed,
                listOf(closedData) + me7Logs.map { it.data }, correction.mlofsKgH, typed, source,
            ),
        )
    }

    /** What the proposal shown is worked out from; null without a draft, which holds nothing written yet. */
    private fun MafUiState.source(): MafProposalSource? {
        val draft = (session.binWriter.resolveWriteTarget() as? WriteTarget.ToDraft)?.draft ?: return null
        return MafProposalSource(
            draft, logFiles, widebandFiles, closedSettings, openSettings, manualOffsets, housing.onCarMm,
        )
    }

    private fun change(transform: (MafUiState) -> MafUiState) = synchronized(lock) { _uiState.update(transform) }

    fun selectTab(index: Int) = change { it.copy(selectedTab = index) }

    /**
     * The car's ME7 logs that are picked. While a car's MAF housing is said, only logs of revisions whose MLHFM was
     * made for that housing count.
     */
    fun onLogsChanged(signature: String, logs: List<StoredLog>, label: String) {
        val state = _uiState.value
        val onCar = state.housing.onCarMm
        val key = "$signature|${state.hasMap}|$onCar|${state.housing.fileUnknown}|${state.startingMlhfm != null}|" +
            session.settings.mlhfmHousingByCurve.value.hashCode()
        if (key == lastLogSignature) return
        lastLogSignature = key
        change { it.copy(logFiles = logs.mapTo(HashSet()) { log -> MafProposalSource.file(log.file) }) }

        logLoadJob?.cancel()
        val definition = state.mlhfmPair?.first
        if (definition == null || logs.isEmpty() || state.startingMlhfm != null) {
            change {
                it.copy(logProblem = null, openLoopProblem = null, skippedNote = null, readingLogs = false, logsOfAnotherHousing = 0)
            }
            session.logs.clearClosedLoopLogs()
            session.logs.clearOpenLoopLogs()
            return
        }
        change { it.copy(logProblem = null, openLoopProblem = null, skippedNote = null, readingLogs = true) }
        logLoadJob = viewModelScope.launch {
            try {
                // Until the file's housing is said, nothing tells the logs apart, and nothing can be written either.
                val counted = if (onCar == null || state.housing.fileUnknown) logs else logsOfHousing(logs, definition, onCar)
                ensureActive()
                change { it.copy(logsOfAnotherHousing = logs.size - counted.size) }
                if (counted.isEmpty()) {
                    session.logs.clearClosedLoopLogs()
                    session.logs.clearOpenLoopLogs()
                } else {
                    load(counted.map { it.file }, label)
                }
                ensureActive()
                change { it.copy(readingLogs = false) }
                applyInputs()
            } catch (_: CancellationException) {
                // Superseded by another selection or the car closing.
            }
        }
    }

    private suspend fun load(files: List<File>, label: String) {
        val closed = session.logs.loadClosedLoopFiles(files, label)
        // A log that lacks what open loop needs still serves closed loop, so its complaint counts only with a wideband.
        val open = problemOf { session.logs.loadOpenLoopFiles(files).problems }
        change { state ->
            state.copy(
                logProblem = (closed as? ClosedLoopLogOutcome.Empty)?.reason,
                openLoopProblem = open,
                skippedNote = (closed as? ClosedLoopLogOutcome.Loaded)?.skippedNote,
            )
        }
    }

    private suspend fun logsOfHousing(logs: List<StoredLog>, definition: TableDefinition, onCar: Double): List<StoredLog> {
        val carId = session.context.carId ?: return emptyList()
        val recorded = session.settings.mlhfmHousingByCurve.value
        val counted = withContext(session.dispatchers.io) {
            logs.map { it.revision }.distinct().filter { revision ->
                val bin = session.calibration.findRevisionBin(carId, revision) ?: return@filter false
                val curve = session.calibration.readTablesFromBin(bin, listOf(definition)).getOrNull()
                    ?.firstOrNull()?.second?.takeIf { it.zAxis.isNotEmpty() } ?: return@filter false
                recorded[HousingScaling.curveKey(definition, MlhfmCurve.toColumn(curve))] == onCar
            }.toSet()
        }
        return logs.filter { it.revision in counted }
    }

    /** The car's external wideband (Zeitronix) logs that are picked. */
    fun onAfrLogsChanged(signature: String, files: List<File>) {
        if (signature == lastAfrSignature) return
        lastAfrSignature = signature
        afrLoadJob?.cancel()
        change { it.copy(afrProblem = null, widebandFiles = files.mapTo(HashSet(), MafProposalSource::file)).withProposal() }
        if (files.isEmpty()) {
            session.logs.clearWidebandLogs()
            return
        }
        afrLoadJob = viewModelScope.launch {
            val problem = problemOf { session.logs.loadWidebandFiles(files).problems }
            ensureActive()
            change { it.copy(afrProblem = problem) }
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

    fun saveClosedLoopSettings(settings: ClosedLoopFilterSettings) {
        session.settings.saveClosedLoopSettings(settings)
        filterTick.update { it + 1 }
    }

    /**
     * Saves the open-loop filter and, where its injector size changed, the car's size in one save. Returns why nothing
     * was saved, or null.
     */
    fun saveOpenLoopSettings(settings: OpenLoopFilterSettings): String? {
        // A MED17 car's injectors are its port and direct ones; this size is only the filter's there.
        val sizeSaid = !session.ecuModule.workflow.capabilities.hasDualInjection &&
            settings.fuelInjectorSize != session.settings.loadOpenLoopSettings().fuelInjectorSize
        val failure = runCatching {
            session.settings.saveOpenLoopSettings(settings) { hardware ->
                if (!sizeSaid) hardware
                else hardware.copy(injectorCcMin = settings.fuelInjectorSize, legacyInjectorConflict = null)
            }
        }.exceptionOrNull()
        if (failure != null) return "Could not save: ${failure.message}"
        filterTick.update { it + 1 }
        return null
    }

    fun updatePolynomialDegreeText(text: String) = change { it.copy(polynomialDegreeText = text, fitError = null) }

    fun stepPolynomialDegree(delta: Int) = change { state ->
        val current = state.polynomialDegreeText.toIntOrNull() ?: 6
        val next = (current + delta).coerceIn(1, CurveFitter.MAX_POLYNOMIAL_DEGREE)
        state.copy(polynomialDegreeText = next.toString(), fitError = null)
    }

    fun setEnforceMonotone(enabled: Boolean) = change { it.copy(enforceMonotone = enabled) }

    fun fitPolynomial() = change { state ->
        val degree = state.polynomialDegreeText.toIntOrNull() ?: return@change state.copy(
            fitError = "Polynomial degree must be an integer between 1 and ${CurveFitter.MAX_POLYNOMIAL_DEGREE}."
        )
        fitted(state, degree, state.enforceMonotone, state.correction?.mlofsKgH ?: 0.0)
    }

    fun applyAutoFit(degree: Int) = change { state -> fitted(state, degree, false, 0.0) }

    private fun fitted(state: MafUiState, degree: Int, monotone: Boolean, mlofsKgH: Double): MafUiState {
        val made = state.calculation ?: return state
        val correction = made.correction ?: return state
        return try {
            val fit = MafFit(degree, monotone, mlofsKgH)
            state.copy(
                calculation = made.copy(correction = fit.of(correction), fit = fit, fitWritten = false),
                editedMlhfm = null,
                polynomialDegreeText = degree.toString(),
                fitError = null,
            ).withProposal()
        } catch (e: IllegalArgumentException) {
            state.copy(fitError = e.message ?: "Invalid polynomial degree.")
        }
    }

    fun editMlhfm(updated: Map3d) = change { state ->
        val base = state.shownMlhfm
        if (base == null || !sameShape(base, updated)) state else state.copy(editedMlhfm = updated).withProposal()
    }

    fun pasteMlhfm(pasted: Map3d): String? {
        val base = _uiState.value.shownMlhfm ?: return "No MLHFM loaded."
        if (!sameShape(base, pasted)) {
            return "Pasted table size (${size(pasted)}) does not match MLHFM (${size(base)})."
        }
        val values = Array(pasted.zAxis.size) { r -> pasted.zAxis[r].copyOf() }
        editMlhfm(Map3d(base.xAxis.copyOf(), base.yAxis.copyOf(), values))
        return null
    }

    /** Back to the logs' own curve: what was typed over MLHFM and its fit are given up, a written fit too. */
    fun resetEditedMlhfm() = synchronized(lock) {
        val state = _uiState.value
        if (state.isFitted) state.mlhfmPair?.let { typed.forgetFit(state.source(), it.first) }
        change {
            it.copy(
                editedMlhfm = null,
                calculation = if (it.isFitted) it.calculation?.withoutFit() else it.calculation,
            ).withProposal()
        }
    }

    /** Cells typed over KFKHFM. An edit that reaches an axis is not one: the page writes values only. */
    fun editKfkhfm(updated: Map3d) = change { state ->
        val shown = state.shownKfkhfm ?: return@change state
        if (!sameShape(shown, updated) || !shown.xAxis.contentEquals(updated.xAxis) ||
            !shown.yAxis.contentEquals(updated.yAxis)
        ) return@change state
        val calculated = state.proposal.kfkhfm ?: state.tables.kfkhfm?.second ?: return@change state
        state.copy(kfkhfmEdits = CellEdits.between(calculated, updated))
    }

    fun resetKfkhfm() = change { it.copy(kfkhfmEdits = null) }

    private fun sameShape(a: Map3d, b: Map3d) = a.zAxis.size == b.zAxis.size &&
        a.zAxis.firstOrNull()?.size == b.zAxis.firstOrNull()?.size

    private fun size(map: Map3d) = "${map.zAxis.size}×${map.zAxis.firstOrNull()?.size ?: 0}"

    fun retryHousingSave() {
        mafHousing.retry()
        change { it.copy(housing = mafHousing.state(it.mlhfmPair)) }
    }

    fun setHousingInFile(mm: Double) {
        mafHousing.setInFile(_uiState.value.mlhfmPair, mm)
        applyInputs()
    }

    fun setHousingOnCar(mm: Double?) {
        mafHousing.setOnCar(mm)
        applyInputs()
    }

    fun clearSuccessWriteOutcome() =
        change { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }

    /** The maps whose stored cells a write would change, MLHFM first; what the band names. */
    fun changedMaps(state: MafUiState): List<Pair<TableDefinition, Map3d>> {
        val mlhfm = state.nativeMlhfm ?: return emptyList()
        val curve = state.shownMlhfm ?: return emptyList()
        val typedOrProposed = state.proposal.kfkhfm != null || state.kfkhfmEdits != null
        return mafWrites(
            session.binWriter, state.tables, mlhfm, curve,
            state.proposal.copy(kfkhfm = state.shownKfkhfm.takeIf { typedOrProposed }),
        )
    }

    /** MLHFM and the other maps that changed, in one write into the draft. */
    fun write(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome? {
        val state = _uiState.value
        val refusal = if (state.calibration != session.calibration.state.value) BIN_BEING_READ else state.writeRefusal
        if (refusal != null) return BinWriteOutcome.Error(refusal).also { out -> change { it.copy(writeOutcome = out) } }
        val batch = changedMaps(state)
        val mlhfm = state.nativeMlhfm ?: return null
        val curve = state.shownMlhfm ?: return null
        if (batch.isEmpty()) return null
        // Known before the write: the BIN can be read back while it is still running.
        synchronized(lock) {
            submitted = SubmittedEdits(session.binWriter.commitCount.value + 1, state.editedMlhfm, state.kfkhfmEdits)
        }
        val outcome = mafHousing.write(
            definition = mlhfm.first,
            curve = curve,
            housing = state.housing,
            correction = null,
            edit = null,
            succeeded = { it == BinWriteOutcome.Success },
        ) { session.binWriter.writeBatchToDraft(batch, asked = asked) }
        if (outcome == BinWriteOutcome.Success) remember(state) else synchronized(lock) { submitted = null }
        change {
            val landed = it.copy(writeOutcome = outcome, rereadPending = mafHousing.rereadPending(it.calibration, it.housing))
            // A proposal made from the reread before the typed cells were remembered is made again.
            if (outcome == BinWriteOutcome.Success) landed.withProposal() else landed
        }
        return outcome
    }

    /** Keeps the fit of the curve just written from [state], and what was typed into the maps by the value each cell took. */
    private fun remember(state: MafUiState) = synchronized(lock) {
        val source = state.source() ?: return@synchronized
        val cells = buildList {
            val curve = state.editedMlhfm
            val mlhfm = state.mlhfmPair
            val before = state.correctedMlhfm ?: state.startingMlhfm ?: mlhfm?.second
            if (curve != null && mlhfm != null && before != null) {
                val axis = mlhfm.first.zAxis
                curve.zAxis.indices.forEach { row ->
                    val stored = session.binWriter.storedValue(axis, curve.zAxis[row][0])
                    if (stored != session.binWriter.storedValue(axis, before.zAxis[row][0])) {
                        add(MafTypedCell(axis.address, row, 0, stored))
                    }
                }
            }
            val edits = state.kfkhfmEdits
            val shown = state.shownKfkhfm
            val axis = state.tables.kfkhfm?.first?.zAxis
            if (edits != null && shown != null && axis != null) {
                shown.zAxis.forEachIndexed { row, values ->
                    values.forEachIndexed { column, value ->
                        if (edits.isTyped(row, column)) {
                            add(MafTypedCell(axis.address, row, column, session.binWriter.storedValue(axis, value)))
                        }
                    }
                }
            }
        }
        typed.written(source, cells, state.calculation?.fit)
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
