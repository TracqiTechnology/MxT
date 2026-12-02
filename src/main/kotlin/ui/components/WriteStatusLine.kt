package ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Shared result of a BIN write attempt, used by every screen that calls
 * [data.writer.BinWriter]. Unlike the former per-screen `WriteStatus` enums,
 * [Error] carries the writer's actual refusal reason so the UI can show it
 * (bug #15: "Write failed" with no reason).
 */
sealed interface BinWriteStatus {
    data object Idle : BinWriteStatus
    data object Success : BinWriteStatus
    data class Error(val reason: String) : BinWriteStatus
}

/**
 * Runs [block] (a BinWriter call) and converts the outcome into a
 * [BinWriteStatus]. The exception is still logged with its stack trace;
 * its message becomes the on-screen reason.
 */
inline fun binWriteStatusOf(block: () -> Unit): BinWriteStatus =
    try {
        block()
        BinWriteStatus.Success
    } catch (e: Exception) {
        e.printStackTrace()
        BinWriteStatus.Error(e.message ?: e.javaClass.simpleName)
    }

/**
 * Status line shown next to a Write button. Success keeps the familiar
 * check + "Written successfully"; an error renders the writer's real reason
 * inside a [SelectionContainer] so the text can be copied.
 */
@Composable
fun WriteStatusLine(
    status: BinWriteStatus,
    modifier: Modifier = Modifier,
    successText: String = "Written successfully"
) {
    AnimatedVisibility(visible = status != BinWriteStatus.Idle) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
            val isSuccess = status is BinWriteStatus.Success
            Icon(
                imageVector = if (isSuccess) Icons.Default.Check else Icons.Default.Warning,
                contentDescription = null,
                tint = if (isSuccess) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.error,
                // Beside the first line of a long reason, not floating halfway down it.
                modifier = Modifier.size(16.dp)
                    .align(if (isSuccess) Alignment.CenterVertically else Alignment.Top)
            )
            Spacer(modifier = Modifier.width(4.dp))
            when (status) {
                is BinWriteStatus.Error -> SelectionContainer {
                    Text(
                        text = "Write failed: ${status.reason}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                else -> Text(
                    text = successText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        }
    }
}
