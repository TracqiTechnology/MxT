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
import ui.components.tq.TqSegmented
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale

@Composable
internal fun ComparisonArea(
    modifier: Modifier = Modifier,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    map: String = "KFZW",
    onMapShown: ((switched: Boolean) -> Unit)? = null,
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    onMapPasted: ((Map3d) -> String?)? = null,
    originalKfzw: Map3d?,
    outputKfzw: Map3d?,
    toolLogs: ToolLogs? = null,
    knockOverlay: KfzwKnockOverlayResult? = null,
    knockCells: Int = knockOverlay?.affectedCellCount ?: 0,
    knockMarginFactor: Double = 1.0,
    onKnockMarginFactorChange: (Double) -> Unit = {},
    knockAppliedNote: String? = null,
    onApplyKnockRetard: () -> Unit = {}
) {
    val knockLabel = if (knockCells > 0) "Knock ($knockCells)" else "Knock"
    Column(modifier = modifier) {
        if (onMapShown != null) TimingMapSelector("KFZW", switched = map != "KFZW", onMapShown, "kfzw-map")
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { onTabSelected(0) },
                text = { Text("$map (Input)", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { onTabSelected(1) },
                text = { Text("$map (Comparison)", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = selectedTab == 2,
                onClick = { onTabSelected(2) },
                text = { Text("Charts", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = selectedTab == 3,
                onClick = { onTabSelected(3) },
                modifier = Modifier.testTag("kfzw-tab-knock-overlay"),
                text = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(knockLabel, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        StabilityBadge(StabilityLevel.BETA, compact = true)
                    }
                }
            )
        }

        when (selectedTab) {
            0 -> EditableInputSection(
                editedInputMap = editedInputMap,
                onInputMapChanged = onInputMapChanged,
                onMapPasted = onMapPasted,
                map = map,
                knockOverlay = knockOverlay,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            1 -> SideBySideTables(
                originalKfzw = originalKfzw,
                calculatedKfzw = outputKfzw,
                map = map,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            2 -> Column(modifier = Modifier.fillMaxWidth().weight(1f)) {
                TimingCharts(
                    originalMap = originalKfzw,
                    calculatedMap = outputKfzw,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
            3 -> KnockOverlaySection(
                toolLogs = toolLogs,
                knockOverlay = knockOverlay,
                knockCells = knockCells,
                knockMarginFactor = knockMarginFactor,
                onKnockMarginFactorChange = onKnockMarginFactorChange,
                knockAppliedNote = knockAppliedNote,
                onApplyKnockRetard = onApplyKnockRetard,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        }
    }
}

/** Which of the two timing maps of a cam-switched ME7 the page shows: [name] or the one for the switched cam. */
@Composable
internal fun TimingMapSelector(name: String, switched: Boolean, onSelect: (Boolean) -> Unit, tag: String) {
    TqSegmented(
        options = listOf(false, true),
        selected = switched,
        onSelect = onSelect,
        label = { if (it) "${name}2 (cam switched)" else "$name (cam at rest)" },
        optionTag = { if (it) "$tag-switched" else "$tag-at-rest" }
    )
}

@Composable
internal fun KnockOverlaySection(
    toolLogs: ToolLogs?,
    knockOverlay: KfzwKnockOverlayResult?,
    knockCells: Int,
    knockMarginFactor: Double,
    onKnockMarginFactorChange: (Double) -> Unit,
    knockAppliedNote: String?,
    onApplyKnockRetard: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tq = TqTheme.colors
    Column(
        modifier = modifier.padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (toolLogs != null) {
                ToolLogsBar(logs = toolLogs, facts = null, modifier = Modifier.weight(1f))
            } else {
                Text(
                    "Open a car project with ME7/MED17 logs to project knock retard onto KFZW.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }
            FilterChip(
                selected = knockMarginFactor <= 1.05,
                onClick = { onKnockMarginFactorChange(1.0) },
                label = { Text("1.0× KR", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.testTag("kfzw-knock-margin-1x")
            )
            FilterChip(
                selected = knockMarginFactor > 1.05,
                onClick = { onKnockMarginFactorChange(1.25) },
                label = { Text("1.25× Safe", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.testTag("kfzw-knock-margin-125x")
            )
            Button(
                onClick = onApplyKnockRetard,
                enabled = knockCells > 0,
                modifier = Modifier.testTag("kfzw-apply-knock-retard")
            ) {
                Text("Apply Safe Knock Retard")
            }
        }


        if (knockAppliedNote != null) {
            Text(
                text = knockAppliedNote,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("kfzw-knock-applied-status")
            )
        }

        if (knockOverlay == null || knockOverlay.totalSamples == 0) {
            Text(
                "No knock-retard samples loaded yet. Import logs with dwkrz_0..5 / dwkrz_1..6 (ME7) or wkrv / wkrv_2..5 (MED17).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("kfzw-knock-empty")
            )
        } else {
            Text(
                String.format(
                    Locale.ROOT,
                    "Scanned %,d samples (≥40%% load) · %,d knock events · Peak KR %.2f° · %d affected cell(s) — Green = knock-free logged, Amber = 0.75–2.25° KR, Red = ≥3.0° KR",
                    knockOverlay.totalSamples,
                    knockOverlay.knockEventSamples,
                    knockOverlay.maxKrObservedDeg,
                    knockOverlay.affectedCellCount
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("kfzw-knock-summary")
            )
            if (knockOverlay.samplesWithoutCam > 0) {
                Text(
                    "No fnwue in ${if (knockOverlay.samplesWithoutCam == knockOverlay.totalSamples) "the logs" else "some logs"}: their knock counts for KFZW and KFZW2.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("kfzw-knock-no-cam")
                )
            }
            Box(modifier = Modifier.fillMaxSize()) {
                MapTable(
                    map = knockOverlay.toMaxKrMap3d(),
                    editable = false,
                    testTagPrefix = "kfzw-knock-grid",
                    cellColorProvider = { r, c ->
                        val cell = knockOverlay.cells.getOrNull(r)?.getOrNull(c)
                        when {
                            cell == null || cell.sampleCount == 0 -> null
                            cell.maxKrDeg >= 3.0 -> tq.coral.copy(alpha = 0.35f)
                            cell.maxKrDeg >= KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG -> tq.amber.copy(alpha = 0.30f)
                            else -> tq.lime.copy(alpha = 0.14f)
                        }
                    }
                )
            }
        }
    }
}

@Composable
internal fun EditableInputSection(
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    onMapPasted: ((Map3d) -> String?)? = null,
    map: String = "KFZW",
    knockOverlay: KfzwKnockOverlayResult? = null,
    modifier: Modifier = Modifier
) {
    val tq = TqTheme.colors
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
                    testTagPrefix = "kfzw-input",
                    cellColorProvider = if (knockOverlay != null && knockOverlay.affectedCellCount > 0) {
                        { r, c ->
                            val kr = knockOverlay.cells.getOrNull(r)?.getOrNull(c)?.maxKrDeg ?: 0.0
                            when {
                                kr >= 3.0 -> tq.coral.copy(alpha = 0.30f)
                                kr >= KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG -> tq.amber.copy(alpha = 0.24f)
                                else -> null
                            }
                        }
                    } else null
                )
            }
        } else {
            Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun SideBySideTables(
    originalKfzw: Map3d?,
    calculatedKfzw: Map3d?,
    map: String = "KFZW",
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
                text = "$map (Calculated)",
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
internal fun WriteToBinarySection(
    binLoaded: Boolean,
    binFileName: String?,
    kfzwMapConfigured: Boolean,
    kfzwMapName: String?,
    kfmiopMapConfigured: Boolean,
    kfmiopMapName: String?,
    canWrite: Boolean,
    writtenMaps: String = "KFZW",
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
                    Text(writeTarget.writeLabel(writtenMaps))
                }

                Spacer(modifier = Modifier.width(12.dp))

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
internal fun PrerequisiteRow(label: String, detail: String, met: Boolean) {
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
