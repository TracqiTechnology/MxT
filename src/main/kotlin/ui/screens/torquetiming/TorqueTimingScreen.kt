package ui.screens.torquetiming

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberTorqueTimingViewModel
import domain.model.me7.MonitorMap
import domain.model.me7.MonitorTable
import domain.port.BinWriteOutcome
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.delay
import ui.components.MapSwitchPicker
import ui.components.BinWriteStatus
import ui.components.WriteStatusLine
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.PageWithWriteBand
import ui.components.SharedAxisConfirmationText
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.rememberWriteTarget
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqChip
import ui.components.tq.TqLink
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.components.tq.TqViewPills
import ui.components.writeQuestion
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import ui.screens.kfmiop.ClearWrittenMonitors
import ui.screens.kfmiop.KfmiopUiMapper
import ui.screens.kfzw.toWriteStatus
import ui.screens.kfmiop.KfmiopHandoff
import ui.screens.kfmiop.keptRowsText
import ui.screens.logs.LogTool
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Unified Torque & Timing calibration screen (`TorqueTiming`, `Med17TorqueTiming`, `KfmiopMonitor`).
 *
 * Merges `KFMIOP`/`KFMIRL`, `KFZWOP`/`KFZWOP2`, `KFZW`/`KFZW2`, `Knock`, and `Torque Monitor`
 * onto one page with one pinned [WriteBand] and one atomic `writeBatchToDraft` commit.
 */
