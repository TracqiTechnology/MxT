package ui.screens.kfzwop

import androidx.compose.animation.AnimatedVisibility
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
import data.parser.bin.BinParser
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.preferences.MapPreference
import data.preferences.SharedAxisPreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.kfzwop.KfzwopPreferences
import data.writer.BinWriter
import data.preferences.kfmiop.KfmiopPreferences
import domain.math.SharedAxisResample
import domain.math.map.Map3d
import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import kotlinx.coroutines.delay
import ui.components.rememberTableDefinitions
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.BinWriteStatus
import ui.components.MapTable
import data.writer.SharedAxisBatch
import ui.components.SharedAxisConfirmationText
import ui.components.confirmResamplesListedMaps
import ui.components.refuseUnreliableKpResample
import ui.components.sharedAxisSiblingPairs
import ui.components.TimingCharts
import ui.components.WriteStatusLine
import ui.components.binWriteStatusOf
import ui.screens.kfzw.AxisSyncBanner
import ui.screens.kfmiop.KfmiopAxisConvention
import kotlin.math.abs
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

/** The map's own breakpoints, as [SharedAxisResample] needs them: both axes strictly rising when it has rows. */
private fun canResampleFrom(map: Map3d): Boolean {
    fun rises(axis: Array<Double>) =
        axis.all { it.isFinite() } && (1 until axis.size).all { axis[it] > axis[it - 1] }
    return map.yAxis.isEmpty() || (rises(map.xAxis) && rises(map.yAxis))
}

/**
 * True when the KFMIOP screen holds a recalculated load or RPM axis that the BIN
 * does not have yet: some breakpoint differs from the parsed KFMIOP by at least
 * one raw encode step. Only then must KFMIOP be written before a KFZWOP edit of
 * their shared axis. Once KFMIOP is written, its stored result matches the parsed
 * axes to within the encode step and KFZWOP edits are no longer refused (review
 * finding kfzwop-axis-edit-dead-end).
 */
private fun kfmiopAxisChangePending(
    kfmiop: Pair<TableDefinition, Map3d>,
    calculatedLoadAxis: Array<Double>?,
    calculatedRpmAxis: Array<Double>?
): Boolean {
    val (def, parsed) = kfmiop
    // The KFMIOP screen publishes its axes with load on x and RPM on y.
    val rpmOnX = KfmiopAxisConvention.storedRpmOnX(def, EcuPlatformPreference.platform)
    fun differs(axisDef: AxisDefinition?, calculated: Array<Double>?, current: Array<Double>): Boolean {
        if (calculated == null || calculated.isEmpty()) return false
        if (calculated.size != current.size) return true
        val step = axisDef?.let { encodeStep(it) } ?: 0.0
        return calculated.indices.any { abs(calculated[it] - current[it]) >= maxOf(step, 1e-9) }
    }
    return differs(if (rpmOnX) def.yAxis else def.xAxis, calculatedLoadAxis, if (rpmOnX) parsed.yAxis else parsed.xAxis) ||
        differs(if (rpmOnX) def.xAxis else def.yAxis, calculatedRpmAxis, if (rpmOnX) parsed.xAxis else parsed.yAxis)
}

/** One raw count in engineering units (linear axis equations), from BinWriter.encodableRange. */
private fun encodeStep(axis: AxisDefinition): Double {
    val range = BinWriter.encodableRange(axis) ?: return 0.0
    val counts = if (axis.sizeBits >= 32) 4_294_967_295.0 else ((1L shl axis.sizeBits) - 1).toDouble()
    return (range.endInclusive - range.start) / counts
}

