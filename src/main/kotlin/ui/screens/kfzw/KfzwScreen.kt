package ui.screens.kfzw

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.unit.dp
import data.parser.xdf.SharedAxisQuery
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.preferences.MapPreference
import data.preferences.SharedAxisPreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kfzw.KfzwSwitchMapPreferences
import data.writer.BinWriter
import java.io.File
import domain.math.AxisRescaler
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.math.map.snappedTo
import domain.model.kfzw.Kfzw
import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import kotlinx.coroutines.delay
import ui.components.rememberTableDefinitions
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.BinWriteStatus
import ui.components.ParameterField
import data.writer.SharedAxisBatch
import ui.components.SharedAxisConfirmationText
import ui.components.confirmResamplesListedMaps
import ui.components.batchSharedAxisImpacts
import ui.components.batchWithSharedAxisSiblings
import ui.components.refuseUnreliableKpResample
import ui.components.sharedAxisSiblingPairs
import ui.components.TimingCharts
import ui.components.WriteStatusLine
import ui.components.binWriteStatusOf
import ui.components.WriteTargetNote
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import data.project.draft.WriteTarget

private fun findMap(
    mapList: List<Pair<TableDefinition, Map3d>>,
    pref: MapPreference
): Pair<TableDefinition, Map3d>? {
    val selected = pref.getSelectedMap()
    return if (selected != null) {
        mapList.find {
            it.first.tableName == selected.first.tableName &&
                it.first.tableDescription == selected.first.tableDescription &&
                it.first.zAxis.unit == selected.first.zAxis.unit
        }
    } else null
}

private fun computeRescaledOutput(input: Map3d, targetMax: Double): Map3d? {
    if (input.xAxis.size < 2) return null
    val rescaledXAxis = RescaleAxis.rescaleAxis(input.xAxis, targetMax)
    val newZAxis = Kfzw.generateKfzw(input.xAxis, input.zAxis, rescaledXAxis)
    return Map3d(rescaledXAxis, input.yAxis, newZAxis)
}

@Composable
fun KfzwScreen() {
    val isMed17 = EcuPlatformPreference.platform == EcuPlatform.MED17
    val isMed9 = EcuPlatformPreference.platform == EcuPlatform.MED9
    val mapList by BinParser.mapList.collectAsState()
    val tableDefinitions = rememberTableDefinitions()

    var showKfzwPicker by remember { mutableStateOf(false) }
    var showKfmiopPicker by remember { mutableStateOf(false) }

    // Reactive map selection — recompose when user picks a new map
    var mapVersion by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { KfzwPreferences.mapChanged.collect { mapVersion++ } }
    LaunchedEffect(Unit) { KfmiopPreferences.mapChanged.collect { mapVersion++ } }

    val kfzwPair = remember(mapList, mapVersion) { findMap(mapList, KfzwPreferences) }
    val kfmiopPair = remember(mapList, mapVersion) { findMap(mapList, KfmiopPreferences) }

    val inputKfmiop = kfmiopPair?.second

    // Detect scalar KFMIOP (DS1: 1x1 map with empty axes)
    val kfmiopIsScalar = inputKfmiop != null && inputKfmiop.xAxis.isEmpty() && inputKfmiop.yAxis.isEmpty()

    // Use multi-switch-map mode when MED17 + scalar KFMIOP (DS1 pattern)
    // or MED9 with switch maps loaded (3 KFZW variants)
    val hasSwitchMaps = KfzwSwitchMapPreferences.count > 0
    val useMultiSwitchMode = (isMed17 && kfmiopIsScalar) || (isMed9 && hasSwitchMaps)

    if (useMultiSwitchMode) {
        KfzwMultiSwitchScreen(
            mapList = mapList,
            tableDefinitions = tableDefinitions,
            kfmiopPair = kfmiopPair
        )
    } else {
        KfzwSingleMapScreen(
            mapList = mapList,
            tableDefinitions = tableDefinitions,
            kfzwPair = kfzwPair,
            kfmiopPair = kfmiopPair,
            kfmiopIsScalar = kfmiopIsScalar,
            isMed17 = isMed17,
            showKfzwPicker = showKfzwPicker,
            onShowKfzwPicker = { showKfzwPicker = it },
            showKfmiopPicker = showKfmiopPicker,
            onShowKfmiopPicker = { showKfmiopPicker = it }
        )
    }
}

// ============================================================================
// MED17 Multi-Switch-Map Mode
// ============================================================================