@Composable
fun TorqueTimingScreen(
    navState: NavigationState? = LocalNavigationState.current,
    viewModel: TorqueTimingViewModel? = null,
    initialPill: TorqueTimingPill? = null,
) {
    val vm = viewModel ?: rememberTorqueTimingViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val colors = TqTheme.colors

    var showKfmiopPicker by remember { mutableStateOf(false) }
    var showKfmirlPicker by remember { mutableStateOf(false) }
    var showKfzwopPicker by remember { mutableStateOf(false) }
    var showKfzwPicker by remember { mutableStateOf(false) }
    var pendingMonitorWrite by remember { mutableStateOf<Pair<MonitorTable, WriteTarget>?>(null) }

    // Synchronize initial pill from explicit parameter or NavigationState.
    val navView = navState?.shownView(CalibrationStepId.TORQUE_TIMING)
    // Once per request, as soon as its pill is offered: a reload changes which pills there are, and must not
    // take the tuner back from the one they picked since.
    var requestShown by remember(initialPill, navView) { mutableStateOf(false) }
    LaunchedEffect(initialPill, navView, state.visibleLeadingPills, state.showTorqueMonitorPill) {
        val target = initialPill ?: pillFromViewLabel(navView, state) ?: return@LaunchedEffect
        val offered = target in state.visibleLeadingPills ||
            target == TorqueTimingPill.TORQUE_MONITOR && state.showTorqueMonitorPill
        if (!requestShown && offered) {
            requestShown = true
            vm.selectPill(target)
        }
    }

    // Load MED17 PLSOL/KFMIOP envelope logs when the family supports adaptive VE modeling.
    val med17Logs = if (state.kfmiopState.usesAdaptiveVeModel) rememberToolLogs(LogTool.PLSOL) else null
    LaunchedEffect(med17Logs?.signature) {
        vm.kfmiop?.syncMed17Logs(med17Logs?.signature, med17Logs?.files.orEmpty())
    }

    // Signal Chain's KFMIOP goes when its logs change, wherever that was done.
    val chainLogs = if (state.kfmiopState.handoff != null) rememberToolLogs(LogTool.OPTIMIZER) else null
    LaunchedEffect(chainLogs?.selection, state.kfmiopState.handoff) {
        chainLogs?.let { vm.onSignalChainLogs(it.selection) }
    }

    // Load knock retard logs for the Knock pill (and table overlays).
    val knockLogs = rememberToolLogs(LogTool.KFZW)
    LaunchedEffect(
        knockLogs?.signature,
        state.activePill,
        state.kfzwState.useMultiSwitchMode,
        state.kfzwState.activeSwitchIndex,
        // Knock is binned on the breakpoints that would be written.
        state.kfzwState.outputKfzw?.let { it.xAxis.toList() to it.yAxis.toList() },
        state.kfzwState.switchOutputs.values.map { it.second.xAxis.toList() to it.second.yAxis.toList() },
    ) {
        vm.kfzw?.refreshKnockOverlay(knockLogs?.files.orEmpty())
    }

    // Clear "Written successfully" notices after a short pause.
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }
    ClearWrittenMonitors(state.monitorOutcomes, vm::clearSuccessMonitorOutcome)

    // Map picker dialogs
    if (showKfmiopPicker) {
        MapPickerDialog(
            title = "Select ${state.kfmiopLabel} Map",
            tableDefinitions = state.kfmiopState.tableDefinitions,
            initialValue = state.kfmiopState.kfmiopPair?.first,
            onSelected = { vm.selectKfmiopMap(it) },
            onDismiss = { showKfmiopPicker = false },
            initialFilter = state.kfmiopLabel,
        )
    }
    if (showKfmirlPicker) {
        MapPickerDialog(
            title = "Select ${state.kfmirlLabel} Map",
            tableDefinitions = state.kfmiopState.tableDefinitions,
            initialValue = state.kfmiopState.kfmirl.pair?.first,
            onSelected = { vm.selectKfmirlMap(it) },
            onDismiss = { showKfmirlPicker = false },
            initialFilter = state.kfmirlLabel,
        )
    }
    if (showKfzwopPicker) {
        MapPickerDialog(
            title = "Select ${state.kfzwopLabel} Map",
            tableDefinitions = state.kfzwopState.tableDefinitions,
            initialValue = state.kfzwopState.kfzwopPair?.first,
            onSelected = { vm.selectKfzwopMap(it) },
            onDismiss = { showKfzwopPicker = false },
            initialFilter = state.kfzwopLabel,
        )
    }
    if (showKfzwPicker) {
        MapPickerDialog(
            title = "Select KFZW Map",
            tableDefinitions = state.kfzwState.tableDefinitions,
            initialValue = state.kfzwState.kfzwPair?.first,
            onSelected = { vm.selectKfzwMap(it) },
            onDismiss = { showKfzwPicker = false },
            initialFilter = "KFZW",
        )
    }

    // Unified merged batch confirmation dialog
    state.pendingWrite?.let { pending ->
        TorqueTimingConfirmDialog(
            pending = pending,
            onConfirm = { vm.confirmWrite() },
            onDismiss = { vm.dismissWrite() },
        )
    }

    // Standalone Torque Monitor confirmation dialog
    pendingMonitorWrite?.takeIf { it.first in state.monitorTables }?.let { (table, asked) ->
        AlertDialog(
            onDismissRequest = { pendingMonitorWrite = null },
            containerColor = colors.plate1,
            title = {
                Text(
                    asked.writeQuestion(table.definition.tableName),
                    style = TqTheme.typography.titleMedium,
                    color = colors.text,
                )
            },
            text = {
                Text(
                    "${table.changedCells} cell(s) change.",
                    style = TqTheme.typography.bodyMedium,
                    color = colors.text2,
                )
            },
            confirmButton = {
                TqPrimaryButton(
                    text = "Yes",
                    onClick = {
                        val chosen = table
                        pendingMonitorWrite = null
                        vm.writeMonitor(chosen, asked)
                    },
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("write-confirm-yes"),
                )
            },
            dismissButton = {
                TqOutlineButton(
                    text = "No",
                    onClick = { pendingMonitorWrite = null },
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("write-confirm-no"),
                )
            },
        )
    }

    val allPills = remember(state.visibleLeadingPills, state.showTorqueMonitorPill) {
        if (state.showTorqueMonitorPill) state.visibleLeadingPills + TorqueTimingPill.TORQUE_MONITOR
        else state.visibleLeadingPills
    }

    val selectPill: (TorqueTimingPill) -> Unit = { pill ->
        vm.selectPill(pill)
        navState?.selectStepView(CalibrationStepId.TORQUE_TIMING, state.pillLabel(pill))
    }

    val onOpenSetup: () -> Unit = { navState?.navigateToCar(CarSection.Setup) }

    val openPicker: () -> Unit = {
        when (state.activePill) {
            TorqueTimingPill.KFMIOP, TorqueTimingPill.TORQUE_MONITOR -> showKfmiopPicker = true
            TorqueTimingPill.KFMIRL -> showKfmirlPicker = true
            TorqueTimingPill.KFZWOP, TorqueTimingPill.KFZWOP2 -> showKfzwopPicker = true
            TorqueTimingPill.KFZW, TorqueTimingPill.KFZW2, TorqueTimingPill.KNOCK -> showKfzwPicker = true
        }
    }

    PageWithWriteBand(
        modifier = Modifier.fillMaxSize().testTag("torque-timing-page"),
        band = {
            TorqueTimingWriteBand(
                state = state,
                writeTarget = writeTarget,
                knockPending = knockLogs?.readingFiles == true || (knockLogs?.files.orEmpty().isNotEmpty() &&
                    state.kfzwState.activeKnockTarget != null && !state.kfzwState.knockIsRead),
                onWriteBatch = { vm.requestWrite(writeTarget) },
                onWriteMonitor = { pendingMonitorWrite = it to writeTarget },
                onKnockMarginChange = { vm.kfzw?.setKnockMarginFactor(it) },
                onPickKnockSwitches = { vm.kfzw?.pickKnockSwitches(it) },
                onSetKnockAllSwitches = { vm.kfzw?.setKnockAllSwitches(it) },
            )
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top Target & Axes Plate (hidden only on Knock pill).
            if (state.activePill != TorqueTimingPill.KNOCK) {
                TargetAndAxesPlate(state = state, vm = vm)
            }

            // View Pills bar (Torque Monitor sits after the hairline divider with mismatch StatusDot).
            TqViewPills(
                views = allPills,
                selected = state.activePill,
                onSelect = selectPill,
                label = { state.pillLabel(it) },
                dividerBefore = { it == TorqueTimingPill.TORQUE_MONITOR },
                trailing = { pill ->
                    if (pill == TorqueTimingPill.TORQUE_MONITOR && state.monitorHasMismatch) {
                        StatusDot(StatusKind.Bad, size = 6.dp)
                    }
                },
                optionTag = { "torque-timing-pill-${it.name.lowercase()}" },
                modifier = Modifier.fillMaxWidth().testTag("torque-timing-pills"),
            )

            // The torque map's pill names every map that does not fit, an optimal timing pill its own: KFZW_UM.
            val monitorOff = state.monitorTables.filter { it.changedCells > 0 }.filter {
                when (state.activePill) {
                    TorqueTimingPill.KFMIOP -> true
                    TorqueTimingPill.KFZWOP, TorqueTimingPill.KFZWOP2 -> it.map == MonitorMap.KFZW_UM
                    else -> false
                }
            }
            if (monitorOff.isNotEmpty()) {
                val page = if (state.activePill == TorqueTimingPill.KFMIOP) "kfmiop" else "kfzwop"
                MonitorMismatchNotice(page, monitorOff, onShow = {
                    vm.selectMonitorMap(monitorOff.first().map)
                    selectPill(TorqueTimingPill.TORQUE_MONITOR)
                })
            }

            state.kfmiopState.handoff?.takeIf { state.kfmiopState.handedOver && state.activePill != TorqueTimingPill.KNOCK }?.let {
                SignalChainKfmiopNotice(it, state.kfmiopState.mapLabel, onTakeBack = vm::takeBackSignalChainKfmiop)
            }

            // Active Pill Content
            when (state.activePill) {
                TorqueTimingPill.KNOCK -> TorqueTimingKnockView(
                    state = state,
                    toolLogs = knockLogs,
                    onOpenSetup = onOpenSetup,
                )
                TorqueTimingPill.TORQUE_MONITOR -> TorqueTimingMonitorView(
                    state = state,
                    onSelectMap = vm::selectMonitorMap,
                    onOpenSetup = onOpenSetup,
                )
                else -> TorqueTimingMapContent(
                    state = state,
                    vm = vm,
                    onSelectMap = openPicker,
                    onOpenSetup = onOpenSetup,
                )
            }
        }
    }
}

