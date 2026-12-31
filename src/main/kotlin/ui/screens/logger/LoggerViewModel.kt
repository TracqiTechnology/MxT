package ui.screens.logger

import data.contract.LogHeaderConfig
import data.logs.LogChannelCheck
import data.profile.ProfileCatalog
import data.logger.ConnectionType
import data.logger.FtdiIdentifier
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.LoggerMode
import data.logger.LoggerStatus
import data.logger.MockLoggerProcess
import data.logger.UdsLoggingMethod
import data.logger.uds.CanAdapterType
import data.logger.uds.PcanChannel
import data.logger.uds.PcanEnvironmentStatus
import data.logger.uds.StandardUdsDids
import data.logger.uds.UdsDidScanProgress
import data.logger.uds.UdsDidScanResult
import data.logger.uds.UdsProbeResult
import data.model.EcuPlatform
import data.parser.ecu.EcuFile
import data.project.Car
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import domain.port.RecordingCoordinator
import domain.session.CarSession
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val MAX_RECENT_SAMPLES = 500

private val DEV_LOG_FILES = listOf("open_loop_log.csv", "closed_loop_log.csv", "ldrpid_log.csv")

private data class ModeLoggerKey(
    val mode: LoggerMode,
    val adapterType: CanAdapterType,
    val carId: String?,
    val injectedLogger: LoggerManager?
)

/**
 * Immutable presentation state for [LoggerScreen].
 *
 * Encapsulates logger transport/mode selection, connection parameters, ECU/CFG parsing,
 * live sample buffering, offline log viewing, and dev-mode replay without leaking hardware
 * or project singletons into the Composable.
 */
data class LoggerUiState(
    val ecuPlatform: EcuPlatform = EcuPlatform.ME7,
    val availableModes: List<LoggerMode> = EcuModules.forPlatform(EcuPlatform.ME7).logger.supportedModes,
    val loggerMode: LoggerMode = EcuModules.forPlatform(EcuPlatform.ME7).logger.supportedModes.first(),
    val canAdapterType: CanAdapterType = CanAdapterType.SLCAN,
    val pcanChannel: String = PcanChannel.USB1.id,
    val udsLoggingMethod: UdsLoggingMethod = UdsLoggingMethod.STANDARD_DID,
    val openCar: Car? = null,
    val logHeaders: LogHeaderConfig = LogHeaderConfig.DEFAULT,
    val canStartLogging: Boolean = true,
    val modeLogger: LoggerManager? = null,
    val activeLogger: LoggerManager? = null,
    val devMode: Boolean = false,
    val selectedTab: Int = 0,
    /** True when the tabbed frame is showing, false on the Logger page. */
    val showFrame: Boolean = false,
    val variablesPage: VariablesPage = VariablesPage.TABLE,
    val ecuLoading: Boolean = false,
    val cfgLoading: Boolean = false,
    val loggerStatus: LoggerStatus = LoggerStatus.DISCONNECTED,
    val statusMessage: String = "",
    val loggerVariables: List<LogVariable> = emptyList(),
    val openedLogVariables: List<LogVariable>? = null,
    val currentSession: LogSession? = null,
    val latestSample: LogSample? = null,
    val recentSamples: List<LogSample> = emptyList(),
    val openedSamples: List<LogSample> = emptyList(),
    val pullSamples: List<LogSample> = emptyList(),
    val me7loggerPath: String = "",
    val comPort: String = "COM3",
    val ecuFile: String = "",
    val cfgFile: String = "",
    val connectionType: ConnectionType = ConnectionType.COM_PORT,
    val ftdiMode: String = "serial",
    val ftdiValue: String = "",
    val overrideSps: Boolean = false,
    val samplesPerSecond: String = "20",
    val overrideBaud: Boolean = false,
    val baudRate: String = "56000",
    val syncTimestamp: Boolean = false,
    val absoluteTimestamps: Boolean = false,
    val millisecondTimestamps: Boolean = false,
    val outputLogFile: String = "",
    val realTimeWrite: Boolean = false,
    val canBitrate: String = "500000",
    val canTxId: String = "7E0",
    val canRxId: String = "7E8",
    val serialPorts: List<String> = emptyList(),
    val pcanStatus: PcanEnvironmentStatus? = null,
    val probeResult: UdsProbeResult? = null,
    val isProbing: Boolean = false,
    val isScanningDids: Boolean = false,
    val didScanProgress: UdsDidScanProgress? = null,
    val didScanResult: UdsDidScanResult? = null,
    val parsedEcuFile: EcuFile? = null,
    val selectedVariableNames: Set<String> = emptySet(),
    val selectedStandardDidNames: Set<String> = StandardUdsDids.DEFAULTS.map { it.name }.toSet(),
    val minThrottleAngle: Double = 80.0,
    val ecuSelectionEdited: Boolean = false,
    val standardSelectionEdited: Boolean = false,
    val udsMethodEdited: Boolean = false,
) {
    val variables: List<LogVariable>
        get() = openedLogVariables ?: loggerVariables
}

/**
 * Presentation ViewModel for [LoggerScreen], bound to [CarSession] via Koin DI.
 */
