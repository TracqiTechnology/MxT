package ui.screens.logger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import data.logger.ConnectionType
import data.logger.LoggerMode
import data.logger.LoggerStatus
import data.logger.UdsLoggingMethod
import data.logger.uds.CanAdapterType
import data.logger.uds.PcanChannel
import data.logger.uds.PcanChannelInfo
import data.logger.uds.PcanChannelState
import data.logger.uds.PcanEnvironmentStatus
import data.logger.uds.UdsDidScanProgress
import data.logger.uds.UdsDidScanResult
import data.logger.uds.UdsProbeResult
import java.io.File
import ui.components.LocalFileChooser
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPicker
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.components.tq.TqSegmented
import ui.theme.TqTheme

@OptIn(ExperimentalLayoutApi::class)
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
    onExportCsv: (File) -> Unit,
    isScanningDids: Boolean = false,
    didScanProgress: UdsDidScanProgress? = null,
    didScanResult: UdsDidScanResult? = null,
    onScanDidsToCsv: (File) -> Unit = {},
    onCancelDidScan: () -> Unit = {},
) {
    val fileChooser = LocalFileChooser.current
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Section("Logger") {
            TqSegmented(visibleModes, loggerMode, onLoggerModeChange, label = { it.label })
            if (loggerMode == LoggerMode.NATIVE_UDS) {
                TqSegmented(
                    UdsLoggingMethod.entries, udsLoggingMethod, onUdsLoggingMethodChange,
                    label = { it.label }, optionTag = { "logger-uds-method-${it.name}" },
                )
            }
        }

        // Zero-config Standard UDS 0x22 reads no files.
        val needsFiles = loggerMode != LoggerMode.NATIVE_UDS || udsLoggingMethod == UdsLoggingMethod.RAM_ADDRESS_2C
        if (needsFiles) {
            Section("Files") {
                if (loggerMode == LoggerMode.ME7LOGGER_EXE) {
                    FileField("ME7Logger.exe", me7loggerPath, onMe7loggerPathChange, "ME7Logger executable") {
                        it.endsWith(".exe", ignoreCase = true)
                    }
                }
                FileField(".ecu File", ecuFile, onEcuFileChange, "ECU characteristics") { it.endsWith(".ecu", ignoreCase = true) }
                FileField(
                    if (loggerMode == LoggerMode.ME7LOGGER_EXE) ".cfg File" else ".cfg File (optional)",
                    cfgFile, onCfgFileChange, "Log configuration",
                ) { it.endsWith(".cfg", ignoreCase = true) }
            }
        }

        Section("Connection") {
            when (loggerMode) {
                LoggerMode.ME7LOGGER_EXE -> {
                    TqSegmented(
                        listOf(ConnectionType.COM_PORT, ConnectionType.FTDI), connectionType, onConnectionTypeChange,
                        label = { if (it == ConnectionType.COM_PORT) "COM Port" else "FTDI" },
                    )
                    if (connectionType == ConnectionType.COM_PORT) {
                        LogField("COM Port", comPort, onComPortChange, 200.dp)
                    } else {
                        val ftdiOptions = listOf("serial" to "Serial Number", "description" to "Description", "location" to "USB Location")
                        for ((key, label) in ftdiOptions) {
                            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                RadioButton(
                                    selected = ftdiMode == key, onClick = { onFtdiModeChange(key) },
                                    modifier = Modifier.semantics { contentDescription = "Use $label" },
                                )
                                LogField(
                                    label, if (ftdiMode == key) ftdiValue else "",
                                    { if (ftdiMode == key) onFtdiValueChange(it) }, 300.dp, enabled = ftdiMode == key,
                                )
                            }
                        }
                    }
                }

                LoggerMode.NATIVE_KWP2000 -> PortField(
                    label = "Serial Port",
                    emptyLabel = "Port name (e.g. /dev/ttyUSB0, COM3)",
                    value = comPort,
                    ports = serialPorts,
                    onChange = onComPortChange,
                    onRefresh = onRefreshPorts,
                )

                LoggerMode.NATIVE_UDS -> {
                    Labelled("CAN Adapter") {
                        TqSegmented(
                            listOf(CanAdapterType.SLCAN, CanAdapterType.PCAN), canAdapterType, onCanAdapterTypeChange,
                            label = { it.name },
                        )
                    }

                    if (canAdapterType == CanAdapterType.PCAN) {
                        val env = pcanStatus
                        val (pcanHint, pcanColor) = when {
                            env == null -> "Checking PEAK PCAN driver..." to colors.text2
                            env.driverLoaded && env.connectedChannels.any { it.isConnectable } -> env.hintMessage to colors.ok
                            env.driverLoaded -> env.hintMessage to colors.warn
                            else -> env.hintMessage to colors.text2
                        }
                        Text(pcanHint, style = type.bodySmall, color = pcanColor, modifier = Modifier.testTag("logger-pcan-status"))

                        // PCAN USB Channel selector (PCAN-USB 1..8) + Refresh
                        val canEditTransport = !isProbing && !isScanningDids
                        val channels = env?.channels?.takeIf { it.isNotEmpty() }
                            ?: PcanChannel.entries.map { PcanChannelInfo(it, PcanChannelState.UNAVAILABLE) }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Labelled("PCAN Channel") {
                                TqPicker(
                                    options = channels.map { it.channel.id },
                                    selected = pcanChannel,
                                    onSelect = onPcanChannelChange,
                                    modifier = Modifier.testTag("logger-pcan-channel"),
                                    enabled = canEditTransport,
                                    label = { id ->
                                        val state = env?.channels?.firstOrNull { it.channel.id == id }?.state
                                        PcanChannel.fromId(id).displayName + (state?.let { " (${it.label})" } ?: "")
                                    },
                                )
                            }
                            TqQuietLink("Refresh PCAN adapters", onRefreshPcan, enabled = canEditTransport)
                        }
                    }

                    // SLCAN uses a serial port
                    val canEditTransport = !isProbing && !isScanningDids
                    if (canAdapterType == CanAdapterType.SLCAN) {
                        PortField(
                            label = "SLCAN Serial Port",
                            emptyLabel = "SLCAN Port (e.g. /dev/ttyACM0, COM3)",
                            value = comPort,
                            ports = serialPorts,
                            onChange = onComPortChange,
                            onRefresh = onRefreshPorts,
                            enabled = canEditTransport,
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        LogField("CAN Bitrate", canBitrate, onCanBitrateChange, 150.dp, enabled = canEditTransport)
                        LogField("TX ID (hex)", canTxId, onCanTxIdChange, 120.dp, enabled = canEditTransport)
                        LogField("RX ID (hex)", canRxId, onCanRxIdChange, 120.dp, enabled = canEditTransport)
                    }
                }
            }
        }

        Section("Sampling") {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Toggle("Override samples/sec", overrideSps, onOverrideSpsChange)
                LogField("SPS (1-50)", samplesPerSecond, onSamplesPerSecondChange, 120.dp, enabled = overrideSps)
            }
            if (loggerMode != LoggerMode.NATIVE_UDS) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Toggle("Override baud rate", overrideBaud, onOverrideBaudChange)
                    LogField("Baud", baudRate, onBaudRateChange, 120.dp, enabled = overrideBaud)
                }
            }
        }

        if (loggerMode == LoggerMode.ME7LOGGER_EXE) {
            Section("Advanced") {
                Toggle("Sync to next full second (-t)", syncTimestamp, onSyncTimestampChange)
                Toggle("Absolute timestamps (-a)", absoluteTimestamps, onAbsoluteTimestampsChange)
                Toggle("Millisecond precision (-m)", millisecondTimestamps, onMillisecondTimestampsChange)
                Toggle("Write to disk immediately (-r)", realTimeWrite, onRealTimeWriteChange)
                FileField("Save log to file (-o)", outputLogFile, onOutputLogFileChange, "Log output file")
            }
        }

        val connectEnabled = when (loggerMode) {
            LoggerMode.ME7LOGGER_EXE -> me7loggerPath.isNotEmpty() && ecuFile.isNotEmpty() && cfgFile.isNotEmpty()
            LoggerMode.NATIVE_KWP2000 -> ecuFile.isNotEmpty() && comPort.isNotEmpty()
            LoggerMode.NATIVE_UDS ->
                (udsLoggingMethod == UdsLoggingMethod.STANDARD_DID || ecuFile.isNotEmpty()) &&
                    (canAdapterType == CanAdapterType.PCAN || comPort.isNotEmpty())
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            when (loggerStatus) {
                LoggerStatus.DISCONNECTED, LoggerStatus.ERROR -> {
                    TqPrimaryButton(
                        "Connect",
                        onConnect,
                        enabled = connectEnabled && !isProbing && !isScanningDids,
                        size = TqButtonSize.MEDIUM,
                    )
                    if (loggerMode == LoggerMode.NATIVE_UDS) {
                        val canTest = canAdapterType == CanAdapterType.PCAN || comPort.isNotEmpty()
                        TqOutlineButton(
                            if (isProbing) "Testing CAN..." else "Test CAN / Identify ECU",
                            onProbeEcu,
                            Modifier.testTag("logger-probe-ecu"),
                            enabled = canTest && !isProbing && !isScanningDids,
                            size = TqButtonSize.MEDIUM,
                        )
                        val defaultScanFileName = buildString {
                            append("uds_0x22_scan")
                            probeResult?.partNumber?.takeIf { it.isNotBlank() }?.let {
                                val safe = it.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
                                if (safe.isNotBlank()) append('_').append(safe)
                            }
                            probeResult?.swVersion?.takeIf { it.isNotBlank() }?.let {
                                val safe = it.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
                                if (safe.isNotBlank()) append('_').append(safe)
                            }
                            append(".csv")
                        }
                        TqOutlineButton(
                            if (isScanningDids) "Cancel DID Scan" else "Scan 0x22 DIDs → CSV",
                            onClick = {
                                if (isScanningDids) {
                                    onCancelDidScan()
                                } else {
                                    fileChooser.save("Save UDS 0x22 DID Scan CSV", defaultScanFileName)
                                        ?.let(onScanDidsToCsv)
                                }
                            },
                            Modifier.testTag(if (isScanningDids) "logger-cancel-did-scan" else "logger-scan-dids"),
                            enabled = isScanningDids || (canTest && !isProbing),
                            size = TqButtonSize.MEDIUM,
                        )
                    }
                }
                LoggerStatus.CONNECTED -> {
                    TqPrimaryButton(
                        "Start logging", onStartLogging, Modifier.testTag("logger-start"),
                        enabled = canStartLogging, size = TqButtonSize.MEDIUM,
                    )
                    TqOutlineButton("Disconnect", onDisconnect, size = TqButtonSize.MEDIUM)
                }
                LoggerStatus.LOGGING -> TqOutlineButton("Stop", onStopLogging, size = TqButtonSize.MEDIUM)
                LoggerStatus.CONNECTING -> {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text("Connecting...", style = type.bodyMedium, color = colors.text)
                }
            }
        }

        if (loggerMode == LoggerMode.NATIVE_UDS && isScanningDids) {
            Plate(Modifier.fillMaxWidth().testTag("logger-did-scan-progress"), contentPadding = PaddingValues(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val p = didScanProgress
                    if (p != null) {
                        val fraction = if (p.totalCount > 0) (p.scannedCount.toFloat() / p.totalCount.toFloat()).coerceIn(0f, 1f) else 0f
                        CircularProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = colors.primaryText,
                            trackColor = colors.line,
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = colors.primaryText,
                        )
                    }
                    val progressText = p?.let {
                        val pct = if (it.totalCount > 0) it.scannedCount * 100.0 / it.totalCount else 0.0
                        String.format(
                            java.util.Locale.ROOT,
                            "Scanning UDS 0x22 DIDs: 0x%04X (%d/%d · %.1f%%) · %d supported",
                            it.currentDid and 0xFFFF,
                            it.scannedCount,
                            it.totalCount,
                            pct,
                            it.foundCount,
                        )
                    } ?: "Opening CAN adapter for UDS 0x22 DID scan..."
                    Text(
                        progressText,
                        style = if (p != null) type.monoNumbers else type.bodySmall,
                        color = colors.text,
                        modifier = Modifier.testTag("logger-did-scan-progress-text"),
                    )
                }
            }
        }

        if (loggerMode == LoggerMode.NATIVE_UDS && !isScanningDids && didScanResult != null) {
            val dotKind = when {
                didScanResult.success -> StatusKind.Ok
                didScanResult.cancelled -> StatusKind.Warn
                else -> StatusKind.Bad
            }
            val summaryColor = if (!didScanResult.success && !didScanResult.cancelled) colors.bad else colors.text
            Plate(
                Modifier
                    .fillMaxWidth()
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("logger-did-scan-result"),
                contentPadding = PaddingValues(12.dp),
            ) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatusDot(dotKind)
                            Text(didScanResult.summary, style = type.bodySmall, color = summaryColor)
                        }
                        didScanResult.outputFile?.let { saved ->
                            Text(
                                saved.absolutePath,
                                style = type.bodySmall,
                                color = colors.text2,
                                modifier = Modifier.testTag("logger-did-scan-path"),
                            )
                        }
                    }
                }
            }
        }

        if (loggerMode == LoggerMode.NATIVE_UDS && probeResult != null) {
            Plate(Modifier.fillMaxWidth().testTag("logger-probe-result"), contentPadding = PaddingValues(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusDot(if (probeResult.success) StatusKind.Ok else StatusKind.Bad)
                    Text(probeResult.summary, style = type.bodySmall, color = colors.text)
                }
                if (!probeResult.vin.isNullOrBlank()) {
                    Text("VIN: ${probeResult.vin}", style = type.bodySmall, color = colors.text2)
                }
                val calMeta = buildList {
                    probeResult.calId?.takeIf { it.isNotBlank() }?.let { add("CALID: $it") }
                    if (probeResult.cvns.isNotEmpty()) add("CVN: ${probeResult.cvns.joinToString(", ")}")
                    probeResult.flashStatusByte?.let {
                        add(String.format(java.util.Locale.ROOT, "Flash status (F1DF): 0x%02X", it))
                    }
                }
                if (calMeta.isNotEmpty()) {
                    Text(
                        calMeta.joinToString(" · "),
                        style = type.bodySmall,
                        color = colors.text2,
                        modifier = Modifier.testTag("logger-probe-cal-meta"),
                    )
                }
            }
        }

        Section("Offline Log Viewer") {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TqOutlineButton("Open Log File", {
                    fileChooser.open("Open Log File") {
                        it.endsWith(".csv", ignoreCase = true) || it.endsWith(".log", ignoreCase = true)
                    }?.let(onLoadLogFile)
                }, size = TqButtonSize.MEDIUM)
                TqOutlineButton(
                    "Export CSV",
                    { fileChooser.save("Export CSV", "mxt_log.csv")?.let(onExportCsv) },
                    enabled = loggerStatus == LoggerStatus.CONNECTED || loggerStatus == LoggerStatus.DISCONNECTED,
                    size = TqButtonSize.MEDIUM,
                )
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Kicker(title)
        content()
    }
}

