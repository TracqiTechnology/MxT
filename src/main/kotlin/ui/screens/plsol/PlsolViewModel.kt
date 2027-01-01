package ui.screens.plsol

import domain.model.simulator.plant.EngineLogSample
import domain.model.optimizer.KfurlSolver
import domain.model.plsol.Airflow
import domain.model.plsol.Horsepower
import domain.model.plsol.LoggedWotRpmPoint
import domain.model.plsol.Plsol
import domain.model.plsol.PlsolRpmCalculator
import domain.model.plsol.RpmBoostRequestCurve
import domain.model.boostrequest.CurveProposal
import domain.model.boostrequest.Ds1LimitCalculator
import domain.model.displacement.DisplacementCalculation
import domain.model.load.EngineLoad
import domain.port.PlsolSettings
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor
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
import kotlinx.coroutines.withContext
import data.project.draft.WriteTarget
import ui.components.BinWriteStatus
import ui.components.MapCellCommit
import ui.components.parseDecimalOrNull
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Where the MED17 `pbrints_w` in use came from. `SAVED` is a non-default value kept from an
 * earlier entry or log while the current log has none; `MISSING` is the default (0), so nothing
 * at all is in the curve.
 */
enum class PbrintsSource { LOGGED, TYPED, SAVED, MISSING }

/** Pills of the Boost Request screen (`BoostRequest`, `Med17BoostRequest` artboards). */
enum class BoostRequestPill(val label: String) {
    REQUEST("Request"),
    AIRFLOW("Airflow"),
    HORSEPOWER("Horsepower");

    companion object {
        fun fromIndex(index: Int): BoostRequestPill = entries.getOrElse(index) { REQUEST }
    }
}

/**
 * Per-open-car session state for Boost Request (`CarScopeOwner`-scoped) so step switches within
 * an open car keep a hand-entered `pbrints_w` (including `0`, #314), unit choice, target load,
 * and active curve selection without leaking across cars.
 */
class PlsolSessionState {
    var pbrintsTypedInSession: Boolean = false
    var typedPbrintsText: String? = null
    var targetLoadText: String = "190"
    var showMbar: Boolean = false
    var selectedRequestSource: String? = null
    var kfurlEditedByUser: Boolean = false
    val request = BoostRequestEdits()
}

/** Layer-mapped log header diagnostics so presentation code never references `Med17LogParser`. */
data class PlsolLogDiagnostics(
    val matchedCount: Int,
    val missingHeaders: List<String>,
    val totalRows: Int
)

data class PlsolChartData(
    val absolutePoints: List<Pair<Double, Double>> = emptyList(),
    val relativePoints: List<Pair<Double, Double>> = emptyList(),
    val absolutePointsMbar: List<Pair<Double, Double>> = emptyList(),
    val relativePointsMbar: List<Pair<Double, Double>> = emptyList(),
    val airflowPoints: List<Pair<Double, Double>> = emptyList(),
    val horsepowerPoints: List<Pair<Double, Double>> = emptyList()
)

/**
 * Immutable UI state rendered by [PlsolScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `PlsolPreferences`, `ProfileManager`, `EcuPlatformPreference`, or `EcuModules`.
 */
data class PlsolUiState(
    val barometricPressure: String = "1013.0",
    val intakeAirTemp: String = "20.0",
    val kfurl: String = "0.1037",
    val pbrints: String = PlsolSettings.DEFAULT_PBRINTS_HPA.toString(),
    val pbrintsSource: PbrintsSource = PbrintsSource.MISSING,
    val displacement: String = "2.7",
    val maxRpm: String = "6000",
    val targetLoad: String = "190",
    val targetBoostMbarAbs: Double? = null,
    val usesAdaptiveVe: Boolean = false,
    val plsolCopy: EcuWorkflowDescriptor.PlsolCopy,
    val hack5120: Boolean = false,
    val showMbar: Boolean = false,
    val hasLogs: Boolean = false,
    val chartData: PlsolChartData = PlsolChartData(),
    val rpmCurves: Map<String, RpmBoostRequestCurve> = emptyMap(),
    val activeRequestSource: String = BY_LOAD_SOURCE,
    val loggedPoints: List<Pair<Double, Double>> = emptyList(),
    val loggedPointsMbar: List<Pair<Double, Double>> = emptyList(),
    val loggedWotRpmPoints: List<LoggedWotRpmPoint> = emptyList(),
    /** MED17: the logs' full-pedal rows with a pressure before the throttle, of every map switch. */
    val fullPedalRows: List<EngineLogSample> = emptyList(),
    /** Those of the map switch shown, over engine speed, as the boost limit's chart plots them; null without any. */
    val loggedLimit: RpmBoostRequestCurve? = null,
    val progressValue: Int = 0,
    val progressMax: Int = 1,
    val showProgress: Boolean = false,
    val logDirName: String = "No Directory Selected",
    val logProblem: String? = null,
    val skippedNote: String? = null,
    val parseDiagnostics: PlsolLogDiagnostics? = null,
    val kfurlEditedByUser: Boolean = false,
    /** What the page would write; null on a family whose limits it does not write. */
    val request: BoostRequestWrite? = null,
    /** The request's curves as the file holds them, to draw beside [rpmCurves]. */
    val fileCurves: Map<String, RpmBoostRequestCurve> = emptyMap(),
    val pendingWrite: PendingBoostWrite? = null,
    val writeStatus: BinWriteStatus = BinWriteStatus.Idle,
) {
    val activeRpmCurve: RpmBoostRequestCurve?
        get() = if (usesAdaptiveVe) null else rpmCurves[activeRequestSource]

    val pbrintsNoteText: String?
        get() = if (usesAdaptiveVe && pbrintsSource != PbrintsSource.LOGGED) {
            PlsolUiMapper.pbrintsNote(pbrintsSource, pbrints, hasLogs)
        } else null

    companion object {
        const val BY_LOAD_SOURCE = "By load"

        /** The curve of a MED17 boost limit among the request curves. */
        const val LIMIT_REQUEST = "Request"
    }
}

