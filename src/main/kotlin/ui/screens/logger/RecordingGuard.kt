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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Stands between the user and anything that would end a recording: quitting the app and opening another car.
 * Stop and save writes the recording into its revision first; the connection of every logger is closed when
 * the app quits, so no ME7Logger.exe or serial port outlives it.
 */
object RecordingGuard {
    enum class Reason { QUIT, SWITCH }

    class Pending(val reason: Reason, val action: () -> Unit)

    internal val pending = MutableStateFlow<Pending?>(null)

    /** Why the last Stop and save did not complete; the dialog then offers to leave without saving. */
    internal val error = MutableStateFlow<String?>(null)

    /** Runs [action] now when nothing records, else asks first. */
    fun request(reason: Reason, action: () -> Unit) {
        if (LoggerRecorder.active().isEmpty()) {
            if (reason == Reason.QUIT) runBlocking { LoggerRecorder.disconnectAll() }
            action()
        } else {
            error.value = null
            pending.value = Pending(reason, action)
        }
    }

    internal suspend fun stopAndSave(p: Pending) {
        val failure = LoggerRecorder.stopAndSaveAll()
        if (failure != null) {
            error.value = failure
            return
        }
        leave(p)
    }

    internal suspend fun leave(p: Pending) {
        // A recording that was not saved stays in memory until the app is gone; the logger is closed either way.
        LoggerRecorder.disconnectAll()
        pending.value = null
        error.value = null
        p.action()
    }

    internal fun keepRecording() {
        pending.value = null
        error.value = null
    }
}

@Composable
fun RecordingGuardDialog() {
    val p by RecordingGuard.pending.collectAsState()
    val error by RecordingGuard.error.collectAsState()
    val scope = rememberCoroutineScope()
    val pending = p ?: return
    val revision = LoggerRecorder.active().firstNotNullOfOrNull { it.target.value }?.revision
    val where = revision?.let { "R$it" } ?: "its revision"
    val leaving = if (pending.reason == RecordingGuard.Reason.QUIT) "quitting" else "opening another car"
    AlertDialog(
        onDismissRequest = RecordingGuard::keepRecording,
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
                TextButton(onClick = { scope.launch { RecordingGuard.stopAndSave(pending) } }, modifier = Modifier.testTag("recording-guard-stop")) {
                    Text("Stop and save")
                }
            } else {
                TextButton(onClick = { scope.launch { RecordingGuard.leave(pending) } }, modifier = Modifier.testTag("recording-guard-leave")) {
                    Text("Leave without saving")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = RecordingGuard::keepRecording, modifier = Modifier.testTag("recording-guard-keep")) { Text("Keep recording") }
        },
    )
}
