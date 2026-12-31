package ui.screens.ldrpid

import domain.session.PidGainMap
import domain.session.optimizePidGains

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import data.project.Revision
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.math.storedAtOrBelow
import domain.model.ldrpid.BaseBoostRatio
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.BoostTracking
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.FileBoostRequest
import domain.model.ldrpid.FixedDutyMeasurements
import domain.model.ldrpid.FixedDutyMeasurements.LogProvenance
import domain.model.ldrpid.FixedDutyRevision
import domain.model.ldrpid.FixedDutyRun
import domain.model.ldrpid.FixedDutySweep
import domain.model.ldrpid.IlimitChannels
import domain.model.ldrpid.IlimitMaps
import domain.model.ldrpid.UnderboostFault
import domain.model.ldrpid.UnderboostFaultMaps
import domain.model.pidgains.OscillationRun
import domain.model.me7.Hack5120Mode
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
import domain.port.AppProjectRepository
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.port.CarLogLibraryRepository.Companion.UNASSIGNED_REVISION
import domain.port.ProjectWorkspaceState
import domain.port.WorkspaceOpenDraft
import domain.port.CalibrationMapSlot
import domain.session.BoostRevisionReader
import domain.session.boostRunCutScale
import domain.session.boostRunCutAxisScale
import domain.session.calculateBoostRunCut
import domain.session.copyBoostTwin
import domain.session.planKfldimxWithTwin
import domain.session.readBoostIlimitChannelsWithFiles
import domain.session.restoreBoostOrientation
import domain.session.unpredictedRunCutSymbol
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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.isWritable
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal const val LDRPID_NOTHING_TO_WRITE =
    "no RPM row of these logs can be linearized. A row needs at least 2 duties, " +
        "with boost rising from each to the next."

internal const val LDRPID_NOTHING_ON_REQUEST =
    "no full-throttle row of these logs has a boost request to tune against."

internal const val LDRPID_NOTHING_STEADY =
    "fewer than 10 full-throttle rows of these logs are on their boost request."

/** The views of the Boost Control page, in the order of its pills. */
enum class BoostControlView(val label: String) {
    LINEARIZATION("Linearization"),
    PID_GAINS("PID gains"),
    FAULTS("Faults");

    companion object {
        fun fromPersisted(name: String?): BoostControlView = when (name) {
            PID_GAINS.name -> PID_GAINS
            FAULTS.name -> FAULTS
            else -> LINEARIZATION
        }
    }
}

