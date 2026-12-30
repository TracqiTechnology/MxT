package ui.screens.ldrpid

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract.Header
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.ldrpid.BaseBoostRatio
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.BoostTracking
import domain.model.ldrpid.IlimitMaps
import domain.model.ldrpid.kfldimxAxisConflicts
import domain.model.ldrpid.scaledKfldimx
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.PidGainOptimizer
import ecu.api.EcuMapCatalog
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
import domain.session.DynamicPidInputs
import domain.session.calculateDynamicPid
import domain.session.pidDynamicToReal
import domain.session.pidOperatingPoints
import domain.session.pidSweepInputs
import domain.session.readBoostIlimitChannelsWithFiles
import domain.session.storedPidGain
import domain.session.calculateDynamicPidOptimizer
import domain.session.resolvePidGainMaps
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

typealias PidGainMethod = domain.session.PidGainMethod
typealias PidGainRole = domain.session.PidGainRole
typealias PidGainEntry = domain.session.PidGainEntry
typealias PidSweepInputs = domain.session.PidSweepInputs
typealias PidDeclinedSuggestion = domain.session.PidDeclinedSuggestion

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
    val optimizerBlockReason: String? = null,
    /** Dynamic suggestions keyed by symbol. */
    val dynamicSuggestions: Map<String, Map3d> = emptyMap(),
    val dynamicMethods: Map<String, PidGainMethod> = emptyMap(),
    /** A gain map as the tuner typed it over the suggestion. */
    val edited: Map<String, Map3d> = emptyMap(),
    /** Entries of [edited] kept across a write for as long as the suggestion stays the one that was declined. */
    val declined: Map<String, PidDeclinedSuggestion> = emptyMap(),
    /** What was last suggested for each entry of [edited], also while Boost Control reads its sweep again. */
    val lastSuggested: Map<String, PidDeclinedSuggestion> = emptyMap(),
    val tracking: List<BoostTracking.Row> = emptyList(),
    val binLoaded: Boolean = true,
    val binReading: Boolean = false,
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

    /** True when any 1-D dynamic P map needs a 0 % baseline (e.g., ME7 1D LDRQ0DY). */
    val activeNeedsBaseline: Boolean
        get() = !hasBaselineRun && !holdsOscillationRun && entries.any { entry ->
            entry.role == PidGainRole.DYNAMIC_P && !is2d(entry.table.second)
        }

    /** True when a 1-D dynamic I map has logs loaded without any load step to fit from. */
    fun noLoadStepsFor(symbol: String): Boolean {
        val entry = entries.firstOrNull { it.symbol == symbol } ?: return false
        return entry.role == PidGainRole.DYNAMIC_I &&
            !is2d(entry.table.second) &&
            hasLogs &&
            !holdsOscillationRun &&
            optimization != null &&
            optimization.loadStepCount == 0
    }

    /** Every gain map is typeable; unmoved maps stay out of [writes]. */
    fun isFileOnly(symbol: String): Boolean = false

    fun method(symbol: String): PidGainMethod = dynamicMethods[symbol] ?: PidGainMethod.FILE_ONLY

    fun suggested(symbol: String): Map3d? {
        if (holdsOscillationRun) return null
        return dynamicSuggestions[symbol]
    }

    /** What is written for [symbol]: what was typed, else the suggestion. */
    fun calculated(symbol: String): Map3d? = edited[symbol] ?: suggested(symbol)

    /** Maps that differ from the file's (dynamic + steady restore when leaving an oscillation run). */
    val writes: List<Pair<TableDefinition, Map3d>>
        get() = buildList {
            val seenDefs = mutableSetOf<TableDefinition>()
            for (entry in entries) {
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
            return entries.map { it.table.first.tableName }
        }

    fun changed(symbol: String, row: Int, column: Int): Boolean {
        val current = maps[symbol]?.second?.zAxis?.getOrNull(row)?.getOrNull(column) ?: return false
        val next = calculated(symbol)?.zAxis?.getOrNull(row)?.getOrNull(column) ?: return false
        return next != current
    }

    /** Base steady-gain values shown beside the oscillation result table when leaving a run. */
    val baseSteadyP: Map3d? get() = runContext?.history?.oscillationBase?.maps?.steadyGains?.steadyP?.second
    val baseSteadyI: Map3d? get() = runContext?.history?.oscillationBase?.maps?.steadyGains?.steadyI?.second

    internal fun is2d(map: Map3d): Boolean = map.xAxis.size > 1 && map.yAxis.size > 1
}

