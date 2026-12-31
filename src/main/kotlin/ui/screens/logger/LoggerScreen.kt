package ui.screens.logger

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import data.logger.LoggerManager
import data.logs.LogChannelCheck
import data.model.EcuPlatform
import ui.navigation.currentCarContext
import ui.screens.a2lecu.A2lToEcuPage
import ui.screens.sniffer.RamSnifferPage
import di.rememberLoggerViewModel
import di.rememberRecordingCoordinator
import domain.port.RecordingCoordinator
import domain.port.RecordingSaveStatus

/** Replaces the logger a screen creates (the replay sessions provide a [MockLoggerProcess] here). */
val LocalLoggerManager = staticCompositionLocalOf<LoggerManager?> { null }

@Composable
fun LoggerScreen(
    ecuPlatform: EcuPlatform = EcuPlatform.ME7,
    loggerManager: LoggerManager? = null,
    onOpenPlotter: ((String) -> Unit)? = null,
) {
    val injectedLogger = loggerManager ?: LocalLoggerManager.current
    val vm = rememberLoggerViewModel()
    vm.bindContext(ecuPlatform, injectedLogger)
    val state by vm.uiState.collectAsState()
    val calibration by vm.calibrationState.collectAsState()
    val stepVariables = remember(state.openCar, state.parsedEcuFile, state.usesStandardDids(), calibration, state.ecuLoading, state.logHeaders) {
        if (state.usesStandardDids() || state.parsedEcuFile != null && !state.ecuLoading) state.stepVariables(calibration)
        else LoggerStepVariables()
    }

    val car = state.openCar
    val loggerEcu = remember(car, state.parsedEcuFile, state.logHeaders) {
        val ecu = state.parsedEcuFile
        if (car == null || ecu == null) ecu else {
            val ds1Only = LogChannelCheck.ds1OnlyNames(car, state.logHeaders)
            ecu.copy(entries = ecu.entries.filterValues { it.name.lowercase(java.util.Locale.ROOT) !in ds1Only })
        }
    }
    val modeLogger = state.modeLogger
    val loggerStatus = state.loggerStatus
    val statusMessage = state.statusMessage
    val variables = state.variables
    val currentSession = state.currentSession
    val latestSample = state.latestSample
    val recentSamples = state.recentSamples
    val pullSamples = state.pullSamples
    val selectedTab = state.selectedTab

    // Focus for keyboard events
    val focusRequester = remember { FocusRequester() }

    // Recordings are saved by the app-scoped RecordingCoordinator, which keeps watching this logger when the screen is gone.
    val coordinator = rememberRecordingCoordinator()
    val watch = remember(coordinator, modeLogger, car?.id) {
        if (car != null && modeLogger != null) coordinator.watch(modeLogger, car) else null
    }
    car?.let { watch?.car = it }
    val saveState by (watch?.save ?: remember { kotlinx.coroutines.flow.MutableStateFlow<RecordingSaveStatus>(RecordingSaveStatus.None) }).collectAsState()
    val recordingPhase by (watch?.phase ?: remember { kotlinx.coroutines.flow.MutableStateFlow(RecordingCoordinator.Phase.IDLE) }).collectAsState()
    val frozenTarget by (watch?.target ?: remember { kotlinx.coroutines.flow.MutableStateFlow<RecordingCoordinator.Target?>(null) }).collectAsState()
    val recording = LoggerRecording(
        save = saveState,
        phase = recordingPhase,
        target = if (recordingPhase == RecordingCoordinator.Phase.IDLE) null else frozenTarget?.revision,
    )

    // Request focus on first composition for keyboard events
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    event.isCtrlPressed && event.isShiftPressed &&
                    event.key == Key.D
                ) {
                    vm.toggleDevMode()
                    true
                } else false
            }
    ) {
        if (!state.showFrame) {
            LoggerPage(state, vm, watch, recording, onOpenPlotter)
        } else LoggerFrame(state, vm, watch, recording) {
            when (selectedTab) {
                CONNECTION_TAB -> ConnectionTab(
                    visibleModes = state.availableModes,
                    loggerMode = state.loggerMode,
                    me7loggerPath = state.me7loggerPath,
                    comPort = state.comPort,
                    ecuFile = state.ecuFile,
                    cfgFile = state.cfgFile,
                    connectionType = state.connectionType,
                    ftdiMode = state.ftdiMode,
                    ftdiValue = state.ftdiValue,
                    overrideSps = state.overrideSps,
                    samplesPerSecond = state.samplesPerSecond,
                    overrideBaud = state.overrideBaud,
                    baudRate = state.baudRate,
                    syncTimestamp = state.syncTimestamp,
                    absoluteTimestamps = state.absoluteTimestamps,
                    millisecondTimestamps = state.millisecondTimestamps,
                    outputLogFile = state.outputLogFile,
                    realTimeWrite = state.realTimeWrite,
                    loggerStatus = loggerStatus,
                    canAdapterType = state.canAdapterType,
                    pcanChannel = state.pcanChannel,
                    pcanStatus = state.pcanStatus,
                    udsLoggingMethod = state.udsLoggingMethod,
                    canBitrate = state.canBitrate,
                    canTxId = state.canTxId,
                    canRxId = state.canRxId,
                    serialPorts = state.serialPorts,
                    probeResult = state.probeResult,
                    isProbing = state.isProbing,
                    onLoggerModeChange = vm::selectLoggerMode,
                    onMe7loggerPathChange = vm::setMe7loggerPath,
                    onComPortChange = vm::setComPort,
                    onEcuFileChange = vm::setEcuFile,
                    onCfgFileChange = vm::setCfgFile,
                    onConnectionTypeChange = vm::setConnectionType,
                    onFtdiModeChange = vm::setFtdiMode,
                    onFtdiValueChange = vm::setFtdiValue,
                    onOverrideSpsChange = vm::setOverrideSps,
                    onSamplesPerSecondChange = vm::setSamplesPerSecond,
                    onOverrideBaudChange = vm::setOverrideBaud,
                    onBaudRateChange = vm::setBaudRate,
                    onSyncTimestampChange = vm::setSyncTimestamp,
                    onAbsoluteTimestampsChange = vm::setAbsoluteTimestamps,
                    onMillisecondTimestampsChange = vm::setMillisecondTimestamps,
                    onOutputLogFileChange = vm::setOutputLogFile,
                    onRealTimeWriteChange = vm::setRealTimeWrite,
                    onCanAdapterTypeChange = vm::selectCanAdapterType,
                    onPcanChannelChange = vm::selectPcanChannel,
                    onRefreshPcan = vm::refreshPcan,
                    onUdsLoggingMethodChange = vm::selectUdsLoggingMethod,
                    onCanBitrateChange = vm::setCanBitrate,
                    onCanTxIdChange = vm::setCanTxId,
                    onCanRxIdChange = vm::setCanRxId,
                    onRefreshPorts = vm::refreshPorts,
                    onProbeEcu = vm::probeEcu,
                    onConnect = vm::connect,
                    canStartLogging = state.canStartLogging,
                    onStartLogging = {
                        vm.startLogging { if (car != null) watch?.begin(car) }
                    },
                    onStopLogging = vm::stopLogging,
                    onDisconnect = vm::disconnect,
                    onLoadLogFile = vm::loadLogFile,
                    onExportCsv = vm::exportCsv,
                    isScanningDids = state.isScanningDids,
                    didScanProgress = state.didScanProgress,
                    didScanResult = state.didScanResult,
                    onScanDidsToCsv = vm::scanDidsToCsv,
                    onCancelDidScan = vm::cancelDidScan,
                )
                VARIABLES_TAB -> when {
                    state.variablesPage == VariablesPage.A2L -> A2lToEcuPage(
                        vm.desk, car, state.parsedEcuFile, onBack = { vm.showVariablesPage(VariablesPage.TABLE) },
                    )
                    state.variablesPage == VariablesPage.SNIFFER -> RamSnifferPage(
                        vm.desk, car, state.parsedEcuFile, onBack = { vm.showVariablesPage(VariablesPage.TABLE) },
                    )
                    state.usesStandardDids() -> StandardUdsVariablesTab(
                        selectedNames = state.selectedStandardDidNames,
                        onSelectionChange = vm::setSelectedStandardDidNames,
                        stepVariables = stepVariables,
                        onApplySteps = vm::applyStepVariables,
                    )
                    else -> VariablesTab(
                        ecuFilePath = state.ecuFile,
                        ecuFile = loggerEcu,
                        ecuLoading = state.ecuLoading,
                        sources = currentCarContext().module.workflow.ecuFileSources,
                        selectedNames = state.selectedVariableNames,
                        onSelectionChange = vm::setSelectedVariableNames,
                        stepVariables = stepVariables,
                        onApplySteps = vm::applyStepVariables,
                        onSaveAsCfg = vm::saveAsCfg,
                        onChooseEcu = vm::setEcuFile,
                        onOpenPage = vm::showVariablesPage,
                    )
                }
                LIVE_DATA_TAB -> LiveDataTab(
                    variables = variables,
                    latestSample = latestSample
                )
                CHART_TAB -> ChartTab(
                    variables = variables,
                    recentSamples = recentSamples
                )
            }
        }
    }
}
