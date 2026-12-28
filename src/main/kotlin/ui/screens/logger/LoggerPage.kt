package ui.screens.logger

import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.border
import androidx.compose.foundation.LocalIndication
import data.contract.Me7LogFileContract.Header
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import data.logger.ConnectionType
import data.logger.LoggerMode
import data.logger.LoggerStatus
import data.logger.UdsLoggingMethod
import data.logger.uds.CanAdapterType
import data.logs.LogPulls
import data.project.Car
import data.project.Revision
import data.project.draft.DraftRefused
import data.project.draft.DraftState
import data.project.revLabel
import di.rememberDraftRepository
import di.rememberProjectWorkspace
import domain.port.RecordingCoordinator
import domain.port.RecordingSaveStatus
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.TqButtonSize
import ui.components.tq.TqLink
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.navigation.LocalNavigationState
import ui.navigation.currentCarContext
import ui.screens.draft.FinishDraftDialog
import ui.theme.TqTheme

/** What the recording coordinator says about this page's logger. */
internal data class LoggerRecording(
    val save: RecordingSaveStatus,
    val phase: RecordingCoordinator.Phase,
    /** The revision the running recording is frozen to; null while nothing records. */
    val target: Int?,
)

/** MED17's zero-configuration logging reads standard identifiers, not addresses from an `.ecu`. */
internal fun LoggerUiState.usesStandardDids(): Boolean =
    loggerMode == LoggerMode.NATIVE_UDS && udsLoggingMethod == UdsLoggingMethod.STANDARD_DID

internal fun LoggerUiState.signalCount(): Int =
    if (usesStandardDids()) selectedStandardDidNames.size else selectedVariableNames.size

/** Nothing says what to log: no signal chosen and no `.cfg` naming them. */
private fun LoggerUiState.needsSignals(): Boolean = signalCount() == 0 && (usesStandardDids() || cfgFile.isEmpty())

/** "ME7Logger.exe · COM3 · 20 samples/s · 70 signals"; what is not known is left out. */
internal fun LoggerUiState.dataLine(): String {
    val connection = when (loggerMode) {
        LoggerMode.ME7LOGGER_EXE -> if (connectionType == ConnectionType.FTDI) "FTDI cable" else comPort
        LoggerMode.NATIVE_KWP2000 -> comPort
        LoggerMode.NATIVE_UDS -> if (canAdapterType == CanAdapterType.PCAN) "PCAN" else comPort
    }
    // A .cfg names its own rate, which the page does not know.
    val rate = when {
        overrideSps -> samplesPerSecond.toIntOrNull()
        cfgFile.isEmpty() || usesStandardDids() -> 20
        else -> null
    }
    val signals = signalCount()
    return listOfNotNull(
        loggerMode.label,
        connection.takeIf { it.isNotBlank() },
        rate?.let { "$it samples/s" },
        signals.takeIf { it > 0 }?.let { "${LoggerChannels.grouped(it)} ${if (it == 1) "signal" else "signals"}" },
    ).joinToString(" · ")
}

