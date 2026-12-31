package ui.screens.ldrpid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import domain.session.CarFlowClosing
import domain.model.ldrpid.FixedDutySweep
import ui.components.BinWriteStatus
import ui.components.LabelledCheckbox
import ui.components.SharedAxisConfirmationText
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.writeQuestion
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqStepper
import ui.components.tq.TqSwitch
import ui.screens.logs.ToolLogs
import ui.theme.TqTheme
import java.util.Locale

@Composable
internal fun FixedDutyBand(state: LdrpidUiState, target: WriteTarget, vm: LdrpidViewModel, toolLogs: ToolLogs?) {
    val status = state.writeOutcome.toWriteStatus()
    val tag = Modifier.testTag("ldrpid-write-band")
    val calibrationPending by vm.sweepCalibrationPending.collectAsState()
    val pending = state.showProgress || state.fixedDutyLoading || calibrationPending || (toolLogs?.pendingRevisions ?: 0) > 0
    val reason = state.writeBlockReason ?: state.fixedDuty?.history?.refusal?.takeIf {
        (state.bandMode as? FixedDutyBandMode.Next)?.duty != 0
    }
    val mode = state.bandMode
    when (mode) {
        is FixedDutyBandMode.Next -> {
            val cut = remember(state, mode.duty) { vm.previewRunCut(state, mode.duty) }
            val unpredictedCut = remember(state, mode.duty, cut) {
                if (cut != null) null else vm.previewRunCutUnpredictedSymbol(state, mode.duty)
            }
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
                pending = pending,
                values = values,
                reason = reason,
                status = status,
                controls = {
                    if (unpredictedCut != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StatusDot(StatusKind.Warn)
                            Text(
                                text = "No boost predicted for ${mode.duty} %: $unpredictedCut stays as it is",
                                style = TqTheme.typography.bodySmall,
                                color = TqTheme.colors.text2,
                                modifier = Modifier.testTag("ldrpid-run-cut-unpredicted"),
                            )
                        }
                    }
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
                    FixedDutyRunSwitch(state, vm)
                }
            )
        }
        is FixedDutyBandMode.Written -> {
            WriteBand(
                heldRunLabel(mode.duty), "", target, {}, tag,
                status = status,
                controls = { RunRevision(mode.revision) },
                enabled = false,
                pending = state.fixedDutyLoading,
                closingOverride = CarFlowClosing.Finish(mode.revision),
            )
        }
        is FixedDutyBandMode.Import -> {
            WriteBand(
                heldRunLabel(mode.duty), "", target, {}, tag, status = status,
                controls = { RunRevision(mode.revision) },
                enabled = false,
                pending = state.fixedDutyLoading,
                closingOverride = CarFlowClosing.ImportLogs(mode.revision),
                closingLogs = toolLogs,
            )
        }
        FixedDutyBandMode.Finish -> {
            val actualNames = vm.finishingNames(state)
            val names = actualNames.ifEmpty { listOf("KFLDRL", "KFLDIMX") }
            val products = remember(state) { state.sweepMaps() }
            val notice = if (status == BinWriteStatus.Idle && !pending && state.nothingToWrite) {
                BinWriteStatus.Blocked(state.nothingToWriteReason)
            } else status
            WriteBand(
                title = names.joinToString(" · "),
                what = if (names.size > 1) "${names.size} maps" else names.single(),
                target = target,
                onWrite = { vm.requestFinishingWrite(target) },
                modifier = tag,
                enabled = actualNames.isNotEmpty(),
                pending = pending,
                reason = reason,
                status = notice,
                controls = {
                    HeldRunNotice(state)
                    FixedDutyRunSwitch(state, vm)
                },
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
                }
            )
        }
    }
}

@Composable
private fun FixedDutyRunSwitch(state: LdrpidUiState, vm: LdrpidViewModel) {
    if (!state.showsBoostStrategy || state.feedForward || state.invertThroughKfldrl || state.kfldimxFromSteadyDuty) return
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TqSwitch(
            checked = state.fixedDutyRun,
            onCheckedChange = vm::setFixedDutyRun,
            modifier = Modifier
                .testTag("ldrpid-fixed-duty-run-tick")
                .semantics { contentDescription = "Fixed-duty run" },
        )
        Text(
            text = "Fixed-duty run",
            style = TqTheme.typography.bodySmall,
            color = TqTheme.colors.text2,
        )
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
    val title = pending.target.writeQuestion(what)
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