@Composable
private fun KfzwMultiSwitchScreen(
    mapList: List<Pair<TableDefinition, Map3d>>,
    tableDefinitions: List<TableDefinition>,
    kfmiopPair: Pair<TableDefinition, Map3d>?
) {
    // Switch map preferences tracking
    var switchVersion by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { KfzwSwitchMapPreferences.switchMapsChanged.collect { switchVersion++ } }

    val switchMaps = remember(mapList, switchVersion) {
        KfzwSwitchMapPreferences.getAllSelectedMaps()
    }

    var activeSwitchIndex by remember { mutableStateOf(0) }
    var showSwitchMapPicker by remember { mutableStateOf(false) }
    var dropdownExpanded by remember { mutableStateOf(false) }

    // Clamp active index
    val validIndex = if (switchMaps.isNotEmpty()) activeSwitchIndex.coerceIn(0, switchMaps.lastIndex) else 0
    if (validIndex != activeSwitchIndex) activeSwitchIndex = validIndex

    // KFMIOP scalar value for target max load default
    val inputKfmiop = kfmiopPair?.second
    val kfmiopScalarValue = if (inputKfmiop != null && inputKfmiop.xAxis.isEmpty() && inputKfmiop.yAxis.isEmpty()) {
        inputKfmiop.zAxis.firstOrNull()?.firstOrNull() ?: 400.0
    } else 400.0

    var targetMaxLoad by remember(kfmiopScalarValue) {
        mutableStateOf(kfmiopScalarValue.toString())
    }

    // Per-map edited inputs keyed by switch index, with the BIN they were copied from (#199): the copies belong to
    // that file, so they are dropped when the maps shown come from another one, whether or not a frame saw the list
    // emptied in between (StateFlow conflates the empty list away when the new one follows at once).
    var editedInputMaps by remember { mutableStateOf(mapOf<Int, Map3d>()) }
    var editedInputSource by remember { mutableStateOf<File?>(null) }
    val mapSource by BinParser.mapSource.collectAsState()

    // Initialize/update edited maps when switch maps change
    LaunchedEffect(switchMaps, mapSource) {
        val sourceChanged = mapSource != editedInputSource
        val updated = if (sourceChanged) mutableMapOf() else editedInputMaps.toMutableMap()
        editedInputSource = mapSource
        for ((idx, pair) in switchMaps) {
            if (pair != null && idx !in updated) {
                updated[idx] = Map3d(pair.second)
            }
        }
        // Remove stale entries: a slot that is gone, or whose map is no longer shown. Without the
        // latter, another BIN opened under this screen kept showing (and would write) the
        // previous file's values.
        val shownIndices = switchMaps.filter { it.second != null }.map { it.first }.toSet()
        updated.keys.retainAll(shownIndices)
        editedInputMaps = updated
    }

    // Compute outputs for all switch maps
    val computedOutputs = remember(editedInputMaps, targetMaxLoad) {
        val newMax = targetMaxLoad.toDoubleOrNull() ?: kfmiopScalarValue
        editedInputMaps.mapValues { (_, input) -> computeRescaledOutput(input, newMax) }
    }

    // Active map data
    val activeOriginal = switchMaps.getOrNull(activeSwitchIndex)?.second?.second
    val activeEdited = editedInputMaps[activeSwitchIndex]
    val activeOutput = computedOutputs[activeSwitchIndex]

    // Write prerequisites
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile
    val hasAnyMaps = switchMaps.any { it.second != null }
    val hasAnyOutputs = computedOutputs.values.any { it != null }
    val canWrite = binLoaded && hasAnyMaps && hasAnyOutputs

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    var selectedTab by remember { mutableStateOf(0) }

    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    // Dialogs
    if (showSwitchMapPicker) {
        MapPickerDialog(
            title = "Add Switch Map",
            tableDefinitions = tableDefinitions,
            initialValue = null,
            onSelected = { it?.let { def -> KfzwSwitchMapPreferences.addMap(def) } },
            onDismiss = { showSwitchMapPicker = false }
        )
    }

    if (showWriteConfirmation) {
        val switchWrites = remember(switchMaps, computedOutputs) {
            buildList {
                for ((idx, pair) in switchMaps) {
                    val (tableDef, _) = pair ?: continue
                    val output = computedOutputs[idx] ?: continue
                    add(tableDef to output)
                }
            }
        }
        // Bug #15: the switch maps' rescaled load axis is shared storage on
        // MED17 (0x9D98D6 on 404E) that dozens of other maps read; list them
        // and require confirmation, like the single-map write.
        val sharedAxisImpacts = remember(switchWrites, tableDefinitions, mapList) {
            batchSharedAxisImpacts(tableDefinitions, switchWrites, mapList)
        }
        // The batch Yes submits; the dialog's wording is derived from it.
        val confirmBatch: () -> List<Pair<TableDefinition, Map3d>> = {
            val batch = batchWithSharedAxisSiblings(switchWrites, sharedAxisImpacts, mapList)
            refuseUnreliableKpResample(batch, switchWrites.map { it.first })
        }
        val listedMapsResampled = remember(switchWrites, sharedAxisImpacts, mapList) {
            confirmResamplesListedMaps(sharedAxisImpacts, confirmBatch)
        }
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion("KFZW Switch Maps")) },
            text = {
                SharedAxisConfirmationText(
                    baseText = "Write ${switchWrites.size} switch map(s) to the binary?",
                    impacts = sharedAxisImpacts,
                    listedMapsResampled = listedMapsResampled
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showWriteConfirmation = false
                        writeStatus = binWriteStatusToDraft { draftBin ->
                            BinWriter.writeBatch(draftBin, confirmBatch())
                        }
                    }
                ) { Text(if (sharedAxisImpacts.isEmpty()) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) { Text("No") }
            }
        )
    }

    // Main layout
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
            Text(
                "DS1 overwrites native KFZW with map-switch ignition tables. " +
                    "Add the switch maps from your XDF below to rescale them all to a new max load.",
                modifier = Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
        }

        // Configuration card with switch map management
        SwitchMapConfigCard(
            switchMaps = switchMaps,
            activeSwitchIndex = activeSwitchIndex,
            dropdownExpanded = dropdownExpanded,
            onDropdownExpandedChange = { dropdownExpanded = it },
            onActiveSwitchIndexChange = { activeSwitchIndex = it },
            onAddMap = { showSwitchMapPicker = true },
            onRemoveMap = { idx ->
                KfzwSwitchMapPreferences.removeMap(idx)
                // Clear stale edited input
                editedInputMaps = editedInputMaps.toMutableMap().also { it.remove(idx) }
            },
            kfmiopScalarValue = kfmiopScalarValue,
            targetMaxLoad = targetMaxLoad,
            onTargetMaxLoadChange = { targetMaxLoad = it },
            onApplyToAll = {
                // Re-initialize all edited maps from originals to force recompute
                val newMax = targetMaxLoad.toDoubleOrNull() ?: kfmiopScalarValue
                val fresh = mutableMapOf<Int, Map3d>()
                for ((idx, pair) in switchMaps) {
                    if (pair != null) {
                        fresh[idx] = Map3d(pair.second)
                    }
                }
                editedInputMaps = fresh
            }
        )

        // Comparison area — shows active switch map
        ComparisonArea(
            modifier = Modifier.weight(1f),
            selectedTab = selectedTab,
            onTabSelected = { selectedTab = it },
            editedInputMap = activeEdited,
            onInputMapChanged = { newMap ->
                editedInputMaps = editedInputMaps.toMutableMap().also { it[activeSwitchIndex] = newMap }
            },
            originalKfzw = activeOriginal,
            outputKfzw = activeOutput
        )

        // Write section
        SwitchMapWriteSection(
            binLoaded = binLoaded,
            binFileName = if (binLoaded) binFile.name else null,
            switchMapCount = switchMaps.count { it.second != null },
            canWrite = canWrite,
            writeTarget = writeTarget,
            writeStatus = writeStatus,
            onWriteClick = { showWriteConfirmation = true }
        )
    }
}

