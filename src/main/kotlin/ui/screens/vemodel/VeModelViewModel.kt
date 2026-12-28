package ui.screens.vemodel

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.KfprgSolver
import domain.model.optimizer.KfurlSelection
import domain.model.optimizer.KfurlSolver
import domain.model.optimizer.OptimizerCalculator
import domain.model.simulator.Me7Simulator
import domain.model.platform.CalibrationPlatformService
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
import ui.components.writeQuestion
import java.io.Closeable
import ui.screens.signalchain.StepWrite
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.ceil

/** Views exposed by `Air Model -> VE Model`. */
enum class VeModelView(val label: String) {
    MEASURED("Measured"),
    KFURL("KFURL"),
    KFPRG("KFPRG"),
    KFPBRK("KFPBRK")
}

/** One RPM row of the `Measured` manifold-pressure sample heatmap. */
data class VeHeatmapRow(
    val rpm: Int,
    val cellCounts: List<Int>,
    val totalSamples: Int
)

/** Chart series for the selected RPM slice on `Measured` (`% load` vs `hPa in the manifold`). */
data class VeLoadCurveData(
    val rpm: Int,
    val measuredPoints: List<Pair<Double, Double>>,
    val inFileLine: List<Pair<Double, Double>>,
    val fittedLine: List<Pair<Double, Double>>,
    val maxPressureHpa: Double,
    val maxLoadPct: Double
)

/** Confirmation dialog payload for an atomic VE Model batch write. */
data class VeModelPendingWrite(
    val target: WriteTarget,
    val title: String,
    val message: String,
    val mapNames: List<String>,
    val batch: List<Pair<TableDefinition, Map3d>>
)

/** Immutable UI state rendered by [VeModelScreen]. */
data class VeModelUiState(
    val selectedView: VeModelView = VeModelView.MEASURED,
    val binLoaded: Boolean = false,
    val hack5120: Boolean = false,
    val currentRevLabel: String? = null,
    val hasLogs: Boolean = false,
    val logsLoading: Boolean = false,
    val logError: String? = null,
    val wotSampleCount: Int = 0,
    val pressureBinsHpa: List<Int> = DEFAULT_PRESSURE_BINS,
    val heatmapRows: List<VeHeatmapRow> = emptyList(),
    val selectedRpm: Int = 4000,
    val loadCurve: VeLoadCurveData? = null,
    // Map resolutions
    val kfurlSelection: KfurlSelection<Pair<TableDefinition, Map3d>> = KfurlSelection.NoneDefined,
    val kfprgSelection: KfurlSelection<Pair<TableDefinition, Map3d>> = KfurlSelection.NoneDefined,
    val kfpbrkPair: Pair<TableDefinition, Map3d>? = null,
    // Solver-calculated maps and user hand-edits
    val kfurlCalculated: Map3d? = null,
    val kfurlEdited: Map3d? = null,
    val kfprgCalculated: Map3d? = null,
    val kfprgEdited: Map3d? = null,
    val kfpbrkCalculated: Map3d? = null,
    val kfpbrkEdited: Map3d? = null,
    // Refusals
    val kfurlRefusal: String? = null,
    val kfprgRefusal: String? = null,
    val kfpbrkRefusal: String? = null,
    // Changed-maps-only write batch
    val writeBatch: List<Pair<String, Pair<TableDefinition, Map3d>>> = emptyList(),
    val writeBandWhat: String = "3 maps",
    val writeBandReason: String? = null,
    /** [writeBandReason] without what only the KFPRG view says: what Signal Chain goes by, whatever view was last open. */
    val handoffReason: String? = null,
    /** Why a map was left out of a write that goes ahead without it, each reason once. */
    val leftOut: List<String> = emptyList(),
    val writeOutcome: BinWriteOutcome? = null,
    val pendingWrite: VeModelPendingWrite? = null
) {
    val kfurlOriginal: Map3d? get() = kfurlSelection.table?.second
    val kfprgOriginal: Map3d? get() = kfprgSelection.table?.second
    val kfpbrkOriginal: Map3d? get() = kfpbrkPair?.second

    val activeKfurl: Map3d? get() = kfurlEdited ?: kfurlCalculated
    val activeKfprg: Map3d? get() = kfprgEdited ?: kfprgCalculated
    val activeKfpbrk: Map3d? get() = kfpbrkEdited ?: kfpbrkCalculated

    val hasKfurlEdits: Boolean get() = kfurlEdited != null
    val hasKfprgEdits: Boolean get() = kfprgEdited != null
    val hasKfpbrkEdits: Boolean get() = kfpbrkEdited != null

    companion object {
        val DEFAULT_PRESSURE_BINS = (200..2400 step 200).toList()
        val DEFAULT_RPM_ROWS = listOf(
            1000, 1250, 1500, 1750, 2000, 2250, 2500, 2750, 3000,
            3500, 4000, 4500, 5000, 5500, 6000, 6500
        )
    }
}

/** Which maps were written into which file from which logs, and as what, for as long as the car is open. */
class VeModelWrites {
    private val maps = mutableMapOf<Pair<String?, File?>, Map<String, Map3d>>()

    @Synchronized
    fun add(logs: String?, bin: File?, written: Map<String, Map3d>) {
        maps[logs to bin] = of(logs, bin) + written
    }

    @Synchronized
    fun of(logs: String?, bin: File?): Map<String, Map3d> = maps[logs to bin].orEmpty()
}

/**
 * Presentation ViewModel for `Air Model -> VE Model` (ME7 and MED9), scoped to [CarSession].
 *
 * Unifies `KFURL` solving and map building with [AlphaNDiagnostic] via [KfurlSolver.solveFromMeasuredPressure]
 * and [KfurlSolver.buildSuggestedMap], builds `KFPRG` maps via [KfprgSolver.fitFromMeasuredPressure] and
 * [KfprgSolver.buildSuggestedMap] with `0–400 hPa` search-limit refusal (`#300`, `#315`, `#221`), suggests
 * `KFPBRK` for what is left after the `KFURL` and `KFPRG` of the write, via
 * [OptimizerCalculator.suggestKfpbrkDelta] on [Me7Simulator] results (from measured pressure alone when the logs
 * lack `pssol_w`), and writes only changed maps in one atomic `writeBatchToDraft` call.
 */
