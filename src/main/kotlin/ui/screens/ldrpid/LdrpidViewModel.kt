package ui.screens.ldrpid

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.ldrpid.LdrpidCalculator
import domain.model.ldrpid.kfldimxAxisConflicts
import domain.model.ldrpid.scaledKfldimx
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.PidGainOptimizer
import domain.model.optimizer.PullSegmenter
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal const val LDRPID_NOTHING_TO_WRITE =
    "no RPM row of these logs can be linearized. A row needs at least two measured duty cells, " +
        "with boost rising from each to the next."

/** Prepared confirmation dialog payload for writing KFLDRL or KFLDIMX. */
sealed interface LdrpidPendingWrite {
    val title: String
    val message: String

    data class Kfldrl(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val map: Map3d
    ) : LdrpidPendingWrite

    data class Kfldimx(
        override val title: String,
        override val message: String,
        val axisWarnings: List<String>,
        /** KFLDIMX and, when the logs move its load axis, the other maps on that axis, resampled. */
        val plan: SharedAxisWritePlan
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
    val selectedTab: Int = 0,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val kfldrlPair: Pair<TableDefinition, Map3d>? = null,
    val kfldimxPair: Pair<TableDefinition, Map3d>? = null,
    val kfldrq0Pair: Pair<TableDefinition, Map3d>? = null,
    val kfldrq1Pair: Pair<TableDefinition, Map3d>? = null,
    val kfldrq2Pair: Pair<TableDefinition, Map3d>? = null,
    val kfldimxConflicts: List<KfldimxAxisConflict> = emptyList(),
    val kfldimxAxisChoice: Int = 0,
    val writeBlockReason: String? = null,
    // Options
    val allowExpandKfldimxAxis: Boolean = false,
    val filterSpoolTransients: Boolean = false,
    val wastegateSpringPsiText: String = "",
    // Derived calculation outputs
    val nonLinearMap: Map3d? = null,
    val linearMap: Map3d? = null,
    val kfldrlMap: Map3d? = null,
    val kfldimxMap: Map3d? = null,
    val kfldimxXAxis: Array<Array<Double>>? = null,
    val nonLinearSampleCounts: Array<IntArray>? = null,
    val kfldrlSampleCounts: Array<IntArray>? = null,
    val kfldimxSampleCounts: Array<IntArray>? = null,
    val logDiagnostics: List<LdrpidCalculator.LogDiagnosticRow> = emptyList(),
    val pidOptimization: PidGainOptimizer.PidOptimizationResult? = null,
    val rowOutcomes: List<LdrpidCalculator.RowOutcome> = emptyList(),
    val setpointLine: String? = null,
    val consistencyWarning: String? = null,
    val logDirName: String = "No Directory Selected",
    val showProgress: Boolean = false,
    val progressValue: Int = 0,
    val progressMax: Int = 1,
    // Write & dialog state
    val writeKfldrlOutcome: BinWriteOutcome? = null,
    val writeKfldimxOutcome: BinWriteOutcome? = null,
    val pendingWrite: LdrpidPendingWrite? = null
) {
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
    val nothingToWrite: Boolean get() = rowOutcomes.isNotEmpty() && rowOutcomes.all { it.isKept }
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
    val keptRows: List<Pair<String, String>> get() = buildKeptRowNotes(nonLinearMap, rowOutcomes)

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
 * Presentation ViewModel for LDRPID boost-control linearization (KFLDRL / KFLDIMX) and
 * closed-loop PID diagnostics — scoped to [CarSession].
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

    private var lastKfldrlPair: Pair<TableDefinition, Map3d>? = null
    private var lastKfldimxPair: Pair<TableDefinition, Map3d>? = null
    private var initializedPairs = false

    private var activeLogSignature: String? = null
    private var activeLogFiles: List<File> = emptyList()
    private var activeLogLabel: String = "No Directory Selected"
    private var activeHasLogs: Boolean = false
    private var lastLoadTriggerKey: String? = null

    private val _uiState: MutableStateFlow<LdrpidUiState>
    val uiState: StateFlow<LdrpidUiState>

    init {
        val initialCal = computeCalibrationSnapshotLocked()
        _uiState = MutableStateFlow(applyCalibrationSnapshot(LdrpidUiState(), initialCal))
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                onCalibrationChanged()
            }
        }
    }

    fun selectTab(tab: Int) {
        _uiState.update { it.copy(selectedTab = tab.coerceIn(0, 3)) }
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
        synchronized(stateLock) {
            _uiState.update { it.copy(kfldimxAxisChoice = choice) }
            val state = _uiState.value
            val current = state.nonLinearMap ?: return
            val pair = state.kfldimxPair ?: return
            val chosen = state.kfldimxConflicts.getOrNull(choice - 1)
            recomputeFromNonLinearLocked(current, scaledKfldimx(pair, chosen))
        }
    }

    fun exportToOptimizer() {
        val s = _uiState.value
        s.kfldrlMap?.let { raw ->
            val out = if (s.kfldrlPair != null && domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(s.kfldrlPair.second)) {
                Map3d.transpose(raw)
            } else raw
            session.sharedAxes.exportLdrpidKfldrl(out)
        }
        s.kfldimxMap?.let { raw ->
            val out = if (s.kfldimxPair != null && domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(s.kfldimxPair.second)) {
                Map3d.transpose(raw)
            } else raw
            session.sharedAxes.exportLdrpidKfldimx(out)
        }
    }

    fun writePidGainsBatch(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome {
        _uiState.value.writeBlockReason?.let { return BinWriteOutcome.Error(it) }
        return session.binWriter.writeBatchToDraft(writes)
    }

    // ── Write Actions ─────────────────────────────────────────────────────

    fun requestWriteKfldrl(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        state.writeBlockReason?.let { reason ->
            _uiState.update { it.copy(writeKfldrlOutcome = BinWriteOutcome.Error(reason)) }
            return
        }
        if (state.nothingToWrite) {
            _uiState.update { it.copy(writeKfldrlOutcome = BinWriteOutcome.Error(LDRPID_NOTHING_TO_WRITE)) }
            return
        }
        val def = state.kfldrlPair?.first ?: return
        val rawMap = state.kfldrlMap ?: return
        val map = if (domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(state.kfldrlPair.second)) {
            Map3d.transpose(rawMap)
        } else rawMap
        _uiState.update {
            it.copy(
                pendingWrite = LdrpidPendingWrite.Kfldrl(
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
            _uiState.update { it.copy(writeKfldimxOutcome = BinWriteOutcome.Error(LDRPID_NOTHING_TO_WRITE)) }
            return
        }
        val scaledPair = state.kfldimxScaled ?: return
        val def = scaledPair.first
        val rawMap = state.kfldimxMap ?: return
        val map = if (domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(scaledPair.second)) {
            Map3d.transpose(rawMap)
        } else rawMap
        val warnings = state.kfldimxConflicts.mapIndexed { index, conflict ->
            conflict.writeWarning(writesOther = state.kfldimxAxisChoice == index + 1)
        }
        val cal = session.calibration.state.value
        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = cal.definitionsInBin,
            tables = cal.tables,
            binFile = cal.binFile,
            primary = def to map,
            currentPrimary = scaledPair.second,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        )
        _uiState.update {
            it.copy(
                pendingWrite = LdrpidPendingWrite.Kfldimx(
                    title = writeTarget.writeQuestion("KFLDIMX"),
                    message = "Are you sure you want to write KFLDIMX to the binary?",
                    axisWarnings = warnings,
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
                val outcome = session.binWriter.writeToDraft(pending.definition, pending.map)
                _uiState.update { it.copy(writeKfldrlOutcome = outcome) }
                outcome
            }
            is LdrpidPendingWrite.Kfldimx -> {
                val outcome = try {
                    session.binWriter.writeBatchToDraft(pending.plan.buildBatch())
                } catch (e: Exception) {
                    BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
                }
                _uiState.update { it.copy(writeKfldimxOutcome = outcome) }
                outcome
            }
        }
    }

    fun clearKfldrlSuccessOutcome() {
        _uiState.update {
            if (it.writeKfldrlOutcome is BinWriteOutcome.Success) it.copy(writeKfldrlOutcome = null) else it
        }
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
        val pairsChanged: Boolean
    )

    private fun onCalibrationChanged() {
        synchronized(stateLock) {
            val snap = computeCalibrationSnapshotLocked()
            if (snap.pairsChanged) {
                loadRun.incrementAndGet()
                loadJob?.cancel()
            }
            _uiState.update { prev -> applyCalibrationSnapshot(prev, snap) }
        }
        maybeTriggerLogLoad()
    }

    private fun computeCalibrationSnapshotLocked(): CalibrationSnapshot {
        val cal = session.calibration.state.value
        val kfldrlPair = session.calibration.findMap(CalibrationMapSlot.KFLDRL)
        val kfldimxPair = session.calibration.findMap(CalibrationMapSlot.KFLDIMX)
        val kfldrq0Pair = session.calibration.findMap(CalibrationMapSlot.KFLDRQ0)
        val kfldrq1Pair = session.calibration.findMap(CalibrationMapSlot.KFLDRQ1)
        val kfldrq2Pair = session.calibration.findMap(CalibrationMapSlot.KFLDRQ2)

        val pairsChanged = initializedPairs && (kfldrlPair != lastKfldrlPair || kfldimxPair != lastKfldimxPair)
        initializedPairs = true
        lastKfldrlPair = kfldrlPair
        lastKfldimxPair = kfldimxPair

        val conflicts = kfldimxPair?.let { kfldimxAxisConflicts(cal.tables, it) } ?: emptyList()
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
            pairsChanged = pairsChanged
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
            writeBlockReason = snap.writeBlockReason
        )
        if (snap.pairsChanged) {
            next = clearDerivedState(next).copy(kfldimxAxisChoice = 0)
        }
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
                state.parsedSpringPsi?.toString() ?: "auto"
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

            val runId = loadRun.incrementAndGet()
            val chosenAxis = state.kfldimxChosen
            val derivedChoice = state.kfldimxAxisChoice
            val kfldrlPair = state.kfldrlPair!!
            val kfldimxPair = state.kfldimxPair!!
            val kfldimxDef = scaledKfldimx(kfldimxPair, chosenAxis)

            _uiState.update {
                clearStaleNothingToWriteRefusal(
                    clearDerivedState(it).copy(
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
                q0Map = state.kfldrq0Pair?.second,
                q1Map = state.kfldrq1Pair?.second,
                q2Map = state.kfldrq2Pair?.second,
                q0MaxEncodable = state.kfldrq0Pair?.first?.let { session.binWriter.encodableRange(it.zAxis)?.endInclusive },
                q1MaxEncodable = state.kfldrq1Pair?.first?.let { session.binWriter.encodableRange(it.zAxis)?.endInclusive },
                q2MaxEncodable = state.kfldrq2Pair?.first?.let { session.binWriter.encodableRange(it.zAxis)?.endInclusive },
                parsedSpringPsi = state.parsedSpringPsi,
                filterSpoolTransients = state.filterSpoolTransients,
                allowExpandKfldimxAxis = state.allowExpandKfldimxAxis,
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
        val q0Map: Map3d?,
        val q1Map: Map3d?,
        val q2Map: Map3d?,
        val q0MaxEncodable: Double?,
        val q1MaxEncodable: Double?,
        val q2MaxEncodable: Double?,
        val parsedSpringPsi: Double?,
        val filterSpoolTransients: Boolean,
        val allowExpandKfldimxAxis: Boolean,
        val carIs5120: Boolean
    )

    private fun launchLogLoad(req: LoadRequest) {
        loadJob = viewModelScope.launch {
            try {
                val imxRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(req.kfldimxScaled.second)
                val drlRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(req.kfldrlPair.second)
                val imxPressureAxis = if (imxRpmOnX) req.kfldimxScaled.first.yAxis else req.kfldimxScaled.first.xAxis
                val kfldimxSlope = Hack5120Mode.linearSlope(imxPressureAxis)
                val parsedLogs = session.logs.parseLdrpidLogs(
                    ecuModule = session.ecuModule,
                    files = req.files,
                    label = req.label,
                    emptyMessage = null,
                    kfldimxXSlope = kfldimxSlope,
                    carIs5120 = req.carIs5120
                ) { value, max ->
                    if (req.runId == loadRun.get()) {
                        _uiState.update { it.copy(progressValue = value, progressMax = max) }
                    }
                }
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
                    val maxEncX = imxPressureAxis?.let { session.binWriter.encodableRange(it)?.endInclusive }
                    val drlWorking = if (drlRpmOnX) Map3d.transpose(req.kfldrlPair.second) else req.kfldrlPair.second
                    val imxWorking = if (imxRpmOnX) Map3d.transpose(req.kfldimxScaled.second) else req.kfldimxScaled.second
                    val result = LdrpidCalculator.calculateWithCounts(
                        normalizedValues,
                        drlWorking,
                        imxWorking,
                        storedLoad = { v ->
                            if (imxPressureAxis != null && imxPressureAxis.address != 0 && imxPressureAxis.sizeBits > 0) {
                                runCatching { session.binWriter.storedValue(imxPressureAxis, v) }
                                    .getOrNull()?.takeIf { it.isFinite() } ?: v
                            } else v
                        },
                        wastegateSpringPsi = req.parsedSpringPsi,
                        filterTransients = req.filterSpoolTransients,
                        allowExpandPastNative = req.allowExpandKfldimxAxis,
                        maxEncodableX = maxEncX
                    )
                    fun pidNorm(map: Map3d?): ecu.api.EcuMapCatalog.NormalizedPidMap {
                        if (map == null) return ecu.api.EcuMapCatalog.NormalizedPidMap(null, null)
                        val tr = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(map)
                        return ecu.api.EcuMapCatalog.NormalizedPidMap(
                            pair = null,
                            forAnalysis = if (tr) Map3d.transpose(map) else map,
                            writeDenormalize = { sug -> if (tr) Map3d.transpose(sug) else sug },
                            transposed = tr
                        )
                    }
                    val q0Norm = pidNorm(req.q0Map)
                    val q1Norm = pidNorm(req.q1Map)
                    val q2Norm = pidNorm(req.q2Map)
                    val pidOpt = computePidOptimization(
                        normalizedValues = normalizedValues,
                        q0Map = q0Norm.forAnalysis,
                        q1Map = q1Norm.forAnalysis,
                        q2Map = q2Norm.forAnalysis,
                        q0MaxEncodable = req.q0MaxEncodable,
                        q1MaxEncodable = req.q1MaxEncodable,
                        q2MaxEncodable = req.q2MaxEncodable,
                        kfldrlMap = drlWorking,
                        kfldimxMap = imxWorking
                    )?.let { rawPid ->
                        rawPid.copy(
                            suggestedKfldrq0 = rawPid.suggestedKfldrq0?.let(q0Norm.writeDenormalize),
                            suggestedKfldrq1 = rawPid.suggestedKfldrq1?.let(q1Norm.writeDenormalize),
                            suggestedKfldrq2 = rawPid.suggestedKfldrq2?.let(q2Norm.writeDenormalize),
                            kfldrq0Delta = rawPid.kfldrq0Delta?.let(q0Norm::denormalizeDelta),
                            kfldrq1Delta = rawPid.kfldrq1Delta?.let(q1Norm::denormalizeDelta),
                            kfldrq2Delta = rawPid.kfldrq2Delta?.let(q2Norm::denormalizeDelta),
                        )
                    }
                    result to pidOpt
                }
                ensureActive()

                synchronized(stateLock) {
                    if (req.runId != loadRun.get()) return@synchronized
                    val (result, pidOpt) = computed
                    _uiState.update { prev ->
                        val updated = prev.copy(
                            logDirName = parsedLogs.skippedNote ?: prev.logDirName,
                            nonLinearMap = result.nonLinearOutput,
                            linearMap = result.linearOutput,
                            kfldrlMap = result.kfldrl,
                            kfldimxMap = result.kfldimx,
                            kfldimxXAxis = arrayOf(result.kfldimx.xAxis),
                            nonLinearSampleCounts = result.nonLinearSampleCounts,
                            kfldrlSampleCounts = result.kfldrlSampleCounts,
                            kfldimxSampleCounts = result.kfldimxSampleCounts,
                            logDiagnostics = result.logDiagnostics,
                            pidOptimization = pidOpt,
                            rowOutcomes = result.rowOutcomes,
                            showProgress = false
                        )
                        clearStaleNothingToWriteRefusal(updated)
                    }
                    val now = _uiState.value
                    if (now.kfldimxAxisChoice != req.derivedChoice) {
                        val current = now.nonLinearMap
                        val pair = now.kfldimxPair
                        if (current != null && pair != null) {
                            val chosen = now.kfldimxConflicts.getOrNull(now.kfldimxAxisChoice - 1)
                            recomputeFromNonLinearLocked(current, scaledKfldimx(pair, chosen))
                        }
                    }
                }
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
        val prevNonLinear = state.nonLinearMap ?: return
        val counts = state.nonLinearSampleCounts ?: return
        val drlRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(kfldrlDef.second)
        val imxRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(kfldimxDef.second)
        val imxPressureAxis = if (imxRpmOnX) kfldimxDef.first.yAxis else kfldimxDef.first.xAxis
        val maxEncX = imxPressureAxis?.let { session.binWriter.encodableRange(it)?.endInclusive }
        val drlWorking = if (drlRpmOnX) Map3d.transpose(kfldrlDef.second) else kfldrlDef.second
        val imxWorking = if (imxRpmOnX) Map3d.transpose(kfldimxDef.second) else kfldimxDef.second
        val result = LdrpidCalculator.recompute(
            previous = prevNonLinear,
            edited = editedNonLinear,
            counts = counts,
            kfldrlMap = drlWorking,
            kfldimxMap = imxWorking,
            storedLoad = { storedLoad(kfldimxDef.first, imxRpmOnX, it) },
            wastegateSpringPsi = state.parsedSpringPsi,
            allowExpandPastNative = state.allowExpandKfldimxAxis,
            maxEncodableX = maxEncX
        )
        _uiState.update { prev ->
            clearStaleNothingToWriteRefusal(
                prev.copy(
                    nonLinearMap = result.nonLinearOutput,
                    linearMap = result.linearOutput,
                    kfldrlMap = result.kfldrl,
                    kfldimxMap = result.kfldimx,
                    kfldimxXAxis = arrayOf(result.kfldimx.xAxis),
                    kfldrlSampleCounts = result.kfldrlSampleCounts,
                    kfldimxSampleCounts = result.kfldimxSampleCounts,
                    rowOutcomes = result.rowOutcomes
                )
            )
        }
    }

    private fun computePidOptimization(
        normalizedValues: Map<Me7LogFileContract.Header, List<Double>>,
        q0Map: Map3d?,
        q1Map: Map3d?,
        q2Map: Map3d?,
        q0MaxEncodable: Double?,
        q1MaxEncodable: Double?,
        q2MaxEncodable: Double?,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d
    ): PidGainOptimizer.PidOptimizationResult? {
        if (q0Map == null && q1Map == null && q2Map == null) return null
        return runCatching {
            val rpms = normalizedValues[Me7LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
            val wdk = normalizedValues[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
            val act = normalizedValues[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
            val req = normalizedValues[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER].orEmpty()
            val baro = normalizedValues[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
            val wgdc = normalizedValues[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER].orEmpty()
            val times = normalizedValues[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
            val count = listOf(rpms.size, wdk.size, act.size, req.size, baro.size, wgdc.size).minOrNull() ?: 0
            val wot = buildList {
                for (i in 0 until count) {
                    val r = rpms[i]; val t = wdk[i]; val a = act[i]; val q = req[i]; val b = baro[i]; val w = wgdc[i]
                    if (!r.isFinite() || !t.isFinite() || !a.isFinite() || !q.isFinite() || !b.isFinite() || !w.isFinite()) continue
                    if (t < 80.0 || r < 1000.0 || q <= 0.0 || a <= 0.0) continue
                    add(
                        OptimizerCalculator.WotLogEntry(
                            rpm = r,
                            requestedLoad = 100.0,
                            actualLoad = 100.0,
                            requestedMap = q,
                            actualMap = a,
                            barometricPressure = b,
                            wgdc = w,
                            throttleAngle = t,
                            timestampSec = times.getOrNull(i)?.takeIf { it.isFinite() }
                        )
                    )
                }
            }
            val pulls = PullSegmenter.segmentPulls(wot)
            val pullLists = pulls.mapNotNull { p ->
                if (p.sampleCount >= 5) wot.subList(p.startIdx, (p.endIdx + 1).coerceAtMost(wot.size))
                else null
            }.ifEmpty { if (wot.size >= 5) listOf(wot) else emptyList() }
            PidGainOptimizer.optimize(
                pulls = pullLists,
                kfldrq0 = q0Map,
                kfldrq1 = q1Map,
                kfldrq2 = q2Map,
                kfldrl = kfldrlMap,
                kfldimx = kfldimxMap,
                platform = session.context.family,
                maxEncodableQ0 = q0MaxEncodable,
                maxEncodableQ1 = q1MaxEncodable,
                maxEncodableQ2 = q2MaxEncodable
            )
        }.getOrNull()
    }

    private fun clearDerivedState(state: LdrpidUiState): LdrpidUiState = state.copy(
        nonLinearMap = null,
        linearMap = null,
        kfldrlMap = null,
        kfldimxMap = null,
        kfldimxXAxis = null,
        nonLinearSampleCounts = null,
        kfldrlSampleCounts = null,
        kfldimxSampleCounts = null,
        logDiagnostics = emptyList(),
        pidOptimization = null,
        rowOutcomes = emptyList(),
        consistencyWarning = null,
        setpointLine = null,
        showProgress = false
    )

    private fun clearStaleNothingToWriteRefusal(state: LdrpidUiState): LdrpidUiState {
        if (state.nothingToWrite) return state
        val refusal = BinWriteOutcome.Error(LDRPID_NOTHING_TO_WRITE)
        return state.copy(
            writeKfldrlOutcome = if (state.writeKfldrlOutcome == refusal) null else state.writeKfldrlOutcome,
            writeKfldimxOutcome = if (state.writeKfldimxOutcome == refusal) null else state.writeKfldimxOutcome
        )
    }
}