@Composable
private fun SwitchMapConfigCard(
    switchMaps: List<Pair<Int, Pair<TableDefinition, Map3d>?>>,
    activeSwitchIndex: Int,
    dropdownExpanded: Boolean,
    onDropdownExpandedChange: (Boolean) -> Unit,
    onActiveSwitchIndexChange: (Int) -> Unit,
    onAddMap: () -> Unit,
    onRemoveMap: (Int) -> Unit,
    kfmiopScalarValue: Double,
    targetMaxLoad: String,
    onTargetMaxLoadChange: (String) -> Unit,
    onApplyToAll: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "KFZW \u2014 Rescale Ignition Switch Maps",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Manage and rescale DS1 map-switch ignition tables.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            // Active map dropdown
            if (switchMaps.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Active Map:", style = MaterialTheme.typography.bodyMedium)
                    Box {
                        OutlinedButton(onClick = { onDropdownExpandedChange(true) }) {
                            val activeLabel = switchMaps.getOrNull(activeSwitchIndex)?.let { (idx, pair) ->
                                "Map $idx: ${pair?.first?.tableName ?: "Not found"}"
                            } ?: "None"
                            Text(activeLabel, style = MaterialTheme.typography.bodySmall)
                        }
                        DropdownMenu(
                            expanded = dropdownExpanded,
                            onDismissRequest = { onDropdownExpandedChange(false) }
                        ) {
                            switchMaps.forEachIndexed { listIdx, (idx, pair) ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            "Map $idx: ${pair?.first?.tableName ?: "Not found in XDF"}",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    },
                                    onClick = {
                                        onActiveSwitchIndexChange(listIdx)
                                        onDropdownExpandedChange(false)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Switch map list with remove buttons
            switchMaps.forEach { (idx, pair) ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (pair != null) Icons.Default.Check else Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (pair != null) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Map $idx: ${pair?.first?.tableName ?: "Not found in XDF"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { onRemoveMap(idx) },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Remove",
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            // Add button
            OutlinedButton(
                onClick = onAddMap,
                modifier = Modifier.padding(top = 4.dp)
            ) {
                Text("+ Add Switch Map")
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // Target max load row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("KFMIOP Value (current):", style = MaterialTheme.typography.bodySmall)
                Text(
                    "%.2f%%".format(kfmiopScalarValue),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.weight(1f))

                Text("Target Max Load:", style = MaterialTheme.typography.bodySmall)
                ParameterField(
                    value = targetMaxLoad,
                    onValueChange = onTargetMaxLoadChange,
                    label = "%",
                    tooltip = "Target max load for KFZW axis rescale. " +
                        "Defaults to the KFMIOP scalar. Increase for higher-power builds.",
                    readOnly = false,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(130.dp).height(56.dp).testTag("kfzw-switch-target-max-load")
                )

                OutlinedButton(onClick = onApplyToAll) {
                    Text("Apply to All")
                }
            }
        }
    }
}

@Composable
private fun SwitchMapWriteSection(
    binLoaded: Boolean,
    binFileName: String?,
    switchMapCount: Int,
    canWrite: Boolean,
    writeTarget: WriteTarget,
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
                label = "Switch maps",
                detail = if (switchMapCount > 0) "$switchMapCount map(s) configured" else "None configured",
                met = switchMapCount > 0
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable,
                    modifier = Modifier.testTag("kfzw-switch-write-button")
                ) {
                    Text(writeTarget.writeLabel("All Switch Maps"))
                }

                Spacer(modifier = Modifier.width(12.dp))

                WriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("kfzw-switch-write-status")
                )
            }

            WriteTargetNote(writeTarget)

            if (!canWrite) {
                Text(
                    text = when {
                        !binLoaded -> "Load a BIN file to write."
                        switchMapCount == 0 -> "Add at least one switch map above."
                        else -> "Configure all prerequisites above."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

/**
 * The notice under KFZW's axes: how many cells of [output] lie past the axes of [source], the map it is
 * calculated from, and how each direction was filled. Null when none do.
 */
private fun kfzwPastAxisNotice(source: Map3d, output: Map3d): String? {
    fun past(value: Double, axis: Array<Double>) = value < axis.first() || value > axis.last()
    val columns = output.xAxis.size
    val rows = output.yAxis.size
    val pastColumns = output.xAxis.count { past(it, source.xAxis) }
    val pastRows = output.yAxis.count { past(it, source.yAxis) }
    val cells = rows * columns - (rows - pastRows) * (columns - pastColumns)
    if (cells == 0) return null
    return buildString {
        append("$cells of ${rows * columns} cells are past the original axis range.")
        // Kfzw.generateKfzw along load, AxisRescaler's edge clamp along rpm.
        if (pastColumns > 0) append(" Past the load axis: extrapolated linearly, floored at −13.5°.")
        if (pastRows > 0) append(" Past the RPM axis: edge values held constant.")
    }
}

// ============================================================================
// Single-Map Mode (ME7 + MED17 non-scalar)
// ============================================================================

@Composable
private fun KfzwSingleMapScreen(
    mapList: List<Pair<TableDefinition, Map3d>>,
    tableDefinitions: List<TableDefinition>,
    kfzwPair: Pair<TableDefinition, Map3d>?,
    kfmiopPair: Pair<TableDefinition, Map3d>?,
    kfmiopIsScalar: Boolean,
    isMed17: Boolean,
    showKfzwPicker: Boolean,
    onShowKfzwPicker: (Boolean) -> Unit,
    showKfmiopPicker: Boolean,
    onShowKfmiopPicker: (Boolean) -> Unit
) {
    val inputKfzw = kfzwPair?.second
    val inputKfmiop = kfmiopPair?.second

    // --- DS1 scalar mode: target max load input ---
    val kfmiopScalarValue = if (kfmiopIsScalar) {
        inputKfmiop!!.zAxis.firstOrNull()?.firstOrNull() ?: 400.0
    } else 0.0

    var targetMaxLoad by remember(kfmiopScalarValue) {
        mutableStateOf(kfmiopScalarValue.toString())
    }

    // The target axis must always be the axis displayed by this screen. Start
    // from KFZW's native breakpoints; KFMIOP is an optional sync source.
    var editedXAxis by remember(inputKfzw, kfmiopIsScalar) {
        mutableStateOf(
            if (!kfmiopIsScalar && inputKfzw != null) arrayOf(inputKfzw.xAxis.copyOf())
            else arrayOf(emptyArray<Double>())
        )
    }

    // Editable Y-axis (RPM breakpoints)
    var editedYAxis by remember(inputKfzw) {
        mutableStateOf(
            if (inputKfzw != null && inputKfzw.yAxis.isNotEmpty()) arrayOf(inputKfzw.yAxis.copyOf())
            else arrayOf(emptyArray<Double>())
        )
    }

    // Collect KFMIOP axis edits for sync banners
    val kfmiopSyncYAxis by SharedAxisPreferences.kfmiopEditedYAxis.collectAsState(initial = null)
    val kfmiopSyncXAxis by SharedAxisPreferences.kfmiopEditedXAxis.collectAsState(initial = null)

    // Editable input map
    var editedInputMap by remember(inputKfzw) {
        mutableStateOf(inputKfzw?.let { Map3d(it) })
    }

    // Calculate the rescaled KFZW output — different path for scalar vs 2D KFMIOP
    val rescaleResult = remember(editedInputMap, editedXAxis, editedYAxis, kfmiopIsScalar, targetMaxLoad) {
        val input = editedInputMap ?: return@remember null

        val xRescaledMap = if (kfmiopIsScalar) {
            val newMax = targetMaxLoad.toDoubleOrNull() ?: kfmiopScalarValue
            computeRescaledOutput(input, newMax)
        } else {
            if (editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                val newXAxis = editedXAxis[0]
                if (newXAxis.size != input.xAxis.size) return@remember null
                val newZAxis = Kfzw.generateKfzw(input.xAxis, input.zAxis, newXAxis)
                Map3d(newXAxis, input.yAxis, newZAxis)
            } else null
        } ?: return@remember null

        // Y-axis rescaling
        val hasYAxisEdit = editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty() &&
            inputKfzw != null && !editedYAxis[0].contentEquals(inputKfzw.yAxis)
        if (hasYAxisEdit) {
            try {
                AxisRescaler.rescaleMap(xRescaledMap, newYAxis = editedYAxis[0])
            } catch (_: IllegalArgumentException) { null }
        } else {
            AxisRescaler.RescaleResult(
                rescaledMap = xRescaledMap,
                extrapolatedCells = Array(xRescaledMap.yAxis.size) { BooleanArray(xRescaledMap.xAxis.size) },
                extrapolatedCount = 0,
                exactMatchCount = xRescaledMap.xAxis.size * xRescaledMap.yAxis.size,
                totalCells = xRescaledMap.xAxis.size * xRescaledMap.yAxis.size
            )
        }
    }

    val outputKfzw = rescaleResult?.rescaledMap

    // Write prerequisites
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile
    val kfzwMapConfigured = kfzwPair != null
    val kfmiopMapConfigured = kfmiopPair != null
    val canWrite = binLoaded && kfzwMapConfigured && outputKfzw != null &&
        (kfmiopIsScalar || kfmiopMapConfigured)

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    var selectedTab by remember { mutableStateOf(0) }

    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    // Dialogs
    if (showKfzwPicker) {
        MapPickerDialog(
            title = "Select KFZW Map",
            tableDefinitions = tableDefinitions,
            initialValue = kfzwPair?.first,
            onSelected = { KfzwPreferences.setSelectedMap(it) },
            onDismiss = { onShowKfzwPicker(false) }
        )
    }

    if (showKfmiopPicker) {
        MapPickerDialog(
            title = "Select KFMIOP Map",
            tableDefinitions = tableDefinitions,
            initialValue = kfmiopPair?.first,
            onSelected = { KfmiopPreferences.setSelectedMap(it) },
            onDismiss = { onShowKfmiopPicker(false) }
        )
    }

    if (showWriteConfirmation) {
        val tableDef = kfzwPair?.first
        val sharedAxisImpacts = remember(outputKfzw, tableDef, tableDefinitions) {
            if (outputKfzw != null && tableDef != null) {
                SharedAxisQuery.affectedTables(tableDefinitions, tableDef, outputKfzw, kfzwPair?.second)
            } else emptyList()
        }
        // The batch Yes submits; the dialog's wording is derived from it.
        val confirmBatch: (() -> List<Pair<TableDefinition, Map3d>>)? =
            if (outputKfzw != null && tableDef != null) {
                {
                    val batch = SharedAxisBatch.build(tableDef to outputKfzw, sharedAxisSiblingPairs(sharedAxisImpacts))
                    refuseUnreliableKpResample(batch, listOf(tableDef))
                }
            } else null
        val listedMapsResampled = remember(sharedAxisImpacts, outputKfzw, tableDef) {
            confirmResamplesListedMaps(sharedAxisImpacts, confirmBatch)
        }
        // #193: another definition of these values that reads an axis this write changes from other storage.
        val otherReaders = remember(mapList, tableDef, outputKfzw, kfzwPair) {
            if (outputKfzw != null && tableDef != null) {
                otherAxisReaders(mapList.map { it.first }, tableDef, outputKfzw, kfzwPair?.second)
            } else emptyList()
        }
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion("KFZW")) },
            text = {
                Column {
                    SharedAxisConfirmationText(
                        baseText = "Are you sure you want to write KFZW to the binary?",
                        impacts = sharedAxisImpacts,
                        listedMapsResampled = listedMapsResampled
                    )
                    if (otherReaders.isNotEmpty()) {
                        Text(
                            text = otherAxisWarning(otherReaders),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 8.dp).testTag("kfzw-other-axis-warning")
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showWriteConfirmation = false
                        if (confirmBatch != null) {
                            writeStatus = binWriteStatusToDraft { draftBin ->
                                BinWriter.writeBatch(draftBin, confirmBatch())
                            }
                        }
                    }
                ) { Text(if (sharedAxisImpacts.isEmpty() && otherReaders.isEmpty()) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) { Text("No") }
            }
        )
    }

    // Main layout: Configure -> Compare -> Write. Tight vertically: the draft bar above takes 32 dp
    // and the table must still show its first row in a 1100x800 window.
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // DS1 note for MED17 users
        if (isMed17) {
            Surface(
                shape = MaterialTheme.shapes.small,
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (kfmiopIsScalar)
                        "DS1 Note: KFMIOP is a scalar on this ECU. " +
                            "KFZW will be rescaled to the target max load using its own axis."
                    else
                        "DS1 Note: DS1 overwrites native KFZW with map-switch ignition tables. " +
                            "You can still use this tool to rescale the DS1 ignition map \u2014 select the " +
                            "appropriate map-switch table from your XDF instead of the native KFZW.",
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        }

        if (kfmiopIsScalar) {
            ScalarRescaleConfigCard(
                kfzwMapName = kfzwPair?.first?.tableName,
                onSelectKfzw = { onShowKfzwPicker(true) },
                currentMaxLoad = kfmiopScalarValue,
                targetMaxLoad = targetMaxLoad,
                onTargetMaxLoadChange = { targetMaxLoad = it }
            )
        } else {
            ConfigurationCard(
                kfzwMapName = kfzwPair?.first?.tableName,
                kfmiopMapName = kfmiopPair?.first?.tableName,
                onSelectKfzw = { onShowKfzwPicker(true) },
                onSelectKfmiop = { onShowKfmiopPicker(true) },
                editedXAxis = editedXAxis,
                onXAxisChanged = { newData -> editedXAxis = newData },
                editedYAxis = editedYAxis,
                onYAxisChanged = { newData -> editedYAxis = newData },
                pastAxisNotice = editedInputMap?.let { source ->
                    outputKfzw?.let { output -> kfzwPastAxisNotice(source, output) }
                },
                syncYAxis = kfmiopSyncYAxis,
                onApplySyncYAxis = { syncAxis -> editedYAxis = arrayOf(syncAxis) },
                syncXAxis = kfmiopSyncXAxis,
                // Bug #15: on MED17 apply KFMIOP's load axis only when the
                // breakpoint counts match. Stretching KFZW's native axis to
                // KFMIOP's max rewrote an axis dozens of other maps read; a
                // size mismatch shows the KFMIOP axis as a read-only reference
                // there. Other platforms keep the stretch (ME7 unchanged).
                stretchLoadAxis = !isMed17,
                // #138: a KP KFMIOP with no counted record (kpAddressNote) has guessed axes; applying them would
                // write breakpoints computed from misread values.
                syncRefusal = if (kfmiopPair?.first?.kpAddressNote == true) {
                    "Not applied: MxT reads this KP's KFMIOP only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
                } else null,
                onApplySyncXAxis = { syncAxis ->
                    val native = inputKfzw?.xAxis
                    if (native == null || syncAxis.size == native.size) {
                        editedXAxis = arrayOf(syncAxis.copyOf())
                    } else if (!isMed17) {
                        editedXAxis = arrayOf(RescaleAxis.rescaleAxis(native, syncAxis.last()))
                    }
                }
            )
        }

        ComparisonArea(
            modifier = Modifier.weight(1f),
            selectedTab = selectedTab,
            onTabSelected = { selectedTab = it },
            editedInputMap = editedInputMap,
            onInputMapChanged = { editedInputMap = it },
            // A map copied out of the Axis Rescaler already sits on its own axes: it replaces the input
            // together with both axes, so the output is the pasted map and not a second resample of it.
            onMapPasted = if (kfmiopIsScalar) null else { pasted ->
                val base = inputKfzw
                when {
                    base == null -> "No KFZW map is loaded"
                    pasted.yAxis.size != base.yAxis.size || pasted.xAxis.size != base.xAxis.size ->
                        "Pasted map is ${pasted.yAxis.size}×${pasted.xAxis.size} (rows × columns) but the KFZW in the BIN is " +
                            "${base.yAxis.size}×${base.xAxis.size}; rescale it to the same number of breakpoints first"
                    else -> {
                        // The copy has two decimals; keep every breakpoint and value it only rounds as it is in the BIN.
                        val snapped = pasted.snappedTo(base)
                        editedInputMap = snapped
                        editedXAxis = arrayOf(snapped.xAxis.copyOf())
                        editedYAxis = arrayOf(snapped.yAxis.copyOf())
                        null
                    }
                }
            },
            originalKfzw = kfzwPair?.second,
            outputKfzw = outputKfzw
        )

        WriteToBinarySection(
            binLoaded = binLoaded,
            binFileName = if (binLoaded) binFile.name else null,
            kfzwMapConfigured = kfzwMapConfigured,
            kfzwMapName = kfzwPair?.first?.tableName,
            kfmiopMapConfigured = kfmiopMapConfigured,
            kfmiopMapName = kfmiopPair?.first?.tableName,
            canWrite = canWrite,
            writeTarget = writeTarget,
            writeStatus = writeStatus,
            onWriteClick = { showWriteConfirmation = true }
        )
    }
}

// ============================================================================
// Shared Composables
// ============================================================================

@Composable
private fun ScalarRescaleConfigCard(
    kfzwMapName: String?,
    onSelectKfzw: () -> Unit,
    currentMaxLoad: Double,
    targetMaxLoad: String,
    onTargetMaxLoadChange: (String) -> Unit,
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    extrapolatedCount: Int = 0,
    totalCells: Int = 0
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "KFZW \u2014 Rescale Load Axis",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Rescale KFZW's load axis to match a new max load ceiling.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("KFZW:", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = kfzwMapName ?: "No Definition Selected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = onSelectKfzw) { Text("Select Map") }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("KFMIOP Value (current):", style = MaterialTheme.typography.bodySmall)
                Text(
                    "%.2f%%".format(currentMaxLoad),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.weight(1f))

                Text("Target Max Load:", style = MaterialTheme.typography.bodySmall)
                ParameterField(
                    value = targetMaxLoad,
                    onValueChange = onTargetMaxLoadChange,
                    label = "%",
                    tooltip = "Target max load for KFZW axis rescale. " +
                        "Defaults to the KFMIOP scalar. Increase for higher-power builds.",
                    readOnly = false,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(130.dp).height(56.dp)
                )
            }

            // Y-axis (RPM) editing
            if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = "KFZW RPM Axis (Editable)",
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
                    testTagPrefix = "kfzw-output-y"
                )
            }

            // Extrapolation warning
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
        }
    }
}