/** The Logger page: where logs go, the recording and its pulls. */
@Composable
internal fun LoggerPage(
    state: LoggerUiState,
    vm: LoggerViewModel,
    watch: RecordingCoordinator.Watch?,
    recording: LoggerRecording,
    onOpenPlotter: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val logHeaders = rememberProjectWorkspace().state.collectAsState().value.logHeaders
    Column(
        modifier.fillMaxSize().verticalScroll(remember { ScrollState(0) }).padding(horizontal = 32.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        LoggerHeader(state, vm)
        state.openCar?.let { LogsGoToPlate(it, state, recording) }
        RecordingPlate(state, vm, watch, recording, onOpenPlotter, logHeaders)
        if (state.variables.isNotEmpty()) {
            PullsPlate(
                state.variables, state.pullSamples, state.minThrottleAngle, logHeaders,
                recording = state.loggerStatus == LoggerStatus.LOGGING,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LoggerHeader(state: LoggerUiState, vm: LoggerViewModel) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Logger", style = type.headlineLarge, color = colors.text)
            FlowRow(itemVerticalAlignment = Alignment.CenterVertically) {
                Text("${state.dataLine()} · ", style = type.bodyMedium, color = colors.text2, modifier = Modifier.testTag("logger-data-line"))
                TqLink("Edit signals", onClick = {
                    vm.showVariablesPage(VariablesPage.TABLE)
                    vm.openFrame(VARIABLES_TAB)
                }, modifier = Modifier.testTag("logger-edit-signals"))
            }
            if (state.devMode) DevModeNote()
        }
        TqOutlineButton(
            "Connection", onClick = { vm.openFrame(CONNECTION_TAB) },
            modifier = Modifier.testTag("logger-open-connection"), size = TqButtonSize.MEDIUM,
        )
    }
}

/** The revision recordings go to, the logger definition's ECU against the car's, and the way to change which is on the car. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogsGoToPlate(car: Car, state: LoggerUiState, recording: LoggerRecording) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val destination = rememberLogDestination(car, recording.target)

    val draftRepo = rememberDraftRepository()
    val draftCar by draftRepo.car.collectAsState()
    val draftState by draftRepo.state.collectAsState()
    val version by draftRepo.version.collectAsState()
    val mine = draftCar?.takeIf { it.id == car.id }
    val draft = (draftState as? DraftState.Open)?.draft?.takeIf { it.carId == car.id }
    val markable = remember(mine, car, version) { mine?.let(draftRepo::markableRevision) }

    val busy = state.loggerStatus == LoggerStatus.LOGGING || recording.phase != RecordingCoordinator.Phase.IDLE
    var open by remember(car.id) { mutableStateOf(false) }
    var finishing by remember(car.id) { mutableStateOf(false) }
    var refused by remember(car.id) { mutableStateOf<String?>(null) }

    fun markFlashed(number: Int) {
        val target = mine ?: return
        refused = try {
            draftRepo.markFlashed(target, number)
            open = false
            null
        } catch (e: DraftRefused) {
            e.reason
        } catch (e: Exception) {
            "${revLabel(number)} could not be marked flashed: ${e.message}"
        }
    }

    Plate(Modifier.fillMaxWidth()) {
        Column(
            // Escape closes the revision menu from anywhere in the panel.
            Modifier.onPreviewKeyEvent { event ->
                if (open && event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                    open = false
                    true
                } else {
                    false
                }
            },
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                FlowRow(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    val revision = destination.revision
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        when {
                            destination.unassigned -> Text(
                                "Logs go to ${car.name} · ${destination.countText()} (no BIN yet)",
                                style = type.titleMedium, color = colors.text, modifier = Modifier.testTag("logger-logs-go-to"),
                            )
                            revision == null -> Text(
                                "No revision is marked as on the car: mark one in Revisions to record logs",
                                style = type.titleMedium, color = colors.text, modifier = Modifier.testTag("logger-logs-go-to"),
                            )
                            else -> {
                                Kicker("Logs go to")
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "${revLabel(revision.number)} · ${revision.name}",
                                        style = type.titleLarge, color = colors.text, modifier = Modifier.testTag("logger-logs-go-to"),
                                    )
                                    Row {
                                        if (revision.onTheCar) {
                                            val since = revision.flashedOn?.let { " since $it" }.orEmpty()
                                            Text("On the car$since · ", style = type.bodyMedium, color = colors.text2)
                                        }
                                        Text(destination.countText(), style = type.bodyMedium, color = colors.text2, modifier = Modifier.testTag("logger-logs-count"))
                                    }
                                }
                            }
                        }
                    }
                    EcuLine(car, state.parsedEcuFile, revision5120 = destination.revision5120)
                }
                if (car.revisions.isNotEmpty()) {
                    TqOutlineButton(
                        "Change", onClick = { open = !open; refused = null },
                        modifier = Modifier.testTag("logger-change-revision"), enabled = !busy, size = TqButtonSize.MEDIUM,
                    )
                }
            }
            if (open && !busy) {
                RevisionMenu(car, draft?.number, ::markFlashed)
                val toMark = draft?.number ?: markable?.number
                if (toMark != null) {
                    TqOutlineButton(
                        "Mark ${revLabel(toMark)} flashed",
                        onClick = { if (draft != null) finishing = true else markFlashed(toMark) },
                        modifier = Modifier.testTag("logger-mark-flashed"), size = TqButtonSize.MEDIUM,
                    )
                }
            }
            refused?.let {
                Text(it, style = type.bodySmall, color = colors.coral, modifier = Modifier.testTag("logger-revision-refused"))
            }
        }
    }

    // A draft is finished before it can be marked as flashed.
    if (finishing && mine != null) {
        FinishDraftDialog(
            car = mine,
            onFinished = { finished -> finishing = false; markFlashed(finished.number) },
            onDismiss = { finishing = false },
        )
    }
}

/** Every revision, newest first; choosing a finished one that is not on the car marks it as flashed. */
@Composable
private fun RevisionMenu(car: Car, draftNumber: Int?, onChoose: (Int) -> Unit) {
    val finished = car.revisions.filter { it.number != draftNumber }
    val numbers = (finished.map { it.number } + listOfNotNull(draftNumber)).sortedDescending()
    Column(Modifier.fillMaxWidth()) {
        numbers.forEach { number ->
            val revision = finished.firstOrNull { it.number == number }
            RevisionRow(
                number = number,
                name = revision?.name ?: car.revisions.firstOrNull { it.number == number }?.name.orEmpty(),
                state = revision?.menuState() ?: "Draft · not flashed",
                selected = revision?.onTheCar == true,
                enabled = revision != null,
                onClick = { if (revision != null && !revision.onTheCar) onChoose(number) },
            )
        }
    }
}

private fun Revision.menuState(): String {
    val flashed = flashedOn
    return when {
        onTheCar -> "on the car"
        flashed != null -> "flashed $flashed"
        number == 0 -> "locked"
        else -> "not flashed"
    }
}

private const val DISABLED_ALPHA = 0.45f

@Composable
private fun RevisionRow(number: Int, name: String, state: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) colors.violetFill else Color.Transparent)
            .then(if (focused) Modifier.border(2.dp, colors.text) else Modifier)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .testTag("logger-revision-row-$number")
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(revLabel(number), style = type.monoNumbers, color = colors.text, modifier = Modifier.width(72.dp))
        Text(name, style = type.bodyMedium, color = colors.text, modifier = Modifier.weight(1f))
        Text(state, style = type.bodySmall, color = colors.text2)
    }
}

