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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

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
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WriteStatusLine(
    status: BinWriteStatus,
    modifier: Modifier = Modifier,
    successText: String = "Written successfully",
    /** Lines an error may take before it ends in an ellipsis (its full text is then in a hover tooltip and stays copyable). */
    maxErrorLines: Int = Int.MAX_VALUE
) {
    AnimatedVisibility(visible = status != BinWriteStatus.Idle) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
            val isSuccess = status is BinWriteStatus.Success
            Icon(
                imageVector = if (isSuccess) Icons.Default.Check else Icons.Default.Warning,
                contentDescription = null,
                tint = if (isSuccess) TqTheme.colors.ok else TqTheme.colors.bad,
                // Beside the first line of a long reason, not floating halfway down it.
                modifier = Modifier.size(16.dp)
                    .align(if (isSuccess) Alignment.CenterVertically else Alignment.Top)
            )
            Spacer(modifier = Modifier.width(4.dp))
            when (status) {
                is BinWriteStatus.Error -> {
                    val message = "Write failed: ${status.reason}"
                    val text: @Composable () -> Unit = {
                        SelectionContainer {
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = TqTheme.colors.bad,
                                maxLines = maxErrorLines,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (maxErrorLines == Int.MAX_VALUE) text() else {
                        TooltipBox(
                            positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                            tooltip = { PlainTooltip { Text(message) } },
                            state = rememberTooltipState()
                        ) { text() }
                    }
                }
                else -> Text(
                    text = successText,
                    style = MaterialTheme.typography.bodySmall,
                    color = TqTheme.colors.ok
                )
            }
        }
    }
}