/** Prepared confirmation dialog payload for writing underboost-fault maps (`NDLDRAPU`, `TDLDRA`, `EDLDRP`, `SDLDRL`). */
data class PendingFaultWrite(
    val target: WriteTarget,
    val names: List<String>,
    val batch: List<Pair<TableDefinition, Map3d>>,
    val title: String,
    val message: String
)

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
        val map: Map3d,
        val twin: Pair<TableDefinition, Map3d>? = null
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
        val kfldimx: SharedAxisWritePlan?,
        val kfldrlTwin: Pair<TableDefinition, Map3d>? = null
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
    val view: BoostControlView = BoostControlView.LINEARIZATION,
    /** Boost is drawn in mbar absolute instead of psi over ambient. */
    val absoluteBoost: Boolean = false,
    val writeKfldrlTicked: Boolean = true,
    val writeKfldimxTicked: Boolean = true,
    val binLoaded: Boolean = false,
    val binReading: Boolean = false,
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
    val skippedNote: String? = null,
    val logDirName: String = "No Directory Selected",
    val showProgress: Boolean = false,
    val progressValue: Int = 0,
    val progressMax: Int = 1,
    // Write & dialog state
    val writeKfldrlOutcome: BinWriteOutcome? = null,
    val writeKfldimxOutcome: BinWriteOutcome? = null,
    val writeOutcome: BinWriteOutcome? = null,
    val pendingWrite: LdrpidPendingWrite? = null,
    val fixedDuty: FixedDutyContext? = null,
    val fixedDutyLoading: Boolean = false,
    val chosenDuty: Int? = null,
    val fixedDutyRun: Boolean = false,
    val loggedRevisions: Set<Int> = emptySet(),
    val lastWrittenRun: Pair<Int, Int>? = null,
    val measuredBaselineEdits: Map<Double, Double> = emptyMap(),
    val sweepEdits: Map<FixedDutyMap, Map3d> = emptyMap(),
    val sweepTicks: Map<FixedDutyMap, Boolean> = emptyMap(),
    val pendingSweepWrite: PendingSweepWrite? = null,
    // ME7 underboost-fault view (Faults)
    val faultMaps: UnderboostFaultMaps = UnderboostFaultMaps.EMPTY,
    val faultAnalysis: UnderboostFault.Analysis? = null,
    val editedNdldrapu: Map3d? = null,
    val tdldraText: String? = null,
    val edldrpText: String? = null,
    val sdldrlText: String? = null,
    val faultWritePlan: UnderboostFault.WritePlan = UnderboostFault.WritePlan.Unchanged,
    val pendingFaultWrite: PendingFaultWrite? = null,
    val faultWriteOutcome: BinWriteOutcome? = null
) {
    val sweep: FixedDutySweep.State get() = proposal?.sweepCurve?.sweep(chosenDuty)
        ?: FixedDutySweep.of(emptyMap(), IntArray(0), emptyArray())
    val bandMode: FixedDutyBandMode
        get() {
            val context = fixedDuty
            val revision = context?.revision
            val written = lastWrittenRun?.takeIf { it.first == revision }?.second
            val duty = written ?: context?.activeDuty
            return when {
                writeBlockReason != null || context == null -> FixedDutyBandMode.Finish
                revision != null && duty != null && context.draft && (written != null || context.inDraftChanged) ->
                    FixedDutyBandMode.Written(duty, revision)
                revision != null && duty != null && !context.draft && revision !in loggedRevisions ->
                    FixedDutyBandMode.Import(duty, revision)
                fixedDutyRun && showsBoostStrategy && !feedForward && !invertThroughKfldrl && !kfldimxFromSteadyDuty ->
                    FixedDutyBandMode.Next(sweep.next)
                else -> FixedDutyBandMode.Finish
            }
        }
    val views: List<BoostControlView>
        get() = buildList {
            add(BoostControlView.LINEARIZATION)
            add(BoostControlView.PID_GAINS)
            if (faultMaps.hasAny) add(BoostControlView.FAULTS)
        }
    val currentNdldrapu: Map3d?
        get() = editedNdldrapu ?: faultAnalysis?.proposedNdldrapu ?: faultMaps.ndldrapu?.second
    val currentTdldraSeconds: Double?
        get() = tdldraText?.let(UnderboostFault::parseScalar)
            ?: faultAnalysis?.proposedTdldraSeconds
            ?: faultMaps.tdldra?.second?.let(UnderboostFault::scalarValue)
    val currentEdldrpHpa: Double?
        get() = edldrpText?.let(UnderboostFault::parseScalar)
            ?: faultAnalysis?.proposedEdldrpHpa
            ?: faultMaps.edldrp?.second?.let(UnderboostFault::scalarValue)
    val currentSdldrlPct: Double?
        get() = sdldrlText?.let(UnderboostFault::parseScalar)
            ?: faultAnalysis?.proposedSdldrlPct
            ?: faultMaps.sdldrl?.second?.let(UnderboostFault::scalarValue)
    fun forces(map: FixedDutyMap): Boolean = when (map) {
        FixedDutyMap.CUT -> fixedDuty?.forceCut == true
        else -> false
    }
    fun includes(map: FixedDutyMap): Boolean = when {
        map == FixedDutyMap.BASE_BOOST && 0 !in sweep.runs -> false
        else -> forces(map) || (sweepTicks[map] ?: (map in sweepEdits || 0 in sweep.runs))
    }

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
    val rowsWithoutWarmCoolant: Int get() = proposal?.rowsWithoutWarmCoolant ?: 0
    val rowsWithoutBatteryVoltage: Int get() = proposal?.rowsWithoutBatteryVoltage ?: 0
    val ilimitWarnings: List<String> get() = proposal?.ilimitWarnings.orEmpty()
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
    private val session: CarSession,
    private val projects: AppProjectRepository? = null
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
    private var sweepLogsByRevision: Map<File, Int> = emptyMap()
    private var activeRevisions: List<Revision> = session.context.car?.revisions.orEmpty()
    private var lastSweepSource: SweepSource? = null
    private var lastLoadTriggerKey: String? = null
    private var lastTableEditorInputs: Pair<Boolean, List<Any?>>? = null
    private var chosenAtSweep: Pair<Int, Int>? = null
    private var sweepWriteInProgress = false
    private var lastFaultMaps: UnderboostFaultMaps = UnderboostFaultMaps.EMPTY
    private var lastParsedValues: Map<Me7LogFileContract.Header, List<Double>>? = null
    private val parked = mutableMapOf<Boolean, Parked>()

    private val _uiState: MutableStateFlow<LdrpidUiState>
    val uiState: StateFlow<LdrpidUiState>

    // A commit can be visible before the calibration observer publishes its pending reread.
    internal val sweepCalibrationPending = combine(session.calibration.state, session.binWriter.commitCount, ::sweepReadPending)
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            sweepReadPending(session.calibration.state.value, session.binWriter.commitCount.value)
        )

    init {
        val initialCal = computeCalibrationSnapshotLocked()
        val start = LdrpidUiState(absoluteBoost = session.ecuModule.workflow.capabilities.displaysAbsoluteBoostMbar)
        _uiState = MutableStateFlow(applyCalibrationSnapshot(start, initialCal))
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { cal ->
                onCalibrationChanged(cal)
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.feedForward.drop(1).collect {
                onCalibrationChanged()
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.workspace.state.collect { maybeTriggerLogLoad() }
        }
        projects?.let { repo ->
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                repo.openCar.collect {
                    synchronized(stateLock) {
                        activeRevisions = it?.takeIf { car -> car.id == session.context.carId }?.revisions.orEmpty()
                    }
                    maybeTriggerLogLoad()
                }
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
        if (enabled != session.settings.feedForward.value) {
            _uiState.update { it.copy(writeOutcome = null) }
        }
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

    // ── Underboost Fault (Faults view) edits & writes ─────────────────────

    fun editNdldrapu(edited: Map3d) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                refreshFaultPlan(prev.copy(editedNdldrapu = edited, faultWriteOutcome = null))
            }
        }
    }

    fun resetNdldrapu() {
        synchronized(stateLock) {
            _uiState.update { prev ->
                refreshFaultPlan(prev.copy(editedNdldrapu = null, faultWriteOutcome = null))
            }
        }
    }

    fun editTdldra(text: String) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                refreshFaultPlan(prev.copy(tdldraText = text, faultWriteOutcome = null))
            }
        }
    }

    fun resetTdldra() {
        synchronized(stateLock) {
            _uiState.update { prev ->
                refreshFaultPlan(prev.copy(tdldraText = null, faultWriteOutcome = null))
            }
        }
    }

    fun editEdldrp(text: String) {
        synchronized(stateLock) {
            val override = UnderboostFault.parseScalar(text)
            _uiState.update { prev ->
                val recomputed = recomputeFaultAnalysisLocked(prev.faultMaps, override)
                refreshFaultPlan(prev.copy(edldrpText = text, faultAnalysis = recomputed, faultWriteOutcome = null))
            }
        }
    }

    fun resetEdldrp() {
        synchronized(stateLock) {
            _uiState.update { prev ->
                val recomputed = recomputeFaultAnalysisLocked(prev.faultMaps, null)
                refreshFaultPlan(prev.copy(edldrpText = null, faultAnalysis = recomputed, faultWriteOutcome = null))
            }
        }
    }

    fun editSdldrl(text: String) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                refreshFaultPlan(prev.copy(sdldrlText = text, faultWriteOutcome = null))
            }
        }
    }

    fun resetSdldrl() {
        synchronized(stateLock) {
            _uiState.update { prev ->
                refreshFaultPlan(prev.copy(sdldrlText = null, faultWriteOutcome = null))
            }
        }
    }

    fun requestFaultWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        synchronized(stateLock) {
            val state = _uiState.value
            (state.writeBlockReason ?: baseBoostRatioRefusal(writeTarget))?.let { reason ->
                _uiState.update { it.copy(faultWriteOutcome = BinWriteOutcome.Error(reason)) }
                return
            }
            val binFile = session.calibration.state.value.binFile
            when (val plan = UnderboostFault.planWrite(
                maps = state.faultMaps,
                analysis = state.faultAnalysis,
                editedNdldrapu = state.editedNdldrapu,
                tdldraText = state.tdldraText,
                edldrpText = state.edldrpText,
                sdldrlText = state.sdldrlText,
                gateway = session.binWriter,
                binFile = binFile
            )) {
                is UnderboostFault.WritePlan.Unchanged -> return
                is UnderboostFault.WritePlan.Refused -> {
                    _uiState.update { it.copy(faultWritePlan = plan, faultWriteOutcome = BinWriteOutcome.Error(plan.reason)) }
                }
                is UnderboostFault.WritePlan.Ready -> {
                    val what = plan.names.joinToString(" and ")
                    _uiState.update {
                        it.copy(
                            faultWritePlan = plan,
                            faultWriteOutcome = null,
                            pendingFaultWrite = PendingFaultWrite(
                                target = writeTarget,
                                names = plan.names,
                                batch = plan.batch,
                                title = writeTarget.writeQuestion(what),
                                message = "Are you sure you want to write $what to the binary?"
                            )
                        )
                    }
                }
            }
        }
    }

    fun dismissFaultWrite() {
        _uiState.update { it.copy(pendingFaultWrite = null) }
    }

    fun confirmFaultWrite(): BinWriteOutcome? {
        val pending = synchronized(stateLock) {
            val p = _uiState.value.pendingFaultWrite ?: return null
            _uiState.update { it.copy(pendingFaultWrite = null) }
            p
        }
        val kfvplguRefusal = baseBoostRatioRefusal(pending.target)
        val outcome = if (kfvplguRefusal != null) {
            BinWriteOutcome.Error(kfvplguRefusal)
        } else try {
            session.binWriter.writeBatchToDraft(pending.batch, asked = pending.target)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        synchronized(stateLock) {
            _uiState.update { prev ->
                val cleared = if (outcome == BinWriteOutcome.Success) {
                    prev.copy(
                        editedNdldrapu = null,
                        tdldraText = null,
                        edldrpText = null,
                        sdldrlText = null,
                        faultWriteOutcome = outcome
                    )
                } else {
                    prev.copy(faultWriteOutcome = outcome)
                }
                refreshFaultPlan(cleared)
            }
        }
        return outcome
    }

    fun clearFaultWriteSuccess() {
        _uiState.update { if (it.faultWriteOutcome is BinWriteOutcome.Success) it.copy(faultWriteOutcome = null) else it }
    }

    private fun recomputeFaultAnalysisLocked(
        maps: UnderboostFaultMaps,
        edldrpOverrideHpa: Double?
    ): UnderboostFault.Analysis? {
        if (!maps.hasAny) return null
        val values = lastParsedValues ?: return null
        val minThrottle = session.settings.optimizerSettings.value.minThrottleAngle
        return UnderboostFault.analyze(values, maps, session.binWriter, edldrpOverrideHpa, minThrottle)
    }

    private fun refreshFaultPlan(state: LdrpidUiState): LdrpidUiState {
        val plan = if (!state.faultMaps.hasAny) {
            UnderboostFault.WritePlan.Unchanged
        } else {
            UnderboostFault.planWrite(
                maps = state.faultMaps,
                analysis = state.faultAnalysis,
                editedNdldrapu = state.editedNdldrapu,
                tdldraText = state.tdldraText,
                edldrpText = state.edldrpText,
                sdldrlText = state.sdldrlText,
                gateway = session.binWriter,
                binFile = null
            )
        }
        return state.copy(faultWritePlan = plan)
    }

    fun setAllowExpandKfldimxAxis(enabled: Boolean) {
        _uiState.update { it.copy(allowExpandKfldimxAxis = enabled, writeOutcome = null) }
        maybeTriggerLogLoad()
    }

    fun setFilterSpoolTransients(enabled: Boolean) {
        _uiState.update { it.copy(filterSpoolTransients = enabled, writeOutcome = null) }
        maybeTriggerLogLoad()
    }

    fun updateWastegateSpringPsi(value: String) {
        _uiState.update { it.copy(wastegateSpringPsiText = value, writeOutcome = null) }
        maybeTriggerLogLoad()
    }

    fun onToolLogsChanged(
        signature: String?,
        files: List<File>,
        label: String?,
        hasLogs: Boolean,
        logsByRevision: Map<File, Int>? = null,
        availableRevisions: Set<Int>? = null,
        userChangedLogs: Boolean = false
    ) {
        synchronized(stateLock) {
            if (userChangedLogs) _uiState.update { it.copy(writeOutcome = null, faultWriteOutcome = null) }
            if (signature != activeLogSignature || files != activeLogFiles) {
                chosenAtSweep = null
                _uiState.update {
                    it.copy(
                        fixedDutyRun = false, chosenDuty = null,
                        editedKfldrl = null, editedKfldimx = null,
                        measuredBaselineEdits = emptyMap(), sweepEdits = emptyMap(), sweepTicks = emptyMap(),
                        editedNdldrapu = null, tdldraText = null, edldrpText = null, sdldrlText = null,
                        pendingFaultWrite = null
                    )
                }
            }
            if (logsByRevision != null && sweepLogsByRevision != logsByRevision) {
                sweepLogsByRevision = logsByRevision
                lastLoadTriggerKey = null
            }
            if (availableRevisions != null) _uiState.update { it.copy(loggedRevisions = availableRevisions) }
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
                lastTableEditorInputs = state.feedForward to readFrom(state)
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
        (state.writeBlockReason ?: baseBoostRatioRefusal(writeTarget))?.let { return refuse(it) }
        if (state.nothingToWrite) return refuse(state.nothingToWriteReason)
        val kfldrl = if (state.writesKfldrl) kfldrlWrite(state) else null
        val kfldrlTwin = kfldrl?.let { kfldrlTwin(state, it) }
        val kfldimx = if (state.writesKfldimx) kfldimxPlan(state) else null
        val names = listOfNotNull(
            kfldrl?.let { "KFLDRL" },
            kfldrlTwin?.let { "KFLDRLAVS" },
            kfldimx?.let { "KFLDIMX" },
            if (kfldimx != null && state.fixedDuty?.current?.kfldimxLowLift != null) "KFLDIAVSMX" else null
        )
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
                    kfldimx = kfldimx,
                    kfldrlTwin = kfldrlTwin
                )
            )
        }
    }

    fun setFixedDutyRun(enabled: Boolean) = _uiState.update { it.copy(fixedDutyRun = enabled, writeOutcome = null) }

    fun useTheseLogs() = setFixedDutyRun(false)

    fun stepDuty(step: Int) {
        synchronized(stateLock) {
            val sweep = _uiState.value.sweep
            chosenAtSweep = sweep.reach to sweep.highestLogged
            _uiState.update { it.copy(chosenDuty = (sweep.next + step).coerceIn(sweep.lo, sweep.hi), writeOutcome = null) }
        }
    }

    fun editSweepMap(map: FixedDutyMap, edited: Map3d?) = _uiState.update {
        if (map == FixedDutyMap.BASE_BOOST && edited != null && 0 !in it.sweep.runs) return@update it
        it.copy(
            sweepEdits = if (edited == null) it.sweepEdits - map else it.sweepEdits + (map to edited),
            writeOutcome = null
        )
    }

    fun tickSweepMap(map: FixedDutyMap, ticked: Boolean) = _uiState.update {
        it.copy(sweepTicks = it.sweepTicks + (map to ticked), writeOutcome = null)
    }

    fun requestRunWrite(target: WriteTarget, duty: Int = _uiState.value.sweep.next) =
        requestSweepWrite(target, duty)

    fun requestFinishingWrite(target: WriteTarget) = requestSweepWrite(target, null)

    private fun requestSweepWrite(target: WriteTarget, duty: Int?) {
        synchronized(stateLock) {
            if (sweepWriteInProgress) return
            val state = _uiState.value
            try {
                val pending = sweepWrite(state, target, duty)
                _uiState.update { it.copy(pendingSweepWrite = pending, writeOutcome = null) }
            } catch (e: Exception) {
                val failed = BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
                _uiState.update { it.copy(pendingSweepWrite = null, writeOutcome = failed) }
            }
        }
    }

    private fun sweepWrite(state: LdrpidUiState, target: WriteTarget, duty: Int?): PendingSweepWrite {
        check(target.isWritable) { (target as WriteTarget.Refused).reason }
        val blockReason = state.writeBlockReason ?: baseBoostRatioRefusal(target)
        check(blockReason == null) { blockReason.orEmpty() }
        check(!state.showProgress && !state.fixedDutyLoading) { "Reading the logs and sweep's original maps." }
        check(target == session.binWriter.resolveWriteTarget()) { WriteTarget.DRAFT_CHANGED }
        val reading = "Reading the calibration. Nothing was written."
        val source = checkNotNull(lastSweepSource) { reading }
        val file = checkNotNull(when (target) {
            is WriteTarget.ToDraft -> target.draft.binFile
            is WriteTarget.ToNewDraft -> source.workspace.revisions.firstOrNull { it.number == target.parent }?.file
            is WriteTarget.Refused -> error(target.reason)
        }) { reading }
        val context = state.fixedDuty
        val matchesView = when (target) {
            is WriteTarget.ToDraft -> source.file == file
            is WriteTarget.ToNewDraft -> context?.revision == target.parent
            is WriteTarget.Refused -> false
        }
        val commit = session.binWriter.commitCount.value
        val calibration = session.calibration.state.value
        check(matchesView && source.file != null && calibration.mapSource == source.file &&
            !sweepReadPending(calibration, commit) && source.workspace == SweepWorkspace(session.workspace.state.value)
        ) { reading }
        if (duty != 0) {
            val currentHistory = SweepRead(source).context().history
            val refusal = currentHistory.refusal ?: context?.history?.refusal
            check(refusal == null) { refusal.orEmpty() }
            check(currentHistory == context?.history) { "The sweep's original maps changed. Nothing was written." }
        }

        fun validate(batch: List<Pair<TableDefinition, Map3d>>) {
            session.binWriter.checkBatch(file, batch)
        }
        if (duty != null) {
            val maps = requireNotNull(context?.current) { "KFLDRL is not in this definition." }
            val result = FixedDutyRun.plan(
                duty, state.sweep, maps,
                cutChange = { runCut(state, duty) },
                storedValue = session.binWriter::storedValue,
                validate = { batch ->
                    val withRestore = mergeRestoreBatch(batch, oscillationRestoreExtras(state).map { it.second })
                    runCatching { validate(withRestore) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                }
            )
            return when (result) {
                is FixedDutyRun.RunPlan.Refused -> error(result.reason)
                is FixedDutyRun.RunPlan.Write -> {
                    val fullBatch = mergeRestoreBatch(result.batch, oscillationRestoreExtras(state).map { it.second })
                    PendingSweepWrite(
                        target, loadRun.get(), commit, duty,
                        fullBatch.map { it.first.tableName }, fullBatch, null, emptyList()
                    )
                }
            }
        }

        val plan = if (state.writesKfldimx) kfldimxPlan(state) else null
        val drl = if (context?.activeDuty != null) {
            val original = requireNotNull(context.originals).kfldrl
            val transposed = EcuCalibrationSnapshot.isRpmOnXAxis(original.second)
            val normalized = if (transposed) Map3d.transpose(original.second) else original.second
            val selected = state.proposal?.kfldrlToWrite(state.editedKfldrl, normalized, true) ?: normalized
            original.first to if (transposed) Map3d.transpose(selected) else selected
        } else if (state.writesKfldrl) kfldrlWrite(state) else null
        val drlTwin = drl?.let { kfldrlTwin(state, it) }
        val hasImxTwin = plan != null && context?.current?.kfldimxLowLift != null
        val extras = finishingExtras(state)
        val names = finishingNames(drl != null, drlTwin != null, plan != null, hasImxTwin, extras.map { it.first })
        val batch = listOfNotNull(drl, drlTwin) + plan?.buildBatch().orEmpty() + extras.map { it.second }
        require(batch.isNotEmpty()) { state.nothingToWriteReason }
        validate(batch)
        val warnings = if (plan == null) emptyList() else axisWarnings(state)
        return PendingSweepWrite(target, loadRun.get(), commit, null, names, batch, plan, warnings)
    }

    private fun sweepReadPending(calibration: CalibrationState, commit: Long): Boolean =
        calibration.isReading || calibration.isRereadPending || calibration.readCommit < commit

    private fun runCut(state: LdrpidUiState, duty: Int): FixedDutyRun.CutChange? {
        val context = state.fixedDuty ?: return null
        return calculateBoostRunCut(
            duty, context.current, context.originals, state.proposal?.sweepCurve, state.tracking, state.sweep,
            context.pressureHpaPerUnit, context.cutHpaPerUnit, session.binWriter,
        )
    }

    fun previewRunCut(state: LdrpidUiState, duty: Int): FixedDutyRun.CutChange? =
        runCatching { runCut(state, duty) }.getOrNull()

    fun previewRunCutUnpredictedSymbol(state: LdrpidUiState, duty: Int): String? {
        val context = state.fixedDuty ?: return null
        return unpredictedRunCutSymbol(
            duty, context.current, state.proposal?.sweepCurve, state.tracking, state.sweep, context.pressureHpaPerUnit
        )
    }

    private fun oscillationRestoreExtras(state: LdrpidUiState): List<Pair<String, Pair<TableDefinition, Map3d>>> {
        val context = state.fixedDuty ?: return emptyList()
        if (!context.holdsOscillationRun) return emptyList()
        val current = context.current.steadyGains ?: return emptyList()
        val base = context.history.oscillationBase?.maps?.steadyGains ?: return emptyList()
        return OscillationRun.restore(current, base, result = null)
            .map { (def, map) -> def.tableName to (def to map) }
    }

    private fun mergeRestoreBatch(
        batch: List<Pair<TableDefinition, Map3d>>,
        restore: List<Pair<TableDefinition, Map3d>>
    ): List<Pair<TableDefinition, Map3d>> {
        if (restore.isEmpty()) return batch
        val existing = batch.map { it.first }.toSet()
        return batch + restore.filterNot { it.first in existing }
    }

    private fun finishingExtras(state: LdrpidUiState): List<Pair<String, Pair<TableDefinition, Map3d>>> {
        val context = state.fixedDuty ?: return emptyList()
        val products = state.sweepMaps()
        val sweepExtras = FixedDutyMap.entries.mapNotNull { map ->
            val definition = map.table(context.current)?.first ?: return@mapNotNull null
            val proposed = products[map]?.takeIf { state.includes(map) } ?: return@mapNotNull null
            val symbol = if (map == FixedDutyMap.CUT) context.current.cut?.symbol ?: map.symbol else map.symbol
            symbol to (definition to proposed)
        }
        val oscExtras = oscillationRestoreExtras(state)
        if (oscExtras.isEmpty()) return sweepExtras
        val existing = sweepExtras.map { it.second.first }.toSet()
        return sweepExtras + oscExtras.filterNot { it.second.first in existing }
    }

    private fun finishingNames(
        drl: Boolean,
        drlTwin: Boolean,
        imx: Boolean,
        imxTwin: Boolean,
        extras: List<String>
    ) = buildList {
        if ("KFDPVDPU" in extras) add("KFDPVDPU")
        if (drl) add("KFLDRL")
        if (drl && drlTwin) add("KFLDRLAVS")
        if (imx) add("KFLDIMX")
        if (imx && imxTwin) add("KFLDIAVSMX")
        addAll(extras.filterNot { it == "KFDPVDPU" })
    }

    fun finishingNames(state: LdrpidUiState): List<String> {
        val writesDrl = state.writesKfldrl || state.fixedDuty?.activeDuty != null
        val writesImx = state.writesKfldimx
        return finishingNames(
            writesDrl,
            state.fixedDuty?.current?.kfldrlLowLift != null,
            writesImx,
            state.fixedDuty?.current?.kfldimxLowLift != null,
            finishingExtras(state).map { it.first }
        )
    }

    fun dismissSweepWrite() = _uiState.update { it.copy(pendingSweepWrite = null) }

    fun confirmSweepWrite(target: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome? {
        val pending = synchronized(stateLock) {
            val asked = _uiState.value.pendingSweepWrite ?: return null
            dismissSweepWrite()
            val refusal = if (target != asked.target || target != session.binWriter.resolveWriteTarget()) {
                WriteTarget.DRAFT_CHANGED
            } else {
                val rebuilt = runCatching { sweepWrite(_uiState.value, target, asked.duty) }.getOrNull()
                if (rebuilt == null || asked.load != rebuilt.load || asked.commit != rebuilt.commit || asked.batch != rebuilt.batch) {
                    "The page changed while the question was open. Nothing was written."
                } else null
            }
            if (refusal != null) {
                val error = BinWriteOutcome.Error(refusal)
                _uiState.update { it.copy(writeOutcome = error) }
                return error
            }
            sweepWriteInProgress = true
            asked
        }

        // Publishing the draft can synchronously notify this view model of a calibration change.
        val outcome = try {
            session.binWriter.writeBatchToDraft(pending.batch, asked = pending.target)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        synchronized(stateLock) {
            sweepWriteInProgress = false
            if (outcome == BinWriteOutcome.Success) chosenAtSweep = null
            _uiState.update {
                it.copy(
                    writeOutcome = outcome,
                    chosenDuty = if (outcome == BinWriteOutcome.Success) null else it.chosenDuty,
                    fixedDutyRun = if (outcome == BinWriteOutcome.Success && pending.duty != null) false else it.fixedDutyRun,
                    lastWrittenRun = if (outcome == BinWriteOutcome.Success) pending.duty?.let { duty ->
                        pending.revision to duty
                    } else it.lastWrittenRun
                )
            }
        }
        return outcome
    }

    private fun kfldrlWrite(state: LdrpidUiState): Pair<TableDefinition, Map3d>? {
        val stored = state.kfldrlPair ?: return null
        val map = state.kfldrlMap ?: return null
        return restoreBoostOrientation(stored, map)
    }

    private fun kfldrlTwin(state: LdrpidUiState, drl: Pair<TableDefinition, Map3d>): Pair<TableDefinition, Map3d>? =
        copyBoostTwin(drl, state.fixedDuty?.current?.kfldrlLowLift)

    private fun kfldimxPlan(state: LdrpidUiState): SharedAxisWritePlan? {
        val (definition, stored) = state.kfldimxScaled ?: return null
        val shown = state.kfldimxMap ?: return null
        val map = if (EcuCalibrationSnapshot.isRpmOnXAxis(stored)) Map3d.transpose(shown) else shown
        val cal = session.calibration.state.value
        return planKfldimxWithTwin(
            tableDefinitions = cal.definitionsInBin,
            tables = cal.tables,
            binFile = cal.binFile,
            primary = definition to map,
            currentPrimary = stored,
            kfldimxLowLift = state.fixedDuty?.current?.kfldimxLowLift,
            families = cal.axisFamilies,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        )
    }

    private fun axisWarnings(state: LdrpidUiState) = state.kfldimxConflicts.mapIndexed { index, conflict ->
        conflict.writeWarning(writesOther = state.kfldimxAxisChoice == index + 1)
    }

    /** KFLDRL alone, for a caller without the page: the page writes both through [requestWrite]. */
    fun requestWriteKfldrl(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        (state.writeBlockReason ?: baseBoostRatioRefusal(writeTarget))?.let { reason ->
            _uiState.update { it.copy(writeKfldrlOutcome = BinWriteOutcome.Error(reason)) }
            return
        }
        if (state.nothingToWrite) {
            _uiState.update { it.copy(writeKfldrlOutcome = BinWriteOutcome.Error(state.nothingToWriteReason)) }
            return
        }
        val (def, map) = kfldrlWrite(state) ?: return
        val twin = kfldrlTwin(state, def to map)
        val what = if (twin != null) "KFLDRL and KFLDRLAVS" else "KFLDRL"
        _uiState.update {
            it.copy(
                pendingWrite = LdrpidPendingWrite.Kfldrl(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(what),
                    message = "Are you sure you want to write $what to the binary?",
                    definition = def,
                    map = map,
                    twin = twin
                )
            )
        }
    }

    fun requestWriteKfldimx(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        (state.writeBlockReason ?: baseBoostRatioRefusal(writeTarget))?.let { reason ->
            _uiState.update { it.copy(writeKfldimxOutcome = BinWriteOutcome.Error(reason)) }
            return
        }
        if (state.nothingToWrite) {
            _uiState.update { it.copy(writeKfldimxOutcome = BinWriteOutcome.Error(state.nothingToWriteReason)) }
            return
        }
        val plan = kfldimxPlan(state) ?: return
        val what = if (state.fixedDuty?.current?.kfldimxLowLift != null) "KFLDIMX and KFLDIAVSMX" else "KFLDIMX"
        _uiState.update {
            it.copy(
                pendingWrite = LdrpidPendingWrite.Kfldimx(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(what),
                    message = "Are you sure you want to write $what to the binary?",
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
        val target = when (pending) {
            is LdrpidPendingWrite.Kfldrl -> pending.target
            is LdrpidPendingWrite.Kfldimx -> pending.target
            is LdrpidPendingWrite.Both -> pending.target
        }
        baseBoostRatioRefusal(target)?.let { reason ->
            val err = BinWriteOutcome.Error(reason)
            _uiState.update {
                when (pending) {
                    is LdrpidPendingWrite.Kfldrl -> it.copy(writeKfldrlOutcome = err)
                    is LdrpidPendingWrite.Kfldimx -> it.copy(writeKfldimxOutcome = err)
                    is LdrpidPendingWrite.Both -> it.copy(writeOutcome = err)
                }
            }
            return err
        }

        return when (pending) {
            is LdrpidPendingWrite.Kfldrl -> {
                val outcome = if (pending.twin != null) {
                    session.binWriter.writeBatchToDraft(
                        listOf(pending.definition to pending.map, pending.twin),
                        asked = pending.target
                    )
                } else {
                    session.binWriter.writeToDraft(pending.definition, pending.map, asked = pending.target)
                }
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
                        listOfNotNull(pending.kfldrl, pending.kfldrlTwin) + pending.kfldimx?.buildBatch().orEmpty(),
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
        val binReading: Boolean,
        val binFileName: String?,
        val kfldrlPair: Pair<TableDefinition, Map3d>?,
        val kfldimxPair: Pair<TableDefinition, Map3d>?,
        val kfldrq0Pair: Pair<TableDefinition, Map3d>?,
        val kfldrq1Pair: Pair<TableDefinition, Map3d>?,
        val kfldrq2Pair: Pair<TableDefinition, Map3d>?,
        val faultMaps: UnderboostFaultMaps,
        val faultMapsChanged: Boolean,
        val conflicts: List<KfldimxAxisConflict>,
        val writeBlockReason: String?,
        val feedForward: Boolean,
        val pairsChanged: Boolean,
        val sourcesChanged: Boolean
    )

    private fun onCalibrationChanged(cal: domain.port.CalibrationState = session.calibration.state.value) {
        val contextGone = synchronized(stateLock) {
            val previous = lastIdentity
            val snap = computeCalibrationSnapshotLocked(cal)
            val loading = _uiState.value.showProgress
            // A load still running was started on what is gone: it must not land, and the logs are read again.
            val restart = snap.sourcesChanged || (loading && previous != lastIdentity)
            if (restart || snap.pairsChanged) {
                loadRun.incrementAndGet()
                loadJob?.cancel()
            }
            if (restart) lastLoadTriggerKey = null
            if (snap.sourcesChanged) chosenAtSweep = null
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
            snap.pairsChanged
        }
        maybeTriggerLogLoad(contextGone)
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
                    skippedNote = back.skippedNote,
                    setpointLine = back.setpointLine,
                    logDirName = back.logDirName,
                    pendingWrite = null,
                    showProgress = false
                )
            )
        }
        return true
    }

    private fun computeCalibrationSnapshotLocked(
        cal: domain.port.CalibrationState = session.calibration.state.value
    ): CalibrationSnapshot {
        fun findInSnapshot(slot: CalibrationMapSlot) =
            session.calibration.findMapByStorageKey(slot.storageKey, cal.tables)
        val kfldrlPair = findInSnapshot(CalibrationMapSlot.KFLDRL)
        val kfldimxPair = findInSnapshot(CalibrationMapSlot.KFLDIMX)
        val kfldrq0Pair = findInSnapshot(CalibrationMapSlot.KFLDRQ0)
        val kfldrq1Pair = findInSnapshot(CalibrationMapSlot.KFLDRQ1)
        val kfldrq2Pair = findInSnapshot(CalibrationMapSlot.KFLDRQ2)
        val faultMaps = UnderboostFaultMaps.resolve(cal.tables, session.settings.hack5120.value)
        val faultMapsChanged = lastFaultMaps != faultMaps
        lastFaultMaps = faultMaps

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
        ) ?: BaseBoostRatio.refusal(cal.tables, cal.allTableDefinitions)
        return CalibrationSnapshot(
            binLoaded = cal.binLoaded,
            binReading = cal.isReading,
            binFileName = if (cal.binLoaded) cal.binFile?.name else null,
            kfldrlPair = kfldrlPair,
            kfldimxPair = kfldimxPair,
            kfldrq0Pair = kfldrq0Pair,
            kfldrq1Pair = kfldrq1Pair,
            kfldrq2Pair = kfldrq2Pair,
            faultMaps = faultMaps,
            faultMapsChanged = faultMapsChanged,
            conflicts = conflicts,
            writeBlockReason = writeBlockReason,
            feedForward = feedForward,
            pairsChanged = pairsChanged,
            sourcesChanged = sourcesChanged
        )
    }

    private fun targetBinFile(target: WriteTarget): File? = when (target) {
        is WriteTarget.ToDraft -> target.draft.binFile
        is WriteTarget.ToNewDraft -> session.workspace.state.value.revisions.firstOrNull { it.number == target.parent }?.file
            ?: session.calibration.state.value.binFile
        is WriteTarget.Refused -> null
    }

    private fun baseBoostRatioRefusal(target: WriteTarget): String? {
        val cal = session.calibration.state.value
        val def = BaseBoostRatio.definitionIn(cal.allTableDefinitions) ?: return null
        val file = targetBinFile(target) ?: cal.binFile
        if (file != null && file.isFile) {
            val fromFile = session.calibration.readTablesFromBin(file, listOf(def)).getOrNull()
            if (fromFile != null) return BaseBoostRatio.refusal(fromFile, listOf(def))
        }
        return BaseBoostRatio.refusal(cal.tables, cal.allTableDefinitions)
    }

    /** Pure, side-effect-free state transform safe under `MutableStateFlow.update` CAS retries. */
    private fun applyCalibrationSnapshot(prev: LdrpidUiState, snap: CalibrationSnapshot): LdrpidUiState {
        var next = prev.copy(
            binLoaded = snap.binLoaded,
            binReading = snap.binReading,
            binFileName = snap.binFileName,
            kfldrlPair = snap.kfldrlPair,
            kfldimxPair = snap.kfldimxPair,
            kfldrq0Pair = snap.kfldrq0Pair,
            kfldrq1Pair = snap.kfldrq1Pair,
            kfldrq2Pair = snap.kfldrq2Pair,
            faultMaps = snap.faultMaps,
            kfldimxConflicts = snap.conflicts,
            writeBlockReason = snap.writeBlockReason,
            feedForward = snap.feedForward
        )
        if (snap.faultMapsChanged || snap.sourcesChanged) {
            val recomputed = if (snap.sourcesChanged) null
                else recomputeFaultAnalysisLocked(snap.faultMaps, null)
            next = next.copy(
                faultAnalysis = recomputed,
                editedNdldrapu = null,
                tdldraText = null,
                edldrpText = null,
                sdldrlText = null,
                pendingFaultWrite = null
            )
            if (snap.sourcesChanged) {
                lastParsedValues = null
                next = next.copy(faultWriteOutcome = null)
            }
        }
        if (next.view !in next.views) {
            next = next.copy(view = BoostControlView.LINEARIZATION)
        }
        next = refreshFaultPlan(next)
        if (snap.pairsChanged || snap.sourcesChanged) {
            // A confirmation still open was built from the maps that are gone.
            next = clearDerivedState(next).copy(kfldimxAxisChoice = 0, pendingWrite = null)
        }
        if (snap.sourcesChanged) {
            next = next.copy(
                writeOutcome = null, chosenDuty = null,
                measuredBaselineEdits = emptyMap(), sweepEdits = emptyMap(), sweepTicks = emptyMap()
            )
        }
        return clearStaleNothingToWriteRefusal(next)
    }

    /** What a sweep reads of the workspace. Saving the car publishes a new state that is none of these. */
    private data class SweepWorkspace(
        val openCarId: String?,
        val binFile: File,
        val openDraft: WorkspaceOpenDraft?,
        val revisions: List<SweepRevision>
    ) {
        constructor(state: ProjectWorkspaceState) : this(
            state.openCarId, state.binFile, state.openDraft,
            state.revisions.map { SweepRevision(it.number, it.file, it.hasOpenDefinition, it.hack5120) }
        )
    }

    private data class SweepRevision(
        val number: Int,
        val file: File,
        val hasOpenDefinition: Boolean,
        val hack5120: Boolean
    )

    private data class SweepSource(
        val workspace: SweepWorkspace,
        val parents: Map<Int, Int?>,
        val tables: List<Pair<TableDefinition, Map3d>>,
        val definitions: List<TableDefinition>,
        val kfldrl: Pair<TableDefinition, Map3d>,
        val file: File?,
        val hack5120: Boolean
    )

    /** One load's read cache. The source is captured with the selected calibration and log files. */
    private inner class SweepRead(val source: SweepSource) {
        private val historyReader = BoostRevisionReader(
            session.ecuModule.workflow, session.binWriter,
            source.tables, source.definitions, source.kfldrl, source.hack5120, source.parents,
            revisionHack5120 = { number -> source.workspace.revisions.firstOrNull { it.number == number }?.hack5120 },
        ) { number, definitions ->
            val bin = source.workspace.revisions.firstOrNull { it.number == number }
            if (bin?.hasOpenDefinition == false) null
            else source.workspace.openCarId?.let { carId -> session.calibration.findRevisionBin(carId, number) }
                ?.let { session.calibration.readTablesFromBin(it, definitions).getOrNull() }
        }
        val maps = historyReader.maps

        fun isOscillationRunRevision(number: Int) = historyReader.isOscillationRunRevision(number)
        fun logProvenance(number: Int) = historyReader.logProvenance(number)

        fun context(pressureUnit: Double = 1.0, logRevisions: Set<Int> = emptySet()): FixedDutyContext {
            val workspace = source.workspace
            val draft = workspace.openDraft?.takeIf { it.binFile == source.file }
            val viewedRevision = workspace.revisions.firstOrNull { it.file == source.file }
            // The gateway can resolve an older car's viewed file to its identical registered parent.
            val sourceTarget = if (draft == null && viewedRevision == null && source.file == workspace.binFile &&
                source.file == session.calibration.state.value.mapSource
            ) session.binWriter.resolveWriteTarget() as? WriteTarget.ToNewDraft else null
            val revision = viewedRevision ?: workspace.revisions.firstOrNull {
                sourceTarget?.carId == workspace.openCarId && it.number == sourceTarget?.parent
            }
            val number = draft?.number ?: revision?.number
            val parent = draft?.parent ?: source.parents[number]
            val snapshot = FixedDutyRevision.Snapshot(number ?: 0, parent, maps)
            val history = historyReader.resolve(snapshot, draft != null)
            val cutScale = boostRunCutScale(maps, source.hack5120)
            val cutAxisScale = boostRunCutAxisScale(maps, source.hack5120)
            val checkedLogRevisions = logRevisions.filter { it != UNASSIGNED_REVISION }.toSet()
            val runLogRevisions = checkedLogRevisions.filterTo(mutableSetOf()) { historyReader.isRunRevision(it) }
            return FixedDutyContext(
                maps, history, number, draft != null,
                draft != null && historyReader.read(draft.parent)?.maps?.kfldrl?.second != maps.kfldrl.second,
                1.0 / pressureUnit, cutScale, cutAxisScale,
                runLogRevisions = runLogRevisions,
                checkedLogRevisions = checkedLogRevisions
            )
        }
    }

    private fun SweepSource.sameRevisionLine(other: SweepSource): Boolean =
        file == other.file && hack5120 == other.hack5120 && parents == other.parents &&
            workspace.copy(binFile = other.workspace.binFile) == other.workspace

    /** [contextGone]: what the page knew of the revisions went with the maps, and is read again. */
    private fun maybeTriggerLogLoad(contextGone: Boolean = false) {
        var toLaunch: LoadRequest? = null

        synchronized(stateLock) {
            val state = _uiState.value
            val calibration = session.calibration.state.value
            val workspace = SweepWorkspace(session.workspace.state.value)
            val firstDraftActive = calibration.firstDraftWrite != null
            // The first-write transition keeps the parent's tables mounted until the new BIN is decoded.
            val waitingForDraft = firstDraftActive && calibration.isReading
            val mapsKnown = state.kfldrlPair != null && state.kfldimxPair != null && !waitingForDraft
            val source = state.kfldrlPair?.takeUnless { calibration.isReading }?.let {
                SweepSource(
                    workspace, activeRevisions.associate { it.number to it.parent }, calibration.tables, calibration.allTableDefinitions, it,
                    calibration.binFile, session.settings.hack5120.value
                )
            }
            val previousSource = lastSweepSource
            val changedSource = contextGone || source != previousSource
            lastSweepSource = source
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

            val sameSelection = triggerKey == lastLoadTriggerKey
            // Refresh the exact BIN's calculations without clearing edits whose inputs are the same.
            // applyCalibrationSnapshot already clears these edits when their maps or editor source change.
            val editorInputs = state.feedForward to readFrom(state)
            val keepTableEdits = editorInputs == lastTableEditorInputs
            lastTableEditorInputs = editorInputs
            if (sameSelection && !changedSource) return
            if (changedSource) parked.clear()
            lastLoadTriggerKey = triggerKey

            // Ordinary map edits invalidate the calculated tables until Reload, as before.
            // Refresh the revision warning independently unless entering or leaving a held run.
            if (sameSelection && source != null && previousSource != null && source.sameRevisionLine(previousSource) &&
                FixedDutyRun.heldDuty(source.kfldrl.second) == null && FixedDutyRun.heldDuty(previousSource.kfldrl.second) == null
            ) {
                if (state.showProgress && source.tables == previousSource.tables) return
                // Logs that were still being read are read again below, with the new tables.
                if (!state.showProgress) {
                    loadJob?.cancel()
                    val runId = loadRun.incrementAndGet()
                    _uiState.update { it.copy(fixedDutyLoading = true) }
                    loadSweepContext(source, runId, sweepLogsByRevision.values.toSet())
                    return
                }
            }

            loadJob?.cancel()
            if (state.writeBlockReason != null) {
                loadRun.incrementAndGet()
                lastParsedValues = null
                _uiState.update { clearStaleNothingToWriteRefusal(clearDerivedState(it)) }
                return
            }
            if (!activeHasLogs || activeLogSignature == null || !mapsKnown) {
                val runId = loadRun.incrementAndGet()
                lastParsedValues = null
                _uiState.update {
                    clearStaleNothingToWriteRefusal(
                        clearDerivedState(it, keepTableEdits).copy(
                            logDirName = if (waitingForDraft) it.logDirName else "No Directory Selected",
                            fixedDutyLoading = source != null || waitingForDraft
                        )
                    )
                }
                if (source != null) loadSweepContext(source, runId, sweepLogsByRevision.values.toSet())
                return
            }

            if (restoreParked(state)) return

            val runId = loadRun.incrementAndGet()
            lastParsedValues = null
            val chosenAxis = state.kfldimxChosen
            val derivedChoice = state.kfldimxAxisChoice
            val kfldrlPair = state.kfldrlPair!!
            val kfldimxPair = state.kfldimxPair!!
            val kfldimxDef = scaledKfldimx(kfldimxPair, chosenAxis)

            _uiState.update {
                clearStaleNothingToWriteRefusal(
                    clearDerivedState(it, keepTableEdits).copy(
                        logDirName = activeLogLabel,
                        showProgress = true,
                        fixedDutyLoading = source != null,
                        progressValue = 0
                    )
                )
            }

            toLaunch = LoadRequest(
                runId = runId,
                source = source,
                logsByRevision = sweepLogsByRevision,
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
                carIs5120 = session.settings.hack5120.value,
                minThrottleAngle = session.settings.optimizerSettings.value.minThrottleAngle,
            )
        }

        toLaunch?.let { req -> launchLogLoad(req) }
    }

    private fun loadSweepContext(source: SweepSource, runId: Long, logRevisions: Set<Int> = emptySet()) {
        loadJob = viewModelScope.launch(session.dispatchers.io) {
            val context = SweepRead(source).context(logRevisions = logRevisions)
            synchronized(stateLock) {
                if (runId == loadRun.get()) _uiState.update { it.withSweepContext(context) }
            }
        }
    }

    private data class LoadRequest(
        val runId: Long,
        val source: SweepSource?,
        val logsByRevision: Map<File, Int>,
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
        val carIs5120: Boolean,
        val minThrottleAngle: Double,
    )

    private fun launchLogLoad(req: LoadRequest) {
        loadJob = viewModelScope.launch {
            try {
                val imxRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(req.kfldimxScaled.second)
                val drlRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(req.kfldrlPair.second)
                val imxPressureAxis = if (imxRpmOnX) req.kfldimxScaled.first.yAxis else req.kfldimxScaled.first.xAxis
                val kfldimxSlope = BoostControlProposal.loadAxisSlope(req.kfldimxScaled)
                suspend fun read(slope: Double?, files: List<File> = req.files, onProgress: (Int, Int) -> Unit) =
                    session.logs.parseLdrpidLogs(
                    ecuModule = session.ecuModule,
                    files = files,
                    label = req.label,
                    emptyMessage = null,
                    kfldimxXSlope = slope,
                    carIs5120 = req.carIs5120,
                    onProgress = onProgress,
                    minThrottleAngle = req.minThrottleAngle,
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
                        skippedNote = parsedLogs.skippedNote,
                        setpointLine = parsedLogs.setpointLine
                    )
                }

                val sweepRead = req.source?.let { withContext(session.dispatchers.io) { SweepRead(it) } }
                val context = sweepRead?.let {
                    withContext(session.dispatchers.io) {
                        it.context(
                            BoostControlProposal.pressureUnitOf(parsedLogs.me7FormatValues),
                            req.logsByRevision.values.toSet()
                        )
                    }
                }
                val groups = withContext(session.dispatchers.io) {
                    val provenanceByRevision = mutableMapOf<Int, LogProvenance>()
                    req.files.groupBy { file ->
                        val revision = req.logsByRevision[file]
                        if (revision == null || revision == UNASSIGNED_REVISION) LogProvenance.Ordinary
                        else provenanceByRevision.getOrPut(revision) {
                            sweepRead?.logProvenance(revision) ?: LogProvenance.Unverified
                        }
                    }
                }
                val sweepGroups = groups.mapNotNull { (provenance, files) ->
                    val parsed = if (files == req.files) parsedLogs else try {
                        read(kfldimxSlope, files) { _, _ -> }
                    } catch (_: IllegalArgumentException) {
                        // The pooled parse can succeed while a subset contains only incomplete logs.
                        null
                    }
                    parsed?.let { FixedDutyMeasurements.LogGroup(provenance, it.me7FormatValues) }
                }
                val oscRevisions = withContext(session.dispatchers.io) {
                    req.files.mapNotNull { req.logsByRevision[it] }
                        .filter { it != UNASSIGNED_REVISION }
                        .distinct()
                        .filter { sweepRead?.isOscillationRunRevision(it) == true }
                        .toSet()
                }
                val boostFiles = if (oscRevisions.isEmpty()) req.files
                    else req.files.filterNot { req.logsByRevision[it] in oscRevisions }
                val boostLogs = when {
                    boostFiles == req.files -> parsedLogs
                    boostFiles.isEmpty() -> null
                    else -> try { read(kfldimxSlope, boostFiles) { _, _ -> } } catch (_: IllegalArgumentException) { null }
                }
                val ilimitRead = withContext(session.dispatchers.io) {
                    val targetFiles = if (boostLogs != null) boostFiles else req.files
                    val ws = session.workspace.state.value
                    readBoostIlimitChannelsWithFiles(
                        platform = session.context.family,
                        files = targetFiles,
                        headers = LogHeaderConfig(me7 = ws.logHeaders, med17 = ws.med17LogHeaders),
                    )
                }
                val runFileKfldimxByRow = withContext(session.dispatchers.io) {
                    val carId = req.source?.workspace?.openCarId
                    val revisions = req.source?.workspace?.revisions.orEmpty().associateBy { it.number }
                    val kfldimxDef = req.kfldimxScaled.first
                    val byRevision = mutableMapOf<Int, Map3d?>()
                    buildList<Map3d?> {
                        for ((file, rowCount) in ilimitRead.rowsPerFile) {
                            val rev = req.logsByRevision[file]
                            val map = if (carId != null && rev != null && rev != UNASSIGNED_REVISION &&
                                revisions[rev]?.hasOpenDefinition != false
                            ) {
                                byRevision.getOrPut(rev) {
                                    session.calibration.findRevisionBin(carId, rev)?.let { bin ->
                                        session.calibration.readTablesFromBin(bin, listOf(kfldimxDef))
                                            .getOrNull()?.firstOrNull()?.second?.let { m ->
                                                if (EcuCalibrationSnapshot.isRpmOnXAxis(m)) Map3d.transpose(m) else m
                                            }
                                    }
                                }
                            } else null
                            repeat(rowCount) { add(map) }
                        }
                    }
                }
                val calSnapshot = session.calibration.state.value
                val ilimitMaps = IlimitMaps.resolve(req.source?.tables ?: calSnapshot.tables)
                val computed = withContext(session.dispatchers.default) {
                    val normalizedValues = parsedLogs.me7FormatValues
                    val boostValues = boostLogs?.me7FormatValues
                    val setup = session.settings.optimizerSettings.value
                    val baseInputs = BoostControlProposal.inputs(
                        values = boostValues ?: normalizedValues,
                        kfldrl = if (context?.activeDuty != null) requireNotNull(context.originals).kfldrl.second
                            else req.kfldrlPair.second,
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
                    val maxFileRequestMbar = FileBoostRequest.maxRelativeMbar(
                        platform = session.context.family,
                        tables = req.source?.tables ?: calSnapshot.tables,
                        selectedMaps = session.calibration.selectedMapAssignments(),
                        hack5120 = req.carIs5120,
                        pressureUnit = baseInputs.pressureUnit,
                    )
                    val inputs = baseInputs.copy(
                        sweepLogs = sweepGroups,
                        ilimitMaps = ilimitMaps,
                        ilimitChannels = ilimitRead.channels,
                        runFileKfldimxByRow = runFileKfldimxByRow,
                        maxFileRequestMbar = maxFileRequestMbar,
                    )
                    val drlWorking = inputs.kfldrl
                    val imxWorking = inputs.kfldimx
                    val rawProposal = BoostControlProposal.propose(inputs)
                    val result = if (boostLogs == null) {
                        rawProposal.copy(
                            proposesKfldrl = false,
                            proposesKfldimx = false,
                            kfldrl = drlWorking,
                            kfldimx = imxWorking,
                            kfldrlNote = "Logs driven on an oscillation run cannot feed KFLDRL.",
                            kfldimxNote = "Logs driven on an oscillation run cannot feed KFLDIMX."
                        )
                    } else rawProposal
                    val pidOpt = boostValues?.let {
                        optimizePidGains(
                            values = it,
                            q0 = req.q0Map?.let { m -> PidGainMap(m, req.q0MaxEncodable) },
                            q1 = req.q1Map?.let { m -> PidGainMap(m, req.q1MaxEncodable) },
                            q2 = req.q2Map?.let { m -> PidGainMap(m, req.q2MaxEncodable) },
                            kfldrl = drlWorking,
                            kfldimx = imxWorking,
                            platform = session.context.family,
                            ilimitMaps = ilimitMaps,
                            ilimitChannels = ilimitRead.channels,
                            runFileKfldimxByRow = runFileKfldimxByRow,
                            pressureUnit = baseInputs.pressureUnit,
                            dutyStepPct = Hack5120Mode.linearSlope(req.kfldimxScaled.first.zAxis) ?: 0.005,
                            minThrottleAngle = setup.minThrottleAngle,
                        )
                    }
                    val faultAnalysis = if (_uiState.value.faultMaps.hasAny) {
                        UnderboostFault.analyze(
                            values = normalizedValues,
                            maps = _uiState.value.faultMaps,
                            gateway = session.binWriter,
                            edldrpOverrideHpa = _uiState.value.edldrpText?.let(UnderboostFault::parseScalar),
                            minThrottleAngle = setup.minThrottleAngle
                        )
                    } else null
                    listOf(
                        result,
                        pidOpt,
                        BoostTracking.perRpm(normalizedValues, result.measured.nonLinearOutput.yAxis, setup.minThrottleAngle),
                        faultAnalysis,
                        normalizedValues
                    )
                }
                ensureActive()

                var readAgain = false
                synchronized(stateLock) {
                    if (req.runId != loadRun.get()) return@synchronized
                    val result = computed[0] as BoostControlProposal.Proposal
                    val pidOpt = computed[1] as PidGainOptimizer.PidOptimizationResult?
                    @Suppress("UNCHECKED_CAST")
                    val tracking = computed[2] as List<BoostTracking.Row>
                    val faultAnalysis = computed[3] as UnderboostFault.Analysis?
                    @Suppress("UNCHECKED_CAST")
                    val parsedValues = computed[4] as Map<Me7LogFileContract.Header, List<Double>>
                    lastParsedValues = parsedValues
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
                        val updated = refreshFaultPlan(
                            prev.withSweepContext(context).copy(
                                chosenDuty = prev.chosenDuty.takeIf {
                                    result.sweepCurve?.sweep()?.let { s -> s.reach to s.highestLogged } == chosenAtSweep
                                },
                                skippedNote = parsedLogs.skippedNote,
                                logDirName = parsedLogs.skippedNote ?: prev.logDirName,
                                proposal = result,
                                tracking = tracking,
                                logDiagnostics = result.measured.logDiagnostics,
                                pidOptimization = pidOpt.takeUnless { choiceChanged },
                                faultAnalysis = faultAnalysis,
                                logReadingFollowsAxis = readingFollowsAxis,
                                showProgress = false
                            )
                        )
                        clearStaleNothingToWriteRefusal(updated)
                    }
                    val now = _uiState.value
                    val current = now.nonLinearMap
                    val pair = now.kfldimxPair
                    if (current != null && pair != null && (choiceChanged || now.measuredBaselineEdits.isNotEmpty())) {
                        val chosen = now.kfldimxConflicts.getOrNull(now.kfldimxAxisChoice - 1)
                        recomputeFromNonLinearLocked(
                            current.withTypedBaseline(now.measuredBaselineEdits), scaledKfldimx(pair, chosen),
                            keepWriteOutcome = true
                        )
                    }
                }
                if (readAgain) maybeTriggerLogLoad()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (req.runId != loadRun.get()) return@launch
                val context = req.source?.let { source ->
                    try {
                        withContext(session.dispatchers.io) {
                            SweepRead(source).context(logRevisions = req.logsByRevision.values.toSet())
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        null
                    }
                }
                synchronized(stateLock) {
                    if (req.runId != loadRun.get()) return@synchronized
                    lastParsedValues = null
                    _uiState.update { prev ->
                        val next = if (context != null) prev.withSweepContext(context)
                        else prev.copy(fixedDutyLoading = false)
                        next.copy(
                            consistencyWarning = null,
                            skippedNote = null,
                            logDirName = "Error: ${e.message}",
                            showProgress = false
                        )
                    }
                }
            }
        }
    }

    private fun LdrpidUiState.withSweepContext(context: FixedDutyContext?): LdrpidUiState {
        val latest = lastWrittenRun?.takeIf { run ->
            run.first == context?.revision &&
                context?.current?.kfldrl?.let { (def, map) ->
                    val expected = storedAtOrBelow(def.zAxis, run.second.toDouble()) { session.binWriter.storedValue(def.zAxis, it) }
                    FixedDutyRun.heldDuty(map)?.let { held -> kotlin.math.abs(held - expected) < 0.1 } == true
                } == true
        }
        val next = copy(fixedDuty = context, fixedDutyLoading = false, lastWrittenRun = latest)
        return if (next.view in next.views) next else next.copy(view = BoostControlView.LINEARIZATION)
    }

    private fun Map3d.withTypedBaseline(edits: Map<Double, Double>): Map3d {
        val zero = xAxis.indexOfFirst { kotlin.math.abs(it) < 0.01 }
        if (zero < 0 || edits.isEmpty()) return this
        return Map3d(this).also { measured ->
            for ((row, rpm) in yAxis.withIndex()) {
                edits[rpm]?.let { measured.zAxis[row][zero] = it * 0.0145038 }
            }
        }
    }

    private fun recomputeFromNonLinearLocked(
        editedNonLinear: Map3d,
        kfldimxDef: Pair<TableDefinition, Map3d>?,
        keepWriteOutcome: Boolean = false
    ) {
        val state = _uiState.value
        val kfldrlDef = state.kfldrlPair ?: return
        kfldimxDef ?: return
        val proposal = state.proposal ?: return
        val drlSource = state.fixedDuty?.takeIf { it.activeDuty != null }?.originals?.kfldrl?.second ?: kfldrlDef.second
        val drlRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(drlSource)
        val imxRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfldimxDef.second)
        val imxPressureAxis = if (imxRpmOnX) kfldimxDef.first.yAxis else kfldimxDef.first.xAxis
        val result = BoostControlProposal.repropose(
            previous = proposal,
            edited = editedNonLinear,
            kfldrl = if (drlRpmOnX) Map3d.transpose(drlSource) else drlSource,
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
        val zero = editedNonLinear.xAxis.indexOfFirst { kotlin.math.abs(it) < 0.01 }
        val baselineChanges = if (zero < 0) emptyMap() else buildMap {
            for (row in editedNonLinear.yAxis.indices) {
                val now = editedNonLinear.zAxis[row][zero]
                val prev = proposal.measured.nonLinearOutput.zAxis[row][zero]
                if (now.isFinite() && (!prev.isFinite() || now != prev)) {
                    put(editedNonLinear.yAxis[row], now / 0.0145038)
                }
            }
        }
        _uiState.update { prev ->
            clearStaleNothingToWriteRefusal(
                // A recomputed table replaces what was typed over the one before.
                prev.copy(
                    proposal = result,
                    measuredBaselineEdits = prev.measuredBaselineEdits + baselineChanges,
                    editedKfldrl = if (prev.linearizes) null else prev.editedKfldrl,
                    editedKfldimx = if (prev.linearizes) null else prev.editedKfldimx,
                    writeOutcome = prev.writeOutcome.takeIf { keepWriteOutcome }
                )
            )
        }
    }

    private fun clearDerivedState(state: LdrpidUiState, keepTableEdits: Boolean = false): LdrpidUiState = state.copy(
        proposal = null,
        fixedDuty = null,
        editedKfldrl = state.editedKfldrl.takeIf { keepTableEdits },
        editedKfldimx = state.editedKfldimx.takeIf { keepTableEdits },
        tracking = emptyList(),
        logDiagnostics = emptyList(),
        pidOptimization = null,
        faultAnalysis = null,
        faultWritePlan = if (state.faultMaps.hasAny) {
            UnderboostFault.planWrite(
                maps = state.faultMaps,
                analysis = null,
                editedNdldrapu = state.editedNdldrapu,
                tdldraText = state.tdldraText,
                edldrpText = state.edldrpText,
                sdldrlText = state.sdldrlText,
                gateway = session.binWriter,
                binFile = null
            )
        } else UnderboostFault.WritePlan.Unchanged,
        logReadingFollowsAxis = false,
        consistencyWarning = null,
        skippedNote = null,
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