class LoggerViewModel(
    private val session: CarSession,
    private val recordingCoordinator: RecordingCoordinator?,
    /** What outlives this view model while the car is open. */
    val desk: LoggerDesk,
) : Closeable {

    private val vmScope = CoroutineScope(SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.main)
    private val stateLock = Any()

    private val initialPlatform = session.context.family
    private val initialModes = EcuModules.forPlatform(initialPlatform).logger.supportedModes
    private val initialAdapter =
        if (session.loggerGateway.isPcanAvailable()) CanAdapterType.PCAN else CanAdapterType.SLCAN
    private val initialCar = session.loggerGateway.openCar.value
    private val restored = desk.form
    internal val calibrationState = session.calibration.state

    private val _uiState = MutableStateFlow(
        LoggerUiState(
            ecuPlatform = initialPlatform,
            availableModes = initialModes,
            loggerMode = restored?.loggerMode?.takeIf { it in initialModes } ?: initialModes.first(),
            canAdapterType = initialAdapter,
            openCar = initialCar,
            logHeaders = session.workspace.state.value.headersFor(initialCar),
            canStartLogging = session.loggerGateway.canStartLogging(initialCar),
            minThrottleAngle = session.settings.optimizerSettings.value.minThrottleAngle
        ).let { fresh -> restored?.let { fresh.restoring(it) } ?: fresh.withStepDefaults(calibrationState.value) }
    )
    val uiState: StateFlow<LoggerUiState> = _uiState.asStateFlow()

    private var contextInitialized = false
    private var boundPlatform: EcuPlatform = initialPlatform
    private var boundInjectedLogger: LoggerManager? = null
    private var currentModeLoggerKey: ModeLoggerKey? = null
    private var modeLoggerRef: LoggerManager? = null
    private var ownedStandaloneModeLogger: LoggerManager? = null
    private var devLoggerRef: MockLoggerProcess? = null
    private var activeLoggerRef: LoggerManager? = null
    private var devLogIndex: Int = 0
    private var wasLogging: Boolean = false

    private val liveRecentBuffer = ArrayDeque<LogSample>(MAX_RECENT_SAMPLES)
    private val liveAllSamples = ArrayList<LogSample>()

    private var loggerCollectorJobs: List<Job> = emptyList()
    private var samplesJob: Job? = null
    private var pcanInspectJob: Job? = null
    private var serialPortsJob: Job? = null
    private var ecuParseJob: Job? = null
    private var cfgParseJob: Job? = null
    private var probeJob: Job? = null
    private var didScanJob: Job? = null
    private var didScanOutputFile: File? = null
    private var didScanStreamedToFile: Boolean = false
    private var didScanGeneration: Long = 0L

    init {
        vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.loggerGateway.openCar.collect { car ->
                onOpenCarChanged(car)
            }
        }
        vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.optimizerSettings.collect { settings ->
                _uiState.update { it.copy(minThrottleAngle = settings.minThrottleAngle) }
            }
        }
        vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.workspace.state.map { it.defaultProfiles to it.userProfiles }.distinctUntilChanged().collect {
                _uiState.update { state ->
                    state.copy(logHeaders = session.workspace.state.value.headersFor(state.openCar))
                        .withStepDefaults(calibrationState.value)
                }
            }
        }
        vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            calibrationState.collect { calibration ->
                _uiState.update { it.withStepDefaults(calibration) }
            }
        }
        // A parse that was still running when the last view model closed starts again.
        restored?.let { form ->
            if (form.ecuFile.isNotEmpty() && form.parsedEcuFile == null) setEcuFile(form.ecuFile)
            if (form.cfgLoading) setCfgFile(form.cfgFile)
        }
        vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            desk.handoff.collect { handoff ->
                if (handoff != null) {
                    adoptEcu(handoff.ecu)
                    desk.handoffTaken(handoff)
                }
            }
        }
        vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            _uiState.collect { desk.form = it.form() }
        }
    }

    /** Takes an `.ecu` a sub-page saved and returns to the Logger's signal list. */
    fun adoptEcu(ecu: File) {
        setEcuFile(ecu.absolutePath)
        showVariablesPage(VariablesPage.TABLE)
    }

    /**
     * Synchronously binds the screen's [ecuPlatform] and optional [injectedLogger] (from parameter or
     * [LocalLoggerManager]) so `modeLogger`, `activeLogger`, and available modes are resolved on the
     * first composition frame.
     */
    fun bindContext(ecuPlatform: EcuPlatform, injectedLogger: LoggerManager?) {
        var staleStandalone: LoggerManager? = null
        var rebindActive: LoggerManager? = null
        var shouldInspectPcan = false
        var shouldRefreshPorts = false

        synchronized(stateLock) {
            val platformChanged = !contextInitialized || boundPlatform != ecuPlatform
            val injectedChanged = !contextInitialized || boundInjectedLogger !== injectedLogger
            if (!platformChanged && !injectedChanged && modeLoggerRef != null) return

            val modes = if (platformChanged) {
                EcuModules.forPlatform(ecuPlatform).logger.supportedModes
            } else {
                _uiState.value.availableModes
            }
            // The first binding keeps the mode the user had chosen before the page was left.
            val keptMode = _uiState.value.loggerMode.takeIf { !contextInitialized && restored != null && it in modes }
            val nextMode = if (platformChanged) keptMode ?: modes.first() else _uiState.value.loggerMode
            val adapter = _uiState.value.canAdapterType
            val car = _uiState.value.openCar

            boundPlatform = ecuPlatform
            boundInjectedLogger = injectedLogger
            contextInitialized = true

            val resolved = resolveModeLoggerLocked(nextMode, adapter, car?.id, injectedLogger)
            staleStandalone = resolved.staleStandalone
            val nextModeLogger = resolved.modeLogger
            val nextActive = devLoggerRef ?: nextModeLogger
            if (nextActive !== activeLoggerRef) {
                activeLoggerRef = nextActive
                rebindActive = nextActive
            }

            shouldInspectPcan =
                (platformChanged || rebindActive != null) &&
                    nextMode == LoggerMode.NATIVE_UDS && adapter == CanAdapterType.PCAN
            shouldRefreshPorts =
                (platformChanged || rebindActive != null) && nextMode != LoggerMode.ME7LOGGER_EXE

            _uiState.update { prev ->
                prev.copy(
                    ecuPlatform = ecuPlatform,
                    availableModes = modes,
                    loggerMode = nextMode,
                    modeLogger = nextModeLogger,
                    activeLogger = nextActive
                ).withStepDefaults(calibrationState.value)
            }
        }

        staleStandalone?.let { stopDetached(it) }
        rebindActive?.let { attachLoggerCollectors(it) }
        if (shouldInspectPcan) refreshPcan()
        if (shouldRefreshPorts) refreshPorts()
    }

    private fun onOpenCarChanged(car: Car?) {
        val canStart = session.loggerGateway.canStartLogging(car)
        var staleStandalone: LoggerManager? = null
        var rebindActive: LoggerManager? = null

        synchronized(stateLock) {
            val current = _uiState.value
            val prevCarId = current.openCar?.id
            val nextCarId = car?.id
            val needsResolve = contextInitialized && (prevCarId != nextCarId || modeLoggerRef == null)

            val nextModeLogger = if (needsResolve) {
                val resolved = resolveModeLoggerLocked(
                    current.loggerMode,
                    current.canAdapterType,
                    nextCarId,
                    boundInjectedLogger
                )
                staleStandalone = resolved.staleStandalone
                resolved.modeLogger
            } else {
                modeLoggerRef
            }

            val nextActive = devLoggerRef ?: nextModeLogger
            if (nextActive !== activeLoggerRef) {
                activeLoggerRef = nextActive
                rebindActive = nextActive
            }

            _uiState.update { prev ->
                prev.copy(
                    openCar = car,
                    logHeaders = session.workspace.state.value.headersFor(car),
                    canStartLogging = canStart,
                    modeLogger = nextModeLogger,
                    activeLogger = nextActive
                ).withStepDefaults(calibrationState.value)
            }
        }

        staleStandalone?.let { stopDetached(it) }
        rebindActive?.let { attachLoggerCollectors(it) }
    }

    private data class ResolvedModeLogger(
        val modeLogger: LoggerManager,
        val staleStandalone: LoggerManager?
    )

    private fun resolveModeLoggerLocked(
        mode: LoggerMode,
        adapterType: CanAdapterType,
        carId: String?,
        injected: LoggerManager?
    ): ResolvedModeLogger {
        val key = ModeLoggerKey(mode, adapterType, carId, injected)
        val existing = modeLoggerRef
        if (currentModeLoggerKey == key && existing != null) {
            return ResolvedModeLogger(existing, null)
        }

        val stale = ownedStandaloneModeLogger
        val created = injected ?: run {
            val create = { session.loggerGateway.createLogger(mode, adapterType) }
            if (carId != null && recordingCoordinator != null) {
                recordingCoordinator.getOrCreateLogger("$carId/$mode/$adapterType", create)
            } else create()
        }
        val isStandalone = (carId == null || recordingCoordinator == null) && injected == null

        currentModeLoggerKey = key
        modeLoggerRef = created
        ownedStandaloneModeLogger = if (isStandalone) created else null
        return ResolvedModeLogger(created, if (stale !== created) stale else null)
    }

    private fun attachLoggerCollectors(logger: LoggerManager) {
        val prevCollectors: List<Job>
        val prevSamples: Job?

        synchronized(stateLock) {
            prevCollectors = loggerCollectorJobs
            prevSamples = samplesJob
            loggerCollectorJobs = emptyList()
            samplesJob = null

            val initialStatus = logger.status.value
            val initialMsg = logger.statusMessage.value
            val initialVars = logger.variables.value
            val initialSession = logger.session.value
            wasLogging = initialStatus == LoggerStatus.LOGGING

            val existingAll = initialSession?.let { s ->
                synchronized(s.samples) { s.samples.toList() }
            }.orEmpty()
            val keepOpened = _uiState.value.openedLogVariables != null &&
                initialStatus != LoggerStatus.LOGGING &&
                existingAll.isEmpty()

            if (!keepOpened) {
                liveRecentBuffer.clear()
                liveRecentBuffer.addAll(existingAll.takeLast(MAX_RECENT_SAMPLES))
                liveAllSamples.clear()
                liveAllSamples.addAll(existingAll)
            }

            val recentSnapshot = if (keepOpened) _uiState.value.recentSamples else liveRecentBuffer.toList()
            val latestSnapshot = if (keepOpened) _uiState.value.latestSample else existingAll.lastOrNull()
            val pullSnapshot = if (keepOpened) _uiState.value.openedSamples else existingAll

            _uiState.update { prev ->
                prev.copy(
                    loggerStatus = initialStatus,
                    statusMessage = initialMsg,
                    loggerVariables = initialVars,
                    currentSession = initialSession,
                    openedLogVariables = if (initialStatus == LoggerStatus.LOGGING) null else prev.openedLogVariables,
                    openedSamples = if (initialStatus == LoggerStatus.LOGGING) emptyList() else prev.openedSamples,
                    recentSamples = recentSnapshot,
                    latestSample = latestSnapshot,
                    pullSamples = pullSnapshot
                )
            }
        }

        prevSamples?.cancel()
        prevCollectors.forEach { it.cancel() }

        val statusJob = vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            logger.status.collect { status -> onLoggerStatusChanged(logger, status) }
        }
        val messageJob = vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            logger.statusMessage.collect { msg ->
                synchronized(stateLock) {
                    if (activeLoggerRef !== logger) return@collect
                    _uiState.update { it.copy(statusMessage = msg) }
                }
            }
        }
        val varsJob = vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            logger.variables.collect { vars ->
                synchronized(stateLock) {
                    if (activeLoggerRef !== logger) return@collect
                    _uiState.update { it.copy(loggerVariables = vars) }
                }
            }
        }
        val sessionJob = vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            logger.session.collect { sess ->
                synchronized(stateLock) {
                    if (activeLoggerRef !== logger) return@collect
                    val pulls = if (_uiState.value.openedLogVariables != null) {
                        _uiState.value.openedSamples
                    } else {
                        sess?.let { s -> synchronized(s.samples) { s.samples.toList() } }
                            ?: liveRecentBuffer.toList()
                    }
                    _uiState.update { it.copy(currentSession = sess, pullSamples = pulls) }
                }
            }
        }

        synchronized(stateLock) {
            if (activeLoggerRef === logger) {
                loggerCollectorJobs = listOf(statusJob, messageJob, varsJob, sessionJob)
            } else {
                statusJob.cancel()
                messageJob.cancel()
                varsJob.cancel()
                sessionJob.cancel()
            }
        }
    }

    private fun onLoggerStatusChanged(logger: LoggerManager, status: LoggerStatus) {
        var startSampleStream = false
        var cancelSampleStream: Job? = null

        synchronized(stateLock) {
            if (activeLoggerRef !== logger) return
            val enteringLogging = status == LoggerStatus.LOGGING && (!wasLogging || samplesJob == null)
            val exitingLogging = status != LoggerStatus.LOGGING && wasLogging
            wasLogging = status == LoggerStatus.LOGGING

            if (enteringLogging) {
                cancelSampleStream = samplesJob
                samplesJob = null
                val existingAll = logger.session.value?.let { s ->
                    synchronized(s.samples) { s.samples.toList() }
                }.orEmpty()
                liveRecentBuffer.clear()
                liveRecentBuffer.addAll(existingAll.takeLast(MAX_RECENT_SAMPLES))
                liveAllSamples.clear()
                liveAllSamples.addAll(existingAll)
                val recent = liveRecentBuffer.toList()
                val latest = existingAll.lastOrNull()
                startSampleStream = true
                _uiState.update { prev ->
                    prev.copy(
                        loggerStatus = status,
                        openedLogVariables = null,
                        openedSamples = emptyList(),
                        recentSamples = recent,
                        latestSample = latest,
                        pullSamples = existingAll
                    )
                }
            } else if (exitingLogging) {
                cancelSampleStream = samplesJob
                samplesJob = null
                val finalAll = logger.session.value?.let { s ->
                    synchronized(s.samples) { s.samples.toList() }
                }
                if (finalAll != null && finalAll.isNotEmpty()) {
                    liveRecentBuffer.clear()
                    liveRecentBuffer.addAll(finalAll.takeLast(MAX_RECENT_SAMPLES))
                    liveAllSamples.clear()
                    liveAllSamples.addAll(finalAll)
                    val recent = liveRecentBuffer.toList()
                    val latest = finalAll.lastOrNull()
                    _uiState.update { prev ->
                        prev.copy(
                            loggerStatus = status,
                            recentSamples = recent,
                            latestSample = latest,
                            pullSamples = finalAll
                        )
                    }
                } else {
                    _uiState.update { prev -> prev.copy(loggerStatus = status) }
                }
            } else {
                _uiState.update { prev -> prev.copy(loggerStatus = status) }
            }
        }

        cancelSampleStream?.cancel()

        if (startSampleStream) {
            val job = vmScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                logger.samples.collect { sample ->
                    synchronized(stateLock) {
                        if (activeLoggerRef !== logger) return@collect
                        if (liveAllSamples.lastOrNull() !== sample) {
                            liveAllSamples.add(sample)
                            liveRecentBuffer.addLast(sample)
                            if (liveRecentBuffer.size > MAX_RECENT_SAMPLES) {
                                liveRecentBuffer.removeFirst()
                            }
                        }
                        val recent = liveRecentBuffer.toList()
                        val pulls = liveAllSamples.toList()
                        _uiState.update { prev ->
                            prev.copy(
                                latestSample = sample,
                                recentSamples = recent,
                                pullSamples = pulls
                            )
                        }
                    }
                }
            }
            synchronized(stateLock) {
                if (activeLoggerRef === logger && wasLogging) {
                    samplesJob = job
                } else {
                    job.cancel()
                }
            }
        }
    }

    // ── Mode & Adapter Controls ────────────────────────────────────────────────────────────

    fun selectTab(index: Int) {
        synchronized(stateLock) {
            _uiState.update { it.copy(selectedTab = index) }
        }
    }

    /** Opens the tabbed frame on tab [index]. */
    fun openFrame(index: Int) = updateField { it.copy(showFrame = true, selectedTab = index) }

    /** Back to the Logger page. */
    fun closeFrame() = updateField { it.copy(showFrame = false) }

    fun showVariablesPage(page: VariablesPage) = updateField { it.copy(variablesPage = page) }

    fun selectLoggerMode(mode: LoggerMode) {
        var staleStandalone: LoggerManager? = null
        var rebindActive: LoggerManager? = null
        var shouldInspectPcan = false
        var shouldRefreshPorts = false

        synchronized(stateLock) {
            val cur = _uiState.value
            if (cur.isProbing || cur.isScanningDids || cur.loggerMode == mode) return
            val resolved = resolveModeLoggerLocked(mode, cur.canAdapterType, cur.openCar?.id, boundInjectedLogger)
            staleStandalone = resolved.staleStandalone
            val nextActive = devLoggerRef ?: resolved.modeLogger
            if (nextActive !== activeLoggerRef) {
                activeLoggerRef = nextActive
                rebindActive = nextActive
            }
            shouldInspectPcan = mode == LoggerMode.NATIVE_UDS && cur.canAdapterType == CanAdapterType.PCAN
            shouldRefreshPorts = mode != LoggerMode.ME7LOGGER_EXE
            _uiState.update { prev ->
                prev.copy(
                    loggerMode = mode,
                    modeLogger = resolved.modeLogger,
                    activeLogger = nextActive
                )
            }
        }

        staleStandalone?.let { stopDetached(it) }
        rebindActive?.let { attachLoggerCollectors(it) }
        if (shouldInspectPcan) refreshPcan()
        if (shouldRefreshPorts) refreshPorts()
    }

    fun selectCanAdapterType(adapterType: CanAdapterType) {
        var staleStandalone: LoggerManager? = null
        var rebindActive: LoggerManager? = null
        var shouldInspectPcan = false

        synchronized(stateLock) {
            val cur = _uiState.value
            if (cur.isProbing || cur.isScanningDids) return
            val resolved = resolveModeLoggerLocked(cur.loggerMode, adapterType, cur.openCar?.id, boundInjectedLogger)
            staleStandalone = resolved.staleStandalone
            val nextActive = devLoggerRef ?: resolved.modeLogger
            if (nextActive !== activeLoggerRef) {
                activeLoggerRef = nextActive
                rebindActive = nextActive
            }
            shouldInspectPcan = cur.loggerMode == LoggerMode.NATIVE_UDS && adapterType == CanAdapterType.PCAN
            _uiState.update { prev ->
                prev.copy(
                    canAdapterType = adapterType,
                    probeResult = null,
                    modeLogger = resolved.modeLogger,
                    activeLogger = nextActive
                )
            }
        }

        staleStandalone?.let { stopDetached(it) }
        rebindActive?.let { attachLoggerCollectors(it) }
        if (shouldInspectPcan) refreshPcan()
    }

    fun selectPcanChannel(channelId: String) {
        synchronized(stateLock) {
            if (_uiState.value.isProbing || _uiState.value.isScanningDids) return
            _uiState.update { it.copy(pcanChannel = channelId, probeResult = null) }
        }
    }

    fun selectUdsLoggingMethod(method: UdsLoggingMethod) {
        synchronized(stateLock) {
            _uiState.update { it.copy(udsLoggingMethod = method, udsMethodEdited = true) }
        }
    }

    fun refreshPcan() {
        val oldJob: Job?
        synchronized(stateLock) {
            val cur = _uiState.value
            if (cur.loggerMode != LoggerMode.NATIVE_UDS || cur.canAdapterType != CanAdapterType.PCAN) return
            oldJob = pcanInspectJob
            pcanInspectJob = null
        }
        oldJob?.cancel()

        val job = vmScope.launch {
            val env = withContext(session.dispatchers.io) {
                session.loggerGateway.inspectPcanEnvironment()
            }
            synchronized(stateLock) {
                val curChannel = _uiState.value.pcanChannel
                val nextChannel = env.channels.firstOrNull { it.isConnectable }?.let { ready ->
                    if (env.channels.none { it.channel.id == curChannel && it.isConnectable }) ready.channel.id
                    else curChannel
                } ?: curChannel
                _uiState.update { it.copy(pcanStatus = env, pcanChannel = nextChannel) }
            }
        }
        synchronized(stateLock) { pcanInspectJob = job }
    }

    fun refreshPorts() {
        val oldJob: Job?
        synchronized(stateLock) {
            if (_uiState.value.loggerMode == LoggerMode.ME7LOGGER_EXE) return
            oldJob = serialPortsJob
            serialPortsJob = null
        }
        oldJob?.cancel()

        val job = vmScope.launch {
            val ports = withContext(session.dispatchers.io) {
                session.loggerGateway.listSerialPorts()
            }
            synchronized(stateLock) {
                _uiState.update { it.copy(serialPorts = ports) }
            }
        }
        synchronized(stateLock) { serialPortsJob = job }
    }

    // ── Config Fields ──────────────────────────────────────────────────────────────────────

    fun setMe7loggerPath(value: String) = updateField { it.copy(me7loggerPath = value) }
    fun setComPort(value: String) = updateField { it.copy(comPort = value) }
    fun setConnectionType(value: ConnectionType) = updateField { it.copy(connectionType = value) }
    fun setFtdiMode(value: String) = updateField { it.copy(ftdiMode = value) }
    fun setFtdiValue(value: String) = updateField { it.copy(ftdiValue = value) }
    fun setOverrideSps(value: Boolean) = updateField { it.copy(overrideSps = value) }
    fun setSamplesPerSecond(value: String) = updateField { it.copy(samplesPerSecond = value) }
    fun setOverrideBaud(value: Boolean) = updateField { it.copy(overrideBaud = value) }
    fun setBaudRate(value: String) = updateField { it.copy(baudRate = value) }
    fun setSyncTimestamp(value: Boolean) = updateField { it.copy(syncTimestamp = value) }
    fun setAbsoluteTimestamps(value: Boolean) = updateField { it.copy(absoluteTimestamps = value) }
    fun setMillisecondTimestamps(value: Boolean) = updateField { it.copy(millisecondTimestamps = value) }
    fun setOutputLogFile(value: String) = updateField { it.copy(outputLogFile = value) }
    fun setRealTimeWrite(value: Boolean) = updateField { it.copy(realTimeWrite = value) }
    fun setCanBitrate(value: String) = updateField { it.copy(canBitrate = value) }
    fun setCanTxId(value: String) = updateField { it.copy(canTxId = value) }
    fun setCanRxId(value: String) = updateField { it.copy(canRxId = value) }
    fun setSelectedVariableNames(names: Set<String>) =
        updateField { it.copy(selectedVariableNames = names, ecuSelectionEdited = true) }

    fun setSelectedStandardDidNames(names: Set<String>) =
        updateField { it.copy(selectedStandardDidNames = names, standardSelectionEdited = true) }

    internal fun applyStepVariables() {
        val state = _uiState.value
        val useStandard = state.usesStandardDids()
        val selected = state.stepVariables(calibrationState.value, useStandard).selected
        if (useStandard) {
            setSelectedStandardDidNames(selected)
        } else {
            setCfgFile("")
            setSelectedVariableNames(selected)
        }
    }

    fun setEcuFile(path: String) {
        val oldJob: Job?
        synchronized(stateLock) {
            oldJob = ecuParseJob
            ecuParseJob = null
            _uiState.update {
                it.copy(
                    ecuFile = path,
                    ecuLoading = path.isNotEmpty(),
                    parsedEcuFile = if (path.isEmpty()) null else it.parsedEcuFile
                )
            }
        }
        oldJob?.cancel()
        if (path.isEmpty()) return

        val job = vmScope.launch {
            val parsed = try {
                withContext(session.dispatchers.io) {
                    session.loggerGateway.parseEcuFile(File(path))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            synchronized(stateLock) {
                if (_uiState.value.ecuFile == path) {
                    _uiState.update { it.copy(parsedEcuFile = parsed, ecuLoading = false).withStepDefaults(calibrationState.value) }
                }
            }
        }
        synchronized(stateLock) { ecuParseJob = job }
    }

    fun setCfgFile(path: String) {
        val oldJob: Job?
        synchronized(stateLock) {
            oldJob = cfgParseJob
            cfgParseJob = null
            _uiState.update { it.copy(cfgFile = path, cfgLoading = path.isNotEmpty()) }
        }
        oldJob?.cancel()
        if (path.isEmpty()) return

        val job = vmScope.launch {
            val loaded = try {
                withContext(session.dispatchers.io) {
                    session.loggerGateway.parseCfgVariables(File(path))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            synchronized(stateLock) {
                if (_uiState.value.cfgFile == path) {
                    _uiState.update { it.copy(selectedVariableNames = loaded ?: it.selectedVariableNames, cfgLoading = false) }
                }
            }
        }
        synchronized(stateLock) { cfgParseJob = job }
    }

    // ── Logger Actions ─────────────────────────────────────────────────────────────────────

    fun probeEcu() {
        val snapshot: LoggerUiState
        val active: LoggerManager?
        val priorScanJob: Job?
        synchronized(stateLock) {
            val cur = _uiState.value
            if (cur.isProbing || cur.isScanningDids || cur.loggerStatus == LoggerStatus.LOGGING) return
            snapshot = cur
            active = activeLoggerRef
            priorScanJob = didScanJob
            _uiState.update { it.copy(isProbing = true, probeResult = null) }
        }

        val cfg = LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            comPort = snapshot.comPort,
            canAdapterType = snapshot.canAdapterType,
            pcanChannel = snapshot.pcanChannel,
            canBitrate = snapshot.canBitrate.toIntOrNull() ?: 500_000,
            canTxId = snapshot.canTxId.toIntOrNull(16) ?: 0x7E0,
            canRxId = snapshot.canRxId.toIntOrNull(16) ?: 0x7E8,
            udsLoggingMethod = snapshot.udsLoggingMethod
        )

        val job = vmScope.launch {
            val result = try {
                withContext(session.dispatchers.io) {
                    priorScanJob?.join()
                    session.loggerGateway.probeUdsEcu(active, snapshot.canAdapterType, cfg)
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    _uiState.update { it.copy(isProbing = false) }
                }
                throw e
            }
            synchronized(stateLock) {
                _uiState.update { it.copy(probeResult = result, isProbing = false) }
            }
        }
        synchronized(stateLock) { probeJob = job }
    }

    fun scanDidsToCsv(outputFile: File) {
        val snapshot: LoggerUiState
        val active: LoggerManager?
        val scanToken: Long
        val priorHardwareJob: Job?
        synchronized(stateLock) {
            val cur = _uiState.value
            if (
                cur.isProbing ||
                cur.isScanningDids ||
                cur.loggerStatus == LoggerStatus.LOGGING ||
                cur.loggerStatus == LoggerStatus.CONNECTED ||
                cur.loggerStatus == LoggerStatus.CONNECTING
            ) return
            snapshot = cur
            active = activeLoggerRef
            priorHardwareJob = didScanJob ?: probeJob
            scanToken = ++didScanGeneration
            didScanOutputFile = outputFile
            didScanStreamedToFile = false
            _uiState.update {
                it.copy(
                    isScanningDids = true,
                    didScanProgress = null,
                    didScanResult = null,
                )
            }
        }

        val cfg = LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            comPort = snapshot.comPort,
            canAdapterType = snapshot.canAdapterType,
            pcanChannel = snapshot.pcanChannel,
            canBitrate = snapshot.canBitrate.toIntOrNull() ?: 500_000,
            canTxId = snapshot.canTxId.toIntOrNull(16) ?: 0x7E0,
            canRxId = snapshot.canRxId.toIntOrNull(16) ?: 0x7E8,
            udsLoggingMethod = snapshot.udsLoggingMethod,
        )

        val job = vmScope.launch {
            val result = try {
                withContext(session.dispatchers.io) {
                    priorHardwareJob?.join()
                    session.loggerGateway.scanUdsDidsToCsv(
                        activeLogger = active,
                        adapterType = snapshot.canAdapterType,
                        config = cfg,
                        outputFile = outputFile,
                    ) { progress ->
                        synchronized(stateLock) {
                            if (didScanGeneration == scanToken) {
                                didScanStreamedToFile = true
                                if (_uiState.value.isScanningDids) {
                                    _uiState.update { it.copy(didScanProgress = progress) }
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                val streamedBeforeCancel = synchronized(stateLock) { didScanStreamedToFile }
                val partialFile = if (streamedBeforeCancel) outputFile.takeIf { it.isFile && it.length() > 0L } else null
                synchronized(stateLock) {
                    if (didScanGeneration == scanToken) {
                        didScanJob = null
                        didScanOutputFile = null
                        didScanStreamedToFile = false
                        if (_uiState.value.isScanningDids) {
                            _uiState.update {
                                it.copy(
                                    isScanningDids = false,
                                    didScanProgress = null,
                                    didScanResult = cancelledDidScanResult(partialFile),
                                )
                            }
                        }
                    } else if (didScanGeneration == scanToken + 1L && !_uiState.value.isScanningDids) {
                        didScanJob = null
                        didScanStreamedToFile = false
                        if (partialFile != null && _uiState.value.didScanResult?.cancelled == true) {
                            _uiState.update {
                                it.copy(didScanResult = cancelledDidScanResult(partialFile))
                            }
                        }
                    }
                }
                throw e
            } catch (e: Exception) {
                UdsDidScanResult(
                    success = false,
                    summary = "DID scan failed: ${e.message ?: e::class.simpleName}",
                )
            }
            synchronized(stateLock) {
                if (didScanGeneration == scanToken) {
                    didScanJob = null
                    didScanOutputFile = null
                    didScanStreamedToFile = false
                    _uiState.update {
                        it.copy(
                            isScanningDids = false,
                            didScanProgress = null,
                            didScanResult = result,
                        )
                    }
                }
            }
        }
        synchronized(stateLock) {
            if (didScanGeneration == scanToken) {
                didScanJob = job
            }
        }
    }

    fun cancelDidScan() {
        val jobToCancel: Job?
        synchronized(stateLock) {
            didScanGeneration++
            jobToCancel = didScanJob
            didScanOutputFile = null
            if (_uiState.value.isScanningDids) {
                _uiState.update {
                    it.copy(
                        isScanningDids = false,
                        didScanProgress = null,
                        didScanResult = cancelledDidScanResult(null),
                    )
                }
            }
        }
        jobToCancel?.cancel()
    }

    private fun cancelledDidScanResult(partialFile: File?): UdsDidScanResult =
        if (partialFile != null) {
            UdsDidScanResult(
                success = false,
                summary = "UDS 0x22 DID scan cancelled (partial snapshot saved to ${partialFile.name}).",
                outputFile = partialFile,
                cancelled = true,
            )
        } else {
            UdsDidScanResult(
                success = false,
                summary = "UDS 0x22 DID scan cancelled.",
                cancelled = true,
            )
        }

    fun connect() {
        val snapshot: LoggerUiState
        val active: LoggerManager
        val priorScanJob: Job?
        synchronized(stateLock) {
            snapshot = _uiState.value
            if (snapshot.isProbing || snapshot.isScanningDids) return
            active = activeLoggerRef ?: return
            priorScanJob = didScanJob
        }
        vmScope.launch {
            priorScanJob?.join()
            connect(active, snapshot)
        }
    }

    private suspend fun connect(active: LoggerManager, snapshot: LoggerUiState) {
        val config = configFor(snapshot)
        desk.connections.connected(active, config)
        active.connect(config)
    }

    /** The names chosen for recording, of whichever list the mode records from. */
    private fun LoggerUiState.loggedSelection(): Set<String> =
        if (usesStandardDids()) selectedStandardDidNames else selectedVariableNames

    private fun configFor(snapshot: LoggerUiState): LoggerConfig {
        val ftdiIdentifier = when (snapshot.ftdiMode) {
            "serial" -> if (snapshot.ftdiValue.isNotEmpty()) FtdiIdentifier.Serial(snapshot.ftdiValue) else FtdiIdentifier.None
            "description" -> if (snapshot.ftdiValue.isNotEmpty()) FtdiIdentifier.Description(snapshot.ftdiValue) else FtdiIdentifier.None
            "location" -> if (snapshot.ftdiValue.isNotEmpty()) FtdiIdentifier.Location(snapshot.ftdiValue) else FtdiIdentifier.None
            else -> FtdiIdentifier.None
        }
        return LoggerConfig(
            loggerMode = snapshot.loggerMode,
            me7loggerPath = snapshot.me7loggerPath,
            comPort = snapshot.comPort,
            ecuFile = snapshot.ecuFile,
            cfgFile = snapshot.cfgFile,
            connectionType = snapshot.connectionType,
            ftdiIdentifier = ftdiIdentifier,
            overrideSamplesPerSecond = snapshot.overrideSps,
            samplesPerSecond = snapshot.samplesPerSecond.toIntOrNull() ?: 20,
            overrideBaudRate = snapshot.overrideBaud && snapshot.loggerMode != LoggerMode.NATIVE_UDS,
            baudRate = if (snapshot.loggerMode == LoggerMode.NATIVE_UDS) 56000 else snapshot.baudRate.toIntOrNull() ?: 56000,
            syncTimestamp = snapshot.syncTimestamp,
            absoluteTimestamps = snapshot.absoluteTimestamps,
            millisecondTimestamps = snapshot.millisecondTimestamps,
            outputLogFile = snapshot.outputLogFile,
            realTimeWrite = snapshot.realTimeWrite,
            canAdapterType = snapshot.canAdapterType,
            pcanChannel = snapshot.pcanChannel,
            canBitrate = snapshot.canBitrate.toIntOrNull() ?: 500_000,
            canTxId = snapshot.canTxId.toIntOrNull(16) ?: 0x7E0,
            canRxId = snapshot.canRxId.toIntOrNull(16) ?: 0x7E8,
            udsLoggingMethod = snapshot.udsLoggingMethod,
            selectedVariableNames = snapshot.loggedSelection().toList()
        )
    }

    private var reconnecting = false

    /**
     * Starts recording. Every logger fixes its setup at Connect, so one changed since then (signals, files, port) is
     * connected again first. [beforeStart] runs once the logger is ready, right before recording.
     */
    fun startLogging(beforeStart: () -> Unit = {}) {
        val snapshot: LoggerUiState
        val active: LoggerManager
        synchronized(stateLock) {
            snapshot = _uiState.value
            if (snapshot.isProbing || snapshot.isScanningDids) return
            active = activeLoggerRef ?: return
        }
        if (reconnecting) return
        val stale = desk.connections.isStale(active, configFor(snapshot))
        reconnecting = stale
        vmScope.launch {
            if (stale) {
                try {
                    active.disconnect()
                    connect(active, snapshot)
                } finally {
                    reconnecting = false
                }
                if (active.status.value != LoggerStatus.CONNECTED) return@launch
            }
            beforeStart()
            active.startLogging()
        }
    }

    fun stopLogging() {
        val active = synchronized(stateLock) { activeLoggerRef } ?: return
        vmScope.launch { active.stopLogging() }
    }

    fun disconnect() {
        val active = synchronized(stateLock) { activeLoggerRef } ?: return
        vmScope.launch { active.disconnect() }
    }

    fun loadLogFile(file: File) {
        vmScope.launch {
            val parsed = withContext(session.dispatchers.io) {
                session.loggerGateway.parseLogFile(file)
            }
            val recent = parsed.samples.takeLast(MAX_RECENT_SAMPLES)
            val latest = parsed.samples.lastOrNull()
            val all = parsed.samples.toList()
            synchronized(stateLock) {
                liveRecentBuffer.clear()
                liveRecentBuffer.addAll(recent)
                liveAllSamples.clear()
                liveAllSamples.addAll(all)
                _uiState.update { prev ->
                    prev.copy(
                        recentSamples = recent,
                        latestSample = latest,
                        openedLogVariables = parsed.variables,
                        openedSamples = all,
                        pullSamples = all,
                        showFrame = true,
                        selectedTab = 2
                    )
                }
            }
        }
    }

    fun exportCsv(outputFile: File) {
        val sess = synchronized(stateLock) { _uiState.value.currentSession } ?: return
        vmScope.launch {
            withContext(session.dispatchers.io) {
                session.loggerGateway.exportCsv(sess, outputFile)
            }
        }
    }

    fun saveAsCfg(outputFile: File, varNames: List<String>) {
        val ecuPath: String
        val parsedEcu: EcuFile?
        synchronized(stateLock) {
            ecuPath = _uiState.value.ecuFile
            parsedEcu = _uiState.value.parsedEcuFile
        }
        vmScope.launch {
            withContext(session.dispatchers.io) {
                val ecuName = File(ecuPath).name
                val triples = varNames.map { name ->
                    val entry = parsedEcu?.entries?.get(name)
                    Triple(name, entry?.alias ?: "", entry?.comment ?: "")
                }
                session.loggerGateway.writeCfgFile(
                    outputFile = outputFile,
                    ecuFilename = ecuName,
                    variables = triples,
                    description = "Custom log configuration"
                )
            }
        }
    }

    fun toggleDevMode() {
        vmScope.launch {
            val shouldStart: Boolean
            val nextFile: File?
            val existingDev: MockLoggerProcess?

            synchronized(stateLock) {
                val cur = _uiState.value
                if (cur.isProbing || cur.isScanningDids) return@launch
                shouldStart = !cur.devMode || cur.loggerStatus != LoggerStatus.LOGGING
                existingDev = devLoggerRef
                nextFile = if (shouldStart) {
                    val file = File("example/med9/logs/${DEV_LOG_FILES[devLogIndex % DEV_LOG_FILES.size]}")
                    devLogIndex++
                    file
                } else null
            }

            if (shouldStart) {
                val logFile = nextFile ?: return@launch
                if (!logFile.exists()) return@launch
                val mock = MockLoggerProcess(replayDelayMs = 50)
                synchronized(stateLock) {
                    devLoggerRef = mock
                    activeLoggerRef = mock
                    liveRecentBuffer.clear()
                    liveAllSamples.clear()
                    _uiState.update { prev ->
                        prev.copy(
                            devMode = true,
                            activeLogger = mock,
                            recentSamples = emptyList(),
                            latestSample = null,
                            pullSamples = emptyList(),
                            openedLogVariables = null,
                            openedSamples = emptyList(),
                            showFrame = true,
                            selectedTab = 3
                        )
                    }
                }
                attachLoggerCollectors(mock)
                mock.connectWithFile(logFile)
                mock.startLogging()
            } else {
                val mock = existingDev ?: return@launch
                mock.stopLogging()

                val recorded = mock.session.value
                if (recorded != null && recorded.sampleCount > 0) {
                    withContext(session.dispatchers.io) {
                        val ts = LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)
                        )
                        val desktop = File(System.getProperty("user.home"), "Desktop")
                        val outDir = if (desktop.exists()) desktop else File(".")
                        val outFile = File(outDir, "mxt_demo_$ts.csv")
                        session.loggerGateway.exportCsv(recorded, outFile)
                    }
                }

                mock.disconnect()
                val restored: LoggerManager?
                synchronized(stateLock) {
                    devLoggerRef = null
                    restored = modeLoggerRef
                    activeLoggerRef = restored
                    _uiState.update { prev ->
                        prev.copy(devMode = false, activeLogger = restored)
                    }
                }
                restored?.let { attachLoggerCollectors(it) }
            }
        }
    }

    private inline fun updateField(crossinline transform: (LoggerUiState) -> LoggerUiState) {
        synchronized(stateLock) {
            _uiState.update { transform(it) }
        }
    }

    private fun stopDetached(logger: LoggerManager) {
        CoroutineScope(session.dispatchers.io).launch {
            try {
                logger.stopLogging()
            } catch (_: Exception) {
            }
        }
    }

    override fun close() {
        val standaloneToStop: LoggerManager?
        val devToStop: MockLoggerProcess?
        synchronized(stateLock) {
            standaloneToStop = ownedStandaloneModeLogger
            ownedStandaloneModeLogger = null
            devToStop = devLoggerRef
            devLoggerRef = null
        }
        vmScope.cancel()
        standaloneToStop?.let { stopDetached(it) }
        devToStop?.let { stopDetached(it) }
    }
}

private fun LoggerUiState.form() = LoggerForm(
    loggerMode = loggerMode,
    canAdapterType = canAdapterType,
    pcanChannel = pcanChannel,
    udsLoggingMethod = udsLoggingMethod,
    me7loggerPath = me7loggerPath,
    comPort = comPort,
    ecuFile = ecuFile,
    cfgFile = cfgFile,
    cfgLoading = cfgLoading,
    // While another file is being read the parsed one is still the file before it.
    parsedEcuFile = parsedEcuFile.takeUnless { ecuLoading },
    connectionType = connectionType,
    ftdiMode = ftdiMode,
    ftdiValue = ftdiValue,
    overrideSps = overrideSps,
    samplesPerSecond = samplesPerSecond,
    overrideBaud = overrideBaud,
    baudRate = baudRate,
    syncTimestamp = syncTimestamp,
    absoluteTimestamps = absoluteTimestamps,
    millisecondTimestamps = millisecondTimestamps,
    outputLogFile = outputLogFile,
    realTimeWrite = realTimeWrite,
    canBitrate = canBitrate,
    canTxId = canTxId,
    canRxId = canRxId,
    selectedVariableNames = selectedVariableNames,
    selectedStandardDidNames = selectedStandardDidNames,
    ecuSelectionEdited = ecuSelectionEdited,
    standardSelectionEdited = standardSelectionEdited,
    udsMethodEdited = udsMethodEdited,
    showFrame = showFrame,
    selectedTab = selectedTab,
    variablesPage = variablesPage,
)

private fun LoggerUiState.restoring(form: LoggerForm) = copy(
    canAdapterType = form.canAdapterType,
    pcanChannel = form.pcanChannel,
    udsLoggingMethod = form.udsLoggingMethod,
    me7loggerPath = form.me7loggerPath,
    comPort = form.comPort,
    ecuFile = form.ecuFile,
    cfgFile = form.cfgFile,
    parsedEcuFile = form.parsedEcuFile,
    connectionType = form.connectionType,
    ftdiMode = form.ftdiMode,
    ftdiValue = form.ftdiValue,
    overrideSps = form.overrideSps,
    samplesPerSecond = form.samplesPerSecond,
    overrideBaud = form.overrideBaud,
    baudRate = form.baudRate,
    syncTimestamp = form.syncTimestamp,
    absoluteTimestamps = form.absoluteTimestamps,
    millisecondTimestamps = form.millisecondTimestamps,
    outputLogFile = form.outputLogFile,
    realTimeWrite = form.realTimeWrite,
    canBitrate = form.canBitrate,
    canTxId = form.canTxId,
    canRxId = form.canRxId,
    selectedVariableNames = form.selectedVariableNames,
    selectedStandardDidNames = form.selectedStandardDidNames,
    ecuSelectionEdited = form.ecuSelectionEdited,
    standardSelectionEdited = form.standardSelectionEdited,
    udsMethodEdited = form.udsMethodEdited,
    showFrame = form.showFrame,
    selectedTab = form.selectedTab,
    variablesPage = form.variablesPage,
)

private fun ProjectWorkspaceState.headersFor(car: Car?): LogHeaderConfig =
    LogChannelCheck.headerConfigFor(car?.let { ProfileCatalog.effectiveSettingsFor(it, defaultProfiles, userProfiles) })

internal fun LoggerUiState.stepVariables(
    calibration: CalibrationState,
    standardUds: Boolean = usesStandardDids(),
): LoggerStepVariables {
    val car = openCar ?: return LoggerStepVariables()
    val available = if (standardUds) StandardUdsDids.ALL.map { it.name }
        else parsedEcuFile?.entries?.values?.map { it.name }.orEmpty()
    return LoggerStepVariables.forCar(car, available, calibration, logHeaders, standardUds)
}

private fun LoggerUiState.withStepDefaults(calibration: CalibrationState): LoggerUiState {
    if (openCar == null || loggerStatus == LoggerStatus.LOGGING) return this
    val ecu = if (parsedEcuFile != null) stepVariables(calibration, standardUds = false) else LoggerStepVariables()
    val dids = if (standardSelectionEdited || loggerMode != LoggerMode.NATIVE_UDS) selectedStandardDidNames else {
        stepVariables(calibration, standardUds = true).selected.ifEmpty {
            StandardUdsDids.DEFAULTS.mapTo(linkedSetOf()) { it.name }
        }
    }
    return copy(
        selectedVariableNames = if (ecuSelectionEdited || cfgFile.isNotEmpty() || ecuLoading) selectedVariableNames else ecu.selected,
        selectedStandardDidNames = dids,
        udsLoggingMethod = when {
            udsMethodEdited || loggerMode != LoggerMode.NATIVE_UDS -> udsLoggingMethod
            ecu.needsStockRowChannels -> UdsLoggingMethod.RAM_ADDRESS_2C
            else -> UdsLoggingMethod.STANDARD_DID
        },
    )
}
