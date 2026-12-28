package ui.screens.signalchain

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.optimizer.FileTargetLookup
import domain.model.optimizer.KfurlSelection
import domain.model.optimizer.KfurlSolver
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.PlantLogLoader
import domain.model.simulator.plant.detectDs1MapSwitchLabel
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import domain.port.CalibrationMapSlot
import domain.port.OptimizerSettings
import domain.session.CarSession
import data.project.draft.WriteTarget
import ecu.api.EcuModule
import ecu.api.EcuOptimizerAdapter
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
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
import ui.screens.kfmiop.KfmiopHandoff
import ui.screens.ldrpid.BoostControlView
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.screens.vemodel.VeModelView
import ui.screens.vemodel.VeModelViewModel
import java.io.Closeable
import java.io.File

/** The logs Signal Chain's own selection reads. */
data class SignalChainLogs(val signature: String, val selection: String, val files: List<File>, val label: String)

/** What a step's own page reads, as that page passes it to its view model. */
data class StepLogs(
    val signature: String?,
    val files: List<File>,
    val label: String?,
    val hasLogs: Boolean,
    /** The revision each log was recorded on. */
    val revisions: Map<File, Int>,
)

data class SignalChainUiState(
    val platform: EcuPlatform = EcuPlatform.ME7,
    /** The chain's shape before there is anything to judge; null for a family without one. */
    val structure: SignalChain.Chain? = null,
    val outcome: SignalChain.Outcome? = null,
    val analysing: Boolean = false,
    /** Why the logs could not be read or analysed. */
    val problem: String? = null,
    /** The maps the chain names that this definition, or Setup, does not give. */
    val missingMaps: List<String> = emptyList(),
    val kfurlDefinedTwice: Boolean = false,
    /** The KFMIOP the logs ask for, to hand to Torque & Timing; null where they ask for none. */
    val kfmiop: KfmiopHandoff? = null,
    /** The typed KFURL, asked for only where the definition has none; null where the file's is read. */
    val typedKfurl: String? = null,
    /** The car's boost control strategy, offered where the file has both boost maps; null hides the choice. */
    val feedForward: Boolean? = null,
    /** Why this family has no chain. */
    val unsupported: String? = null,
)

/**
 * Judges the chain from the target load to the load reached for the open car: the file's tables and target loads, and
 * the rows of the selected logs. It writes nothing.
 */
