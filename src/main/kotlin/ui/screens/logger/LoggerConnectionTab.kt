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

@Composable
internal fun ConnectionTab(
    visibleModes: List<LoggerMode>,
    loggerMode: LoggerMode,
    me7loggerPath: String,
    comPort: String,
    ecuFile: String,
    cfgFile: String,
    connectionType: ConnectionType,
    ftdiMode: String,
    ftdiValue: String,
    overrideSps: Boolean,
    samplesPerSecond: String,
    overrideBaud: Boolean,
    baudRate: String,
    syncTimestamp: Boolean,
    absoluteTimestamps: Boolean,
    millisecondTimestamps: Boolean,
    outputLogFile: String,
    realTimeWrite: Boolean,
    loggerStatus: LoggerStatus,
    canAdapterType: CanAdapterType,
    pcanChannel: String,
    pcanStatus: PcanEnvironmentStatus?,
    udsLoggingMethod: UdsLoggingMethod,
    canBitrate: String,
    canTxId: String,
    canRxId: String,
    serialPorts: List<String>,
    probeResult: UdsProbeResult?,
    isProbing: Boolean,
    onLoggerModeChange: (LoggerMode) -> Unit,
    onMe7loggerPathChange: (String) -> Unit,
    onComPortChange: (String) -> Unit,
    onEcuFileChange: (String) -> Unit,
    onCfgFileChange: (String) -> Unit,
    onConnectionTypeChange: (ConnectionType) -> Unit,
    onFtdiModeChange: (String) -> Unit,
    onFtdiValueChange: (String) -> Unit,
    onOverrideSpsChange: (Boolean) -> Unit,
    onSamplesPerSecondChange: (String) -> Unit,
    onOverrideBaudChange: (Boolean) -> Unit,
    onBaudRateChange: (String) -> Unit,
    onSyncTimestampChange: (Boolean) -> Unit,
    onAbsoluteTimestampsChange: (Boolean) -> Unit,
    onMillisecondTimestampsChange: (Boolean) -> Unit,
    onOutputLogFileChange: (String) -> Unit,
    onRealTimeWriteChange: (Boolean) -> Unit,
    onCanAdapterTypeChange: (CanAdapterType) -> Unit,
    onPcanChannelChange: (String) -> Unit,
    onRefreshPcan: () -> Unit,
    onUdsLoggingMethodChange: (UdsLoggingMethod) -> Unit,
    onCanBitrateChange: (String) -> Unit,
    onCanTxIdChange: (String) -> Unit,
    onCanRxIdChange: (String) -> Unit,
    onRefreshPorts: () -> Unit,
    onProbeEcu: () -> Unit,
    onConnect: () -> Unit,
    canStartLogging: Boolean,
    onStartLogging: () -> Unit,
    onStopLogging: () -> Unit,
    onDisconnect: () -> Unit,
    onLoadLogFile: (File) -> Unit,
    onExportCsv: (File) -> Unit
) {
    val fileChooser = LocalFileChooser.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {

        // Section 0: Logger Mode
        SectionTitle("Logger Mode")

        SingleChoiceSegmentedButtonRow(modifier = Modifier.padding(bottom = 8.dp)) {
            visibleModes.forEachIndexed { index, mode ->
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = visibleModes.size),
                    onClick = { onLoggerModeChange(mode) },
                    selected = loggerMode == mode
                ) { Text(mode.label, style = MaterialTheme.typography.labelSmall, maxLines = 1) }
            }
        }

        Text(
            loggerMode.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp)
        )

        // UDS Logging Method selector for MED17
        if (loggerMode == LoggerMode.NATIVE_UDS) {
            SectionTitle("Logging Method")
            SingleChoiceSegmentedButtonRow(modifier = Modifier.padding(bottom = 6.dp)) {
                UdsLoggingMethod.entries.forEachIndexed { idx, method ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = UdsLoggingMethod.entries.size),
                        onClick = { onUdsLoggingMethodChange(method) },
                        selected = udsLoggingMethod == method,
                        modifier = Modifier.testTag("logger-uds-method-${method.name}"),
                    ) { Text(method.label, style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                }
            }
            Text(
                udsLoggingMethod.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        // Section 1: Files (not needed for zero-config Standard UDS 0x22 mode)
        val needsFiles = loggerMode != LoggerMode.NATIVE_UDS || udsLoggingMethod == UdsLoggingMethod.RAM_ADDRESS_2C
        if (needsFiles) {
            SectionTitle("Files")

            if (loggerMode == LoggerMode.ME7LOGGER_EXE) {
                FilePickerRow(
                    label = "ME7Logger.exe",
                    value = me7loggerPath,
                    onValueChange = onMe7loggerPathChange,
                    filterDescription = "ME7Logger executable",
                    filter = { it.endsWith(".exe", ignoreCase = true) }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            FilePickerRow(
                label = ".ecu File",
                value = ecuFile,
                onValueChange = onEcuFileChange,
                filterDescription = "ECU characteristics",
                filter = { it.endsWith(".ecu", ignoreCase = true) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            if (loggerMode == LoggerMode.ME7LOGGER_EXE) {
                FilePickerRow(
                    label = ".cfg File",
                    value = cfgFile,
                    onValueChange = onCfgFileChange,
                    filterDescription = "Log configuration",
                    filter = { it.endsWith(".cfg", ignoreCase = true) }
                )
            } else {
                FilePickerRow(
                    label = ".cfg File (optional)",
                    value = cfgFile,
                    onValueChange = onCfgFileChange,
                    filterDescription = "Log configuration",
                    filter = { it.endsWith(".cfg", ignoreCase = true) }
                )
            }
        }

        // Section 2: Connection
        SectionTitle("Connection")

        when (loggerMode) {
            LoggerMode.ME7LOGGER_EXE -> {
                // Existing COM / FTDI selector
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                ) {
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        onClick = { onConnectionTypeChange(ConnectionType.COM_PORT) },
                        selected = connectionType == ConnectionType.COM_PORT
                    ) { Text("COM Port", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        onClick = { onConnectionTypeChange(ConnectionType.FTDI) },
                        selected = connectionType == ConnectionType.FTDI
                    ) { Text("FTDI", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                }

                if (connectionType == ConnectionType.COM_PORT) {
                    OutlinedTextField(
                        value = comPort,
                        onValueChange = onComPortChange,
                        label = { Text("COM Port") },
                        singleLine = true,
                        modifier = Modifier.width(200.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                } else {
                    val ftdiOptions = listOf("serial" to "Serial Number", "description" to "Description", "location" to "USB Location")
                    for ((key, label) in ftdiOptions) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                        ) {
                            RadioButton(
                                selected = ftdiMode == key,
                                onClick = { onFtdiModeChange(key) }
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            OutlinedTextField(
                                value = if (ftdiMode == key) ftdiValue else "",
                                onValueChange = { if (ftdiMode == key) onFtdiValueChange(it) },
                                label = { Text(label) },
                                singleLine = true,
                                enabled = ftdiMode == key,
                                modifier = Modifier.width(300.dp),
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                            )
                        }
                    }
                }
            }

            LoggerMode.NATIVE_KWP2000 -> {
                // Serial port dropdown for K-line
                Text("Serial Port", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(bottom = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (serialPorts.isEmpty()) {
                        OutlinedTextField(
                            value = comPort,
                            onValueChange = onComPortChange,
                            label = { Text("Port name (e.g. /dev/ttyUSB0, COM3)") },
                            singleLine = true,
                            modifier = Modifier.width(350.dp),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                        )
                    } else {
                        var expanded by remember { mutableStateOf(false) }
                        Box {
                            OutlinedTextField(
                                value = comPort,
                                onValueChange = onComPortChange,
                                label = { Text("Serial Port") },
                                singleLine = true,
                                modifier = Modifier.width(350.dp),
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                trailingIcon = {
                                    IconButton(onClick = { expanded = !expanded }) {
                                        Icon(
                                            if (expanded) Icons.Default.ArrowDropUp else Icons.Default.ArrowDropDown,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            )
                            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                serialPorts.forEach { port ->
                                    DropdownMenuItem(
                                        text = { Text(port, style = MaterialTheme.typography.bodySmall) },
                                        onClick = { onComPortChange(port.substringBefore(" -")); expanded = false }
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    IconButton(onClick = onRefreshPorts) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = "Refresh serial ports",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            LoggerMode.NATIVE_UDS -> {
                // CAN adapter type selector
                Text("CAN Adapter", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(bottom = 4.dp))
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                ) {
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        onClick = { onCanAdapterTypeChange(CanAdapterType.SLCAN) },
                        selected = canAdapterType == CanAdapterType.SLCAN
                    ) { Text("SLCAN", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        onClick = { onCanAdapterTypeChange(CanAdapterType.PCAN) },
                        selected = canAdapterType == CanAdapterType.PCAN
                    ) { Text("PCAN", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                }

                if (canAdapterType == CanAdapterType.PCAN) {
                    val env = pcanStatus
                    val (pcanHint, pcanColor) = when {
                        env == null -> "Checking PEAK PCAN driver..." to MaterialTheme.colorScheme.onSurfaceVariant
                        env.driverLoaded && env.connectedChannels.any { it.isConnectable } -> env.hintMessage to TqTheme.colors.lime
                        env.driverLoaded -> env.hintMessage to TqTheme.colors.amber
                        else -> env.hintMessage to MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        pcanHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = pcanColor,
                        modifier = Modifier.padding(bottom = 8.dp).testTag("logger-pcan-status")
                    )

                    // PCAN USB Channel selector (PCAN-USB 1..8) + Refresh button
                    var pcanMenuOpen by remember { mutableStateOf(false) }
                    val selectedInfo = env?.channels?.firstOrNull { it.channel.id == pcanChannel }
                    val selectedChannel = PcanChannel.fromId(pcanChannel)
                    val channelLabel = buildString {
                        append(selectedChannel.displayName)
                        if (selectedInfo != null) append(" (${selectedInfo.state.label})")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            OutlinedTextField(
                                value = channelLabel,
                                onValueChange = {},
                                readOnly = true,
                                label = { Text("PCAN Channel") },
                                singleLine = true,
                                modifier = Modifier.width(300.dp).testTag("logger-pcan-channel"),
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                trailingIcon = {
                                    IconButton(onClick = { pcanMenuOpen = !pcanMenuOpen }) {
                                        Icon(
                                            if (pcanMenuOpen) Icons.Default.ArrowDropUp else Icons.Default.ArrowDropDown,
                                            contentDescription = "Select PCAN channel",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                },
                            )
                            DropdownMenu(expanded = pcanMenuOpen, onDismissRequest = { pcanMenuOpen = false }) {
                                val options = env?.channels?.takeIf { it.isNotEmpty() }
                                    ?: PcanChannel.entries.map { PcanChannelInfo(it, PcanChannelState.UNAVAILABLE) }
                                options.forEach { info ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                "${info.channel.displayName} — ${info.state.label}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (info.isConnectable) TqTheme.colors.lime else MaterialTheme.colorScheme.onSurface,
                                            )
                                        },
                                        onClick = {
                                            onPcanChannelChange(info.channel.id)
                                            pcanMenuOpen = false
                                        },
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        IconButton(onClick = onRefreshPcan) {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = "Refresh PCAN adapters",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                // Port selection (SLCAN uses serial port)
                if (canAdapterType == CanAdapterType.SLCAN) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (serialPorts.isEmpty()) {
                            OutlinedTextField(
                                value = comPort,
                                onValueChange = onComPortChange,
                                label = { Text("SLCAN Port (e.g. /dev/ttyACM0, COM3)") },
                                singleLine = true,
                                modifier = Modifier.width(350.dp),
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                            )
                        } else {
                            var expanded by remember { mutableStateOf(false) }
                            Box {
                                OutlinedTextField(
                                    value = comPort,
                                    onValueChange = onComPortChange,
                                    label = { Text("SLCAN Serial Port") },
                                    singleLine = true,
                                    modifier = Modifier.width(350.dp),
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    trailingIcon = {
                                        IconButton(onClick = { expanded = !expanded }) {
                                            Icon(
                                                if (expanded) Icons.Default.ArrowDropUp else Icons.Default.ArrowDropDown,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                )
                                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                    serialPorts.forEach { port ->
                                        DropdownMenuItem(
                                            text = { Text(port, style = MaterialTheme.typography.bodySmall) },
                                            onClick = { onComPortChange(port.substringBefore(" -")); expanded = false }
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        IconButton(onClick = onRefreshPorts) {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = "Refresh serial ports",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // CAN bitrate
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = canBitrate,
                        onValueChange = onCanBitrateChange,
                        label = { Text("CAN Bitrate") },
                        singleLine = true,
                        modifier = Modifier.width(150.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                    OutlinedTextField(
                        value = canTxId,
                        onValueChange = onCanTxIdChange,
                        label = { Text("TX ID (hex)") },
                        singleLine = true,
                        modifier = Modifier.width(120.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                    OutlinedTextField(
                        value = canRxId,
                        onValueChange = onCanRxIdChange,
                        label = { Text("RX ID (hex)") },
                        singleLine = true,
                        modifier = Modifier.width(120.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                }
            }
        }

        // Section 3: Sampling (shown for all modes)
        SectionTitle("Sampling")

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Checkbox(checked = overrideSps, onCheckedChange = onOverrideSpsChange)
            Spacer(modifier = Modifier.width(4.dp))
            Text("Override samples/sec", style = MaterialTheme.typography.bodySmall)
            Spacer(modifier = Modifier.width(12.dp))
            OutlinedTextField(
                value = samplesPerSecond,
                onValueChange = onSamplesPerSecondChange,
                label = { Text("SPS (1-50)") },
                singleLine = true,
                enabled = overrideSps,
                modifier = Modifier.width(120.dp),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            )
        }

        if (loggerMode != LoggerMode.NATIVE_UDS) {
            Spacer(modifier = Modifier.height(4.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Checkbox(checked = overrideBaud, onCheckedChange = onOverrideBaudChange)
                Spacer(modifier = Modifier.width(4.dp))
                Text("Override baud rate", style = MaterialTheme.typography.bodySmall)
                Spacer(modifier = Modifier.width(12.dp))
                OutlinedTextField(
                    value = baudRate,
                    onValueChange = onBaudRateChange,
                    label = { Text("Baud") },
                    singleLine = true,
                    enabled = overrideBaud,
                    modifier = Modifier.width(120.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
            }
        }

        // Section 4: Advanced (ME7Logger.exe only)
        if (loggerMode == LoggerMode.ME7LOGGER_EXE) {
            SectionTitle("Advanced")

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = syncTimestamp, onCheckedChange = onSyncTimestampChange)
                Spacer(modifier = Modifier.width(4.dp))
                Text("Sync to next full second (-t)", style = MaterialTheme.typography.bodySmall)
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = absoluteTimestamps, onCheckedChange = onAbsoluteTimestampsChange)
                Spacer(modifier = Modifier.width(4.dp))
                Text("Absolute timestamps (-a)", style = MaterialTheme.typography.bodySmall)
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = millisecondTimestamps, onCheckedChange = onMillisecondTimestampsChange)
                Spacer(modifier = Modifier.width(4.dp))
                Text("Millisecond precision (-m)", style = MaterialTheme.typography.bodySmall)
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = realTimeWrite, onCheckedChange = onRealTimeWriteChange)
                Spacer(modifier = Modifier.width(4.dp))
                Text("Write to disk immediately (-r)", style = MaterialTheme.typography.bodySmall)
            }

            Spacer(modifier = Modifier.height(8.dp))

            FilePickerRow(
                label = "Save log to file (-o)",
                value = outputLogFile,
                onValueChange = onOutputLogFileChange,
                filterDescription = "Log output file"
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Action buttons
        val connectEnabled = when (loggerMode) {
            LoggerMode.ME7LOGGER_EXE -> me7loggerPath.isNotEmpty() && ecuFile.isNotEmpty() && cfgFile.isNotEmpty()
            LoggerMode.NATIVE_KWP2000 -> ecuFile.isNotEmpty() && comPort.isNotEmpty()
            LoggerMode.NATIVE_UDS ->
                (udsLoggingMethod == UdsLoggingMethod.STANDARD_DID || ecuFile.isNotEmpty()) &&
                    (canAdapterType == CanAdapterType.PCAN || comPort.isNotEmpty())
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            when (loggerStatus) {
                LoggerStatus.DISCONNECTED, LoggerStatus.ERROR -> {
                    Button(
                        onClick = onConnect,
                        enabled = connectEnabled
                    ) {
                        Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Connect")
                    }
                    if (loggerMode == LoggerMode.NATIVE_UDS) {
                        val canTest = canAdapterType == CanAdapterType.PCAN || comPort.isNotEmpty()
                        OutlinedButton(
                            onClick = onProbeEcu,
                            enabled = canTest && !isProbing,
                            modifier = Modifier.testTag("logger-probe-ecu"),
                        ) {
                            if (isProbing) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.Sensors, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (isProbing) "Testing CAN..." else "Test CAN / Identify ECU")
                        }
                    }
                }
                LoggerStatus.CONNECTED -> {
                    Button(onClick = onStartLogging, enabled = canStartLogging, modifier = Modifier.testTag("logger-start")) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Start logging")
                    }
                    OutlinedButton(onClick = onDisconnect) {
                        Text("Disconnect")
                    }
                }
                LoggerStatus.LOGGING -> {
                    Button(
                        onClick = onStopLogging,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Stop")
                    }
                }
                LoggerStatus.CONNECTING -> {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Connecting...", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        if (loggerMode == LoggerMode.NATIVE_UDS && probeResult != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                color = if (probeResult.success) TqTheme.colors.okFill else TqTheme.colors.badFill,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().testTag("logger-probe-result"),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = probeResult.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (probeResult.success) TqTheme.colors.ok else TqTheme.colors.bad,
                    )
                    if (!probeResult.vin.isNullOrBlank()) {
                        Text(
                            text = "VIN: ${probeResult.vin}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        HorizontalDivider()

        // Section 5: Offline Log Viewer
        SectionTitle("Offline Log Viewer")

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = {
                val picked = fileChooser.open("Open Log File") {
                    it.endsWith(".csv", ignoreCase = true) || it.endsWith(".log", ignoreCase = true)
                }
                if (picked != null) {
                    onLoadLogFile(picked)
                }
            }) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open Log File")
            }

            OutlinedButton(
                onClick = {
                    val picked = fileChooser.save("Export CSV", "mxt_log.csv")
                    if (picked != null) {
                        onExportCsv(picked)
                    }
                },
                enabled = loggerStatus == LoggerStatus.CONNECTED || loggerStatus == LoggerStatus.DISCONNECTED
            ) {
                Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Export CSV")
            }
        }
    }
}
