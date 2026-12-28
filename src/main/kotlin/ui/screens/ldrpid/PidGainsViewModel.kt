package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.BoostTracking
import domain.model.ldrpid.kfldimxAxisConflicts
import domain.model.ldrpid.scaledKfldimx
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.model.optimizer.PidGainOptimizer
import ecu.api.EcuMapCatalog
import domain.model.pidgains.DynamicGains
import domain.model.pidgains.GainFactors
import domain.model.pidgains.OscillationDetector
import domain.model.pidgains.OscillationRun
import domain.model.pidgains.OscillationSpec
import domain.model.pidgains.SteadyGainMaps
import domain.model.pidgains.SteadyGains
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CarLogLibraryRepository.Companion.UNASSIGNED_REVISION
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.round

/** How a dynamic gain row's suggestion was computed. */
enum class PidGainMethod { FR_SWEEP, OPTIMIZER, FILE_ONLY }

/** Which role a gain map fills in the closed-loop controller. */
enum class PidGainRole { DYNAMIC_P, DYNAMIC_I, DYNAMIC_D }

/** One dynamic gain map present in the open definition. */
data class PidGainEntry(
    val symbol: String,
    val role: PidGainRole,
    val table: Pair<TableDefinition, Map3d>
)

/** Sweep inputs pushed from [LdrpidUiState] into [PidGainsViewModel]. */
data class PidSweepInputs(
    val baseOverAmbientHpa: Map<Double, Double>,
    val fullLoadOverAmbientHpa: Map<Double, Double>,
    val hasBaselineRun: Boolean,
    val pressureHpaPerUnit: Double = 1.0
)

/** A suggestion the tuner typed back to the file's values and then wrote past, so it is not offered again. */
data class PidDeclinedSuggestion(val method: PidGainMethod, val suggestion: Map3d)

/** Mode of the single pinned write band on the PID gains view. */
sealed interface OscillationBandMode {
    data object Dynamic : OscillationBandMode
    data object Run : OscillationBandMode
    data class Written(val revision: Int) : OscillationBandMode
    data class Import(val revision: Int) : OscillationBandMode
}

/** The one write confirmation of the PID gains view. */
data class PidGainsPendingWrite(
    val target: WriteTarget,
    val title: String,
    val message: String,
    val writes: List<Pair<TableDefinition, Map3d>>,
    val isOscillationRun: Boolean = false,
    val runGain: Double? = null
)

data class PidGainsUiState(
    val entries: List<PidGainEntry> = emptyList(),
    val normalizedPidMaps: Map<String, EcuMapCatalog.NormalizedPidMap> = emptyMap(),
    val dynamicToReal: Map<String, Double> = emptyMap(),
    val steadyPToReal: Double = 1.0,
    val steadyIToReal: Double = 1.0,
    val chosenSymbol: String? = null,
    val optimization: PidGainOptimizer.PidOptimizationResult? = null,
    /** Dynamic suggestions keyed by symbol (excludes FILE_ONLY maps such as 1D LDRQ1DY). */
    val dynamicSuggestions: Map<String, Map3d> = emptyMap(),
    val dynamicMethods: Map<String, PidGainMethod> = emptyMap(),
    /** A gain map as the tuner typed it over the suggestion. */
    val edited: Map<String, Map3d> = emptyMap(),
    /** Entries of [edited] kept across a write for as long as the suggestion stays the one that was declined. */
    val declined: Map<String, PidDeclinedSuggestion> = emptyMap(),
    /** What was last suggested for each entry of [edited], also while Boost Control reads its sweep again. */
    val lastSuggested: Map<String, PidDeclinedSuggestion> = emptyMap(),
    val tracking: List<BoostTracking.Row> = emptyList(),
    /** A gain optimization needs both of these. */
    val hasKfldrl: Boolean = false,
    val hasKfldimx: Boolean = false,
    val hasBaselineRun: Boolean = false,
    val hasLogs: Boolean = false,
    val sweepInputs: PidSweepInputs? = null,
    val oscillationSpec: OscillationSpec? = null,
    val steadyMaps: SteadyGainMaps = SteadyGainMaps(null, null, emptyList()),
    val factorState: GainFactors.State = GainFactors.State.None,
    val runContext: FixedDutyContext? = null,
    val loggedRevisions: Set<Int> = emptySet(),
    val lastWrittenOscRun: Pair<Int, Double>? = null,
    val steadyTicked: Boolean = false,
    val gainForRunText: String = "",
    val oscillationResult: OscillationDetector.Result? = null,
    val steadyResult: SteadyGains.Result? = null,
    val writeBlockReason: String? = null,
    val showProgress: Boolean = false,
    val loadError: String? = null,
    val writeOutcome: BinWriteOutcome? = null,
    val pendingWrite: PidGainsPendingWrite? = null
) {
    /** Map lookup by symbol for convenience. */
    val maps: Map<String, Pair<TableDefinition, Map3d>>
        get() = entries.associate { it.symbol to it.table }

    /** The active entry shown in the picker and table. */
    val activeEntry: PidGainEntry?
        get() = entries.firstOrNull { it.symbol == chosenSymbol } ?: entries.firstOrNull()

    /** Symbol of the gain currently on show. */
    val gain: String get() = activeEntry?.symbol ?: "KFLDRQ2"

    /** True when the open revision holds an oscillation run. */
    val holdsOscillationRun: Boolean get() = runContext?.holdsOscillationRun == true

    /** Caution text for a held fixed-duty or oscillation run on the open revision. */
    val runWarning: String? get() = runContext?.warning

    /** True when the open revision holds a fixed-duty run or retained cut (blocks oscillation runs). */
    val isFixedDutyBlocked: Boolean get() = runContext?.isFixedDutyBlocked == true

    /**
     * Steady-state tick is offered only when the family defines a grounded sample time and symbols,
     * the loaded definition holds every steady map and limiter (both L/R on MED17),
     * no fixed-duty run blocks the closed loop, and either a 0 % baseline exists or an oscillation run is already open.
     */
    val canOfferSteadyTick: Boolean
        get() = oscillationSpec != null &&
            steadyMaps.isComplete &&
            !isFixedDutyBlocked &&
            (hasBaselineRun || holdsOscillationRun)

    /** True when logs are loaded on an oscillation run but no clear oscillation was detected. */
    val noClearOscillation: Boolean
        get() = holdsOscillationRun && hasLogs && oscillationResult is OscillationDetector.Result.Refused

    val bandMode: OscillationBandMode
        get() {
            val ctx = runContext
            val rev = ctx?.revision
            val written = lastWrittenOscRun?.takeIf { it.first == rev }
            val inOsc = holdsOscillationRun || written != null
            return when {
                writeBlockReason != null -> OscillationBandMode.Dynamic
                inOsc && rev != null && ctx?.draft == true && (written != null || ctx.inDraftChanged) ->
                    OscillationBandMode.Written(rev)
                inOsc && rev != null && ctx?.draft == false && rev !in loggedRevisions ->
                    OscillationBandMode.Import(rev)
                canOfferSteadyTick && steadyTicked && (!holdsOscillationRun || noClearOscillation) ->
                    OscillationBandMode.Run
                else -> OscillationBandMode.Dynamic
            }
        }

    /** True when the current view shows the "No 0 % baseline" banner above optimizer maps. */
    val showNoBaselineBanner: Boolean
        get() = !hasBaselineRun && !holdsOscillationRun && entries.any {
            method(it.symbol) == PidGainMethod.OPTIMIZER
        }

    /** True when the selected gain has no method without a 0 % baseline (e.g., ME7 1D LDRQ0DY). */
    val activeNeedsBaseline: Boolean
        get() {
            val entry = activeEntry ?: return false
            return !hasBaselineRun && !holdsOscillationRun &&
                entry.role == PidGainRole.DYNAMIC_P &&
                !is2d(entry.table.second)
        }

    /** True when [symbol] is a 1D file-only map (shown in picker, never in band or write). */
    fun isFileOnly(symbol: String): Boolean =
        entries.firstOrNull { it.symbol == symbol }?.role == PidGainRole.DYNAMIC_I &&
            entries.firstOrNull { it.symbol == symbol }?.let { !is2d(it.table.second) } == true

    fun method(symbol: String): PidGainMethod = dynamicMethods[symbol] ?: PidGainMethod.FILE_ONLY

    fun suggested(symbol: String): Map3d? {
        if (holdsOscillationRun || isFileOnly(symbol)) return null
        return dynamicSuggestions[symbol]
    }

    /** What is written for [symbol]: what was typed (unless file-only), else the suggestion. */
    fun calculated(symbol: String): Map3d? {
        if (isFileOnly(symbol)) return null
        return edited[symbol] ?: suggested(symbol)
    }

    /** Maps that differ from the file's (dynamic + steady restore when leaving an oscillation run). */
    val writes: List<Pair<TableDefinition, Map3d>>
        get() = buildList {
            val seenDefs = mutableSetOf<TableDefinition>()
            for (entry in entries) {
                if (isFileOnly(entry.symbol)) continue
                val (definition, current) = entry.table
                val next = calculated(entry.symbol) ?: continue
                if (!next.zAxis.contentDeepEquals(current.zAxis) && seenDefs.add(definition)) {
                    add(definition to Map3d(emptyArray(), emptyArray(), next.zAxis))
                }
            }
            if (holdsOscillationRun) {
                val baseSteady = runContext?.history?.oscillationBase?.maps?.steadyGains
                if (baseSteady != null) {
                    val resultToApply = if (steadyTicked) steadyResult else null
                    for ((def, map) in OscillationRun.restore(steadyMaps, baseSteady, resultToApply, steadyPToReal, steadyIToReal)) {
                        if (seenDefs.add(def)) add(def to map)
                    }
                }
            }
        }

    /** Names shown in the write band when in [OscillationBandMode.Dynamic]. */
    val bandMapNames: List<String>
        get() {
            val changed = writes.map { it.first.tableName }
            if (changed.isNotEmpty()) return changed
            return entries.filterNot { isFileOnly(it.symbol) }.map { it.table.first.tableName }
        }

    fun changed(symbol: String, row: Int, column: Int): Boolean {
        if (isFileOnly(symbol)) return false
        val current = maps[symbol]?.second?.zAxis?.getOrNull(row)?.getOrNull(column) ?: return false
        val next = calculated(symbol)?.zAxis?.getOrNull(row)?.getOrNull(column) ?: return false
        return next != current
    }

    /** Base steady-gain values shown beside the oscillation result table when leaving a run. */
    val baseSteadyP: Map3d? get() = runContext?.history?.oscillationBase?.maps?.steadyGains?.steadyP?.second
    val baseSteadyI: Map3d? get() = runContext?.history?.oscillationBase?.maps?.steadyGains?.steadyI?.second

    internal fun is2d(map: Map3d): Boolean = map.xAxis.size > 1 && map.yAxis.size > 1
}