/**
 * Pure domain-to-UI physics and copy helpers for [PlsolViewModel].
 */
object PlsolUiMapper {

    /** The source of a `pbrints_w` that is not in the current log: the default means none was ever given. */
    fun unloggedPbrintsSource(pbrints: Double): PbrintsSource =
        if (pbrints == PlsolSettings.DEFAULT_PBRINTS_HPA) PbrintsSource.MISSING else PbrintsSource.SAVED

    /**
     * The note under the `pbrints_w` field and above the MED17 Boost Request chart when the value did not come
     * from the log. `psrs_w = rlsol / fupsrls_w + pbrints_w` (MED17 FR BGRLSOL Bild PSRS), so a missing
     * `pbrints_w` lowers the whole curve by its value; on stock 404E that is about 340 hPa at WOT.
     *
     * When [hasLogs] is false, the copy never mentions "this log" or "from the log" (#314).
     */
    fun pbrintsNote(source: PbrintsSource, pbrints: String, hasLogs: Boolean = true): String {
        val used = pbrints.parseDecimalOrNull() ?: PlsolSettings.DEFAULT_PBRINTS_HPA
        return when (source) {
            PbrintsSource.TYPED -> "pbrints_w entered by hand: using $used hPa"
            PbrintsSource.SAVED -> if (hasLogs) {
                "pbrints_w is not in this log: using the saved $used hPa"
            } else {
                "Using saved pbrints_w: $used hPa"
            }
            else -> if (hasLogs) {
                "pbrints_w is missing from the log: using $used hPa, so the curve reads low by about pbrints_w " +
                    "(around 340 hPa at WOT on stock 404E). Log pbrints_w or enter it."
            } else {
                "Using $used hPa for pbrints_w, so the curve reads low by about pbrints_w " +
                    "(around 340 hPa at WOT on stock 404E). Load a log with pbrints_w or enter it."
            }
        }
    }

    fun computeTargetBoostMbarAbs(
        targetLoad: String,
        barometricPressure: String,
        intakeAirTemp: String,
        kfurl: String,
        pbrints: String,
        usesAdaptiveVe: Boolean,
        fallback: PlsolSettings,
    ): Double? {
        val loadVal = targetLoad.parseDecimalOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val pu = barometricPressure.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: fallback.barometricPressure
        val tans = intakeAirTemp.parseDecimalOrNull()?.takeIf { it > -273.0 } ?: fallback.intakeAirTemperature
        val kfurlVal = kfurl.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: fallback.kfurl
        val pbrintsVal = pbrints.parseDecimalOrNull() ?: fallback.pbrints
        return if (usesAdaptiveVe) {
            Plsol.psrs(loadVal, kfurlVal, pbrintsVal)
        } else {
            Plsol.pssol(pu, pu, tans, 96.0, kfurlVal, loadVal)
        }.takeIf { it.isFinite() }
    }

