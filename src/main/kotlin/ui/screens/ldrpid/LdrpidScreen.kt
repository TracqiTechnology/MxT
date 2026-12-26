package ui.screens.ldrpid

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberLdrpidViewModel
import di.rememberPidGainsViewModel
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.LabelledCheckbox
import ui.components.PageWithWriteBand
import ui.components.SharedAxisConfirmationText
import ui.components.WriteBand
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqViewPills
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

private const val SUCCESS_SHOWN_MS = 3000L

/**
 * The Boost Control page: the boost the logs measured, the KFLDRL and KFLDIMX made from it, how well the car tracked
 * its request, and the closed-loop gains. Each view is in a file of its own.
 */
@Composable
fun LdrpidScreen(viewModel: LdrpidViewModel? = null, pidGainsViewModel: PidGainsViewModel? = null) {
    val vm = viewModel ?: rememberLdrpidViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.LDRPID)
    val nav = LocalNavigationState.current
    val openSetup: (() -> Unit)? = nav?.let { { it.openCarSection(CarSection.Setup) } }

    LaunchedEffect(toolLogs?.signature) {
        vm.onToolLogsChanged(
            signature = toolLogs?.signature,
            files = toolLogs?.files.orEmpty(),
            label = toolLogs?.label,
            hasLogs = toolLogs != null && toolLogs.logs.isNotEmpty()
        )
    }
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(SUCCESS_SHOWN_MS)
            vm.clearWriteSuccessOutcome()
        }
    }

    state.pendingWrite?.let { ConfirmWrite(it, onConfirm = { vm.confirmWrite() }, onDismiss = vm::dismissWrite) }

    val display = if (state.absoluteBoost) BoostDisplay.MBAR_ABSOLUTE else BoostDisplay.PSI_OVER_AMBIENT
    val views: @Composable ColumnScope.() -> Unit = {
        BoostHeader(state, toolLogs, vm)
        Spacer(Modifier.height(12.dp))
    }

    when (state.view) {
        BoostControlView.PID_GAINS -> {
            val gains = pidGainsViewModel ?: rememberPidGainsViewModel()
            val gainsState by gains.uiState.collectAsState()
            LaunchedEffect(gains, state.kfldimxAxisChoice) { gains.onKfldimxAxisChoice(state.kfldimxAxisChoice) }
            LaunchedEffect(gains, toolLogs?.signature) {
                gains.onToolLogsChanged(
                    toolLogs?.signature, toolLogs?.files.orEmpty(), toolLogs?.label,
                    toolLogs != null && toolLogs.logs.isNotEmpty()
                )
            }
            LaunchedEffect(gainsState.writeOutcome) {
                if (gainsState.writeOutcome is BinWriteOutcome.Success) {
                    delay(SUCCESS_SHOWN_MS)
                    gains.clearSuccessOutcome()
                }
            }
            val names = gainsState.writes.map { it.first.tableName }.ifEmpty { gainsState.maps.values.map { it.first.tableName } }
            PageWithWriteBand(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                band = {
                    WriteBand(
                        title = names.joinToString(" · ").ifEmpty { "PID gains" },
                        what = if (names.size > 1) "${names.size} maps" else names.firstOrNull() ?: "PID gains",
                        target = writeTarget,
                        onWrite = { gains.requestWrite(writeTarget) },
                        modifier = Modifier.testTag("ldrpid-pid-write-band"),
                        enabled = gainsState.writes.isNotEmpty(),
                        reason = gainsState.writeBlockReason,
                        status = gainsState.writeOutcome.toWriteStatus()
                    )
                }
            ) {
                views()
                EmptyLogs(state, toolLogs)
                PidGainsView(gainsState, display, gains, openSetup)
            }
        }
        BoostControlView.TRACKING -> Column(
            Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState())
        ) {
            views()
            MissingMaps(state, openSetup)
            EmptyLogs(state, toolLogs)
            if (state.logDiagnostics.isNotEmpty()) TrackingView(state, display)
        }
        else -> PageWithWriteBand(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            band = { BoostWriteBand(state, writeTarget, vm) }
        ) {
            views()
            // The band hides its choices when it cannot write; they still change what is on the page.
            if (state.writeBlockReason != null || !writeTarget.isWritable) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) { MapChoices(state, vm) }
            }
            MissingMaps(state, openSetup)
            EmptyLogs(state, toolLogs)
            KeptRows(state)
            when (state.view) {
                BoostControlView.MEASURED -> MeasuredBoostView(state, display, vm::selectRpmRow, vm::recomputeFromNonLinear)
                BoostControlView.KFLDRL -> KfldrlView(state, vm::editKfldrl, vm::resetKfldrl)
                else -> KfldimxView(state, vm::editKfldimx, vm::resetKfldimx)
            }
        }
    }
}