class VeModelViewModel(
    private val session: CarSession,
    private val writes: VeModelWrites = VeModelWrites()
) : Closeable {

    companion object {
        const val KFURL_TWICE_REASON = "KFURL is defined twice — select one in Setup"
        const val KFPRG_TWICE_REASON = "KFPRG is defined twice — select one in Setup"
        const val MIN_SAMPLES = 20
        /** A KFPBRK row whose correction is within this share of the file's is the fits' noise, and stays. */
        private const val KFPBRK_NOISE = 0.02
        const val WRITTEN_REASON = "Written from these logs. Log the car again for a further correction"
        const val KFPRG_LIMIT_REASON = "KFPRG fit ended at the 0–400 hPa search limit"

        fun kfprgBelowZeroReason(rpm: Double): String =
            "KFPRG would be below 0 hPa at ${rpm.toInt()} rpm: the file's cam-row offset is larger than the fit"
    }

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val stateLock = Any()

    // Tool-log inputs
    private var activeLogSignature: String? = null
    private var activeLogFiles: List<File> = emptyList()
    private var activeLogLabel: String? = null
    private var activeHasLogs: Boolean = false

    // Async parsed log snapshot
    private data class ParsedVeSamples(
        val allSamples: List<KfurlSolver.MeasuredPressureSample>,
        val error: String?,
        /** The logs hold half the pressure (a 5120 sensor), whatever the car's setting says. */
        val from5120: Boolean = false
    )

    /** What the fits make of one set of logs and maps: kept, so a click on the page does not search again. */
    private data class Fits(
        val kfurlRefusal: String?,
        val kfprgRefusal: String?,
        val kfpbrkRefusal: String?,
        val kfurlCalculated: Map3d?,
        val kfprgCalculated: Map3d?,
        val kfurl: KfurlSolver.SolverResult?,
        val kfprg: KfprgSolver.SolverResult?
    )

    private var fitsKey: List<Any?>? = null
    private var fits: Fits? = null
    private var kfpbrkKey: List<Any?>? = null
    private var kfpbrkFit: Map3d? = null

    private var lastLoadedKey: String? = null
    private var parsedKey: String? = null
    private var parsedSamples: ParsedVeSamples? = null
    private var logJob: Job? = null
    private val logGen = AtomicLong(0L)

    // Preserve user RPM choice and clear stale hand-edits on map-source changes
    private var userPickedRpm: Boolean = false
    private var lastEditResetKey: String? = null

    private val _uiState: MutableStateFlow<VeModelUiState>
    val uiState: StateFlow<VeModelUiState>

    init {
        _uiState = MutableStateFlow(projectStateLocked(VeModelUiState(hack5120 = session.settings.hack5120.value)))
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { rebuildAndRefresh() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect { rebuildAndRefresh() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.plsolSettings.collect { rebuildAndRefresh() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { rebuildAndRefresh() }
        }
    }

    fun selectView(view: VeModelView) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                projectStateLocked(prev.copy(selectedView = view))
            }
        }
    }

    fun selectRpm(rpm: Int) {
        synchronized(stateLock) {
            userPickedRpm = true
            _uiState.update { prev ->
                projectStateLocked(prev.copy(selectedRpm = rpm))
            }
        }
    }

    fun editKfurl(map: Map3d) = updateEditedMap(VeModelView.KFURL, map)
    fun editKfprg(map: Map3d) = updateEditedMap(VeModelView.KFPRG, map)
    fun editKfpbrk(map: Map3d) = updateEditedMap(VeModelView.KFPBRK, map)

    fun resetKfurlEdits() = clearEditedMap(VeModelView.KFURL)
    fun resetKfprgEdits() = clearEditedMap(VeModelView.KFPRG)
    fun resetKfpbrkEdits() = clearEditedMap(VeModelView.KFPBRK)

    fun onToolLogsChanged(
        signature: String?,
        files: List<File>,
        label: String?,
        hasLogs: Boolean
    ) {
        synchronized(stateLock) {
            activeLogSignature = signature
            activeLogFiles = files
            activeLogLabel = label
            activeHasLogs = hasLogs && files.isNotEmpty()
        }
        rebuildAndRefresh()
    }

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        if (state.writeBatch.isEmpty() || state.writeBandReason != null) return
        val names = state.writeBatch.map { it.first }
        val batch = state.writeBatch.map { it.second }
        _uiState.update {
            it.copy(
                pendingWrite = VeModelPendingWrite(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(state.writeBandWhat),
                    message = "Write ${names.joinToString(", ")} to the draft BIN?",
                    mapNames = names,
                    batch = batch
                )
            )
        }
    }

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }
        val outcome = session.binWriter.writeBatchToDraft(pending.batch, asked = pending.target)
        recordWrite(outcome, synchronized(stateLock) { parsedKey }, pending.mapNames, pending.batch)
        return outcome
    }

    private fun recordWrite(
        outcome: BinWriteOutcome,
        logs: String?,
        names: List<String>,
        batch: List<Pair<TableDefinition, Map3d>>,
    ) = synchronized(stateLock) {
        if (outcome is BinWriteOutcome.Success) {
            writes.add(logs, session.calibration.state.value.binFile, names.zip(batch.map { it.second }).toMap())
        }
        _uiState.update { projectStateLocked(it.copy(writeOutcome = outcome)) }
    }

    /** What [requestWrite] would ask about and [confirmWrite] would write, for Signal Chain. */
    fun stepWrite(): StepWrite {
        val state = _uiState.value
        if (state.writeBatch.isEmpty()) return StepWrite.Nothing(state.handoffReason)
        state.handoffReason?.let { return StepWrite.Refused(it) }
        val names = state.writeBatch.map { it.first }
        val batch = state.writeBatch.map { it.second }
        val key = synchronized(stateLock) { parsedKey }
        return StepWrite.Ready(names, batch) { outcome -> recordWrite(outcome, key, names, batch) }
    }

    fun clearSuccessOutcome() {
        _uiState.update {
            if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it
        }
    }

    override fun close() {
        logGen.incrementAndGet()
        logJob?.cancel()
        viewModelScope.cancel()
    }

    // ── Editing Helpers ───────────────────────────────────────────────────

    private fun updateEditedMap(view: VeModelView, updated: Map3d) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                val next = when (view) {
                    VeModelView.KFURL -> {
                        val orig = prev.kfurlOriginal ?: return@update prev
                        prev.copy(kfurlEdited = Map3d(orig.xAxis.copyOf(), orig.yAxis.copyOf(), updated.zAxis))
                    }
                    VeModelView.KFPRG -> {
                        val orig = prev.kfprgOriginal ?: return@update prev
                        prev.copy(kfprgEdited = Map3d(orig.xAxis.copyOf(), orig.yAxis.copyOf(), updated.zAxis))
                    }
                    VeModelView.KFPBRK -> {
                        val orig = prev.kfpbrkOriginal ?: return@update prev
                        prev.copy(kfpbrkEdited = Map3d(orig.xAxis.copyOf(), orig.yAxis.copyOf(), updated.zAxis))
                    }
                    VeModelView.MEASURED -> prev
                }
                projectStateLocked(next)
            }
        }
    }

    private fun clearEditedMap(view: VeModelView) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                val next = when (view) {
                    VeModelView.KFURL -> prev.copy(kfurlEdited = null)
                    VeModelView.KFPRG -> prev.copy(kfprgEdited = null)
                    VeModelView.KFPBRK -> prev.copy(kfpbrkEdited = null)
                    VeModelView.MEASURED -> prev
                }
                projectStateLocked(next)
            }
        }
    }

    // ── Async Log Ingestion & Projection ──────────────────────────────────

    private fun rebuildAndRefresh() {
        var launch: Triple<String, List<File>, String>? = null
        synchronized(stateLock) {
            val profileVer = session.settings.profileVersion.value
            val key = if (!activeHasLogs || activeLogSignature == null) {
                null
            } else {
                "$activeLogSignature|$profileVer|${session.settings.plsolSettings.value.displacement}"
            }

            if (key != lastLoadedKey) {
                lastLoadedKey = key
                logJob?.cancel()
                if (key == null) {
                    logGen.incrementAndGet()
                    parsedSamples = null
                    parsedKey = null
                } else {
                    launch = Triple(key, activeLogFiles.toList(), activeLogLabel ?: "logs")
                }
            }
            _uiState.update { prev -> projectStateLocked(prev) }
        }

        launch?.let { (key, files, label) -> startLogLoad(key, files, label) }
    }

    private fun startLogLoad(key: String, files: List<File>, label: String) {
        val gen = logGen.incrementAndGet()
        val displacement = session.settings.plsolSettings.value.displacement
        val supports5120 = session.ecuModule.workflow.capabilities.has5120Hack

        logJob = viewModelScope.launch {
            val result = try {
                parseVeSamples(files, label, displacement, supports5120)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ParsedVeSamples(emptyList(), e.message ?: e.javaClass.simpleName)
            }
            ensureActive()
            synchronized(stateLock) {
                if (gen != logGen.get()) return@synchronized
                parsedSamples = result
                parsedKey = key
                _uiState.update { prev -> projectStateLocked(prev) }
            }
        }
    }

    private suspend fun parseVeSamples(
        files: List<File>,
        label: String,
        displacement: Double,
        supports5120: Boolean
    ): ParsedVeSamples {
        val opt = try {
            session.logs.parseOptimizerLogs(session.ecuModule, files, label, minThrottleAngle = 5.0)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

        val optValues = opt?.me7FormatValues.orEmpty()
        val optSamples = extractPressureSamples(
            logData = optValues,
            displacement = displacement,
            unhalve5120 = false // Me7StyleLogAdapter already un-halved pressures
        )
        if (optSamples.isNotEmpty()) {
            return ParsedVeSamples(optSamples, error = null, from5120 = opt?.normalizedFrom5120 == true)
        }

        // Fallback for Alpha-N / non-setpoint logs (e.g., pvdks_w + pus_w + rl_w without pssol_w/ldtvm)
        val alphaData = try {
            session.logs.parseAlphaNLogs(files)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }
        val alphaSamples = extractPressureSamples(
            logData = alphaData,
            displacement = displacement,
            unhalve5120 = supports5120
        )
        if (alphaSamples.isNotEmpty()) {
            val halved = supports5120 && is5120Baro(alphaData[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER].orEmpty())
            return ParsedVeSamples(alphaSamples, error = null, from5120 = halved)
        }

        val reason = opt?.fatalError
            ?: "Could not analyze $label: logs must include nmot, mshfm_w, msdk_w, pvdks_w, pus_w and rl_w."
        return ParsedVeSamples(emptyList(), error = reason)
    }

    /** A barometric pressure around half of sea level is a 5120 sensor's halved signal, not an altitude. */
    private fun is5120Baro(values: List<Double>): Boolean {
        val finite = values.filter { it.isFinite() && it > 0.0 }.sorted()
        return finite.isNotEmpty() && finite[finite.size / 2] in 350.0..560.0
    }

    private fun extractPressureSamples(
        logData: Map<Me7LogFileContract.Header, List<Double>>,
        displacement: Double,
        unhalve5120: Boolean
    ): List<KfurlSolver.MeasuredPressureSample> {
        val rpms = logData[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return emptyList()
        val pvdksValues = logData[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: return emptyList()
        val pusValues = logData[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: return emptyList()
        if (rpms.isEmpty() || pvdksValues.size != rpms.size || pusValues.size != rpms.size) return emptyList()

        val rlValues = logData[Me7LogFileContract.Header.ENGINE_LOAD_HEADER]
        val hasRl = rlValues != null && rlValues.size == rpms.size
        val mshfmValues = logData[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER]
        val hasMshfm = mshfmValues != null && mshfmValues.size == rpms.size
        if (!hasRl && !hasMshfm) return emptyList()

        val throttleValues = logData[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]
        val setpoints = logData[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER]?.takeIf { it.size == rpms.size }
        val tansValues = logData[Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER]
        val hasTans = tansValues != null && tansValues.size == rpms.size

        val baroScale = if (unhalve5120 && is5120Baro(pusValues)) 2.0 else 1.0

        val finiteRlMax = if (hasRl) rlValues!!.filter { it.isFinite() }.maxOrNull() else null
        val rlScale = if (finiteRlMax != null && finiteRlMax < 3.0) 100.0 else 1.0

        val maxMshfm = if (hasMshfm) mshfmValues!!.filter { it.isFinite() }.maxOrNull() ?: 0.0 else 0.0
        val mshfmToGps = if (maxMshfm > 650.0) 1.0 / 3.6 else 1.0
        val safeDisp = if (displacement.isFinite() && displacement > 0.0) displacement else 2.7

        val out = ArrayList<KfurlSolver.MeasuredPressureSample>(rpms.size)
        for (i in rpms.indices) {
            val rpm = rpms[i]
            val throttle = throttleValues?.getOrNull(i) ?: 90.0
            val pvdks = pvdksValues[i] * baroScale
            val pus = pusValues[i] * baroScale
            if (!rpm.isFinite() || !throttle.isFinite() || !pvdks.isFinite() || !pus.isFinite()) continue
            if (rpm <= 500.0 || rpm > 25000.0 || pvdks <= 100.0 || pus <= 800.0) continue

            val iatC = if (hasTans) tansValues!![i].takeIf { it.isFinite() && it in -40.0..150.0 } ?: 20.0 else 20.0
            val rawRl = if (hasRl) rlValues!![i] else Double.NaN
            val scaledRl = if (rawRl.isFinite()) rawRl * rlScale else Double.NaN
            val load = if (scaledRl.isFinite() && scaledRl > 0.5) {
                scaledRl
            } else if (hasMshfm && mshfmValues!![i].isFinite() && mshfmValues[i] > 1.0) {
                val nCyl = if (safeDisp > 2.0) 6.0 else 4.0
                val strokesPerSec = rpm * nCyl / 120.0
                val gps = mshfmValues[i] * mshfmToGps
                val mgPerHub = gps * 1000.0 / strokesPerSec
                val theoMgPerHub = (safeDisp * 1000.0 / nCyl) * 1.2929
                mgPerHub / theoMgPerHub * 100.0
            } else {
                continue
            }
            if (!load.isFinite() || load <= 0.0) continue
            out += KfurlSolver.MeasuredPressureSample(
                rpm = rpm,
                actualLoadPct = load,
                manifoldPressureHpa = pvdks,
                baroHpa = pus,
                throttleDeg = throttle,
                iatC = iatC,
                requestedPressureHpa = setpoints?.get(i)?.takeIf { it.isFinite() && it > 0.0 }?.times(baroScale)
            )
        }
        return out
    }

    private fun projectStateLocked(prev: VeModelUiState): VeModelUiState {
        val cal = session.calibration.state.value
        val logsLoading = activeHasLogs && parsedKey != lastLoadedKey
        // A log's scale is evidence for the maps only when the BIN cannot establish their scale.
        val hack5120 = CalibrationPlatformService.effectiveHack5120(
            cal.platformPair.binary,
            car = session.settings.hack5120.value || (!logsLoading && parsedSamples?.from5120 == true),
        )
        val currentRevLabel = session.workspace.openBinRevision()?.let(::revLabel)

        val kfurlSelection = KfurlSolver.selectKfurl(cal.tables, session.calibration.findMap(CalibrationMapSlot.KFURL))
        val kfprgSelection = KfprgSolver.selectKfprg(cal.tables, session.calibration.findMap(CalibrationMapSlot.KFPRG))
        val kfpbrkPair = session.calibration.findMap(CalibrationMapSlot.KFPBRK)

        // Reset manual edits when the underlying BIN/map selection/log set changes
        val editKey = "${cal.mapSource?.canonicalPath}|${cal.readCommit}|${cal.mapSelectionVersion}|$hack5120|$parsedKey"
        var working = prev
        if (editKey != lastEditResetKey) {
            lastEditResetKey = editKey
            working = working.copy(kfurlEdited = null, kfprgEdited = null, kfpbrkEdited = null)
        }

        val snap = if (logsLoading) null else parsedSamples
        val allSamples = snap?.allSamples.orEmpty()
        val logError = if (logsLoading) null else snap?.error

        val wotSamples = allSamples.filter { it.throttleDeg >= 80.0 }
        val solverSamples = when {
            wotSamples.size >= 20 -> wotSamples
            else -> {
                val highLoad = allSamples.filter { it.actualLoadPct > 80.0 }
                if (highLoad.size >= 20) highLoad else allSamples
            }
        }

        val kfurlPair = kfurlSelection.table
        val kfprgPair = kfprgSelection.table

        val norm = session.ecuModule.mapCatalog.normalizeOptimizerMaps(
            mapList = cal.tables,
            kfldimxPair = null,
            kfurlPair = kfurlPair,
            hack5120 = hack5120,
            autoDetect5120FromBin = false,
            preferExplicitPairs = true
        )
        val kfurlZScale = norm.kfurlZScale
        // KFURL comes from the open file alone (#324): the saved scalar setting survives Open Bin.
        val rawKfurlAvg = kfurlPair?.second?.let(::firstNonZeroRowAverage)?.takeIf { it > 0.0 }
        val currentKfurlPhysical = rawKfurlAvg?.let { norm.normalizeKfurlScalar(it, it) }
        val noKfurlReason = when {
            kfurlSelection.definedTwice -> KFURL_TWICE_REASON
            kfurlPair == null -> "KFURL is not in this definition"
            currentKfurlPhysical == null -> "KFURL holds no value in this file"
            else -> null
        }
        val kfprgZScale = kfprgPair?.let { KfprgSolver.physicalToTableScale(it.first, kfurlPair, hack5120) } ?: 1.0
        val currentKfprgPhysical = kfprgPair?.second?.let { firstNonZeroRowAverage(it) / kfprgZScale }
            ?: KfprgSolver.DEFAULT_KFPRG

        // Refusals & proposals
        val key = listOf(editKey, System.identityHashCode(cal.tables), session.settings.profileVersion.value, logsLoading)
        val solved = fits?.takeIf { fitsKey == key } ?: run {
            var kfurlRefusal: String? = null
            var kfprgRefusal: String? = null
            var kfpbrkRefusal: String? = null
            var kfurlCalculated: Map3d? = null
            var kfprgCalculated: Map3d? = null
            var solvedKfurlResult: KfurlSolver.SolverResult? = null
            var solvedKfprgResult: KfprgSolver.SolverResult? = null

            val tooFew = allSamples.size in 1 until MIN_SAMPLES
            if (noKfurlReason != null || currentKfurlPhysical == null) {
                kfurlRefusal = noKfurlReason
                kfprgRefusal = noKfurlReason
                kfpbrkRefusal = noKfurlReason
            } else if (tooFew) {
                val reason = "${allSamples.size} usable samples in these logs, $MIN_SAMPLES are needed"
                kfurlRefusal = reason
                kfprgRefusal = reason
                kfpbrkRefusal = reason
            } else {
                if (kfprgSelection.definedTwice) {
                    kfprgRefusal = KFPRG_TWICE_REASON
                }
                if (allSamples.size >= MIN_SAMPLES) {
                    solvedKfurlResult = KfurlSolver.solveFromMeasuredPressure(
                        samples = allSamples,
                        currentKfurl = currentKfurlPhysical,
                        kfprgHpa = currentKfprgPhysical,
                        kfpbrkMap = kfpbrkPair?.second
                    )
                    val bestKfurlPhysical = solvedKfurlResult?.optimalKfurl ?: currentKfurlPhysical
                    if (kfurlPair != null && solvedKfurlResult != null) {
                        kfurlCalculated = KfurlSolver.buildSuggestedMap(
                            currentMap = kfurlPair.second,
                            optimalKfurl = solvedKfurlResult.optimalKfurl,
                            perRpmValues = solvedKfurlResult.perRpmKfurl?.rpmValues,
                            kfurlZScale = kfurlZScale
                        )
                    }
                    // What is left for KFPRG after KFURL: the load with KFURL's shape over rpm taken out. Fitted
                    // against one KFURL it would correct that shape a second time.
                    val perRpm = solvedKfurlResult?.takeIf { (kfurlPair?.second?.zAxis?.sumOf { it.size } ?: 0) > 1 }
                    val afterKfurl = if (perRpm == null) solverSamples else solverSamples.map {
                        it.copy(actualLoadPct = it.actualLoadPct / KfurlSolver.shapeAtRpm(perRpm, it.rpm))
                    }

                    if (!kfprgSelection.definedTwice) {
                        when (
                            val prgOutcome = KfprgSolver.fitFromMeasuredPressure(
                                samples = afterKfurl,
                                kfurl = bestKfurlPhysical,
                                kfpbrkMap = kfpbrkPair?.second,
                                currentKfprg = currentKfprgPhysical
                            )
                        ) {
                            is KfprgSolver.FitOutcome.Fitted -> {
                                val suggestion = kfprgPair?.let {
                                    KfprgSolver.buildSuggestedMap(
                                        currentMap = it.second,
                                        result = prgOutcome.result,
                                        kfprgZScale = kfprgZScale
                                    )
                                }
                                // A refused KFPRG stays as the file has it, so KFPBRK and the chart keep the file's.
                                if (suggestion is KfprgSolver.Suggestion.BelowZero) {
                                    kfprgRefusal = kfprgBelowZeroReason(suggestion.rpm)
                                } else {
                                    solvedKfprgResult = prgOutcome.result
                                    kfprgCalculated = (suggestion as? KfprgSolver.Suggestion.Built)?.map
                                }
                            }
                            is KfprgSolver.FitOutcome.AtSearchLimit -> {
                                kfprgRefusal = KFPRG_LIMIT_REASON
                            }
                            KfprgSolver.FitOutcome.InsufficientData -> Unit
                        }
                    }
                }
            }
            Fits(
                kfurlRefusal, kfprgRefusal, kfpbrkRefusal, kfurlCalculated, kfprgCalculated,
                solvedKfurlResult, solvedKfprgResult
            ).also { fitsKey = key; fits = it }
        }
        val kfurlRefusal = solved.kfurlRefusal
        val kfprgRefusal = solved.kfprgRefusal
        var kfpbrkRefusal = solved.kfpbrkRefusal
        // A map written from these logs is corrected: what they would add to it now is the same error again. It
        // stands as the file has it, so a hand edit starts from what was written.
        val written = writes.of(parsedKey, cal.binFile)
        val done = written.keys
        val kfurlCalculated = if ("KFURL" in done) solved.kfurlCalculated?.let { kfurlPair?.second } else solved.kfurlCalculated
        val kfprgCalculated = if ("KFPRG" in done) solved.kfprgCalculated?.let { kfprgPair?.second } else solved.kfprgCalculated
        val solvedKfurlResult = solved.kfurl
        val solvedKfprgResult = solved.kfprg

        // KFPBRK is for what is left after the KFURL and KFPRG the file will hold after this write. A refused or
        // missing map is the file's own.
        fun afterWrite(name: String, file: Map3d?, refused: Boolean, edited: Map3d?, calculated: Map3d?): Map3d? =
            if (refused) file else edited ?: written[name] ?: calculated ?: file
        val kfurlAfterWrite =
            afterWrite("KFURL", kfurlPair?.second, kfurlRefusal != null, working.kfurlEdited, kfurlCalculated)
        val kfprgAfterWrite =
            afterWrite("KFPRG", kfprgPair?.second, kfprgRefusal != null, working.kfprgEdited, kfprgCalculated)
        val kfpbrkCalculated = when {
            solvedKfurlResult == null || kfpbrkPair == null || currentKfurlPhysical == null -> null
            "KFPBRK" in done -> kfpbrkPair.second
            else -> {
                val residualKey = listOf(key, kfurlAfterWrite, kfprgAfterWrite, kfpbrkPair.second)
                if (kfpbrkKey != residualKey) {
                    kfpbrkKey = residualKey
                    kfpbrkFit = solveKfpbrk(
                        samples = solverSamples,
                        kfpbrk = kfpbrkPair.second,
                        kfurlAt = { lookupRpmRow0(kfurlAfterWrite, it)?.times(kfurlZScale) ?: currentKfurlPhysical },
                        kfprgAt = { lookupRpmRow0(kfprgAfterWrite, it)?.div(kfprgZScale) ?: currentKfprgPhysical }
                    )
                }
                kfpbrkFit
            }
        }

        if (kfpbrkPair == null) kfpbrkRefusal = "KFPBRK is not in this definition"

        // Heatmap & selected RPM load-vs-pressure chart
        val pressureBins = buildPressureBins(allSamples)
        val rpmRows = rpmRowsOf(kfurlPair?.second, kfpbrkPair?.second)
        val heatmapRows = buildHeatmap(allSamples, pressureBins, rpmRows)
        val selectedRpm = if (userPickedRpm && heatmapRows.any { it.rpm == working.selectedRpm }) {
            working.selectedRpm
        } else {
            pickDefaultRpm(solverSamples, heatmapRows, rpmRows)
        }

        val activeKfurlMap = working.kfurlEdited ?: kfurlCalculated
        val activeKfprgMap = working.kfprgEdited ?: kfprgCalculated
        val activeKfpbrkMap = working.kfpbrkEdited ?: kfpbrkCalculated

        val loadCurve = buildLoadCurve(
            selectedRpm = selectedRpm,
            allSamples = allSamples,
            solverSamples = solverSamples,
            inFileKfurlMap = kfurlPair?.second,
            fittedKfurlMap = activeKfurlMap,
            kfurlZScale = kfurlZScale,
            fallbackInFileKfurl = currentKfurlPhysical,
            fallbackFittedKfurl = solvedKfurlResult?.optimalKfurl ?: currentKfurlPhysical,
            inFileKfprgMap = kfprgPair?.second,
            fittedKfprgMap = activeKfprgMap,
            kfprgZScale = kfprgZScale,
            fallbackInFileKfprg = currentKfprgPhysical,
            fallbackFittedKfprg = solvedKfprgResult?.optimalKfprg ?: currentKfprgPhysical,
            inFileKfpbrkMap = kfpbrkPair?.second,
            fittedKfpbrkMap = activeKfpbrkMap
        )

        // Changed-maps-only write batch
        val writeBatch = mutableListOf<Pair<String, Pair<TableDefinition, Map3d>>>()
        if (!kfurlSelection.definedTwice) {
            if (kfurlPair != null && activeKfurlMap != null && kfurlRefusal == null &&
                mapHasChangedCells(kfurlPair.first, kfurlPair.second, activeKfurlMap)
            ) {
                writeBatch += "KFURL" to (kfurlPair.first to activeKfurlMap)
            }
            if (kfprgPair != null && activeKfprgMap != null && kfprgRefusal == null &&
                mapHasChangedCells(kfprgPair.first, kfprgPair.second, activeKfprgMap)
            ) {
                writeBatch += "KFPRG" to (kfprgPair.first to activeKfprgMap)
            }
            if (kfpbrkPair != null && activeKfpbrkMap != null && kfpbrkRefusal == null &&
                mapHasChangedCells(kfpbrkPair.first, kfpbrkPair.second, activeKfpbrkMap)
            ) {
                writeBatch += "KFPBRK" to (kfpbrkPair.first to activeKfpbrkMap)
            }
        }

        val writeBandWhat = when (writeBatch.size) {
            1 -> writeBatch.single().first
            2, 3 -> "${writeBatch.size} maps"
            else -> "3 maps"
        }

        val cannotWrite = when {
            !cal.binLoaded -> "No BIN loaded"
            noKfurlReason != null -> noKfurlReason
            writeBatch.isEmpty() && !activeHasLogs -> "No logs yet"
            writeBatch.isEmpty() && logsLoading -> "Reading logs…"
            writeBatch.isEmpty() && logError != null -> "The logs could not be read"
            else -> null
        }
        val nothingFits = when {
            writeBatch.isNotEmpty() -> null
            done.isNotEmpty() -> WRITTEN_REASON
            // Too few samples to fit refuses all three with one reason.
            else -> kfurlRefusal ?: kfprgRefusal
        }
        val handoffReason = cannotWrite ?: nothingFits
        val writeBandReason = cannotWrite
            ?: kfprgRefusal?.takeIf { working.selectedView == VeModelView.KFPRG }
            ?: nothingFits
        val leftOut = if (writeBatch.isEmpty()) emptyList() else listOfNotNull(
            // A map the definition does not hold is named at the top of Signal Chain.
            kfurlRefusal, kfprgRefusal, kfpbrkRefusal?.takeIf { kfpbrkPair != null }
        ).distinct()

        return working.copy(
            binLoaded = cal.binLoaded,
            hack5120 = hack5120,
            currentRevLabel = currentRevLabel,
            hasLogs = activeHasLogs,
            logsLoading = logsLoading,
            logError = logError,
            wotSampleCount = solverSamples.size,
            pressureBinsHpa = pressureBins,
            heatmapRows = heatmapRows,
            selectedRpm = selectedRpm,
            loadCurve = loadCurve,
            kfurlSelection = kfurlSelection,
            kfprgSelection = kfprgSelection,
            kfpbrkPair = kfpbrkPair,
            kfurlCalculated = kfurlCalculated,
            kfprgCalculated = kfprgCalculated,
            kfpbrkCalculated = kfpbrkCalculated,
            kfurlRefusal = kfurlRefusal,
            kfprgRefusal = kfprgRefusal,
            kfpbrkRefusal = kfpbrkRefusal,
            writeBatch = writeBatch,
            writeBandWhat = writeBandWhat,
            writeBandReason = writeBandReason,
            handoffReason = handoffReason,
            leftOut = leftOut
        )
    }

    // ── Pure Calculation Helpers ──────────────────────────────────────────

    /**
     * KFPBRK corrected by what the model still gets wrong with [kfurlAt] and [kfprgAt] (physical units), or
     * [kfpbrk] itself when nothing is left. Where the logs have `pssol_w`, the rows where boost tracked it are
     * simulated by [Me7Simulator] and go to [OptimizerCalculator.suggestKfpbrkDelta]; otherwise every row is
     * compared at its measured pressure.
     */
    private fun solveKfpbrk(
        samples: List<KfurlSolver.MeasuredPressureSample>,
        kfpbrk: Map3d,
        kfurlAt: (Double) -> Double,
        kfprgAt: (Double) -> Double
    ): Map3d {
        val rows = samples.mapNotNull { s ->
            OptimizerCalculator.WotLogEntry(
                rpm = s.rpm,
                // Not the load the ECU asked for: suggestKfpbrkDelta's requested / actual ratio is measured
                // before the new KFURL, and would take it back out.
                requestedLoad = s.actualLoadPct,
                actualLoad = s.actualLoadPct,
                requestedMap = s.requestedPressureHpa ?: return@mapNotNull null,
                actualMap = s.manifoldPressureHpa,
                barometricPressure = s.baroHpa,
                wgdc = 0.0,
                throttleAngle = s.throttleDeg,
                intakeAirTemp = s.iatC
            )
        }
        val simulated = rows.map { row ->
            Me7Simulator.simulateEntry(
                row,
                Me7Simulator.CalibrationSet(kfpbrk = kfpbrk, kfurl = kfurlAt(row.rpm), kfprg = kfprgAt(row.rpm))
            )
        }
        val delta = OptimizerCalculator.suggestKfpbrkDelta(rows, kfpbrk, simulationResults = simulated)
            ?: return AlphaNDiagnostic.suggestKfpbrkFromMeasuredPressure(samples, kfurlAt, kfprgAt, kfpbrk) ?: kfpbrk

        val suggested = delta.suggested.zAxis
        return Map3d(kfpbrk.xAxis, kfpbrk.yAxis, Array(kfpbrk.zAxis.size) { r ->
            val file = kfpbrk.zAxis[r]
            val noise = file.indices.all { abs(suggested[r][it] - file[it]) <= KFPBRK_NOISE * abs(file[it]) }
            if (noise) file.copyOf() else suggested[r].copyOf()
        })
    }

    private fun buildPressureBins(samples: List<KfurlSolver.MeasuredPressureSample>): List<Int> {
        val maxP = samples.maxOfOrNull { it.manifoldPressureHpa } ?: 2400.0
        if (maxP <= 2500.0) return VeModelUiState.DEFAULT_PRESSURE_BINS
        val top = (ceil(maxP / 200.0).toInt() * 200).coerceAtMost(4800)
        val step = if (top > 3200) 400 else 200
        return (200..top step step).toList()
    }

    /** The heatmap's rows are the engine speeds the file's maps are broken at: KFURL's, else KFPBRK's. */
    private fun rpmRowsOf(kfurl: Map3d?, kfpbrk: Map3d?): List<Int> {
        fun rpms(axis: Array<Double>?) =
            axis?.filter { it > 200.0 }?.map { it.toInt() }?.distinct()?.sorted().orEmpty()
        return rpms(kfurl?.xAxis).ifEmpty { rpms(kfurl?.yAxis) }.ifEmpty { rpms(kfpbrk?.yAxis) }
            .ifEmpty { VeModelUiState.DEFAULT_RPM_ROWS }
    }

    private fun buildHeatmap(
        samples: List<KfurlSolver.MeasuredPressureSample>,
        pressureBins: List<Int>,
        rpmRows: List<Int>
    ): List<VeHeatmapRow> {
        val counts = Array(rpmRows.size) { IntArray(pressureBins.size) }
        val totals = IntArray(rpmRows.size)
        for (s in samples) {
            val rIdx = rpmRows.indices.minByOrNull { abs(rpmRows[it] - s.rpm) } ?: continue
            val pIdx = pressureBins.indices.minByOrNull { abs(pressureBins[it] - s.manifoldPressureHpa) } ?: continue
            counts[rIdx][pIdx]++
            totals[rIdx]++
        }
        return rpmRows.mapIndexed { i, rpm ->
            VeHeatmapRow(rpm = rpm, cellCounts = counts[i].toList(), totalSamples = totals[i])
        }
    }

    private fun pickDefaultRpm(
        solverSamples: List<KfurlSolver.MeasuredPressureSample>,
        rows: List<VeHeatmapRow>,
        rpmRows: List<Int>
    ): Int {
        if (solverSamples.isNotEmpty()) {
            val wotCounts = IntArray(rpmRows.size)
            for (s in solverSamples) {
                val idx = rpmRows.indices.minByOrNull { abs(rpmRows[it] - s.rpm) } ?: continue
                wotCounts[idx]++
            }
            val bestIdx = wotCounts.indices.maxByOrNull { wotCounts[it] }
            if (bestIdx != null && wotCounts[bestIdx] > 0) return rpmRows[bestIdx]
        }
        val bestRow = rows.maxByOrNull { it.totalSamples }
        return if (bestRow != null && bestRow.totalSamples > 0) bestRow.rpm else 4000
    }

    private fun buildLoadCurve(
        selectedRpm: Int,
        allSamples: List<KfurlSolver.MeasuredPressureSample>,
        solverSamples: List<KfurlSolver.MeasuredPressureSample>,
        inFileKfurlMap: Map3d?,
        fittedKfurlMap: Map3d?,
        kfurlZScale: Double,
        fallbackInFileKfurl: Double?,
        fallbackFittedKfurl: Double?,
        inFileKfprgMap: Map3d?,
        fittedKfprgMap: Map3d?,
        kfprgZScale: Double,
        fallbackInFileKfprg: Double,
        fallbackFittedKfprg: Double,
        inFileKfpbrkMap: Map3d?,
        fittedKfpbrkMap: Map3d?
    ): VeLoadCurveData? {
        if (allSamples.isEmpty() && inFileKfurlMap == null && fittedKfurlMap == null) return null

        val source = solverSamples.ifEmpty { allSamples }
        val rpmSamples = source.filter { abs(it.rpm - selectedRpm) <= 250.0 }
        val measuredPoints = if (rpmSamples.size <= 80) {
            rpmSamples.map { it.manifoldPressureHpa to it.actualLoadPct }
        } else {
            val step = (rpmSamples.size / 80).coerceAtLeast(1)
            rpmSamples.filterIndexed { idx, _ -> idx % step == 0 }.map { it.manifoldPressureHpa to it.actualLoadPct }
        }

        val meanBaro = (rpmSamples.ifEmpty { source }).map { it.baroHpa }.average().takeIf { it.isFinite() } ?: 1013.0
        val meanIat = (rpmSamples.ifEmpty { source }).map { it.iatC }.average().takeIf { it.isFinite() } ?: 20.0

        val inFileKfurl = lookupRpmRow0(inFileKfurlMap, selectedRpm.toDouble())?.let { it * kfurlZScale }
            ?: fallbackInFileKfurl
        val fittedKfurl = lookupRpmRow0(fittedKfurlMap, selectedRpm.toDouble())?.let { it * kfurlZScale }
            ?: fallbackFittedKfurl
        val inFileKfprg = lookupRpmRow0(inFileKfprgMap, selectedRpm.toDouble())?.let { it / kfprgZScale }
            ?: fallbackInFileKfprg
        val fittedKfprg = lookupRpmRow0(fittedKfprgMap, selectedRpm.toDouble())?.let { it / kfprgZScale }
            ?: fallbackFittedKfprg

        val maxSampleP = measuredPoints.maxOfOrNull { it.first } ?: 2400.0
        val maxP = maxOf(2400.0, ceil(maxSampleP / 400.0) * 400.0)
        val pressures = (0..12).map { i -> 200.0 + (maxP - 200.0) * i / 12.0 }

        // No KFURL in the file: the samples are drawn, and no line.
        val inFileLine = if (inFileKfurl == null) emptyList() else pressures.map { ps ->
            val approxLoad = KfprgSolver.rlFromManifoldPressure(meanBaro, ps, meanIat, 96.0, inFileKfurl, inFileKfprg, 1.016)
            val fpbrk = inFileKfpbrkMap?.lookup(approxLoad.coerceAtLeast(0.0), selectedRpm.toDouble()) ?: 1.016
            ps to KfprgSolver.rlFromManifoldPressure(meanBaro, ps, meanIat, 96.0, inFileKfurl, inFileKfprg, fpbrk).coerceAtLeast(0.0)
        }
        val fittedLine = if (fittedKfurl == null) emptyList() else pressures.map { ps ->
            val approxLoad = KfprgSolver.rlFromManifoldPressure(meanBaro, ps, meanIat, 96.0, fittedKfurl, fittedKfprg, 1.016)
            val fpbrk = (fittedKfpbrkMap ?: inFileKfpbrkMap)?.lookup(approxLoad.coerceAtLeast(0.0), selectedRpm.toDouble()) ?: 1.016
            ps to KfprgSolver.rlFromManifoldPressure(meanBaro, ps, meanIat, 96.0, fittedKfurl, fittedKfprg, fpbrk).coerceAtLeast(0.0)
        }

        val peakLoad = listOfNotNull(
            measuredPoints.maxOfOrNull { it.second },
            inFileLine.maxOfOrNull { it.second },
            fittedLine.maxOfOrNull { it.second }
        ).maxOrNull() ?: 250.0
        val maxLoad = maxOf(250.0, ceil(peakLoad / 50.0) * 50.0)

        return VeLoadCurveData(
            rpm = selectedRpm,
            measuredPoints = measuredPoints,
            inFileLine = inFileLine,
            fittedLine = fittedLine,
            maxPressureHpa = maxP,
            maxLoadPct = maxLoad
        )
    }

    private fun firstNonZeroRowAverage(map: Map3d): Double {
        for (row in map.zAxis) {
            val nonZero = row.filter { it.isFinite() && it != 0.0 }
            if (nonZero.isNotEmpty()) return nonZero.average()
        }
        return map.zAxis.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() } ?: 0.0
    }

    private fun lookupRpmRow0(map: Map3d?, rpm: Double): Double? {
        if (map == null || map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        val z = map.zAxis
        if (z.size == 1 && z[0].size == 1) return z[0][0].takeIf { it.isFinite() && it != 0.0 }
        val xMax = map.xAxis.maxOrNull() ?: 0.0
        return if (z.size == 1 || xMax > 200.0) {
            val row = z.firstOrNull { r -> r.any { it.isFinite() && it != 0.0 } } ?: return null
            interpAxis(map.xAxis, row, rpm)
        } else {
            val col = (0 until z[0].size).firstOrNull { c -> z.any { it[c].isFinite() && it[c] != 0.0 } } ?: return null
            val vals = Array(z.size) { r -> z[r][col] }
            interpAxis(map.yAxis, vals, rpm)
        }
    }

    private fun interpAxis(axis: Array<Double>, values: Array<Double>, target: Double): Double? {
        if (axis.isEmpty() || values.isEmpty()) return null
        val n = minOf(axis.size, values.size)
        if (n == 1) return values[0].takeIf { it.isFinite() && it != 0.0 }
        if (target <= axis[0]) return values[0].takeIf { it.isFinite() && it != 0.0 }
        if (target >= axis[n - 1]) return values[n - 1].takeIf { it.isFinite() && it != 0.0 }
        for (i in 0 until n - 1) {
            if (target in axis[i]..axis[i + 1]) {
                val t = if (axis[i + 1] > axis[i]) (target - axis[i]) / (axis[i + 1] - axis[i]) else 0.0
                return (values[i] + t * (values[i + 1] - values[i])).takeIf { it.isFinite() && it != 0.0 }
            }
        }
        return values[0].takeIf { it.isFinite() && it != 0.0 }
    }

    private fun mapHasChangedCells(def: TableDefinition, original: Map3d, proposed: Map3d): Boolean {
        val tol = (Hack5120Mode.linearSlope(def.zAxis) ?: 1e-6) * 0.5
        val rows = minOf(original.zAxis.size, proposed.zAxis.size)
        for (r in 0 until rows) {
            val cols = minOf(original.zAxis[r].size, proposed.zAxis[r].size)
            for (c in 0 until cols) {
                val a = original.zAxis[r][c]
                val b = proposed.zAxis[r][c]
                if (a.isFinite() && b.isFinite() && abs(a - b) > tol) return true
            }
        }
        return false
    }
}
