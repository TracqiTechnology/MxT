package ui.screens.logger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.logger.LoggerStatus
import data.project.Car
import data.project.revLabel
import domain.port.RecordingCoordinator
import ui.components.tq.Kicker
import ui.components.tq.TqButtonSize
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.components.tq.TqTab
import ui.components.tq.TqTabStrip
import ui.theme.TqTheme

internal const val CONNECTION_TAB = 0
internal const val VARIABLES_TAB = 1
internal const val LIVE_DATA_TAB = 2
internal const val CHART_TAB = 3

private val TAB_TITLES = listOf("Connection", "Variables", "Live Data", "Chart")
private val TAB_TAGS = listOf("connection", "variables", "live-data", "chart")

/**
 * The Logger's tabbed views: a strip that says where logs go and stops a running recording from any of them, the way
 * back to the page, the tabs and [content] for the chosen one.
 */
@Composable
internal fun LoggerFrame(
    state: LoggerUiState,
    vm: LoggerViewModel,
    watch: RecordingCoordinator.Watch?,
    recording: LoggerRecording,
    content: @Composable () -> Unit,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Column(Modifier.fillMaxSize()) {
        LoggerStrip(state, vm, watch, recording)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TqQuietLink("‹ Logger", onClick = vm::closeFrame, modifier = Modifier.testTag("logger-back"))
            TqTabStrip(Modifier.weight(1f)) {
                TAB_TITLES.forEachIndexed { index, title ->
                    TqTab(
                        label = title,
                        selected = state.selectedTab == index,
                        onClick = { vm.selectTab(index) },
                        modifier = Modifier.testTag("logger-tab-${TAB_TAGS[index]}"),
                    )
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val message = state.statusMessage.takeIf { it.isNotEmpty() }?.let { " — $it" }.orEmpty()
            Text("${state.loggerStatus.name}$message", style = type.bodySmall, color = colors.text2, modifier = Modifier.weight(1f))
            if (state.devMode) DevModeNote()
            state.currentSession?.let {
                Text("${LoggerChannels.grouped(it.sampleCount)} samples", style = type.bodySmall, color = colors.text3)
            }
        }
        Column(Modifier.fillMaxWidth().weight(1f)) { content() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LoggerStrip(
    state: LoggerUiState,
    vm: LoggerViewModel,
    watch: RecordingCoordinator.Watch?,
    recording: LoggerRecording,
) {
    val logging = state.loggerStatus == LoggerStatus.LOGGING
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        state.openCar?.let { StripDestination(it, recording.target) }
        RecordingState(state.loggerStatus, recording.save, onRetry = { watch?.retry() })
        if (logging) {
            RecordingCounts(state)
            TqPrimaryButton("Stop", onClick = vm::stopLogging, modifier = Modifier.testTag("logger-strip-stop"), size = TqButtonSize.SMALL)
        }
    }
}

@Composable
private fun StripDestination(car: Car, recordingTarget: Int?) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val destination = rememberLogDestination(car, recordingTarget)
    val revision = destination.revision
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Kicker("Logs go to")
        when {
            destination.unassigned -> Text("${car.name} (no BIN yet)", style = type.bodyMedium, color = colors.text)
            revision == null -> Text("No revision on the car", style = type.bodyMedium, color = colors.amber)
            else -> {
                Text(revLabel(revision.number), style = type.titleMedium, color = colors.lime)
                Text(
                    revision.name + if (revision.onTheCar) " · On the car" else "",
                    style = type.bodyMedium, color = colors.text2,
                )
            }
        }
    }
}

/** Shown while Ctrl+Shift+D replays the example logs. */
@Composable
internal fun DevModeNote() {
    Text("DEV MODE — Ctrl+Shift+D to stop", style = TqTheme.typography.labelSmall, color = TqTheme.colors.amber)
}
