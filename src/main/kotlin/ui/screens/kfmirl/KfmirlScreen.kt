package ui.screens.kfmirl

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberKfmirlViewModel
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.SharedWorkspaceValue
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.BoundedWriteStatusLine
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.SharedAxisConfirmationText
import ui.components.TimingCharts
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.navigation.CalibrationTab
import java.util.Locale

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * KFMIRL / KFLMIRL inverse torque-to-load screen.
 *
 * Pure declarative Compose view backed by [KfmirlViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests). Contains zero direct calls to `BinParser`,
 * `BinWriter`, `KfmiopPreferences`, `KfmirlPreferences`, `SharedAxisPreferences`,
 * `BinFilePreferences`, or `EcuPlatformPreference`.
 */
@Composable
fun KfmirlScreen(
    viewModel: KfmirlViewModel? = null
) {
    val vm = viewModel ?: rememberKfmirlViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    var showKfmiopPicker by remember { mutableStateOf(false) }
    var showKfmirlPicker by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(0) }

    val writeStatus = state.writeOutcome.toWriteStatus()
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    // Dialogs
    if (showKfmiopPicker) {
        MapPickerDialog(
            title = "Select ${state.kfmiopLabel} Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfmiopPair?.first,
            onSelected = { vm.selectKfmiopMap(it) },
            onDismiss = { showKfmiopPicker = false },
            initialFilter = CalibrationTab.KFMIOP.label
        )
    }

    if (showKfmirlPicker) {
        MapPickerDialog(
            title = "Select ${state.kfmirlLabel} Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfmirlPair?.first,
            onSelected = { vm.selectKfmirlMap(it) },
            onDismiss = { showKfmirlPicker = false },
            initialFilter = CalibrationTab.KFMIRL.label
        )
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = {
                SharedAxisConfirmationText(
                    baseText = pending.baseText,
                    impacts = pending.plan.impacts,
                    listedMapsResampled = pending.plan.listedMapsResampled,
                    listEntries = pending.plan.listEntries
                )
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

    // Main layout: Configure -> Compare -> Write
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsAndComparison(
            modifier = Modifier.weight(1f),
            settings = {
                if (!state.kfmiopIsScalar && state.calculatedKfmiopResult != SharedWorkspaceValue.Empty) {
                    val calculatedResult = state.calculatedKfmiopResult
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                when (calculatedResult) {
                                    is SharedWorkspaceValue.Dropped ->
                                        "The calculated ${state.kfmiopLabel} result was discarded: ${calculatedResult.reason}."
                                    else ->
                                        state.workspaceStatus
                                            ?: "A calculated ${state.kfmiopLabel} result is available from the ${state.kfmiopLabel} tab."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("kfmirl-workspace-status")
                            )
                            if (calculatedResult is SharedWorkspaceValue.Available) {
                                TextButton(
                                    modifier = Modifier.testTag("kfmirl-use-kfmiop"),
                                    onClick = { vm.useCalculatedKfmiop() }
                                ) {
                                    Text("Use in ${state.kfmirlLabel}")
                                }
                            }
                        }
                    }
                }

                if (state.kfmiopIsScalar) {
                    ScalarRescaleConfigCard(
                        kfmiopLabel = state.kfmiopLabel,
                        kfmirlLabel = state.kfmirlLabel,
                        currentMaxLoad = state.kfmiopScalarValue,
                        targetMaxLoad = state.targetMaxLoad,
                        onTargetMaxLoadChange = { vm.updateTargetMaxLoad(it) },
                        scaleLoadZValues = state.scaleLoadZValues,
                        onScaleLoadZValuesChange = { vm.setScaleLoadZValues(it) }
                    )
                } else {
                    ConfigurationCard(
                        kfmiopLabel = state.kfmiopLabel,
                        kfmirlLabel = state.kfmirlLabel,
                        kfmiopMapName = state.kfmiopMapName,
                        kfmirlMapName = state.kfmirlMapName,
                        onSelectKfmiop = { showKfmiopPicker = true },
                        onSelectKfmirl = { showKfmirlPicker = true },
                        editedXAxis = state.editedXAxis,
                        onXAxisChanged = { vm.updateXAxis(it) },
                        editedYAxis = state.editedYAxis,
                        onYAxisChanged = { vm.updateYAxis(it) },
                        extrapolatedCount = state.extrapolatedCount,
                        totalCells = state.totalCells,
                        syncYAxis = state.kfmiopSyncYAxis,
                        onApplySyncYAxis = { vm.applySyncYAxis(it) }
                    )
                }
            },
            comparison = {
                ComparisonArea(
                    kfmiopLabel = state.kfmiopLabel,
                    kfmirlLabel = state.kfmirlLabel,
                    modifier = Modifier.fillMaxSize(),
                    selectedTab = selectedTab,
                    onTabSelected = { selectedTab = it },
                    editedInputMap = state.editedInputMap,
                    onInputMapChanged = { vm.updateInputMap(it) },
                    originalKfmirl = state.originalKfmirl,
                    outputKfmirl = state.finalOutputKfmirl
                )
            }
        )

        WriteToBinarySection(
            kfmiopLabel = state.kfmiopLabel,
            kfmirlLabel = state.kfmirlLabel,
            binLoaded = state.binLoaded,
            binFileName = state.binFileName,
            kfmiopMapConfigured = state.kfmiopMapConfigured,
            kfmiopMapName = state.kfmiopMapName,
            kfmirlMapConfigured = state.kfmirlMapConfigured,
            kfmirlMapName = state.kfmirlMapName,
            canWrite = state.canWrite,
            writeTarget = writeTarget,
            writeStatus = state.writeRefusal?.let { BinWriteStatus.Error(it) } ?: writeStatus,
            refused = state.writeRefusal != null,
            onWriteClick = { vm.requestWrite(writeTarget) }
        )
    }
}