private fun pillFromViewLabel(view: String?, state: TorqueTimingUiState): TorqueTimingPill? {
    if (view == null) return null
    val trimmed = view.trim()
    val all = if (state.showTorqueMonitorPill) state.visibleLeadingPills + TorqueTimingPill.TORQUE_MONITOR
    else state.visibleLeadingPills
    return all.firstOrNull { state.pillLabel(it).equals(trimmed, ignoreCase = true) }
}

/** Says that the calculated KFMIOP is Signal Chain's, and which rows it could not raise. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SignalChainKfmiopNotice(handoff: KfmiopHandoff, mapLabel: String, onTakeBack: () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().testTag("torque-timing-from-signal-chain"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Kicker("From Signal Chain")
        keptRowsText(handoff, mapLabel)?.let {
            Text(it, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.warn,
                modifier = Modifier.testTag("torque-timing-kept-rows"))
        }
        TqLink("Take back", onClick = onTakeBack, modifier = Modifier.testTag("torque-timing-take-back"))
    }
}

/** Names the monitoring maps that do not fit the file: KFMI_UM left behind cuts fuel at part throttle. */
@Composable
private fun MonitorMismatchNotice(page: String, off: List<MonitorTable>, onShow: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("$page-monitor-warning"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(StatusKind.Bad, size = 8.dp)
        Text(
            text = "The torque monitor doesn't match this file: ${off.joinToString { it.map.name }}.",
            style = TqTheme.typography.bodySmall,
            color = TqTheme.colors.bad,
            modifier = Modifier.weight(1f).testTag("$page-monitor-warning-text"),
        )
        TqOutlineButton(text = "Show", onClick = onShow, modifier = Modifier.testTag("$page-monitor-show"))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TargetAndAxesPlate(
    state: TorqueTimingUiState,
    vm: TorqueTimingViewModel,
) {
    val colors = TqTheme.colors
    val iop = state.kfmiopState
    val analyzedResult = iop.kfmiopResult
    val isScalar = iop.isScalar
    val currentMapText = analyzedResult?.let { KfmiopUiMapper.analyzedPressureText(it.maxMapSensorPressure) }.orEmpty()
    val currentBoostText = analyzedResult?.let { KfmiopUiMapper.analyzedPressureText(it.maxBoostPressure) }.orEmpty()
    val currentScalarText = if (iop.currentScalarValue > 0.0) String.format(Locale.ROOT, "%.1f", iop.currentScalarValue) else "—"
    val currentMdnormText = iop.currentMdnormNm?.let(KfmiopUiMapper::formatMdnorm) ?: "—"

    Plate(
        modifier = Modifier.fillMaxWidth().testTag("torque-timing-top-plate"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                // Left column: Current (Analyzed)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Kicker("Current (Analyzed)")
                        if (iop.hack5120) {
                            TqChip("5120", ChipKind.Warn, small = true, modifier = Modifier.testTag("kfmiop-5120-badge"))
                        }
                    }
                    if (isScalar) {
                        AnalyzedValueRow("Max Load", currentScalarText, "%")
                        AnalyzedValueRow("Boost Pressure Max (absolute)", currentBoostText, "mbar")
                    } else {
                        AnalyzedValueRow("MAP Sensor Max", currentMapText, "mbar", "kfmiop-current-map-pressure")
                        AnalyzedValueRow("Boost Pressure Max", currentBoostText, "mbar", "kfmiop-current-boost-pressure")
                    }
                    if (iop.supportsMdnormScaling && iop.mdnormPair != null) {
                        AnalyzedValueRow("MDNORM", currentMdnormText, "Nm")
                    }
                }

                // Vertical hairline divider
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(if (iop.supportsMdnormScaling && iop.mdnormPair != null) 128.dp else 88.dp)
                        .background(colors.line),
                )

                // Right column: Target (Desired)
                Column(
                    modifier = Modifier.weight(1.2f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Wraps at narrow widths, where the button and the checkbox do not fit beside the heading.
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Kicker("Target (Desired)")
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (iop.userActedOnKfmiop && !iop.keepKfmiop) {
                                TqOutlineButton(
                                    text = "Reset Target",
                                    onClick = vm::resetTargetToCurrent,
                                    size = TqButtonSize.SMALL,
                                    modifier = Modifier.testTag("torque-timing-reset-target"),
                                )
                            }
                            if (!isScalar && iop.kfmiopPair != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Checkbox(
                                        checked = iop.keepKfmiop,
                                        onCheckedChange = vm::setKeepKfmiop,
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = colors.violet,
                                            uncheckedColor = colors.text3,
                                            checkmarkColor = colors.bg,
                                        ),
                                        modifier = Modifier.testTag("kfmiop-keep"),
                                    )
                                    Text(
                                        text = "Keep ${state.kfmiopLabel} as it is",
                                        style = TqTheme.typography.bodySmall,
                                        color = colors.text,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }

                    if (isScalar) {
                        TargetFieldRow(
                            label = "Max Load",
                            value = iop.editedScalarValue,
                            unit = "%",
                            onValueChange = vm::updateEditedScalarValue,
                            tag = "kfmiop-scalar-value",
                            enabled = iop.kfmiopMapConfigured && iop.platformWriteBlockedReason == null,
                            trailing = iop.suggestedScalarLoad?.let { sug ->
                                {
                                    TqOutlineButton(
                                        text = "Use ${String.format(Locale.ROOT, "%.1f", sug)}%",
                                        onClick = vm::applySuggestedScalarLoad,
                                        size = TqButtonSize.SMALL,
                                        modifier = Modifier.testTag("kfmiop-scalar-use-suggested"),
                                    )
                                }
                            },
                        )
                        TargetFieldRow(
                            label = "Boost Pressure Max (absolute)",
                            value = iop.scalarBoostPressureInput,
                            unit = "mbar",
                            onValueChange = { vm.kfmiop?.updateScalarBoostPressureInput(it) },
                            tag = "kfmiop-scalar-boost-input",
                            enabled = iop.kfmiopMapConfigured,
                        )
                    } else {
                        TargetFieldRow(
                            label = "MAP Sensor Max",
                            value = iop.desiredMaxMapPressure,
                            unit = "mbar",
                            onValueChange = vm::updateDesiredMaxMapPressure,
                            tag = "kfmiop-target-map-pressure",
                            enabled = !iop.keepKfmiop && iop.kfmiopMapConfigured && iop.platformWriteBlockedReason == null,
                        )
                        TargetFieldRow(
                            label = "Boost Pressure Max",
                            value = iop.desiredMaxBoostPressure,
                            unit = "mbar",
                            onValueChange = vm::updateDesiredMaxBoostPressure,
                            tag = "kfmiop-target-boost-pressure",
                            enabled = !iop.keepKfmiop && iop.kfmiopMapConfigured && iop.platformWriteBlockedReason == null,
                        )
                    }

                    if (iop.supportsMdnormScaling && iop.mdnormPair != null) {
                        TargetFieldRow(
                            label = "MDNORM",
                            value = iop.targetMdnormText,
                            unit = "Nm",
                            onValueChange = vm::updateTargetMdnormText,
                            tag = "kfmiop-target-mdnorm",
                            enabled = !iop.keepKfmiop,
                            trailing = if (iop.needsHigherMdnorm && iop.recommendedMdnormNm > (iop.currentMdnormNm ?: 0.0) + 0.5) {
                                {
                                    TqOutlineButton(
                                        text = "Auto-fit (${iop.recommendedMdnormNm.roundToInt()} Nm)",
                                        onClick = vm::autoFitMdnorm,
                                        size = TqButtonSize.SMALL,
                                        modifier = Modifier.testTag("kfmiop-mdnorm-autofit"),
                                    )
                                }
                            } else null,
                        )
                    }
                }
            }

            // MED17 PLSOL model toggle & WOT log envelope actions (when available).
            if (iop.usesAdaptiveVeModel) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    TqSegmented(
                        options = listOf(false, true),
                        selected = iop.useMed17PlsolModel,
                        onSelect = vm::setUseMed17PlsolModel,
                        label = {
                            if (it) {
                                "MED17 PLSOL (fupsrls=%.4f, pbrints=%.0f)".format(Locale.ROOT, iop.med17Fupsrls, iop.med17Pbrints)
                            } else "Standard (KFURL 0.106)"
                        },
                        optionTag = { if (it) "kfmiop-med17-plsol-toggle" else "kfmiop-model-standard" },
                    )
                    iop.loggedEnvelope?.let { env ->
                        val ceilings = buildString {
                            if (env.exceedsCurrentLoadCeiling) append(" · EXCEEDS BIN LOAD CEILING")
                            if (env.exceedsCurrentRpmCeiling) append(" · EXCEEDS BIN RPM CEILING")
                        }
                        Text(
                            text = "Logged WOT (%d pts): peak %.1f%% load · %.0f mbar abs · %.0f RPM%s".format(
                                Locale.ROOT, env.wotSampleCount, env.peakLoadPercent, env.peakBoostMbarAbs, env.peakRpm, ceilings,
                            ),
                            style = TqTheme.typography.bodySmall,
                            color = if (ceilings.isEmpty()) colors.text2 else colors.warn,
                            modifier = Modifier.testTag("kfmiop-log-envelope-summary"),
                        )
                        env.meanFupsrls?.let { fupsrls ->
                            TqOutlineButton(
                                text = "Use Log fupsrls (%.4f)".format(Locale.ROOT, fupsrls),
                                onClick = vm::applyLogPlsolModel,
                                size = TqButtonSize.SMALL,
                                modifier = Modifier.testTag("kfmiop-apply-log-plsol"),
                            )
                        }
                        if (env.exceedsCurrentLoadCeiling && env.peakBoostMbarAbs > 1500.0) {
                            TqOutlineButton(
                                text = "Fit Boost (${(kotlin.math.ceil(env.peakBoostMbarAbs * 1.05 / 100.0) * 100.0).toInt()} mbar)",
                                onClick = vm::fitBoostFromLog,
                                size = TqButtonSize.SMALL,
                                modifier = Modifier.testTag("kfmiop-fit-log-boost"),
                            )
                        }
                    }
                }
            }

            // Family / validation warning that changes what the tuner does.
            iop.platformWriteBlockedReason?.let { blocked ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusDot(StatusKind.Warn, size = 8.dp)
                    Text(
                        text = blocked,
                        style = TqTheme.typography.bodySmall,
                        color = colors.warn,
                        modifier = Modifier.testTag("kfmiop-platform-unsupported"),
                    )
                }
            }

            // Hairline divider separating Target from Axes.
            HorizontalDivider(color = colors.line)

            // Editable Load (or Torque on KFMIRL) and RPM axes for the active pill.
            val (loadTag, rpmTag) = axisTags(state)
            val (loadAxisLabel, loadAxisValues, loadEditable) = activeLoadAxisSpec(state)
            val rpmAxisValues = activeRpmAxisValues(state)
            val rpmEditable = rpmAxisValues.isNotEmpty()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = loadAxisLabel,
                    style = TqTheme.typography.bodySmall,
                    color = colors.text2,
                    modifier = Modifier.width(160.dp),
                )
                if (loadAxisValues.isNotEmpty()) {
                    Box(modifier = Modifier.weight(1f)) {
                        MapAxis(
                            data = arrayOf(loadAxisValues),
                            editable = loadEditable,
                            onDataChanged = vm::updateActiveLoadAxis,
                            testTagPrefix = loadTag,
                        )
                    }
                } else {
                    Text(
                        text = "—",
                        style = TqTheme.typography.monoNumbers,
                        color = colors.text3,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "RPM Axis (Editable)",
                    style = TqTheme.typography.bodySmall,
                    color = colors.text2,
                    modifier = Modifier.width(160.dp),
                )
                if (rpmAxisValues.isNotEmpty()) {
                    Box(modifier = Modifier.weight(1f)) {
                        MapAxis(
                            data = arrayOf(rpmAxisValues),
                            editable = rpmEditable,
                            onDataChanged = vm::updateActiveRpmAxis,
                            testTagPrefix = rpmTag,
                        )
                    }
                } else {
                    Text(
                        text = "—",
                        style = TqTheme.typography.monoNumbers,
                        color = colors.text3,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** Test tags of the two axis rows: each map's axes keep their own, so a test says which map's axis it edits. */
private fun axisTags(state: TorqueTimingUiState): Pair<String, String> = when (state.activePill) {
    TorqueTimingPill.KFMIRL -> "kfmirl-torque-x" to "kfmirl-output-y"
    TorqueTimingPill.KFZWOP, TorqueTimingPill.KFZWOP2 -> "kfzwop-output-x" to "kfzwop-output-y"
    TorqueTimingPill.KFZW, TorqueTimingPill.KFZW2 ->
        if (state.kfzwState.useMultiSwitchMode) "kfzw-switch-x" to "kfzw-switch-y" else "kfzw-input-x" to "kfzw-output-y"
    TorqueTimingPill.KFMIOP, TorqueTimingPill.TORQUE_MONITOR, TorqueTimingPill.KNOCK -> "kfmiop-shared-x" to "kfmiop-output-y"
}

private fun activeLoadAxisSpec(state: TorqueTimingUiState): Triple<String, Array<Double>, Boolean> =
    when (state.activePill) {
        TorqueTimingPill.KFMIRL -> {
            val axis = state.kfmiopState.kfmirl.output?.xAxis ?: emptyArray()
            Triple("Torque Axis", axis, false)
        }
        TorqueTimingPill.KFZWOP, TorqueTimingPill.KFZWOP2 -> {
            val axis = state.kfzwopState.editedXAxis.firstOrNull() ?: emptyArray()
            Triple("Load Axis (Editable)", axis, axis.isNotEmpty())
        }
        TorqueTimingPill.KFZW, TorqueTimingPill.KFZW2 -> {
            val zw = state.kfzwState
            val axis = if (zw.useMultiSwitchMode) {
                zw.editedSwitchXAxis.firstOrNull() ?: emptyArray()
            } else {
                zw.editedXAxis.firstOrNull() ?: zw.outputKfzw?.xAxis ?: emptyArray()
            }
            Triple("Load Axis (Editable)", axis, axis.isNotEmpty())
        }
        TorqueTimingPill.KFMIOP, TorqueTimingPill.TORQUE_MONITOR, TorqueTimingPill.KNOCK -> {
            val axis = state.kfmiopState.finalOutputKfmiop?.xAxis
                ?: state.kfmiopState.normalizedKfmiop?.xAxis
                ?: emptyArray()
            Triple("Load Axis", axis, false)
        }
    }

private fun activeRpmAxisValues(state: TorqueTimingUiState): Array<Double> =
    when (state.activePill) {
        TorqueTimingPill.KFMIRL -> state.kfmiopState.kfmirl.rpmAxis.firstOrNull()
            ?: state.kfmiopState.kfmirl.output?.yAxis
            ?: emptyArray()
        TorqueTimingPill.KFZWOP, TorqueTimingPill.KFZWOP2 -> state.kfzwopState.editedYAxis.firstOrNull() ?: emptyArray()
        TorqueTimingPill.KFZW, TorqueTimingPill.KFZW2 -> {
            val zw = state.kfzwState
            if (zw.useMultiSwitchMode) zw.editedSwitchYAxis.firstOrNull() ?: emptyArray()
            else zw.editedYAxis.firstOrNull() ?: emptyArray()
        }
        TorqueTimingPill.KFMIOP, TorqueTimingPill.TORQUE_MONITOR, TorqueTimingPill.KNOCK ->
            state.kfmiopState.editedYAxis.firstOrNull()
                ?: state.kfmiopState.normalizedKfmiop?.yAxis
                ?: emptyArray()
    }

@Composable
private fun AnalyzedValueRow(label: String, value: String, unit: String, tag: String? = null) {
    val colors = TqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = TqTheme.typography.bodyMedium, color = colors.text2)
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = value,
                style = TqTheme.typography.monoNumbers,
                color = colors.text,
                modifier = if (tag == null) Modifier else Modifier.testTag(tag),
            )
            Text(text = unit, style = TqTheme.typography.bodySmall, color = colors.text3)
        }
    }
}