@Composable
fun KfzwopScreen() {
    val isMed17 = EcuPlatformPreference.platform == EcuPlatform.MED17
    val mapList by BinParser.mapList.collectAsState()
    val tableDefinitions = rememberTableDefinitions()

    var showKfzwopPicker by remember { mutableStateOf(false) }

    // Reactive map selection — recompose when user picks a new map
    var mapVersion by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { KfzwopPreferences.mapChanged.collect { mapVersion++ } }
    LaunchedEffect(Unit) { KfmiopPreferences.mapChanged.collect { mapVersion++ } }

    val kfzwopPair = remember(mapList, mapVersion) { findMap(mapList, KfzwopPreferences) }
    val kfmiopPair = remember(mapList, mapVersion) { findMap(mapList, KfmiopPreferences) }

    val inputKfzwop = kfzwopPair?.second

    // Editable X-axis (KFZWOP load axis)
    var editedXAxis by remember(inputKfzwop) {
        mutableStateOf(
            if (inputKfzwop != null) arrayOf(inputKfzwop.xAxis.copyOf())
            else arrayOf(emptyArray<Double>())
        )
    }

    // Editable Y-axis (KFZWOP RPM axis)
    var editedYAxis by remember(inputKfzwop) {
        mutableStateOf(
            if (inputKfzwop != null && inputKfzwop.yAxis.isNotEmpty()) arrayOf(inputKfzwop.yAxis.copyOf())
            else arrayOf(emptyArray<Double>())
        )
    }

    // Collect KFMIOP axis edits for sync banners
    val kfmiopSyncYAxis by SharedAxisPreferences.kfmiopEditedYAxis.collectAsState(initial = null)
    val kfmiopSyncXAxis by SharedAxisPreferences.kfmiopEditedXAxis.collectAsState(initial = null)

    // Editable input map
    var editedInputMap by remember(inputKfzwop) {
        mutableStateOf(inputKfzwop?.let { Map3d(it) })
    }

    // A definition can give the map breakpoints it cannot be resampled from (a misread one); resampling
    // such a map throws, so nothing is calculated from it
    val sourceAxesUnusable = remember(inputKfzwop) { inputKfzwop != null && !canResampleFrom(inputKfzwop) }

    // Calculate the rescaled KFZWOP output
    val rescaleResult = remember(editedInputMap, editedXAxis, editedYAxis, sourceAxesUnusable) {
        val input = editedInputMap ?: return@remember null
        if (sourceAxesUnusable) return@remember null
        if (editedXAxis.isEmpty() || editedXAxis[0].isEmpty()) return@remember null

        val newXAxis = editedXAxis[0]
        val hasYAxisEdit = editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()
        val newYAxis = if (hasYAxisEdit) editedYAxis[0] else null

        // Same composition SharedAxisBatch uses for shared-axis siblings —
        // both orders of the KFMIOP/KFZWOP write flow must produce identical bytes.
        SharedAxisResample.resample(input, newXAxis, newYAxis)
    }

    val outputKfzwop = rescaleResult?.rescaledMap

    // Write prerequisites
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile
    val kfzwopMapConfigured = kfzwopPair != null
    val canWrite = binLoaded && kfzwopMapConfigured && outputKfzwop != null

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    var selectedTab by remember { mutableStateOf(0) }
    // KFMIOP must be written first when it shares this axis and has a recalculated
    // axis pending (its torque calculation must run from the original BIN);
    // otherwise the shared-axis dialog applies.
    var showKfmiopFirstRefusal by remember { mutableStateOf(false) }

    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    // Dialogs
    if (showKfzwopPicker) {
        MapPickerDialog(
            title = "Select KFZWOP Map",
            tableDefinitions = tableDefinitions,
            initialValue = kfzwopPair?.first,
            onSelected = { KfzwopPreferences.setSelectedMap(it) },
            onDismiss = { showKfzwopPicker = false }
        )
    }

    if (showWriteConfirmation) {
        val tableDef = kfzwopPair?.first
        val sharedAxisImpacts = remember(outputKfzwop, tableDef, tableDefinitions) {
            if (outputKfzwop != null && tableDef != null) {
                SharedAxisQuery.affectedTables(tableDefinitions, tableDef, outputKfzwop, kfzwopPair?.second)
            } else emptyList()
        }
        // KFMIOP shares this axis and its recalculated axis is not written yet:
        // its torque calculation must run from the original BIN, so the
        // KFZWOP-first order is refused. Once KFMIOP is written, the edit takes
        // the shared-axis batch.
        val kfmiop = KfmiopPreferences.getSelectedMap()
        val kfmiopFirstRefused = kfmiop != null &&
            sharedAxisImpacts.any { kfmiop.first.tableName in it.affectedTables } &&
            kfmiopAxisChangePending(kfmiop, kfmiopSyncXAxis, kfmiopSyncYAxis)
        // The batch Yes submits; the dialog's wording is derived from it.
        val confirmBatch: (() -> List<Pair<TableDefinition, Map3d>>)? =
            if (outputKfzwop != null && tableDef != null) {
                {
                    val batch = SharedAxisBatch.build(tableDef to outputKfzwop, sharedAxisSiblingPairs(sharedAxisImpacts))
                    refuseUnreliableKpResample(batch, listOf(tableDef))
                }
            } else null
        val batchResamples = remember(sharedAxisImpacts, outputKfzwop, tableDef) {
            confirmResamplesListedMaps(sharedAxisImpacts, confirmBatch)
        }
        val listedMapsResampled = batchResamples && !kfmiopFirstRefused
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion("KFZWOP")) },
            text = {
                SharedAxisConfirmationText(
                    baseText = "Are you sure you want to write KFZWOP to the binary?",
                    impacts = sharedAxisImpacts,
                    listedMapsResampled = listedMapsResampled
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showWriteConfirmation = false
                        if (kfmiopFirstRefused) {
                            showKfmiopFirstRefusal = true
                        } else if (confirmBatch != null) {
                            writeStatus = binWriteStatusToDraft { draftBin ->
                                BinWriter.writeBatch(draftBin, confirmBatch())
                            }
                        }
                    }
                ) { Text(if (sharedAxisImpacts.isEmpty()) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) { Text("No") }
            }
        )
    }

    if (showKfmiopFirstRefusal) {
        AlertDialog(
            onDismissRequest = { showKfmiopFirstRefusal = false },
            title = { Text("Shared breakpoints") },
            text = {
                Text(
                    "Write KFMIOP first: KFZWOP and KFZWOP2 share its axis",
                    modifier = Modifier.testTag("kfzwop-order-refusal")
                )
            },
            confirmButton = {
                TextButton(onClick = { showKfmiopFirstRefusal = false }) { Text("OK") }
            }
        )
    }

    // Main layout: Configure -> Compare -> Write
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // DS1 note for MED17 users
        if (EcuPlatformPreference.platform == EcuPlatform.MED17) {
            Surface(
                shape = MaterialTheme.shapes.small,
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "ℹ DS1 Note: DS1 overwrites native KFZWOP with map-switch ignition tables. " +
                        "You can still use this tool to rescale the DS1 ignition map — select the " +
                        "appropriate map-switch table from your XDF instead of the native KFZWOP.",
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        }

        ConfigurationCard(
            kfzwopMapName = kfzwopPair?.first?.tableName,
            onSelectKfzwop = { showKfzwopPicker = true },
            editedXAxis = editedXAxis,
            onXAxisChanged = { newData -> editedXAxis = newData },
            editedYAxis = editedYAxis,
            onYAxisChanged = { newData -> editedYAxis = newData },
            extrapolatedCount = rescaleResult?.extrapolatedCount ?: 0,
            totalCells = rescaleResult?.totalCells ?: 0,
            syncYAxis = kfmiopSyncYAxis,
            onApplySyncYAxis = { syncAxis -> editedYAxis = arrayOf(syncAxis) },
            syncXAxis = kfmiopSyncXAxis,
            // Bug #15: on MED17, KFZWOP sits on the 12-point SRLOPUW axis ~18
            // maps share — stretching it to KFMIOP's 14-point max broke those
            // maps, so a size mismatch shows KFMIOP's axis as a read-only
            // reference there. Same-size axes are copied directly (ME7 551M
            // shared storage); other platforms keep the stretch unchanged.
            stretchLoadAxis = !isMed17,
            // #281: a legacy-read KP KFMIOP has axes MxT cannot read reliably (#138); refuse applying them, as KFZW does.
            syncRefusal = if (kfmiopPair?.first?.kpAddressNote == true) {
                "Not applied: MxT reads this KP's KFMIOP only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
            } else null,
            onApplySyncXAxis = { syncAxis ->
                val native = inputKfzwop?.xAxis
                if (native == null || syncAxis.size == native.size) {
                    editedXAxis = arrayOf(syncAxis.copyOf())
                } else if (!isMed17) {
                    editedXAxis = arrayOf(domain.math.RescaleAxis.rescaleAxis(native, syncAxis.last()))
                }
            }
        )

        ComparisonArea(
            modifier = Modifier.weight(1f),
            selectedTab = selectedTab,
            onTabSelected = { selectedTab = it },
            editedInputMap = editedInputMap,
            onInputMapChanged = { editedInputMap = it },
            originalKfzwop = kfzwopPair?.second,
            outputKfzwop = outputKfzwop
        )

        WriteToBinarySection(
            binLoaded = binLoaded,
            binFileName = if (binLoaded) binFile.name else null,
            kfzwopMapConfigured = kfzwopMapConfigured,
            kfzwopMapName = kfzwopPair?.first?.tableName,
            canWrite = canWrite,
            writeTarget = writeTarget,
            sourceAxesUnusable = sourceAxesUnusable,
            writeStatus = writeStatus,
            onWriteClick = { showWriteConfirmation = true }
        )
    }
}

