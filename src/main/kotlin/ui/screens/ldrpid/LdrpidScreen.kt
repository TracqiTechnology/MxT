package ui.screens.ldrpid

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberCarLogLibrary
import di.rememberLdrpidViewModel
import di.rememberPidGainsViewModel
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.LabelledCheckbox
import ui.components.PageWithWriteBand
import ui.components.SharedAxisConfirmationText
import ui.components.rememberWriteTarget
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqSegmented
import ui.components.tq.TqViewPills
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.MxtDimens
import ui.theme.TqTheme
import java.util.Locale

internal fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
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
    val pidLogs = rememberToolLogs(LogTool.PID_GAINS)
    // Both views need run provenance. Only the pooled files feed the Boost Control proposal.
    val logsByRevision = remember(toolLogs?.logs, pidLogs?.logs) {
        (toolLogs?.logs.orEmpty() + pidLogs?.logs.orEmpty()).associate { it.file to it.revision }
    }
    val logLibrary = rememberCarLogLibrary()
    // Pooling can change the files while a write is being read back. The saved choice tracks the user's action.
    val logChoice = toolLogs?.let { Triple(logLibrary.getChoice(it.car.id, it.choiceKey), it.reloads, it.car.logRange) }
    var appliedLogChoice by remember(vm, toolLogs?.car?.id) { mutableStateOf(logChoice) }
    val nav = LocalNavigationState.current
    val openSetup: (() -> Unit)? = nav?.let { { it.openCarSection(CarSection.Setup) } }

    // The view model stays with the car; a question left open does not.
    DisposableEffect(vm) { onDispose { vm.dismissWrite(); vm.dismissSweepWrite(); vm.dismissFaultWrite() } }

    LaunchedEffect(vm, toolLogs?.signature, toolLogs?.available, logsByRevision, logChoice) {
        vm.onToolLogsChanged(
            signature = toolLogs?.signature,
            files = toolLogs?.files.orEmpty(),
            label = toolLogs?.label,
            hasLogs = toolLogs != null && toolLogs.logs.isNotEmpty(),
            logsByRevision = logsByRevision,
            availableRevisions = toolLogs?.available.orEmpty().filterValues { it.isNotEmpty() }.keys,
            userChangedLogs = appliedLogChoice != logChoice
        )
        appliedLogChoice = logChoice
    }
    LaunchedEffect(vm, state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(SUCCESS_SHOWN_MS)
            vm.clearWriteSuccessOutcome()
        }
    }
    LaunchedEffect(vm, state.faultWriteOutcome) {
        if (state.faultWriteOutcome is BinWriteOutcome.Success) {
            delay(SUCCESS_SHOWN_MS)
            vm.clearFaultWriteSuccess()
        }
    }

    state.pendingWrite?.let { ConfirmWrite(it, onConfirm = { vm.confirmWrite() }, onDismiss = vm::dismissWrite) }

    state.pendingSweepWrite?.let {
        ConfirmSweepWrite(it, onConfirm = { vm.confirmSweepWrite(writeTarget) }, onDismiss = vm::dismissSweepWrite)
    }

    state.pendingFaultWrite?.let {
        ConfirmFaultWrite(it, onConfirm = { vm.confirmFaultWrite() }, onDismiss = vm::dismissFaultWrite)
    }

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
            LaunchedEffect(gains, state.proposal?.sweepCurve, state.measuredBaselineEdits, state.tracking, state.fixedDuty?.pressureHpaPerUnit) {
                gains.onSweepChanged(state.pidSweepInputs())
            }
            LaunchedEffect(gains, state.fixedDuty, state.loggedRevisions) {
                gains.onRunContext(state.fixedDuty, state.loggedRevisions)
            }
            LaunchedEffect(gains, pidLogs?.signature, pidLogs?.pidOptimizerBlock) {
                gains.onToolLogsChanged(
                    pidLogs?.signature, pidLogs?.files.orEmpty(), pidLogs?.label,
                    pidLogs != null && pidLogs.logs.isNotEmpty(),
                    logsByRevision = pidLogs?.logs.orEmpty().associate { it.file to it.revision },
                    optimizerBlockReason = pidLogs?.pidOptimizerBlock,
                )
            }
            LaunchedEffect(gainsState.writeOutcome) {
                if (gainsState.writeOutcome is BinWriteOutcome.Success) {
                    delay(SUCCESS_SHOWN_MS)
                    gains.clearSuccessOutcome()
                }
            }
            PageWithWriteBand(
                modifier = Modifier.fillMaxSize().padding(MxtDimens.space4),
                band = { OscillationBand(gainsState, state, writeTarget, gains, pidLogs) }
            ) {
                BoostHeader(state, pidLogs, vm)
                Spacer(Modifier.height(12.dp))
                EmptyLogs(pidLogs)
                PidGainsView(
                    gainsState, display, gains, openSetup,
                    onOpenMeasured = { vm.selectView(BoostControlView.LINEARIZATION) }
                )
            }
        }
        BoostControlView.FAULTS -> PageWithWriteBand(
            modifier = Modifier.fillMaxSize().padding(MxtDimens.space4),
            band = { FaultsWriteBand(state, writeTarget, vm, toolLogs) }
        ) {
            views()
            EmptyLogs(toolLogs)
            FaultsView(state, vm)
        }
        BoostControlView.LINEARIZATION -> PageWithWriteBand(
            modifier = Modifier.fillMaxSize().padding(MxtDimens.space4),
            band = { FixedDutyBand(state, writeTarget, vm, toolLogs) }
        ) {
            views()
            MissingMaps(state, openSetup)
            EmptyLogs(toolLogs, state)
            KeptRows(state)
            Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space4)) {
                MeasuredBoostView(state, display, vm::selectRpmRow, vm::recomputeFromNonLinear)
                val runMaps = state.fixedDuty?.current
                if (runMaps?.baseBoost != null) {
                    FixedDutyMapView(state, vm, FixedDutyMap.BASE_BOOST, "KFDPVDPU", "ldrpid-kfdpvdpu", openSetup)
                }
                if (state.kfldrlPair != null) {
                    KfldrlView(state, vm::editKfldrl, vm::resetKfldrl)
                }
                if (runMaps?.kfldrlLowLift != null) {
                    BoostTwinMapView(
                        original = runMaps.kfldrlLowLift,
                        source = state.kfldrlPair?.let { pair -> state.kfldrlMap?.let { pair.first to it } },
                        title = "KFLDRL low lift",
                        tag = "ldrpid-kfldrl-lowlift",
                        openSetup = openSetup
                    )
                }
                if (state.kfldimxPair != null) {
                    KfldimxView(state, vm::editKfldimx, vm::resetKfldimx)
                }
                if (runMaps?.kfldimxLowLift != null) {
                    BoostTwinMapView(
                        original = runMaps.kfldimxLowLift,
                        source = state.kfldimxScaled?.let { pair -> state.kfldimxMap?.let { pair.first to it } },
                        title = "KFLDIMX low lift",
                        tag = "ldrpid-kfldimx-lowlift",
                        openSetup = openSetup
                    )
                }
                runMaps?.cut?.let { cut ->
                    FixedDutyMapView(
                        state, vm, FixedDutyMap.CUT,
                        cut.symbol, "ldrpid-${cut.symbol.lowercase(Locale.ROOT)}", openSetup
                    )
                }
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
            views = state.views,
            selected = state.view,
            onSelect = vm::selectView,
            label = { it.label },
            optionTag = { "ldrpid-view-${it.ordinal}" },
            modifier = Modifier.testTag("ldrpid-views")
        )
        val linView = state.view == BoostControlView.LINEARIZATION
        toolLogs?.let { ToolLogsBar(it, Modifier.widthIn(max = 640.dp), facts = state.ldrpidFacts.takeIf { linView }) }
        if (linView && state.rowsWithoutTans > 0) {
            Warning("${state.rowsWithoutTans} without tans", Modifier.testTag("ldrpid-without-tans"))
        }
        if (linView && state.rowsWithoutWarmCoolant > 0) {
            Warning("${state.rowsWithoutWarmCoolant} without warm coolant", Modifier.testTag("ldrpid-without-warm-coolant"))
        }
        if (linView && state.rowsWithoutBatteryVoltage > 0) {
            Warning("${state.rowsWithoutBatteryVoltage} without battery voltage", Modifier.testTag("ldrpid-without-battery-voltage"))
        }
        if (linView && state.proposal != null && state.ilimitWarnings.isNotEmpty()) {
            Warning(state.ilimitWarnings.joinToString(" · "), Modifier.testTag("ldrpid-ilimit-warning"))
        }
        if (linView) {
            TqOutlineButton(
                text = if (showOptions) "Hide options" else "Options",
                onClick = { showOptions = !showOptions },
                modifier = Modifier.testTag("ldrpid-options-toggle")
            )
        }
    }
    if (showOptions && state.view == BoostControlView.LINEARIZATION) {
        Spacer(Modifier.height(MxtDimens.space2))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MxtDimens.space4),
            verticalArrangement = Arrangement.spacedBy(MxtDimens.space2),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            MapChoices(state, vm)
            LabelledCheckbox("At 20 °C", state.correctAt20C, vm::setCorrectAt20C, Modifier.testTag("ldrpid-at-20c"))
            LabelledCheckbox(
                "Expand KFLDIMX axis past stock max", state.allowExpandKfldimxAxis, vm::setAllowExpandKfldimxAxis,
                Modifier.testTag("ldrpid-expand-kfldimx-axis")
            )
            LabelledCheckbox(
                "Filter spool transients", state.filterSpoolTransients, vm::setFilterSpoolTransients,
                Modifier.testTag("ldrpid-filter-transients")
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2)
            ) {
                Text("WG Spring", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
                TqPillField(
                    value = state.wastegateSpringPsiText,
                    onValueChange = vm::updateWastegateSpringPsi,
                    placeholder = "Auto",
                    trailing = { Text("psi", style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3) },
                    modifier = Modifier.width(150.dp).testTag("ldrpid-wg-spring-psi")
                )
            }
        }
    }
    state.consistencyWarning?.let { Warning(it) }
    state.skippedNote?.let { Warning(it, Modifier.testTag("ldrpid-skipped-logs")) }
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
    Row(
        modifier.semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusDot(StatusKind.Warn)
        Text(text, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text)
    }
}