private val COMPARISON_MIN_HEIGHT = 480.dp

@Composable
private fun SettingsAndComparison(
    modifier: Modifier,
    settings: @Composable ColumnScope.() -> Unit,
    comparison: @Composable () -> Unit
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val viewport = constraints.maxHeight
        val scroll = rememberScrollState()
        Layout(
            contents = listOf(
                { Column(verticalArrangement = Arrangement.spacedBy(12.dp), content = settings) },
                comparison
            ),
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll)
        ) { (settingsContent, comparisonContent), constraints ->
            val top = settingsContent.single().measure(constraints.copy(minHeight = 0))
            val gap = 12.dp.roundToPx()
            val height = maxOf(COMPARISON_MIN_HEIGHT.roundToPx(), viewport - top.height - gap)
            val bottom = comparisonContent.single().measure(Constraints.fixed(constraints.maxWidth, height))
            layout(constraints.maxWidth, top.height + gap + height) {
                top.place(0, 0)
                bottom.place(0, top.height + gap)
            }
        }
        if (scroll.maxValue > 0 && scroll.maxValue < Int.MAX_VALUE) {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scroll),
                modifier = Modifier.align(Alignment.CenterEnd).offset(x = 12.dp).fillMaxHeight(),
                style = LocalScrollbarStyle.current.copy(
                    unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    hoverColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            )
        }
    }
}

@Composable
private fun ScalarRescaleConfigCard(
    kfmiopLabel: String = "KFMIOP",
    kfmirlLabel: String = "KFMIRL",
    currentMaxLoad: Double,
    targetMaxLoad: String,
    onTargetMaxLoadChange: (String) -> Unit,
    scaleLoadZValues: Boolean = false,
    onScaleLoadZValuesChange: (Boolean) -> Unit = {}
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "$kfmirlLabel — Rescale Load Axis",
                style = MaterialTheme.typography.titleMedium
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("$kfmiopLabel Value (current):", style = MaterialTheme.typography.bodySmall)
                Text(
                    "%.2f%%".format(Locale.ROOT, currentMaxLoad),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.weight(1f))

                Text("Target Max Load:", style = MaterialTheme.typography.bodySmall)
                ParameterField(
                    value = targetMaxLoad,
                    onValueChange = onTargetMaxLoadChange,
                    label = "%",
                    tooltip = "Target max load for $kfmirlLabel axis rescale. " +
                        "Defaults to the $kfmiopLabel scalar. Increase for higher-power builds.",
                    readOnly = false,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(130.dp)
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = scaleLoadZValues,
                    onCheckedChange = onScaleLoadZValuesChange,
                    modifier = Modifier.testTag("kfmirl-scalar-scale-z")
                )
                Text(
                    text = "Scale Load Z-values (preserve 0–100% normalized torque X-axis)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ConfigurationCard(
    kfmiopLabel: String = "KFMIOP",
    kfmirlLabel: String = "KFMIRL",
    kfmiopMapName: String?,
    kfmirlMapName: String?,
    onSelectKfmiop: () -> Unit,
    onSelectKfmirl: () -> Unit,
    editedXAxis: Array<Array<Double>>,
    onXAxisChanged: (Array<Array<Double>>) -> Unit,
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    extrapolatedCount: Int = 0,
    totalCells: Int = 0,
    syncYAxis: Array<Double>? = null,
    onApplySyncYAxis: (Array<Double>) -> Unit = {}
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "$kfmirlLabel Calculator",
                style = MaterialTheme.typography.titleMedium
            )

            MapSelectorRow(
                label = "$kfmiopLabel (Input):",
                mapName = kfmiopMapName,
                onSelectMap = onSelectKfmiop
            )

            MapSelectorRow(
                label = "$kfmirlLabel (Target):",
                mapName = kfmirlMapName,
                onSelectMap = onSelectKfmirl
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            if (editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = "$kfmiopLabel Load Axis (Editable)",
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
                    testTagPrefix = "kfmirl-input-x"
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
                        text = "$kfmirlLabel RPM Axis (Editable)",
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
                    testTagPrefix = "kfmirl-output-y"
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

            if (syncYAxis != null && syncYAxis.isNotEmpty() &&
                editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty() &&
                !syncYAxis.contentEquals(editedYAxis[0])
            ) {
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
                        Text(
                            text = "$kfmiopLabel RPM axis was edited.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { onApplySyncYAxis(syncYAxis) }) {
                            Text("Apply to $kfmirlLabel")
                        }
                    }
                }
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
    kfmiopLabel: String = "KFMIOP",
    kfmirlLabel: String = "KFMIRL",
    modifier: Modifier = Modifier,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    originalKfmirl: Map3d?,
    outputKfmirl: Map3d?
) {
    Column(modifier = modifier) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { onTabSelected(0) },
                text = { Text("$kfmiopLabel (Input)") }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { onTabSelected(1) },
                text = { Text("$kfmirlLabel (Comparison)") }
            )
            Tab(
                selected = selectedTab == 2,
                onClick = { onTabSelected(2) },
                text = { Text("Charts") }
            )
        }

        when (selectedTab) {
            0 -> EditableInputSection(
                kfmiopLabel = kfmiopLabel,
                editedInputMap = editedInputMap,
                onInputMapChanged = onInputMapChanged,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            1 -> SideBySideTables(
                kfmirlLabel = kfmirlLabel,
                originalKfmirl = originalKfmirl,
                calculatedKfmirl = outputKfmirl,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            2 -> TimingCharts(
                originalMap = originalKfmirl,
                calculatedMap = outputKfmirl,
                modifier = Modifier.fillMaxWidth().weight(1f),
                heatmapTitle = "Load Delta (Original − Calculated)",
                sliceTitle = "Load vs RPM at Selected Torques",
                sliceYLabel = "Load (%)",
                contourTitle = "Load Contours"
            )
        }
    }
}