@Composable
private fun ConfigurationCard(
    kfzwMapName: String?,
    kfmiopMapName: String?,
    onSelectKfzw: () -> Unit,
    onSelectKfmiop: () -> Unit,
    editedXAxis: Array<Array<Double>>,
    onXAxisChanged: (Array<Array<Double>>) -> Unit,
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    pastAxisNotice: String? = null,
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
                text = "KFZW Calculator",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Rescale ignition timing for new load axis from KFMIOP",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            MapSelectorRow(
                label = "KFZW:",
                mapName = kfzwMapName,
                onSelectMap = onSelectKfzw
            )

            MapSelectorRow(
                label = "KFMIOP (X-Axis):",
                mapName = kfmiopMapName,
                onSelectMap = onSelectKfmiop
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            if (editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = "KFMIOP Load Axis (Editable)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "(provides the target load breakpoints for rescaling)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MapAxis(
                    data = editedXAxis,
                    editable = true,
                    onDataChanged = onXAxisChanged,
                    testTagPrefix = "kfzw-input-x"
                )
            }

            // Y-axis (RPM) editing
            if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = "KFZW RPM Axis (Editable)",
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
                    testTagPrefix = "kfzw-output-y"
                )
            }

            // Extrapolation warning
            if (pastAxisNotice != null) {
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
                            text = pastAxisNotice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                }
            }
            // Sync banner from KFMIOP — RPM axis. Apply is a direct copy, so it
            // is only offered when the breakpoint counts match (bug #15).
            AxisSyncBanner(
                label = "KFMIOP RPM axis was edited.",
                mapLabel = "KFZW",
                syncAxis = syncYAxis,
                editedAxis = editedYAxis,
                onApply = onApplySyncYAxis,
                testTagPrefix = "kfzw-sync-y",
                refusal = syncRefusal
            )

            // Sync banner from KFMIOP — Load axis. On MED17 the counts differ
            // (KFMIOP 14 vs KFZW 16) and KFZW's axis is shared by dozens of
            // other maps, so the banner is reference-only there (bug #15).
            // Other platforms keep the stretch (ME7 551M: KFMIOP 11 vs KFZW 12).
            AxisSyncBanner(
                label = "KFMIOP load axis was recalculated.",
                mapLabel = "KFZW",
                syncAxis = syncXAxis,
                editedAxis = editedXAxis,
                onApply = onApplySyncXAxis,
                testTagPrefix = "kfzw-sync-x",
                stretchWhenSizesDiffer = stretchLoadAxis,
                refusal = syncRefusal
            )
        }
    }
}

