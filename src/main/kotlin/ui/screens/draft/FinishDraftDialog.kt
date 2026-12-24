package ui.screens.draft

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ecu.registry.EcuModules
import data.project.draft.DraftCar
import data.project.draft.DraftRefused
import data.project.draft.DraftRevision
import data.project.draft.DraftState
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberDraftRepository
import ui.theme.TqTheme

/**
 * Asks for the revision's name (required; blank is refused), then closes [car]'s draft into the
 * next revision and calls [onFinished] with it. Used by the draft banner and by any screen that
 * finishes a draft.
 */
@Composable
fun FinishDraftDialog(
    car: DraftCar,
    onFinished: (DraftRevision) -> Unit,
    onDismiss: () -> Unit,
    onChecksumFixed: () -> Unit = {},
) {
    val draftRepo = rememberDraftRepository()
    val projectRepo = rememberAppProjectRepository()
    val openDraft = (draftRepo.stateOf(car) as? DraftState.Open)?.draft
    val number = openDraft?.number
    val title = if (number != null) "Finish ${revLabel(number)}" else "Finish draft"
    val openCar by projectRepo.openCar.collectAsState()
    val projectCar = openCar?.takeIf { it.id == car.id }
    val isMe7 = projectCar?.family?.let { EcuModules.forPlatform(it).physics.supportsNativeChecksums }
        ?: (openDraft?.binFile?.isFile == true && openDraft.binFile.length().let { it == 524_288L || it == 1_048_576L })

    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var checksumTick by remember { mutableIntStateOf(0) }
    val checksumReport = remember(openDraft?.binFile, isMe7, checksumTick) {
        val bin = openDraft?.binFile
        if (!isMe7 || bin == null || !bin.isFile) null
        else draftRepo.verifyMe7Checksum(bin)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Name this revision. It is frozen once it is finished; the next draft starts from it.")
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("draft-finish-name")
                )
                if (checksumReport != null) {
                    val (csText, csColor) = when {
                        checksumReport.allValid ->
                            "ME7 checksums valid (${checksumReport.totalBlocks}/${checksumReport.totalBlocks} blocks verified)" to TqTheme.colors.ok
                        checksumReport.supported ->
                            "ME7 checksums invalid (${checksumReport.invalidBlocks}/${checksumReport.totalBlocks} blocks need fixing before flashing)" to TqTheme.colors.amber
                        else ->
                            "ME7 checksums NOT auto-updated: ${checksumReport.unsupportedReason ?: "unsupported ROM layout"}. Run ME7Sum before flashing." to TqTheme.colors.bad
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = csText,
                            style = MaterialTheme.typography.bodySmall,
                            color = csColor,
                            modifier = Modifier.weight(1f).testTag("finish-checksum-status")
                        )
                        if (checksumReport.supported && !checksumReport.allValid && openDraft != null) {
                            OutlinedButton(
                                onClick = {
                                    try {
                                        draftRepo.fixMe7Checksum(openDraft.binFile)
                                        checksumTick++
                                        onChecksumFixed()
                                    } catch (e: Exception) {
                                        error = e.message ?: "Failed to fix ME7 checksums"
                                    }
                                },
                                modifier = Modifier.testTag("finish-checksum-fix")
                            ) { Text("Fix checksums") }
                        }
                    }
                }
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
                        onFinished(draftRepo.finish(car, name))
                    } catch (e: DraftRefused) {
                        error = e.reason
                    }
                }
            ) { Text(title) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
