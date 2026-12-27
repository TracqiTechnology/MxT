package ui.screens.ldrpid

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.BoostTracking
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.ldrpid.LdrpidCalculator
import domain.model.ldrpid.kfldimxAxisConflicts
import domain.model.ldrpid.scaledKfldimx
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.optimizer.PidGainOptimizer
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarSession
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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import ui.screens.signalchain.StepWrite
import ui.screens.signalchain.sharedAxisWarning
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal const val LDRPID_NOTHING_TO_WRITE =
    "no RPM row of these logs can be linearized. A row needs at least two measured duty cells, " +
        "with boost rising from each to the next."

internal const val LDRPID_NOTHING_ON_REQUEST =
    "no full-throttle row of these logs has a boost request to tune against."

internal const val LDRPID_NOTHING_STEADY =
    "fewer than 10 full-throttle rows of these logs are on their boost request."

/** The views of the Boost Control page, in the order of its pills. */
enum class BoostControlView(val label: String) {
    MEASURED("Measured"),
    KFLDRL("KFLDRL"),
    KFLDIMX("KFLDIMX"),
    TRACKING("Tracking"),
    PID_GAINS("PID gains")
}

/** The two maps the page's one write can take. */
enum class BoostMap { KFLDRL, KFLDIMX }

/** Prepared confirmation dialog payload for writing KFLDRL and KFLDIMX. */
sealed interface LdrpidPendingWrite {
    val target: WriteTarget
    val title: String
    val message: String

    data class Kfldrl(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val map: Map3d
    ) : LdrpidPendingWrite

    data class Kfldimx(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val axisWarnings: List<String>,
        /** KFLDIMX and, when the logs move its load axis, the other maps on that axis, resampled. */
        val plan: SharedAxisWritePlan
    ) : LdrpidPendingWrite

    /** What the page's one button writes: both maps, in one batch. A map the strategy keeps is left out. */
    data class Both(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val axisWarnings: List<String>,
        val kfldrl: Pair<TableDefinition, Map3d>?,
        val kfldimx: SharedAxisWritePlan?
    ) : LdrpidPendingWrite
}

/**
 * Immutable UI state rendered by [LdrpidScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches `BinParser`,
 * `BinWriter`, `BinFilePreferences`, `MapPreferenceManager`, `KfldrlPreferences`,
 * `KfldimxPreferences`, `Kfldrq0Preferences`, `Kfldrq1Preferences`, `Kfldrq2Preferences`,
 * `EcuPlatformPreference`, `EcuModules`, or `CurrentProject`.
 */
