package ui.screens.torquetiming

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.model.kfzw.KfzwKnockOverlay
import ui.components.MapTable
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.theme.TqTheme
import java.util.Locale

/**
 * Knock pill view (`s4-Torque_Timing-Knock`, `rs3-Torque_Timing-Knock`):
 * leads with [ToolLogsBar] for `LogTool.KFZW` and displays logged knock retard (`° crank`)
 * over `rpm × load`, leaving margin (`1.0×`/`1.25×`), DS1 switch picker, and commit button
 * in the pinned `WriteBand`.
 */
@Composable
internal fun TorqueTimingKnockView(
    state: TorqueTimingUiState,
    toolLogs: ui.screens.logs.ToolLogs?,
    onOpenSetup: () -> Unit,
) {
    val colors = TqTheme.colors
    val zw = state.kfzwState
    val overlay = zw.knockOverlay ?: zw.ds1KnockOverlays.values.firstOrNull()

    Column(
        modifier = Modifier.fillMaxWidth().testTag("torque-timing-knock-view"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (toolLogs != null) {
            ui.screens.logs.ToolLogsBar(
                logs = toolLogs,
                facts = null,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Plate(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Kicker("Knock retard in the logs · ° crank")
                    if (overlay != null && overlay.totalSamples > 0) {
                        Text(
                            text = String.format(
                                Locale.ROOT,
                                "%d cells · up to %.2f°",
                                overlay.affectedCellCount,
                                overlay.maxKrObservedDeg,
                            ),
                            style = TqTheme.typography.monoNumbers,
                            color = colors.text2,
                            modifier = Modifier.testTag("kfzw-knock-summary"),
                        )
                    }
                }

                state.knockSummary.note?.let { note ->
                    Text(
                        text = note,
                        style = TqTheme.typography.bodySmall,
                        color = colors.warn,
                        modifier = Modifier.testTag("kfzw-knock-no-cam"),
                    )
                }

                val missingKfzw = !zw.kfzwMapConfigured && !zw.useMultiSwitchMode
                val hasNoLogsAtAll = toolLogs != null && toolLogs.available.values.all { it.isEmpty() }
                val hasNoSelectedLogs = toolLogs != null && !hasNoLogsAtAll && toolLogs.logs.isEmpty()

                when {
                    missingKfzw -> MissingMapEmptyState(mapLabel = "KFZW", onOpenSetup = onOpenSetup)
                    hasNoLogsAtAll -> KnockEmptyState("No logs yet")
                    hasNoSelectedLogs -> KnockEmptyState("No logs selected")
                    toolLogs == null -> KnockEmptyState("No logs yet")
                    // Still being read: neither a grid nor a verdict on the logs yet.
                    !zw.knockIsRead -> Box(Modifier.heightIn(min = 220.dp))
                    overlay == null || overlay.totalSamples == 0 -> KnockEmptyState("No knock retard in these logs")
                    else -> Box(modifier = Modifier.fillMaxWidth().heightIn(min = 360.dp)) {
                        MapTable(
                            map = overlay.toMaxKrMap3d(),
                            editable = false,
                            testTagPrefix = "kfzw-knock-grid",
                            cellColorProvider = { r, c ->
                                val cell = overlay.cells.getOrNull(r)?.getOrNull(c)
                                when {
                                    cell == null || cell.sampleCount == 0 -> null
                                    cell.maxKrDeg >= 3.0 -> colors.bad.copy(alpha = 0.35f)
                                    cell.maxKrDeg >= KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG -> colors.warn.copy(alpha = 0.28f)
                                    else -> colors.ok.copy(alpha = 0.14f)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KnockEmptyState(message: String) {
    val colors = TqTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 220.dp)
            .padding(24.dp)
            .testTag("kfzw-knock-empty"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = message,
            style = TqTheme.typography.titleMedium,
            color = colors.text2,
        )
    }
}
