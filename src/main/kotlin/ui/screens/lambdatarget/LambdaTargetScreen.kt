package ui.screens.lambdatarget

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import di.rememberLambdaTargetViewModel
import domain.model.boostrequest.Ds1Fuel
import domain.model.lambdatarget.LambdaTargetKey
import domain.model.lambdatarget.LambdaTargetMode
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapTable
import ui.components.PageWithWriteBand
import ui.components.TypedCellActions
import ui.components.WriteBand
import ui.components.rememberWriteTarget
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqChip
import ui.components.tq.TqEmptyState
import ui.components.tq.TqPillField
import ui.components.tq.TqSegmented
import ui.components.tq.TqSwitch
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.MxtDimens
import ui.theme.TqTheme

private val CHART_HEIGHT = 240.dp
private val TARGET_FIELD_WIDTH = 160.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LambdaTargetScreen(
    viewModel: LambdaTargetViewModel? = null,
    onOpenSetup: (() -> Unit)? = null,
) {
    val vm = viewModel ?: rememberLambdaTargetViewModel()
    val state by vm.uiState.collectAsState()
    val colors = TqTheme.colors
    val typography = TqTheme.typography
    val toolLogs = rememberToolLogs(LogTool.LAMBDA_TARGET)
    val writeTarget = rememberWriteTarget()

    LaunchedEffect(vm, toolLogs?.signature) {
        toolLogs?.let { vm.syncLogs(it.signature, it.files) }
    }
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccess()
        }
    }

    PageWithWriteBand(
        modifier = Modifier.testTag("lambda-target-page"),
        band = {
            if (!state.loading && state.hasAnyWritable) {
                Box(modifier = Modifier.padding(horizontal = MxtDimens.space4, vertical = MxtDimens.space3)) {
                    WriteBand(
                        title = state.writeTitle,
                        what = state.writeWhat,
                        target = writeTarget,
                        onWrite = { vm.write(writeTarget) },
                        enabled = state.hasChangesToWrite && !state.isWriting && state.refusalReason == null,
                        values = state.writeValues,
                        reason = state.refusalReason,
                        status = state.writeOutcome?.toStatus(),
                        idle = !state.hasChangesToWrite && state.refusalReason == null,
                        pending = state.loading || state.isWriting,
                        closingLogs = toolLogs,
                        modifier = Modifier.testTag("lambda-target-write-band"),
                    )
                }
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MxtDimens.space4),
            verticalArrangement = Arrangement.spacedBy(MxtDimens.space4),
        ) {
            toolLogs?.let { ToolLogsBar(it) }

            when {
                state.loading -> Text(
                    text = "Reading the BIN…",
                    style = typography.bodyMedium,
                    color = colors.text2,
                    modifier = Modifier.testTag("lambda-target-loading"),
                )
                !state.hasAnyWritable -> TqEmptyState(
                    title = "Lambda Target unavailable",
                    sentence = state.missingMessage,
                    actionLabel = "Open Setup".takeIf { onOpenSetup != null },
                    onAction = onOpenSetup,
                    modifier = Modifier.testTag("lambda-target-empty"),
                )
                else -> {
                    if (state.warnings.isNotEmpty()) {
                        Plate(modifier = Modifier.fillMaxWidth().testTag("lambda-target-warnings")) {
                            Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
                                state.warnings.forEach { warning ->
                                    Text(warning, style = typography.bodySmall, color = colors.warn)
                                }
                            }
                        }
                    }

                    ControlsPlate(state = state, vm = vm)

                    if (state.richLimit != null) {
                        Plate(modifier = Modifier.fillMaxWidth().testTag("lambda-target-rich-limit")) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TqChip("Rich limit", ChipKind.Warn, small = true)
                                Text(
                                    text = state.richLimit!!.message,
                                    style = typography.bodySmall,
                                    color = colors.text2,
                                )
                            }
                        }
                    }

                    FullThrottleChartPlate(state = state)

                    TablesSection(state = state, vm = vm)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlsPlate(state: LambdaTargetUiState, vm: LambdaTargetViewModel) {
    val colors = TqTheme.colors
    val typography = TqTheme.typography

    Plate(modifier = Modifier.fillMaxWidth().testTag("lambda-target-controls")) {
        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space3)) {
            if (state.mode == LambdaTargetMode.MED17_DS1) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MxtDimens.space5),
                    verticalArrangement = Arrangement.spacedBy(MxtDimens.space3),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
                        Kicker("Fuel")
                        TqSegmented(
                            options = Ds1Fuel.entries,
                            selected = state.selectedFuel,
                            onSelect = vm::selectFuel,
                            label = { it.label },
                            optionTag = { "lambda-target-fuel-${it.name.lowercase()}" },
                        )
                    }
                    if (state.availableSwitches.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
                            Kicker("Map switch")
                            TqSegmented(
                                options = state.availableSwitches,
                                selected = state.selectedSwitch,
                                onSelect = vm::selectSwitch,
                                label = { it.toString() },
                                optionTag = { "lambda-target-switch-$it" },
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                    ) {
                        TqSwitch(
                            checked = state.allSwitches,
                            onCheckedChange = vm::setAllSwitches,
                            modifier = Modifier
                                .testTag("lambda-target-all-switches")
                                .semantics { contentDescription = "All 10 map switches" },
                        )
                        Text(
                            text = "All 10 map switches",
                            style = typography.bodyMedium,
                            color = colors.text,
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MxtDimens.space5),
                verticalArrangement = Arrangement.spacedBy(MxtDimens.space3),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
                    Kicker("Lambda at full load")
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3),
                    ) {
                        Text(
                            text = "In file ${state.fileFullLoadLabel}",
                            style = typography.monoNumbers,
                            color = colors.text3,
                            modifier = Modifier.testTag("lambda-target-file-value"),
                        )
                        TqPillField(
                            value = state.targetInputText,
                            onValueChange = vm::setTargetText,
                            placeholder = state.targetPlaceholder,
                            enabled = state.targetEnabled,
                            trailing = {
                                Text("λ", style = typography.monoNumbers, color = colors.text3)
                            },
                            modifier = Modifier
                                .width(TARGET_FIELD_WIDTH)
                                .testTag("lambda-target-input"),
                        )
                    }
                    state.targetUnavailableReason?.let { note ->
                        Text(
                            text = note,
                            style = typography.bodySmall,
                            color = colors.warn,
                            modifier = Modifier
                                .widthIn(max = MxtDimens.sizeContentForm)
                                .testTag("lambda-target-unavailable-note"),
                        )
                    }
                }

                state.threshold?.let { threshold ->
                    Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
                        Kicker("Applies above exhaust")
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3),
                        ) {
                            Text(
                                text = "In file ${threshold.fileRangeLabel}",
                                style = typography.monoNumbers,
                                color = colors.text3,
                                modifier = Modifier.testTag("lambda-target-threshold-note"),
                            )
                            TqPillField(
                                value = threshold.inputText,
                                onValueChange = vm::setThresholdText,
                                placeholder = threshold.placeholderC,
                                trailing = {
                                    Text("°C", style = typography.monoNumbers, color = colors.text3)
                                },
                                modifier = Modifier
                                    .width(TARGET_FIELD_WIDTH)
                                    .testTag("lambda-target-threshold-input"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FullThrottleChartPlate(state: LambdaTargetUiState) {
    val colors = TqTheme.colors
    val typography = TqTheme.typography
    val series = buildList {
        if (state.visibleTables.size == 1) {
            val table = state.visibleTables.single()
            if (table.fileTrace.isNotEmpty()) {
                add(
                    ChartSeries(
                        name = "In file",
                        points = table.fileTrace,
                        color = colors.text3,
                        showLine = true,
                        dashed = true,
                        strokeWidth = 2f,
                    )
                )
            }
            if (table.proposedTrace.isNotEmpty()) {
                add(
                    ChartSeries(
                        name = "Proposed",
                        points = table.proposedTrace,
                        color = colors.violet,
                        showLine = true,
                        dashed = false,
                        strokeWidth = 2.5f,
                    )
                )
            }
        } else {
            state.visibleTables.forEachIndexed { idx, table ->
                val palette = colors.chart
                val accent = if (palette.isNotEmpty()) palette[idx % palette.size] else colors.violet
                if (table.fileTrace.isNotEmpty()) {
                    add(
                        ChartSeries(
                            name = "${table.title} (file)",
                            points = table.fileTrace,
                            color = accent.copy(alpha = 0.55f),
                            showLine = true,
                            dashed = true,
                            strokeWidth = 1.75f,
                        )
                    )
                }
                if (table.proposedTrace.isNotEmpty()) {
                    add(
                        ChartSeries(
                            name = table.title,
                            points = table.proposedTrace,
                            color = accent,
                            showLine = true,
                            dashed = false,
                            strokeWidth = 2.5f,
                        )
                    )
                }
            }
        }
        if (state.loggedDots.isNotEmpty()) {
            add(
                ChartSeries(
                    name = "Logged",
                    points = state.loggedDots,
                    color = colors.amber,
                    showLine = false,
                    showPoints = true,
                )
            )
        }
    }

    Plate(modifier = Modifier.fillMaxWidth().testTag("lambda-target-chart-plate")) {
        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space2)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Full throttle", style = typography.titleCard, color = colors.text)
                if (state.readingLogs) {
                    Text("Reading logs…", style = typography.bodySmall, color = colors.text3)
                }
            }
            LineChart(
                series = series,
                xAxisLabel = "RPM",
                yAxisLabel = "Lambda (λ)",
                modifier = Modifier.fillMaxWidth().height(CHART_HEIGHT).testTag("lambda-target-chart"),
            )
        }
    }
}