@Composable
private fun ConfigurationCard(
    kfzwopMapName: String?,
    onSelectKfzwop: () -> Unit,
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
            Text(
                text = "Rescale optimal ignition timing for new load and RPM axes",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            MapSelectorRow(
                label = "KFZWOP:",
                mapName = kfzwopMapName,
                onSelectMap = onSelectKfzwop
            )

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
            // Sync banners from KFMIOP (Apply only when breakpoint counts
            // match — bug #15; see AxisSyncBanner).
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
    originalKfzwop: Map3d?,
    outputKfzwop: Map3d?
) {
    Column(modifier = modifier) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { onTabSelected(0) },
                text = { Text("KFZWOP (Input)") }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { onTabSelected(1) },
                text = { Text("KFZWOP (Comparison)") }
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
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            1 -> SideBySideTables(
                originalKfzwop = originalKfzwop,
                calculatedKfzwop = outputKfzwop,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            2 -> TimingCharts(
                originalMap = originalKfzwop,
                calculatedMap = outputKfzwop,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        }
    }
}

@Composable
private fun EditableInputSection(
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(vertical = 4.dp)
        ) {
            Text(
                text = "KFZWOP Values",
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
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = "KFZWOP (Original)",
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
                text = "KFZWOP (Calculated)",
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
                    Text(writeTarget.writeLabel("KFZWOP"))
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
