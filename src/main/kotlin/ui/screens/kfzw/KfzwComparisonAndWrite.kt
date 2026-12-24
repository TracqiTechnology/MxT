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
import ui.components.BoundedWriteStatusLine
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.OriginalAndCalculated
import ui.components.ParameterField
import ui.components.SettingsAndComparison
import ui.components.SharedAxisConfirmationText
import ui.components.StabilityBadge
import ui.components.TimingCharts
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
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
    onEdited: (Map3d) -> Unit,
    onReset: (() -> Unit)?,
    onMapPasted: ((Map3d) -> String?)? = null,
    originalKfzw: Map3d?,
    outputKfzw: Map3d?,
    toolLogs: ToolLogs? = null,
    knockOverlay: KfzwKnockOverlayResult? = null,
    knockCells: Int = knockOverlay?.affectedCellCount ?: 0,
    knockMarginFactor: Double = 1.0,
    onKnockMarginFactorChange: (Double) -> Unit = {},
    knockAppliedNote: String? = null,
    /** Null while there is nothing to take out, or the logs are being read. */
    onApplyKnockRetard: (() -> Unit)? = null
) {
    val tq = TqTheme.colors
    val knockLabel = if (knockCells > 0) "Knock ($knockCells)" else "Knock"
    Column(modifier = modifier) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { onTabSelected(0) },
                text = { Text("Tables", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { onTabSelected(1) },
                text = { Text("Charts", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = selectedTab == 2,
                onClick = { onTabSelected(2) },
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
            0 -> OriginalAndCalculated(
                name = map,
                original = originalKfzw,
                calculated = outputKfzw,
                onEdited = onEdited,
                onReset = onReset,
                tag = "kfzw",
                onMapPasted = onMapPasted,
                cellColorProvider = knockOverlay?.takeIf { it.affectedCellCount > 0 }?.let { overlay ->
                    { r, c ->
                        val kr = overlay.cells.getOrNull(r)?.getOrNull(c)?.maxKrDeg ?: 0.0
                        when {
                            kr >= 3.0 -> tq.coral.copy(alpha = 0.30f)
                            kr >= KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG -> tq.amber.copy(alpha = 0.24f)
                            else -> null
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            1 -> Column(modifier = Modifier.fillMaxWidth().weight(1f)) {
                TimingCharts(
                    originalMap = originalKfzw,
                    calculatedMap = outputKfzw,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
            2 -> KnockOverlaySection(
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

@Composable
internal fun KnockOverlaySection(
    toolLogs: ToolLogs?,
    knockOverlay: KfzwKnockOverlayResult?,
    knockCells: Int,
    knockMarginFactor: Double,
    onKnockMarginFactorChange: (Double) -> Unit,
    knockAppliedNote: String?,
    onApplyKnockRetard: (() -> Unit)?,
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
                onClick = { onApplyKnockRetard?.invoke() },
                enabled = onApplyKnockRetard != null,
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
internal fun WriteToBinarySection(
    binLoaded: Boolean,
    binFileName: String?,
    kfzwMapConfigured: Boolean,
    kfzwMapName: String?,
    kfmiopMapConfigured: Boolean,
    kfmiopMapName: String?,
    writeTarget: WriteTarget,
    writes: @Composable () -> Unit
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

            Prerequisites(
                Prerequisite("BIN file", if (binLoaded) binFileName!! else "Not loaded", binLoaded),
                Prerequisite("KFZW map", if (kfzwMapConfigured) kfzwMapName!! else "Not configured", kfzwMapConfigured),
                Prerequisite("KFMIOP map", if (kfmiopMapConfigured) kfmiopMapName!! else "Not configured", kfmiopMapConfigured)
            )

            Spacer(modifier = Modifier.height(12.dp))

            writes()
            WriteTargetNote(writeTarget, topPadding = 0.dp, maxLines = 1)
        }
    }
}

/** One of the page's write buttons: what came of the write beside it, and under it what is missing while it is off. */
@Composable
internal fun TimingWriteButton(label: String, onClick: () -> Unit, writeTarget: WriteTarget, offReason: String?, status: BinWriteStatus, tag: String) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick, Modifier.testTag("$tag-button"), enabled = offReason == null && writeTarget.isWritable) { Text(label) }
            // The table above keeps its first rows in a 1100x800 window, however long the reason is.
            BoundedWriteStatusLine(status, Modifier.testTag("$tag-status"), maxHeight = if (writeTarget.isWritable) 80.dp else 40.dp)
        }
        if (offReason != null) Text(
            offReason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("$tag-off")
        )
    }
}

/** What a write needs and what is there for it. */
internal class Prerequisite(val label: String, val detail: String, val met: Boolean)

/** The [items] side by side: the timing page keeps its height for the tables. */
@Composable
internal fun Prerequisites(vararg items: Prerequisite) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        for (item in items) Box(Modifier.weight(1f)) { PrerequisiteRow(item.label, item.detail, item.met) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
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
            style = MaterialTheme.typography.bodyMedium
        )

        Spacer(modifier = Modifier.width(8.dp))

        // One line: a name that wraps takes the table's first row out of a 1024x768 window. The tooltip has all of it.
        TooltipBox(
            positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
            tooltip = { PlainTooltip { Text(detail) } },
            state = rememberTooltipState()
        ) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
