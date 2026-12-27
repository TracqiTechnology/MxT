package ui.screens.ldrpid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.logs.summary
import data.project.draft.WriteTarget
import data.project.revLabel
import di.rememberCarLogLibrary
import di.rememberDraftRepository
import domain.model.ldrpid.FixedDutySweep
import ui.components.LabelledCheckbox
import ui.components.LocalFileChooser
import ui.components.SharedAxisConfirmationText
import ui.components.WriteBand
import ui.components.WriteBandAction
import ui.components.WriteBandValue
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqStepper
import ui.screens.draft.FinishDraftDialog
import ui.screens.logs.ToolLogs
import ui.screens.logs.importInto
import ui.theme.TqTheme
import java.util.Locale

@Composable
internal fun FixedDutyBand(state: LdrpidUiState, target: WriteTarget, vm: LdrpidViewModel, toolLogs: ToolLogs?) {
    val status = state.writeOutcome.toWriteStatus()
    val tag = Modifier.testTag("ldrpid-write-band")
    val reason = state.writeBlockReason ?: state.fixedDuty?.history?.refusal?.takeIf {
        (state.bandMode as? FixedDutyBandMode.Next)?.duty != 0
    } ?: "Reading the sweep's original maps.".takeIf { state.fixedDutyLoading }
    val mode = state.bandMode
    when (mode) {
        is FixedDutyBandMode.Next -> {
            val cut = remember(state, mode.duty) { vm.previewRunCut(state, mode.duty) }
            val sweep = state.sweep
            val values = cut?.let {
                listOf(WriteBandValue("Overboost cut", hpa(it.beforeHpa), hpa(it.afterHpa), "hPa over the request"))
            }.orEmpty()
            WriteBand(
                title = "Next run",
                what = heldRunLabel(mode.duty),
                target = target,
                onWrite = { vm.requestRunWrite(target, mode.duty) },
                modifier = tag,
                enabled = !state.showProgress,
                values = values,
                reason = reason,
                status = status,
                controls = {
                    if (sweep.hi > sweep.lo) {
                        TqStepper(
                            "${mode.duty} %",
                            { vm.stepDuty(-FixedDutySweep.DUTY_STEP) },
                            { vm.stepDuty(FixedDutySweep.DUTY_STEP) },
                            mode.duty > sweep.lo, mode.duty < sweep.hi,
                            tags = Triple("ldrpid-run-less", "ldrpid-run-duty", "ldrpid-run-more"),
                            controlLabel = "run duty"
                        )
                    }
                    HeldRunNotice(state)
                    TqOutlineButton("Use these logs", vm::useTheseLogs, modifier = Modifier.testTag("ldrpid-use-these-logs"))
                },
                options = { MapChoices(state, vm) }
            )
        }
        is FixedDutyBandMode.Written -> {
            val repo = rememberDraftRepository()
            val car by repo.car.collectAsState()
            var finish by remember(mode.revision) { mutableStateOf(false) }
            WriteBand(
                heldRunLabel(mode.duty), "", target, {}, tag,
                status = status,
                controls = { RunRevision(mode.revision) },
                action = WriteBandAction("Finish ${revLabel(mode.revision)}", { finish = true }, car != null)
            )
            if (finish) car?.let { draftCar ->
                FinishDraftDialog(draftCar, onFinished = { finish = false }, onDismiss = { finish = false })
            }
        }
        is FixedDutyBandMode.Import -> {
            val chooser = LocalFileChooser.current
            val library = rememberCarLogLibrary()
            val revision = revLabel(mode.revision)
            var messages by remember(mode.revision) { mutableStateOf(emptyList<String>()) }
            WriteBand(
                heldRunLabel(mode.duty), "", target, {}, tag, status = status,
                controls = {
                    RunRevision(mode.revision)
                    messages.forEach { Text(it, color = TqTheme.colors.text2, style = TqTheme.typography.bodySmall) }
                },
                action = WriteBandAction("Import logs into $revision…", {
                    if (toolLogs != null) {
                        val files = chooser.openMultiple("Import logs into $revision")
                        if (files.isNotEmpty()) {
                            messages = importInto(toolLogs, mode.revision, files, library).map { it.summary(mode.revision) }
                        }
                    }
                }, enabled = toolLogs != null)
            )
        }
        FixedDutyBandMode.Finish -> {
            val actualNames = vm.finishingNames(state)
            val names = actualNames.ifEmpty { listOf("KFLDRL", "KFLDIMX") }
            val products = remember(state) { state.sweepProducts() + state.sweepEdits }
            WriteBand(
                title = names.joinToString(" · "),
                what = if (names.size > 1) "${names.size} maps" else names.single(),
                target = target,
                onWrite = { vm.requestFinishingWrite(target) },
                modifier = tag,
                enabled = !state.showProgress && (state.canWrite || actualNames.isNotEmpty()),
                reason = reason,
                status = status,
                controls = { HeldRunNotice(state) },
                options = {
                    if (state.proposes(BoostMap.KFLDRL) && state.fixedDuty?.activeDuty == null) {
                        LabelledCheckbox(
                            "Include KFLDRL", state.writeKfldrlTicked, { vm.tick(BoostMap.KFLDRL, it) },
                            Modifier.testTag("ldrpid-write-kfldrl-tick")
                        )
                    }
                    if (state.proposes(BoostMap.KFLDIMX)) {
                        LabelledCheckbox(
                            "Include KFLDIMX", state.writeKfldimxTicked, { vm.tick(BoostMap.KFLDIMX, it) },
                            Modifier.testTag("ldrpid-write-kfldimx-tick")
                        )
                    }
                    products.keys.filterNot(state::forces).forEach { map ->
                        val name = if (map == FixedDutyMap.CUT) state.fixedDuty?.current?.cut?.symbol ?: map.symbol else map.symbol
                        LabelledCheckbox(
                            "Include $name", state.includes(map), { vm.tickSweepMap(map, it) },
                            Modifier.testTag("ldrpid-write-${name.lowercase(Locale.ROOT)}-tick")
                        )
                    }
                    MapChoices(state, vm)
                }
            )
        }
    }
}

@Composable
internal fun RowScope.HeldRunNotice(state: LdrpidUiState) {
    state.fixedDuty?.warning?.let { warning ->
        StatusDot(StatusKind.Warn)
        Text(
            warning, color = TqTheme.colors.text2, style = TqTheme.typography.bodySmall,
            modifier = Modifier.testTag("ldrpid-holds-run")
        )
    }
}

@Composable
private fun RunRevision(revision: Int) {
    Text(heldRunRevision(revision), color = TqTheme.colors.text2, style = TqTheme.typography.bodySmall)
}

@Composable
internal fun ConfirmSweepWrite(pending: PendingSweepWrite, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val what = pending.duty?.let(::heldRunLabel) ?: pending.names.joinToString(" and ")
    val title = "Write $what to ${revLabel(pending.draft.number)}?"
    val message = "Are you sure you want to write $what to the binary?"
    val plan = pending.plan
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (plan == null) Text(message)
                else SharedAxisConfirmationText(message, plan.impacts, plan.listedMapsResampled, plan.listEntries)
                pending.warnings.forEach {
                    Text(it, modifier = Modifier.testTag("ldrpid-kfldimx-write-axis-warning"))
                }
            }
        },
        confirmButton = { TextButton(onConfirm) { Text(if (plan?.impacts.orEmpty().isEmpty()) "Yes" else "Write anyway") } },
        dismissButton = { TextButton(onDismiss) { Text("No") } }
    )
}

private fun hpa(value: Double) = "%.0f".format(Locale.ROOT, value)
