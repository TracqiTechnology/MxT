package ui.screens.kfzwop

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import di.rememberKfzwopViewModel
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.SettingsAndComparison
import ui.components.SharedAxisConfirmationText
import ui.components.TimingCharts
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.kfmiop.ClearWrittenMonitors
import ui.screens.kfmiop.MonitorView
import ui.screens.kfmiop.MonitorWarning
import ui.screens.kfzw.TimingMapSelector
import ui.screens.kfzw.AxisSyncBanner

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * KFZWOP optimal ignition rescaling screen.
 *
 * Pure declarative Compose view backed by [KfzwopViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests). Contains zero direct calls to `BinParser`,
 * `BinWriter`, `KfzwopPreferences`, `KfmiopPreferences`, `SharedAxisPreferences`,
 * `BinFilePreferences`, or `EcuPlatformPreference`.
 */
@Composable
fun KfzwopScreen(
    viewModel: KfzwopViewModel? = null
) {
    val vm = viewModel ?: rememberKfzwopViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    var showKfzwopPicker by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(0) }

    val writeStatus = state.writeOutcome.toWriteStatus()
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    ClearWrittenMonitors(state.monitorOutcomes, vm::clearSuccessMonitorOutcome)

    // Dialogs
    if (showKfzwopPicker) {
        MapPickerDialog(
            title = "Select KFZWOP Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfzwopPair?.first,
            onSelected = { vm.selectKfzwopMap(it) },
            onDismiss = { showKfzwopPicker = false }
        )
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = {
                Column {
                    SharedAxisConfirmationText(
                        baseText = pending.baseText,
                        impacts = pending.plan.impacts,
                        listedMapsResampled = pending.plan.listedMapsResampled,
                        listEntries = pending.plan.listEntries
                    )
                    pending.untouched?.let {
                        Text(
                            "$it stays as it is.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp).testTag("kfzwop-untouched")
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text(if (pending.plan.impacts.isEmpty()) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }

    if (state.showKfmiopFirstRefusal) {
        AlertDialog(
            onDismissRequest = { vm.dismissKfmiopFirstRefusal() },
            title = { Text("Shared breakpoints") },
            text = {
                Text(
                    "Write KFMIOP first: KFZWOP and KFZWOP2 share its axis",
                    modifier = Modifier.testTag("kfzwop-order-refusal")
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.dismissKfmiopFirstRefusal() }) { Text("OK") }
            }
        )
    }

    // Main layout: Configure -> Compare -> Write
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        state.monitor?.takeIf { it.changedCells > 0 }?.let { off ->
            MonitorWarning("kfzwop", listOf(off), onShow = { selectedTab = MONITOR_TAB })
        }
        SettingsAndComparison(
            modifier = Modifier.weight(1f),
            settings = {
                ConfigurationCard(
                    kfzwopMapName = state.kfzwopMapName,
                    onSelectKfzwop = { showKfzwopPicker = true },
                    med17Variants = state.med17Variants,
                    selectedTableDef = state.kfzwopPair?.first,
                    onSelectVariant = { vm.selectKfzwopMap(it) },
                    editedXAxis = state.editedXAxis,
                    onXAxisChanged = { vm.updateXAxis(it) },
                    editedYAxis = state.editedYAxis,
                    onYAxisChanged = { vm.updateYAxis(it) },
                    extrapolatedCount = state.extrapolatedCount,
                    totalCells = state.totalCells,
                    syncYAxis = state.kfmiopSyncYAxis,
                    onApplySyncYAxis = { vm.applySyncYAxis(it) },
                    syncXAxis = state.kfmiopSyncXAxis,
                    stretchLoadAxis = state.stretchLoadAxis,
                    syncRefusal = state.syncRefusal,
                    onApplySyncXAxis = { vm.applySyncXAxis(it) }
                )
            },
            comparison = {
                ComparisonArea(
                    modifier = Modifier.fillMaxSize(),
                    selectedTab = selectedTab,
                    onTabSelected = { selectedTab = it },
                    map = state.shownName,
                    onMapShown = if (state.switched != null) ({ vm.showSwitched(it) }) else null,
                    editedInputMap = state.shownEdited,
                    onInputMapChanged = { vm.updateInputMap(it) },
                    onMapPasted = { vm.pasteMap(it) },
                    originalKfzwop = state.shownOriginal,
                    outputKfzwop = state.shownOutput,
                    monitor = state.monitor?.let { table ->
                        { MonitorView("kfzwop", listOf(table), table.map, onChoose = {}, state.monitorOutcomes, writeTarget, onWrite = { vm.writeMonitor(it) }) }
                    }
                )
            }
        )

        WriteToBinarySection(
            binLoaded = state.binLoaded,
            binFileName = state.binFileName,
            kfzwopMapConfigured = state.kfzwopMapConfigured,
            kfzwopMapName = state.kfzwopMapName,
            canWrite = state.canWrite,
            writtenMaps = state.writtenMaps,
            writeTarget = writeTarget,
            sourceAxesUnusable = state.sourceAxesUnusable,
            writeStatus = writeStatus,
            onWriteClick = { vm.requestWrite(writeTarget) }
        )
    }
}

@Composable
private fun ConfigurationCard(
    kfzwopMapName: String?,
    onSelectKfzwop: () -> Unit,
    med17Variants: List<Pair<String, TableDefinition?>> = emptyList(),
    selectedTableDef: TableDefinition? = null,
    onSelectVariant: (TableDefinition) -> Unit = {},
    editedXAxis: Array<Array<Double>>,
    onXAxisChanged: (Array<Array<Double>>) -> Unit,
    editedYAxis: Array<Array<Double>>,
    onYAxisChanged: (Array<Array<Double>>) -> Unit,
    extrapolatedCount: Int,
    totalCells: Int,
    syncYAxis: Array<Double>? = null,
    onApplySyncYAxis: (Array<Double>) -> Unit = {},
    syncXAxis: Array<Double>? = null,
    onApplySyncXAxis: (Array<Double>) -> Unit = {},
    stretchLoadAxis: Boolean = false,
    syncRefusal: String? = null
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "KFZWOP Calculator",
                style = MaterialTheme.typography.titleMedium
            )

            MapSelectorRow(
                label = "KFZWOP:",
                mapName = kfzwopMapName,
                onSelectMap = onSelectKfzwop
            )

            if (med17Variants.any { it.second != null }) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "MED17 Mode:",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    for ((label, def) in med17Variants) {
                        val isSelected = def != null && selectedTableDef != null &&
                            def.tableName == selectedTableDef.tableName &&
                            def.tableDescription == selectedTableDef.tableDescription
                        FilterChip(
                            selected = isSelected,
                            enabled = def != null,
                            onClick = { def?.let(onSelectVariant) },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.testTag("kfzwop-variant-${label.lowercase().replace("+", "-")}")
                        )
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            if (editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = "KFZWOP Load Axis (Editable)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "(defines the output load breakpoints)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MapAxis(
                    data = editedXAxis,
                    editable = true,
                    onDataChanged = onXAxisChanged,
                    testTagPrefix = "kfzwop-output-x"
                )
            }

            if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = "KFZWOP RPM Axis (Editable)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "(defines the output RPM breakpoints)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MapAxis(
                    data = editedYAxis,
                    editable = true,
                    onDataChanged = onYAxisChanged,
                    testTagPrefix = "kfzwop-output-y"
                )
            }

            if (extrapolatedCount > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "Extrapolation notice",
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "$extrapolatedCount of $totalCells cells were extrapolated beyond the original axis range — edge values were held constant",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                }
            }

            AxisSyncBanner(
                label = "KFMIOP RPM axis was edited.",
                mapLabel = "KFZWOP",
                syncAxis = syncYAxis,
                editedAxis = editedYAxis,
                onApply = onApplySyncYAxis,
                testTagPrefix = "kfzwop-sync-y",
                refusal = syncRefusal
            )

            AxisSyncBanner(
                label = "KFMIOP load axis was recalculated.",
                mapLabel = "KFZWOP",
                syncAxis = syncXAxis,
                editedAxis = editedXAxis,
                onApply = onApplySyncXAxis,
                testTagPrefix = "kfzwop-sync-x",
                stretchWhenSizesDiffer = stretchLoadAxis,
                refusal = syncRefusal
            )
        }
    }
}

