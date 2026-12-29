package ui.screens.simulator

import data.contract.Me7LogFileContract
import data.logs.LogKind
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.MapAssignment
import data.project.revLabel
import data.parser.csv.WithheldCsvMap
import domain.model.simulator.ConfiguredColumnsGateway
import domain.model.simulator.checks.CheckId
import domain.model.simulator.checks.ConditionChecks
import domain.model.simulator.checks.ConditionChecksGateway
import domain.model.simulator.plant.DraftPrediction
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.plant.PullSimulationResult
import domain.model.logplotter.LogTable
import domain.model.simulator.replay.ReplayReport
import domain.model.logplotter.PlotterRun
import domain.model.logplotter.VehicleDynoProfile
import java.util.UUID
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import domain.session.CarSession
import ecu.registry.EcuModules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.parseDecimalOrNull
import java.io.Closeable
import java.io.File

/** Snapshot of ToolLogs state passed from [SimulatorScreen] to [SimulatorViewModel]. */
data class SimulatorToolLogsInput(
    val reloads: Int,
    val customised: Boolean,
    val selectedLogs: List<SimulationLogRef>,
    val sameEcuLogsByRevision: Map<Int, List<SimulationLogRef>>
)

/** The check of the simulator against revisions it did not learn from. */
sealed interface AccuracyCheck {
    data object Running : AccuracyCheck

    /** Fewer than two revisions with full-throttle pulls up to the base revision, or the user picked the logs. */
    data object NotPossible : AccuracyCheck
    data class Failed(val reason: String) : AccuracyCheck
    data class Done(val accuracy: HeldOutAccuracy) : AccuracyCheck
}

sealed interface ChecksState {
    data object NotRun : ChecksState
    data object Running : ChecksState
    data class Done(val checks: ConditionChecks) : ChecksState
    data class Failed(val reason: String) : ChecksState
}

/**
 * Immutable presentation state for [SimulatorScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `CurrentProject`, `Drafts`, `BinParser`, `XdfParser`, `ProfileManager`, or preferences.
 */
data class SimulatorUiState(
    val platform: EcuPlatform = EcuPlatform.ME7,
    val availableGears: List<Int> = listOf(2, 3, 4, 5, 6),
    val supportsMapSwitching: Boolean = false,
    val binChoices: List<SimulationBinChoice> = emptyList(),
    val selectedBaseId: String = "",
    val selectedCandidateId: String = "",
    val fallbackLogRevisions: List<Int> = emptyList(),
    val baroText: String = "",
    val iatText: String = "",
    val injRatioText: String = "1.00",
    val targetLoadText: String = "",
    val selectedGear: Int = 3,
    val ds1MapSwitchLabel: String = "Gasoline 0",
    val selectedTab: Int = 0,
    val isRunning: Boolean = false,
    val errorMessage: String? = null,
    val comparison: BinComparisonResult? = null,
    /**
     * Set only when [comparison] is the draft against the revision it came from, under the logs' own conditions, gear
     * and DS1 map slot.
     */
    val prediction: DraftPrediction? = null,
    val absoluteBoost: Boolean = false,
    val accuracy: AccuracyCheck = AccuracyCheck.NotPossible,
    /** Each half of the simulator scored on its own, from the same check as [accuracy]; null until it has run. */
    val replay: ReplayReport? = null,
    val checks: ChecksState = ChecksState.NotRun,
    val openedCheck: CheckId? = null
) {
    val baseChoice: SimulationBinChoice?
        get() = binChoices.firstOrNull { it.id == selectedBaseId } ?: binChoices.lastOrNull()

    val candidateChoice: SimulationBinChoice?
        get() = binChoices.firstOrNull { it.id == selectedCandidateId } ?: binChoices.firstOrNull()
}

private data class SimulationRunKey(
    val carId: String?,
    val platform: EcuPlatform,
    val hack5120: Boolean,
    val baseId: String?,
    val baseFileMod: Long,
    val baseHack5120: Boolean?,
    val candidateId: String?,
    val candidateFileMod: Long,
    val candidateHack5120: Boolean?,
    val definitionCount: Int,
    val tableCount: Int,
    val readCommit: Long,
    val profileVersion: Int,
    val activeProfile: ConfigurationProfile?,
    val displacementLiters: Double,
    val cylinderCount: Int,
    val selectedMaps: Map<String, MapAssignment>,
    val logsCustomized: Boolean,
    val logSignature: String,
    val history: Map<Int, List<SimulationLogRef>>,
    val revisionModes: List<Triple<Int, Boolean, Boolean>>,
    val baroText: String,
    val iatText: String,
    val injRatioText: String,
    val targetLoadText: String,
    val selectedGear: Int,
    val ds1MapSwitchLabel: String,
    val feedForward: Boolean,
    val camAngleColumn: String,
    val dynoProfile: VehicleDynoProfile?
)

