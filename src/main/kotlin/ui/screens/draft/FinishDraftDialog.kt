package ui.screens.draft

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.project.draft.DraftCar
import data.project.draft.DraftRefused
import data.project.draft.DraftRevision
import data.project.draft.DraftState
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberDispatcherProvider
import di.rememberDraftRepository
import domain.port.NativeBinChecksumStatus
import ecu.registry.EcuModules
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.theme.TqTheme

/**
 * Asks for the revision's name (required; blank is refused), then closes [car]'s draft into the
 * next revision on [domain.port.DispatcherProvider.io] (#272) and calls [onFinished] with it.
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
    val dispatchers = rememberDispatcherProvider()
    val scope = rememberCoroutineScope()
    val tq = TqTheme.colors

    val openDraft = (draftRepo.stateOf(car) as? DraftState.Open)?.draft
    val number = openDraft?.number
    val title = if (number != null) "Finish ${revLabel(number)}" else "Finish draft"
    val openCar by projectRepo.openCar.collectAsState()
    val projectCar = openCar?.takeIf { it.id == car.id }
    val platformSupportsNative = projectCar?.family?.let { EcuModules.forPlatform(it).physics.supportsNativeChecksums }
        ?: (openDraft?.binFile?.length()?.let { it == 524_288L || it == 1_048_576L } == true)

    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var checksumTick by remember { mutableIntStateOf(0) }
    var hasNativeChecksums by remember(openDraft, platformSupportsNative) { mutableStateOf(platformSupportsNative) }
    var checksumChecked by remember(openDraft, platformSupportsNative, checksumTick) { mutableStateOf(openDraft == null) }
    var checksumReport by remember(openDraft, platformSupportsNative) { mutableStateOf<NativeBinChecksumStatus?>(null) }
    val checkNative = hasNativeChecksums && openDraft != null

    // The same keys as what it sets: a draft whose definition changed is checked again, not left unchecked.
    LaunchedEffect(openDraft, platformSupportsNative, checksumTick) {
        val bin = openDraft?.binFile
        val (supported, report) = if (bin != null) {
            withContext(dispatchers.io) {
                val sup = runCatching { draftRepo.supportsNativeChecksum(bin, platformSupportsNative) }.getOrDefault(false)
                val rep = if (sup) runCatching { draftRepo.verifyNativeChecksum(bin) }.getOrNull() else null
                sup to rep
            }
        } else false to null
        hasNativeChecksums = supported
        checksumReport = report
        checksumChecked = true
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title, style = TqTheme.typography.titleLarge, color = tq.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TqPillField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    placeholder = "Name",
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("draft-finish-name"),
                )
                if (checkNative && checksumChecked && checksumReport == null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatusDot(StatusKind.Warn, size = 7.dp)
                        Text(
                            "Checksums could not be checked",
                            style = TqTheme.typography.bodySmall,
                            color = tq.warn,
                            modifier = Modifier.testTag("finish-checksum-status"),
                        )
                    }
                }
                checksumReport?.takeIf { checksumChecked }?.let { report ->
                    val (csText, csColor, csKind) = when {
                        report.allValid && report.monitoringWarning == null -> Triple(
                            report.finishValidSentence,
                            tq.ok,
                            StatusKind.Ok,
                        )
                        report.allValid -> Triple(
                            report.finishValidSentence,
                            tq.warn,
                            StatusKind.Warn,
                        )
                        report.supported -> Triple(
                            report.finishInvalidSentence,
                            tq.warn,
                            StatusKind.Warn,
                        )
                        else -> Triple(
                            report.finishUnsupportedSentence,
                            tq.bad,
                            StatusKind.Bad,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatusDot(csKind, size = 7.dp)
                        Text(
                            text = csText,
                            style = TqTheme.typography.bodySmall,
                            color = csColor,
                            modifier = Modifier.weight(1f).testTag("finish-checksum-status"),
                        )
                        if (report.supported && !report.allValid && openDraft != null) {
                            TqOutlineButton(
                                text = "Fix checksums",
                                enabled = !busy,
                                size = TqButtonSize.SMALL,
                                onClick = {
                                    if (busy) return@TqOutlineButton
                                    busy = true
                                    error = null
                                    scope.launch {
                                        try {
                                            withContext(dispatchers.io + NonCancellable) {
                                                draftRepo.fixNativeChecksum(openDraft.binFile, car)
                                            }
                                            checksumTick++
                                            onChecksumFixed()
                                        } catch (e: Exception) {
                                            error = e.message ?: "Failed to fix ${report.familyLabel} checksums"
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("finish-checksum-fix"),
                            )
                        }
                    }
                }
                error?.let {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StatusDot(StatusKind.Bad, size = 7.dp)
                        Text(
                            it,
                            style = TqTheme.typography.bodySmall,
                            color = tq.bad,
                            modifier = Modifier.testTag("draft-finish-error"),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TqPrimaryButton(
                text = title,
                enabled = !busy && checksumChecked && name.isNotBlank(),
                size = TqButtonSize.MEDIUM,
                modifier = Modifier.testTag("draft-finish-confirm"),
                onClick = {
                    if (busy || !checksumChecked || name.isBlank()) return@TqPrimaryButton
                    busy = true
                    error = null
                    val submittedName = name
                    scope.launch {
                        try {
                            val finished = withContext(dispatchers.io + NonCancellable) {
                                draftRepo.finish(car, submittedName)
                            }
                            busy = false
                            onFinished(finished)
                        } catch (e: DraftRefused) {
                            busy = false
                            error = e.reason
                        } catch (e: Exception) {
                            busy = false
                            error = e.message ?: "Could not finish draft"
                        }
                    }
                },
            )
        },
        dismissButton = {
            TqOutlineButton(
                text = "Cancel",
                enabled = !busy,
                size = TqButtonSize.MEDIUM,
                onClick = onDismiss,
            )
        },
    )
}