/** Builds [PidSweepInputs] from [LdrpidUiState] using the same baseline scaling as [sweepProducts]. */
internal fun LdrpidUiState.pidSweepInputs(): PidSweepInputs? {
    val curve = proposal?.sweepCurve ?: return null
    val context = fixedDuty
    val pressureScale = context?.pressureHpaPerUnit ?: 1.0
    val hasBaselineRun = 0 in sweep.runs
    val base = if (!hasBaselineRun) emptyMap() else buildMap {
        curve.rpm.forEachIndexed { row, rpm ->
            val cell = curve.baseline(row) ?: return@forEachIndexed
            val boost = measuredBaselineEdits[rpm] ?: cell.boost
            put(rpm, boost * pressureScale)
        }
    }
    val full = buildMap {
        for (row in tracking) {
            val req = row.requested ?: continue
            if (req.isFinite()) put(row.rpm, req * pressureScale)
        }
    }
    return PidSweepInputs(
        baseOverAmbientHpa = base,
        fullLoadOverAmbientHpa = full,
        hasBaselineRun = hasBaselineRun,
        pressureHpaPerUnit = pressureScale
    )
}

/** The PID gains view of Boost Control: FR dynamic gains, oscillation runs, and [PidGainOptimizer] fallback. */
class PidGainsViewModel(private val session: CarSession) : Closeable {

    private val viewModelScope = CoroutineScope(SupervisorJob() + session.dispatchers.main)
    private val stateLock = Any()
    private val loadRun = AtomicLong(0)
    private var loadJob: Job? = null

    private var logFiles: List<File> = emptyList()
    private var logLabel: String = ""
    private var logSignature: String? = null
    private var logsByRevision: Map<File, Int> = emptyMap()
    private var identity: BoostCalibrationIdentity? = null
    private var kfldimxAxisChoice = 0
    private var sweepInputs: PidSweepInputs? = null
    private var runContext: FixedDutyContext? = null
    private var steadyTickUserChoice: Boolean? = null
    private var loadedKey: LoadKey? = null
    private var waitingKey: LoadKey? = null
    private var lastHack5120: Boolean? = null
    private var lastOperatingPoints: List<GainFactors.OperatingPoint> = emptyList()

    private data class LoadKey(
        val logSignature: String?,
        val filteredFiles: List<File>,
        val identity: BoostCalibrationIdentity?,
        val kfldimxAxisChoice: Int,
        val holdsOscillationRun: Boolean,
        val oscillationRevision: Int?,
        val hack5120: Boolean
    )

    private val _uiState = MutableStateFlow(PidGainsUiState())
    val uiState: StateFlow<PidGainsUiState> = _uiState.asStateFlow()

    init {
        synchronized(stateLock) { readCalibrationLocked() }
        viewModelScope.launch {
            session.calibration.state.collectLatest {
                val keepEdits = synchronized(stateLock) { readCalibrationLocked() }
                loadIfStale(keepEdits)
            }
        }
        viewModelScope.launch {
            session.settings.hack5120.collectLatest {
                val keepEdits = synchronized(stateLock) { readCalibrationLocked() }
                loadIfStale(keepEdits)
            }
        }
    }

    /** Which definition of KFLDIMX's load axis the page reads it with; 0 is KFLDIMX's own. */
    fun onKfldimxAxisChoice(choice: Int) {
        synchronized(stateLock) { kfldimxAxisChoice = choice }
        loadIfStale()
    }