data class LdrpidUiState(
    val view: BoostControlView = BoostControlView.MEASURED,
    /** Boost is drawn in mbar absolute instead of psi over ambient. */
    val absoluteBoost: Boolean = false,
    val writeKfldrlTicked: Boolean = true,
    val writeKfldimxTicked: Boolean = true,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val kfldrlPair: Pair<TableDefinition, Map3d>? = null,
    val kfldimxPair: Pair<TableDefinition, Map3d>? = null,
    val kfldrq0Pair: Pair<TableDefinition, Map3d>? = null,
    val kfldrq1Pair: Pair<TableDefinition, Map3d>? = null,
    val kfldrq2Pair: Pair<TableDefinition, Map3d>? = null,
    val kfldimxConflicts: List<KfldimxAxisConflict> = emptyList(),
    val kfldimxAxisChoice: Int = 0,
    /** Another definition of KFLDIMX's load axis would read these logs differently (a 5120 car). */
    val logReadingFollowsAxis: Boolean = false,
    val writeBlockReason: String? = null,
    // Options
    val allowExpandKfldimxAxis: Boolean = false,
    val filterSpoolTransients: Boolean = false,
    val wastegateSpringPsiText: String = "",
    val invertThroughKfldrl: Boolean = false,
    val kfldimxFromSteadyDuty: Boolean = false,
    val correctAt20C: Boolean = true,
    /** The car's saved boost control choice: false is Bosch PID. */
    val feedForward: Boolean = false,
    /** KFLDIMX is the same at every rpm, the one shape Feed-forward applies to. */
    // Derived calculation outputs
    val proposal: BoostControlProposal.Proposal? = null,
    /** KFLDRL / KFLDIMX as the tuner typed over the proposal; null where it stands. */
    val editedKfldrl: Map3d? = null,
    val editedKfldimx: Map3d? = null,
    val tracking: List<BoostTracking.Row> = emptyList(),
    /** The rpm row whose boost curve Measured draws; null takes the row with the most data. */
    val chosenRpmRow: Int? = null,
    val logDiagnostics: List<LdrpidCalculator.LogDiagnosticRow> = emptyList(),
    val pidOptimization: PidGainOptimizer.PidOptimizationResult? = null,
    val setpointLine: String? = null,
    val consistencyWarning: String? = null,
    val logDirName: String = "No Directory Selected",
    val showProgress: Boolean = false,
    val progressValue: Int = 0,
    val progressMax: Int = 1,
    // Write & dialog state
    val writeKfldrlOutcome: BinWriteOutcome? = null,
    val writeKfldimxOutcome: BinWriteOutcome? = null,
    val writeOutcome: BinWriteOutcome? = null,
    val pendingWrite: LdrpidPendingWrite? = null
) {
    val nonLinearMap: Map3d? get() = proposal?.measured?.nonLinearOutput
    val linearMap: Map3d? get() = proposal?.measured?.linearOutput
    val kfldrlMap: Map3d? get() = editedKfldrl ?: proposal?.kfldrl
    val kfldimxMap: Map3d? get() = editedKfldimx ?: proposal?.kfldimx
    val kfldimxXAxis: Array<Array<Double>>? get() = kfldimxMap?.let { arrayOf(it.xAxis) }
    val nonLinearSampleCounts: Array<IntArray>? get() = proposal?.measured?.nonLinearSampleCounts
    val kfldrlSampleCounts: Array<IntArray>? get() = proposal?.kfldrlSampleCounts
    val kfldimxSampleCounts: Array<IntArray>? get() = proposal?.kfldimxSampleCounts
    val rowOutcomes: List<LdrpidCalculator.RowOutcome> get() = proposal?.measured?.rowOutcomes.orEmpty()
    val rowsWithoutTans: Int get() = proposal?.rowsWithoutTans ?: 0
    /** The shape of KFLDIMX says nothing about how the car runs, so every car with both maps has the choice. */
    val showsBoostStrategy: Boolean get() = kfldrlPair != null && kfldimxPair != null
    /** The maps are the linearization of the measured table, so what became of its rows is what the tuner sees. */
    val linearizes: Boolean
        get() = proposal?.strategy == BoostControlMode.BOSCH_LINEARIZED_PID &&
            !invertThroughKfldrl && !kfldimxFromSteadyDuty
    /** The chosen Feed-forward is refused whole, the logs need more than the duty KFLDRL can hold. */
    val feedForwardRefused: Boolean
        get() = proposal?.strategy == BoostControlMode.FEED_FORWARD_PRECONTROL && proposal.kfldrlRefused
    /** The inversion already starts from the steady duty, and a feed-forward tune keeps KFLDIMX. */
    val steadyDutyApplies: Boolean
        get() = !invertThroughKfldrl && proposal?.strategy != BoostControlMode.FEED_FORWARD_PRECONTROL
    /** There is something to write for [map]: the strategy proposes it or the tuner typed over it. */
    fun proposes(map: BoostMap): Boolean = proposal != null && when (map) {
        BoostMap.KFLDRL -> proposal.proposesKfldrl || editedKfldrl != null
        BoostMap.KFLDIMX -> proposal.proposesKfldimx || editedKfldimx != null
    }
    val writesKfldrl: Boolean get() = writeKfldrlTicked && proposes(BoostMap.KFLDRL)
    val writesKfldimx: Boolean get() = writeKfldimxTicked && proposes(BoostMap.KFLDIMX)
    /** With nothing to write the button still answers, with the reason. */
    val canWrite: Boolean
        get() = if (nothingToWrite) canWriteKfldrlBase && canWriteKfldimxBase
        else (writesKfldrl || writesKfldimx) &&
            (!writesKfldrl || canWriteKfldrlBase) && (!writesKfldimx || canWriteKfldimxBase)
    val rpmRow: Int?
        get() {
            val counts = nonLinearSampleCounts?.map { it.sum() } ?: return null
            if (counts.isEmpty()) return null
            chosenRpmRow?.takeIf { it in counts.indices }?.let { return it }
            val most = counts.indices.maxByOrNull { counts[it] } ?: 0
            return if (counts[most] > 0) most else counts.size / 2
        }
    val kfldrlConfigured: Boolean get() = kfldrlPair != null
    val kfldimxConfigured: Boolean get() = kfldimxPair != null
    val kfldimxChosen: KfldimxAxisConflict? get() = kfldimxConflicts.getOrNull(kfldimxAxisChoice - 1)
    val kfldimxScaled: Pair<TableDefinition, Map3d>? get() = kfldimxPair?.let { scaledKfldimx(it, kfldimxChosen) }
    val hasMeasuredCoverage: Boolean get() = nonLinearSampleCounts?.any { row -> row.any { it > 0 } } == true
    val kfldrlShapeMatches: Boolean
        get() = kfldrlPair?.let { (def, base) ->
            val candidate = kfldrlMap?.let {
                if (domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(base)) Map3d.transpose(it) else it
            }
            matchesBinaryShape(def, candidate)
        } == true
    val kfldimxShapeMatches: Boolean
        get() = kfldimxPair?.let { (def, base) ->
            val candidate = kfldimxMap?.let {
                if (domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(base)) Map3d.transpose(it) else it
            }
            matchesBinaryShape(def, candidate)
        } == true
    val nothingToWrite: Boolean
        get() = proposal?.nothingToWrite == true && editedKfldrl == null && editedKfldimx == null
    /** Why [nothingToWrite], in the words of the strategy that found nothing. */
    val nothingToWriteReason: String
        get() = when {
            linearizes -> LDRPID_NOTHING_TO_WRITE
            proposal?.kfldimxNote == OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE -> OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE
            proposal?.strategy == BoostControlMode.FEED_FORWARD_PRECONTROL -> proposal.kfldrlNote ?: LDRPID_NOTHING_ON_REQUEST
            else -> LDRPID_NOTHING_STEADY
        }
    val canWriteKfldrlBase: Boolean
        get() = writeBlockReason == null && binLoaded && kfldrlConfigured && hasMeasuredCoverage && kfldrlShapeMatches
    val canWriteKfldimxBase: Boolean
        get() = writeBlockReason == null && binLoaded && kfldimxConfigured && hasMeasuredCoverage && kfldimxShapeMatches
    val parsedSpringPsi: Double?
        get() = wastegateSpringPsiText.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0.0 && it.isFinite() }
    val ldrpidFacts: String?
        get() = logDiagnostics.takeIf { it.isNotEmpty() }?.sumOf { it.sampleCount }
            ?.let { "%,d WOT rows".format(Locale.ROOT, it) }
    val kfldimxAxisNotices: List<String> get() = kfldimxConflicts.map { it.notice }
    val kfldimxAxisOptions: List<String>
        get() = listOf("KFLDIMX's own axis") + kfldimxConflicts.map { "'${it.other.tableName}'" }
    val keptRows: List<Pair<String, String>>
        get() = if (linearizes) buildKeptRowNotes(nonLinearMap, rowOutcomes) else emptyList()

    companion object {
        fun matchesBinaryShape(tableDefinition: TableDefinition, map: Map3d?): Boolean {
            if (map == null) return false
            val rows = maxOf(tableDefinition.zAxis.rowCount, 1)
            val columns = maxOf(tableDefinition.zAxis.columnCount, 1)
            val xAxis = tableDefinition.xAxis
            val yAxis = tableDefinition.yAxis
            return (xAxis == null || map.xAxis.isEmpty() || map.xAxis.size == xAxis.indexCount) &&
                (yAxis == null || map.yAxis.isEmpty() || map.yAxis.size == yAxis.indexCount) &&
                map.zAxis.size == rows &&
                map.zAxis.all { it.size == columns }
        }

        fun buildKeptRowNotes(
            nonLinearMap: Map3d?,
            outcomes: List<LdrpidCalculator.RowOutcome>
        ): List<Pair<String, String>> {
            val rpmAxis = nonLinearMap?.yAxis ?: return emptyList()
            fun rows(outcome: LdrpidCalculator.RowOutcome) =
                rpmAxis.indices.filter { outcomes.getOrNull(it) == outcome }
                    .joinToString(", ") { rpmAxis[it].toInt().toString() }
            return listOf(
                Triple(
                    "ldrpid-kept-not-rising",
                    "Kept from the BIN, boost does not rise with duty in the logs (two rising duty cells needed)",
                    rows(LdrpidCalculator.RowOutcome.KEPT_NOT_RISING)
                ),
                Triple(
                    "ldrpid-kept-no-data",
                    "Kept from the BIN, no log data",
                    rows(LdrpidCalculator.RowOutcome.KEPT_NO_DATA)
                )
            ).filter { it.third.isNotEmpty() }.map { (tag, reason, rpms) -> tag to "$reason: $rpms rpm" }
        }
    }
}

