package ui.screens.draft

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.project.draft.DraftCar
import data.project.draft.DraftRefused
import data.project.draft.DraftRevision
import data.project.draft.DraftState
import data.project.draft.Drafts

/**
 * Asks for the revision's name (required; blank is refused), then closes [car]'s draft into the
 * next revision and calls [onFinished] with it. Used by the draft banner and by any screen that
 * finishes a draft.
 */
@Composable
fun FinishDraftDialog(car: DraftCar, onFinished: (DraftRevision) -> Unit, onDismiss: () -> Unit) {
    val number = (Drafts.stateOf(car) as? DraftState.Open)?.draft?.number
    val title = if (number != null) "Finish R$number" else "Finish draft"
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text("Name this revision. It is frozen once it is finished; the next draft starts from it.")
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("draft-finish-name")
                )
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("draft-finish-error"))
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank(),
                modifier = Modifier.testTag("draft-finish-confirm"),
                onClick = {
                    try {
                        onFinished(Drafts.finish(car, name))
                    } catch (e: DraftRefused) {
                        error = e.reason
                    }
                }
            ) { Text(title) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