@Composable
private fun MapSelectorRow(
    label: String,
    mapName: String?,
    onSelectMap: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        Text(
            text = mapName ?: "No Definition Selected",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        OutlinedButton(onClick = onSelectMap) {
            Text("Select Map")
        }
    }
}

@Composable
private fun ComparisonArea(
    modifier: Modifier = Modifier,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    map: String,
    onMapShown: ((switched: Boolean) -> Unit)?,
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    onMapPasted: ((Map3d) -> String?)? = null,
    originalKfzwop: Map3d?,
    outputKfzwop: Map3d?,
    monitor: (@Composable () -> Unit)?
) {
    Column(modifier = modifier) {
        if (onMapShown != null) TimingMapSelector("KFZWOP", switched = map != "KFZWOP", onMapShown, "kfzwop-map")
        // The monitor's tab goes when another definition has no KFZW_UM.
        val shown = if (selectedTab == MONITOR_TAB && monitor == null) 0 else selectedTab
        PrimaryTabRow(selectedTabIndex = shown) {
            Tab(
                selected = shown == 0,
                onClick = { onTabSelected(0) },
                text = { Text("$map (Input)") }
            )
            Tab(
                selected = shown == 1,
                onClick = { onTabSelected(1) },
                text = { Text("$map (Comparison)") }
            )
            Tab(
                selected = shown == 2,
                onClick = { onTabSelected(2) },
                text = { Text("Charts") }
            )
            if (monitor != null) Tab(
                selected = shown == MONITOR_TAB,
                onClick = { onTabSelected(MONITOR_TAB) },
                text = { Text("Torque Monitor") }
            )
        }

        when (shown) {
            MONITOR_TAB -> monitor?.invoke()
            0 -> EditableInputSection(
                editedInputMap = editedInputMap,
                onInputMapChanged = onInputMapChanged,
                onMapPasted = onMapPasted,
                map = map,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            1 -> SideBySideTables(
                originalKfzwop = originalKfzwop,
                calculatedKfzwop = outputKfzwop,
                map = map,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            2 -> Column(modifier = Modifier.fillMaxWidth().weight(1f)) {
                TimingCharts(
                    originalMap = originalKfzwop,
                    calculatedMap = outputKfzwop,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
        }
    }
}

private const val MONITOR_TAB = 3

@Composable
private fun EditableInputSection(
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    onMapPasted: ((Map3d) -> String?)? = null,
    map: String,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(vertical = 4.dp)
        ) {
            Text(
                text = "$map Values",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (editedInputMap != null) {
            Box(modifier = Modifier.fillMaxSize()) {
                MapTable(
                    map = editedInputMap,
                    editable = true,
                    onMapChanged = onInputMapChanged,
                    onMapPasted = onMapPasted,
                    testTagPrefix = "kfzwop-input"
                )
            }
        } else {
            Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SideBySideTables(
    originalKfzwop: Map3d?,
    calculatedKfzwop: Map3d?,
    map: String,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = "$map (Original)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (originalKfzwop != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = originalKfzwop,
                        editable = false,
                        testTagPrefix = "kfzwop-original"
                    )
                }
            } else {
                Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
            }
        }

        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = "$map (Calculated)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (calculatedKfzwop != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = calculatedKfzwop,
                        editable = false,
                        testTagPrefix = "kfzwop-calculated"
                    )
                }
            } else {
                Text("No data", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun WriteToBinarySection(
    binLoaded: Boolean,
    binFileName: String?,
    kfzwopMapConfigured: Boolean,
    kfzwopMapName: String?,
    canWrite: Boolean,
    writtenMaps: String,
    writeTarget: WriteTarget,
    sourceAxesUnusable: Boolean,
    writeStatus: BinWriteStatus,
    onWriteClick: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Write to Binary",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            PrerequisiteRow(
                label = "BIN file",
                detail = if (binLoaded) binFileName!! else "Not loaded",
                met = binLoaded
            )

            PrerequisiteRow(
                label = "KFZWOP map",
                detail = if (kfzwopMapConfigured) kfzwopMapName!! else "Not configured",
                met = kfzwopMapConfigured
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable,
                    modifier = Modifier.testTag("kfzwop-write-button")
                ) {
                    Text(writeTarget.writeLabel(writtenMaps))
                }

                Spacer(modifier = Modifier.width(12.dp))

                WriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("kfzwop-write-status")
                )
            }

            WriteTargetNote(writeTarget)

            if (!canWrite) {
                val message = when {
                    sourceAxesUnusable ->
                        "Nothing can be calculated: this KFZWOP map's axes are not strictly increasing."
                    !binLoaded && !kfzwopMapConfigured ->
                        "Load a BIN file and select the KFZWOP map definition."
                    !binLoaded -> "Load a BIN file to write."
                    !kfzwopMapConfigured -> "Select the KFZWOP map definition above."
                    else -> "Configure all prerequisites above."
                }
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun PrerequisiteRow(label: String, detail: String, met: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (met) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (met) "Ready" else "Not ready",
            tint = if (met) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )

        Spacer(modifier = Modifier.width(8.dp))

        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(100.dp)
        )

        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