class SignalChainViewModel(
    private val session: CarSession,
    private val torque: TorqueTimingViewModel,
    private val veModel: VeModelViewModel,
    private val boost: LdrpidViewModel,
) : Closeable {

    private val writes = SignalChainBand(session, torque, veModel, boost)
    val band: StateFlow<ChainBandState> = writes.state

    private data class Inputs(
        val platform: EcuPlatform,
        val tables: List<Pair<TableDefinition, Map3d>>,
        val logs: SignalChainLogs,
        val settings: OptimizerSettings,
        val hack5120: Boolean,
        val binaryPlatform: CalibrationPlatform,
        val feedForward: Boolean,
        val directInjectorFlowCcMin: Double,
        val profileName: String?,
        val assignments: Any,
    )

    private val viewModelScope =
        CoroutineScope(SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default)
    private val lock = Any()
    private var logs: SignalChainLogs? = null
    private var analysed: Inputs? = null
    private var run = 0
    private var job: Job? = null

    private val _uiState = MutableStateFlow(SignalChainUiState())
    val uiState: StateFlow<SignalChainUiState> = _uiState.asStateFlow()

    init {
        listOf(
            session.calibration.state,
            session.workspace.state,
            session.settings.hack5120,
            session.settings.feedForward,
            session.settings.dualInjectionSettings,
            session.settings.optimizerSettings,
        ).forEach { source ->
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                source.collect { refresh() }
            }
        }
        listOf(torque.uiState, veModel.uiState, boost.uiState, _uiState).forEach { source ->
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                source.collect { offer() }
            }
        }
    }

    private fun offer() {
        val workflow = EcuModules.forPlatform(platform()).workflow
        val tables = session.calibration.state.value.tables
        val veOffered = workflow.calibrationGroups.any { CalibrationStepId.VE_MODEL in it.steps } &&
            workflow.offersStep(CalibrationStepId.VE_MODEL, tables)
        // With no WOT row the chain judges nothing, so it writes nothing.
        val outcome = _uiState.value.outcome
        // The steps the chain marks "Fix first" or "Then".
        val asked = (outcome as? SignalChain.Outcome.Ready)?.chain?.links.orEmpty()
            .filter { it.kicker != null }
            .mapNotNull { link -> ChainStep.entries.find { it.name == link.id.name } }
            .toSet()
        writes.offer(_uiState.value.kfmiop, veOffered, outcome !is SignalChain.Outcome.NoData, asked)
    }

    /** The pages Signal Chain writes read their own logs; they are passed the ones each page would pass. */
    fun onStepLogs(ve: StepLogs, ldrpid: StepLogs) {
        veModel.onToolLogsChanged(ve.signature, ve.files, ve.label, ve.hasLogs)
        boost.onToolLogsChanged(ldrpid.signature, ldrpid.files, ldrpid.label, ldrpid.hasLogs, ldrpid.revisions)
    }

    fun tick(step: ChainStep, ticked: Boolean) = writes.tick(step, ticked)
    fun requestWrite(target: WriteTarget) = writes.requestWrite(target)
    fun dismissWrite() = writes.dismissWrite()
    fun confirmWrite() = writes.confirmWrite()
    fun clearOutcome() = writes.clearOutcome()

    /** The same choice as on Boost Control, saved with the car. */
    fun setFeedForward(enabled: Boolean) {
        try {
            session.settings.setFeedForward(enabled)
        } catch (e: Exception) {
            _uiState.update { it.copy(problem = "The boost control choice was not saved: ${e.message}") }
        }
    }

    /**
     * What following [link] brings along: its page opens on the view the link is about, and the torque link takes the
     * KFMIOP the logs ask for. Torque & Timing's view is the navigation's. What was typed on a page stays.
     */
    fun followLink(link: SignalChain.LinkId) {
        when (link) {
            SignalChain.LinkId.TORQUE -> _uiState.value.kfmiop?.let(torque::takeSignalChainKfmiop)
            SignalChain.LinkId.PLSOL -> veModel.selectView(VeModelView.KFURL)
            SignalChain.LinkId.BOOST -> boost.selectView(BoostControlView.MEASURED)
            SignalChain.LinkId.VE -> veModel.selectView(VeModelView.KFPBRK)
        }
    }

    fun onLogsChanged(input: SignalChainLogs?) {
        synchronized(lock) { logs = input }
        refresh()
    }

    /** Kept with the car, as it always was; only a definition without KFURL reads it. */
    fun onKfurlChanged(text: String) {
        _uiState.update { it.copy(typedKfurl = text) }
        val value = text.replace(',', '.').trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return
        session.settings.saveOptimizerSettings(session.settings.loadOptimizerSettings().copy(kfurl = value))
        refresh()
    }

    override fun close() {
        job?.cancel()
        viewModelScope.cancel()
    }

    private fun platform(): EcuPlatform = session.workspace.state.value.openCarFamily ?: session.context.family

    private fun refresh() {
        synchronized(lock) {
            val calibration = session.calibration.state.value
            val platform = platform()
            val module = EcuModules.forPlatform(platform)
            val tables = calibration.tables
            val kfurl = KfurlSolver.selectKfurl(tables, session.calibration.findMap(CalibrationMapSlot.KFURL))
            val labels = mapLabels(platform)
            val settings = session.settings.optimizerSettings.value
            val staticVe = !module.physics.usesAdaptiveVeModel
            val missing = if (tables.isEmpty() || !module.optimizer.supported) emptyList() else buildList {
                if (find(CalibrationMapSlot.KFMIOP) == null) add(labels(SignalChain.MapKey.KFMIOP))
                if (find(CalibrationMapSlot.KFMIRL) == null) add(labels(SignalChain.MapKey.KFMIRL))
                if (staticVe && module.optimizer.hasStaticVeTab && find(CalibrationMapSlot.KFPBRK) == null) add("KFPBRK")
                if (find(CalibrationMapSlot.KFLDRL) == null) add("KFLDRL")
                if (find(CalibrationMapSlot.KFLDIMX) == null) add("KFLDIMX")
            }
            val noKfurl = staticVe && tables.isNotEmpty() && kfurl is KfurlSelection.NoneDefined
            _uiState.update {
                it.copy(
                    platform = platform,
                    structure = SignalChain.structure(platform, labels),
                    unsupported = SignalChain.MOTRONIC_UNSUPPORTED.takeIf { !module.optimizer.supported },
                    missingMaps = missing,
                    kfurlDefinedTwice = staticVe && kfurl.definedTwice,
                    typedKfurl = if (noKfurl) it.typedKfurl ?: settings.kfurl.toString() else null,
                    feedForward = session.settings.feedForward.value.takeIf {
                        module.optimizer.supported && find(CalibrationMapSlot.KFLDRL) != null &&
                            find(CalibrationMapSlot.KFLDIMX) != null
                    },
                )
            }

            val selected = logs
            val inputs = if (!module.optimizer.supported || selected == null || selected.files.isEmpty() ||
                tables.isEmpty() || calibration.isReading
            ) null else Inputs(
                platform, tables, selected, settings,
                session.settings.hack5120.value || session.workspace.state.value.openCarHack5120,
                calibration.platformPair.binary,
                session.settings.feedForward.value,
                session.settings.dualInjectionSettings.value.directInjectorFlowRateCcMin,
                session.workspace.state.value.openCarProfileName,
                session.calibration.selectedMapAssignments(),
            )
            if (inputs == analysed) return
            analysed = inputs
            run++
            job?.cancel()
            // A result of other inputs must not stay up while, or instead of, the new one.
            _uiState.update { it.copy(outcome = null, kfmiop = null, problem = null, analysing = inputs != null) }
            if (inputs != null) job = analyse(run, inputs)
            // Every log unticked: nothing here asks for the handed map any more.
            else if (selected != null && selected.files.isEmpty()) dropStaleHandoff(null)
        }
    }

    /** Takes back the map Torque & Timing was handed once the logs or settings shown here no longer ask for it. */
    private fun dropStaleHandoff(asked: KfmiopHandoff?) {
        val handed = torque.uiState.value.kfmiopState.handoff ?: return
        if (asked == null || asked.logs != handed.logs || asked.map != handed.map) torque.takeBackSignalChainKfmiop()
    }

    private fun find(slot: CalibrationMapSlot) = session.calibration.findMap(slot)

    private fun analyse(id: Int, inputs: Inputs): Job = viewModelScope.launch {
        var problem: String? = null
        var outcome: SignalChain.Outcome? = null
        var kfmiop: KfmiopHandoff? = null
        try {
            val module = EcuModules.forPlatform(inputs.platform)
            val parsed = session.logs.parseOptimizerLogs(
                ecuModule = module,
                files = inputs.logs.files,
                label = inputs.logs.label,
                minThrottleAngle = inputs.settings.minThrottleAngle,
            )
            problem = parsed.fatalError ?: parsed.warning
            if (parsed.fatalError == null) {
                val result = withContext(session.dispatchers.default) { analysis(inputs, parsed) }
                kfmiop = result?.let { handoff(inputs, it) }
                outcome = result?.let {
                    SignalChain.build(it, inputs.platform, mapLabels(inputs.platform), _uiState.value.kfurlDefinedTwice)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = "Analysis failed: ${e.message ?: e::class.simpleName}"
        }
        synchronized(lock) {
            if (id != run) return@launch
            _uiState.update { it.copy(outcome = outcome, kfmiop = kfmiop, problem = problem, analysing = false) }
        }
        dropStaleHandoff(kfmiop)
    }

    private fun handoff(inputs: Inputs, result: OptimizerCalculator.OptimizerResult): KfmiopHandoff? {
        val suggested = result.suggestedMaps.kfmiop?.suggested
        if (suggested == null && result.kfmiopKeptRpm.isEmpty()) return null
        val (definition, file) = find(CalibrationMapSlot.KFMIOP) ?: return null
        val source = EcuModules.forPlatform(inputs.platform).physics.normalizeKfmiop(file, definition)
        return KfmiopHandoff(
            map = suggested ?: source,
            source = source,
            keptRpm = result.kfmiopKeptRpm,
            maximum = session.binWriter.encodableRange(definition.zAxis)?.endInclusive,
            logs = inputs.logs.selection,
        )
    }

    private fun analysis(
        inputs: Inputs,
        parsed: ecu.api.EcuLogAdapter.ParsedOptimizerLogs,
    ): OptimizerCalculator.OptimizerResult? {
        val module = EcuModules.forPlatform(inputs.platform)
        val kfurl = KfurlSolver.selectKfurl(inputs.tables, find(CalibrationMapSlot.KFURL)).table
        val hack5120 = CalibrationPlatformService.effectiveHack5120(
            inputs.binaryPlatform,
            car = inputs.hack5120 || parsed.normalizedFrom5120,
        )
        val normalized = module.mapCatalog.normalizeOptimizerMaps(
            mapList = inputs.tables,
            kfldimxPair = find(CalibrationMapSlot.KFLDIMX),
            kfurlPair = kfurl,
            kfldrq0Pair = null,
            kfldrq1Pair = null,
            kfldrq2Pair = null,
            hack5120 = hack5120,
            autoDetect5120FromBin = false,
            preferExplicitPairs = true,
            kfldrlPair = find(CalibrationMapSlot.KFLDRL),
        )
        val kfmiop = find(CalibrationMapSlot.KFMIOP)
        val kfmirl = find(CalibrationMapSlot.KFMIRL)
        val targets = FileTargetLookup.of(inputs.platform, inputs.tables) { tables ->
            val mapSwitch = mapSwitchOf(module, inputs.platform, inputs.logs.files, tables, hack5120)
            val profiles = session.workspace.state.value.let { it.defaultProfiles + it.userProfiles }
            EcuCalibrationSnapshot.fromMapList(
                mapList = tables,
                platform = inputs.platform,
                label = "file",
                profile = profiles.firstOrNull { it.name == inputs.profileName }
                    ?: EcuCalibrationSnapshot.defaultProfileFor(inputs.platform),
                hack5120 = hack5120,
                selectedMaps = session.calibration.selectedMapAssignments(),
                ds1MapSwitchLabel = mapSwitch,
            )
        }
        return module.optimizer.analyze(
            EcuOptimizerAdapter.AnalysisRequest(
                values = parsed.me7FormatValues,
                rawMed17Values = parsed.rawMed17Values,
                kfldrlMap = null,
                kfldimxMap = null,
                kfpbrkMap = find(CalibrationMapSlot.KFPBRK)?.second,
                kfmiopMap = kfmiop?.second,
                kfmiopDefinition = kfmiop?.first,
                kfmirlMap = kfmirl?.second,
                kfmirlDefinition = kfmirl?.first,
                kfurl = normalized.normalizeKfurlScalar(
                    inputs.settings.kfurl, kfurl?.second?.zAxis?.firstOrNull()?.firstOrNull()
                ),
                kfurlMap = normalized.kfurlForAnalysis,
                toleranceMbar = inputs.settings.mapToleranceMbar,
                minThrottleAngle = inputs.settings.minThrottleAngle,
                logSummaries = parsed.logSummaries,
                kfmiopMaxEncodable = kfmiop?.first?.let { session.binWriter.encodableRange(it.zAxis)?.endInclusive },
                directInjectorFlowCcMin = inputs.directInjectorFlowCcMin,
                allTables = inputs.tables,
                targetAt = targets,
            )
        )?.copy(boostChannel = parsed.boostChannel)
    }
}

/**
 * The DS1 slot the selected logs ran, as Simulate finds it and under its conditions; its own start, Gasoline 0, where
 * the file has no switched maps or the logs name no slot.
 */
private fun mapSwitchOf(
    module: EcuModule,
    platform: EcuPlatform,
    files: List<File>,
    tables: List<Pair<TableDefinition, Map3d>>,
    hack5120: Boolean,
): String {
    val start = "Gasoline 0"
    if (!module.writeTargetPolicy.supportsMapSwitching || !module.mapCatalog.hasActiveMapSwitchCalibration(tables)) {
        return start
    }
    val samples = files.map { PlantLogLoader.loadFiles(listOf(it), platform, hack5120Fallback = hack5120) }
    return if (samples.all { it.isEmpty() }) start else detectDs1MapSwitchLabel(samples, start)
}

/** The map names a family uses: MED17's KFMIOP and KFMIRL are KFLMIOP and KFLMIRL. */
internal fun mapLabels(platform: EcuPlatform): (SignalChain.MapKey) -> String {
    val names = EcuModules.forPlatform(platform).workflow.nomenclature
    return { key ->
        when (key) {
            SignalChain.MapKey.KFMIOP -> names.kfmiopLabel
            SignalChain.MapKey.KFMIRL -> names.kfmirlLabel
            else -> key.name
        }
    }
}