/**
 * Banner shown when KFMIOP emitted an axis edit. When the breakpoint counts
 * match the consumer's native axis, Apply copies it directly (ME7 shared
 * storage keeps working). When they differ, Apply is offered only where the
 * caller can stretch the native axis instead ([stretchWhenSizesDiffer]: the
 * load axis off MED17, unchanged from before bug #15); otherwise the KFMIOP
 * axis is shown as a read-only reference (MED17 load axis, and any RPM
 * mismatch, which the writer always refused). A non-null [refusal] means the
 * synced axis cannot be trusted: the banner gives that reason and no Apply.
 */
@Composable
internal fun AxisSyncBanner(
    label: String,
    mapLabel: String,
    syncAxis: Array<Double>?,
    editedAxis: Array<Array<Double>>,
    onApply: (Array<Double>) -> Unit,
    testTagPrefix: String,
    stretchWhenSizesDiffer: Boolean = false,
    refusal: String? = null
) {
    if (syncAxis == null || syncAxis.isEmpty() ||
        editedAxis.isEmpty() || editedAxis[0].isEmpty() ||
        syncAxis.contentEquals(editedAxis[0])
    ) return

    val applicable = refusal == null && (stretchWhenSizesDiffer || syncAxis.size == editedAxis[0].size)
    Spacer(modifier = Modifier.height(8.dp))
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.weight(1f)
                )
                if (applicable) {
                    TextButton(
                        onClick = { onApply(syncAxis) },
                        modifier = Modifier.testTag("$testTagPrefix-apply")
                    ) {
                        Text("Apply to $mapLabel")
                    }
                }
            }
            if (refusal != null) {
                Text(
                    text = refusal,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.testTag("$testTagPrefix-kp-refused")
                )
            } else if (!applicable) {
                Text(
                    text = "Reference only — KFMIOP has ${syncAxis.size} breakpoints but this " +
                        "ECU's $mapLabel keeps its own ${editedAxis[0].size}-point axis: " +
                        syncAxis.joinToString(", ") { "%.2f".format(it) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.testTag("$testTagPrefix-reference")
                )
            }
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
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium
        )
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
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    onMapPasted: ((Map3d) -> String?)? = null,
    originalKfzw: Map3d?,
    outputKfzw: Map3d?
) {
    Column(modifier = modifier) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { onTabSelected(0) },
                text = { Text("KFZW (Input)") }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { onTabSelected(1) },
                text = { Text("KFZW (Comparison)") }
            )
            Tab(
                selected = selectedTab == 2,
                onClick = { onTabSelected(2) },
                text = { Text("Charts") }
            )
        }

        when (selectedTab) {
            0 -> EditableInputSection(
                editedInputMap = editedInputMap,
                onInputMapChanged = onInputMapChanged,
                onMapPasted = onMapPasted,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            1 -> SideBySideTables(
                originalKfzw = originalKfzw,
                calculatedKfzw = outputKfzw,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            2 -> TimingCharts(
                originalMap = originalKfzw,
                calculatedMap = outputKfzw,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        }
    }
}

@Composable
private fun EditableInputSection(
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    onMapPasted: ((Map3d) -> String?)? = null,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(vertical = 4.dp)
        ) {
            Text(
                text = "KFZW Values",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Edit values to adjust the interpolation.",
                style = MaterialTheme.typography.bodySmall,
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
                    testTagPrefix = "kfzw-input"
                )
            }
        } else {
            Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SideBySideTables(
    originalKfzw: Map3d?,
    calculatedKfzw: Map3d?,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = "KFZW (Original)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (originalKfzw != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = originalKfzw,
                        editable = false,
                        testTagPrefix = "kfzw-original"
                    )
                }
            } else {
                Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
            }
        }

        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = "KFZW (Calculated)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (calculatedKfzw != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = calculatedKfzw,
                        editable = false,
                        testTagPrefix = "kfzw-calculated"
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
    kfzwMapConfigured: Boolean,
    kfzwMapName: String?,
    kfmiopMapConfigured: Boolean,
    kfmiopMapName: String?,
    canWrite: Boolean,
    writeTarget: WriteTarget,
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
                label = "KFZW map",
                detail = if (kfzwMapConfigured) kfzwMapName!! else "Not configured",
                met = kfzwMapConfigured
            )

            PrerequisiteRow(
                label = "KFMIOP map",
                detail = if (kfmiopMapConfigured) kfmiopMapName!! else "Not configured",
                met = kfmiopMapConfigured
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable,
                    modifier = Modifier.testTag("kfzw-write-button")
                ) {
                    Text(writeTarget.writeLabel("KFZW"))
                }

                Spacer(modifier = Modifier.width(12.dp))

                // The error and the no-draft reason share the width left of the button, one above the
                // other, so neither is squeezed to nothing by the other. In the button's row, not under
                // it: with no draft the line under the button took the 18 px the table above needs for
                // its first row at 1100x800. Three lines at most: the error's first two (the rest in
                // its tooltip) and the reason's one, so a narrow window (the rail takes ~200 px) does
                // not grow the row.
                Column(modifier = Modifier.weight(1f)) {
                    WriteStatusLine(
                        status = writeStatus,
                        modifier = Modifier.testTag("kfzw-write-status"),
                        maxErrorLines = if (writeTarget.isWritable) Int.MAX_VALUE else 2
                    )
                    WriteTargetNote(writeTarget, topPadding = 0.dp, maxLines = 1)
                }
            }

            if (!canWrite) {
                val message = when {
                    !binLoaded && !kfzwMapConfigured && !kfmiopMapConfigured ->
                        "Load a BIN file and select both KFZW and KFMIOP map definitions."
                    !binLoaded -> "Load a BIN file to write."
                    !kfzwMapConfigured && !kfmiopMapConfigured ->
                        "Select both KFZW and KFMIOP map definitions above."
                    !kfzwMapConfigured -> "Select the KFZW map definition above."
                    !kfmiopMapConfigured -> "Select the KFMIOP map definition above."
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