private data class ChecksKey(val run: SimulationRunKey, val request: SimulationRunRequest, val gears: List<Int>)

private data class CheckNavigation(
    val iatText: String,
    val baroText: String,
    val gear: Int,
    val gearCustomized: Boolean,
    val tab: Int
)

/**
 * Presentation ViewModel for the closed-loop Engine & ECU Simulator screen, scoped to [CarSession].
 */
class SimulatorViewModel(
    private val session: CarSession,
    private val cars: StateFlow<List<Car>>? = null
) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )
    private val stateLock = Any()

    private var toolLogsInput: SimulatorToolLogsInput? = null
    private var toolLogsReady = false
    private var lastCarId: String? = null
    private var lastCarIdInitialized = false
    private var lastDefaultBaseId: String = ""
    private var lastDefaultCandidateId: String = ""
    private var gearCustomized = false
    private var ds1SwitchCustomized = false
    private var lastRunKey: SimulationRunKey? = null
    private var runSequence = 0L
    private var simulationJob: Job? = null
    private var checksJob: Job? = null
    private var lastChecksKey: ChecksKey? = null
    private var beforeCheck: CheckNavigation? = null

    private val _uiState = MutableStateFlow(
        SimulatorUiState(
            platform = session.context.family,
            absoluteBoost = session.ecuModule.workflow.capabilities.displaysAbsoluteBoostMbar
        )
    )
    val uiState: StateFlow<SimulatorUiState> = _uiState.asStateFlow()

    init {
        recomputeAndMaybeSimulate()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.workspace.state.collect { recomputeAndMaybeSimulate() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { recomputeAndMaybeSimulate() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { recomputeAndMaybeSimulate() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect { recomputeAndMaybeSimulate() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.primaryFuelingSettings.collect { recomputeAndMaybeSimulate() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.feedForward.collect { recomputeAndMaybeSimulate() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.dynoProfile.collect { recomputeAndMaybeSimulate() }
        }
        if (cars != null) {
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                cars.collect { recomputeAndMaybeSimulate() }
            }
        }
    }

    fun onToolLogsChanged(input: SimulatorToolLogsInput?) {
        val changed = synchronized(stateLock) {
            if (toolLogsReady && toolLogsInput == input) false
            else {
                toolLogsReady = true
                toolLogsInput = input
                true
            }
        }
        if (changed) recomputeAndMaybeSimulate()
    }

    fun selectBaseBin(choiceId: String) {
        synchronized(stateLock) {
            _uiState.update { it.copy(selectedBaseId = choiceId) }
        }
        recomputeAndMaybeSimulate()
    }

    fun selectCandidateBin(choiceId: String) {
        synchronized(stateLock) {
            _uiState.update { it.copy(selectedCandidateId = choiceId) }
        }
        recomputeAndMaybeSimulate()
    }

    fun onBaroTextChanged(value: String) {
        synchronized(stateLock) {
            beforeCheck = null
            _uiState.update { it.copy(baroText = value, openedCheck = null) }
        }
        recomputeAndMaybeSimulate()
    }

    fun onIatTextChanged(value: String) {
        synchronized(stateLock) {
            beforeCheck = null
            _uiState.update { it.copy(iatText = value, openedCheck = null) }
        }
        recomputeAndMaybeSimulate()
    }

    fun onInjRatioTextChanged(value: String) {
        synchronized(stateLock) { _uiState.update { it.copy(injRatioText = value) } }
        recomputeAndMaybeSimulate()
    }

    fun onTargetLoadTextChanged(value: String) {
        synchronized(stateLock) { _uiState.update { it.copy(targetLoadText = value) } }
        recomputeAndMaybeSimulate()
    }

    fun selectGear(gear: Int) {
        synchronized(stateLock) {
            gearCustomized = true
            beforeCheck = null
            _uiState.update { it.copy(selectedGear = gear, openedCheck = null) }
        }
        recomputeAndMaybeSimulate()
    }

    fun selectDs1MapSwitch(label: String) {
        synchronized(stateLock) {
            ds1SwitchCustomized = true
            _uiState.update { it.copy(ds1MapSwitchLabel = label) }
        }
        recomputeAndMaybeSimulate()
    }

    fun selectTab(tabIndex: Int) {
        synchronized(stateLock) { _uiState.update { it.copy(selectedTab = tabIndex) } }
    }

    fun toggleCheck(id: CheckId) {
        synchronized(stateLock) {
            val current = _uiState.value
            val checks = (current.checks as? ChecksState.Done)?.checks ?: return
            val check = checks.results.firstOrNull { it.id == id } ?: return
            if (checks.cases == 0 || !check.worstValue.isFinite()) return
            val previous = beforeCheck
            if (current.openedCheck == id && previous != null) {
                beforeCheck = null
                gearCustomized = previous.gearCustomized
                _uiState.value = current.copy(
                    iatText = previous.iatText, baroText = previous.baroText, selectedGear = previous.gear,
                    selectedTab = previous.tab, openedCheck = null
                )
            } else {
                if (previous == null) {
                    beforeCheck = CheckNavigation(current.iatText, current.baroText, current.selectedGear, gearCustomized, current.selectedTab)
                }
                val (iat, baro, gear) = check.worst
                gearCustomized = true
                _uiState.value = current.copy(
                    iatText = if (iat == checks.reference.iatC) "" else iat.toString().removeSuffix(".0"),
                    baroText = if (baro == checks.reference.baroMbar) "" else baro.toString().removeSuffix(".0"),
                    selectedGear = gear, selectedTab = id.tabIndex, openedCheck = id
                )
            }
        }
        recomputeAndMaybeSimulate()
    }

    override fun close() {
        simulationJob?.cancel()
        checksJob?.cancel()
        viewModelScope.cancel()
    }

    private fun recomputeAndMaybeSimulate() {
        val ws = session.workspace.state.value
        val cal = session.calibration.state.value
        val profileVersion = session.settings.profileVersion.value
        val primaryFueling = session.settings.primaryFuelingSettings.value
        val feedForward = session.settings.feedForward.value
        val dynoProfile = session.settings.dynoProfile.value
        val platform = ws.openCarFamily ?: session.context.family
        val hack5120 = if (ws.hasOpenCar) ws.openCarHack5120 else session.settings.hack5120.value
        // Setup → Log Headers' intake cam angle column, as the WDKUGDN calculation reads it.
        val camAngleColumn = ws.logHeaders[Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER]
            ?: Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.defaultHeader

        var pendingRequest: Triple<Long, SimulationRunRequest, Boolean>? = null
        var checksKey: ChecksKey? = null

        synchronized(stateLock) {
            val ecuModule = if (platform == session.context.family) session.ecuModule else EcuModules.forPlatform(platform)
            val availableGears = (2..ecuModule.simulator.defaultGearRatios().lastIndex).toList()
            val supportsMapSwitching = ecuModule.writeTargetPolicy.supportsMapSwitching

            val binChoices = buildBinChoices(ws, cal)
            val activeBin = cal.binFile?.takeIf { it.isFile } ?: ws.binFile.takeIf { it.isFile }
            val openDraft = ws.openDraft

            val defaultCandidateId = when {
                openDraft != null -> binChoices.firstOrNull { it.id == "draft-${openDraft.number}" }?.id
                activeBin != null -> binChoices.firstOrNull { sameFile(it.file, activeBin) }?.id
                else -> binChoices.firstOrNull()?.id
            } ?: ""

            val defaultBaseId = when {
                openDraft != null -> binChoices.firstOrNull { it.id == "rev-${openDraft.parent}" }?.id
                ws.hasOpenCar -> {
                    val onCar = ws.revisions.firstOrNull { it.onTheCar }?.let { "rev-${it.number}" }
                    if (onCar != null && onCar != defaultCandidateId && binChoices.any { it.id == onCar }) onCar
                    else binChoices.lastOrNull()?.id
                }
                else -> binChoices.lastOrNull()?.id
            } ?: defaultCandidateId

            val carChanged = !lastCarIdInitialized || ws.openCarId != lastCarId
            val current = _uiState.value
            val nextSelectedBaseId = when {
                carChanged || defaultBaseId != lastDefaultBaseId -> defaultBaseId
                else -> current.selectedBaseId
            }
            val nextSelectedCandidateId = when {
                carChanged || defaultCandidateId != lastDefaultCandidateId -> defaultCandidateId
                else -> current.selectedCandidateId
            }
            val nextBaroText = if (carChanged) "" else current.baroText
            val nextIatText = if (carChanged) "" else current.iatText
            val nextInjRatioText = if (carChanged) "1.00" else current.injRatioText
            val nextTargetLoadText = if (carChanged) "" else current.targetLoadText
            if (carChanged) {
                gearCustomized = false
                ds1SwitchCustomized = false
            }
            val nextSelectedGear = if (carChanged) 3 else current.selectedGear
            val requestGear = if (gearCustomized) nextSelectedGear else 0
            val nextDs1Label = if (carChanged) "Gasoline 0" else current.ds1MapSwitchLabel
            val requestDs1Label = if (ds1SwitchCustomized) nextDs1Label else "Gasoline 0"
            val requestDs1Key = if (ds1SwitchCustomized) nextDs1Label else "AUTO"

            lastCarId = ws.openCarId
            lastCarIdInitialized = true
            lastDefaultBaseId = defaultBaseId
            lastDefaultCandidateId = defaultCandidateId

            val baseChoice = binChoices.firstOrNull { it.id == nextSelectedBaseId } ?: binChoices.lastOrNull()
            val candChoice = binChoices.firstOrNull { it.id == nextSelectedCandidateId } ?: binChoices.firstOrNull()
            val baseRevNumber = baseChoice?.id?.removePrefix("rev-")?.toIntOrNull()

            val logsInput = toolLogsInput
            val effectiveLogs = resolveEffectiveLogs(logsInput, baseRevNumber).withRevisionModes(ws)
            val fallbackLogRevisions = if (
                logsInput != null &&
                !logsInput.customised &&
                effectiveLogs.isNotEmpty() &&
                effectiveLogs.none { log -> logsInput.selectedLogs.any { it.id == log.id } }
            ) {
                effectiveLogs.map { it.revision }.distinct().sorted()
            } else emptyList()

            val logSignature = "${logsInput?.reloads ?: 0}#" +
                effectiveLogs.joinToString("|") { "${it.id}:${it.sha256}:${it.hack5120}" }

            val car = cars?.value?.firstOrNull { it.id == ws.openCarId }
                ?: session.context.car?.takeIf { it.id == ws.openCarId }
            val activeProfile = car?.profileFrom(ws.defaultProfiles, ws.userProfiles)
            val selectedMaps = session.calibration.selectedMapAssignments()
            val runKey = SimulationRunKey(
                carId = ws.openCarId,
                platform = platform,
                hack5120 = hack5120,
                baseId = baseChoice?.id,
                baseFileMod = baseChoice?.file?.lastModified() ?: 0L,
                baseHack5120 = baseChoice?.hack5120,
                candidateId = candChoice?.id,
                candidateFileMod = candChoice?.file?.lastModified() ?: 0L,
                candidateHack5120 = candChoice?.hack5120,
                definitionCount = cal.tableDefinitions.size,
                tableCount = cal.tables.size,
                readCommit = cal.readCommit,
                profileVersion = profileVersion,
                activeProfile = activeProfile,
                displacementLiters = primaryFueling.displacement,
                cylinderCount = primaryFueling.numCylinders,
                selectedMaps = selectedMaps,
                logsCustomized = logsInput?.customised == true,
                logSignature = logSignature,
                history = logsInput?.takeIf { !it.customised }?.sameEcuLogsByRevision.orEmpty(),
                revisionModes = ws.revisions.map { Triple(it.number, it.hack5120, it.hasOpenDefinition) },
                baroText = nextBaroText,
                iatText = nextIatText,
                injRatioText = nextInjRatioText,
                targetLoadText = nextTargetLoadText,
                selectedGear = requestGear,
                ds1MapSwitchLabel = requestDs1Key,
                feedForward = feedForward,
                camAngleColumn = camAngleColumn,
                dynoProfile = dynoProfile
            )

            val shouldLaunch = toolLogsReady && runKey != lastRunKey
            var resetChecks = false
            if (shouldLaunch) {
                lastRunKey = runKey
                val runId = ++runSequence
                val request = SimulationRunRequest(
                    platform = platform,
                    hack5120 = hack5120,
                    hasOpenCar = ws.hasOpenCar,
                    openCarProfileName = if (car == null) ws.openCarProfileName else activeProfile?.name,
                    allProfiles = if (car == null) ws.defaultProfiles + ws.userProfiles else listOfNotNull(activeProfile),
                    primaryDisplacementLiters = primaryFueling.displacement,
                    primaryNumCylinders = primaryFueling.numCylinders,
                    activeBinFile = activeBin,
                    activeTables = cal.tables,
                    activeDefinitions = cal.tableDefinitions,
                    baseChoice = baseChoice,
                    candidateChoice = candChoice,
                    baseRevisionNumber = baseRevNumber,
                    effectiveLogs = effectiveLogs,
                    useCarHistory = logsInput != null && !logsInput.customised,
                    sameEcuLogsByRevision = logsInput?.sameEcuLogsByRevision.orEmpty().mapValues { it.value.withRevisionModes(ws) },
                    baroOverrideMbar = nextBaroText.parseDecimalOrNull()?.takeIf { it in 650.0..1120.0 },
                    iatOverrideC = nextIatText.parseDecimalOrNull()?.takeIf { it in -20.0..110.0 },
                    injectorFlowRatio = nextInjRatioText.parseDecimalOrNull()?.takeIf { it in 0.3..3.5 } ?: 1.0,
                    targetLoadOverridePct = nextTargetLoadText.parseDecimalOrNull()?.takeIf { it in 50.0..480.0 },
                    gear = requestGear,
                    ds1MapSwitchLabel = requestDs1Label,
                    ds1SwitchAutoDetect = !ds1SwitchCustomized,
                    selectedMaps = selectedMaps,
                    revisionBins = ws.revisions.filter { it.hasOpenDefinition }
                        .mapNotNull { rev -> binChoices.firstOrNull { it.id == "rev-${rev.number}" }?.let { rev.number to it } }.toMap(),
                    feedForward = feedForward,
                    dynoProfile = dynoProfile
                )
                val nextChecksKey = ChecksKey(
                    runKey.copy(baroText = "", iatText = "", selectedGear = 0),
                    request.copy(baroOverrideMbar = null, iatOverrideC = null, gear = 0),
                    availableGears
                )
                checksKey = nextChecksKey
                if (lastChecksKey != nextChecksKey) {
                    checksJob?.cancel()
                    checksJob = null
                    lastChecksKey = nextChecksKey
                    beforeCheck = null
                    resetChecks = true
                }
                val isDraftAgainstParent = ws.openDraft?.let {
                    candChoice?.id == "draft-${it.number}" && baseChoice?.id == "rev-${it.parent}"
                } == true
                val whatIf = request.baroOverrideMbar != null || request.iatOverrideC != null ||
                    request.injectorFlowRatio != 1.0 || request.targetLoadOverridePct != null
                pendingRequest = Triple(runId, request, isDraftAgainstParent && !whatIf)
            }

            _uiState.update { prev ->
                prev.copy(
                    platform = platform,
                    absoluteBoost = ecuModule.workflow.capabilities.displaysAbsoluteBoostMbar,
                    availableGears = availableGears,
                    supportsMapSwitching = supportsMapSwitching,
                    binChoices = binChoices,
                    selectedBaseId = nextSelectedBaseId,
                    selectedCandidateId = nextSelectedCandidateId,
                    fallbackLogRevisions = fallbackLogRevisions,
                    baroText = nextBaroText,
                    iatText = nextIatText,
                    injRatioText = nextInjRatioText,
                    targetLoadText = nextTargetLoadText,
                    selectedGear = nextSelectedGear,
                    ds1MapSwitchLabel = nextDs1Label,
                    isRunning = if (shouldLaunch) true else prev.isRunning,
                    errorMessage = if (shouldLaunch) null else prev.errorMessage,
                    prediction = if (shouldLaunch) null else prev.prediction,
                    checks = if (resetChecks) ChecksState.NotRun else prev.checks,
                    openedCheck = if (resetChecks) null else prev.openedCheck
                )
            }
        }

        val (runId, request, predicts) = pendingRequest ?: return
        val sweepKey = requireNotNull(checksKey)
        val newest = request.baseRevisionNumber ?: Int.MAX_VALUE
        val checkable = request.useCarHistory && request.sameEcuLogsByRevision.count { (revision, logs) ->
            revision <= newest && logs.any { it.kind != LogKind.WIDEBAND_CSV }
        } >= 2
        synchronized(stateLock) {
            // Another thread's change was worked out since: its run is the one that counts, and cancelling it would leave none.
            if (runId != runSequence) return
            simulationJob?.cancel()
            simulationJob = viewModelScope.launch {
                try {
                    val result = withContext(session.dispatchers.io) {
                        val gateway = session.simulator
                        (gateway as? ConfiguredColumnsGateway)?.runComparison(request, camAngleColumn)
                            ?: gateway.runComparison(request)
                    }.withReasons(session.calibration.state.value.withheldDefinitions)
                    synchronized(stateLock) {
                        if (runId == runSequence) {
                            val syncedGear = if (!gearCustomized) result.baseResult.conditions.gear else _uiState.value.selectedGear
                            val syncedDs1 = if (!ds1SwitchCustomized) {
                                result.plant.baseCalibration.ds1MapSwitchLabel ?: _uiState.value.ds1MapSwitchLabel
                            } else {
                                _uiState.value.ds1MapSwitchLabel
                            }
                            completed = request to result
                            _uiState.update {
                                it.copy(
                                    comparison = result,
                                    prediction = if (predicts && result.asLogged && result.mapChanges.isNotEmpty()) {
                                        DraftPrediction.of(
                                            result.baseResult.steps, result.candidateResult.steps,
                                            EcuModules.forPlatform(request.platform).physics.usesAdaptiveVeModel
                                        )
                                    } else null,
                                    accuracy = if (checkable) AccuracyCheck.Running else AccuracyCheck.NotPossible,
                                    replay = null,
                                    selectedGear = syncedGear,
                                    ds1MapSwitchLabel = syncedDs1,
                                    isRunning = false,
                                    errorMessage = null
                                )
                            }
                            startChecks(sweepKey)
                        }
                    }
                    if (!checkable) return@launch
                    delay(CHECK_AFTER_MS)
                    val (accuracy, replay) = withContext(session.dispatchers.io) { checkAccuracy(request, camAngleColumn) }
                    synchronized(stateLock) {
                        if (runId == runSequence) _uiState.update { it.copy(accuracy = accuracy, replay = replay) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    synchronized(stateLock) {
                        if (runId == runSequence) {
                            _uiState.update {
                                it.copy(
                                    errorMessage = e.message ?: e::class.simpleName ?: "Simulation failed",
                                    accuracy = AccuracyCheck.NotPossible,
                                    replay = null,
                                    isRunning = false
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /** What [SimulatorUiState.comparison] was run from, for the Plotter's labels. */
    private var completed: Pair<SimulationRunRequest, BinComparisonResult>? = null

    /** The pair on screen as the Plotter shows a run; null while there is none or the next is being worked out. */
    fun plotterRun(): PlotterRun? {
        val (request, result) = synchronized(stateLock) { completed?.takeIf { it.second === _uiState.value.comparison && !_uiState.value.isRunning } }
            ?: return null
        val ws = session.workspace.state.value
        val carId = ws.openCarId ?: return null
        fun side(id: String, choice: SimulationBinChoice?, side: String, pull: PullSimulationResult): LogTable {
            val revision = choice?.id?.removePrefix("rev-")?.toIntOrNull()
            val name = revision?.let(::revLabel) ?: choice?.label ?: "BIN"
            return PlotterRun.table(id, "$name · simulated $side", revision, request.platform, pull, ws.logHeaders)
        }
        return PlotterRun(
            carId, UUID.randomUUID().toString(),
            base = side(PlotterRun.BASE_ID, request.baseChoice, "base", result.baseResult),
            candidate = side(PlotterRun.CANDIDATE_ID, request.candidateChoice, "candidate", result.candidateResult)
        )
    }

    /** Called under stateLock after the comparison is ready. Condition changes leave this job alone. */
    private fun startChecks(key: ChecksKey) {
        val gateway = session.simulator as? ConditionChecksGateway ?: return
        if (lastChecksKey != key || checksJob != null) return
        _uiState.update { it.copy(checks = ChecksState.Running) }
        checksJob = viewModelScope.launch(session.dispatchers.default) {
            val state = try {
                gateway.runChecks(key.request, key.run.camAngleColumn, key.gears) { isActive }
                    ?.let(ChecksState::Done) ?: ChecksState.NotRun
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ChecksState.Failed(e.message ?: "Checks failed")
            }
            synchronized(stateLock) {
                if (isActive && lastChecksKey == key) _uiState.update { it.copy(checks = state) }
            }
        }
    }

    /** A map the definition holds back on purpose says why in the list of inputs. */
    private fun BinComparisonResult.withReasons(withheld: List<WithheldCsvMap>): BinComparisonResult {
        val reasons = withheld.associate { it.name to it.reason }
        return copy(baseCoverage = baseCoverage.withReasons(reasons), candidateCoverage = candidateCoverage.withReasons(reasons))
    }

    /** The comparison stands without the check, so one that fails says so in its place. */
    private fun checkAccuracy(request: SimulationRunRequest, camAngleColumn: String): Pair<AccuracyCheck, ReplayReport?> = try {
        val report = session.simulator.replayReport(request, camAngleColumn)
        (report.closedLoop?.let(AccuracyCheck::Done) ?: AccuracyCheck.NotPossible) to report
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AccuracyCheck.Failed(e.message ?: e::class.simpleName ?: "failed") to null
    }

    private fun buildBinChoices(
        ws: ProjectWorkspaceState,
        cal: CalibrationState
    ): List<SimulationBinChoice> {
        val list = mutableListOf<SimulationBinChoice>()
        if (ws.hasOpenCar) {
            val draft = ws.openDraft
            if (draft != null && draft.binFile.isFile) {
                list += SimulationBinChoice(
                    id = "draft-${draft.number}",
                    label = "${revLabel(draft.number)} DRAFT (from ${revLabel(draft.parent)})",
                    file = draft.binFile,
                    hack5120 = draft.hack5120
                )
            }
            for (rev in ws.revisions.sortedByDescending { it.number }) {
                if (rev.file.isFile) {
                    val tag = if (rev.onTheCar) " · on car" else ""
                    val desc = rev.name.takeIf { it.isNotBlank() && !it.equals("R${rev.number}", ignoreCase = true) }
                        ?.let { " ($it)" } ?: ""
                    list += SimulationBinChoice(
                        id = "rev-${rev.number}",
                        label = "${revLabel(rev.number)}$desc$tag",
                        file = rev.file,
                        hack5120 = rev.hack5120
                    )
                }
            }
        }
        val activeBin = cal.binFile?.takeIf { it.isFile } ?: ws.binFile.takeIf { it.isFile }
        if (activeBin != null && list.none { sameFile(it.file, activeBin) }) {
            list.add(0, SimulationBinChoice("active", activeBin.name, activeBin, hack5120 = ws.openCarHack5120))
        }
        return list
    }

    /** Each log with the 5120-hack mode of the revision it was recorded on. */
    private fun List<SimulationLogRef>.withRevisionModes(ws: ProjectWorkspaceState): List<SimulationLogRef> =
        map { it.copy(hack5120 = ws.hack5120For(it.revision)) }

    private fun resolveEffectiveLogs(
        input: SimulatorToolLogsInput?,
        baseRevNumber: Int?
    ): List<SimulationLogRef> {
        if (input == null) return emptyList()
        if (input.customised) return input.selectedLogs

        // A wideband log alone calibrates nothing.
        fun List<SimulationLogRef>.orNone() = takeIf { logs -> logs.any { it.kind != LogKind.WIDEBAND_CSV } }.orEmpty()
        val fromBase = baseRevNumber?.let { input.sameEcuLogsByRevision[it] }.orEmpty().orNone()
        if (fromBase.isNotEmpty()) return fromBase
        if (input.selectedLogs.orNone().isNotEmpty()) return input.selectedLogs

        val candidates = input.sameEcuLogsByRevision.entries
            .mapNotNull { (rev, list) -> list.orNone().takeIf { it.isNotEmpty() }?.let { rev to it } }
        val prior = baseRevNumber?.let { b ->
            candidates.filter { it.first <= b }.maxByOrNull { it.first }
        }
        return (prior ?: candidates.maxByOrNull { it.first })?.second.orEmpty()
    }

    private fun sameFile(a: File, b: File): Boolean =
        runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a.absolutePath == b.absolutePath)

    private companion object {
        /** The check cannot be stopped once it runs, so it waits until the user has stopped typing. */
        const val CHECK_AFTER_MS = 400L
    }
}

internal val CheckId.tabIndex: Int
    get() = when (this) {
        CheckId.LEAN, CheckId.INJECTOR_DUTY, CheckId.MAF_VOLTAGE -> 1
        CheckId.KNOCK -> 3
        else -> 0
    }