/** The recording's state and one next step, with what the car reads now under it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecordingPlate(
    state: LoggerUiState,
    vm: LoggerViewModel,
    watch: RecordingCoordinator.Watch?,
    recording: LoggerRecording,
    onOpenPlotter: ((String) -> Unit)?,
    logHeaders: Map<Header, String>,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val status = state.loggerStatus
    val save = recording.save
    val logging = status == LoggerStatus.LOGGING
    val saved = (save as? RecordingSaveStatus.Saved).takeUnless { logging }

    Plate(Modifier.fillMaxWidth(), variant = PlateVariant.Highlighted) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                FlowRow(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    RecordingState(status, save, onRetry = { watch?.retry() })
                    if (logging) RecordingCounts(state)
                }
                if (saved != null) {
                    SavedActions(state.openCar, saved, vm, watch, onOpenPlotter)
                } else if (logging) {
                    TqPrimaryButton("Stop", onClick = vm::stopLogging, modifier = Modifier.testTag("logger-stop"), size = TqButtonSize.MEDIUM)
                } else {
                    TqPrimaryButton(
                        "Start logging",
                        onClick = {
                            when {
                                status != LoggerStatus.CONNECTED -> vm.openFrame(CONNECTION_TAB)
                                state.needsSignals() -> {
                                    vm.showVariablesPage(VariablesPage.TABLE)
                                    vm.openFrame(VARIABLES_TAB)
                                }
                                else -> {
                                    vm.startLogging { state.openCar?.let { watch?.begin(it) } }
                                }
                            }
                        },
                        modifier = Modifier.testTag("logger-start"),
                        enabled = state.canStartLogging,
                        size = TqButtonSize.MEDIUM,
                    )
                }
            }
            if (saved == null && !logging && status != LoggerStatus.CONNECTED && state.statusMessage.isNotEmpty()) {
                Text(state.statusMessage, style = type.bodySmall, color = colors.text2, modifier = Modifier.testTag("logger-status-message"))
            }
            // A log opened from disk replaces the recording's samples, so its counts are no longer the saved log's.
            if (saved != null && state.openedLogVariables == null && state.pullSamples.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    RecordingCounts(state)
                    val found = remember(state.variables, state.pullSamples.size, state.minThrottleAngle, logHeaders) {
                        LogPulls.of(state.variables, state.pullSamples, state.minThrottleAngle, logHeaders) as? LogPulls.Result.Found
                    }
                    found?.let { Text(goodPulls(it.good), Modifier.testTag("logger-saved-pulls"), style = type.bodyMedium, color = colors.text2) }
                }
            }
            if (state.variables.isNotEmpty()) {
                LoggerTiles(state.variables, state.latestSample, gearHeaders(logHeaders))
                BoostChart(state.variables, state.pullSamples.ifEmpty { state.recentSamples })
            }
        }
    }
}

/** The clock and the row count of the running or just-saved recording. */
@Composable
internal fun RecordingCounts(state: LoggerUiState) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(LoggerChannels.clock(state.pullSamples), style = type.monoNumbers, color = colors.text, modifier = Modifier.testTag("logger-clock"))
        val rows = state.pullSamples.size
        Text(
            "${LoggerChannels.grouped(rows)} ${if (rows == 1) "row" else "rows"}",
            style = type.bodyMedium, color = colors.text2, modifier = Modifier.testTag("logger-rows"),
        )
    }
}