/**
 * Presentation ViewModel for the Boost Control page's measured boost, KFLDRL, KFLDIMX and tracking, scoped to
 * [CarSession]. The PID gains view has its own, [PidGainsViewModel].
 */
class LdrpidViewModel(
    private val session: CarSession
) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val stateLock = Any()
    private val loadRun = AtomicLong(0L)
    private var loadJob: Job? = null

    private var lastIdentity: BoostCalibrationIdentity? = null

    private var activeLogSignature: String? = null
    private var activeLogFiles: List<File> = emptyList()
    private var activeLogLabel: String = "No Directory Selected"
    private var activeHasLogs: Boolean = false
    private var lastLoadTriggerKey: String? = null
    private val parked = mutableMapOf<Boolean, Parked>()

    private val _uiState: MutableStateFlow<LdrpidUiState>
    val uiState: StateFlow<LdrpidUiState>

    init {
        val initialCal = computeCalibrationSnapshotLocked()
        val start = LdrpidUiState(absoluteBoost = session.ecuModule.workflow.capabilities.displaysAbsoluteBoostMbar)
        _uiState = MutableStateFlow(applyCalibrationSnapshot(start, initialCal))
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                onCalibrationChanged()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.feedForward.drop(1).collect {
                onCalibrationChanged()
            }
        }
        // The logs are read for a 5120 hPa car or not: the flag alone reads them again.
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.drop(1).collect {
                onCalibrationChanged()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.optimizerSettings.drop(1).collect {
                onCalibrationChanged()
            }
        }
    }

    fun setFeedForward(enabled: Boolean) {
        try {
            session.settings.setFeedForward(enabled)
        } catch (e: Exception) {
            _uiState.update {
                it.copy(writeOutcome = BinWriteOutcome.Error("The boost control choice was not saved: ${e.message}"))
            }
        }
    }

    fun selectView(view: BoostControlView) {
        _uiState.update { it.copy(view = view) }
    }

    fun selectTab(tab: Int) = selectView(BoostControlView.entries[tab.coerceIn(0, BoostControlView.entries.lastIndex)])

    fun tick(map: BoostMap, ticked: Boolean) {
        _uiState.update {
            when (map) {
                BoostMap.KFLDRL -> it.copy(writeKfldrlTicked = ticked, writeOutcome = null)
                BoostMap.KFLDIMX -> it.copy(writeKfldimxTicked = ticked, writeOutcome = null)
            }
        }
    }

    fun selectRpmRow(row: Int) {
        _uiState.update { it.copy(chosenRpmRow = row) }
    }

    fun setInvertThroughKfldrl(enabled: Boolean) {
        _uiState.update { it.copy(invertThroughKfldrl = enabled, writeOutcome = null) }
        maybeTriggerLogLoad()
    }

    fun setKfldimxFromSteadyDuty(enabled: Boolean) {
        _uiState.update { it.copy(kfldimxFromSteadyDuty = enabled, writeOutcome = null) }
        maybeTriggerLogLoad()
    }

    fun setCorrectAt20C(enabled: Boolean) {
        _uiState.update { it.copy(correctAt20C = enabled, writeOutcome = null) }
        maybeTriggerLogLoad()
    }

    fun editKfldrl(edited: Map3d) {
        _uiState.update { it.copy(editedKfldrl = edited, writeOutcome = null) }
    }

    fun editKfldimx(edited: Map3d) {
        _uiState.update { it.copy(editedKfldimx = edited, writeOutcome = null) }
    }

    fun resetKfldrl() {
        _uiState.update { it.copy(editedKfldrl = null, writeOutcome = null) }
    }

    fun resetKfldimx() {
        _uiState.update { it.copy(editedKfldimx = null, writeOutcome = null) }
    }

    fun setAllowExpandKfldimxAxis(enabled: Boolean) {
        _uiState.update { it.copy(allowExpandKfldimxAxis = enabled) }
        maybeTriggerLogLoad()
    }

    fun setFilterSpoolTransients(enabled: Boolean) {
        _uiState.update { it.copy(filterSpoolTransients = enabled) }
        maybeTriggerLogLoad()
    }

    fun updateWastegateSpringPsi(value: String) {
        _uiState.update { it.copy(wastegateSpringPsiText = value) }
        maybeTriggerLogLoad()
    }

    fun onToolLogsChanged(
        signature: String?,
        files: List<File>,
        label: String?,
        hasLogs: Boolean
    ) {
        synchronized(stateLock) {
            activeLogSignature = signature
            activeLogFiles = files
            activeLogLabel = label ?: "No Directory Selected"
            activeHasLogs = hasLogs && files.isNotEmpty()
        }
        maybeTriggerLogLoad()
    }

    fun recomputeFromNonLinear(editedNonLinear: Map3d) {
        synchronized(stateLock) {
            recomputeFromNonLinearLocked(editedNonLinear, _uiState.value.kfldimxScaled)
        }
    }

    fun chooseKfldimxAxis(choice: Int) {
        var reload = false
        synchronized(stateLock) {
            _uiState.update { it.copy(kfldimxAxisChoice = choice, writeOutcome = null) }
            val state = _uiState.value
            val current = state.nonLinearMap ?: return
            val pair = state.kfldimxPair ?: return
            val chosen = state.kfldimxConflicts.getOrNull(choice - 1)
            if (state.linearizes && !state.logReadingFollowsAxis) {
                // The gains were read off the old axis.
                _uiState.update { it.copy(pidOptimization = null) }
                recomputeFromNonLinearLocked(current, scaledKfldimx(pair, chosen))
            } else {
                // The other strategies bin the log rows on KFLDIMX's load axis, so the logs are read again.
                lastLoadTriggerKey = null
                reload = true
            }
        }
        if (reload) maybeTriggerLogLoad()
    }

    fun writePidGainsBatch(
        writes: List<Pair<TableDefinition, Map3d>>,
        asked: WriteTarget = session.binWriter.resolveWriteTarget(),
    ): BinWriteOutcome {
        _uiState.value.writeBlockReason?.let { return BinWriteOutcome.Error(it) }
        return session.binWriter.writeBatchToDraft(writes, asked = asked)
    }

    // ── Write Actions ─────────────────────────────────────────────────────

    /** The page's one write: KFLDRL and KFLDIMX, whichever the strategy proposes or the tuner typed, in one batch. */
    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        fun refuse(reason: String) = _uiState.update { it.copy(writeOutcome = BinWriteOutcome.Error(reason)) }
        state.writeBlockReason?.let { return refuse(it) }
        if (state.nothingToWrite) return refuse(state.nothingToWriteReason)
        val kfldrl = if (state.writesKfldrl) kfldrlWrite(state) else null
        val kfldimx = if (state.writesKfldimx) kfldimxPlan(state) else null
        val names = listOfNotNull(kfldrl?.let { "KFLDRL" }, kfldimx?.let { "KFLDIMX" })
        if (names.isEmpty()) return
        _uiState.update {
            it.copy(
                writeOutcome = null,
                pendingWrite = LdrpidPendingWrite.Both(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(names.joinToString(" and ")),
                    message = "Are you sure you want to write ${names.joinToString(" and ")} to the binary?",
                    axisWarnings = if (kfldimx == null) emptyList() else axisWarnings(state),
                    kfldrl = kfldrl,
                    kfldimx = kfldimx
                )
            )
        }
    }

    /** What [requestWrite] would ask about and [confirmWrite] would write, for Signal Chain. */
    fun stepWrite(): StepWrite {
        val state = _uiState.value
        if (state.nothingToWrite) return StepWrite.Nothing(state.nothingToWriteReason)
        state.writeBlockReason?.let { return StepWrite.Refused(it) }
        val kfldrl = if (state.writesKfldrl) kfldrlWrite(state) else null
        val kfldimx = if (state.writesKfldimx) kfldimxPlan(state) else null
        val names = listOfNotNull(kfldrl?.let { "KFLDRL" }, kfldimx?.let { "KFLDIMX" })
        if (names.isEmpty()) return StepWrite.Nothing()
        val batch = try {
            listOfNotNull(kfldrl) + kfldimx?.buildBatch().orEmpty()
        } catch (e: Exception) {
            return StepWrite.Refused(e.message ?: e.javaClass.simpleName)
        }
        val warnings = if (kfldimx == null) emptyList() else axisWarnings(state) + listOfNotNull(sharedAxisWarning(kfldimx.listEntries))
        return StepWrite.Ready(names, batch, warnings) { outcome ->
            _uiState.update { it.copy(writeOutcome = outcome) }
        }
    }

    private fun kfldrlWrite(state: LdrpidUiState): Pair<TableDefinition, Map3d>? {
        val (definition, stored) = state.kfldrlPair ?: return null
        val map = state.kfldrlMap ?: return null
        return definition to if (EcuCalibrationSnapshot.isRpmOnXAxis(stored)) Map3d.transpose(map) else map
    }

    private fun kfldimxPlan(state: LdrpidUiState): SharedAxisWritePlan? {
        val (definition, stored) = state.kfldimxScaled ?: return null
        val shown = state.kfldimxMap ?: return null
        val map = if (EcuCalibrationSnapshot.isRpmOnXAxis(stored)) Map3d.transpose(shown) else shown
        val cal = session.calibration.state.value
        return SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = cal.definitionsInBin,
            tables = cal.tables,
            binFile = cal.binFile,
            primary = definition to map,
            currentPrimary = stored,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        )
    }

    private fun axisWarnings(state: LdrpidUiState) = state.kfldimxConflicts.mapIndexed { index, conflict ->
        conflict.writeWarning(writesOther = state.kfldimxAxisChoice == index + 1)
    }

    /** KFLDRL alone, for a caller without the page: the page writes both through [requestWrite]. */
    fun requestWriteKfldrl(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        state.writeBlockReason?.let { reason ->
            _uiState.update { it.copy(writeKfldrlOutcome = BinWriteOutcome.Error(reason)) }
            return
        }
        if (state.nothingToWrite) {
            _uiState.update { it.copy(writeKfldrlOutcome = BinWriteOutcome.Error(state.nothingToWriteReason)) }
            return
        }
        val (def, map) = kfldrlWrite(state) ?: return
        _uiState.update {
            it.copy(
                pendingWrite = LdrpidPendingWrite.Kfldrl(
                    target = writeTarget,
                    title = writeTarget.writeQuestion("KFLDRL"),
                    message = "Are you sure you want to write KFLDRL to the binary?",
                    definition = def,
                    map = map
                )
            )
        }
    }

    fun requestWriteKfldimx(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        state.writeBlockReason?.let { reason ->
            _uiState.update { it.copy(writeKfldimxOutcome = BinWriteOutcome.Error(reason)) }
            return
        }
        if (state.nothingToWrite) {
            _uiState.update { it.copy(writeKfldimxOutcome = BinWriteOutcome.Error(state.nothingToWriteReason)) }
            return
        }
        val plan = kfldimxPlan(state) ?: return
        _uiState.update {
            it.copy(
                pendingWrite = LdrpidPendingWrite.Kfldimx(
                    target = writeTarget,
                    title = writeTarget.writeQuestion("KFLDIMX"),
                    message = "Are you sure you want to write KFLDIMX to the binary?",
                    axisWarnings = axisWarnings(state),
                    plan = plan
                )
            )
        }
    }

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val state = _uiState.value
        val pending = state.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }
        if (state.writeBlockReason != null) return null

        return when (pending) {
            is LdrpidPendingWrite.Kfldrl -> {
                val outcome = session.binWriter.writeToDraft(pending.definition, pending.map, asked = pending.target)
                _uiState.update { it.copy(writeKfldrlOutcome = outcome) }
                outcome
            }
            is LdrpidPendingWrite.Kfldimx -> {
                val outcome = try {
                    session.binWriter.writeBatchToDraft(pending.plan.buildBatch(), asked = pending.target)
                } catch (e: Exception) {
                    BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
                }
                _uiState.update { it.copy(writeKfldimxOutcome = outcome) }
                outcome
            }
            is LdrpidPendingWrite.Both -> {
                val outcome = try {
                    session.binWriter.writeBatchToDraft(
                        listOfNotNull(pending.kfldrl) + pending.kfldimx?.buildBatch().orEmpty(),
                        asked = pending.target,
                    )
                } catch (e: Exception) {
                    BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
                }
                _uiState.update { it.copy(writeOutcome = outcome) }
                outcome
            }
        }
    }

    fun clearKfldrlSuccessOutcome() {
        _uiState.update {
            if (it.writeKfldrlOutcome is BinWriteOutcome.Success) it.copy(writeKfldrlOutcome = null) else it
        }
    }

    fun clearWriteSuccessOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun clearKfldimxSuccessOutcome() {
        _uiState.update {
            if (it.writeKfldimxOutcome is BinWriteOutcome.Success) it.copy(writeKfldimxOutcome = null) else it
        }
    }

    override fun close() {
        loadRun.incrementAndGet()
        loadJob?.cancel()
        viewModelScope.cancel()
    }

    // ── Internal Projection & Log Calculation ─────────────────────────────

    private fun storedLoad(kfldimx: TableDefinition, isRpmOnX: Boolean, value: Double): Double =
        (if (isRpmOnX) kfldimx.yAxis else kfldimx.xAxis)?.let { session.binWriter.storedValue(it, value) } ?: value

    private data class CalibrationSnapshot(
        val binLoaded: Boolean,
        val binFileName: String?,
        val kfldrlPair: Pair<TableDefinition, Map3d>?,
        val kfldimxPair: Pair<TableDefinition, Map3d>?,
        val kfldrq0Pair: Pair<TableDefinition, Map3d>?,
        val kfldrq1Pair: Pair<TableDefinition, Map3d>?,
        val kfldrq2Pair: Pair<TableDefinition, Map3d>?,
        val conflicts: List<KfldimxAxisConflict>,
        val writeBlockReason: String?,
        val feedForward: Boolean,
        val pairsChanged: Boolean,
        val sourcesChanged: Boolean
    )

    private fun onCalibrationChanged() {
        synchronized(stateLock) {
            val previous = lastIdentity
            val snap = computeCalibrationSnapshotLocked()
            val loading = _uiState.value.showProgress
            // A load still running was started on what is gone: it must not land, and the logs are read again.
            val restart = snap.sourcesChanged || (loading && previous != lastIdentity)
            if (restart || snap.pairsChanged) {
                loadRun.incrementAndGet()
                loadJob?.cancel()
            }
            if (restart) lastLoadTriggerKey = null
            if (snap.pairsChanged || snap.sourcesChanged) parked.clear()
            else if (snap.feedForward != _uiState.value.feedForward) park(_uiState.value)
            _uiState.update { prev ->
                val ticks = parked[snap.feedForward]?.takeIf { prev.feedForward != snap.feedForward }?.state
                applyCalibrationSnapshot(prev, snap).let { next ->
                    if (ticks == null) next
                    else next.copy(
                        writeKfldrlTicked = ticks.writeKfldrlTicked,
                        writeKfldimxTicked = ticks.writeKfldimxTicked
                    )
                }
            }
        }
        maybeTriggerLogLoad()
    }

    /** What a strategy showed when the tuner switched away from it, and what it was read from. */
    private class Parked(val readFrom: List<Any?>, val state: LdrpidUiState)

    /** Everything a proposal was read from except the strategy. */
    private fun readFrom(state: LdrpidUiState): List<Any?> = listOf(
        activeLogSignature,
        activeHasLogs,
        state.allowExpandKfldimxAxis,
        state.filterSpoolTransients,
        state.parsedSpringPsi,
        state.invertThroughKfldrl,
        state.kfldimxFromSteadyDuty,
        state.correctAt20C,
        state.kfldimxAxisChoice,
        session.settings.hack5120.value,
        session.settings.optimizerSettings.value.run { "$mapToleranceMbar/$kfldimxOverheadPercent/$minThrottleAngle" }
    )

    private fun park(state: LdrpidUiState) {
        if (state.proposal != null) parked[state.feedForward] = Parked(readFrom(state), state)
        else parked.remove(state.feedForward)
    }

    /**
     * Shows the parked strategy again, cell by cell and with what was typed, where it would read the same. Read once:
     * from here on the page is what counts.
     */
    private fun restoreParked(state: LdrpidUiState): Boolean {
        val back = parked.remove(state.feedForward)?.takeIf { it.readFrom == readFrom(state) }?.state ?: return false
        loadRun.incrementAndGet()
        _uiState.update {
            clearStaleNothingToWriteRefusal(
                it.copy(
                    proposal = back.proposal,
                    editedKfldrl = back.editedKfldrl,
                    editedKfldimx = back.editedKfldimx,
                    tracking = back.tracking,
                    logDiagnostics = back.logDiagnostics,
                    pidOptimization = back.pidOptimization,
                    logReadingFollowsAxis = back.logReadingFollowsAxis,
                    consistencyWarning = back.consistencyWarning,
                    setpointLine = back.setpointLine,
                    logDirName = back.logDirName,
                    pendingWrite = null,
                    writeOutcome = null,
                    showProgress = false
                )
            )
        }
        return true
    }

    private fun computeCalibrationSnapshotLocked(): CalibrationSnapshot {
        val cal = session.calibration.state.value
        val kfldrlPair = session.calibration.findMap(CalibrationMapSlot.KFLDRL)
        val kfldimxPair = session.calibration.findMap(CalibrationMapSlot.KFLDIMX)
        val kfldrq0Pair = session.calibration.findMap(CalibrationMapSlot.KFLDRQ0)
        val kfldrq1Pair = session.calibration.findMap(CalibrationMapSlot.KFLDRQ1)
        val kfldrq2Pair = session.calibration.findMap(CalibrationMapSlot.KFLDRQ2)

        val identity = BoostCalibrationIdentity.of(
            cal, listOf(kfldrlPair, kfldimxPair, kfldrq0Pair, kfldrq1Pair, kfldrq2Pair)
        )
        val previous = lastIdentity
        val pairsChanged = previous != null && previous.maps.take(2) != identity.maps.take(2)
        val sourcesChanged = previous != null && !previous.sameEditorSources(identity, cal.firstDraftWrite)
        lastIdentity = identity

        val conflicts = kfldimxPair?.let { kfldimxAxisConflicts(cal.tables, it) } ?: emptyList()
        val feedForward = session.settings.feedForward.value
        val writeBlockReason = session.ecuModule.workflow.ldrpidWriteBlockedReason(
            kfldrlDef = kfldrlPair?.first,
            kfldimxDef = kfldimxPair?.first
        )
        return CalibrationSnapshot(
            binLoaded = cal.binLoaded,
            binFileName = if (cal.binLoaded) cal.binFile?.name else null,
            kfldrlPair = kfldrlPair,
            kfldimxPair = kfldimxPair,
            kfldrq0Pair = kfldrq0Pair,
            kfldrq1Pair = kfldrq1Pair,
            kfldrq2Pair = kfldrq2Pair,
            conflicts = conflicts,
            writeBlockReason = writeBlockReason,
            feedForward = feedForward,
            pairsChanged = pairsChanged,
            sourcesChanged = sourcesChanged
        )
    }

    /** Pure, side-effect-free state transform safe under `MutableStateFlow.update` CAS retries. */
    private fun applyCalibrationSnapshot(prev: LdrpidUiState, snap: CalibrationSnapshot): LdrpidUiState {
        var next = prev.copy(
            binLoaded = snap.binLoaded,
            binFileName = snap.binFileName,
            kfldrlPair = snap.kfldrlPair,
            kfldimxPair = snap.kfldimxPair,
            kfldrq0Pair = snap.kfldrq0Pair,
            kfldrq1Pair = snap.kfldrq1Pair,
            kfldrq2Pair = snap.kfldrq2Pair,
            kfldimxConflicts = snap.conflicts,
            writeBlockReason = snap.writeBlockReason,
            feedForward = snap.feedForward
        )
        if (snap.pairsChanged || snap.sourcesChanged) {
            // A confirmation still open was built from the maps that are gone.
            next = clearDerivedState(next).copy(kfldimxAxisChoice = 0, pendingWrite = null)
        }
        // "Written" stays after the tables of the old maps are gone; it says nothing about another BIN.
        if (snap.sourcesChanged) next = next.copy(writeOutcome = null)
        return clearStaleNothingToWriteRefusal(next)
    }

    private fun maybeTriggerLogLoad() {
        var toLaunch: LoadRequest? = null

        synchronized(stateLock) {
            val state = _uiState.value
            val mapsKnown = state.kfldrlPair != null && state.kfldimxPair != null
            val triggerKey = listOf(
                activeLogSignature ?: "none",
                activeHasLogs.toString(),
                mapsKnown.toString(),
                state.writeBlockReason ?: "ok",
                state.allowExpandKfldimxAxis.toString(),
                state.filterSpoolTransients.toString(),
                state.parsedSpringPsi?.toString() ?: "auto",
                state.invertThroughKfldrl.toString(),
                state.kfldimxFromSteadyDuty.toString(),
                state.correctAt20C.toString(),
                state.feedForward.toString(),
                session.settings.hack5120.value.toString(),
                session.settings.optimizerSettings.value.run { "$mapToleranceMbar/$kfldimxOverheadPercent/$minThrottleAngle" }
            ).joinToString("|")

            if (triggerKey == lastLoadTriggerKey) return
            lastLoadTriggerKey = triggerKey

            loadJob?.cancel()
            if (state.writeBlockReason != null) {
                loadRun.incrementAndGet()
                _uiState.update { clearStaleNothingToWriteRefusal(clearDerivedState(it)) }
                return
            }
            if (!activeHasLogs || activeLogSignature == null) {
                loadRun.incrementAndGet()
                _uiState.update {
                    clearStaleNothingToWriteRefusal(
                        clearDerivedState(it).copy(logDirName = "No Directory Selected")
                    )
                }
                return
            }
            if (!mapsKnown) {
                loadRun.incrementAndGet()
                _uiState.update {
                    it.copy(
                        consistencyWarning = null,
                        setpointLine = null,
                        logDirName = "No Directory Selected",
                        showProgress = false
                    )
                }
                return
            }

            if (restoreParked(state)) return

            val runId = loadRun.incrementAndGet()
            val chosenAxis = state.kfldimxChosen
            val derivedChoice = state.kfldimxAxisChoice
            val kfldrlPair = state.kfldrlPair!!
            val kfldimxPair = state.kfldimxPair!!
            val kfldimxDef = scaledKfldimx(kfldimxPair, chosenAxis)

            _uiState.update {
                clearStaleNothingToWriteRefusal(
                    clearDerivedState(it).copy(
                        writeOutcome = null,
                        logDirName = activeLogLabel,
                        showProgress = true,
                        progressValue = 0
                    )
                )
            }

            toLaunch = LoadRequest(
                runId = runId,
                files = activeLogFiles.toList(),
                label = activeLogLabel,
                derivedChoice = derivedChoice,
                kfldrlPair = kfldrlPair,
                kfldimxScaled = kfldimxDef,
                otherKfldimxDefs = (0..state.kfldimxConflicts.size).filter { it != derivedChoice }
                    .map { scaledKfldimx(kfldimxPair, state.kfldimxConflicts.getOrNull(it - 1)) },
                q0Map = state.kfldrq0Pair?.second,
                q1Map = state.kfldrq1Pair?.second,
                q2Map = state.kfldrq2Pair?.second,
                q0MaxEncodable = state.kfldrq0Pair?.first?.let { session.binWriter.encodableRange(it.zAxis)?.endInclusive },
                q1MaxEncodable = state.kfldrq1Pair?.first?.let { session.binWriter.encodableRange(it.zAxis)?.endInclusive },
                q2MaxEncodable = state.kfldrq2Pair?.first?.let { session.binWriter.encodableRange(it.zAxis)?.endInclusive },
                parsedSpringPsi = state.parsedSpringPsi,
                filterSpoolTransients = state.filterSpoolTransients,
                allowExpandKfldimxAxis = state.allowExpandKfldimxAxis,
                invertThroughKfldrl = state.invertThroughKfldrl,
                kfldimxFromSteadyDuty = state.kfldimxFromSteadyDuty,
                correctAt20C = state.correctAt20C,
                feedForward = state.feedForward,
                carIs5120 = session.settings.hack5120.value
            )
        }

        toLaunch?.let { req -> launchLogLoad(req) }
    }

    private data class LoadRequest(
        val runId: Long,
        val files: List<File>,
        val label: String,
        val derivedChoice: Int,
        val kfldrlPair: Pair<TableDefinition, Map3d>,
        val kfldimxScaled: Pair<TableDefinition, Map3d>,
        /** KFLDIMX as the file's other definitions of its load axis read it. */
        val otherKfldimxDefs: List<Pair<TableDefinition, Map3d>>,
        val q0Map: Map3d?,
        val q1Map: Map3d?,
        val q2Map: Map3d?,
        val q0MaxEncodable: Double?,
        val q1MaxEncodable: Double?,
        val q2MaxEncodable: Double?,
        val parsedSpringPsi: Double?,
        val filterSpoolTransients: Boolean,
        val allowExpandKfldimxAxis: Boolean,
        val invertThroughKfldrl: Boolean,
        val kfldimxFromSteadyDuty: Boolean,
        val correctAt20C: Boolean,
        val feedForward: Boolean,
        val carIs5120: Boolean
    )

    private fun launchLogLoad(req: LoadRequest) {
        loadJob = viewModelScope.launch {
            try {
                val imxRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(req.kfldimxScaled.second)
                val drlRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(req.kfldrlPair.second)
                val imxPressureAxis = if (imxRpmOnX) req.kfldimxScaled.first.yAxis else req.kfldimxScaled.first.xAxis
                val kfldimxSlope = BoostControlProposal.loadAxisSlope(req.kfldimxScaled)
                suspend fun read(slope: Double?, onProgress: (Int, Int) -> Unit) = session.logs.parseLdrpidLogs(
                    ecuModule = session.ecuModule,
                    files = req.files,
                    label = req.label,
                    emptyMessage = null,
                    kfldimxXSlope = slope,
                    carIs5120 = req.carIs5120,
                    onProgress = onProgress
                )
                val parsedLogs = read(kfldimxSlope) { value, max ->
                    if (req.runId == loadRun.get()) {
                        _uiState.update { it.copy(progressValue = value, progressMax = max) }
                    }
                }
                val readingFollowsAxis = req.otherKfldimxDefs.map(BoostControlProposal::loadAxisSlope).distinct()
                    .filter { it != kfldimxSlope }
                    .any { read(it) { _, _ -> }.me7FormatValues != parsedLogs.me7FormatValues }
                ensureActive()

                if (req.runId != loadRun.get()) return@launch
                _uiState.update {
                    it.copy(
                        consistencyWarning = parsedLogs.consistencyWarning,
                        setpointLine = parsedLogs.setpointLine
                    )
                }

                val computed = withContext(session.dispatchers.default) {
                    val normalizedValues = parsedLogs.me7FormatValues
                    val setup = session.settings.optimizerSettings.value
                    val inputs = BoostControlProposal.inputs(
                        values = normalizedValues,
                        kfldrl = req.kfldrlPair.second,
                        kfldimx = req.kfldimxScaled,
                        gateway = session.binWriter,
                        options = BoostControlProposal.Options(
                            // The tuner's choice, never AUTO: a KFLDIMX equal at every rpm only offers feed-forward (#439).
                            mode = if (req.feedForward) BoostControlMode.FEED_FORWARD_PRECONTROL
                            else BoostControlMode.BOSCH_LINEARIZED_PID,
                            invertThroughKfldrl = req.invertThroughKfldrl,
                            kfldimxFromSteadyDuty = req.kfldimxFromSteadyDuty,
                            correctTo20C = req.correctAt20C,
                            wastegateSpringPsi = req.parsedSpringPsi,
                            filterTransients = req.filterSpoolTransients,
                            allowExpandPastNative = req.allowExpandKfldimxAxis,
                            toleranceMbar = setup.mapToleranceMbar,
                            overheadPercent = setup.kfldimxOverheadPercent,
                            minThrottleAngle = setup.minThrottleAngle
                        )
                    )
                    val drlWorking = inputs.kfldrl
                    val imxWorking = inputs.kfldimx
                    val result = BoostControlProposal.propose(inputs)
                    val pidOpt = optimizePidGains(
                        values = normalizedValues,
                        q0 = req.q0Map?.let { PidGainMap(it, req.q0MaxEncodable) },
                        q1 = req.q1Map?.let { PidGainMap(it, req.q1MaxEncodable) },
                        q2 = req.q2Map?.let { PidGainMap(it, req.q2MaxEncodable) },
                        kfldrl = drlWorking,
                        kfldimx = imxWorking,
                        platform = session.context.family
                    )
                    Triple(
                        result,
                        pidOpt,
                        BoostTracking.perRpm(normalizedValues, result.measured.nonLinearOutput.yAxis)
                    )
                }
                ensureActive()

                var readAgain = false
                synchronized(stateLock) {
                    if (req.runId != loadRun.get()) return@synchronized
                    val (result, pidOpt, tracking) = computed
                    val choiceChanged = _uiState.value.kfldimxAxisChoice != req.derivedChoice
                    val linearized = result.strategy == BoostControlMode.BOSCH_LINEARIZED_PID &&
                        !req.invertThroughKfldrl && !req.kfldimxFromSteadyDuty
                    if (choiceChanged && (!linearized || readingFollowsAxis)) {
                        // Made on the scale that is no longer chosen: it is never shown.
                        lastLoadTriggerKey = null
                        readAgain = true
                        return@synchronized
                    }
                    _uiState.update { prev ->
                        val updated = prev.copy(
                            logDirName = parsedLogs.skippedNote ?: prev.logDirName,
                            proposal = result,
                            tracking = tracking,
                            logDiagnostics = result.measured.logDiagnostics,
                            pidOptimization = pidOpt.takeUnless { choiceChanged },
                            logReadingFollowsAxis = readingFollowsAxis,
                            showProgress = false
                        )
                        clearStaleNothingToWriteRefusal(updated)
                    }
                    val now = _uiState.value
                    if (choiceChanged) {
                        val current = now.nonLinearMap
                        val pair = now.kfldimxPair
                        if (current != null && pair != null) {
                            val chosen = now.kfldimxConflicts.getOrNull(now.kfldimxAxisChoice - 1)
                            recomputeFromNonLinearLocked(current, scaledKfldimx(pair, chosen))
                        }
                    }
                }
                if (readAgain) maybeTriggerLogLoad()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (req.runId != loadRun.get()) return@launch
                _uiState.update {
                    it.copy(
                        consistencyWarning = null,
                        logDirName = "Error: ${e.message}",
                        showProgress = false
                    )
                }
            }
        }
    }

    private fun recomputeFromNonLinearLocked(
        editedNonLinear: Map3d,
        kfldimxDef: Pair<TableDefinition, Map3d>?
    ) {
        val state = _uiState.value
        val kfldrlDef = state.kfldrlPair ?: return
        kfldimxDef ?: return
        val proposal = state.proposal ?: return
        val drlRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfldrlDef.second)
        val imxRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfldimxDef.second)
        val imxPressureAxis = if (imxRpmOnX) kfldimxDef.first.yAxis else kfldimxDef.first.xAxis
        val result = BoostControlProposal.repropose(
            previous = proposal,
            edited = editedNonLinear,
            kfldrl = if (drlRpmOnX) Map3d.transpose(kfldrlDef.second) else kfldrlDef.second,
            kfldimx = if (imxRpmOnX) Map3d.transpose(kfldimxDef.second) else kfldimxDef.second,
            options = BoostControlProposal.Options(
                invertThroughKfldrl = state.invertThroughKfldrl,
                kfldimxFromSteadyDuty = state.kfldimxFromSteadyDuty,
                wastegateSpringPsi = state.parsedSpringPsi,
                allowExpandPastNative = state.allowExpandKfldimxAxis,
                maxEncodableX = imxPressureAxis?.let { session.binWriter.encodableRange(it)?.endInclusive }
            ),
            storedLoad = { storedLoad(kfldimxDef.first, imxRpmOnX, it) }
        )
        _uiState.update { prev ->
            clearStaleNothingToWriteRefusal(
                // A recomputed table replaces what was typed over the one before.
                prev.copy(
                    proposal = result,
                    editedKfldrl = if (prev.linearizes) null else prev.editedKfldrl,
                    editedKfldimx = if (prev.linearizes) null else prev.editedKfldimx,
                    writeOutcome = null
                )
            )
        }
    }

    private fun clearDerivedState(state: LdrpidUiState): LdrpidUiState = state.copy(
        proposal = null,
        editedKfldrl = null,
        editedKfldimx = null,
        tracking = emptyList(),
        logDiagnostics = emptyList(),
        pidOptimization = null,
        logReadingFollowsAxis = false,
        consistencyWarning = null,
        setpointLine = null,
        showProgress = false
    )

    private fun clearStaleNothingToWriteRefusal(state: LdrpidUiState): LdrpidUiState {
        if (state.nothingToWrite) return state
        val refusals = listOf(
            LDRPID_NOTHING_TO_WRITE, LDRPID_NOTHING_ON_REQUEST, LDRPID_NOTHING_STEADY,
            OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE
        ).map { BinWriteOutcome.Error(it) }
        return state.copy(
            writeKfldrlOutcome = if (state.writeKfldrlOutcome in refusals) null else state.writeKfldrlOutcome,
            writeKfldimxOutcome = if (state.writeKfldimxOutcome in refusals) null else state.writeKfldimxOutcome
        )
    }
}
