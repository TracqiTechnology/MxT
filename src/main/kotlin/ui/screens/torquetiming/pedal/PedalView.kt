package ui.screens.torquetiming.pedal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import java.util.Locale
import kotlinx.coroutines.delay
import ui.components.TypedCellActions
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapTable
import ui.components.WriteBand
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSwitch
import ui.components.writeQuestion
import ui.screens.kfzw.toWriteStatus
import ui.theme.MxtDimens
import ui.theme.TqTheme

/** The Pedal tab: the knobs, the line's chart on ME7, and every driver pedal map, typed over like the other tables. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PedalView(state: PedalUiState, vm: PedalViewModel) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag("pedal-view"),
        verticalArrangement = Arrangement.spacedBy(MxtDimens.space4),
    ) {
        Knobs(state, vm)
        if (state.lineNow.isNotEmpty() && !state.manyMaps) LineOfBoost(state)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val perRow = if (state.manyMaps && maxWidth >= TWO_TO_A_ROW) 2 else 1
            val tables = state.maps.mapIndexed<PedalMapState, @Composable (Modifier) -> Unit> { index, map ->
                { modifier -> PedalTable(state, map, index, vm, modifier) }
            } + state.monitors.mapIndexed<PedalMonitorState, @Composable (Modifier) -> Unit> { index, monitor ->
                { modifier -> MonitorTable(monitor, index, modifier) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space4)) {
                for (row in tables.chunked(perRow)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(MxtDimens.space4)) {
                        row.forEach { it(Modifier.weight(1f)) }
                        // A last table on its own stays as wide as the others.
                        repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MonitorTable(monitor: PedalMonitorState, index: Int, modifier: Modifier) {
    Plate(modifier.testTag("pedal-monitor-table-$index")) {
        Kicker(monitor.definition.tableName) { Text("Calculated", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text3) }
        MapTable(
            map = monitor.shown,
            editable = false,
            ringed = { r, c -> (r to c) in monitor.changed },
            testTagPrefix = "pedal-monitor-$index",
            decimals = 1,
        )
    }
}

private val TWO_TO_A_ROW = 1300.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Knobs(state: PedalUiState, vm: PedalViewModel) {
    Plate(Modifier.fillMaxWidth().testTag("pedal-knobs")) {
        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space3)) {
            Kicker("Shape") {
                if (state.edited) {
                    TqOutlineButton(
                        text = "Reset", onClick = vm::reset, size = TqButtonSize.SMALL,
                        modifier = Modifier.testTag("pedal-reset"),
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MxtDimens.space4),
                verticalArrangement = Arrangement.spacedBy(MxtDimens.space2),
            ) {
                Knob("Response", state.response, "pedal-response", vm::setResponse)
                state.fullPedal?.let { Knob("Full pedal · % of MDNORM", it, "pedal-full", vm::setFullPedal) }
            }
            if (state.boostFrom.isNotEmpty()) {
                Kicker("Boost from · % pedal")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                    verticalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                ) {
                    state.boostFrom.forEach { knob ->
                        val rpm = whole(knob.rpm)
                        Knob("$rpm rpm", oneDecimal(knob.value), "pedal-boost-from-$rpm", { vm.setBoostFrom(knob.rpm, it) })
                    }
                }
            }
            if (state.manyMaps) {
                Kicker("Applies to")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MxtDimens.space4),
                    verticalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                ) {
                    state.maps.forEachIndexed { index, map ->
                        Toggle(map.label, map.applies, "pedal-applies-$index") {
                            vm.setApplies(map.definition.zAxis.address, it)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Knob(label: String, value: String, tag: String, onValue: (String) -> Unit) {
    var text by remember { mutableStateOf(value) }
    var focused by remember { mutableStateOf(false) }
    // While it is being typed in, the field keeps what was typed: "2." is not rewritten to "2".
    LaunchedEffect(value, focused) { if (!focused) text = value }
    Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
        Text(label, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
        TqPillField(
            value = text,
            onValueChange = {
                text = it
                onValue(it)
            },
            modifier = Modifier.width(MxtDimens.sizeInputSm * 2).onFocusChanged { focused = it.hasFocus }
                .testTag(tag).semantics { contentDescription = label },
        )
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, tag: String, onChecked: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2)) {
        TqSwitch(
            checked = checked,
            onCheckedChange = onChecked,
            modifier = Modifier.testTag(tag).semantics { contentDescription = label },
        )
        Text(label, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
    }
}

@Composable
private fun LineOfBoost(state: PedalUiState) {
    val colors = TqTheme.colors
    Plate(Modifier.fillMaxWidth().testTag("pedal-line-chart")) {
        Kicker("Boost asked from · % pedal")
        LineChart(
            series = listOfNotNull(
                state.lineFile.takeIf { it.isNotEmpty() }?.let {
                    ChartSeries("In the file", it, colors.text3, dashed = true)
                },
                ChartSeries(if (state.lineFile.isEmpty()) "In the file" else "Entered", state.lineNow, colors.blue, showPoints = true),
            ),
            xAxisLabel = "rpm",
            yAxisLabel = "% pedal",
            modifier = Modifier.fillMaxWidth().height(220.dp),
        )
    }
}

@Composable
private fun PedalTable(state: PedalUiState, map: PedalMapState, index: Int, vm: PedalViewModel, modifier: Modifier) {
    val line = TqTheme.colors.info.copy(alpha = 0.45f)
    // The MED17 maps read engine speed down and pedal across, whichever way round the definition has them.
    val turned = state.manyMaps && (map.shown.xAxis.maxOrNull() ?: 0.0) > (map.shown.yAxis.maxOrNull() ?: 0.0)
    val shown = remember(map.shown, turned) { if (turned) Map3d.transpose(map.shown) else map.shown }
    fun cell(row: Int, column: Int): Cell = if (turned) column to row else row to column
    Plate(modifier.testTag("pedal-table-$index")) {
        Kicker(map.label) {
            if (map.calculated) Text("Calculated", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text3)
            val address = map.definition.zAxis.address
            TypedCellActions(map.typed.size, "pedal-map-$index", { vm.resetMap(address) }.takeIf { map.typed.isNotEmpty() })
        }
        MapTable(
            map = shown,
            onMapChanged = { edited ->
                vm.editMap(map.definition.zAxis.address, if (turned) Map3d.transpose(edited) else edited)
            },
            cellColorProvider = { r, c -> line.takeIf { cell(r, c) in map.line } },
            ringed = { r, c -> cell(r, c) in map.changed },
            typed = { r, c -> cell(r, c) in map.typed },
            testTagPrefix = "pedal-map-$index",
            decimals = 1,
        )
    }
}

/** The Pedal tab's write band: one button, for the maps whose cells change. */
@Composable
internal fun PedalWriteBand(state: PedalUiState, vm: PedalViewModel, target: WriteTarget) {
    LaunchedEffect(state.outcome) {
        if (state.outcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessOutcome()
        }
    }
    state.question?.let { question ->
        AlertDialog(
            onDismissRequest = vm::dismissWrite,
            containerColor = TqTheme.colors.plate1,
            title = {
                Text(question.target.writeQuestion(question.what), style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
            },
            text = {
                Text(
                    question.batch.joinToString("\n") { it.first.tableName },
                    style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2,
                )
            },
            confirmButton = {
                TqPrimaryButton(
                    text = "Yes", onClick = { vm.confirmWrite() }, size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("write-confirm-yes"),
                )
            },
            dismissButton = {
                TqOutlineButton(
                    text = "No", onClick = vm::dismissWrite, size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("write-confirm-no"),
                )
            },
        )
    }
    WriteBand(
        title = state.title,
        what = state.what,
        target = target,
        onWrite = { vm.requestWrite(target) },
        modifier = Modifier.testTag("pedal-write-band"),
        enabled = state.canWrite,
        reason = state.refusal,
        status = state.outcome?.toWriteStatus(),
        controls = {
            if (state.tickOffered) {
                Toggle("Torque Monitor", state.tickOn, "pedal-monitor-tick", vm::setTick)
            }
            state.notices.forEach {
                Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn, modifier = Modifier.testTag("pedal-notice"))
            }
        },
    )
}

private fun oneDecimal(value: Double) = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")

private fun whole(value: Double) = String.format(Locale.ROOT, "%.0f", value)