@Composable
private fun TargetFieldRow(
    label: String,
    value: String,
    unit: String,
    onValueChange: (String) -> Unit,
    tag: String,
    enabled: Boolean,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = TqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = label,
            style = TqTheme.typography.bodyMedium,
            color = colors.text2,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
        TqPillField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            modifier = Modifier.widthIn(min = 110.dp, max = 140.dp).testTag(tag),
        )
        Text(
            text = unit,
            style = TqTheme.typography.bodySmall,
            color = colors.text3,
            modifier = Modifier.width(36.dp),
        )
    }
}

@Composable
private fun TorqueTimingWriteBand(
    state: TorqueTimingUiState,
    writeTarget: WriteTarget,
    knockPending: Boolean,
    onWriteBatch: () -> Unit,
    onWriteMonitor: (MonitorTable) -> Unit,
    onKnockMarginChange: (Double) -> Unit,
    onPickKnockSwitches: (Set<Int>) -> Unit,
    onSetKnockAllSwitches: (Boolean) -> Unit,
) {
    when (state.activePill) {
        TorqueTimingPill.TORQUE_MONITOR -> {
            val active = state.activeMonitorTable
            val status = active?.let { state.monitorOutcomes[it.map].toWriteStatus() }
            WriteBand(
                title = active?.map?.name ?: "Torque Monitor",
                what = active?.map?.name ?: "Torque Monitor",
                target = writeTarget,
                enabled = active != null && active.changedCells > 0,
                alwaysWrite = active != null,
                status = status,
                onWrite = { if (active != null) onWriteMonitor(active) },
                modifier = Modifier.testTag("torque-timing-write-band"),
            )
        }
        TorqueTimingPill.KNOCK -> {
            val knock = state.knockSummary
            val zw = state.kfzwState
            val largestStr = String.format(Locale.ROOT, "-%.2f", knock.largestChangeDeg)
            val allSwitchIndices = if (zw.isDs1MapSwitch) zw.ds1TableSwitches else emptyList()
            WriteBand(
                title = knock.title,
                what = knock.what,
                target = writeTarget,
                enabled = knock.canWrite,
                pending = knockPending,
                reason = knock.refusal,
                // No numbers before there is knock to take out.
                values = if (knock.mapCount == 0) emptyList() else listOf(
                    WriteBandValue(
                        label = "Largest change",
                        before = "0.00",
                        after = largestStr,
                        unit = "° crank",
                    )
                ),
                status = state.writeOutcome.toWriteStatus(),
                onWrite = onWriteBatch,
                options = {
                    TqSegmented(
                        options = listOf(1.0, 1.25),
                        selected = if (zw.knockMarginFactor > 1.05) 1.25 else 1.0,
                        onSelect = onKnockMarginChange,
                        label = { if (it > 1.05) "1.25×" else "1.0×" },
                        optionTag = { if (it > 1.05) "kfzw-knock-margin-125x" else "kfzw-knock-margin-1x" },
                    )
                    if (zw.isDs1MapSwitch && zw.useMultiSwitchMode && allSwitchIndices.isNotEmpty()) {
                        MapSwitchPicker(
                            switches = allSwitchIndices,
                            selected = zw.selectedKnockSwitches.ifEmpty { zw.loggedDs1Switches.toSet() },
                            all = zw.knockAllSwitches,
                            onSelect = onPickKnockSwitches,
                            onAll = onSetKnockAllSwitches,
                            allLabel = "All ${allSwitchIndices.size} map " + if (allSwitchIndices.size == 1) "switch" else "switches",
                        )
                    }
                },
                modifier = Modifier.testTag("torque-timing-write-band"),
            )
        }
        else -> {
            val batch = state.batchSummary
            val status = state.writeOutcome.toWriteStatus()
            // A refused target adds its reason beside the button, so the last write's outcome goes under the band.
            val below = status.takeIf { writeTarget is WriteTarget.Refused && it != BinWriteStatus.Idle }
            val selectedMapRefused = when (state.activePill) {
                TorqueTimingPill.KFMIOP -> state.kfmiopState.kfmiopPair == null
                TorqueTimingPill.KFMIRL -> state.kfmiopState.kfmirl.run { pair == null || leftOut != null }
                TorqueTimingPill.KFZWOP, TorqueTimingPill.KFZWOP2 -> state.kfzwopState.kfzwopPair == null
                TorqueTimingPill.KFZW, TorqueTimingPill.KFZW2 -> !state.kfzwState.useMultiSwitchMode && state.kfzwState.kfzwPair == null
                else -> false
            }
            Column(modifier = Modifier.testTag("torque-timing-write-band")) {
                WriteBand(
                    title = batch.title,
                    what = batch.what,
                    target = writeTarget,
                    enabled = batch.canWrite,
                    writeRefused = !batch.canWrite && selectedMapRefused,
                    reason = batch.refusal,
                    status = status.takeIf { below == null },
                    onWrite = onWriteBatch,
                )
                below?.let { WriteStatusLine(it, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) }
            }
        }
    }
}