@Composable
private fun EditableInputSection(
    kfmiopLabel: String = "KFMIOP",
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
                text = "$kfmiopLabel Values",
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
                    testTagPrefix = "kfmirl-input"
                )
            }
        } else {
            Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SideBySideTables(
    kfmirlLabel: String = "KFMIRL",
    originalKfmirl: Map3d?,
    calculatedKfmirl: Map3d?,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                Text(
                    text = "$kfmirlLabel (Original)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
                if (originalKfmirl != null) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        MapTable(
                            map = originalKfmirl,
                            editable = false,
                            testTagPrefix = "kfmirl-original"
                        )
                    }
                } else {
                    Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
                }
            }

            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                Text(
                    text = "$kfmirlLabel (Calculated)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
                if (calculatedKfmirl != null) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        MapTable(
                            map = calculatedKfmirl,
                            editable = false,
                            testTagPrefix = "kfmirl-calculated"
                        )
                    }
                } else {
                    Text("No data", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun WriteToBinarySection(
    kfmiopLabel: String = "KFMIOP",
    kfmirlLabel: String = "KFMIRL",
    binLoaded: Boolean,
    binFileName: String?,
    kfmiopMapConfigured: Boolean,
    kfmiopMapName: String?,
    kfmirlMapConfigured: Boolean,
    kfmirlMapName: String?,
    canWrite: Boolean,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    refused: Boolean,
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
                label = "$kfmiopLabel map",
                detail = if (kfmiopMapConfigured) kfmiopMapName!! else "Not configured",
                met = kfmiopMapConfigured
            )

            PrerequisiteRow(
                label = "$kfmirlLabel map",
                detail = if (kfmirlMapConfigured) kfmirlMapName!! else "Not configured",
                met = kfmirlMapConfigured
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable,
                    modifier = Modifier.testTag("kfmirl-write-button")
                ) {
                    Text(writeTarget.writeLabel(kfmirlLabel))
                }

                Spacer(modifier = Modifier.width(12.dp))

                BoundedWriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("kfmirl-write-status")
                )
            }

            WriteTargetNote(writeTarget)

            if (!canWrite && !refused) {
                val message = when {
                    !binLoaded && !kfmiopMapConfigured && !kfmirlMapConfigured ->
                        "Load a BIN file and select both $kfmiopLabel and $kfmirlLabel map definitions."
                    !binLoaded -> "Load a BIN file to write."
                    !kfmiopMapConfigured && !kfmirlMapConfigured ->
                        "Select both $kfmiopLabel and $kfmirlLabel map definitions above."
                    !kfmiopMapConfigured -> "Select the $kfmiopLabel map definition above."
                    !kfmirlMapConfigured -> "Select the $kfmirlLabel map definition above."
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
