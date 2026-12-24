package ui.screens.logger

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import data.project.revLabel
import di.rememberRecordingCoordinator
import domain.port.RecordingCoordinator
import kotlinx.coroutines.launch

@Composable
fun RecordingGuardDialog() {
    val coordinator = rememberRecordingCoordinator()
    val p by coordinator.pending.collectAsState()
    val error by coordinator.error.collectAsState()
    val scope = rememberCoroutineScope()
    val pending = p ?: return
    val revision = coordinator.active().firstNotNullOfOrNull { it.target.value }?.revision
    val where = revision?.let { revLabel(it) } ?: "its revision"
    val leaving = if (pending.reason == RecordingCoordinator.Reason.QUIT) "quitting" else "opening another car"
    AlertDialog(
        onDismissRequest = coordinator::keepRecording,
        title = { Text("A recording is running", modifier = Modifier.testTag("recording-guard")) },
        text = {
            Text(
                error?.let { "The recording was not saved to $where: $it. It is still in memory." }
                    ?: "Stop it and save it to $where before $leaving?",
                modifier = Modifier.testTag("recording-guard-text"),
            )
        },
        confirmButton = {
            if (error == null) {
                TextButton(onClick = { scope.launch { coordinator.stopAndSave(pending) } }, modifier = Modifier.testTag("recording-guard-stop")) {
                    Text("Stop and save")
                }
            } else {
                TextButton(onClick = { scope.launch { coordinator.leave(pending) } }, modifier = Modifier.testTag("recording-guard-leave")) {
                    Text("Leave without saving")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = coordinator::keepRecording, modifier = Modifier.testTag("recording-guard-keep")) { Text("Keep recording") }
        },
    )
}
