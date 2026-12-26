package ui.screens.optimizer

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.kfldimxAxisConflicts
import domain.model.ldrpid.scaledKfldimx
import domain.model.optimizer.KfurlSolver
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.OptimizerSettings
import domain.session.CarSession
import ecu.api.EcuOptimizerAdapter
import ecu.registry.EcuModules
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
import ui.components.BinWriteStatus
import ui.components.parseDecimalOrNull
import java.io.Closeable
import java.io.File
import java.util.Locale

/** Parser-decoupled header diagnostics summary for MED17/DS1 Optimizer logs. */
data class OptimizerLogDiagnostics(
    val matchedHeaderCount: Int,
    val missingHeaders: List<String>,
    val totalRows: Int
)

/** Snapshot of ToolLogs state passed from [OptimizerScreen] to [OptimizerViewModel]. */
data class OptimizerToolLogsInput(
    val signature: String,
    val files: List<File>,
    val label: String
)

/**
 * Immutable presentation state for [OptimizerScreen] and [SignalChainTab].
 *
 * Mapped cleanly from [CarSession] domain ports so neither Composable touches global
 * parser, preference, writer, profile, or project singletons directly.
 */
data class OptimizerUiState(
    val platform: EcuPlatform = EcuPlatform.ME7,
    val optimizerSupported: Boolean = true,
    val isAdaptiveVe: Boolean = false,
    val hasKfpbrk: Boolean = false,
    val tabTitles: List<String> = listOf(
        "Signal chain", "Details", "Boost Control", "Calibration", "Prediction", "Pulls", "Export"
    ),
    val selectedTab: Int = 0,
    val showSettings: Boolean = false,
    // Resolved calibration map pairs
    val kfldrlPair: Pair<TableDefinition, Map3d>? = null,
    val kfldimxPair: Pair<TableDefinition, Map3d>? = null,
    val kfldimxConflicts: List<KfldimxAxisConflict> = emptyList(),
    val kfldimxAxisChoice: Int = 0,
    val kfpbrkPair: Pair<TableDefinition, Map3d>? = null,
    val kfpbrknwPair: Pair<TableDefinition, Map3d>? = null,
    val kfmiopPair: Pair<TableDefinition, Map3d>? = null,
    val kfmirlPair: Pair<TableDefinition, Map3d>? = null,
    val kfldrq0Pair: Pair<TableDefinition, Map3d>? = null,
    val kfldrq1Pair: Pair<TableDefinition, Map3d>? = null,
    val kfldrq2Pair: Pair<TableDefinition, Map3d>? = null,
    val autoKfurl: Double? = null,
    val kfurlDefinedTwice: Boolean = false,
    val unassignedMaps: List<SignalChain.MapKey> = emptyList(),
    val blockingMaps: List<SignalChain.MapKey> = emptyList(),
    // Editable parameter inputs (MAP tolerance, KFLDIMX overhead, and min throttle live in Setup)
    val ldrxnTargetText: String = "191.0",
    val kfurlText: String = "0.106",
    val invertThroughKfldrl: Boolean = false,
    val kfldimxFromSteadyDuty: Boolean = false,
    val boostControlMode: OptimizerCalculator.BoostControlMode = OptimizerCalculator.BoostControlMode.AUTO,
    // Analysis & log state
    val logsPresent: Boolean = false,
    val logFileName: String = "No Log Selected",
    val logProblem: String? = null,
    val parseDiagnostics: OptimizerLogDiagnostics? = null,
    val showProgress: Boolean = false,
    val result: OptimizerCalculator.OptimizerResult? = null,
    // Boost / VE / Export tab state
    val kfldrlWriteStatus: BinWriteStatus = BinWriteStatus.Idle,
    val kfldimxWriteStatus: BinWriteStatus = BinWriteStatus.Idle,
    val kfpbrkWriteStatus: BinWriteStatus = BinWriteStatus.Idle,
    val exportStatus: String = ""
)

private data class OptimizerParamValues(
    val toleranceMbar: Double,
    val ldrxnTarget: Double,
    val kfldimxOverhead: Double,
    val minThrottleAngle: Double,
    val kfurl: Double
)

private data class OptimizerAnalysisKey(
    val logSignature: String,
    val mapsKnown: Boolean,
    val mapSource: File?,
    val reanalyse: Int,
    val kfldimxAxisChoice: Int,
    val params: OptimizerParamValues,
    val invertThroughKfldrl: Boolean,
    val kfldimxFromSteadyDuty: Boolean,
    val feedForward: Boolean,
    val boostControlMode: OptimizerCalculator.BoostControlMode,
    val platform: EcuPlatform,
    val carHack5120: Boolean,
    val directInjectorFlowCcMin: Double,
)