/** The PID page uses the same sweep pressures as the background scan. */
internal fun LdrpidUiState.pidSweepInputs(): PidSweepInputs? =
    proposal?.sweepCurve?.let { curve ->
        pidSweepInputs(curve, tracking, fixedDuty?.pressureHpaPerUnit ?: 1.0, 0 in sweep.runs, measuredBaselineEdits)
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
    private var optimizerBlockReason: String? = null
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
        val hack5120: Boolean,
        val optimizerBlockReason: String?,
        val minThrottleAngle: Double,
    )

    private val _uiState = MutableStateFlow(PidGainsUiState())
    val uiState: StateFlow<PidGainsUiState> = _uiState.asStateFlow()

    init {
        synchronized(stateLock) { readCalibrationLocked() }
        viewModelScope.launch {
            session.calibration.state.collectLatest { cal ->
                val keepEdits = synchronized(stateLock) { readCalibrationLocked(cal) }
                loadIfStale(keepEdits)
            }
        }
        viewModelScope.launch {
            session.settings.hack5120.collectLatest {
                val keepEdits = synchronized(stateLock) { readCalibrationLocked() }
                loadIfStale(keepEdits)
            }
        }
        viewModelScope.launch {
            session.settings.optimizerSettings.collectLatest {
                loadIfStale(keepEdits = true)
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
                    state.steadyMaps.steadyP?.let { (def, map) ->
                        map.zAxis.firstOrNull()?.firstOrNull()
                            ?.takeIf { it.isFinite() && it > 0.0 }
                            ?.times(state.steadyPToReal)
                            ?.let { formatGain(storableGain(it, def, state.steadyPToReal)) }
                    }.orEmpty()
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
                recomputeDynamic(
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
            val next = storableGain(maxOf(0.0, current + delta), state.steadyMaps.steadyP?.first, state.steadyPToReal)
            state.copy(gainForRunText = formatGain(next), writeOutcome = null)
        }
    }

    fun onToolLogsChanged(
        signature: String?,
        files: List<File>,
        label: String?,
        hasLogs: Boolean,
        logsByRevision: Map<File, Int> = emptyMap(),
        optimizerBlockReason: String? = null,
    ) {
        val keepEdits = synchronized(stateLock) {
            val nextSignature = signature?.takeIf { hasLogs && files.isNotEmpty() }
            if (nextSignature != logSignature) _uiState.update { it.copy(declined = emptyMap(), lastSuggested = emptyMap()) }
            val comparisonChanged = nextSignature == logSignature && this.optimizerBlockReason != optimizerBlockReason
            logSignature = nextSignature
            this.optimizerBlockReason = optimizerBlockReason
            logFiles = files
            logLabel = label.orEmpty()
            this.logsByRevision = logsByRevision
            _uiState.update { it.copy(hasLogs = hasLogs && files.isNotEmpty()) }
            comparisonChanged
        }
        loadIfStale(keepEdits)
    }

    fun requestOscillationRunWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        (state.writeBlockReason ?: baseBoostRatioRefusal(writeTarget))?.let { reason ->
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
        (state.writeBlockReason ?: baseBoostRatioRefusal(writeTarget))?.let { reason ->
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
            val kfvplguRefusal = baseBoostRatioRefusal(target)
            if (target != session.binWriter.resolveWriteTarget()) {
                BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
            } else if (kfvplguRefusal != null) {
                BinWriteOutcome.Error(kfvplguRefusal)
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

    private fun readCalibrationLocked(
        cal: domain.port.CalibrationState = session.calibration.state.value
    ): Boolean {
        val has5120 = session.ecuModule.workflow.capabilities.has5120Hack
        val hack5120 = has5120 && session.settings.hack5120.value
        val spec = session.ecuModule.workflow.oscillationRun
        val tables = cal.tables
        val findInSnapshot: (CalibrationMapSlot) -> Pair<TableDefinition, Map3d>? = { slot ->
            session.calibration.findMapByStorageKey(slot.storageKey, tables)
        }

        val (entries, normalizedPidMaps) = resolvePidGainMaps(
            tables, session.ecuModule.mapCatalog, hack5120, findInSnapshot,
        )

        val steadyMaps = SteadyGainMaps.resolve(tables, hack5120, spec)
        val steadyPToReal = SteadyGainMaps.toRealScale(steadyMaps.steadyP?.first, has5120 && hack5120)
        val steadyIToReal = SteadyGainMaps.toRealScale(steadyMaps.steadyI?.first, has5120 && hack5120)
        val dynamicToReal = pidDynamicToReal(entries, normalizedPidMaps, has5120, hack5120)
        val factorState = GainFactors.resolve(spec?.gainFactors, tables)
        val kfldrl = findInSnapshot(CalibrationMapSlot.KFLDRL)
        val kfldimx = findInSnapshot(CalibrationMapSlot.KFLDIMX)
        val idTables = listOf(kfldrl, kfldimx) + entries.map { it.table } + steadyMaps.steadyP + steadyMaps.steadyI +
            steadyMaps.limiters.map { it.table }
        val next = BoostCalibrationIdentity.of(cal, idTables)
        val previous = identity
        val hackChanged = lastHack5120 != null && lastHack5120 != hack5120
        val binChanged = _uiState.value.binLoaded != cal.binLoaded || _uiState.value.binReading != cal.isReading
        if (next == previous && !hackChanged) {
            if (binChanged) {
                _uiState.update { it.copy(binLoaded = cal.binLoaded, binReading = cal.isReading) }
            }
            return false
        }
        identity = next
        lastHack5120 = hack5120
        val continuesEditor = !hackChanged && previous != null && previous.bin != next.bin && previous.maps == next.maps &&
            previous.sameEditorSources(next, cal.firstDraftWrite)
        if (continuesEditor) {
            if (binChanged) {
                _uiState.update { it.copy(binLoaded = cal.binLoaded, binReading = cal.isReading) }
            }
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
        val defaultGain = steadyMaps.steadyP?.let { (def, map) ->
            map.zAxis.firstOrNull()?.firstOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.times(steadyPToReal)
                ?.let { formatGain(storableGain(it, def, steadyPToReal)) }
        }.orEmpty()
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
                    binLoaded = cal.binLoaded,
                    binReading = cal.isReading,
                    hasKfldrl = kfldrl != null,
                    hasKfldimx = kfldimx != null,
                    oscillationSpec = spec,
                    steadyMaps = steadyMaps,
                    factorState = factorState,
                    gainForRunText = it.gainForRunText.ifBlank { defaultGain },
                    writeBlockReason = session.ecuModule.workflow.ldrpidWriteBlockedReason(kfldrl?.first, kfldimx?.first)
                        ?: BaseBoostRatio.refusal(tables, cal.allTableDefinitions),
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
            val optimizerBlock = optimizerBlockReason.takeUnless { holdsOsc }
            val hack5120 = session.settings.hack5120.value
            val kfldrl = session.calibration.findMap(CalibrationMapSlot.KFLDRL)
            val kfldimx = session.calibration.findMap(CalibrationMapSlot.KFLDIMX)?.let { own ->
                val conflicts = kfldimxAxisConflicts(session.calibration.state.value.tables, own)
                scaledKfldimx(own, conflicts.getOrNull(kfldimxAxisChoice - 1))
            }
            val filteredFiles = filterLogFilesLocked()
            val minThrottleAngle = session.settings.optimizerSettings.value.minThrottleAngle
            val canLoadLogs = logSignature != null && kfldrl != null && kfldimx != null && _uiState.value.writeBlockReason == null
            if (filteredFiles == null && canLoadLogs) {
                val pendingKey = LoadKey(
                    logSignature = logSignature,
                    filteredFiles = emptyList(),
                    identity = identity,
                    kfldimxAxisChoice = kfldimxAxisChoice,
                    holdsOscillationRun = holdsOsc,
                    oscillationRevision = if (holdsOsc) ctx?.revision else null,
                    hack5120 = hack5120,
                    optimizerBlockReason = optimizerBlock,
                    minThrottleAngle = minThrottleAngle,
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
                            optimizerBlockReason = optimizerBlock,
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
                hack5120 = hack5120,
                optimizerBlockReason = optimizerBlock,
                minThrottleAngle = minThrottleAngle,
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
                        optimizerBlockReason = optimizerBlock.takeIf { canLoadLogs && resolvedFiles.isNotEmpty() },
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
                holdsOsc, state.steadyMaps, state.oscillationSpec, state.factorState, optimizerBlock,
                minThrottleAngle,
            )
        }
    }

    private fun recomputeDynamic(state: PidGainsUiState): PidGainsUiState {
        val result = calculateDynamicPid(
            DynamicPidInputs(
                state.entries, state.normalizedPidMaps, state.dynamicToReal, state.optimization,
                state.sweepInputs, state.factorState, state.edited, state.declined, state.holdsOscillationRun, state.lastSuggested,
            ),
            lastOperatingPoints,
            session.binWriter::storedValue,
        )
        return state.copy(
            dynamicSuggestions = result.dynamicSuggestions,
            dynamicMethods = result.dynamicMethods,
            edited = result.edited,
            declined = result.declined,
            lastSuggested = result.lastSuggested,
        )
    }

    private fun stored(entry: PidGainEntry, map: Map3d): Map3d =
        storedPidGain(entry, map, session.binWriter::storedValue)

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
        factorState: GainFactors.State,
        optimizerBlockReason: String?,
        minThrottleAngle: Double,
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
                carIs5120 = session.settings.hack5120.value,
                minThrottleAngle = minThrottleAngle,
            )
            ensureActive()
            val pressureScale = 1.0 / BoostControlProposal.pressureUnitOf(logs.me7FormatValues)
            val operatingPoints = pidOperatingPoints(logs.me7FormatValues, pressureScale, minThrottleAngle)

            if (holdsOscillationRun) {
                val (oscResult, steadyResult, tracking) = withContext(session.dispatchers.default) {
                    val pulls = extractOscillationPulls(logs.me7FormatValues, pressureScale, minThrottleAngle)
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
                    Triple(detected, steady, BoostTracking.perRpm(logs.me7FormatValues, drl.yAxis, minThrottleAngle))
                }
                synchronized(stateLock) {
                    if (runId != loadRun.get()) return@synchronized
                    lastOperatingPoints = operatingPoints
                    _uiState.update { state ->
                        val nextGainText = if (oscResult is OscillationDetector.Result.Refused) {
                            val kkrit = steadyMaps.criticalGain(state.steadyPToReal)
                            val steadyPDef = state.steadyMaps.steadyP?.first
                            if (kkrit != null && state.gainForRunText == formatGain(storableGain(kkrit, steadyPDef, state.steadyPToReal))) {
                                formatGain(storableGain(kkrit + 0.5, steadyPDef, state.steadyPToReal))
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

            val ilimitMaps = IlimitMaps.resolve(session.calibration.state.value.tables)
            val wsState = session.workspace.state.value
            val ilimitRead = withContext(session.dispatchers.io) {
                readBoostIlimitChannelsWithFiles(
                    platform = session.context.family,
                    files = files,
                    headers = LogHeaderConfig(me7 = wsState.logHeaders, med17 = wsState.med17LogHeaders),
                )
            }
            val revMap = synchronized(stateLock) { logsByRevision.toMap() }
            val runFileKfldimxByRow = withContext(session.dispatchers.io) {
                val carId = wsState.openCarId
                val revisions = wsState.revisions.associateBy { it.number }
                val byRevision = mutableMapOf<Int, Map3d?>()
                buildList<Map3d?> {
                    for ((file, rowCount) in ilimitRead.rowsPerFile) {
                        val rev = revMap[file]
                        val map = if (carId != null && rev != null && rev != UNASSIGNED_REVISION &&
                            revisions[rev]?.hasOpenDefinition != false
                        ) {
                            byRevision.getOrPut(rev) {
                                session.calibration.findRevisionBin(carId, rev)?.let { bin ->
                                    session.calibration.readTablesFromBin(bin, listOf(kfldimx.first))
                                        .getOrNull()?.firstOrNull()?.second?.let(::rowsByRpm)
                                }
                            }
                        } else null
                        repeat(rowCount) { add(map) }
                    }
                }
            }
            val dutyStepPct = Hack5120Mode.linearSlope(kfldimx.first.zAxis) ?: 0.005

            val (optimization, tracking) = withContext(session.dispatchers.default) {
                val denormOpt = if (optimizerBlockReason == null) {
                    calculateDynamicPidOptimizer(
                        values = logs.me7FormatValues,
                        entries = entries,
                        normalizedPidMaps = normalizedPidMaps,
                        drl = drl,
                        imx = imx,
                        family = session.context.family,
                        writer = session.binWriter,
                        ilimitMaps = ilimitMaps,
                        ilimitChannels = ilimitRead.channels,
                        runFileKfldimxByRow = runFileKfldimxByRow,
                        dutyStepPct = dutyStepPct,
                        minThrottleAngle = minThrottleAngle,
                    )
                } else null
                denormOpt to BoostTracking.perRpm(logs.me7FormatValues, drl.yAxis, minThrottleAngle)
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

    private fun extractOscillationPulls(
        values: Map<Header, List<Double>>,
        pressureScale: Double,
        minThrottleAngle: Double = 80.0,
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
            if (throttle[i] < minThrottleAngle) {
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

    private fun storableGain(value: Double, steadyP: TableDefinition?, steadyPToReal: Double): Double {
        if (steadyP == null || !value.isFinite()) return value
        val scale = steadyPToReal.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val stored = session.binWriter.storedValue(steadyP.zAxis, maxOf(0.0, value / scale))
        return if (stored.isFinite()) stored * scale else value
    }

    private fun parseGain(text: String): Double? = text.trim().replace(',', '.').toDoubleOrNull()

    private fun formatGain(value: Double): String {
        val rounded = round(value * 1_000_000.0) / 1_000_000.0
        return if (abs(rounded - rounded.toLong()) < 1e-6) rounded.toLong().toString()
        else String.format(Locale.ROOT, "%.6f", rounded).trimEnd('0').trimEnd('.')
    }
}