    fun onSweepChanged(sweep: PidSweepInputs?) {
        synchronized(stateLock) {
            if (sweepInputs == sweep) return
            sweepInputs = sweep
            _uiState.update { prev ->
                recomputeDynamic(
                    prev.copy(
                        sweepInputs = sweep,
                        hasBaselineRun = sweep?.hasBaselineRun == true
                    )
                )
            }
        }
    }

    fun onRunContext(context: FixedDutyContext?, loggedRevisions: Set<Int> = emptySet()) {
        val needsReload = synchronized(stateLock) {
            val prev = runContext
            val prevHolds = prev?.holdsOscillationRun == true
            val nextHolds = context?.holdsOscillationRun == true
            val revChanged = prev?.revision != context?.revision
            val runsChanged = prev?.runLogRevisions != context?.runLogRevisions ||
                prev?.checkedLogRevisions != context?.checkedLogRevisions
            runContext = context
            if (revChanged) {
                steadyTickUserChoice = null
            }
            val nextTick = when {
                context?.isFixedDutyBlocked == true -> false
                steadyTickUserChoice != null -> steadyTickUserChoice!!
                nextHolds -> true
                else -> _uiState.value.steadyTicked
            }
            _uiState.update { state ->
                val keptWritten = state.lastWrittenOscRun?.takeIf { it.first == context?.revision && nextHolds }
                val defaultGain = state.gainForRunText.ifBlank {
                    state.steadyMaps.steadyP?.second?.zAxis?.firstOrNull()?.firstOrNull()
                        ?.takeIf { it.isFinite() && it > 0.0 }?.times(state.steadyPToReal)?.let(::formatGain).orEmpty()
                }
                recomputeDynamic(
                    state.copy(
                        runContext = context,
                        loggedRevisions = loggedRevisions,
                        lastWrittenOscRun = keptWritten,
                        steadyTicked = nextTick && (context?.isFixedDutyBlocked != true),
                        gainForRunText = defaultGain,
                        oscillationResult = if (nextHolds) state.oscillationResult else null,
                        steadyResult = if (nextHolds) state.steadyResult else null
                    )
                )
            }
            prevHolds != nextHolds || (nextHolds && revChanged) || runsChanged
        }
        if (needsReload) loadIfStale()
    }

    fun chooseGain(symbol: String) {
        _uiState.update { it.copy(chosenSymbol = symbol) }
    }

    fun edit(symbol: String, map: Map3d) {
        synchronized(stateLock) {
            _uiState.update {
                if (it.isFileOnly(symbol)) it
                else recomputeDynamic(
                    it.copy(
                        edited = it.edited + (symbol to map),
                        declined = it.declined - symbol,
                        lastSuggested = it.lastSuggested - symbol,
                        writeOutcome = null
                    )
                )
            }
        }
    }

    fun reset(symbol: String) {
        synchronized(stateLock) {
            _uiState.update {
                recomputeDynamic(it.copy(edited = it.edited - symbol, declined = it.declined - symbol, writeOutcome = null))
            }
        }
    }

    fun setSteadyTicked(ticked: Boolean) {
        synchronized(stateLock) {
            steadyTickUserChoice = ticked
            _uiState.update {
                val allowed = ticked && it.canOfferSteadyTick
                it.copy(steadyTicked = allowed, writeOutcome = null)
            }
        }
    }

    fun setGainForRunText(text: String) {
        _uiState.update { it.copy(gainForRunText = text, writeOutcome = null) }
    }

    fun stepGainForRun(delta: Double) {
        _uiState.update { state ->
            val current = parseGain(state.gainForRunText)
                ?: state.steadyMaps.steadyP?.second?.zAxis?.firstOrNull()?.firstOrNull()?.times(state.steadyPToReal)
                ?: 0.0
            val next = maxOf(0.0, current + delta)
            state.copy(gainForRunText = formatGain(next), writeOutcome = null)
        }
    }

    fun onToolLogsChanged(
        signature: String?,
        files: List<File>,
        label: String?,
        hasLogs: Boolean,
        logsByRevision: Map<File, Int> = emptyMap()
    ) {
        synchronized(stateLock) {
            val nextSignature = signature?.takeIf { hasLogs && files.isNotEmpty() }
            if (nextSignature != logSignature) _uiState.update { it.copy(declined = emptyMap(), lastSuggested = emptyMap()) }
            logSignature = nextSignature
            logFiles = files
            logLabel = label.orEmpty()
            this.logsByRevision = logsByRevision
            _uiState.update { it.copy(hasLogs = hasLogs && files.isNotEmpty()) }
        }
        loadIfStale()
    }

