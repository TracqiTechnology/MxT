package ui.screens.kfzw

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.model.StabilityLevel
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import di.rememberKfzwViewModel
import domain.math.map.Map3d
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.SettingsAndComparison
import ui.components.SharedAxisConfirmationText
import ui.components.StabilityBadge
import ui.components.TimingCharts
import ui.components.WriteTargetNote
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale

@Composable
fun KfzwScreen(
    viewModel: KfzwViewModel? = null,
    /** The timing page's write buttons, in place of this map's own. */
    writes: (@Composable () -> Unit)? = null
) {
    val vm = viewModel ?: rememberKfzwViewModel()
    val state by vm.uiState.collectAsState()

    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.KFZW)

    var showKfzwPicker by remember { mutableStateOf(false) }
    var showKfmiopPicker by remember { mutableStateOf(false) }
    var showSwitchMapPicker by remember { mutableStateOf(false) }
    var dropdownExpanded by remember { mutableStateOf(false) }
    var selectedTab by remember(state.useMultiSwitchMode) { mutableStateOf(0) }

    // Refresh knock-retard overlay whenever revision logs, the maps that are written or their breakpoints change.
    val activeKnockTarget = state.activeKnockTarget
    LaunchedEffect(
        vm,
        toolLogs?.signature,
        activeKnockTarget?.xAxis?.toList(),
        activeKnockTarget?.yAxis?.toList(),
        state.knockMarginFactor,
        state.knockMaps
    ) {
        vm.refreshKnockOverlay(toolLogs?.files.orEmpty())
    }

    // ── Map Pickers ───────────────────────────────────────────────────
    if (showKfzwPicker) {
        MapPickerDialog(
            title = "Select KFZW Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfzwPair?.first,
            onSelected = { vm.selectKfzwMap(it) },
            onDismiss = { showKfzwPicker = false }
        )
    }
    if (showKfmiopPicker) {
        MapPickerDialog(
            title = "Select KFMIOP Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfmiopPair?.first,
            onSelected = { vm.selectKfmiopMap(it) },
            onDismiss = { showKfmiopPicker = false }
        )
    }
    if (showSwitchMapPicker) {
        MapPickerDialog(
            title = "Add Switch Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = null,
            onSelected = { vm.addSwitchMap(it) },
            onDismiss = { showSwitchMapPicker = false }
        )
    }

    if (state.useMultiSwitchMode) {
        KfzwMultiSwitchContent(
            state = state,
            toolLogs = toolLogs,
            writeTarget = writeTarget,
            writes = writes,
            selectedTab = selectedTab,
            onTabSelected = { selectedTab = it },
            dropdownExpanded = dropdownExpanded,
            onDropdownExpandedChange = { dropdownExpanded = it },
            onAddMap = { showSwitchMapPicker = true },
            onSwitchToSingleMap = if (state.canToggleMultiSwitch) ({ vm.setForceMultiSwitch(false) }) else null,
            vm = vm
        )
    } else {
        KfzwSingleMapContent(
            state = state,
            toolLogs = toolLogs,
            writeTarget = writeTarget,
            writes = writes,
            selectedTab = selectedTab,
            onTabSelected = { selectedTab = it },
            onSelectKfzw = { showKfzwPicker = true },
            onSelectKfmiop = { showKfmiopPicker = true },
            onSwitchToMultiSwitch = if (state.canToggleMultiSwitch) ({ vm.setForceMultiSwitch(true) }) else null,
            vm = vm
        )
    }
}

/** The write button for KFZW, or for the DS1 switch maps, with what it asks and what came of it. */
@Composable
internal fun KfzwWrite(vm: KfzwViewModel, writeTarget: WriteTarget) {
    val state by vm.uiState.collectAsState()
    // The frame clock takes a "written" away again, so a UI test can wait for it.
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    val writeStatus = when (val outcome = state.writeOutcome) {
        null -> BinWriteStatus.Idle
        is BinWriteOutcome.Success -> BinWriteStatus.Success
        is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
    }

    // ── Write Confirmation Dialog ─────────────────────────────────────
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
                    if (pending is KfzwPendingWrite.SingleMap) {
                        if (pending.otherDs1SwitchMapsCount > 0) {
                            Text(
                                text = "The ${pending.otherDs1SwitchMapsCount} other DS1 switch maps stay as they are.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp).testTag("kfzw-zonly-switch-warning")
                            )
                        }
                        if (pending.untouched != null) {
                            Text(
                                text = "${pending.untouched} stays as it is.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp).testTag("kfzw-untouched")
                            )
                        }
                        if (pending.otherAxisWarningText != null) {
                            Text(
                                text = pending.otherAxisWarningText,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(top = 8.dp).testTag("kfzw-other-axis-warning")
                            )
                        }
                    }
                    if (pending.upwardExtrapolationWarning != null) {
                        Text(
                            text = pending.upwardExtrapolationWarning!!,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp).testTag("kfzw-upward-extrap-dialog-warning")
                        )
                    }
                }
            },
            confirmButton = {
                val requiresWriteAnyway = pending.plan.impacts.isNotEmpty() ||
                    (pending is KfzwPendingWrite.SingleMap && pending.otherAxisWarningText != null)
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text(if (!requiresWriteAnyway) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }

    val switchMaps = state.useMultiSwitchMode
    val tag = if (switchMaps) "kfzw-switch-write" else "kfzw-write"
    TimingWriteButton(
        label = writeTarget.writeLabel(if (switchMaps) "All Switch Maps" else state.writtenMaps),
        onClick = { if (switchMaps) vm.requestSwitchWrite(writeTarget) else vm.requestSingleWrite(writeTarget) },
        writeTarget = writeTarget, offReason = state.writeOffReason, status = writeStatus, tag = tag
    )
}

