package ui.screens.dualinjection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import di.rememberDualInjectionViewModel
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.mixedFuelWithoutCurveWarning
import domain.port.BinWriteOutcome
import java.io.File
import kotlin.math.abs
import kotlin.math.round
import kotlinx.coroutines.delay
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapSwitchPicker
import ui.components.MapTable
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.isWritable
import ui.components.parseDecimalOrNull
import ui.components.rememberWriteTarget
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqViewPills
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme

/**
 * MED17 `CalibrationStepId.PFI_SHARE` screen (`Med17PfiShare` artboard).
 *
 * Views: `Suggested`, `In Rev. <n>`, `Change`; `ToolLogsBar` on the right; 2D PFI share table
 * beside the `"DI on-time at full load"` `LineChart`; single `TARGET DI ON-TIME` input and
 * `MapSwitchPicker` inside the pinned `WriteBand`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Med17PfiShareScreen(
    initialKrktePfi: String? = null,
    initialKrkteGdi: String? = null,
    preloadedPfiLogFile: File? = null,
    onOpenSetup: (() -> Unit)? = null,
    viewModel: DualInjectionViewModel? = null,
) {
    val vm = viewModel ?: rememberDualInjectionViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val currentRevLabel = shownRevisionLabel(writeTarget)
    val split = state.split
    val colors = TqTheme.colors
    val toolLogs = rememberToolLogs(LogTool.DUAL_INJECTION)

    LaunchedEffect(vm, initialKrktePfi, initialKrkteGdi) {
        vm.seedInitialSplitKrkate(initialKrktePfi, initialKrkteGdi)
    }
    LaunchedEffect(vm, preloadedPfiLogFile) {
        preloadedPfiLogFile?.let { vm.loadPfiLog(it) }
    }
    LaunchedEffect(vm, toolLogs?.signature, preloadedPfiLogFile) {
        if (preloadedPfiLogFile != null) return@LaunchedEffect
        val logs = toolLogs ?: return@LaunchedEffect
        if (logs.files.isEmpty()) {
            vm.resetSplitToDefault(silent = true)
        } else {
            vm.loadPfiLogs(logs.files, logs.signature)
        }
    }
    LaunchedEffect(split.splitWriteOutcome) {
        if (split.splitWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSplitWriteSuccess()
        }
    }

    var onTimeOpen by remember { mutableStateOf(false) }
    if (onTimeOpen) {
        PfiOnTimeDialog(split = split, vm = vm, onDismiss = { onTimeOpen = false })
    }

    val emptyLogNotice = when {
        preloadedPfiLogFile != null -> null
        split.showProgress -> null
        split.hasLogError -> null
        toolLogs != null && toolLogs.sameEcuAvailable.values.flatten().isEmpty() -> "No logs yet"
        toolLogs != null && toolLogs.files.isEmpty() -> "No logs selected"
        else -> null
    }

    val writeReason = when {
        state.binReading || state.rereadPending -> "Waiting for the BIN to re-read"
        !split.hasDefinition -> split.missingMapReason ?: "PFI share is not in this definition"
        split.hasLogError -> split.logError
        else -> null
    }
    val changedCount = vm.pfiShareChangedCount(state)
    val writeWhat = if (changedCount > 1) "PFI share × $changedCount" else "PFI share"

    PageWithWriteBand(
        modifier = Modifier.testTag("med17-pfi-share-page"),
        band = {
            Box(modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                WriteBand(
                    title = "PFI share",
                    what = writeWhat,
                    target = writeTarget,
                    onWrite = { vm.writePfiShare(writeTarget) },
                    enabled = state.canWritePfiShare && changedCount > 0,
                    pending = state.binReading || state.rereadPending || split.showProgress ||
                        toolLogs?.readingFiles == true,
                    writeRefused = split.errorMessage != null,
                    reason = writeReason,
                    status = split.splitWriteOutcome.toWriteStatus(),
                    modifier = Modifier.testTag("med17-pfi-share-write-band"),
                    // On the left, so that what they say never moves the map switches or the button.
                    controls = { if (writeReason == null && writeTarget.isWritable) PfiTablesToWrite(split) },
                    options = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Kicker("TARGET DI ON-TIME")
                            TqPillField(
                                value = split.targetDiOnTimeMs,
                                onValueChange = vm::updateTargetDiOnTime,
                                trailing = { Text("ms", style = TqTheme.typography.bodySmall, color = colors.text3) },
                                modifier = Modifier.width(104.dp).testTag("pfi-target-di-ms").semantics { contentDescription = "Target DI on-time" },
                            )
                        }
                        // Here and not as the band's reason, which would take the field that holds the typo with it.
                        split.errorMessage?.let { error ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                StatusDot(StatusKind.Warn, size = 8.dp)
                                Text("No suggested table: $error", style = TqTheme.typography.bodySmall, color = colors.text2)
                            }
                        }
                        MapSwitchPicker(
                            switches = split.switches,
                            selected = split.selectedSwitches,
                            all = split.allSwitches,
                            onSelect = vm::selectPfiMapSwitches,
                            onAll = vm::setAllPfiMapSwitches,
                            allLabel = "All ${split.switches.size} map switches",
                        )
                    },
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Header row: view pills on left, ToolLogsBar on right
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                TqViewPills(
                    views = Med17PfiShareView.entries,
                    selected = split.selectedView,
                    onSelect = vm::selectPfiShareView,
                    label = { view ->
                        when (view) {
                            Med17PfiShareView.SUGGESTED -> "Suggested"
                            Med17PfiShareView.CURRENT -> "In $currentRevLabel"
                            Med17PfiShareView.CHANGE -> "Change"
                        }
                    },
                    optionTag = { "pfi-share-view-${it.tag}" },
                    modifier = Modifier.testTag("pfi-share-views"),
                )
                toolLogs?.let { logs ->
                    ToolLogsBar(logs, facts = null)
                }
            }

            if (split.showProgress) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().testTag("pfi-share-progress"))
            }

            if (!split.hasDefinition && state.binLoaded && !state.binReading) {
                MissingDefinitionPlate(
                    mapName = "PFI share",
                    reason = split.missingMapReason,
                    onOpenSetup = onOpenSetup,
                )
            }

            // Actionable log error or fuel-rail droop warnings only (no background prose)
            if (split.hasLogError || split.logHasNoSplit) {
                Plate(
                    modifier = Modifier.fillMaxWidth().testTag("pfi-log-error"),
                    variant = PlateVariant.Amber,
                    contentPadding = PaddingValues(14.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StatusDot(StatusKind.Bad, size = 8.dp)
                        Text((split.logError ?: split.logStatus).orEmpty(), style = TqTheme.typography.bodySmall, color = colors.bad)
                    }
                }
            }

            if (split.logDrivenResult?.mixedWithoutCurve == true) {
                Text(
                    mixedFuelWithoutCurveWarning(BlendKind.FUEL),
                    style = TqTheme.typography.bodySmall,
                    color = colors.warn,
                )
            }

            val railWarnings = remember(split.railDiagnostics) {
                listOfNotNull(
                    split.railDiagnostics?.hpfpWarning,
                    split.railDiagnostics?.lpfpWarning,
                )
            }
            if (railWarnings.isNotEmpty()) {
                Plate(
                    modifier = Modifier.fillMaxWidth().testTag("pfi-rail-warnings"),
                    variant = PlateVariant.Amber,
                    contentPadding = PaddingValues(14.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        railWarnings.forEach { warn ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                StatusDot(StatusKind.Warn, size = 8.dp)
                                Text(warn, style = TqTheme.typography.bodySmall, color = colors.warn)
                            }
                        }
                    }
                }
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val sideBySide = maxWidth >= 880.dp && split.hasDefinition
                val tablePlate: @Composable (Modifier) -> Unit = { mod ->
                    PfiShareTablePlate(
                        split = split,
                        vm = vm,
                        modifier = mod,
                    )
                }
                val chartPlate: @Composable (Modifier) -> Unit = { mod ->
                    PfiShareDiChartPlate(
                        split = split,
                        emptyLogNotice = emptyLogNotice,
                        onOpenOnTime = { onTimeOpen = true },
                        modifier = mod,
                    )
                }

                if (sideBySide) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        tablePlate(Modifier.weight(1.1f))
                        chartPlate(Modifier.weight(1f))
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        chartPlate(Modifier.fillMaxWidth())
                        if (split.hasDefinition) tablePlate(Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
private fun PfiShareTablePlate(
    split: SplitCalculatorTabState,
    vm: DualInjectionViewModel,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val activeMap = when (split.selectedView) {
        Med17PfiShareView.SUGGESTED -> split.suggestedTableMap
        Med17PfiShareView.CURRENT -> split.currentTableMap
        Med17PfiShareView.CHANGE -> split.changeTableMap
    }

    Plate(modifier = modifier, contentPadding = PaddingValues(18.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Kicker("PFI SHARE, % · RPM BY LOAD")
                if (split.selectedView == Med17PfiShareView.SUGGESTED && split.suggestedEdited) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val editCount = split.suggestedEdits?.count ?: 0
                        if (editCount > 0) {
                            Text(
                                "$editCount by hand",
                                style = TqTheme.typography.bodySmall,
                                color = colors.amber,
                                modifier = Modifier.testTag("pfi-share-suggested-by-hand"),
                            )
                        }
                        TqOutlineButton(
                            text = "Reset",
                            onClick = vm::resetPfiSuggestedMap,
                            size = TqButtonSize.SMALL,
                            modifier = Modifier.testTag("pfi-share-reset"),
                        )
                    }
                }
            }

            if (activeMap != null) {
                val tableHeight = ((activeMap.yAxis.size + 1) * 28 + 12).coerceIn(220, 440).dp
                Box(modifier = Modifier.fillMaxWidth().height(tableHeight)) {
                    when (split.selectedView) {
                        Med17PfiShareView.SUGGESTED -> MapTable(
                            map = activeMap,
                            editable = true,
                            onMapChanged = vm::editPfiSuggestedMap,
                            onMapPasted = vm::pastePfiSuggestedMap,
                            testTagPrefix = "pfi-share-suggested",
                            ringed = { r, c ->
                                val cur = split.currentTableMap?.zAxis?.getOrNull(r)?.getOrNull(c)
                                val sug = activeMap.zAxis.getOrNull(r)?.getOrNull(c)
                                cur != null && sug != null && abs(sug - cur) > 0.1
                            },
                            typed = { r, c -> split.suggestedEdits?.isTyped(r, c) == true },
                        )
                        Med17PfiShareView.CURRENT -> MapTable(
                            map = activeMap,
                            editable = false,
                            testTagPrefix = "pfi-share-current",
                        )
                        Med17PfiShareView.CHANGE -> MapTable(
                            map = activeMap,
                            editable = false,
                            testTagPrefix = "pfi-share-change",
                            cellColorProvider = { r, c ->
                                val delta = activeMap.zAxis.getOrNull(r)?.getOrNull(c) ?: 0.0
                                when {
                                    delta > 0.1 -> colors.amber.copy(alpha = 0.18f)
                                    delta < -0.1 -> colors.blue.copy(alpha = 0.18f)
                                    else -> null
                                }
                            },
                        )
                    }
                }
            } else {
                Text(
                    if (split.errorMessage != null) "No suggested table" else "No PFI share data",
                    style = TqTheme.typography.bodySmall,
                    color = colors.text2,
                )
            }
        }
    }
}

@Composable
private fun PfiShareDiChartPlate(
    split: SplitCalculatorTabState,
    emptyLogNotice: String?,
    onOpenOnTime: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val targetMs = split.targetDiOnTimeMs.parseDecimalOrNull()?.takeIf { it > 0.0 }
    val allRpms = (split.loggedDiPoints + split.suggestedDiPoints).map { it.first }
    val minRpm = allRpms.minOrNull() ?: 1500.0
    val maxRpm = allRpms.maxOrNull() ?: 7000.0

    val series = remember(split.loggedDiPoints, split.suggestedDiPoints, targetMs, colors) {
        buildList {
            if (split.loggedDiPoints.isNotEmpty()) {
                add(
                    ChartSeries(
                        name = "Logged",
                        points = split.loggedDiPoints.roundedMs(),
                        color = colors.text2,
                        dashed = true,
                        strokeWidth = 2.2f,
                    ),
                )
            }
            if (split.suggestedDiPoints.isNotEmpty()) {
                add(
                    ChartSeries(
                        name = "Suggested",
                        points = split.suggestedDiPoints.roundedMs(),
                        color = colors.violet,
                        dashed = false,
                        strokeWidth = 2.6f,
                    ),
                )
            }
            if (targetMs != null) {
                add(
                    ChartSeries(
                        name = "Target",
                        points = listOf(minRpm to targetMs, maxRpm to targetMs).roundedMs(),
                        color = colors.amber,
                        dashed = true,
                        strokeWidth = 1.6f,
                    ),
                )
            }
        }
    }

    Plate(modifier = modifier, contentPadding = PaddingValues(18.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "DI on-time at full load",
                    style = TqTheme.typography.titleMedium,
                    color = colors.text,
                    modifier = Modifier.testTag("pfi-di-chart-title"),
                )
                TqOutlineButton(
                    text = "On-time...",
                    onClick = onOpenOnTime,
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("pfi-on-time-open"),
                )
            }
            if (emptyLogNotice != null) {
                Text(
                    emptyLogNotice,
                    style = TqTheme.typography.bodySmall,
                    color = colors.text3,
                    modifier = Modifier.testTag("pfi-empty-log-notice"),
                )
            }
            LineChart(
                series = series,
                xAxisLabel = "rpm",
                yAxisLabel = "ms",
                modifier = Modifier
                    .fillMaxWidth()
                    .height(320.dp)
                    .testTag("pfi-di-ontime-chart"),
            )
        }
    }
}

/** On-times to 0.1 µs: a share solved back to the limit is a rounding error off it, which the axis would scale to. */
private fun List<Pair<Double, Double>>.roundedMs() = map { (rpm, ms) -> rpm to round(ms * 10_000.0) / 10_000.0 }

/** Which tables a write fills (warm + average-temperature when present). */
@Composable
private fun PfiTablesToWrite(split: SplitCalculatorTabState) {
    val tables = DualInjectionHelpers.pfiShareTablesText(split) ?: return
    Text(
        tables,
        style = TqTheme.typography.bodySmall,
        color = TqTheme.colors.text2,
        modifier = Modifier.testTag("pfi-write-tables"),
    )
}
