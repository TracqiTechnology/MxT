package ui.screens.torquetiming

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.model.me7.MonitorMap
import ui.components.SideBySideTables
import ui.components.tq.Plate
import ui.components.tq.StatusKind
import ui.components.tq.TqSegmented
import ui.screens.kfzw.PageNotice

/**
 * Torque Monitor pill view (`KfmiopMonitor`): lets the tuner inspect and individually fix
 * `KFMI_UM`, `KFMIZUFIL`, `KFMIZUOF`, and `KFZW_UM` on an existing BIN.
 */
@Composable
internal fun TorqueTimingMonitorView(
    state: TorqueTimingUiState,
    onSelectMap: (MonitorMap) -> Unit,
    onOpenSetup: () -> Unit,
) {
    val tables = state.monitorTables
    val active = state.activeMonitorTable

    Plate(
        modifier = Modifier.fillMaxWidth().testTag("torque-timing-monitor-view"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
    ) {
        if (tables.isEmpty() || active == null) {
            MissingMapEmptyState(mapLabel = "Torque Monitor", onOpenSetup = onOpenSetup)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TqSegmented(
                    options = tables.map { it.map },
                    selected = active.map,
                    onSelect = onSelectMap,
                    label = { it.name },
                    optionTag = { "torque-monitor-${it.name}" },
                )
                PageNotice(
                    text = active.note ?: "${active.map.name} fits.",
                    tag = "torque-monitor-note",
                    kind = if (active.changedCells > 0) StatusKind.Bad else StatusKind.Ok,
                )
                SideBySideTables(
                    inputLabel = "${active.map.name} (Current)",
                    inputMap = active.current,
                    outputLabel = "${active.map.name} (Proposed)",
                    outputMap = active.proposed,
                    tag = "torque-monitor",
                    modifier = Modifier.fillMaxWidth().heightIn(min = 360.dp),
                )
            }
        }
    }
}