    fun requestOscillationRunWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        state.writeBlockReason?.let { reason ->
            _uiState.update { it.copy(writeOutcome = BinWriteOutcome.Error(reason)) }
            return
        }
        if (state.isFixedDutyBlocked) {
            _uiState.update {
                it.copy(writeOutcome = BinWriteOutcome.Error(state.runWarning ?: "Cannot run oscillation test during a fixed-duty run."))
            }
            return
        }
        val gainValue = parseGain(state.gainForRunText)
        if (gainValue == null || !gainValue.isFinite() || gainValue <= 0.0) {
            _uiState.update {
                it.copy(writeOutcome = BinWriteOutcome.Error("Enter a positive steady P gain for the oscillation run."))
            }
            return
        }
        val targetFile = targetBinFile(writeTarget)
        val plan = OscillationRun.plan(
            gainForRun = gainValue,
            maps = state.steadyMaps,
            sampleTimeSec = state.oscillationSpec?.sampleTimeSec,
            encodableMax = { def -> session.binWriter.encodableRange(def.zAxis)?.endInclusive },
            storedGain = { def, value -> session.binWriter.storedValue(def.zAxis, value) },
            steadyPToReal = state.steadyPToReal,
            validate = { batch ->
                if (targetFile == null) null
                else runCatching { session.binWriter.checkBatch(targetFile, batch) }.exceptionOrNull()
                    ?.let { it.message ?: it.javaClass.simpleName }
            }
        )
        when (plan) {
            is OscillationRun.RunPlan.Refused -> {
                _uiState.update { it.copy(writeOutcome = BinWriteOutcome.Error(plan.reason)) }
            }
            is OscillationRun.RunPlan.Write -> {
                val names = plan.batch.joinToString(", ") { it.first.tableName }
                _uiState.update {
                    it.copy(
                        writeOutcome = null,
                        pendingWrite = PidGainsPendingWrite(
                            target = writeTarget,
                            title = writeTarget.writeQuestion("oscillation run"),
                            message = "Are you sure you want to write the oscillation run ($names) to the binary?",
                            writes = plan.batch,
                            isOscillationRun = true,
                            runGain = gainValue
                        )
                    )
                }
            }
        }
    }

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        state.writeBlockReason?.let { reason ->
            _uiState.update { it.copy(writeOutcome = BinWriteOutcome.Error(reason)) }
            return
        }
        val writes = state.writes
        if (writes.isEmpty()) return
        val targetFile = targetBinFile(writeTarget)
        if (targetFile != null) {
            val checkErr = runCatching { session.binWriter.checkBatch(targetFile, writes) }.exceptionOrNull()
            if (checkErr != null) {
                _uiState.update {
                    it.copy(writeOutcome = BinWriteOutcome.Error(checkErr.message ?: checkErr.javaClass.simpleName))
                }
                return
            }
        }
        val names = writes.joinToString(" and ") { it.first.tableName }
        _uiState.update {
            it.copy(
                writeOutcome = null,
                pendingWrite = PidGainsPendingWrite(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(names),
                    message = "Are you sure you want to write $names to the binary?",
                    writes = writes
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
        val outcome = try {
            val target = pending.target
            if (target != session.binWriter.resolveWriteTarget()) {
                BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
            } else {
                val targetFile = targetBinFile(target)
                if (targetFile != null) {
                    session.binWriter.checkBatch(targetFile, pending.writes)
                }
                session.binWriter.writeBatchToDraft(pending.writes, asked = target)
            }
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        _uiState.update { state ->
            val rev = when (val t = pending.target) {
                is WriteTarget.ToDraft -> t.draft.number
                is WriteTarget.ToNewDraft -> t.number
                is WriteTarget.Refused -> null
            }
            val writtenOsc = if (outcome is BinWriteOutcome.Success && pending.isOscillationRun && rev != null && pending.runGain != null) {
                rev to pending.runGain
            } else state.lastWrittenOscRun
            state.copy(writeOutcome = outcome, lastWrittenOscRun = writtenOsc)
        }
        return outcome
    }

    fun clearSuccessOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    override fun close() {
        loadRun.incrementAndGet()
        loadJob?.cancel()
        viewModelScope.cancel()
    }

    private fun targetBinFile(target: WriteTarget): File? = when (target) {
        is WriteTarget.ToDraft -> target.draft.binFile
        is WriteTarget.ToNewDraft -> session.workspace.state.value.revisions.firstOrNull { it.number == target.parent }?.file
        is WriteTarget.Refused -> null
    }

    private fun readCalibrationLocked(): Boolean {
        val cal = session.calibration.state.value
        val has5120 = session.ecuModule.workflow.capabilities.has5120Hack
        val hack5120 = has5120 && session.settings.hack5120.value
        val spec = session.ecuModule.workflow.oscillationRun
        val tables = cal.tables

        val entries = buildList {
            // Dynamic P: ME7/MED9 LDRQ0DY, or MED17 KFLDRQ0.
            val q0 = resolveScaledView(session.calibration.findMap(CalibrationMapSlot.KFLDRQ0), tables, hack5120)
            val dy0 = Me7ProtectionMaps.resolve(tables, Me7MapSpec.LDRQ0DY, hack5120)
                ?: tables.firstOrNull { (d, m) -> SteadyGainMaps.matchesSymbol(d, "LDRQ0DY") && m.zAxis.any { it.isNotEmpty() } }
            when {
                dy0 != null -> add(PidGainEntry(dy0.first.tableName.trim(), PidGainRole.DYNAMIC_P, dy0))
                q0 != null -> add(PidGainEntry("KFLDRQ0", PidGainRole.DYNAMIC_P, q0))
            }
            // Dynamic I: 2D KFLDRQ1 (keeps optimizer), or 1D LDRQ1DY (file-only, per Captain point 3).
            val q1 = resolveScaledView(session.calibration.findMap(CalibrationMapSlot.KFLDRQ1), tables, hack5120)
            val dy1 = Me7ProtectionMaps.resolve(tables, Me7MapSpec.LDRQ1DY, hack5120)
                ?: tables.firstOrNull { (d, m) -> SteadyGainMaps.matchesSymbol(d, "LDRQ1DY") && m.zAxis.any { it.isNotEmpty() } }
            when {
                q1 != null -> add(PidGainEntry("KFLDRQ1", PidGainRole.DYNAMIC_I, q1))
                dy1 != null -> add(PidGainEntry(dy1.first.tableName.trim(), PidGainRole.DYNAMIC_I, dy1))
            }
            // Dynamic D: KFLDRQ2.
            val q2 = resolveScaledView(session.calibration.findMap(CalibrationMapSlot.KFLDRQ2), tables, hack5120)
                ?: Me7ProtectionMaps.resolve(tables, Me7MapSpec.KFLDRQ2, hack5120)
            if (q2 != null) add(PidGainEntry("KFLDRQ2", PidGainRole.DYNAMIC_D, q2))
        }

        val norm = session.ecuModule.mapCatalog.normalizeOptimizerMaps(
            mapList = tables,
            kfldimxPair = null,
            kfurlPair = null,
            kfldrq0Pair = entries.firstOrNull { it.role == PidGainRole.DYNAMIC_P && it.table.second.xAxis.size > 1 && it.table.second.yAxis.size > 1 }?.table,
            kfldrq1Pair = entries.firstOrNull { it.role == PidGainRole.DYNAMIC_I && it.table.second.xAxis.size > 1 && it.table.second.yAxis.size > 1 }?.table,
            kfldrq2Pair = entries.firstOrNull { it.role == PidGainRole.DYNAMIC_D }?.table,
            hack5120 = hack5120,
            autoDetect5120FromBin = false,
            preferExplicitPairs = true
        )
        val normalizedPidMaps = buildMap {
            for (entry in entries) {
                val nm = when (entry.role) {
                    PidGainRole.DYNAMIC_P -> if (entry.table.second.xAxis.size > 1 && entry.table.second.yAxis.size > 1) norm.kfldrq0 else null
                    PidGainRole.DYNAMIC_I -> if (entry.table.second.xAxis.size > 1 && entry.table.second.yAxis.size > 1) norm.kfldrq1 else null
                    PidGainRole.DYNAMIC_D -> norm.kfldrq2
                }
                if (nm != null && nm.forAnalysis != null) put(entry.symbol, nm)
            }
        }

        val steadyMaps = SteadyGainMaps.resolve(tables, hack5120, spec)
        val steadyPToReal = SteadyGainMaps.toRealScale(steadyMaps.steadyP?.first, has5120 && hack5120)
        val steadyIToReal = SteadyGainMaps.toRealScale(steadyMaps.steadyI?.first, has5120 && hack5120)
        val pDefForScale = entries.firstOrNull { it.role == PidGainRole.DYNAMIC_P }?.table?.first
        val pSlopeForScale = pDefForScale?.let { Hack5120Mode.linearSlope(it.zAxis) }
        val dynamicToReal = buildMap {
            for (entry in entries) {
                val scale = when (entry.role) {
                    PidGainRole.DYNAMIC_P, PidGainRole.DYNAMIC_I ->
                        if (has5120) SteadyGainMaps.toRealScale(entry.table.first, hack5120) else 1.0
                    PidGainRole.DYNAMIC_D -> {
                        val dSlope = Hack5120Mode.linearSlope(entry.table.first.zAxis)
                        when {
                            !has5120 -> 1.0
                            hack5120 -> normalizedPidMaps[entry.symbol]?.zScale ?: SteadyGainMaps.toRealScale(entry.table.first, true)
                            pSlopeForScale != null && dSlope != null && pSlopeForScale > 0.035 &&
                                abs(dSlope * 2.0 - pSlopeForScale) <= pSlopeForScale * 0.1 -> 2.0
                            else -> 1.0
                        }
                    }
                }
                put(entry.symbol, scale)
            }
        }
        val factorState = GainFactors.resolve(spec?.gainFactors, tables)
        val kfldrl = session.calibration.findMap(CalibrationMapSlot.KFLDRL)
        val kfldimx = session.calibration.findMap(CalibrationMapSlot.KFLDIMX)
        val idTables = listOf(kfldrl, kfldimx) + entries.map { it.table } + steadyMaps.steadyP + steadyMaps.steadyI +
            steadyMaps.limiters.map { it.table }
        val next = BoostCalibrationIdentity.of(cal, idTables)
        val previous = identity
        val hackChanged = lastHack5120 != null && lastHack5120 != hack5120
        if (next == previous && !hackChanged) return false
        identity = next
        lastHack5120 = hack5120
        val continuesEditor = !hackChanged && previous != null && previous.bin != next.bin && previous.maps == next.maps &&
            previous.sameEditorSources(next, cal.firstDraftWrite)
        if (continuesEditor) {
            if (loadJob?.isActive == true) {
                loadRun.incrementAndGet()
                loadJob?.cancel()
                loadedKey = null
            } else {
                loadedKey = loadedKey?.takeIf { it.identity == previous }?.copy(identity = next)
            }
            return true
        }
        if (previous != null && (previous.maps.take(2) != next.maps.take(2) || !previous.sameSources(next))) {
            kfldimxAxisChoice = 0
        }
        loadRun.incrementAndGet()
        loadJob?.cancel()
        loadedKey = null
        waitingKey = null
        val defaultGain = steadyMaps.steadyP?.second?.zAxis?.firstOrNull()?.firstOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 }?.times(steadyPToReal)?.let(::formatGain).orEmpty()
        val sameSources = !hackChanged && previous != null && previous.sameEditorSources(next, cal.firstDraftWrite)
        _uiState.update {
            val declined = if (sameSources) declinedAcrossWrite(it, entries) else emptyMap()
            recomputeDynamic(
                it.copy(
                    entries = entries,
                    normalizedPidMaps = normalizedPidMaps,
                    dynamicToReal = dynamicToReal,
                    steadyPToReal = steadyPToReal,
                    steadyIToReal = steadyIToReal,
                    hasKfldrl = kfldrl != null,
                    hasKfldimx = kfldimx != null,
                    oscillationSpec = spec,
                    steadyMaps = steadyMaps,
                    factorState = factorState,
                    gainForRunText = it.gainForRunText.ifBlank { defaultGain },
                    writeBlockReason = session.ecuModule.workflow.ldrpidWriteBlockedReason(kfldrl?.first, kfldimx?.first),
                    optimization = null,
                    edited = it.edited.filterKeys(declined::containsKey),
                    declined = declined,
                    tracking = emptyList(),
                    oscillationResult = null,
                    steadyResult = null,
                    showProgress = false,
                    loadError = null,
                    pendingWrite = null
                )
            )
        }
        return false
    }

    /** Maps typed back to the file's values that the new tables [next] leave as they were. */
    private fun declinedAcrossWrite(
        state: PidGainsUiState,
        next: List<PidGainEntry>
    ): Map<String, PidDeclinedSuggestion> = buildMap {
        for ((symbol, typed) in state.edited) {
            val (oldDef, oldMap) = state.maps[symbol] ?: continue
            val (newDef, newMap) = next.firstOrNull { it.symbol == symbol }?.table ?: continue
            if (oldDef != newDef || !typed.zAxis.contentDeepEquals(oldMap.zAxis) ||
                !newMap.zAxis.contentDeepEquals(oldMap.zAxis)
            ) continue
            val declined = state.declined[symbol] ?: state.lastSuggested[symbol] ?: continue
            put(symbol, declined)
        }
    }

    private fun resolveScaledView(
        chosen: Pair<TableDefinition, Map3d>?,
        tables: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean
    ): Pair<TableDefinition, Map3d>? {
        if (chosen == null) return null
        val (def, _) = chosen
        val addr = def.zAxis.address
        val name = def.tableName.trim()
        val sameAddrViews = tables.filter { (d, m) ->
            d.tableName.trim().equals(name, ignoreCase = true) &&
                d.zAxis.address == addr &&
                m.zAxis.any { it.isNotEmpty() } &&
                !Me7ProtectionMaps.isAxisOrPointerTable(d)
        }
        if (sameAddrViews.size <= 1) return chosen
        return if (hack5120) {
            sameAddrViews.minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY } ?: chosen
        } else {
            sameAddrViews.maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 } ?: chosen
        }
    }

    private fun filterLogFilesLocked(): List<File>? {
        if (logSignature == null || logFiles.isEmpty()) return emptyList()
        val ctx = runContext
        if (ctx?.holdsOscillationRun == true) {
            val rev = ctx.revision ?: return emptyList()
            return logFiles.filter { logsByRevision[it] == rev }
        }
        val fileRevs = logFiles.mapNotNull { logsByRevision[it] }
            .filter { it != UNASSIGNED_REVISION }
            .toSet()
        if (fileRevs.isEmpty()) return logFiles.toList()
        val checked = ctx?.checkedLogRevisions
        if (checked == null || !checked.containsAll(fileRevs)) {
            // Wait for LdrpidViewModel's SweepRead to classify every selected log's revision.
            return null
        }
        val excluded = ctx.runLogRevisions
        if (excluded.isEmpty()) return logFiles.toList()
        return logFiles.filterNot { file ->
            val rev = logsByRevision[file]
            rev != null && rev != UNASSIGNED_REVISION && rev in excluded
        }
    }

    private fun loadIfStale(keepEdits: Boolean = false) {
        synchronized(stateLock) {
            val ctx = runContext
            val holdsOsc = ctx?.holdsOscillationRun == true
            val hack5120 = session.settings.hack5120.value
            val kfldrl = session.calibration.findMap(CalibrationMapSlot.KFLDRL)
            val kfldimx = session.calibration.findMap(CalibrationMapSlot.KFLDIMX)?.let { own ->
                val conflicts = kfldimxAxisConflicts(session.calibration.state.value.tables, own)
                scaledKfldimx(own, conflicts.getOrNull(kfldimxAxisChoice - 1))
            }
            val filteredFiles = filterLogFilesLocked()
            val canLoadLogs = logSignature != null && kfldrl != null && kfldimx != null && _uiState.value.writeBlockReason == null
            if (filteredFiles == null && canLoadLogs) {
                val pendingKey = LoadKey(
                    logSignature = logSignature,
                    filteredFiles = emptyList(),
                    identity = identity,
                    kfldimxAxisChoice = kfldimxAxisChoice,
                    holdsOscillationRun = holdsOsc,
                    oscillationRevision = if (holdsOsc) ctx?.revision else null,
                    hack5120 = hack5120
                )
                val prevBase = waitingKey ?: loadedKey?.copy(filteredFiles = emptyList())
                val isNewChange = pendingKey != prevBase
                waitingKey = pendingKey
                loadRun.incrementAndGet()
                loadJob?.cancel()
                lastOperatingPoints = emptyList()
                _uiState.update {
                    recomputeDynamic(
                        it.copy(
                            optimization = null,
                            edited = if (!keepEdits && isNewChange) it.edited.filterKeys(it.declined::containsKey) else it.edited,
                            tracking = emptyList(),
                            oscillationResult = null,
                            steadyResult = null,
                            showProgress = true,
                            loadError = null,
                            pendingWrite = null
                        )
                    )
                }
                return
            }
            val resolvedFiles = filteredFiles.orEmpty()
            val key = LoadKey(
                logSignature = logSignature,
                filteredFiles = resolvedFiles,
                identity = identity,
                kfldimxAxisChoice = kfldimxAxisChoice,
                holdsOscillationRun = holdsOsc,
                oscillationRevision = if (holdsOsc) ctx?.revision else null,
                hack5120 = hack5120
            )
            val baseKey = key.copy(filteredFiles = emptyList())
            val wasWaiting = waitingKey != null
            val settled = waitingKey == baseKey
            waitingKey = null
            val sameKey = key == loadedKey
            if (sameKey && !wasWaiting) return
            val sameBaseAsLoaded = loadedKey?.copy(filteredFiles = emptyList()) == baseKey
            val onlyFilesDiffer = loadedKey != null && sameBaseAsLoaded && !sameKey
            val preserveEdits = keepEdits || sameKey || (settled && !onlyFilesDiffer)
            loadedKey = key
            val runId = loadRun.incrementAndGet()
            loadJob?.cancel()
            lastOperatingPoints = emptyList()
            _uiState.update {
                recomputeDynamic(
                    it.copy(
                        hasLogs = if (filteredFiles != null) resolvedFiles.isNotEmpty() else it.hasLogs,
                        optimization = null,
                        edited = if (preserveEdits) it.edited else it.edited.filterKeys(it.declined::containsKey),
                        tracking = emptyList(),
                        oscillationResult = null,
                        steadyResult = null,
                        showProgress = false,
                        loadError = null,
                        pendingWrite = null
                    )
                )
            }
            if (!canLoadLogs || resolvedFiles.isEmpty()) return
            _uiState.update { it.copy(showProgress = true) }
            val state = _uiState.value
            loadJob = load(
                runId, resolvedFiles, logLabel, state.entries, state.normalizedPidMaps, kfldrl!!, kfldimx!!,
                holdsOsc, state.steadyMaps, state.oscillationSpec, state.factorState
            )
        }
    }

    private fun recomputeDynamic(state: PidGainsUiState): PidGainsUiState {
        if (state.holdsOscillationRun) {
            return state.copy(dynamicSuggestions = emptyMap(), dynamicMethods = emptyMap())
        }
        val sweep = state.sweepInputs
        val hasBaseline = sweep?.hasBaselineRun == true
        val emax = if (sweep != null && hasBaseline) {
            DynamicGains.emaxHpa(sweep.fullLoadOverAmbientHpa, sweep.baseOverAmbientHpa)
        } else null
        val frPBase = emax?.let { DynamicGains.pGain(it) }
        val factorsOk = GainFactors.canApplyDynamicFr(state.factorState, lastOperatingPoints)
        val frP = if (hasBaseline && factorsOk) frPBase else null

        val suggestions = mutableMapOf<String, Map3d>()
        val methods = mutableMapOf<String, PidGainMethod>()
        var edited = state.edited
        var declined = state.declined
        val lastSuggested = state.lastSuggested.toMutableMap()

        // A declined suggestion that comes out differently has new inputs, so it is offered again. This is decided
        // here, before the D limit reads the P gain.
        fun suggest(symbol: String, map: Map3d, method: PidGainMethod) {
            suggestions[symbol] = map
            methods[symbol] = method
            // The optimizer only stands in while Boost Control reads its sweep again.
            if (method != PidGainMethod.OPTIMIZER || lastSuggested[symbol]?.method != PidGainMethod.FR_SWEEP) {
                lastSuggested[symbol] = PidDeclinedSuggestion(method, map)
            }
            val past = declined[symbol] ?: return
            // A decline made under FR_SWEEP holds while the optimizer or nothing stands in, as right after a write,
            // before Boost Control has read the sweep again.
            val comparable = method == past.method ||
                (past.method == PidGainMethod.OPTIMIZER && method == PidGainMethod.FR_SWEEP)
            if (comparable && !map.zAxis.contentDeepEquals(past.suggestion.zAxis)) {
                edited = edited - symbol
                declined = declined - symbol
            }
        }

        val pEntry = state.entries.firstOrNull { it.role == PidGainRole.DYNAMIC_P }
        val pScale = pEntry?.let { state.dynamicToReal[it.symbol] } ?: 1.0
        var pMapForD: Map3d? = pEntry?.table?.second?.let { scaleZ(it, pScale) }
        var pIs2d = pEntry?.let { state.is2d(it.table.second) } == true
        var pRpmOnX = pEntry?.let { EcuCalibrationSnapshot.isRpmOnXAxis(it.table.second) } == true
        var pDevScale = pEntry?.let { deviationHpaPerUnit(it.table.first) } ?: 1.0

        for (entry in state.entries) {
            when (entry.role) {
                PidGainRole.DYNAMIC_P -> {
                    val is2dMap = state.is2d(entry.table.second)
                    if (frP != null) {
                        val realFileP = scaleZ(entry.table.second, pScale)
                        val realLowered = lowerDynamicP(realFileP, frP, state.factorState, lastOperatingPoints, pRpmOnX)
                        val suggestion = stored(entry, scaleZ(realLowered, 1.0 / pScale))
                        suggest(entry.symbol, suggestion, PidGainMethod.FR_SWEEP)
                        // The D limit follows the P gain the same write stores.
                        pMapForD = scaleZ(edited[entry.symbol]?.let { stored(entry, it) } ?: suggestion, pScale)
                    } else if (is2dMap && state.optimization?.suggestedKfldrq0 != null) {
                        suggest(entry.symbol, stored(entry, state.optimization.suggestedKfldrq0!!), PidGainMethod.OPTIMIZER)
                    } else {
                        methods[entry.symbol] = PidGainMethod.FILE_ONLY
                    }
                }
                PidGainRole.DYNAMIC_I -> {
                    val is2dMap = state.is2d(entry.table.second)
                    if (is2dMap && state.optimization?.suggestedKfldrq1 != null) {
                        suggest(entry.symbol, stored(entry, state.optimization.suggestedKfldrq1!!), PidGainMethod.OPTIMIZER)
                    } else {
                        // 1D LDRQ1DY has no FR formula: file-only, never suggested or written.
                        methods[entry.symbol] = PidGainMethod.FILE_ONLY
                    }
                }
                PidGainRole.DYNAMIC_D -> {
                    if (frP != null) {
                        val dDef = entry.table.first
                        val normD = state.normalizedPidMaps[entry.symbol]
                        val dScale = state.dynamicToReal[entry.symbol] ?: 1.0
                        val normZScale = normD?.zScale ?: 1.0
                        val baseDMap = normD?.forAnalysis ?: entry.table.second
                        val dMap = scaleZ(baseDMap, dScale / normZScale)
                        val dRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(dMap)
                        val devScale = deviationHpaPerUnit(dDef)
                        // Captain point 1: KFLDRQ2 with a 0 % baseline uses min(file, FR cap) directly,
                        // NOT starting from PidGainOptimizer.
                        val capped = DynamicGains.dGainCap(
                            kfldrq2 = dMap,
                            pGainAtRpm = { rpm, devHpa ->
                                val baseP = when {
                                    pMapForD != null && pIs2d -> DynamicGains.interpolate2d(pMapForD, rpm, devHpa, pDevScale, pRpmOnX)
                                    pMapForD != null -> DynamicGains.interpolate1d(pMapForD, rpm, pRpmOnX)
                                    else -> frP
                                }
                                val ratio = GainFactors.minF0OverF2(state.factorState, lastOperatingPoints, rpm) ?: 1.0
                                baseP * ratio
                            },
                            deviationHpaPerUnit = devScale,
                            rpmOnXAxis = dRpmOnX
                        )
                        val cappedInNormScale = scaleZ(capped, normZScale / dScale)
                        val suggestion = stored(entry, normD?.writeDenormalize(cappedInNormScale) ?: cappedInNormScale)
                        suggest(entry.symbol, suggestion, PidGainMethod.FR_SWEEP)
                    } else if (state.optimization?.suggestedKfldrq2 != null) {
                        suggest(entry.symbol, stored(entry, state.optimization.suggestedKfldrq2!!), PidGainMethod.OPTIMIZER)
                    } else {
                        methods[entry.symbol] = PidGainMethod.FILE_ONLY
                    }
                }
            }
        }
        return state.copy(
            dynamicSuggestions = suggestions,
            dynamicMethods = methods,
            edited = edited,
            declined = declined,
            lastSuggested = lastSuggested.filterKeys(edited::containsKey)
        )
    }

    /**
     * [map] as the BIN reads it back once written. The writer truncates to the step of the definition in use, so a
     * limit is never exceeded and a written suggestion equals the file.
     */
    private fun stored(entry: PidGainEntry, map: Map3d): Map3d {
        val axis = entry.table.first.zAxis
        return Map3d(
            map.xAxis.clone(),
            map.yAxis.clone(),
            Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> session.binWriter.storedValue(axis, map.zAxis[r][c]) } }
        )
    }

    private fun scaleZ(map: Map3d, factor: Double): Map3d {
        if (factor == 1.0) return map
        return Map3d(
            map.xAxis.clone(),
            map.yAxis.clone(),
            Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> map.zAxis[r][c] * factor } }
        )
    }

    private fun lowerDynamicP(
        file: Map3d,
        frPBase: Double,
        factorState: GainFactors.State,
        points: List<GainFactors.OperatingPoint>,
        rpmOnXAxis: Boolean
    ): Map3d {
        if (factorState is GainFactors.State.None) {
            return DynamicGains.lowered(file, frPBase)
        }
        val nextZ = Array(file.zAxis.size) { row ->
            val src = file.zAxis[row]
            Array(src.size) { col ->
                val current = src[col]
                if (!current.isFinite() || current <= 0.0) return@Array current
                val rpm = if (rpmOnXAxis) file.xAxis.getOrNull(col) else file.yAxis.getOrNull(row)
                val maxF0 = rpm?.let { GainFactors.maxF0(factorState, points, it) } ?: return@Array current
                minOf(current, frPBase / maxF0)
            }
        }
        return Map3d(file.xAxis.clone(), file.yAxis.clone(), nextZ)
    }

    private fun load(
        runId: Long,
        files: List<File>,
        label: String,
        entries: List<PidGainEntry>,
        normalizedPidMaps: Map<String, EcuMapCatalog.NormalizedPidMap>,
        kfldrl: Pair<TableDefinition, Map3d>,
        kfldimx: Pair<TableDefinition, Map3d>,
        holdsOscillationRun: Boolean,
        steadyMaps: SteadyGainMaps,
        spec: OscillationSpec?,
        factorState: GainFactors.State
    ): Job = viewModelScope.launch {
        try {
            fun rowsByRpm(map: Map3d) = if (EcuCalibrationSnapshot.isRpmOnXAxis(map)) Map3d.transpose(map) else map
            val drl = rowsByRpm(kfldrl.second)
            val imx = rowsByRpm(kfldimx.second)
            val logs = session.logs.parseLdrpidLogs(
                ecuModule = session.ecuModule,
                files = files,
                label = label,
                emptyMessage = null,
                kfldimxXSlope = BoostControlProposal.loadAxisSlope(kfldimx),
                carIs5120 = session.settings.hack5120.value
            )
            ensureActive()
            val pressureScale = 1.0 / BoostControlProposal.pressureUnitOf(logs.me7FormatValues)
            val operatingPoints = extractOperatingPoints(logs.me7FormatValues, pressureScale)

            if (holdsOscillationRun) {
                val (oscResult, steadyResult, tracking) = withContext(session.dispatchers.default) {
                    val pulls = extractOscillationPulls(logs.me7FormatValues, pressureScale)
                    val stepHpa = estimateSignalStepHpa(pulls.map { it.first }, pressureScale)
                    val (bestIdx, detected) = OscillationDetector.detectBestPullWithIndex(
                        pulls.map { it.first }, signalStepHpa = stepHpa
                    )
                    val kkrit = steadyMaps.criticalGain(_uiState.value.steadyPToReal)
                    val t0 = spec?.sampleTimeSec
                    val steady = if (detected is OscillationDetector.Result.Periodic && kkrit != null && t0 != null) {
                        val pts = pulls.getOrNull(bestIdx)?.second.orEmpty()
                        GainFactors.steadyFromOscillation(kkrit, detected.periodSec, t0, factorState, pts)
                    } else null
                    Triple(detected, steady, BoostTracking.perRpm(logs.me7FormatValues, drl.yAxis))
                }
                synchronized(stateLock) {
                    if (runId != loadRun.get()) return@synchronized
                    lastOperatingPoints = operatingPoints
                    _uiState.update { state ->
                        val nextGainText = if (oscResult is OscillationDetector.Result.Refused) {
                            val kkrit = steadyMaps.criticalGain(state.steadyPToReal)
                            if (kkrit != null && state.gainForRunText == formatGain(kkrit)) {
                                formatGain(kkrit + 0.5)
                            } else state.gainForRunText
                        } else state.gainForRunText
                        state.copy(
                            optimization = null,
                            dynamicSuggestions = emptyMap(),
                            dynamicMethods = emptyMap(),
                            oscillationResult = oscResult,
                            steadyResult = steadyResult,
                            tracking = tracking,
                            gainForRunText = nextGainText,
                            showProgress = false
                        )
                    }
                }
                return@launch
            }

            val (optimization, tracking) = withContext(session.dispatchers.default) {
                fun normFor(role: PidGainRole): EcuMapCatalog.NormalizedPidMap? =
                    entries.firstOrNull { it.role == role }?.let { normalizedPidMaps[it.symbol] }

                fun gain(role: PidGainRole) = entries.firstOrNull {
                    it.role == role && (role == PidGainRole.DYNAMIC_D || (it.table.second.xAxis.size > 1 && it.table.second.yAxis.size > 1))
                }?.let { entry ->
                    val (definition, map) = entry.table
                    val norm = normalizedPidMaps[entry.symbol]
                    val analysis = norm?.forAnalysis ?: map
                    val zScale = norm?.zScale ?: 1.0
                    PidGainMap(analysis, session.binWriter.encodableRange(definition.zAxis)?.endInclusive?.times(zScale))
                }
                val rawOpt = optimizePidGains(
                    logs.me7FormatValues,
                    gain(PidGainRole.DYNAMIC_P),
                    gain(PidGainRole.DYNAMIC_I),
                    gain(PidGainRole.DYNAMIC_D),
                    drl, imx, session.context.family
                )
                val normP = normFor(PidGainRole.DYNAMIC_P)
                val normI = normFor(PidGainRole.DYNAMIC_I)
                val normD = normFor(PidGainRole.DYNAMIC_D)
                val denormOpt = rawOpt?.copy(
                    suggestedKfldrq0 = rawOpt.suggestedKfldrq0?.let { normP?.writeDenormalize(it) ?: it },
                    suggestedKfldrq1 = rawOpt.suggestedKfldrq1?.let { normI?.writeDenormalize(it) ?: it },
                    suggestedKfldrq2 = rawOpt.suggestedKfldrq2?.let { normD?.writeDenormalize(it) ?: it },
                    kfldrq0Delta = rawOpt.kfldrq0Delta?.let { normP?.denormalizeDelta(it) ?: it },
                    kfldrq1Delta = rawOpt.kfldrq1Delta?.let { normI?.denormalizeDelta(it) ?: it },
                    kfldrq2Delta = rawOpt.kfldrq2Delta?.let { normD?.denormalizeDelta(it) ?: it }
                )
                denormOpt to BoostTracking.perRpm(logs.me7FormatValues, drl.yAxis)
            }
            synchronized(stateLock) {
                if (runId != loadRun.get()) return@synchronized
                lastOperatingPoints = operatingPoints
                _uiState.update {
                    recomputeDynamic(
                        it.copy(
                            optimization = optimization,
                            tracking = tracking,
                            oscillationResult = null,
                            steadyResult = null,
                            showProgress = false
                        )
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (runId != loadRun.get()) return@launch
            _uiState.update { it.copy(loadError = "Error: ${e.message}", showProgress = false) }
        }
    }

    private fun extractOperatingPoints(
        values: Map<Header, List<Double>>,
        pressureScale: Double
    ): List<GainFactors.OperatingPoint> {
        val rpm = values[Header.RPM_COLUMN_HEADER].orEmpty()
        val throttle = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val gear = values[Header.SELECTED_GEAR_HEADER].orEmpty()
        val baro = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        val n = minOf(rpm.size, throttle.size)
        return buildList {
            for (i in 0 until n) {
                if (throttle[i] < 80.0 || !rpm[i].isFinite()) continue
                val g = gear.getOrNull(i)?.takeIf { it.isFinite() }
                val b = baro.getOrNull(i)?.takeIf { it.isFinite() && it > 0.0 }?.times(pressureScale)
                add(GainFactors.OperatingPoint(rpm[i], g, b))
            }
        }
    }

    private fun extractOscillationPulls(
        values: Map<Header, List<Double>>,
        pressureScale: Double
    ): List<Pair<List<OscillationDetector.Sample>, List<GainFactors.OperatingPoint>>> {
        val time = values[Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
        val rpm = values[Header.RPM_COLUMN_HEADER].orEmpty()
        val throttle = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val req = values[Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        val act = values[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val gear = values[Header.SELECTED_GEAR_HEADER].orEmpty()
        val baro = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        val n = minOf(req.size, act.size, throttle.size)
        if (n == 0) return emptyList()

        val pulls = mutableListOf<Pair<MutableList<OscillationDetector.Sample>, MutableList<GainFactors.OperatingPoint>>>()
        var currentSamples: MutableList<OscillationDetector.Sample>? = null
        var currentPoints: MutableList<GainFactors.OperatingPoint>? = null
        var prevTime: Double? = null

        for (i in 0 until n) {
            if (throttle[i] < 80.0) {
                currentSamples = null
                currentPoints = null
                prevTime = null
                continue
            }
            val t = time.getOrNull(i) ?: Double.NaN
            val dev = (req[i] - act[i]) * pressureScale
            val gapTooLarge = prevTime != null && t.isFinite() && prevTime.isFinite() && (t - prevTime) > 0.5
            if (currentSamples == null || currentPoints == null || gapTooLarge) {
                currentSamples = mutableListOf()
                currentPoints = mutableListOf()
                pulls += currentSamples to currentPoints
            }
            currentSamples.add(OscillationDetector.Sample(t, dev))
            val r = rpm.getOrNull(i) ?: Double.NaN
            val g = gear.getOrNull(i)?.takeIf { it.isFinite() }
            val b = baro.getOrNull(i)?.takeIf { it.isFinite() && it > 0.0 }?.times(pressureScale)
            currentPoints.add(GainFactors.OperatingPoint(r, g, b))
            prevTime = t
        }
        return pulls
    }

    private fun estimateSignalStepHpa(
        pulls: List<List<OscillationDetector.Sample>>,
        pressureScale: Double
    ): Double {
        val defaultStep = OscillationDetector.DEFAULT_SIGNAL_STEP_HPA * pressureScale
        var minStep = Double.POSITIVE_INFINITY
        for (pull in pulls) {
            val values = pull.map { it.deviationHpa }.filter { it.isFinite() }.distinct().sorted()
            for (i in 1 until values.size) {
                val diff = values[i] - values[i - 1]
                if (diff >= 0.5 && diff < minStep) minStep = diff
            }
        }
        return if (minStep.isFinite()) minOf(minStep, defaultStep) else defaultStep
    }

    private fun deviationHpaPerUnit(def: TableDefinition): Double {
        val unit = if (def.xAxis?.unit.equals("rpm", ignoreCase = true) ||
            def.xAxis?.unit.equals("upm", ignoreCase = true) ||
            def.xAxis?.unit.equals("1/min", ignoreCase = true)
        ) def.yAxis?.unit else def.xAxis?.unit
        return when (unit?.trim()?.lowercase(Locale.ROOT)) {
            "bar" -> 1000.0
            "kpa" -> 10.0
            "psi" -> 68.9476
            else -> 1.0
        }
    }

    private fun parseGain(text: String): Double? = text.trim().replace(',', '.').toDoubleOrNull()

    private fun formatGain(value: Double): String {
        val rounded = round(value * 100.0) / 100.0
        return if (abs(rounded - rounded.toLong()) < 1e-6) rounded.toLong().toString()
        else String.format(Locale.ROOT, "%.2f", rounded).trimEnd('0').trimEnd('.')
    }
}