/** What the maps are read with: how KFLDRL takes the linearization, and which of the file's KFLDIMX axes holds. */
@Composable
internal fun MapChoices(state: LdrpidUiState, vm: LdrpidViewModel) {
    if (state.showsBoostStrategy) BoostStrategyChoice(state.feedForward, vm::setFeedForward, "ldrpid")
    LabelledCheckbox(
        "Invert through KFLDRL", state.invertThroughKfldrl, vm::setInvertThroughKfldrl,
        Modifier.testTag("ldrpid-invert-kfldrl")
    )
    SteadyDutyChoice(state, vm)
    KfldimxAxisChoice(state, vm::chooseKfldimxAxis)
}

/** The car's boost control: the tuner's choice. */
@Composable
internal fun BoostStrategyChoice(feedForward: Boolean, onSelect: (Boolean) -> Unit, tag: String) {
    TqSegmented(
        options = listOf(false, true),
        selected = feedForward,
        onSelect = onSelect,
        label = { if (it) "Feed-forward" else "Bosch PID" },
        optionTag = { "$tag-strategy-${if (it) "feed-forward" else "bosch-pid"}" },
    )
}

/** KFLDIMX from the duty the pulls on target held, instead of the linearization. Off where it would change nothing. */
@Composable
private fun SteadyDutyChoice(state: LdrpidUiState, vm: LdrpidViewModel) {
    LabelledCheckbox(
        "KFLDIMX from steady duty", state.kfldimxFromSteadyDuty, vm::setKfldimxFromSteadyDuty,
        Modifier.testTag("ldrpid-kfldimx-steady-duty"), enabled = state.steadyDutyApplies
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
    if (!state.binLoaded || state.binReading) return
    if (state.kfldrlPair == null) MapNotInDefinition("KFLDRL", onOpenSetup)
    if (state.kfldimxPair == null) MapNotInDefinition("KFLDIMX", onOpenSetup)
}

@Composable
private fun EmptyLogs(toolLogs: ToolLogs?, state: LdrpidUiState? = null) {
    val text = when {
        toolLogs == null || (toolLogs.logs.isEmpty() && toolLogs.available.values.all { it.isEmpty() }) -> "No logs yet"
        toolLogs.logs.isEmpty() -> "No logs selected"
        // After a write the tables of the old BIN are gone until the logs are read again.
        state != null && state.proposal == null && !state.showProgress && state.writeBlockReason == null &&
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