    fun computeChartData(
        barometricPressure: String,
        intakeAirTemp: String,
        kfurl: String,
        pbrints: String,
        displacement: String,
        maxRpm: String,
        usesAdaptiveVe: Boolean,
        fallback: PlsolSettings
    ): PlsolChartData {
        val pu = barometricPressure.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: fallback.barometricPressure
        val tans = intakeAirTemp.parseDecimalOrNull()?.takeIf { it > -273.0 } ?: fallback.intakeAirTemperature
        val kfurlVal = kfurl.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: fallback.kfurl
        val pbrintsVal = pbrints.parseDecimalOrNull() ?: fallback.pbrints
        val dispVal = displacement.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: fallback.displacement
        val rpmVal = maxRpm.toIntOrNull()?.takeIf { it > 0 } ?: fallback.rpm

        // Adaptive VE (MED17): psrs_w = rlsol / fupsrls_w + pbrints_w.
        // Static VE (ME7/MED9): KFURL slope, scaled by ftbr, with pirg and fpbrkds.
        val plsol = if (usesAdaptiveVe) Plsol.med17(kfurlVal, pbrintsVal)
        else Plsol(pu, tans, kfurlVal)

        val absolutePointsPsi = plsol.points.map { p -> Pair(p.x, p.y * 0.0145038) }
        val relativePointsPsi = plsol.points.map { p -> Pair(p.x, (p.y - pu) * 0.0145038) }
        val absolutePointsMbar = plsol.points.map { p -> Pair(p.x, p.y) }
        val relativePointsMbar = plsol.points.map { p -> Pair(p.x, p.y - pu) }

        val airflow = Airflow(plsol.points, dispVal, rpmVal)
        val airflowPoints = airflow.points.map { p -> Pair(p.x, p.y) }

        val horsepower = Horsepower(airflow.points)
        val horsepowerPoints = horsepower.points.map { p -> Pair(p.x, p.y) }

        return PlsolChartData(
            absolutePoints = absolutePointsPsi,
            relativePoints = relativePointsPsi,
            absolutePointsMbar = absolutePointsMbar,
            relativePointsMbar = relativePointsMbar,
            airflowPoints = airflowPoints,
            horsepowerPoints = horsepowerPoints
        )
    }
}

/**
 * Presentation ViewModel for Boost Request (`PLSOL`) pressure/load, RPM boost request, airflow,
 * and horsepower estimation with async WOT log overlay — scoped to [CarSession].
 */
