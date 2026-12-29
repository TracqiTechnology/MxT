package ui.screens.vemodel

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import domain.model.optimizer.KfprgSolver
import domain.model.optimizer.KfurlSelection
import domain.model.optimizer.KfurlSolver
import domain.model.optimizer.OptimizerCalculator
import domain.model.simulator.Me7Simulator
import domain.model.platform.CalibrationPlatformService
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarSession
import domain.session.ParsedVeSamples
import domain.session.VeModelFits
import domain.session.changesStoredCell
import domain.session.changesStoredCells
import domain.session.fitVeModel
import domain.session.firstNonZeroRowAverage
import domain.session.lookupRpmRow0
import domain.session.parseVeSamples
import domain.session.solveKfpbrk
import domain.session.veSolverSamples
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
    private var fitsKey: List<Any?>? = null
    private var fits: VeModelFits? = null
    private var kfpbrkKey: List<Any?>? = null
    private var kfpbrkFit: Map3d? = null

    private var lastLoadedKey: String? = null
    private var parsedKey: String? = null
    private var parsedSamples: ParsedVeSamples? = null
    private var logJob: Job? = null
    private val logGen = AtomicLong(0L)

    // Preserve user RPM choice and clear stale hand-edits on map-source changes
    private data class EditSource(
        val mapSource: File?,
        val mapSelectionVersion: Int,
        val hack5120: Boolean,
        val parsedKey: String?,
    )

    private var userPickedRpm: Boolean = false
    private var lastEditResetKey: String? = null
    private var lastEditSource: EditSource? = null
    /** Suggestions set back to the file's values and kept unwritten across a write until the suggestion changes. */
    private var declined: Map<VeModelView, Map3d> = emptyMap()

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
            declined = declined - view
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
            declined = declined - view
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
                declined = emptyMap()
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
                parseVeSamples(session.logs, session.ecuModule, files, label, displacement, supports5120)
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

        // Reset manual edits when the underlying BIN/map selection/log set changes. Across a re-read of the same BIN
        // (or the first write moving to a new draft), keep any map set back to the file's values out of the next write
        // until its suggestion changes, the user resets it, or other logs are chosen (#506).
        val editSource = EditSource(cal.mapSource, cal.mapSelectionVersion, hack5120, parsedKey)
        val editKey = "${cal.mapSource?.canonicalPath}|${cal.readCommit}|${cal.mapSelectionVersion}|$hack5120|$parsedKey"
        var working = prev
        if (editKey != lastEditResetKey) {
            val prevSource = lastEditSource
            val sameBin = prevSource != null && (
                prevSource.mapSource == cal.mapSource ||
                    cal.firstDraftWrite?.moves(prevSource.mapSource, cal.mapSource) == true
                )
            val sameEditorSources = prevSource != null && sameBin &&
                prevSource.mapSelectionVersion == cal.mapSelectionVersion &&
                prevSource.hack5120 == hack5120 &&
                prevSource.parsedKey == parsedKey
            lastEditResetKey = editKey
            lastEditSource = editSource

            fun declinedAcrossRead(
                view: VeModelView,
                oldTable: Pair<TableDefinition, Map3d>?,
                newTable: Pair<TableDefinition, Map3d>?,
                oldEdited: Map3d?,
                oldCalculated: Map3d?,
            ): Pair<Map3d, Map3d>? {
                if (!sameEditorSources || oldTable == null || newTable == null || oldEdited == null) return null
                val (oldDef, oldMap) = oldTable
                val (newDef, newMap) = newTable
                if (oldDef != newDef) return null
                if (changesStoredCells(session.binWriter, oldDef, oldMap, oldEdited)) return null
                if (changesStoredCells(session.binWriter, newDef, oldMap, newMap)) return null
                val pastSuggestion = declined[view] ?: oldCalculated ?: return null
                return newMap to pastSuggestion
            }

            val nextDeclined = mutableMapOf<VeModelView, Map3d>()
            val keptKfurl = declinedAcrossRead(
                VeModelView.KFURL, prev.kfurlSelection.table, kfurlSelection.table, prev.kfurlEdited, prev.kfurlCalculated
            )?.also { nextDeclined[VeModelView.KFURL] = it.second }?.first
            val keptKfprg = declinedAcrossRead(
                VeModelView.KFPRG, prev.kfprgSelection.table, kfprgSelection.table, prev.kfprgEdited, prev.kfprgCalculated
            )?.also { nextDeclined[VeModelView.KFPRG] = it.second }?.first
            val keptKfpbrk = declinedAcrossRead(
                VeModelView.KFPBRK, prev.kfpbrkPair, kfpbrkPair, prev.kfpbrkEdited, prev.kfpbrkCalculated
            )?.also { nextDeclined[VeModelView.KFPBRK] = it.second }?.first

            declined = nextDeclined
            working = working.copy(kfurlEdited = keptKfurl, kfprgEdited = keptKfprg, kfpbrkEdited = keptKfpbrk)
        }

        val snap = if (logsLoading) null else parsedSamples
        val allSamples = snap?.allSamples.orEmpty()
        val logError = if (logsLoading) null else snap?.error

        val solverSamples = veSolverSamples(allSamples)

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
            fitVeModel(
                noKfurlReason, allSamples, solverSamples, kfurlPair, kfprgPair, kfpbrkPair,
                kfprgSelection.definedTwice, currentKfurlPhysical, currentKfprgPhysical, kfurlZScale, kfprgZScale,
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

        fun expireDeclined(
            view: VeModelView,
            pair: Pair<TableDefinition, Map3d>?,
            calculated: Map3d?,
            isDone: Boolean,
        ): Boolean {
            val past = declined[view] ?: return false
            val expired = isDone || pair == null || calculated == null ||
                changesStoredCells(session.binWriter, pair.first, past, calculated)
            if (expired) declined = declined - view
            return expired
        }

        if (!logsLoading) {
            if (expireDeclined(VeModelView.KFURL, kfurlPair, kfurlCalculated, "KFURL" in done)) {
                working = working.copy(kfurlEdited = null)
            }
            if (expireDeclined(VeModelView.KFPRG, kfprgPair, kfprgCalculated, "KFPRG" in done)) {
                working = working.copy(kfprgEdited = null)
            }
        }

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
        if (!logsLoading && expireDeclined(VeModelView.KFPBRK, kfpbrkPair, kfpbrkCalculated, "KFPBRK" in done)) {
            working = working.copy(kfpbrkEdited = null)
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
                changesStoredCells(session.binWriter, kfurlPair.first, kfurlPair.second, activeKfurlMap)
            ) {
                writeBatch += "KFURL" to (kfurlPair.first to activeKfurlMap)
            }
            if (kfprgPair != null && activeKfprgMap != null && kfprgRefusal == null &&
                changesStoredCells(session.binWriter, kfprgPair.first, kfprgPair.second, activeKfprgMap)
            ) {
                writeBatch += "KFPRG" to (kfprgPair.first to activeKfprgMap)
            }
            if (kfpbrkPair != null && activeKfpbrkMap != null && kfpbrkRefusal == null &&
                changesStoredCells(session.binWriter, kfpbrkPair.first, kfpbrkPair.second, activeKfpbrkMap)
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

    fun cellDiffersFromFile(definition: TableDefinition, current: Double, proposed: Double): Boolean =
        changesStoredCell(session.binWriter, definition.zAxis, current, proposed)
}
