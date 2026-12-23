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
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale

// ============================================================================
// Shared Composables
// ============================================================================

@Composable
internal fun SwitchMapConfigCard(
    switchMaps: List<Pair<Int, Pair<TableDefinition, Map3d>?>>,
    discoveredDs1Maps: List<TableDefinition> = emptyList(),
    isDs1MapSwitch: Boolean = false,
    onDiscoverAllDs1: () -> Unit = {},
    activeSwitchIndex: Int,
    dropdownExpanded: Boolean,
    onDropdownExpandedChange: (Boolean) -> Unit,
    onActiveSwitchIndexChange: (Int) -> Unit,
    onAddMap: () -> Unit,
    onRemoveMap: (Int) -> Unit,
    kfmiopScalarValue: Double,
    targetMaxLoad: String,
    onTargetMaxLoadChange: (String) -> Unit,
    editedXAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onXAxisChanged: (Array<Array<Double>>) -> Unit = {},
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    syncXAxis: Array<Double>? = null,
    syncYAxis: Array<Double>? = null,
    onApplySyncXAxis: (Array<Double>) -> Unit = {},
    onApplySyncYAxis: (Array<Double>) -> Unit = {},
    upwardExtrapolationWarning: String? = null,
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

            // Add & Auto-Discover buttons
            val resolvedCount = switchMaps.count { it.second != null }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 4.dp)
            ) {
                OutlinedButton(onClick = onAddMap) {
                    Text("+ Add Switch Map")
                }
                if (discoveredDs1Maps.isNotEmpty() && discoveredDs1Maps.size > resolvedCount) {
                    OutlinedButton(
                        onClick = onDiscoverAllDs1,
                        modifier = Modifier.testTag("kfzw-switch-discover-all")
                    ) {
                        Text("Load All DS1 Switch Maps (${discoveredDs1Maps.size})")
                    }
                }
                if (discoveredDs1Maps.isNotEmpty()) {
                    Text(
                        text = "$resolvedCount of ${discoveredDs1Maps.size} DS1 switch maps active",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("kfzw-switch-coverage-note")
                    )
                }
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
                    "%.2f%%".format(Locale.ROOT, kfmiopScalarValue),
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
                    modifier = Modifier.width(130.dp).testTag("kfzw-switch-target-max-load")
                )

                OutlinedButton(onClick = onApplyToAll) {
                    Text("Apply to All")
                }
            }

            if (editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "KFZW Load Axis (Editable)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                MapAxis(
                    data = editedXAxis,
                    editable = true,
                    onDataChanged = onXAxisChanged,
                    testTagPrefix = "kfzw-switch-x"
                )
                AxisSyncBanner(
                    label = "KFMIOP load axis was recalculated.",
                    mapLabel = "KFZW",
                    syncAxis = syncXAxis,
                    editedAxis = editedXAxis,
                    onApply = onApplySyncXAxis,
                    testTagPrefix = "kfzw-switch-sync-x",
                    stretchWhenSizesDiffer = !isDs1MapSwitch
                )
            }
            if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "KFZW RPM Axis (Editable)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                MapAxis(
                    data = editedYAxis,
                    editable = true,
                    onDataChanged = onYAxisChanged,
                    testTagPrefix = "kfzw-switch-y"
                )
                AxisSyncBanner(
                    label = "KFMIOP RPM axis was edited.",
                    mapLabel = "KFZW",
                    syncAxis = syncYAxis,
                    editedAxis = editedYAxis,
                    onApply = onApplySyncYAxis,
                    testTagPrefix = "kfzw-switch-sync-y"
                )
            }
            if (upwardExtrapolationWarning != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth().testTag("kfzw-switch-upward-extrap-warning")
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = "Warning",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = upwardExtrapolationWarning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SwitchMapWriteSection(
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

@Composable
internal fun ScalarRescaleConfigCard(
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
                    tooltip = "Target max load for KFZW axis rescale. " +
                        "Defaults to the KFMIOP scalar. Increase for higher-power builds.",
                    readOnly = false,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(130.dp)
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
internal fun ConfigurationCard(
    kfzwMapName: String?,
    kfmiopMapName: String?,
    isDs1MapSwitch: Boolean = false,
    onSelectKfzw: () -> Unit,
    onSelectKfmiop: () -> Unit,
    editedXAxis: Array<Array<Double>>,
    onXAxisChanged: (Array<Array<Double>>) -> Unit,
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    pastAxisNotice: String? = null,
    upwardExtrapolationWarning: String? = null,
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
                        text = if (isDs1MapSwitch) "KFZW Load Axis (Editable)" else "KFMIOP Load Axis (Editable)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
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
            if (upwardExtrapolationWarning != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().testTag("kfzw-upward-extrap-warning")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "High ignition advance warning",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = upwardExtrapolationWarning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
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
                        syncAxis.joinToString(", ") { "%.2f".format(Locale.ROOT, it) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.testTag("$testTagPrefix-reference")
                )
            }
        }
    }
}

@Composable
internal fun MapSelectorRow(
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
