package ui.screens.kfmiop

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import domain.model.me7.MonitorMap
import domain.model.me7.MonitorTable
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BoundedWriteStatusLine
import ui.components.SideBySideTables
import ui.components.isWritable
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.components.writeLabel
import ui.components.writeQuestion

/** Names the monitoring maps that do not fit the file. [page] starts the test tags. */
@Composable
internal fun MonitorWarning(page: String, off: List<MonitorTable>, onShow: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().testTag("$page-monitor-warning")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.size(18.dp))
            Text(
                "The torque monitor doesn't match this file: ${off.joinToString { it.map.name }}.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f).testTag("$page-monitor-warning-text")
            )
            TextButton(onClick = onShow, modifier = Modifier.testTag("$page-monitor-show")) { Text("Show") }
        }
    }
}

/** The monitoring maps, one at a time: the file's values beside the ones that fit, and a button for each. */
@Composable
internal fun MonitorView(
    page: String, tables: List<MonitorTable>, chosen: MonitorMap?, onChoose: (MonitorMap) -> Unit,
    outcomes: Map<MonitorMap, BinWriteOutcome>, writeTarget: WriteTarget, onWrite: (MonitorTable) -> Unit
) {
    var asked by remember { mutableStateOf<MonitorTable?>(null) }
    asked?.takeIf { it in tables }?.let { table ->
        AlertDialog(
            onDismissRequest = { asked = null },
            title = { Text(writeTarget.writeQuestion(table.definition.tableName)) },
            text = { Text("${table.changedCells} cell(s) change.") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        asked = null
                        onWrite(table)
                    }
                ) { Text("Yes") }
            },
            dismissButton = { TextButton(onClick = { asked = null }) { Text("No") } }
        )
    }
    val table = tables.firstOrNull { it.map == chosen } ?: tables.firstOrNull { it.changedCells > 0 } ?: tables.first()
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            if (tables.size > 1) TqSegmented(
                options = tables.map { it.map }, selected = table.map, onSelect = onChoose,
                label = { it.name }, optionTag = { "$page-monitor-${it.name}" }
            )
            Spacer(Modifier.weight(1f))
            TqOutlineButton(
                writeTarget.writeLabel(table.map.name), onClick = { asked = table },
                enabled = table.changedCells > 0 && writeTarget.isWritable, modifier = Modifier.testTag("$page-monitor-write")
            )
        }
        Text(
            table.note ?: "${table.map.name} fits.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("$page-monitor-note")
        )
        for (map in tables.map { it.map }) BoundedWriteStatusLine(
            status = outcomes[map].toWriteStatus(), modifier = Modifier.testTag("$page-monitor-status-${map.name}"), successText = "${map.name} written"
        )
        SideBySideTables(
            inputLabel = "${table.map.name} (Current)", inputMap = table.current,
            outputLabel = "${table.map.name} (Proposed)", outputMap = table.proposed,
            modifier = Modifier.fillMaxWidth().weight(1f), tag = "$page-monitor"
        )
    }
}

/** Takes a "written" away after a moment, as the pages do with their own. */
@Composable
internal fun ClearWrittenMonitors(outcomes: Map<MonitorMap, BinWriteOutcome>, clear: (MonitorMap) -> Unit) {
    for (map in MonitorMap.entries) {
        val outcome = outcomes[map]
        LaunchedEffect(map, outcome) {
            if (outcome is BinWriteOutcome.Success) {
                delay(3000)
                clear(map)
            }
        }
    }
}
