package ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import ui.screens.draft.FinishDraftDialog

/**
 * The bar at the top of Calibration and Optimizer.
 *
 * - draft open: `R<n> DRAFT · From R<p>` (+ the parent's log count when the logs feature can read it),
 *   `View R<p>` when [onViewRevision] is given, and `Finish R<n>`;
 * - otherwise a slim bar with the reason nothing can be written (a lost draft says so) and the way to start
 *   writing: `Continue R<n>` or `Create draft from R<latest>`, and `Mark R<n> flashed` for the latest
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
    DraftBannerPlate(modifier = modifier.testTag("draft-banner")) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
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
                TextButton(
                    onClick = { onViewRevision(draft.parent) },
                    modifier = Modifier.height(BAR_ACTION_HEIGHT).testTag("draft-view-parent"),
                    contentPadding = BAR_ACTION_PADDING
                ) {
                    Text("View R${draft.parent}")
                }
            }
            DraftPrimaryAction("Finish R${draft.number}", "draft-finish") { showFinish = true }
        }
    }
    if (showFinish) FinishDraftDialog(car, onFinished = { showFinish = false }, onDismiss = { showFinish = false })
}

@Composable
private fun NoDraftBar(car: DraftCar, state: DraftState, reason: String?, modifier: Modifier, version: Long) {
    var failure by remember { mutableStateOf<String?>(null) }
    val latest = remember(car, version) { Drafts.latest(car) }
    val markable = remember(car, version) { Drafts.markableRevision(car) }
    DraftBarPlate(modifier = modifier.testTag("draft-bar")) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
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
                DraftSecondaryAction("Mark R${markable.number} flashed", "draft-mark-flashed") {
                    failure = try { Drafts.markFlashed(car, markable.number); null } catch (e: DraftRefused) { e.reason }
                }
            }
            when (state) {
                is DraftState.Open ->
                    DraftPrimaryAction("Continue R${state.draft.number}", "draft-continue") { failure = null; Drafts.open(car) }
                DraftState.None, is DraftState.Lost -> if (latest != null) {
                    DraftPrimaryAction("Create draft from R${latest.number}", "draft-create") {
                        failure = try { Drafts.create(car); null } catch (e: DraftRefused) { e.reason }
                    }
                }
                is DraftState.Unreadable -> Unit
            }
        }
    }
}