/** A pill field under its label; the label is also the field's accessible name. */
@Composable
private fun LogField(label: String, value: String, onChange: (String) -> Unit, width: Dp, enabled: Boolean = true) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Kicker(label)
        TqPillField(value, onChange, Modifier.width(width).semantics { contentDescription = label }, enabled = enabled)
    }
}

@Composable
private fun FileField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    filterDescription: String,
    filter: ((String) -> Boolean)? = null,
) {
    val fileChooser = LocalFileChooser.current
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LogField(label, value, onChange, 560.dp)
        TqOutlineButton(
            "Browse…",
            { fileChooser.open("Select $filterDescription", filter)?.let { onChange(it.absolutePath) } },
            size = TqButtonSize.MEDIUM,
        )
    }
}

/** A serial port typed by hand, with the ports found on this computer to pick from. */
@Composable
private fun PortField(
    label: String,
    emptyLabel: String,
    value: String,
    ports: List<String>,
    onChange: (String) -> Unit,
    onRefresh: () -> Unit,
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LogField(if (ports.isEmpty()) emptyLabel else label, value, onChange, 350.dp, enabled = enabled)
        if (ports.isNotEmpty()) {
            TqPicker(value = "Ports", expanded = expanded, onExpandedChange = { expanded = it }, enabled = enabled) {
                ports.forEach { port ->
                    DropdownMenuItem(
                        text = { Text(port, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text) },
                        onClick = { onChange(port.substringBefore(" -")); expanded = false },
                    )
                }
            }
        }
        TqQuietLink("Refresh serial ports", onRefresh, enabled = enabled)
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(label, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text)
    }
}
