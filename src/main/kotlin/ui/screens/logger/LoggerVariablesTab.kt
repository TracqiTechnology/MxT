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
internal fun StandardUdsVariablesTab(
    selectedNames: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Standard UDS 0x22 Channels (${selectedNames.size} of ${StandardUdsDids.ALL.size})", style = MaterialTheme.typography.titleSmall)
            }
            OutlinedButton(onClick = { onSelectionChange(StandardUdsDids.DEFAULTS.map { it.name }.toSet()) }) {
                Text("Defaults", style = MaterialTheme.typography.labelSmall)
            }
            OutlinedButton(onClick = { onSelectionChange(StandardUdsDids.ALL.map { it.name }.toSet()) }) {
                Text("Select All", style = MaterialTheme.typography.labelSmall)
            }
            OutlinedButton(onClick = { onSelectionChange(emptySet()) }) {
                Text("Clear", style = MaterialTheme.typography.labelSmall)
            }
        }

        HorizontalDivider()

        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
            items(StandardUdsDids.ALL, key = { it.did }) { spec ->
                val checked = spec.name in selectedNames
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { on ->
                            onSelectionChange(if (on) selectedNames + spec.name else selectedNames - spec.name)
                        },
                    )
                    Text(
                        text = "0x${spec.did.toString(16).uppercase(java.util.Locale.ROOT)}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(64.dp),
                    )
                    Text(
                        text = spec.name,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.width(130.dp),
                    )
                    Text(
                        text = spec.alias,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = spec.unit,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            }
        }
    }
}

@Composable
internal fun VariablesTab(
    ecuFile: EcuFile?,
    selectedNames: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    onApplyBasicPreset: () -> Unit,
    onApplyLdrpidPreset: () -> Unit,
    ecuFilePath: String,
    onSaveAsCfg: (File, List<String>) -> Unit
) {
    val fileChooser = LocalFileChooser.current
    if (ecuFile == null) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.fillMaxSize()
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Default.Checklist,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(48.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    "No .ecu file loaded",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Select an .ecu file in the Connection tab to browse variables.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    val allEntries = remember(ecuFile) {
        ecuFile.entries.values.sortedBy { it.name.lowercase() }
    }
    var searchQuery by remember { mutableStateOf("") }

    val filteredEntries = remember(allEntries, searchQuery) {
        if (searchQuery.isBlank()) allEntries
        else {
            val q = searchQuery.lowercase()
            allEntries.filter {
                it.name.lowercase().contains(q) ||
                    it.alias.lowercase().contains(q) ||
                    it.comment.lowercase().contains(q) ||
                    it.unit.lowercase().contains(q)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Toolbar: search + presets + count
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                // Search bar
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text("Filter variables") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Default.Clear, contentDescription = "Clear")
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )

                Spacer(modifier = Modifier.height(8.dp))

                // Preset buttons row + count
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    FilterChip(
                        selected = false,
                        onClick = onApplyBasicPreset,
                        label = { Text("+ Basic", style = MaterialTheme.typography.labelSmall) },
                        leadingIcon = { Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )

                    FilterChip(
                        selected = false,
                        onClick = onApplyLdrpidPreset,
                        label = { Text("+ LDRPID", style = MaterialTheme.typography.labelSmall) },
                        leadingIcon = { Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )

                    FilterChip(
                        selected = false,
                        onClick = { onSelectionChange(emptySet()) },
                        label = { Text("Clear All", style = MaterialTheme.typography.labelSmall) },
                        leadingIcon = { Icon(Icons.Default.Clear, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )

                    Spacer(modifier = Modifier.weight(1f))

                    // Save as .cfg
                    OutlinedButton(
                        onClick = {
                            val picked = fileChooser.save("Save .cfg File", File(ecuFilePath).nameWithoutExtension + "_custom.cfg")
                            if (picked != null) {
                                onSaveAsCfg(picked, selectedNames.toList())
                            }
                        },
                        enabled = selectedNames.isNotEmpty()
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Save .cfg", style = MaterialTheme.typography.labelSmall)
                    }

                    // Selected count badge
                    Surface(
                        color = if (selectedNames.isNotEmpty()) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            "${selectedNames.size} of ${allEntries.size} selected",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selectedNames.isNotEmpty()) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        // Table header
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(start = 48.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Name", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1.5f))
                Text("Alias", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1.5f))
                Text("Address", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(0.8f))
                Text("Size", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(0.4f))
                Text("Unit", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(0.6f))
                Text("Description", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(2.5f))
            }
        }

        // Variable list with checkboxes
        Box(modifier = Modifier.weight(1f)) {
            val listState = rememberLazyListState()

            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                items(filteredEntries, key = { it.name }) { entry ->
                    val isSelected = entry.name in selectedNames

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, end = 16.dp, top = 0.dp, bottom = 0.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = isSelected,
                            onCheckedChange = { checked ->
                                onSelectionChange(
                                    if (checked) selectedNames + entry.name
                                    else selectedNames - entry.name
                                )
                            },
                            modifier = Modifier.size(36.dp)
                        )

                        Text(
                            entry.name,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.weight(1.5f),
                            maxLines = 1
                        )
                        Text(
                            entry.alias,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (entry.alias.isNotEmpty()) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier.weight(1.5f),
                            maxLines = 1
                        )
                        Text(
                            "0x${String.format(java.util.Locale.ROOT, "%06X", entry.address)}",
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(0.8f),
                            maxLines = 1
                        )
                        Text(
                            "${entry.size}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(0.4f),
                            maxLines = 1
                        )
                        Text(
                            entry.unit,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(0.6f),
                            maxLines = 1
                        )
                        Text(
                            entry.comment,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.weight(2.5f),
                            maxLines = 1
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                }
            }

            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(listState),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
        }
    }
}
