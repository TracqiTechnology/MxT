package ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.LocalCarSession
import di.rememberBinWriteGateway
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What every write button reads: the open car's draft, or the reason nothing can be written. */
@Composable
fun rememberWriteTarget(): WriteTarget = rememberBinWriteGateway().writeTargetFlow.collectAsState().value

/** "Write KFLDRL to Rev. 4" when the draft is the target; plain "Write KFLDRL" while writing is refused. */
fun WriteTarget.writeLabel(what: String): String = when (this) {
    is WriteTarget.ToDraft -> "Write $what to $label"
    is WriteTarget.ToNewDraft -> "Write $what to $label"
    is WriteTarget.Refused -> "Write $what"
}

/** "Write KFLDRL to Rev. 4?" for dialog titles. */
fun WriteTarget.writeQuestion(what: String): String = writeLabel(what) + if (isWritable) "?" else ""

val WriteTarget.isWritable: Boolean get() = this !is WriteTarget.Refused

/** Stages a first write on IO before showing the question or applying a direct write. */
@Composable
internal fun rememberFirstWriteClick(target: WriteTarget, onWrite: () -> Unit): Pair<() -> Unit, Boolean> {
    val session = LocalCarSession.current
    val scope = rememberCoroutineScope()
    var busy by remember(session) { mutableStateOf(false) }
    val click: () -> Unit = {
        if (!busy) {
            if (target is WriteTarget.ToNewDraft && session != null) {
                busy = true
                scope.launch {
                    try {
                        withContext(session.dispatchers.io) { session.binWriter.prepareNewDraft(target) }
                        onWrite()
                    } finally {
                        busy = false
                    }
                }
            } else {
                onWrite()
            }
        }
    }
    return click to busy
}

/**
 * The refusal sentence, shown beside a disabled write button; nothing when the draft is the target.
 * On a screen with no height to spare put it in the button's row (with [topPadding] 0) instead of under it.
 */
@Composable
fun WriteTargetNote(target: WriteTarget, modifier: Modifier = Modifier, topPadding: Dp = 4.dp, maxLines: Int = Int.MAX_VALUE) {
    if (target is WriteTarget.Refused) {
        Text(
            text = target.reason,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier.padding(top = topPadding).testTag("write-target-reason")
        )
    }
}