@Composable
private fun TorqueTimingConfirmDialog(
    pending: TorqueTimingPendingWrite,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TqTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.plate1,
        title = {
            Text(
                text = pending.title,
                style = TqTheme.typography.titleMedium,
                color = colors.text,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SharedAxisConfirmationText(
                    baseText = pending.baseText,
                    impacts = pending.plan.impacts,
                    listedMapsResampled = pending.plan.listedMapsResampled,
                    listEntries = pending.plan.listEntries,
                )
                pending.atMaximumNotice?.let { notice ->
                    Text(
                        text = notice,
                        style = TqTheme.typography.bodySmall,
                        color = colors.warn,
                        modifier = Modifier.testTag("kfmiop-at-maximum-notice"),
                    )
                }
                pending.otherAxisWarningText?.let { warning ->
                    Text(
                        text = warning,
                        style = TqTheme.typography.bodySmall,
                        color = colors.warn,
                        modifier = Modifier.testTag("kfzw-other-axis-warning"),
                    )
                }
                pending.upwardExtrapolationWarning?.let { warning ->
                    Text(
                        text = warning,
                        style = TqTheme.typography.bodySmall,
                        color = colors.bad,
                        modifier = Modifier.testTag("kfzw-upward-extrap-dialog-warning"),
                    )
                }
                if (pending.otherDs1SwitchMapsCount > 0) {
                    Text(
                        text = "${pending.otherDs1SwitchMapsCount} other DS1 switch map(s) stay as they are.",
                        style = TqTheme.typography.bodySmall,
                        color = colors.text2,
                        modifier = Modifier.testTag("kfzw-zonly-switch-warning"),
                    )
                }
                pending.untouchedNote?.let { note ->
                    Text(
                        text = note,
                        style = TqTheme.typography.bodySmall,
                        color = colors.text2,
                        modifier = Modifier.testTag("torque-timing-untouched-note"),
                    )
                }
            }
        },
        confirmButton = {
            TqPrimaryButton(
                text = if (pending.requiresWriteAnyway) "Write anyway" else "Yes",
                onClick = onConfirm,
                size = TqButtonSize.MEDIUM,
                modifier = Modifier.testTag("write-confirm-yes"),
            )
        },
        dismissButton = {
            TqOutlineButton(
                text = "No",
                onClick = onDismiss,
                size = TqButtonSize.MEDIUM,
                modifier = Modifier.testTag("write-confirm-no"),
            )
        },
    )
}