/** The views, the logs they read, what was left out of them, and the choices the calculation takes. */
@Composable
private fun BoostHeader(state: LdrpidUiState, toolLogs: ToolLogs?, vm: LdrpidViewModel) {
    var showOptions by remember { mutableStateOf(false) }
    state.writeBlockReason?.let { reason ->
        Warning(reason, Modifier.testTag("ldrpid-platform-unsupported"))
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically
    ) {
        TqViewPills(
            views = BoostControlView.entries,
            selected = state.view,
            onSelect = vm::selectView,
            label = { it.label },
            dividerBefore = { it == BoostControlView.TRACKING },
            optionTag = { "ldrpid-view-${it.ordinal}" },
            modifier = Modifier.testTag("ldrpid-views")
        )
        toolLogs?.let { ToolLogsBar(it, Modifier.widthIn(max = 640.dp), facts = state.ldrpidFacts) }
        if (state.rowsWithoutTans > 0) {
            Warning("${state.rowsWithoutTans} without tans", Modifier.testTag("ldrpid-without-tans"))
        }
        TqOutlineButton(
            text = if (showOptions) "Hide options" else "Options",
            onClick = { showOptions = !showOptions },
            modifier = Modifier.testTag("ldrpid-options-toggle")
        )
    }
    if (showOptions) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            LabelledCheckbox("At 20 °C", state.correctAt20C, vm::setCorrectAt20C, Modifier.testTag("ldrpid-at-20c"))
            LabelledCheckbox(
                "Expand KFLDIMX axis past stock max", state.allowExpandKfldimxAxis, vm::setAllowExpandKfldimxAxis,
                Modifier.testTag("ldrpid-expand-kfldimx-axis")
            )
            LabelledCheckbox(
                "Filter spool transients", state.filterSpoolTransients, vm::setFilterSpoolTransients,
                Modifier.testTag("ldrpid-filter-transients")
            )
            OutlinedTextField(
                value = state.wastegateSpringPsiText,
                onValueChange = vm::updateWastegateSpringPsi,
                label = { Text("WG Spring (psi)") },
                placeholder = { Text("Auto") },
                singleLine = true,
                modifier = Modifier.width(150.dp).testTag("ldrpid-wg-spring-psi")
            )
        }
    }
    state.consistencyWarning?.let { Warning(it) }
    if (state.showProgress) {
        LinearProgressIndicator(
            progress = { if (state.progressMax > 0) state.progressValue.toFloat() / state.progressMax.toFloat() else 0f },
            modifier = Modifier.width(200.dp).height(6.dp)
        )
    }
    if (state.logDirName.startsWith("Error")) {
        Text(
            text = state.logDirName,
            modifier = Modifier.testTag("ldrpid-log-status"),
            style = TqTheme.typography.bodySmall,
            color = TqTheme.colors.coral
        )
    }
}

@Composable
private fun Warning(text: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusDot(StatusKind.Warn)
        Text(text, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text)
    }
}

/** What the maps are read with: how KFLDRL takes the linearization, and which of the file's KFLDIMX axes holds. */
@Composable
private fun MapChoices(state: LdrpidUiState, vm: LdrpidViewModel) {
    LabelledCheckbox(
        "Invert through KFLDRL", state.invertThroughKfldrl, vm::setInvertThroughKfldrl,
        Modifier.testTag("ldrpid-invert-kfldrl")
    )
    SteadyDutyChoice(state, vm)
    KfldimxAxisChoice(state, vm::chooseKfldimxAxis)
}

