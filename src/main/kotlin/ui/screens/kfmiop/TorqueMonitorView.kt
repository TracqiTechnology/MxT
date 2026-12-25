package ui.screens.kfmiop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import domain.model.me7.MonitorMap
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay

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
