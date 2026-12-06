package ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.preferences.bin.BinFilePreferences
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftRefused
import data.project.draft.DraftState
import data.project.draft.Drafts

/**
 * The bar at the top of Calibration and Optimizer.
 *
 * - draft open: `R<n> DRAFT · From R<p>` (+ the parent's log count when the logs feature can read it),
 *   `View R<p>` when [onViewRevision] is given, and `Finish R<n>`;
 * - otherwise a slim bar with the reason nothing can be written and the way to start writing:
 *   `Continue R<n>` or `Create draft from R<latest>`, and `Mark R<n> flashed` for the latest
 *   finished revision that is not on the car.
 *
 * Nothing shows while no car is open.
 */
@Composable
fun DraftBanner(onViewRevision: ((Int) -> Unit)? = null, modifier: Modifier = Modifier) {
    val car by Drafts.car.collectAsState()
    val version by Drafts.version.collectAsState()
    val bin by BinFilePreferences.file.collectAsState()
    val currentCar = car ?: return
    // Recomputed when the folder, the car's revisions or the open BIN change.
    val state = remember(currentCar, version, bin) { Drafts.stateOf(currentCar) }
    val open = (state as? DraftState.Open)?.draft
    val isOpenFile = open != null && sameBin(bin, open)
    if (open != null && isOpenFile) {
        OpenDraftBar(currentCar, open, onViewRevision, modifier)
    } else {
        val target = Drafts.resolveWriteTarget()
        NoDraftBar(currentCar, state, reason = (target as? data.project.draft.WriteTarget.Refused)?.reason, modifier = modifier, version = version)
    }
}

private fun sameBin(a: java.io.File, draft: Draft): Boolean =
    runCatching { a.canonicalFile == draft.binFile.canonicalFile }.getOrDefault(false)

@Composable
private fun OpenDraftBar(car: DraftCar, draft: Draft, onViewRevision: ((Int) -> Unit)?, modifier: Modifier) {
    var showFinish by remember { mutableStateOf(false) }
    val parentLogs = remember(car, draft.parent) { Drafts.parentLogs.logsOf(car, draft.parent) }
    val summary = buildString {
        append("R${draft.number} DRAFT · From R${draft.parent}")
        if (parentLogs != null) {
            append(" · R${draft.parent}'s ${parentLogs.size} ${if (parentLogs.size == 1) "log" else "logs"} loaded")
        }
    }
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary),
        modifier = modifier.fillMaxWidth().testTag("draft-banner")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                summary,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).testTag("draft-banner-summary")
            )
            if (onViewRevision != null) {
                TextButton(onClick = { onViewRevision(draft.parent) }, modifier = Modifier.testTag("draft-view-parent")) {
                    Text("View R${draft.parent}")
                }
            }
            Button(onClick = { showFinish = true }, modifier = Modifier.testTag("draft-finish")) {
                Text("Finish R${draft.number}")
            }
        }
    }
    if (showFinish) FinishDraftDialog(car, draft, onClose = { showFinish = false })
}

/** Asks for the revision's name, then closes the draft into it. */
@Composable
fun FinishDraftDialog(car: DraftCar, draft: Draft, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Finish R${draft.number}") },
        text = {
            androidx.compose.foundation.layout.Column {
                Text("Name this revision. R${draft.number} is frozen once it is finished; the next draft starts from it.")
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
                        Drafts.finish(car, name)
                        onClose()
                    } catch (e: DraftRefused) {
                        error = e.reason
                    }
                }
            ) { Text("Finish R${draft.number}") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } }
    )
}

@Composable
private fun NoDraftBar(car: DraftCar, state: DraftState, reason: String?, modifier: Modifier, version: Long) {
    var failure by remember { mutableStateOf<String?>(null) }
    val latest = remember(car, version) { Drafts.latest(car) }
    val markable = remember(car, version) { Drafts.markableRevision(car) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.fillMaxWidth().testTag("draft-bar")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                failure ?: reason ?: "",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).testTag("draft-bar-reason")
            )
            if (markable != null) {
                OutlinedButton(
                    onClick = {
                        failure = try { Drafts.markFlashed(car, markable.number); null } catch (e: DraftRefused) { e.reason }
                    },
                    modifier = Modifier.testTag("draft-mark-flashed")
                ) { Text("Mark R${markable.number} flashed") }
            }
            when (state) {
                is DraftState.Open -> Button(
                    onClick = { failure = null; Drafts.open(car) },
                    modifier = Modifier.testTag("draft-continue")
                ) { Text("Continue R${state.draft.number}") }
                DraftState.None -> if (latest != null) Button(
                    onClick = {
                        failure = try { Drafts.create(car); Drafts.open(car); null } catch (e: DraftRefused) { e.reason }
                    },
                    modifier = Modifier.testTag("draft-create")
                ) { Text("Create draft from R${latest.number}") }
                is DraftState.Unreadable -> Unit
            }
        }
    }
}