// ============================================================================
// Multi-Switch-Map Mode
// ============================================================================

@Composable
private fun KfzwMultiSwitchContent(
    state: KfzwUiState,
    toolLogs: ToolLogs?,
    writeTarget: WriteTarget,
    writes: (@Composable () -> Unit)?,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    dropdownExpanded: Boolean,
    onDropdownExpandedChange: (Boolean) -> Unit,
    onAddMap: () -> Unit,
    onSwitchToSingleMap: (() -> Unit)?,
    vm: KfzwViewModel
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // DS1 info banner
        Surface(
            shape = MaterialTheme.shapes.small,
            tonalElevation = 1.dp,
            color = MaterialTheme.colorScheme.tertiaryContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "DS1 reads its switch maps, not native KFZW.",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                if (onSwitchToSingleMap != null) {
                    OutlinedButton(
                        onClick = onSwitchToSingleMap,
                        modifier = Modifier.testTag("kfzw-mode-single-map")
                    ) {
                        Text("Single Map Mode", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        SettingsAndComparison(
            modifier = Modifier.weight(1f),
            settings = {
                SwitchMapConfigCard(
                    switchMaps = state.switchMaps,
                    discoveredDs1Maps = state.discoveredDs1Maps,
                    isDs1MapSwitch = state.isDs1MapSwitch,
                    onDiscoverAllDs1 = { vm.discoverAllDs1SwitchMaps() },
                    activeSwitchIndex = state.activeSwitchIndex,
                    dropdownExpanded = dropdownExpanded,
                    onDropdownExpandedChange = onDropdownExpandedChange,
                    onActiveSwitchIndexChange = { vm.setActiveSwitchIndex(it) },
                    onAddMap = onAddMap,
                    onRemoveMap = { vm.removeSwitchMap(it) },
                    kfmiopScalarValue = state.switchKfmiopScalarValue,
                    targetMaxLoad = state.switchTargetMaxLoad,
                    onTargetMaxLoadChange = { vm.updateSwitchTargetMaxLoad(it) },
                    editedXAxis = state.editedSwitchXAxis,
                    onXAxisChanged = { vm.updateSwitchXAxis(it) },
                    editedYAxis = state.editedSwitchYAxis,
                    onYAxisChanged = { vm.updateSwitchYAxis(it) },
                    syncXAxis = state.kfmiopSyncXAxis,
                    syncYAxis = state.kfmiopSyncYAxis,
                    onApplySyncXAxis = { vm.applySyncXAxisToSwitch(it) },
                    onApplySyncYAxis = { vm.applySyncYAxisToSwitch(it) },
                    upwardExtrapolationWarning = state.switchUpwardExtrapolationWarning
                )
            },
            comparison = {
                ComparisonArea(
                    modifier = Modifier.fillMaxSize(),
                    selectedTab = selectedTab,
                    onTabSelected = onTabSelected,
                    onEdited = { vm.updateSwitchCalculated(it) },
                    onReset = if (state.activeSwitchIsEdited) vm::resetSwitch else null,
                    onMapPasted = { vm.pasteSwitchMap(it) },
                    originalKfzw = state.activeSwitchOriginal,
                    outputKfzw = state.activeSwitchOutput,
                    toolLogs = toolLogs,
                    knockOverlay = state.knockOverlay,
                    knockMarginFactor = state.knockMarginFactor,
                    onKnockMarginFactorChange = { vm.setKnockMarginFactor(it) },
                    knockAppliedNote = state.knockAppliedNote,
                    onApplyKnockRetard = if (state.canApplyKnock) vm::applyKnockRetard else null
                )
            }
        )

        SwitchMapWriteSection(
            binLoaded = state.binLoaded,
            binFileName = state.binFileName,
            switchMapCount = state.resolvedSwitchMapCount,
            writeTarget = writeTarget,
            writes = writes ?: { KfzwWrite(vm, writeTarget) }
        )
    }
}

// ============================================================================
// Single-Map Mode (ME7 + MED17 non-scalar)
// ============================================================================

@Composable
private fun KfzwSingleMapContent(
    state: KfzwUiState,
    toolLogs: ToolLogs?,
    writeTarget: WriteTarget,
    writes: (@Composable () -> Unit)?,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    onSelectKfzw: () -> Unit,
    onSelectKfmiop: () -> Unit,
    onSwitchToMultiSwitch: (() -> Unit)?,
    vm: KfzwViewModel
) {
    // Main layout: Configure -> Compare -> Write. Tight vertically: the draft bar above takes 32 dp
    // and the table must still show its first row in a 1100x800 window.
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (state.isDs1MapSwitch) {
            Surface(
                shape = MaterialTheme.shapes.small,
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        if (state.kfmiopIsScalar)
                            "KFMIOP is a single value in this BIN: KFZW rescales to the target max load."
                        else
                            "DS1 reads its switch maps, not native KFZW.",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    if (onSwitchToMultiSwitch != null && state.switchMapTotalCount > 0) {
                        TextButton(
                            onClick = onSwitchToMultiSwitch,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.testTag("kfzw-mode-multi-switch")
                        ) {
                            Text("Multi-Switch (${state.switchMapTotalCount})", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }

        SettingsAndComparison(
            modifier = Modifier.weight(1f),
            gap = 8.dp,
            settings = {
                if (state.kfmiopIsScalar) {
                    ScalarRescaleConfigCard(
                        kfzwMapName = state.kfzwMapName,
                        onSelectKfzw = onSelectKfzw,
                        currentMaxLoad = state.singleKfmiopScalarValue,
                        targetMaxLoad = state.singleTargetMaxLoad,
                        onTargetMaxLoadChange = { vm.updateSingleTargetMaxLoad(it) }
                    )
                } else {
                    ConfigurationCard(
                        kfzwMapName = state.kfzwMapName,
                        kfmiopMapName = state.kfmiopMapName,
                        isDs1MapSwitch = state.isDs1MapSwitch,
                        onSelectKfzw = onSelectKfzw,
                        onSelectKfmiop = onSelectKfmiop,
                        editedXAxis = state.editedXAxis,
                        onXAxisChanged = { vm.updateSingleXAxis(it) },
                        editedYAxis = state.editedYAxis,
                        onYAxisChanged = { vm.updateSingleYAxis(it) },
                        pastAxisNotice = state.pastAxisNotice,
                        upwardExtrapolationWarning = state.singleUpwardExtrapolationWarning,
                        syncYAxis = state.kfmiopSyncYAxis,
                        onApplySyncYAxis = { vm.applySyncYAxisToSingle(it) },
                        syncXAxis = state.kfmiopSyncXAxis,
                        stretchLoadAxis = !state.isDs1MapSwitch,
                        syncRefusal = state.syncRefusal,
                        onApplySyncXAxis = { vm.applySyncXAxisToSingle(it) }
                    )
                }
            },
            comparison = {
                ComparisonArea(
                    modifier = Modifier.fillMaxSize(),
                    selectedTab = selectedTab,
                    onTabSelected = onTabSelected,
                    map = state.shownName,
                    onEdited = { vm.updateSingleCalculated(it) },
                    onReset = if (state.shownIsEdited) vm::resetSingle else null,
                    onMapPasted = if (state.kfmiopIsScalar) null else { pasted -> vm.pasteSingleMap(pasted) },
                    originalKfzw = state.shownOriginal,
                    outputKfzw = state.shownOutput,
                    toolLogs = toolLogs,
                    knockOverlay = state.shownKnock,
                    knockCells = listOfNotNull(state.knockOverlay, state.switched?.knock).sumOf { it.affectedCellCount },
                    knockMarginFactor = state.knockMarginFactor,
                    onKnockMarginFactorChange = { vm.setKnockMarginFactor(it) },
                    knockAppliedNote = state.knockAppliedNote,
                    onApplyKnockRetard = if (state.canApplyKnock) vm::applyKnockRetard else null
                )
            }
        )

        WriteToBinarySection(
            binLoaded = state.binLoaded,
            binFileName = state.binFileName,
            kfzwMapConfigured = state.kfzwMapConfigured,
            kfzwMapName = state.kfzwMapName,
            kfmiopMapConfigured = state.kfmiopMapConfigured,
            kfmiopMapName = state.kfmiopMapName,
            writeTarget = writeTarget,
            writes = writes ?: { KfzwWrite(vm, writeTarget) }
        )
    }
}