/**
 * Presentation ViewModel for the Optimizer screen and Signal Chain tab, scoped to [CarSession].
 */
class OptimizerViewModel(
    private val session: CarSession
) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )
    private val stateLock = Any()

    private var toolLogsInput: OptimizerToolLogsInput? = null
    private var toolLogsReady = false

    private var lastMapSource: File? = session.calibration.state.value.mapSource
    private var lastKfldimxDef: TableDefinition? = null
    private var lastAutoKfurl: Double? = null
    private var lastAnalysisKey: OptimizerAnalysisKey? = null
    private var analysed: OptimizerCalculator.OptimizerResult? = null
    private var reanalyseCounter = 0
    private var analysisRun = 0
    private var analysisJob: Job? = null

    private val _uiState = MutableStateFlow(
        session.settings.loadOptimizerSettings().let { initial ->
            OptimizerUiState(
                platform = currentPlatform(),
                ldrxnTargetText = initial.ldrxnTarget.toString(),
                kfurlText = initial.kfurl.toString()
            )
        }
    )
    val uiState: StateFlow<OptimizerUiState> = _uiState.asStateFlow()

    init {
        recomputeAndMaybeAnalyze()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { recomputeAndMaybeAnalyze() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.workspace.state.collect { recomputeAndMaybeAnalyze() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect { recomputeAndMaybeAnalyze() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.feedForward.collect { recomputeAndMaybeAnalyze() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.dualInjectionSettings.collect { recomputeAndMaybeAnalyze() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.optimizerSettings.collect { recomputeAndMaybeAnalyze() }
        }
    }

    fun onToolLogsChanged(input: OptimizerToolLogsInput?) {
        val changed = synchronized(stateLock) {
            if (toolLogsReady && toolLogsInput == input) false
            else {
                toolLogsReady = true
                toolLogsInput = input
                true
            }
        }
        if (changed) recomputeAndMaybeAnalyze()
    }

    fun toggleSettings() {
        synchronized(stateLock) {
            _uiState.update { it.copy(showSettings = !it.showSettings) }
        }
    }

    fun selectTab(index: Int) {
        synchronized(stateLock) {
            val count = _uiState.value.tabTitles.size
            if (index in 0 until count) {
                _uiState.update { it.copy(selectedTab = index) }
            }
        }
    }

    fun openTabByTitle(title: String) {
        synchronized(stateLock) {
            val idx = _uiState.value.tabTitles.indexOf(title)
            if (idx >= 0) {
                _uiState.update { it.copy(selectedTab = idx) }
            }
        }
    }

    fun onLdrxnTargetChanged(text: String) {
        var toSave: OptimizerSettings? = null
        synchronized(stateLock) {
            _uiState.update { it.copy(ldrxnTargetText = text) }
            text.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { v ->
                toSave = session.settings.loadOptimizerSettings().copy(ldrxnTarget = v)
            }
        }
        toSave?.let { session.settings.saveOptimizerSettings(it) }
        recomputeAndMaybeAnalyze()
    }

    fun onKfurlChanged(text: String) {
        var toSave: OptimizerSettings? = null
        synchronized(stateLock) {
            _uiState.update { it.copy(kfurlText = text) }
            text.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { v ->
                toSave = session.settings.loadOptimizerSettings().copy(kfurl = v)
            }
        }
        toSave?.let { session.settings.saveOptimizerSettings(it) }
        recomputeAndMaybeAnalyze()
    }

    fun onInvertThroughKfldrlChanged(checked: Boolean) {
        synchronized(stateLock) {
            _uiState.update { it.copy(invertThroughKfldrl = checked) }
        }
        recomputeAndMaybeAnalyze()
    }

    fun onKfldimxFromSteadyDutyChanged(checked: Boolean) {
        synchronized(stateLock) {
            _uiState.update { it.copy(kfldimxFromSteadyDuty = checked) }
        }
        recomputeAndMaybeAnalyze()
    }

    fun onBoostControlModeChanged(mode: OptimizerCalculator.BoostControlMode) {
        synchronized(stateLock) {
            _uiState.update { it.copy(boostControlMode = mode) }
        }
        recomputeAndMaybeAnalyze()
    }

    fun onKfldimxAxisChoiceChanged(choice: Int) {
        synchronized(stateLock) {
            _uiState.update { it.copy(kfldimxAxisChoice = choice) }
        }
        recomputeAndMaybeAnalyze()
    }

    fun writeSuggestedKfldrl(suggested: Map3d) {
        val def = session.calibration.findMap(CalibrationMapSlot.KFLDRL)?.first
        val status = writeSingleMap("KFLDRL", def, suggested)
        synchronized(stateLock) {
            _uiState.update { it.copy(kfldrlWriteStatus = status) }
        }
    }

    fun writeSuggestedKfldimx(suggested: Map3d) {
        val state = _uiState.value
        val kfldimxPair = session.calibration.findMap(CalibrationMapSlot.KFLDIMX)
        val scaledDef = kfldimxPair?.let { scaledKfldimx(it, state.result?.kfldimxAxis).first }
        val status = writeSingleMap("KFLDIMX", scaledDef, suggested)
        synchronized(stateLock) {
            _uiState.update { it.copy(kfldimxWriteStatus = status) }
        }
    }

    fun writeSuggestedKfpbrk(suggested: Map3d) {
        val def = session.calibration.findMap(CalibrationMapSlot.KFPBRK)?.first
        val status = writeSingleMap("KFPBRK", def, suggested)
        synchronized(stateLock) {
            _uiState.update { it.copy(kfpbrkWriteStatus = status) }
        }
    }

    fun writePidGainsBatch(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome =
        session.binWriter.writeBatchToDraft(writes)

    fun writeSelectedChanges(
        selected: List<SignalChain.Change>,
        kfldimxAxis: KfldimxAxisConflict?
    ): String {
        val target = session.binWriter.resolveWriteTarget()
        if (target !is WriteTarget.ToDraft) {
            return "ERROR: No maps written — " + (target as WriteTarget.Refused).reason
        }
        if (!target.draft.binFile.exists()) {
            return "ERROR: BIN file not found"
        }
        val physics = EcuModules.forPlatform(currentPlatform()).physics
        val writes = selected.mapNotNull { change ->
            val map = when (change.key) {
                SignalChain.MapKey.KFMIOP -> session.calibration.findMap(CalibrationMapSlot.KFMIOP)
                SignalChain.MapKey.KFMIRL -> session.calibration.findMap(CalibrationMapSlot.KFMIRL)
                SignalChain.MapKey.KFPBRK -> session.calibration.findMap(CalibrationMapSlot.KFPBRK)
                SignalChain.MapKey.KFLDRL -> session.calibration.findMap(CalibrationMapSlot.KFLDRL)
                // #317: the load axis words are written too, through the reading the result was binned on
                SignalChain.MapKey.KFLDIMX -> session.calibration.findMap(CalibrationMapSlot.KFLDIMX)
                    ?.let { scaledKfldimx(it, kfldimxAxis) }
            }
            map?.let { (def, _) ->
                val toWrite = when (change.key) {
                    SignalChain.MapKey.KFMIOP -> physics.denormalizeKfmiopForWrite(change.delta.suggested, def)
                    SignalChain.MapKey.KFMIRL -> physics.denormalizeKfmirlForWrite(change.delta.suggested, def)
                    else -> change.delta.suggested
                }
                def to toWrite
            }
        }
        return when (val outcome = session.binWriter.writeBatchToDraft(writes)) {
            is BinWriteOutcome.Success -> "OK: ${writes.size} map(s) written to BIN successfully"
            is BinWriteOutcome.Error -> "ERROR: No maps written — ${outcome.message}"
        }
    }

    fun exportXdfPatch(target: File) {
        val state = _uiState.value
        val result = state.result ?: return
        val sm = result.suggestedMaps
        val status = try {
            val corrections = mutableListOf<Pair<TableDefinition, MapDelta>>()
            sm.kfmiop?.let { d -> state.kfmiopPair?.first?.let { corrections.add(it to d) } }
            sm.kfmirl?.let { d -> state.kfmirlPair?.first?.let { corrections.add(it to d) } }
            sm.kfpbrk?.let { d -> state.kfpbrkPair?.first?.let { corrections.add(it to d) } }
            sm.kfldrl?.let { d -> state.kfldrlPair?.first?.let { corrections.add(it to d) } }
            sm.kfldimx?.let { d ->
                state.kfldimxPair?.let { scaledKfldimx(it, result.kfldimxAxis).first }?.let { corrections.add(it to d) }
            }
            session.exporter.writeXdfPatch(target, corrections)
            "OK: XDF patch exported (${corrections.size} maps)" +
                if (state.kfurlDefinedTwice) ". KFPBRK left out: KFURL is defined twice and none is assigned in Setup." else ""
        } catch (e: Exception) {
            "ERROR: XDF export failed: ${e.message}"
        }
        synchronized(stateLock) {
            _uiState.update { it.copy(exportStatus = status) }
        }
    }

    fun exportHtmlReport(target: File) {
        val result = _uiState.value.result ?: return
        val status = try {
            session.exporter.exportOptimizerHtmlReport(outputFile = target, result = result)
            "OK: HTML report exported"
        } catch (e: Exception) {
            "ERROR: Report export failed: ${e.message}"
        }
        synchronized(stateLock) {
            _uiState.update { it.copy(exportStatus = status) }
        }
    }

    override fun close() {
        analysisJob?.cancel()
        viewModelScope.cancel()
    }

    private fun currentPlatform(): EcuPlatform =
        session.workspace.state.value.openCarFamily ?: session.context.family

    private fun currentHack5120(): Boolean =
        session.settings.hack5120.value || session.workspace.state.value.openCarHack5120

    private fun writeSingleMap(name: String, definition: TableDefinition?, map: Map3d): BinWriteStatus {
        val table = definition ?: return BinWriteStatus.Error("$name map not configured")
        val target = session.binWriter.resolveWriteTarget()
        if (target is WriteTarget.ToDraft && !target.draft.binFile.exists()) {
            return BinWriteStatus.Error("BIN file not loaded")
        }
        return when (val outcome = session.binWriter.writeToDraft(table, map)) {
            is BinWriteOutcome.Success -> BinWriteStatus.Success
            is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
        }
    }

    private data class PendingAnalysisLaunch(
        val runId: Int,
        val source: File?,
        val usedMaps: List<Pair<TableDefinition, Map3d>>,
        val platform: EcuPlatform,
        val files: List<File>,
        val label: String,
        val params: OptimizerParamValues,
        val kfldrlPair: Pair<TableDefinition, Map3d>?,
        val kfldimxScaled: Pair<TableDefinition, Map3d>?,
        val kfldimxChosen: KfldimxAxisConflict?,
        val kfpbrkPair: Pair<TableDefinition, Map3d>?,
        val kfmiopPair: Pair<TableDefinition, Map3d>?,
        val kfmirlPair: Pair<TableDefinition, Map3d>?,
        val kfldrq0Pair: Pair<TableDefinition, Map3d>?,
        val kfldrq1Pair: Pair<TableDefinition, Map3d>?,
        val kfldrq2Pair: Pair<TableDefinition, Map3d>?,
        val autoKfurlPair: Pair<TableDefinition, Map3d>?,
        val kfmiopMaxEncodable: Double?,
        val invertThroughKfldrl: Boolean,
        val kfldimxFromSteadyDuty: Boolean,
        /** The car's boost strategy, which "Auto" follows. */
        val feedForward: Boolean,
        val boostControlMode: OptimizerCalculator.BoostControlMode,
        val carHack5120: Boolean,
        val directInjectorFlowCcMin: Double,
    )

    private fun recomputeAndMaybeAnalyze() {
        val cal = session.calibration.state.value
        val platform = currentPlatform()
        val carHack5120 = currentHack5120()
        val directInjectorFlowCcMin = session.settings.dualInjectionSettings.value.directInjectorFlowRateCcMin
        val ecuModule = EcuModules.forPlatform(platform)
        val tables = cal.tables

        val kfldrlPair = session.calibration.findMap(CalibrationMapSlot.KFLDRL)
        val kfldimxPair = session.calibration.findMap(CalibrationMapSlot.KFLDIMX)
        val kfpbrkPair = session.calibration.findMap(CalibrationMapSlot.KFPBRK)
        val kfpbrknwPair = session.calibration.findMap(CalibrationMapSlot.KFPBRKNW)
        val kfmiopPair = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val kfmirlPair = session.calibration.findMap(CalibrationMapSlot.KFMIRL)
        val kfldrq0Pair = session.calibration.findMap(CalibrationMapSlot.KFLDRQ0)
        val kfldrq1Pair = session.calibration.findMap(CalibrationMapSlot.KFLDRQ1)
        val kfldrq2Pair = session.calibration.findMap(CalibrationMapSlot.KFLDRQ2)

        val kfurlSelection = KfurlSolver.selectKfurl(tables, session.calibration.findMap(CalibrationMapSlot.KFURL))
        val autoKfurlPair = kfurlSelection.table
        val autoKfurl = autoKfurlPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
        val kfldimxConflicts = kfldimxPair?.let { kfldimxAxisConflicts(tables, it) } ?: emptyList()

        var settingsToSave: OptimizerSettings? = null
        var pendingLaunch: PendingAnalysisLaunch? = null

        synchronized(stateLock) {
            val prev = _uiState.value
            val mapSourceChanged = cal.mapSource != lastMapSource
            val kfldimxDefChanged = kfldimxPair?.first != lastKfldimxDef
            lastMapSource = cal.mapSource
            lastKfldimxDef = kfldimxPair?.first

            var nextAxisChoice = if (mapSourceChanged || kfldimxDefChanged) 0 else prev.kfldimxAxisChoice
            var nextBoostMode = if (mapSourceChanged) OptimizerCalculator.BoostControlMode.AUTO else prev.boostControlMode
            var nextLogProblem = prev.logProblem
            var nextDiagnostics = prev.parseDiagnostics
            var nextShowProgress = prev.showProgress
            var nextLogFileName = prev.logFileName
            var nextKfldrlStatus = if (mapSourceChanged) BinWriteStatus.Idle else prev.kfldrlWriteStatus
            var nextKfldimxStatus = if (mapSourceChanged) BinWriteStatus.Idle else prev.kfldimxWriteStatus
            var nextKfpbrkStatus = if (mapSourceChanged) BinWriteStatus.Idle else prev.kfpbrkWriteStatus
            var nextExportStatus = if (mapSourceChanged) "" else prev.exportStatus

            if (mapSourceChanged) {
                analysisRun++
                analysisJob?.cancel()
                analysisJob = null
                analysed = null
                lastAnalysisKey = null
                nextLogProblem = null
                nextDiagnostics = null
                nextShowProgress = false
            }

            val currentSettings = session.settings.optimizerSettings.value

            // Auto-populate KFURL from BIN on first load (matches original LaunchedEffect(autoKfurl))
            var nextKfurlText = prev.kfurlText
            if (autoKfurl != lastAutoKfurl) {
                lastAutoKfurl = autoKfurl
                if (autoKfurl != null && autoKfurl.isFinite() && autoKfurl > 0.0 && nextKfurlText == "0.106") {
                    nextKfurlText = String.format(Locale.ROOT, "%.4f", autoKfurl)
                    settingsToSave = currentSettings.copy(kfurl = autoKfurl)
                }
            }

            val params = OptimizerParamValues(
                toleranceMbar = currentSettings.mapToleranceMbar,
                ldrxnTarget = prev.ldrxnTargetText.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                    ?: currentSettings.ldrxnTarget,
                kfldimxOverhead = currentSettings.kfldimxOverheadPercent,
                minThrottleAngle = currentSettings.minThrottleAngle,
                kfurl = nextKfurlText.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                    ?: (settingsToSave?.kfurl ?: currentSettings.kfurl)
            )

            val isAdaptiveVe = ecuModule.physics.usesAdaptiveVeModel
            val hasKfpbrk = kfpbrkPair != null && ecuModule.optimizer.hasStaticVeTab
            val tabTitles = if (hasKfpbrk) {
                listOf("Signal chain", "Details", "Boost Control", "VE Model", "Calibration", "Prediction", "Pulls", "Export")
            } else {
                listOf("Signal chain", "Details", "Boost Control", "Calibration", "Prediction", "Pulls", "Export")
            }
            val nextSelectedTab = if (prev.selectedTab >= tabTitles.size) 0 else prev.selectedTab

            val unassignedMaps = buildList {
                if (kfmiopPair == null) add(SignalChain.MapKey.KFMIOP)
                if (kfmirlPair == null) add(SignalChain.MapKey.KFMIRL)
                if (kfpbrkPair == null && ecuModule.workflow.capabilities.hasKfpbrkVeModel && ecuModule.workflow.capabilities.has5120Hack) {
                    add(SignalChain.MapKey.KFPBRK)
                }
                if (kfldrlPair == null) add(SignalChain.MapKey.KFLDRL)
                if (kfldimxPair == null) add(SignalChain.MapKey.KFLDIMX)
            }
            val blockingMaps = unassignedMaps.filter {
                it == SignalChain.MapKey.KFLDRL || it == SignalChain.MapKey.KFLDIMX
            }

            val mapsKnown = kfldrlPair != null && kfldimxPair != null
            val logs = toolLogsInput
            val logsPresent = logs?.files?.isNotEmpty() == true

            if (toolLogsReady) {
                val analysisKey = OptimizerAnalysisKey(
                    logSignature = logs?.signature.orEmpty(),
                    mapsKnown = mapsKnown,
                    mapSource = cal.mapSource,
                    reanalyse = reanalyseCounter,
                    kfldimxAxisChoice = nextAxisChoice,
                    params = params,
                    invertThroughKfldrl = prev.invertThroughKfldrl,
                    kfldimxFromSteadyDuty = prev.kfldimxFromSteadyDuty,
                    feedForward = session.settings.feedForward.value,
                    boostControlMode = nextBoostMode,
                    platform = platform,
                    carHack5120 = carHack5120,
                    directInjectorFlowCcMin = directInjectorFlowCcMin,
                )
                if (!ecuModule.optimizer.supported || logs == null || logs.files.isEmpty() || !mapsKnown || cal.isReading) {
                    if (lastAnalysisKey != analysisKey || analysed != null || nextShowProgress || nextLogProblem != null) {
                        lastAnalysisKey = analysisKey
                        analysisRun++
                        analysisJob?.cancel()
                        analysisJob = null
                        analysed = null
                        nextLogProblem = null
                        nextDiagnostics = null
                        nextShowProgress = false
                    }
                } else if (analysisKey != lastAnalysisKey) {
                    lastAnalysisKey = analysisKey
                    val runId = ++analysisRun
                    val kfldimxChosen = kfldimxConflicts.getOrNull(nextAxisChoice - 1)
                    val kfldimxScaled = kfldimxPair?.let { scaledKfldimx(it, kfldimxChosen) }
                    val kfmiopMaxEncodable = kfmiopPair?.first?.let { session.binWriter.encodableRange(it.zAxis)?.endInclusive }
                    nextLogFileName = logs.label
                    nextShowProgress = true
                    pendingLaunch = PendingAnalysisLaunch(
                        runId = runId,
                        source = cal.mapSource,
                        usedMaps = tables,
                        platform = platform,
                        files = logs.files,
                        label = logs.label,
                        params = params,
                        kfldrlPair = kfldrlPair,
                        kfldimxScaled = kfldimxScaled,
                        kfldimxChosen = kfldimxChosen,
                        kfpbrkPair = kfpbrkPair,
                        kfmiopPair = kfmiopPair,
                        kfmirlPair = kfmirlPair,
                        kfldrq0Pair = kfldrq0Pair,
                        kfldrq1Pair = kfldrq1Pair,
                        kfldrq2Pair = kfldrq2Pair,
                        autoKfurlPair = autoKfurlPair,
                        kfmiopMaxEncodable = kfmiopMaxEncodable,
                        invertThroughKfldrl = prev.invertThroughKfldrl,
                        kfldimxFromSteadyDuty = prev.kfldimxFromSteadyDuty,
                        feedForward = session.settings.feedForward.value,
                        boostControlMode = nextBoostMode,
                        carHack5120 = carHack5120,
                        directInjectorFlowCcMin = directInjectorFlowCcMin,
                    )
                }
            }

            val projectedResult = analysed?.let {
                if (kfurlSelection.definedTwice) it.withoutKfurlDependents() else it
            }

            _uiState.update {
                it.copy(
                    platform = platform,
                    optimizerSupported = ecuModule.optimizer.supported,
                    isAdaptiveVe = isAdaptiveVe,
                    hasKfpbrk = hasKfpbrk,
                    tabTitles = tabTitles,
                    selectedTab = nextSelectedTab,
                    kfldrlPair = kfldrlPair,
                    kfldimxPair = kfldimxPair,
                    kfldimxConflicts = kfldimxConflicts,
                    kfldimxAxisChoice = nextAxisChoice,
                    kfpbrkPair = kfpbrkPair,
                    kfpbrknwPair = kfpbrknwPair,
                    kfmiopPair = kfmiopPair,
                    kfmirlPair = kfmirlPair,
                    kfldrq0Pair = kfldrq0Pair,
                    kfldrq1Pair = kfldrq1Pair,
                    kfldrq2Pair = kfldrq2Pair,
                    autoKfurl = autoKfurl,
                    kfurlDefinedTwice = kfurlSelection.definedTwice,
                    unassignedMaps = unassignedMaps,
                    blockingMaps = blockingMaps,
                    kfurlText = nextKfurlText,
                    boostControlMode = nextBoostMode,
                    logsPresent = logsPresent,
                    logFileName = nextLogFileName,
                    logProblem = nextLogProblem,
                    parseDiagnostics = nextDiagnostics,
                    showProgress = nextShowProgress,
                    result = projectedResult,
                    kfldrlWriteStatus = nextKfldrlStatus,
                    kfldimxWriteStatus = nextKfldimxStatus,
                    kfpbrkWriteStatus = nextKfpbrkStatus,
                    exportStatus = nextExportStatus
                )
            }
        }

        settingsToSave?.let { session.settings.saveOptimizerSettings(it) }
        pendingLaunch?.let(::launchAnalysis)
    }

    private fun launchAnalysis(launch: PendingAnalysisLaunch) {
        analysisJob?.cancel()
        analysisJob = viewModelScope.launch {
            val ecuModule = EcuModules.forPlatform(launch.platform)
            val parsedLogs = session.logs.parseOptimizerLogs(
                ecuModule = ecuModule,
                files = launch.files,
                label = launch.label,
                minThrottleAngle = launch.params.minThrottleAngle
            )
            val diagnostics = parsedLogs.diagnostics?.let {
                OptimizerLogDiagnostics(
                    matchedHeaderCount = it.matchedHeaders.size,
                    missingHeaders = it.missingHeaders.toList(),
                    totalRows = it.totalRows
                )
            }
            var problem = parsedLogs.fatalError ?: parsedLogs.warning
            var fatalProblem = parsedLogs.fatalError != null
            val effectiveHack5120 = launch.carHack5120 || parsedLogs.normalizedFrom5120
            val norm = ecuModule.mapCatalog.normalizeOptimizerMaps(
                mapList = launch.usedMaps,
                kfldimxPair = launch.kfldimxScaled,
                kfurlPair = launch.autoKfurlPair,
                kfldrq0Pair = launch.kfldrq0Pair,
                kfldrq1Pair = launch.kfldrq1Pair,
                kfldrq2Pair = launch.kfldrq2Pair,
                hack5120 = effectiveHack5120,
                autoDetect5120FromBin = false,
                preferExplicitPairs = true,
                kfldrlPair = launch.kfldrlPair,
            )

            var boost: BoostControlProposal.Inputs? = null
            var boostUnreadable: String? = null
            val drlPair = norm.kfldrlPair ?: launch.kfldrlPair
            val imxPair = norm.kfldimxPair ?: launch.kfldimxScaled
            if (!fatalProblem && drlPair != null && imxPair != null) {
                // Boost Control's own parse, so both pages propose from the same rows.
                val rows = try {
                    session.logs.parseLdrpidLogs(
                        ecuModule = ecuModule,
                        files = launch.files,
                        label = launch.label,
                        emptyMessage = null,
                        kfldimxXSlope = BoostControlProposal.loadAxisSlope(imxPair),
                        carIs5120 = session.settings.hack5120.value,
                        onProgress = { _, _ -> }
                    )
                } catch (e: IllegalArgumentException) {
                    // The parse's "cannot read these logs": nothing else may pass for it.
                    boostUnreadable = e.message ?: e::class.simpleName
                    null
                }
                boost = rows?.let { BoostControlProposal.inputs(it.me7FormatValues, drlPair.second, imxPair, session.binWriter) }
            }

            val analysisResult = if (fatalProblem || !ecuModule.optimizer.supported) {
                null
            } else try {
                withContext(session.dispatchers.default) {
                    ecuModule.optimizer.analyze(
                        EcuOptimizerAdapter.AnalysisRequest(
                            values = parsedLogs.me7FormatValues,
                            rawMed17Values = parsedLogs.rawMed17Values,
                            kfldrlMap = norm.kfldrlForAnalysis ?: launch.kfldrlPair?.second,
                            kfldimxMap = norm.kfldimxForAnalysis,
                            kfpbrkMap = launch.kfpbrkPair?.second,
                            kfmiopMap = launch.kfmiopPair?.second,
                            kfmiopDefinition = launch.kfmiopPair?.first,
                            kfmirlMap = launch.kfmirlPair?.second,
                            kfmirlDefinition = launch.kfmirlPair?.first,
                            kfldrq0Map = norm.kfldrq0.forAnalysis,
                            kfldrq1Map = norm.kfldrq1.forAnalysis,
                            kfldrq2Map = norm.kfldrq2.forAnalysis,
                            kfurl = norm.normalizeKfurlScalar(
                                launch.params.kfurl,
                                launch.autoKfurlPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
                            ),
                            kfurlMap = norm.kfurlForAnalysis,
                            ldrxnTarget = launch.params.ldrxnTarget,
                            toleranceMbar = launch.params.toleranceMbar,
                            minThrottleAngle = launch.params.minThrottleAngle,
                            kfldimxOverheadPercent = launch.params.kfldimxOverhead,
                            logSummaries = parsedLogs.logSummaries,
                            kfmiopMaxEncodable = launch.kfmiopMaxEncodable,
                            kfldrq0MaxEncodable = norm.kfldrq0.pair?.first?.let {
                                session.binWriter.encodableRange(it.zAxis)?.endInclusive?.times(norm.kfldrq0.zScale)
                            },
                            kfldrq1MaxEncodable = norm.kfldrq1.pair?.first?.let {
                                session.binWriter.encodableRange(it.zAxis)?.endInclusive?.times(norm.kfldrq1.zScale)
                            },
                            kfldrq2MaxEncodable = norm.kfldrq2.pair?.first?.let {
                                session.binWriter.encodableRange(it.zAxis)?.endInclusive?.times(norm.kfldrq2.zScale)
                            },
                            invertThroughKfldrl = launch.invertThroughKfldrl,
                            boostControlMode = if (launch.boostControlMode != OptimizerCalculator.BoostControlMode.AUTO) {
                                launch.boostControlMode
                            } else if (launch.feedForward) {
                                OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
                            } else {
                                OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
                            },
                            boost = boost,
                            boostUnreadable = boostUnreadable,
                            boostFallbackToOwnRows = false,
                            kfldimxFromSteadyDuty = launch.kfldimxFromSteadyDuty,
                            directInjectorFlowCcMin = launch.directInjectorFlowCcMin,
                            allTables = launch.usedMaps
                        )
                    )?.let { raw ->
                        fun denormDeltaWith(
                            d: domain.model.optimizer.MapDelta,
                            fn: (Map3d) -> Map3d,
                            transposed: Boolean
                        ): domain.model.optimizer.MapDelta {
                            val denormCurr = fn(d.current)
                            val denormSug = fn(d.suggested)
                            val denormDiff = fn(d.delta)
                            val denormPct = fn(d.deltaPercent)
                            val denormCounts = if (
                                (transposed || denormCurr.zAxis.size != d.current.zAxis.size) &&
                                d.sampleCounts.isNotEmpty() &&
                                d.sampleCounts[0].isNotEmpty()
                            ) {
                                Array(d.sampleCounts[0].size) { r ->
                                    IntArray(d.sampleCounts.size) { c -> d.sampleCounts[c][r] }
                                }
                            } else {
                                d.sampleCounts
                            }
                            return d.copy(
                                current = denormCurr,
                                suggested = denormSug,
                                delta = denormDiff,
                                deltaPercent = denormPct,
                                sampleCounts = denormCounts
                            )
                        }
                        val denormKfldrl = raw.suggestedKfldrl?.let(norm.kfldrlWriteDenormalize)
                        val denormKfldrlDelta = raw.suggestedMaps.kfldrl?.let { denormDeltaWith(it, norm.kfldrlWriteDenormalize, norm.kfldrlTransposed) }
                        val denormKfldimx = raw.suggestedKfldimx?.let(norm.kfldimxWriteDenormalize)
                        val denormKfldimxDelta = raw.suggestedMaps.kfldimx?.let { denormDeltaWith(it, norm.kfldimxWriteDenormalize, norm.kfldimxTransposed) }
                        val denormPid = raw.pidOptimization?.let { pid ->
                            pid.copy(
                                suggestedKfldrq0 = pid.suggestedKfldrq0?.let(norm.kfldrq0.writeDenormalize),
                                suggestedKfldrq1 = pid.suggestedKfldrq1?.let(norm.kfldrq1.writeDenormalize),
                                suggestedKfldrq2 = pid.suggestedKfldrq2?.let(norm.kfldrq2.writeDenormalize),
                                kfldrq0Delta = pid.kfldrq0Delta?.let(norm.kfldrq0::denormalizeDelta),
                                kfldrq1Delta = pid.kfldrq1Delta?.let(norm.kfldrq1::denormalizeDelta),
                                kfldrq2Delta = pid.kfldrq2Delta?.let(norm.kfldrq2::denormalizeDelta),
                            )
                        }
                        raw.copy(
                            suggestedKfldrl = denormKfldrl,
                            suggestedKfldimx = denormKfldimx,
                            suggestedMaps = raw.suggestedMaps.copy(
                                kfldrl = denormKfldrlDelta,
                                kfldimx = denormKfldimxDelta,
                            ),
                            pidOptimization = denormPid
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fatalProblem = true
                problem = "Optimizer analysis failed: ${e.message ?: e::class.simpleName}"
                null
            }

            var triggerReanalyse = false
            synchronized(stateLock) {
                if (launch.runId != analysisRun) return@launch
                val currentCal = session.calibration.state.value
                if (currentCal.mapSource != launch.source) {
                    _uiState.update { it.copy(showProgress = false) }
                    return@launch
                }
                if (currentCal.tables !== launch.usedMaps) {
                    // The BIN was read again while the analysis ran (a write): re-run against the fresh maps.
                    reanalyseCounter++
                    triggerReanalyse = true
                } else {
                    val freshAnalysed = if (fatalProblem || analysisResult == null) null
                    else analysisResult.copy(boostChannel = parsedLogs.boostChannel, kfldimxAxis = launch.kfldimxChosen)
                    analysed = freshAnalysed
                    val projected = freshAnalysed?.let {
                        if (_uiState.value.kfurlDefinedTwice) it.withoutKfurlDependents() else it
                    }
                    _uiState.update {
                        it.copy(
                            showProgress = false,
                            logProblem = problem,
                            parseDiagnostics = diagnostics,
                            result = projected
                        )
                    }
                }
            }
            if (triggerReanalyse) {
                recomputeAndMaybeAnalyze()
            }
        }
    }
}