@Composable
private fun SavedActions(
    car: Car?,
    saved: RecordingSaveStatus.Saved,
    vm: LoggerViewModel,
    watch: RecordingCoordinator.Watch?,
    onOpenPlotter: ((String) -> Unit)?,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onOpenPlotter != null) {
            TqOutlineButton(
                "Plot in Dyno →", onClick = { onOpenPlotter(plotterLogId(saved)) },
                modifier = Modifier.testTag("logger-plot-saved"), size = TqButtonSize.MEDIUM,
            )
        }
        TqOutlineButton(
            "New log", onClick = { watch?.dismissSaved() },
            modifier = Modifier.testTag("logger-new-log"), size = TqButtonSize.MEDIUM,
        )
        if (car != null) ContinueDraftButton(car)
    }
}

/** "Continue Rev. n" back into the calibration of the car's open draft; nothing without one. */
@Composable
private fun ContinueDraftButton(car: Car) {
    val draftRepo = rememberDraftRepository()
    val draftCar by draftRepo.car.collectAsState()
    val draftState by draftRepo.state.collectAsState()
    val nav = LocalNavigationState.current
    val firstGroup = currentCarContext().module.workflow.calibrationGroups.firstOrNull()?.id
    val mine = draftCar?.takeIf { it.id == car.id } ?: return
    val draft = (draftState as? DraftState.Open)?.draft?.takeIf { it.carId == car.id } ?: return
    TqPrimaryButton(
        "Continue ${revLabel(draft.number)}",
        onClick = {
            draftRepo.open(mine)
            if (firstGroup != null) nav?.openGroup(firstGroup)
        },
        modifier = Modifier.testTag("logger-continue-draft"),
        size = TqButtonSize.MEDIUM,
    )
}

/** The id the Plotter knows a saved recording by. */
private fun plotterLogId(saved: RecordingSaveStatus.Saved): String =
    if (saved.revision == data.logs.RevisionLogStore.UNASSIGNED_REVISION) "logs/${saved.fileName}"
    else "R${saved.revision}/${saved.fileName}"
