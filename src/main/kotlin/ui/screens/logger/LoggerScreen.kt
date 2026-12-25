package ui.screens.logger

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.logger.ConnectionType
import data.logger.LogSample
import data.logger.LogVariable
import data.logger.LoggerManager
import data.logger.LoggerMode
import data.logger.LoggerStatus
import data.logger.UdsLoggingMethod
import data.logger.uds.CanAdapterType
import data.logger.uds.PcanChannel
import data.logger.uds.PcanChannelInfo
import data.logger.uds.PcanChannelState
import data.logger.uds.PcanEnvironmentStatus
import data.logger.uds.StandardUdsDids
import data.logger.uds.UdsProbeResult
import data.model.EcuPlatform
import ui.navigation.currentCarContext
import ui.screens.a2lecu.A2lToEcuPage
import ui.screens.sniffer.RamSnifferPage
import data.parser.ecu.EcuFile
import di.rememberLoggerViewModel
import di.rememberRecordingCoordinator
import domain.port.RecordingCoordinator
import domain.port.RecordingSaveStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.LocalFileChooser
import ui.components.niceTickValues
import ui.theme.TqTheme
import java.io.File
import java.text.DecimalFormat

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

    val car = state.openCar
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
                        if (car != null) watch?.begin(car)
                        vm.startLogging()
                    },
                    onStopLogging = vm::stopLogging,
                    onDisconnect = vm::disconnect,
                    onLoadLogFile = vm::loadLogFile,
                    onExportCsv = vm::exportCsv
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
                    )
                    else -> VariablesTab(
                        ecuFilePath = state.ecuFile,
                        ecuFile = state.parsedEcuFile,
                        ecuLoading = state.ecuLoading,
                        sources = currentCarContext().module.workflow.ecuFileSources,
                        selectedNames = state.selectedVariableNames,
                        onSelectionChange = vm::setSelectedVariableNames,
                        onApplyBasicPreset = vm::applyBasicPreset,
                        onApplyLdrpidPreset = vm::applyLdrpidPreset,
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

@Composable
internal fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)
    )
}

@Composable
internal fun FilePickerRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    filterDescription: String,
    filter: ((String) -> Boolean)? = null
) {
    val fileChooser = LocalFileChooser.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier.weight(1f),
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        Spacer(modifier = Modifier.width(8.dp))
        IconButton(onClick = {
            val picked = fileChooser.open("Select $filterDescription", filter)
            if (picked != null) {
                onValueChange(picked.absolutePath)
            }
        }) {
            Icon(Icons.Default.FolderOpen, contentDescription = "Browse")
        }
    }
}