/** KFLDIMX from the duty the pulls on target held, instead of the linearization. Off where it would change nothing. */
@Composable
private fun SteadyDutyChoice(state: LdrpidUiState, vm: LdrpidViewModel) {
    val label = "KFLDIMX from steady duty"
    val tag = Modifier.testTag("ldrpid-kfldimx-steady-duty")
    if (state.steadyDutyApplies) {
        LabelledCheckbox(label, state.kfldimxFromSteadyDuty, vm::setKfldimxFromSteadyDuty, tag)
    } else {
        Row(
            tag.semantics(mergeDescendants = true) {
                role = Role.Checkbox
                toggleableState = ToggleableState(state.kfldimxFromSteadyDuty)
                disabled()
            }.heightIn(min = 44.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(state.kfldimxFromSteadyDuty, onCheckedChange = null, enabled = false)
            Text(label, style = MaterialTheme.typography.bodySmall, color = TqTheme.colors.text2)
        }
    }
}

@Composable
private fun BoostWriteBand(state: LdrpidUiState, writeTarget: WriteTarget, vm: LdrpidViewModel) {
    val names = listOfNotNull("KFLDRL".takeIf { state.writesKfldrl }, "KFLDIMX".takeIf { state.writesKfldimx })
        .ifEmpty { listOf("KFLDRL", "KFLDIMX") }
    WriteBand(
        title = names.joinToString(" · "),
        what = if (names.size > 1) "${names.size} maps" else names.single(),
        target = writeTarget,
        onWrite = { vm.requestWrite(writeTarget) },
        modifier = Modifier.testTag("ldrpid-write-band"),
        enabled = state.canWrite,
        reason = state.writeBlockReason,
        status = state.writeOutcome.toWriteStatus(),
        options = {
            if (state.proposes(BoostMap.KFLDRL)) {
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
            MapChoices(state, vm)
        }
    )
}

@Composable
private fun ConfirmWrite(pending: LdrpidPendingWrite, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val (plan, warnings) = when (pending) {
        is LdrpidPendingWrite.Kfldrl -> null to emptyList()
        is LdrpidPendingWrite.Kfldimx -> pending.plan to pending.axisWarnings
        is LdrpidPendingWrite.Both -> pending.kfldimx to pending.axisWarnings
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pending.title) },
        text = {
            if (plan == null) Text(pending.message)
            else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SharedAxisConfirmationText(
                    baseText = pending.message,
                    impacts = plan.impacts,
                    listedMapsResampled = plan.listedMapsResampled,
                    listEntries = plan.listEntries
                )
                warnings.forEach { warning ->
                    Text(
                        warning,
                        modifier = Modifier.testTag("ldrpid-kfldimx-write-axis-warning"),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(if (plan?.impacts.orEmpty().isNotEmpty()) "Write anyway" else "Yes") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("No") }
        }
    )
}

/** "<map> is not in this definition", with the way to the page where one is picked. */
@Composable
internal fun MapNotInDefinition(map: String, onOpenSetup: (() -> Unit)?) {
    Row(
        Modifier.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("$map is not in this definition", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text)
        if (onOpenSetup != null) {
            TqOutlineButton("Open Setup", onOpenSetup, Modifier.testTag("ldrpid-open-setup-${map.lowercase()}"))
        }
    }
}

@Composable
private fun MissingMaps(state: LdrpidUiState, onOpenSetup: (() -> Unit)?) {
    if (state.kfldrlPair == null) MapNotInDefinition("KFLDRL", onOpenSetup)
    if (state.kfldimxPair == null) MapNotInDefinition("KFLDIMX", onOpenSetup)
}

@Composable
private fun EmptyLogs(state: LdrpidUiState, toolLogs: ToolLogs?) {
    val text = when {
        toolLogs == null || (toolLogs.logs.isEmpty() && toolLogs.available.values.all { it.isEmpty() }) -> "No logs yet"
        toolLogs.logs.isEmpty() -> "No logs selected"
        // After a write the tables of the old BIN are gone until the logs are read again.
        state.proposal == null && !state.showProgress && state.writeBlockReason == null &&
            state.kfldrlPair != null && state.kfldimxPair != null && !state.logDirName.startsWith("Error") ->
            "Load log data to generate maps."
        else -> return
    }
    Text(
        text, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2,
        modifier = Modifier.padding(vertical = 8.dp).testTag("ldrpid-empty")
    )
}

/** The rows the linearization left as they were, and why. */
@Composable
private fun KeptRows(state: LdrpidUiState) {
    for ((tag, note) in state.keptRows) {
        Text(
            text = note,
            style = TqTheme.typography.bodySmall,
            color = TqTheme.colors.text2,
            modifier = Modifier.padding(bottom = 4.dp).testTag(tag)
        )
    }
}