@Composable
private fun TablesSection(state: LambdaTargetUiState, vm: LambdaTargetViewModel) {
    if (state.visibleTables.isEmpty()) return

    if (state.visibleTables.size == 1) {
        TablePlate(table = state.visibleTables.single(), vm = vm, modifier = Modifier.fillMaxWidth())
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        if (maxWidth >= MxtDimens.sizeContentList) {
            Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space4)) {
                state.visibleTables.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space4),
                        verticalAlignment = Alignment.Top,
                    ) {
                        pair.forEach { table ->
                            TablePlate(table = table, vm = vm, modifier = Modifier.weight(1f))
                        }
                        if (pair.size == 1) {
                            Box(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space4)) {
                state.visibleTables.forEach { table ->
                    TablePlate(table = table, vm = vm, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun TablePlate(
    table: LambdaTargetTableUi,
    vm: LambdaTargetViewModel,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val typography = TqTheme.typography
    val tag = tableTag(table.key)

    Plate(modifier = modifier.testTag("lambda-target-table-plate-$tag")) {
        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space2)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
                    Text(table.title, style = typography.titleCard, color = colors.text)
                    if (table.subtitle != table.title) {
                        Text(table.subtitle, style = typography.bodySmall, color = colors.text3)
                    }
                }
                if (table.typedCells.isNotEmpty()) {
                    TypedCellActions(
                        count = table.typedCells.size,
                        tag = "lambda-target-$tag",
                        onReset = { vm.resetTable(table.key) },
                    )
                }
            }

            MapTable(
                map = table.map,
                editable = true,
                decimals = table.decimals,
                testTagPrefix = "lambda-target-$tag",
                ringed = { r, c -> (r to c) in table.changedCells },
                typed = { r, c -> (r to c) in table.typedCells },
                onCellsCommitted = { commits -> vm.commitCells(table.key, commits) },
            )
        }
    }
}

private fun tableTag(key: LambdaTargetKey): String = when (key) {
    LambdaTargetKey.Me7Lamfa -> "lamfa"
    is LambdaTargetKey.Med17Switch -> "${key.fuel.name.lowercase()}-sw${key.mapSwitch}"
    is LambdaTargetKey.Med17Stock -> "${key.flap.name.lowercase()}-${key.valveLift.name.lowercase()}"
}

private fun BinWriteOutcome.toStatus(): BinWriteStatus = when (this) {
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}
