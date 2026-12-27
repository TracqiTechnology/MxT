package ui.screens.ldrpid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import data.logs.summary
import data.project.draft.WriteTarget
import data.project.revLabel
import di.rememberCarLogLibrary
import di.rememberDraftRepository
import ui.components.LabelledCheckbox
import ui.components.LocalFileChooser
import ui.components.WriteBand
import ui.components.WriteBandAction
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqStepper
import ui.screens.draft.FinishDraftDialog
import ui.screens.logs.ToolLogs
import ui.screens.logs.importInto
import ui.theme.TqTheme

private const val GAIN_STEP = 0.5

/**
 * The single pinned write band for the PID gains view: handles dynamic gain writes,
 * opt-in oscillation runs, and written/import run states.
 */
@Composable
internal fun OscillationBand(
    gainsState: PidGainsUiState,
    ldrpidState: LdrpidUiState,
    target: WriteTarget,
    viewModel: PidGainsViewModel,
    toolLogs: ToolLogs?
) {
    val status = gainsState.writeOutcome.toWriteStatus()
    val tag = Modifier.testTag("ldrpid-pid-write-band")
    val tick: @Composable RowScope.() -> Unit = {
        if (gainsState.canOfferSteadyTick) {
            LabelledCheckbox(
                "Steady-state gains",
                gainsState.steadyTicked,
                viewModel::setSteadyTicked,
                Modifier.testTag("ldrpid-pid-steady-tick")
            )
        }
    }

    when (val mode = gainsState.bandMode) {
        is OscillationBandMode.Written -> {
            val repo = rememberDraftRepository()
            val car by repo.car.collectAsState()
            var finish by remember(mode.revision) { mutableStateOf(false) }
            WriteBand(
                title = "Oscillation run",
                what = "",
                target = target,
                onWrite = {},
                modifier = tag,
                status = status,
                controls = {
                    RunRevisionLabel(mode.revision)
                    HeldRunNotice(ldrpidState)
                },
                action = WriteBandAction("Finish ${revLabel(mode.revision)}", { finish = true }, car != null)
            )
            if (finish) car?.let { draftCar ->
                FinishDraftDialog(draftCar, onFinished = { finish = false }, onDismiss = { finish = false })
            }
        }
        is OscillationBandMode.Import -> {
            val chooser = LocalFileChooser.current
            val library = rememberCarLogLibrary()
            val revision = revLabel(mode.revision)
            var messages by remember(mode.revision) { mutableStateOf(emptyList<String>()) }
            WriteBand(
                title = "Oscillation run",
                what = "",
                target = target,
                onWrite = {},
                modifier = tag,
                status = status,
                controls = {
                    RunRevisionLabel(mode.revision)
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
        OscillationBandMode.Run -> {
            WriteBand(
                title = "Oscillation run",
                what = "oscillation run",
                target = target,
                onWrite = { viewModel.requestOscillationRunWrite(target) },
                modifier = tag,
                enabled = !gainsState.showProgress && gainsState.gainForRunText.isNotBlank(),
                reason = gainsState.writeBlockReason,
                status = status,
                controls = {
                    val currentGain = gainsState.gainForRunText.trim().replace(',', '.').toDoubleOrNull() ?: 0.0
                    TqStepper(
                        value = gainsState.gainForRunText,
                        onDecrement = { viewModel.stepGainForRun(-GAIN_STEP) },
                        onIncrement = { viewModel.stepGainForRun(GAIN_STEP) },
                        decrementEnabled = currentGain > GAIN_STEP,
                        incrementEnabled = true,
                        tags = Triple("ldrpid-osc-less", "ldrpid-osc-gain", "ldrpid-osc-more"),
                        onValueChange = viewModel::setGainForRunText,
                        controlLabel = "oscillation gain"
                    )
                    HeldRunNotice(ldrpidState)
                },
                options = tick
            )
        }
        OscillationBandMode.Dynamic -> {
            val names = gainsState.bandMapNames
            WriteBand(
                title = names.joinToString(" · ").ifEmpty { "PID gains" },
                what = if (names.size > 1) "${names.size} maps" else names.firstOrNull() ?: "PID gains",
                target = target,
                onWrite = { viewModel.requestWrite(target) },
                modifier = tag,
                enabled = gainsState.writes.isNotEmpty(),
                reason = gainsState.writeBlockReason,
                status = status,
                controls = {
                    HeldRunNotice(ldrpidState)
                    if (gainsState.noClearOscillation) {
                        StatusDot(StatusKind.Warn)
                        Text(
                            domain.model.pidgains.OscillationDetector.REFUSED_MESSAGE,
                            style = TqTheme.typography.bodySmall,
                            color = TqTheme.colors.text2,
                            modifier = Modifier.testTag("ldrpid-osc-refused")
                        )
                    }
                },
                options = tick
            )
        }
    }
}

@Composable
private fun RunRevisionLabel(revision: Int) {
    Text(
        heldRunRevision(revision),
        color = TqTheme.colors.text2,
        style = TqTheme.typography.bodySmall,
        modifier = Modifier.testTag("ldrpid-osc-revision")
    )
}