class PlsolViewModel(
    private val session: CarSession,
    private val sessionState: PlsolSessionState = PlsolSessionState(),
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val usesAdaptiveVe = session.ecuModule.physics.usesAdaptiveVeModel
    private val plsolCopy = session.ecuModule.workflow.plsolCopy
    private val hack5120 = session.context.hack5120

    private val loadGeneration = AtomicLong(0L)
    private var loadJob: Job? = null
    private var lastProfileVersion: Int = session.settings.profileVersion.value
    private val editor = BoostRequestEditor(session, sessionState.request) { lastProfileVersion }

    private val _uiState: MutableStateFlow<PlsolUiState>
    val uiState: StateFlow<PlsolUiState>

    init {
        val initialPrefs = session.settings.loadPlsolSettings()
        val initialState = stateFromSettings(
            prefs = initialPrefs,
            base = PlsolUiState(
                usesAdaptiveVe = usesAdaptiveVe,
                plsolCopy = plsolCopy,
                hack5120 = hack5120,
                showMbar = if (usesAdaptiveVe) true else sessionState.showMbar,
                targetLoad = sessionState.targetLoadText,
            )
        )
        _uiState = MutableStateFlow(initialState)
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { ver ->
                if (ver != lastProfileVersion) {
                    lastProfileVersion = ver
                    sessionState.pbrintsTypedInSession = false
                    sessionState.typedPbrintsText = null
                    val prefs = session.settings.loadPlsolSettings()
                    _uiState.update { current -> stateFromSettings(prefs, current) }
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                val fallback = session.settings.plsolSettings.value
                _uiState.update { current -> recomputeChart(current, fallback) }
            }
        }
    }

    // ── Boost request entries and write ───────────────────────────────────

    fun enterBoost(cells: List<MapCellCommit>) = entered {
        val state = _uiState.value
        state.request?.load?.let { editor.enterBoost(cells, state.showMbar, it) }
    }

    fun enterLoad(cells: List<MapCellCommit>) =
        entered { _uiState.value.request?.load?.let { editor.enterLoad(cells, it) } }

    fun enterKnockLoad(cells: List<MapCellCommit>) =
        entered { _uiState.value.request?.load?.let { editor.enterKnockLoad(cells, it) } }

    fun enterCeiling(cells: List<MapCellCommit>) =
        entered { _uiState.value.request?.load?.let { editor.enterCeiling(cells, it) } }

    fun enterSwitchBoost(cells: List<MapCellCommit>) =
        entered { _uiState.value.request?.ds1?.let { editor.enterSwitchBoost(cells, it) } }

    fun enterBoostFill(text: String) = entered { editor.enterBoostFill(text) }

    fun enterCeilingPressure(text: String) = entered { editor.enterCeilingPressure(text) }
    fun selectMapSwitch(mapSwitch: Int) = entered { sessionState.request.mapSwitch = mapSwitch }
    fun setAllMapSwitches(all: Boolean) = entered { sessionState.request.allSwitches = all }
    fun resetRequest(table: BoostRequestTable) = entered { editor.reset(table) }

    private fun entered(change: () -> Unit) {
        change()
        val fallback = session.settings.plsolSettings.value
        _uiState.update {
            recomputeChart(it.copy(pendingWrite = null, writeStatus = BinWriteStatus.Idle), fallback)
        }
    }

    fun bandTitle(write: BoostRequestWrite): String = editor.bandTitle(write)
    fun writeName(write: BoostRequestWrite): String = editor.titleOf(write)

    fun requestWrite(target: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val write = _uiState.value.request ?: return
        val (pending, status) = editor.confirmation(write, target)
        _uiState.update { it.copy(pendingWrite = pending, writeStatus = status) }
    }

    fun dismissWrite() = _uiState.update { it.copy(pendingWrite = null) }

    /** Writes the confirmed batch once, after working it out again from the file as it is now. */
    fun confirmWrite() {
        var taken: PendingBoostWrite? = null
        _uiState.update {
            taken = it.pendingWrite
            it.copy(pendingWrite = null)
        }
        val pending = taken ?: return
        val status = editor.write(pending, editor.evaluate(_uiState.value))
        val fallback = session.settings.plsolSettings.value
        _uiState.update { recomputeChart(it.copy(writeStatus = status), fallback) }
    }

    fun setShowMbar(showMbar: Boolean) {
        if (usesAdaptiveVe) return
        sessionState.showMbar = showMbar
        _uiState.update { it.copy(showMbar = showMbar) }
    }

    fun selectRequestSource(source: String) {
        sessionState.selectedRequestSource = source
        _uiState.update { state ->
            val resolved = resolveActiveRequestSource(state.rpmCurves, source)
            state.copy(activeRequestSource = resolved)
        }
    }

    fun updateTargetLoad(value: String) {
        sessionState.targetLoadText = value
        val fallback = session.settings.plsolSettings.value
        _uiState.update { state ->
            recomputeChart(state.copy(targetLoad = value), fallback)
        }
    }

    fun updateBarometricPressure(value: String) {
        val currentPrefs = session.settings.plsolSettings.value
        val parsed = value.parseDecimalOrNull()?.takeIf { it > 0.0 }
        val nextPrefs = if (parsed != null) {
            currentPrefs.copy(barometricPressure = parsed).also { session.settings.savePlsolSettings(it) }
        } else currentPrefs
        _uiState.update { state ->
            recomputeChart(state.copy(barometricPressure = value), nextPrefs)
        }
    }

    fun updateIntakeAirTemp(value: String) {
        val currentPrefs = session.settings.plsolSettings.value
        val parsed = value.parseDecimalOrNull()?.takeIf { it > -273.0 }
        val nextPrefs = if (parsed != null) {
            currentPrefs.copy(intakeAirTemperature = parsed).also { session.settings.savePlsolSettings(it) }
        } else currentPrefs
        _uiState.update { state ->
            recomputeChart(state.copy(intakeAirTemp = value), nextPrefs)
        }
    }

    fun updateKfurl(value: String) {
        sessionState.kfurlEditedByUser = true
        val currentPrefs = session.settings.plsolSettings.value
        val parsed = value.parseDecimalOrNull()?.takeIf { it > 0.0 }
        val nextPrefs = if (parsed != null) {
            currentPrefs.copy(kfurl = parsed).also { session.settings.savePlsolSettings(it) }
        } else currentPrefs
        _uiState.update { state ->
            recomputeChart(state.copy(kfurl = value), nextPrefs)
        }
    }

    fun updatePbrints(value: String) {
        sessionState.pbrintsTypedInSession = true
        sessionState.typedPbrintsText = value
        val currentPrefs = session.settings.plsolSettings.value
        val parsed = value.parseDecimalOrNull()
        val nextPrefs = if (parsed != null) {
            currentPrefs.copy(pbrints = parsed, typedPbrints = parsed).also { session.settings.savePlsolSettings(it) }
        } else currentPrefs
        _uiState.update { state ->
            recomputeChart(
                state.copy(pbrints = value, pbrintsSource = PbrintsSource.TYPED),
                nextPrefs
            )
        }
    }

    fun updateDisplacement(value: String) {
        val currentPrefs = session.settings.plsolSettings.value
        val parsed = value.parseDecimalOrNull()?.takeIf { it > 0.0 }
        val nextPrefs = if (parsed != null) {
            // The file's injector constants are still for the displacement it had: keep it before it is replaced.
            DisplacementCalculation.rememberBeforeChange(
                session.calibration.state.value, session.settings, parsed, session.binWriter
            )
            currentPrefs.copy(displacement = parsed).also { session.settings.savePlsolSettings(it) }
        } else currentPrefs
        _uiState.update { state ->
            recomputeChart(state.copy(displacement = value), nextPrefs)
        }
    }

    fun updateMaxRpm(value: String) {
        val currentPrefs = session.settings.plsolSettings.value
        val parsed = value.toIntOrNull()?.takeIf { it > 0 }
        val nextPrefs = if (parsed != null) {
            currentPrefs.copy(rpm = parsed).also { session.settings.savePlsolSettings(it) }
        } else currentPrefs
        _uiState.update { state ->
            recomputeChart(state.copy(maxRpm = value), nextPrefs)
        }
    }

    fun clearLogs() {
        loadGeneration.incrementAndGet()
        loadJob?.cancel()
        loadJob = null
        updateLogs {
            it.copy(
                hasLogs = false,
                loggedPoints = emptyList(),
                loggedPointsMbar = emptyList(),
                loggedWotRpmPoints = emptyList(),
                fullPedalRows = emptyList(),
                logProblem = null,
                skippedNote = null,
                parseDiagnostics = null,
                logDirName = "No Directory Selected",
                showProgress = false
            )
        }
    }

    /** A change to the loaded logs; what the page shows of them is worked out again. */
    private fun updateLogs(change: (PlsolUiState) -> PlsolUiState) {
        val fallback = session.settings.plsolSettings.value
        _uiState.update { recomputeChart(change(it), fallback) }
    }

    /** Reads [files] and overlays their WOT points while auto-filling observed baro/IAT/KFURL/pbrints. */
    fun loadLogFiles(files: List<File>, label: String) {
        val runId = loadGeneration.incrementAndGet()
        loadJob?.cancel()
        // Clear stale WOT points immediately so an earlier log never lingers during load or refusal (#303).
        updateLogs {
            it.copy(
                logDirName = label,
                logProblem = null,
                skippedNote = null,
                hasLogs = false,
                loggedPoints = emptyList(),
                loggedPointsMbar = emptyList(),
                loggedWotRpmPoints = emptyList(),
                fullPedalRows = emptyList(),
                showProgress = true,
                progressValue = 0
            )
        }
        loadJob = viewModelScope.launch {
            var fullPedal = emptyList<EngineLogSample>()
            try {
                // The limit chart reads by signal: a log the load parser below refuses still has its points.
                if (usesAdaptiveVe && files.isNotEmpty()) {
                    fullPedal = fullPedalRows(files)
                }
                if (runId != loadGeneration.get()) return@launch

                val parsed = session.logs.parsePlsolLogs(
                    ecuModule = session.ecuModule,
                    files = files,
                    label = label,
                    hack5120 = session.workspace::hack5120Of
                ) { value, max ->
                    if (runId == loadGeneration.get()) {
                        _uiState.update { it.copy(progressValue = value, progressMax = max) }
                    }
                }
                if (runId != loadGeneration.get()) return@launch

                val rpmPoints = if (!usesAdaptiveVe && parsed.problem == null && files.isNotEmpty()) {
                    val headers = session.workspace.state.value.logHeaders
                    withContext(session.dispatchers.io) {
                        PlsolRpmCalculator.readWotRpmPoints(files, headers, session.workspace::hack5120Of)
                    }
                } else {
                    emptyList()
                }
                if (runId != loadGeneration.get()) return@launch

                val loadValues = parsed.loadValues
                val pressureValues = parsed.pressureValues
                val baroValues = parsed.baroValues
                val throttleValues = parsed.throttleValues
                val fupsrlsValues = parsed.fupsrlsValues
                val pbrintsValues = parsed.pbrintsValues
                val intakeTempValues = parsed.intakeTempValues
                val pressureScale = parsed.pressureScale

                // WOT filter: keep rows where throttle > 90%
                val wotPoints = mutableListOf<Pair<Double, Double>>()
                val wotPointsMbar = mutableListOf<Pair<Double, Double>>()
                val wotLoads = mutableListOf<Double>()
                val wotPressures = mutableListOf<Double>()
                val wotBaros = mutableListOf<Double>()
                val wotFupsrls = mutableListOf<Double>()
                val wotPbrints = mutableListOf<Double>()
                val wotIntakeTemps = mutableListOf<Double>()
                if (parsed.problem == null) {
                    for (i in loadValues.indices) {
                        if (i < throttleValues.size && throttleValues[i].isFinite() && throttleValues[i] > 90.0) {
                            val load = loadValues[i]
                            if (load.isFinite() && i < pressureValues.size && pressureValues[i].isFinite()) {
                                val physPressure = pressureValues[i] * pressureScale
                                val pressurePsi = physPressure * 0.0145038
                                wotPoints.add(Pair(load, pressurePsi))
                                wotPointsMbar.add(Pair(load, physPressure))
                                wotLoads.add(load)
                                wotPressures.add(physPressure)
                            }
                            if (i < baroValues.size && baroValues[i].isFinite()) {
                                wotBaros.add(baroValues[i] * pressureScale)
                            }
                            if (i < fupsrlsValues.size && fupsrlsValues[i].isFinite()) {
                                wotFupsrls.add(fupsrlsValues[i])
                            }
                            if (i < pbrintsValues.size && pbrintsValues[i].isFinite()) {
                                wotPbrints.add(pbrintsValues[i])
                            }
                            if (i < intakeTempValues.size && intakeTempValues[i].isFinite()) {
                                wotIntakeTemps.add(intakeTempValues[i])
                            }
                        }
                    }
                }

                if (runId != loadGeneration.get()) return@launch

                var nextPrefs = session.settings.plsolSettings.value
                var prefsDirty = false

                _uiState.update { prev ->
                    var nextBaro = prev.barometricPressure
                    var nextIat = prev.intakeAirTemp
                    var nextKfurl = prev.kfurl
                    var nextPbrints = prev.pbrints
                    var nextPbrintsSource = prev.pbrintsSource

                    if (wotBaros.isNotEmpty()) {
                        val meanBaro = wotBaros.average()
                        if (meanBaro.isFinite()) {
                            nextBaro = "%.1f".format(Locale.ROOT, meanBaro)
                            nextPrefs = nextPrefs.copy(barometricPressure = nextBaro.toDouble())
                            prefsDirty = true
                        }
                    }

                    if (wotIntakeTemps.isNotEmpty()) {
                        val meanTemp = wotIntakeTemps.average()
                        if (meanTemp.isFinite()) {
                            nextIat = "%.1f".format(Locale.ROOT, meanTemp)
                            nextPrefs = nextPrefs.copy(intakeAirTemperature = nextIat.toDouble())
                            prefsDirty = true
                        }
                    }

                    val logKfurl = if (usesAdaptiveVe && wotFupsrls.isNotEmpty()) {
                        wotFupsrls.average()
                    } else if (!usesAdaptiveVe && wotLoads.isNotEmpty()) {
                        KfurlSolver.solveFromActuals(wotLoads, wotPressures, wotBaros)
                    } else {
                        null
                    }
                    if (logKfurl != null && logKfurl.isFinite() && logKfurl > 0.0) {
                        nextKfurl = "%.4f".format(Locale.ROOT, logKfurl)
                        nextPrefs = nextPrefs.copy(kfurl = nextKfurl.toDouble())
                        prefsDirty = true
                    }

                    val loadedOk = parsed.problem == null && files.isNotEmpty()
                    if (usesAdaptiveVe) {
                        if (wotPbrints.isNotEmpty()) {
                            val meanPbrints = wotPbrints.average()
                            if (meanPbrints.isFinite()) {
                                nextPbrints = "%.1f".format(Locale.ROOT, meanPbrints)
                                nextPrefs = nextPrefs.copy(pbrints = nextPbrints.toDouble(), typedPbrints = null)
                                prefsDirty = true
                                nextPbrintsSource = PbrintsSource.LOGGED
                                sessionState.pbrintsTypedInSession = false
                                sessionState.typedPbrintsText = null
                            }
                        } else if (sessionState.pbrintsTypedInSession ||
                            (nextPrefs.typedPbrints != null && nextPrefs.typedPbrints == nextPrefs.pbrints) ||
                            nextPbrintsSource == PbrintsSource.TYPED
                        ) {
                            nextPbrintsSource = PbrintsSource.TYPED
                        } else {
                            nextPbrintsSource = PlsolUiMapper.unloggedPbrintsSource(
                                nextPbrints.parseDecimalOrNull() ?: PlsolSettings.DEFAULT_PBRINTS_HPA
                            )
                        }
                    }

                    val mappedDiagnostics = parsed.diagnostics?.let { diag ->
                        PlsolLogDiagnostics(
                            matchedCount = diag.matchedHeaders.size,
                            missingHeaders = diag.missingHeaders.toList(),
                            totalRows = diag.totalRows
                        )
                    }
                    val updated = prev.copy(
                        barometricPressure = nextBaro,
                        intakeAirTemp = nextIat,
                        kfurl = nextKfurl,
                        pbrints = nextPbrints,
                        pbrintsSource = nextPbrintsSource,
                        parseDiagnostics = mappedDiagnostics,
                        logProblem = parsed.problem,
                        skippedNote = if (parsed.problem == null) parsed.skippedNote else null,
                        hasLogs = loadedOk,
                        loggedPoints = if (parsed.problem == null) wotPoints else emptyList(),
                        loggedPointsMbar = if (parsed.problem == null) wotPointsMbar else emptyList(),
                        loggedWotRpmPoints = if (parsed.problem == null) rpmPoints else emptyList(),
                        fullPedalRows = fullPedal,
                        showProgress = false
                    )
                    recomputeChart(updated, nextPrefs)
                }

                if (prefsDirty && runId == loadGeneration.get()) {
                    session.settings.savePlsolSettings(nextPrefs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (runId == loadGeneration.get()) {
                    updateLogs {
                        it.copy(
                            hasLogs = false,
                            loggedPoints = emptyList(),
                            loggedPointsMbar = emptyList(),
                            loggedWotRpmPoints = emptyList(),
                            fullPedalRows = fullPedal,
                            logProblem = e.message ?: e::class.simpleName ?: "Failed to read logs",
                            skippedNote = null,
                            showProgress = false
                        )
                    }
                }
            } finally {
                if (runId == loadGeneration.get()) {
                    _uiState.update { it.copy(showProgress = false) }
                }
            }
        }
    }

    /** The full-pedal rows of [files]. A file that cannot be read is left out; the load parser names it. */
    private suspend fun fullPedalRows(files: List<File>): List<EngineLogSample> = files.flatMap { file ->
        try {
            session.logs.loadIntakeTempRows(listOf(file), session.context.family, session.workspace::hack5120Of).map { it.sample }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }.filter { it.isWot && it.actualMapMbar.isFinite() }

    override fun close() {
        loadGeneration.incrementAndGet()
        viewModelScope.cancel()
    }

    private fun stateFromSettings(prefs: PlsolSettings, base: PlsolUiState): PlsolUiState {
        // The typed value stands only while it is still the saved one: a profile may have set another since.
        val typed = sessionState.typedPbrintsText?.parseDecimalOrNull()
        val persistedTyped = prefs.typedPbrints != null && prefs.typedPbrints == prefs.pbrints
        val keepTyped = usesAdaptiveVe && (
            persistedTyped ||
                (sessionState.pbrintsTypedInSession && (typed == null || typed == prefs.pbrints))
            )
        val restoredPbrintsSource = if (keepTyped) {
            PbrintsSource.TYPED
        } else {
            PlsolUiMapper.unloggedPbrintsSource(prefs.pbrints)
        }
        val restoredPbrintsText = prefs.pbrints.toString()
        val next = base.copy(
            barometricPressure = prefs.barometricPressure.toString(),
            intakeAirTemp = prefs.intakeAirTemperature.toString(),
            kfurl = prefs.kfurl.toString(),
            pbrints = restoredPbrintsText,
            pbrintsSource = restoredPbrintsSource,
            displacement = prefs.displacement.toString(),
            maxRpm = prefs.rpm.toString()
        )
        return recomputeChart(next, prefs)
    }

    private fun resolveActiveRequestSource(
        rpmCurves: Map<String, RpmBoostRequestCurve>,
        preferred: String?,
    ): String {
        if (usesAdaptiveVe || rpmCurves.isEmpty()) return PlsolUiState.BY_LOAD_SOURCE
        if (preferred == PlsolUiState.BY_LOAD_SOURCE) return PlsolUiState.BY_LOAD_SOURCE
        if (preferred != null && preferred in rpmCurves) return preferred
        return if ("LDRXN" in rpmCurves) "LDRXN" else rpmCurves.keys.first()
    }

    private fun recomputeChart(state: PlsolUiState, fallback: PlsolSettings): PlsolUiState {
        val pu = state.barometricPressure.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: fallback.barometricPressure
        val tans = state.intakeAirTemp.parseDecimalOrNull()?.takeIf { it > -273.0 } ?: fallback.intakeAirTemperature
        val kfurlVal = state.kfurl.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: fallback.kfurl
        val dispVal = state.displacement.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: fallback.displacement

        val evaluated = state.copy(kfurlEditedByUser = sessionState.kfurlEditedByUser)
        val request = editor.evaluate(evaluated)

        val extracted = if (usesAdaptiveVe) {
            emptyMap()
        } else {
            PlsolRpmCalculator.extractLdrxnCurves(
                tables = session.calibration.state.value.tables,
                baroMbar = pu,
                iatCelsius = tans,
                fallbackKfurl = kfurlVal,
                displacementLiters = dispVal,
                useTableKfurl = !sessionState.kfurlEditedByUser,
            )
        }
        val load = request?.load
        val rpmCurves = LinkedHashMap(extracted)
        val fileCurves = LinkedHashMap<String, RpmBoostRequestCurve>()
        if (load != null) {
            // What the page writes is what it draws: the same KFURL and KFPRG, and the entries in it.
            listOf("LDRXN" to load.proposal.ldrxn, "LDRXNZK" to load.proposal.knock).forEach { (source, proposal) ->
                if (proposal != null) {
                    val baro = load.conditions.baroMbar
                    rpmCurves[source] = curveOf(source, proposal, proposal.values, proposal.boostGaugeMbar, baro, dispVal)
                    fileCurves[source] =
                        curveOf(source, proposal, proposal.curve.values, proposal.fileBoostGaugeMbar, baro, dispVal)
                }
            }
        }
        var loggedLimit: RpmBoostRequestCurve? = null
        request?.ds1?.let { view ->
            // A row without a logged map switch counts for every switch; a stock file has no switches to go by.
            val rows = state.fullPedalRows
                .filter { view.file.stock || it.mapSwitch < 0 || it.mapSwitch == view.mapSwitch }
            if (rows.isNotEmpty()) {
                loggedLimit = limitCurve(view, rows.map { it.rpm }, rows.map { it.actualMapMbar }, dispVal)
            }
            val shown = view.proposal.fuels.first()
            shown.boost?.let { table ->
                rpmCurves[PlsolUiState.LIMIT_REQUEST] = limitCurve(view, table.rpm, shown.requestMbar, dispVal)
                fileCurves[PlsolUiState.LIMIT_REQUEST] = limitCurve(view, table.rpm, shown.fileMbar, dispVal)
            }
        }
        val activeSource = resolveActiveRequestSource(rpmCurves, sessionState.selectedRequestSource)
        return state.copy(
            chartData = PlsolUiMapper.computeChartData(
                barometricPressure = state.barometricPressure,
                intakeAirTemp = state.intakeAirTemp,
                kfurl = state.kfurl,
                pbrints = state.pbrints,
                displacement = state.displacement,
                maxRpm = state.maxRpm,
                usesAdaptiveVe = state.usesAdaptiveVe,
                fallback = fallback
            ),
            rpmCurves = rpmCurves,
            fileCurves = fileCurves,
            loggedLimit = loggedLimit,
            request = request,
            kfurlEditedByUser = sessionState.kfurlEditedByUser,
            activeRequestSource = activeSource,
            targetBoostMbarAbs = PlsolUiMapper.computeTargetBoostMbarAbs(
                targetLoad = state.targetLoad,
                barometricPressure = state.barometricPressure,
                intakeAirTemp = state.intakeAirTemp,
                kfurl = state.kfurl,
                pbrints = state.pbrints,
                usesAdaptiveVe = state.usesAdaptiveVe,
                fallback = fallback,
            ),
        )
    }

    /** A MED17 boost limit's sea-level boost over engine speed, with the airflow and power its load makes. */
    private fun limitCurve(
        view: Ds1RequestView,
        rpm: List<Double>,
        absoluteMbar: List<Double>,
        displacement: Double,
    ): RpmBoostRequestCurve {
        val loads = absoluteMbar.map { view.conditions.loadAt(it) ?: Double.NaN }
        val airflow = rpm.indices.map { EngineLoad.getAirflow(loads[it] * 0.01, rpm[it], displacement) }
        return RpmBoostRequestCurve(
            sourceName = PlsolUiState.LIMIT_REQUEST,
            rpmAxis = rpm,
            loadPct = loads,
            requestedAbsoluteMbar = absoluteMbar,
            requestedBaroMbar = Ds1LimitCalculator.SEA_LEVEL_MBAR,
            requestedAirflowGs = airflow,
            requestedHorsepower = airflow.map { it / 0.75 },
        )
    }

    private fun curveOf(
        source: String,
        proposal: CurveProposal,
        loads: List<Double>,
        boostGaugeMbar: List<Double>,
        baroMbar: Double,
        displacement: Double,
    ): RpmBoostRequestCurve {
        val rpm = proposal.curve.rpm
        val airflow = rpm.indices.map { EngineLoad.getAirflow(loads[it] * 0.01, rpm[it], displacement) }
        return RpmBoostRequestCurve(
            sourceName = source,
            rpmAxis = rpm,
            loadPct = loads,
            requestedAbsoluteMbar = boostGaugeMbar.map { it + baroMbar },
            requestedBaroMbar = baroMbar,
            requestedAirflowGs = airflow,
            requestedHorsepower = airflow.map { it / 0.75 },
        )
    }
}
